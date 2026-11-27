package com.dsoft.vrcentury.net;

import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;

/**
 * Receives the desktop picture as UDP datagrams and hands over complete frames,
 * in order, the moment the last datagram of each one arrives.
 *
 * Why UDP at all: on the TCP socket one lost Wi-Fi packet stalls every picture
 * behind it until the retransmission lands, and whatever piled up meanwhile is
 * then played out late - the stream never drops anything, so it never catches
 * up. Here the only thing that is ever waited for is the single frame with a
 * hole in it, for a bounded time, while the missing datagrams are asked for
 * again by number. If they do not come, that frame is abandoned and the picture
 * resumes at the next keyframe.
 *
 * Two things about Wi-Fi shape how that asking is done, both measured on a
 * phone on a 2.4 GHz link:
 *
 *  - A gap in the sequence numbers is usually NOT a loss. About one datagram in
 *    ten fails its first transmission on the air, the radio re-sends it by
 *    itself, and it turns up a few milliseconds late and out of order. Asking
 *    for those at once made the server send a tenth of the stream twice for
 *    nothing - and made the link look far worse than it was. So a missing
 *    datagram is only asked for once it has stayed missing longer than late
 *    ones normally take ({@link #askDelayNs}).
 *
 *  - Asking again has to be paced by how long an answer really takes. The
 *    first version asked every 8 ms; under load an answer needed far longer,
 *    so each loss was asked for - and answered - several times, the copies
 *    filled the link, more was lost: more datagrams re-sent than sent. The
 *    round trip is measured now and a datagram is asked for again only after
 *    it has clearly had time to arrive.
 *
 * Wire format of one datagram (big endian), must match pc-server/server.py:
 *   u8  0x56     u8 flags (bit0 = keyframe)   u16 session id
 *   u32 packet sequence number
 *   u32 frame number    u16 index in frame    u16 packets in frame
 *   payload: exactly {@link #PAYLOAD} bytes, except the last packet of a frame
 */
public class UdpVideoReceiver {

    private static final String TAG = "UdpVideo";

    public interface Sink {
        /** One complete access unit. The array is reused after this returns. */
        void onFrame(byte[] data, int len, boolean keyframe);

        /** These packet sequence numbers are missing: ask the server again. */
        void onNack(long[] seqs, int count);

        /** About twice a second, on the receive thread. */
        void onTick();
    }

    public static final int PAYLOAD = 1200;
    private static final int HEADER = 16;
    private static final int MAGIC = 0x56;

    private static final long MS = 1_000_000L;
    private static final long TICK_NS = 500 * MS;
    private static final int MAX_MISSING = 512;
    /** A hole this wide is a break in the stream, not a few lost packets. */
    private static final int MAX_GAP = 256;
    private static final int MAX_ASKS = 10;
    /** A frame that took longer than this to complete counts as "late". */
    private static final long LATE_NS = 30 * MS;

    private static final class Frame {
        int id, count, got, lastLen;
        boolean key;
        long firstAt;
        byte[] data = new byte[0];
        boolean[] have = new boolean[0];

        void reset(int id, int count, boolean key, long now) {
            this.id = id;
            this.count = count;
            this.key = key;
            this.firstAt = now;
            got = 0;
            lastLen = 0;
            int need = count * PAYLOAD;
            if (data.length < need) data = new byte[Math.max(need, data.length * 2)];
            if (have.length < count) have = new boolean[Math.max(count, have.length * 2)];
            else Arrays.fill(have, 0, count, false);
        }
    }

    private DatagramSocket socket;
    private Thread thread;
    private volatile boolean running;
    private int sid;
    private Sink sink;

    private final HashMap<Integer, Frame> frames = new HashMap<>();
    private final ArrayDeque<Frame> pool = new ArrayDeque<>();
    private int nextFrame = 0;
    private boolean waitKey = true;
    private long blockedSince = 0;

