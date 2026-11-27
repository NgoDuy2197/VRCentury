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
 * hole in it, for at most {@link #HEAD_TIMEOUT_NS}, while the missing datagrams
 * are asked for again by number. If they do not come, that frame is abandoned
 * and the picture resumes at the next keyframe.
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

    /** How long a frame with a hole may hold up the ones behind it. */
    private static final long HEAD_TIMEOUT_NS = 60_000_000L;
    private static final long NACK_RETRY_NS = 8_000_000L;
    private static final long NACK_FORGET_NS = 120_000_000L;
    private static final long TICK_NS = 500_000_000L;
    private static final int MAX_MISSING = 256;

    private static final class Frame {
        int id, count, got, lastLen;
        boolean key;
        byte[] data = new byte[0];
        boolean[] have = new boolean[0];

        void reset(int id, int count, boolean key) {
            this.id = id;
            this.count = count;
            this.key = key;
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
    private int missCount = 0;
    private final long[] nackOut = new long[MAX_MISSING];

    private volatile long packets = 0;
    private volatile long lost = 0;
    private volatile long recovered = 0;
    private volatile long framesOut = 0;
    private volatile long framesSkipped = 0;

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
            // no longer in the middle of feeding it a frame.
            try { t.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    public long packets() { return packets; }
    public long lost() { return lost; }
    public long recovered() { return recovered; }
    public long framesSkipped() { return framesSkipped; }
    public long framesOut() { return framesOut; }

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
                lost += gap;
                // A gap this wide is not a few lost packets, it is a break in
                // the stream; asking for all of it again would only add load.
                if (gap <= 96) {
                    for (long s = maxSeq + 1; s < seq; s++) addMissing(s, now);
                }
            }
            maxSeq = seq;
        } else if (removeMissing(seq)) {
            recovered++;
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
            f.reset(fid, count, key);
            frames.put(fid, f);
        }
        if (count != f.count || f.have[idx]) return;
        System.arraycopy(b, HEADER, f.data, idx * PAYLOAD, plen);
        f.have[idx] = true;
        f.got++;
        if (idx == count - 1) f.lastLen = plen;

        deliverReady();
    }

    /** Hands over every complete frame at the head of the line, in order. */
    private void deliverReady() {
        while (true) {
            Frame f = frames.get(nextFrame);
            if (f == null || f.got < f.count) return;
            frames.remove(nextFrame);
            nextFrame++;
            blockedSince = 0;
            framesOut++;
            try {
                sink.onFrame(f.data, (f.count - 1) * PAYLOAD + f.lastLen, f.key);
            } finally {
                recycle(f);
            }
        }
    }

    private void housekeeping(long now) {
        // -- a frame with a hole in it is holding up the line ----------------
        if (frames.isEmpty()) {
            blockedSince = 0;
        } else if (blockedSince == 0) {
            blockedSince = now;
        } else if (!waitKey && now - blockedSince > HEAD_TIMEOUT_NS) {
            framesSkipped++;
            int resume = -1;
            for (Frame f : frames.values()) {
                if (f.key && f.id > nextFrame && (resume < 0 || f.id < resume)) resume = f.id;
            }
            if (resume >= 0) {
                dropBefore(resume);
                nextFrame = resume;
                blockedSince = 0;
                deliverReady();
            } else {
                resync();
            }
        }

        // -- ask again for what is still missing -----------------------------
        if (missCount == 0) return;
        int n = 0;
        for (int i = 0; i < missCount; ) {
            if (now - missFirst[i] > NACK_FORGET_NS) {
                removeMissingAt(i);
                continue;
            }
            if (now - missAsked[i] >= NACK_RETRY_NS) {
                missAsked[i] = now;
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

    // ---- missing-packet list (tiny, so plain arrays) -----------------------

    private void addMissing(long seq, long now) {
        if (missCount >= MAX_MISSING) return;
        missSeq[missCount] = seq;
        missFirst[missCount] = now;
        missAsked[missCount] = 0;                       // due immediately
        missCount++;
    }

    private boolean removeMissing(long seq) {
        for (int i = 0; i < missCount; i++) {
            if (missSeq[i] == seq) {
                removeMissingAt(i);
                return true;
            }
        }
        return false;
    }

    private void removeMissingAt(int i) {
        missCount--;
        missSeq[i] = missSeq[missCount];
        missFirst[i] = missFirst[missCount];
        missAsked[i] = missAsked[missCount];
    }
}