    private long maxSeq = -1;
    private final long[] missSeq = new long[MAX_MISSING];
    private final long[] missFirst = new long[MAX_MISSING];
    private final long[] missAsked = new long[MAX_MISSING];
    private final int[] missAsks = new int[MAX_MISSING];
    private int missCount = 0;
    private final long[] nackOut = new long[MAX_MISSING];

    /** Smoothed time from asking for a datagram to receiving it. */
    private long srttNs = 40 * MS;
    /** How late out-of-order datagrams arrive: smoothed mean and deviation. */
    private long lateNs = 3 * MS;
    private long lateDevNs = 2 * MS;

    private volatile long packets = 0;
    private volatile long lost = 0;
    private volatile long recovered = 0;
    private volatile long reordered = 0;
    private volatile long framesOut = 0;
    private volatile long framesSkipped = 0;
    private volatile long framesLate = 0;
    private volatile long worstWaitNs = 0;
    private volatile int rttMs = 40;

    /** Binds a socket on any free port and returns that port for the hello. */
    public int open() throws IOException {
        socket = new DatagramSocket(null);
        // A keyframe is a few hundred datagrams arriving faster than they can
        // be copied out; the default buffer drops the tail of every one.
        socket.setReceiveBufferSize(4 << 20);
        socket.bind(new InetSocketAddress(0));
        socket.setSoTimeout(4);
        return socket.getLocalPort();
    }

    public void start(int sessionId, Sink sink) {
        this.sid = sessionId;
        this.sink = sink;
        running = true;
        thread = new Thread(this::loop, "vr-udp-video");
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.start();
    }

    public void close() {
        running = false;
        DatagramSocket s = socket;
        socket = null;
        if (s != null) s.close();
        Thread t = thread;
        thread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            // The caller tears the decoder down next; make sure this thread is
            // no longer in the middle of handing over a frame.
            try { t.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    public long packets() { return packets; }
    /** Datagrams that stayed missing long enough to be asked for again. */
    public long lost() { return lost; }
    /** ...and of those, how many arrived after being asked for. */
    public long recovered() { return recovered; }
    /** Datagrams that merely arrived out of order, a little late. Not losses. */
    public long reordered() { return reordered; }
    public long framesOut() { return framesOut; }
    /** Frames given up on because their datagrams never came. */
    public long framesSkipped() { return framesSkipped; }
    /** Frames that needed more than 30 ms from first datagram to complete. */
    public long framesLate() { return framesLate; }
    /** Measured ask-to-arrival time of re-sent datagrams. */
    public int rttMs() { return rttMs; }

    /** Longest first-datagram-to-complete time since the last call, in ms. */
    public int takeWorstWaitMs() {
        long w = worstWaitNs;
        worstWaitNs = 0;
        return (int) (w / MS);
    }

    // ---- timing, all derived from the measured round trip ------------------

    /**
     * How long a gap is left alone before it is treated as a loss: the usual
     * lateness of out-of-order datagrams plus four deviations.
     */
    private long askDelayNs() {
        return clamp(lateNs + 4 * lateDevNs, 4 * MS, 25 * MS);
    }

    /**
     * How long to wait before asking for the same datagram again. Never under
     * 30 ms: the server will not send one datagram twice within 15 ms, and a
     * request that arrives inside that window is simply wasted.
     */
    private long retryNs() {
        return clamp(srttNs * 3 / 2 + 5 * MS, 30 * MS, 150 * MS);
    }

    /**
     * How long a frame with a hole may hold up the ones behind it.
     *
     * Long, deliberately. Giving up on a frame does not cost one frame: every
     * later picture is built on it, so the screen then stands still until the
     * next keyframe - up to a second. A Wi-Fi link that hiccups for 50-100 ms
     * (seen on 2.4 GHz: round trip jumping from 3 ms to 54 ms) was enough to
     * trip the old 90 ms limit and turn a hitch nobody would notice into a
     * 1.5 s freeze. Waiting a quarter second or more for the re-sent
     * datagrams, then playing the backlog out quickly, is the better trade.
     */
    private long headTimeoutNs() {
        return clamp(askDelayNs() + srttNs * 6 + 200 * MS, 250 * MS, 600 * MS);
    }

    private static long clamp(long v, long lo, long hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ---- receive loop ------------------------------------------------------

    private void loop() {
        byte[] buf = new byte[HEADER + PAYLOAD + 64];
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        long lastTick = System.nanoTime();
        while (running) {
            DatagramSocket s = socket;
            if (s == null) break;
            boolean got = false;
            try {
                dp.setLength(buf.length);
                s.receive(dp);
                got = true;
            } catch (SocketTimeoutException e) {
                // nothing this time: still run the timers below
            } catch (IOException e) {
                if (running) Log.i(TAG, "receive ended: " + e.getMessage());
                break;
            }
            long now = System.nanoTime();
            try {
                if (got) onDatagram(buf, dp.getLength(), now);
                housekeeping(now);
                if (now - lastTick >= TICK_NS) {
                    lastTick = now;
                    sink.onTick();
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "receiver error", e);
            }
        }
    }

    private void onDatagram(byte[] b, int len, long now) {
        if (len <= HEADER || (b[0] & 0xFF) != MAGIC) return;
        int flags = b[1] & 0xFF;
        int psid = ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
        if (psid != sid) return;                        // a previous session's leftovers
        long seq = ((long) (b[4] & 0xFF) << 24) | ((b[5] & 0xFF) << 16)
                | ((b[6] & 0xFF) << 8) | (b[7] & 0xFF);
        int fid = ((b[8] & 0xFF) << 24) | ((b[9] & 0xFF) << 16)
                | ((b[10] & 0xFF) << 8) | (b[11] & 0xFF);
        int idx = ((b[12] & 0xFF) << 8) | (b[13] & 0xFF);
        int count = ((b[14] & 0xFF) << 8) | (b[15] & 0xFF);
        int plen = len - HEADER;
        if (count <= 0 || idx >= count || plen > PAYLOAD) return;
        if (idx < count - 1 && plen != PAYLOAD) return;
        packets++;

        // -- which datagrams never arrived? ---------------------------------
        if (seq > maxSeq) {
            long gap = seq - maxSeq - 1;
            if (gap > 0) {
                if (gap <= MAX_GAP) {
                    for (long s = maxSeq + 1; s < seq; s++) addMissing(s, now);
                } else {
                    lost += gap;                        // too many to ask for
                }
            }
            maxSeq = seq;
        } else {
            int i = findMissing(seq);
            if (i >= 0) {
                if (missAsks[i] == 0) {
                    // Never asked for: it was only late. Learn how late.
                    long sample = now - missFirst[i];
                    long err = Math.abs(sample - lateNs);
                    lateNs = (lateNs * 7 + sample) / 8;
                    lateDevNs = (lateDevNs * 3 + err) / 4;
                    reordered++;
                } else {
                    // Only a datagram asked for exactly once says how long an
                    // answer takes; after a second ask it is unclear which
                    // one this is the answer to.
                    if (missAsks[i] == 1) {
                        long sample = now - missAsked[i];
                        srttNs = (srttNs * 7 + sample) / 8;
                        rttMs = (int) (srttNs / MS);
                    }
                    recovered++;
                }
                removeMissingAt(i);
            }
        }

        // -- put the payload into its frame ---------------------------------
        boolean key = (flags & 1) != 0;
        if (waitKey) {
            if (!key || fid < nextFrame) return;
            dropBefore(fid);
            nextFrame = fid;
            waitKey = false;
            blockedSince = 0;
        }
        if (fid < nextFrame) return;                    // already shown or given up on
        if (fid - nextFrame > 600) {                    // nonsense distance: start over
            resync();
            return;
        }
        Frame f = frames.get(fid);
        if (f == null) {
            f = pool.isEmpty() ? new Frame() : pool.pop();
            f.reset(fid, count, key, now);
            frames.put(fid, f);
        }
        if (count != f.count || f.have[idx]) return;
        System.arraycopy(b, HEADER, f.data, idx * PAYLOAD, plen);
        f.have[idx] = true;
        f.got++;
        if (idx == count - 1) f.lastLen = plen;

        deliverReady(now);
    }

    /** Hands over every complete frame at the head of the line, in order. */
    private void deliverReady(long now) {
        while (true) {
            Frame f = frames.get(nextFrame);
            if (f == null || f.got < f.count) return;
            frames.remove(nextFrame);
            nextFrame++;
            blockedSince = 0;
            framesOut++;
            long wait = now - f.firstAt;
            if (wait > LATE_NS) framesLate++;
            if (wait > worstWaitNs) worstWaitNs = wait;
            try {
                sink.onFrame(f.data, (f.count - 1) * PAYLOAD + f.lastLen, f.key);
            } finally {
                recycle(f);
            }
        }
    }

    private void housekeeping(long now) {
        // -- a frame with a hole in it is holding up the line ----------------
        long headTimeout = headTimeoutNs();
        if (frames.isEmpty()) {
            blockedSince = 0;
        } else if (blockedSince == 0) {
            blockedSince = now;
        } else if (!waitKey && now - blockedSince > headTimeout) {
            framesSkipped++;
            int resume = -1;
            for (Frame f : frames.values()) {
                if (f.key && f.id > nextFrame && (resume < 0 || f.id < resume)) resume = f.id;
            }
            if (resume >= 0) {
                dropBefore(resume);
                nextFrame = resume;
                blockedSince = 0;
                deliverReady(now);
            } else {
                resync();
            }
        }

        // -- ask again for what is still missing -----------------------------
        if (missCount == 0) return;
        long retry = retryNs();
        long askDelay = askDelayNs();
        int n = 0;
        for (int i = 0; i < missCount; ) {
            if (now - missFirst[i] > headTimeout || missAsks[i] >= MAX_ASKS && now - missAsked[i] > retry) {
                removeMissingAt(i);                     // its frame is gone by now anyway
                continue;
            }
            boolean due = missAsks[i] == 0
                    ? now - missFirst[i] >= askDelay
                    : missAsks[i] < MAX_ASKS && now - missAsked[i] >= retry;
            if (due) {
                if (missAsks[i] == 0) lost++;           // only now is it a loss
                missAsked[i] = now;
                missAsks[i]++;
                nackOut[n++] = missSeq[i];
            }
            i++;
        }
        if (n > 0) sink.onNack(nackOut, n);
    }

    /** Keeps a few buffers for reuse; a keyframe-sized one is worth not reallocating. */
    private void recycle(Frame f) {
        if (pool.size() < 8) pool.push(f);
    }

    private void resync() {
        for (Frame f : frames.values()) recycle(f);
        frames.clear();
        waitKey = true;
        blockedSince = 0;
    }

    private void dropBefore(int id) {
        if (frames.isEmpty()) return;
        java.util.Iterator<java.util.Map.Entry<Integer, Frame>> it = frames.entrySet().iterator();
        while (it.hasNext()) {
            Frame f = it.next().getValue();
            if (f.id < id) {
                it.remove();
                recycle(f);
            }
        }
    }

    // ---- missing-packet list (small, so plain arrays) ----------------------

    private void addMissing(long seq, long now) {
        if (missCount >= MAX_MISSING) return;
        missSeq[missCount] = seq;
        missFirst[missCount] = now;
        missAsked[missCount] = 0;
        missAsks[missCount] = 0;                        // not asked for yet: may only be late
        missCount++;
    }

    private int findMissing(long seq) {
        for (int i = 0; i < missCount; i++) {
            if (missSeq[i] == seq) return i;
        }
        return -1;
    }

    private void removeMissingAt(int i) {
        missCount--;
        missSeq[i] = missSeq[missCount];
        missFirst[i] = missFirst[missCount];
        missAsked[i] = missAsked[missCount];
        missAsks[i] = missAsks[missCount];
    }
}
