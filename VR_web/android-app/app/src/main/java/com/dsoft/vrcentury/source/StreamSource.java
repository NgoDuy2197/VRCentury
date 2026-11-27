package com.dsoft.vrcentury.source;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import com.dsoft.vrcentury.net.PcLink;
import com.dsoft.vrcentury.net.UdpVideoReceiver;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Receives the desktop screen as H.264 and decodes it straight into the panel
 * texture with MediaCodec (hardware decoder, low latency).
 *
 * Three ways the picture can arrive, picked during the handshake:
 *
 *   UDP          whole frames reassembled by {@link UdpVideoReceiver}. The
 *                normal path against the desktop server.
 *   TCP, framed  each video packet is one complete access unit ("au":true).
 *                Used when UDP never gets through.
 *   TCP, raw     a byte stream that has to be cut at start codes - what a
 *                phone acting as the server sends. A NAL unit is only known to
 *                be complete when the next one starts, so this path is one
 *                frame behind by construction.
 *
 * The first two feed the decoder one access unit per input buffer, which is
 * also what lets the server encode several slices per picture.
 */
public class StreamSource extends SurfaceSource {

    private static final String TAG = "StreamSource";

    private static final int PKT_VIDEO = 1;
    private static final int PKT_AUDIO = 2;

    /** No datagram this long after the handshake means UDP is not getting through. */
    private static final long UDP_GRACE_MS = 4000;

    /**
     * Complete frames waiting for the decoder. Longer than one keyframe
     * interval on purpose, so that before it can ever fill up a keyframe has
     * come in and {@link #JUMP_BACKLOG} has had its chance.
     */
    private static final int DECODE_QUEUE = 90;

    /**
     * With this many frames already waiting when a keyframe arrives, the
     * backlog is thrown away and decoding continues from that keyframe.
     *
     * A keyframe needs nothing before it, so this is the one place a backlog
     * can be dropped without breaking the picture - a skip forward to "now"
     * instead of a freeze. It is what brings the stream back to live after the
     * decoder's own start-up (about 420 ms on a Snapdragon 665, during which
     * frames keep arriving) and after any stall on the link.
     */
    private static final int JUMP_BACKLOG = 12;

    /** Share of the datagrams lost, over 2 s, that counts as "the link cannot carry this". */
    private static final int BAD_LOSS_PERCENT = 8;
    private static final int MIN_AUTO_MBPS = 6;

    /** One complete access unit on its way to the decoder. */
    private static final class Au {
        byte[] data = new byte[0];
        int len;
    }

    public interface StatusListener {
        void onStatus(String status);
    }

    private final Context appCtx;
    private final PcLink link;
    private final String host;
    private final int port;
    private final int fps, mbps;
    private final boolean allowInput;

    private Thread netThread;
    private volatile MediaCodec codec;
    private volatile Surface outSurface;
    private volatile boolean running = false;
    private volatile String status = "idle";
    private StatusListener statusListener;

    private byte[] sps, pps;
    private volatile boolean needKey = false;
    private volatile boolean retryNow = false;
    private volatile boolean gazeControl = true;
    private long ptsUs = 0;
    private final long frameDurUs;
    private AudioPlayer audio;

    private volatile UdpVideoReceiver udp;
    private volatile boolean udpBroken = false;
    private volatile long connectedAt = 0;
    private volatile String transport = "";
    private volatile int droppedFrames = 0;
    private volatile WifiManager.WifiLock wifiLock;

    private final ArrayBlockingQueue<Au> decodeQueue = new ArrayBlockingQueue<>(DECODE_QUEUE);
    private final ArrayDeque<Au> auPool = new ArrayDeque<>();
    private Thread decodeThread;
    private volatile boolean decoding = false;
    /** A decoder instance created ahead of the first frame; see startDecodeThread. */
    private MediaCodec spareCodec;
    private volatile int rendered = 0;

    /** Bitrate of the running session, after the link cap and any step-down. */
    private volatile int sessionMbps = 0;
    /** Non-zero once the link proved unable to carry the bitrate asked for. */
    private volatile int autoMbps = 0;
    private volatile boolean steppingDown = false;
    private int badWindows = 0;
    private int tickCount = 0;
    private long lastP, lastL, lastR, lastFo, lastSk, lastLate, lastRe;
    private int lastRendered;

    public StreamSource(Context ctx, String host, int port, int w, int h, int fps, int mbps,
                        boolean allowInput) {
        super(w, h);
        this.appCtx = ctx == null ? null : ctx.getApplicationContext();
        this.host = host;
        this.port = port;
        this.fps = Math.max(15, fps);
        this.mbps = Math.max(2, mbps);
        this.allowInput = allowInput;
        this.frameDurUs = 1000000L / this.fps;
        this.link = new PcLink();
    }

    public PcLink link() { return link; }

    /**
     * Why there is (or is not) sound, in one line. Worth showing: WASAPI
     * loopback sends nothing at all while the PC's speakers are idle, so "no
     * data" usually means the PC is simply not playing anything - not a fault.
     */
    public String audioStatus() {
        AudioPlayer a = audio;
        PcLink.AudioInfo ai = link.audioInfo();
        if (a == null) {
            return "tieng: tat" + (ai.note.isEmpty() ? "" : " (" + ai.note + ")");
        }
        if (!a.error().isEmpty()) return "tieng LOI: " + a.error();
        if (a.live()) return "tieng: " + a.kbPerSec() + " KB/s";
        return "tieng: chua co du lieu - may tinh dang khong phat gi?";
    }

    /**
     * Which road the picture is on and how it is holding up, e.g.
     * "cap USB, UDP - mat 3 goi, lay lai 3, bo 0 khung". Empty while idle.
     */
    public String netStatus() {
        String t = transport;
        if (t.isEmpty()) return "";
        UdpVideoReceiver u = udp;
        if (u == null) {
            return t + (droppedFrames > 0 ? " - bo " + droppedFrames + " khung" : "");
        }
        return t + " - mat " + u.lost() + " goi, lay lai " + u.recovered()
                + ", bo " + (u.framesSkipped() + droppedFrames) + " khung";
    }

    public String status() { return status; }
    public void setStatusListener(StatusListener l) { statusListener = l; }

    private void setStatus(String s) {
        status = s;
        Log.i(TAG, "status: " + s);
        if (statusListener != null) statusListener.onStatus(s);
    }

    @Override
    protected void onSurfaceReady(Surface surface, int w, int h) {
        if (running) return;
        running = true;
        netThread = new Thread(() -> runNet(surface), "vr-stream");
        netThread.start();
    }

    /**
     * Connect, stream, and keep trying. The server is often started after the
     * headset is already on, and a phone that gives up after one refused
     * connection leaves the user staring at an empty panel with no way back -
     * so a failed attempt is just a status line and another try in a moment.
     */
    private void runNet(Surface surface) {
        outSurface = surface;
        acquireWifi();
        int attempt = 0;
        try {
            while (running) {
                attempt++;
                UdpVideoReceiver rx = null;
                try {
                    setStatus(attempt == 1
                            ? "dang ket noi " + host + ":" + port
                            : "thu lai lan " + attempt + " -> " + host + ":" + port);

                    int udpPort = 0;
                    if (!udpBroken) {
                        try {
                            rx = new UdpVideoReceiver();
                            udpPort = rx.open();
                        } catch (IOException e) {
                            Log.w(TAG, "no UDP socket: " + e);
                            rx = null;
                            udpPort = 0;
                        }
                    }
                    steppingDown = false;
                    sessionMbps = pickMbps();
                    link.connect(host, port, width, height, fps, sessionMbps, allowInput, udpPort);
                    connectedAt = System.currentTimeMillis();
                    needKey = false;
                    droppedFrames = 0;
                    rendered = 0;
                    resetStatWindow();

                    String road = roadName(link.route());
                    if (rx != null && link.videoUdp()) {
                        transport = road + "UDP " + sessionMbps + " Mbps";
                        udp = rx;
                        startDecodeThread();
                        rx.start(link.udpSid(), udpSink);
                    } else {
                        if (rx != null) { rx.close(); rx = null; }
                        transport = road + "TCP " + sessionMbps + " Mbps";
                    }

                    PcLink.AudioInfo ai = link.audioInfo();
                    if (ai.enabled) {
                        audio = new AudioPlayer(ai.rate, ai.channels);
                        audio.start();
                        setStatus("da ket noi (" + transport + "), co tieng (" + ai.backend + ")");
                    } else {
                        setStatus("da ket noi (" + transport + "), chi co hinh (" + ai.note + ")");
                    }
                    readStream(link.stream());
                    if (running) setStatus(endReason(rx, "mat ket noi, dang thu lai..."));
                } catch (IOException e) {
                    // Closing the link is how the UDP watchdog and the bitrate
                    // step-down end an attempt, so both show up here as a
                    // socket error.
                    if (running) setStatus(endReason(rx, "khong ket noi duoc: " + e.getMessage()));
                } finally {
                    udp = null;
                    if (rx != null) rx.close();
                    stopDecodeThread();
                    stopCodec();
                    if (audio != null) { audio.release(); audio = null; }
                    link.close("stream ended");
                    sps = null;
                    pps = null;
                    transport = "";
                }
                if (!running) break;
                // Falling back from UDP, or coming back at a lower bitrate, is
                // not a failure worth waiting out.
                if (!(udpBroken && rx != null) && !steppingDown) waitBeforeRetry();
            }
        } finally {
            releaseWifi();
        }
    }

    private String endReason(UdpVideoReceiver rx, String otherwise) {
        if (steppingDown) {
            return "duong truyen khong tai noi " + sessionMbps + " Mbps - giam con "
                    + autoMbps + " Mbps";
        }
        if (udpBroken && rx != null) return "UDP khong toi duoc dien thoai - chuyen sang TCP";
        return otherwise;
    }

    /**
     * The bitrate to ask for: what the user set, unless the Wi-Fi link plainly
     * cannot carry it. A third of the negotiated link rate is the ceiling -
     * measured on an 802.11n phone at 65 Mbps link rate, the air carried about
     * 39 Mbps of datagrams in total, and the stream needs room beside itself
     * for the sound and for re-sent packets. Not applied on the cable.
     */
    private int pickMbps() {
        int want = autoMbps > 0 ? autoMbps : mbps;
        if (appCtx == null) return want;
        try {
            if (!"wifi".equals(PcLink.routeKind(InetAddress.getByName(host)))) return want;
            WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
            WifiInfo wi = wm == null ? null : wm.getConnectionInfo();
            if (wi == null) return want;
            int speed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? wi.getRxLinkSpeedMbps() : wi.getLinkSpeed();
            if (speed <= 0) return want;
            int cap = Math.max(4, speed / 3);
            if (cap < want) {
                Log.i(TAG, "Wi-Fi link is " + speed + " Mbps: asking for " + cap
                        + " Mbps instead of " + want);
                return cap;
            }
        } catch (Exception e) {
            Log.w(TAG, "link speed: " + e);
        }
        return want;
    }

    private static String roadName(String route) {
        if ("usb".equals(route)) return "cap USB, ";
        if ("wifi".equals(route)) return "Wi-Fi, ";
        if ("hotspot".equals(route)) return "hotspot, ";
        if ("lan".equals(route)) return "mang day, ";
        return "";
    }

    /** Sleeps between attempts in short slices so stopIo() and retryNow() bite immediately. */
    private void waitBeforeRetry() {
        retryNow = false;
        for (int i = 0; i < 25 && running && !retryNow; i++) {
            try { Thread.sleep(100); } catch (InterruptedException e) { return; }
        }
    }

    /** Called from the in-headset status panel: stop waiting, reconnect right now. */
    public void retryNow() {
        retryNow = true;
        udpBroken = false;              // a manual retry gets the fast path another chance
        autoMbps = 0;                   // ...and the full bitrate
        link.close("retry requested");
    }

    // ---- video over UDP ----------------------------------------------------

    private final UdpVideoReceiver.Sink udpSink = new UdpVideoReceiver.Sink() {
        @Override public void onFrame(byte[] data, int len, boolean keyframe) {
            // Copied and queued, never decoded here: this thread also answers
            // for lost datagrams, and a decoder that takes 20 ms to accept a
            // buffer would make every such answer 20 ms late.
            if (!running) return;
            if (keyframe && decodeQueue.size() >= JUMP_BACKLOG) {
                droppedFrames += decodeQueue.size();
                clearDecodeQueue();
            }
            Au au = obtainAu(len);
            System.arraycopy(data, 0, au.data, 0, len);
            au.len = len;
            if (!decodeQueue.offer(au)) {
                // The decoder is not keeping up. Frames build on each other,
                // so the backlog cannot be thinned out - it goes, and the
                // picture resumes at the next keyframe instead of running late.
                droppedFrames += decodeQueue.size() + 1;
                clearDecodeQueue();
                recycleAu(au);
                needKey = true;
            }
        }

        @Override public void onNack(long[] seqs, int count) {
            link.sendNack(seqs, count);
        }

        @Override public void onTick() {
            // The heartbeat: with the picture on UDP the server has no other
            // way to learn that this phone is still there.
            link.sendPing();
            UdpVideoReceiver u = udp;
            if (u != null && u.packets() == 0 && connectedAt > 0
                    && System.currentTimeMillis() - connectedAt > UDP_GRACE_MS) {
                // Connected, yet not one datagram: something between the two
                // machines drops UDP. Say so and take the road that works.
                udpBroken = true;
                link.close("no UDP video arrived");
                return;
            }
            if (u != null && (++tickCount & 3) == 0) statWindow(u);
        }
    };

    private void resetStatWindow() {
        lastP = lastL = lastR = lastFo = lastSk = lastLate = lastRe = 0;
        lastRendered = 0;
        badWindows = 0;
        tickCount = 0;
    }

    /**
     * Every 2 s: one log line saying how the link is doing, and the decision
     * whether it can carry this bitrate at all. Sustained loss, or frames
     * being given up on window after window, means it cannot; asking for lost
     * datagrams again only adds to a link that is already full, so the cure is
     * a smaller stream - reconnect at two thirds.
     *
     * "Loss" here is datagrams that had to be asked for. The ones that merely
     * arrive a few milliseconds out of order are counted apart ("den tre"):
     * on Wi-Fi that is one in ten at any bitrate and says nothing about
     * whether the link is full.
     */
    private void statWindow(UdpVideoReceiver u) {
        long p = u.packets(), l = u.lost(), r = u.recovered();
        long fo = u.framesOut(), sk = u.framesSkipped(), late = u.framesLate();
        long re = u.reordered();
        int rend = rendered;
        long dp = p - lastP, dl = l - lastL, dsk = sk - lastSk;
        int lossPct = (int) (dl * 100 / Math.max(1, dp + dl));
        Log.i(TAG, "stat 2s: " + dp + " goi, den tre " + (re - lastRe) + ", mat " + dl
                + " (" + lossPct + "%), lay lai " + (r - lastR)
                + " | khung nhan " + (fo - lastFo) + ", cham>30ms " + (late - lastLate)
                + ", bo " + dsk + ", cho lau nhat " + u.takeWorstWaitMs() + " ms"
                + " | khu hoi " + u.rttMs() + " ms | hang doi giai ma " + decodeQueue.size()
                + ", hien " + (rend - lastRendered) + " khung, decoder bo " + droppedFrames
                + " | " + sessionMbps + " Mbps");
        lastP = p; lastL = l; lastR = r; lastFo = fo; lastSk = sk; lastLate = late; lastRe = re;
        lastRendered = rend;

        if (dp + dl < 200) return;                          // too little traffic to judge
        if (lossPct >= BAD_LOSS_PERCENT || dsk >= 3) badWindows++;
        else if (badWindows > 0) badWindows--;
        if (badWindows >= 3 && sessionMbps > MIN_AUTO_MBPS) {
            autoMbps = Math.max(MIN_AUTO_MBPS, sessionMbps * 2 / 3);
            steppingDown = true;
            link.close("link cannot carry " + sessionMbps + " Mbps");
        }
    }

    // ---- decode thread -------------------------------------------------------

    private Au obtainAu(int len) {
        Au au;
        synchronized (auPool) { au = auPool.isEmpty() ? new Au() : auPool.pop(); }
        if (au.data.length < len) au.data = new byte[Math.max(len, au.data.length * 2)];
        return au;
    }

    private void recycleAu(Au au) {
        synchronized (auPool) { if (auPool.size() < DECODE_QUEUE + 2) auPool.push(au); }
    }

    private void clearDecodeQueue() {
        Au au;
        while ((au = decodeQueue.poll()) != null) recycleAu(au);
    }

    private void startDecodeThread() {
        clearDecodeQueue();
        decoding = true;
        decodeThread = new Thread(() -> {
            // Creating the decoder is the slow half of starting it (about
            // 270 ms of the 420), and it needs nothing from the stream - so it
            // is done now, while the server is still starting its capture,
            // rather than when the first keyframe is already waiting.
            try {
                spareCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            } catch (Exception e) {
                spareCodec = null;
            }
            while (decoding) {
                Au au;
                try {
                    au = decodeQueue.poll(100, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (au == null) continue;
                try {
                    if (decoding) onAccessUnit(au.data, 0, au.len);
                } finally {
                    recycleAu(au);
                }
            }
        }, "vr-stream-decode");
        decodeThread.setPriority(Thread.MAX_PRIORITY - 1);
        decodeThread.start();
    }

    /** Stops the feeder and waits for it, so the decoder can be torn down safely. */
    private void stopDecodeThread() {
        decoding = false;
        Thread t = decodeThread;
        decodeThread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try { t.join(700); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        clearDecodeQueue();
        MediaCodec spare = spareCodec;
        spareCodec = null;
        if (spare != null) {
            try { spare.release(); } catch (Exception ignored) { }
        }
    }

    // ---- TCP: sound always, video when it is not on UDP --------------------

    /**
     * Reads the framed transport: [1 byte type][4 byte BE length][payload].
     * Sound goes to AudioTrack. Video is either a complete access unit per
     * packet, or (older servers, a phone acting as server) a raw byte stream
     * that has to be cut at start codes.
     */
    private void readStream(InputStream in) throws IOException {
        byte[] header = new byte[5];
        byte[] payload = new byte[1 << 16];
        byte[] acc = new byte[1 << 20];
        int accLen = 0;
        final boolean whole = link.wholeFrames();

        while (running) {
            if (!readFully(in, header, 5)) break;
            int type = header[0] & 0xFF;
            int len = ((header[1] & 0xFF) << 24) | ((header[2] & 0xFF) << 16)
                    | ((header[3] & 0xFF) << 8) | (header[4] & 0xFF);
            if (len < 0 || len > (1 << 24)) {
                setStatus("bad packet length " + len);
                break;
            }
            if (payload.length < len) payload = new byte[len];
            if (!readFully(in, payload, len)) break;

            if (type == PKT_AUDIO) {
                AudioPlayer a = audio;
                if (a != null) a.enqueue(payload, len);
                continue;
            }
            if (type != PKT_VIDEO) continue;

            if (whole) {
                onAccessUnit(payload, 0, len);
                continue;
            }

            if (accLen + len > acc.length) {
                byte[] bigger = new byte[Math.max(acc.length * 2, accLen + len)];
                System.arraycopy(acc, 0, bigger, 0, accLen);
                acc = bigger;
            }
            System.arraycopy(payload, 0, acc, accLen, len);
            accLen += len;

            int consumed = 0;
            while (true) {
                int start = findStartCode(acc, consumed, accLen);
                if (start < 0) break;
                int scLen = startCodeLen(acc, start);
                int next = findStartCode(acc, start + scLen, accLen);
                if (next < 0) break;                       // NAL not complete yet
                handleNal(acc, start, next - start, scLen);
                consumed = next;
            }
            if (consumed > 0) {
                System.arraycopy(acc, consumed, acc, 0, accLen - consumed);
                accLen -= consumed;
            }
        }
    }

    private boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static int findStartCode(byte[] b, int from, int end) {
        for (int i = Math.max(0, from); i + 3 < end; i++) {
            if (b[i] == 0 && b[i + 1] == 0) {
                if (b[i + 2] == 1) return i;
                if (b[i + 2] == 0 && b[i + 3] == 1) return i;
            }
        }
        return -1;
    }

    private static int startCodeLen(byte[] b, int i) {
        return (b[i + 2] == 1) ? 3 : 4;
    }

    // ---- decoding ----------------------------------------------------------

    /**
     * One complete picture: every NAL unit of it, start codes included. Only
     * the front is looked at - parameter sets and SEI come before the first
     * slice, so the scan stops there and costs nothing on an ordinary frame.
     */
    private synchronized void onAccessUnit(byte[] d, int off, int len) {
        if (!running) return;
        int end = off + len;
        boolean key = false;
        int pos = findStartCode(d, off, end);
        while (pos >= 0) {
            int sc = startCodeLen(d, pos);
            if (pos + sc >= end) break;
            int type = d[pos + sc] & 0x1F;
            if (type == 5) { key = true; break; }
            if (type == 1) break;
            if (type != 7 && type != 8) {                   // SEI, AUD: keep looking
                pos = findStartCode(d, pos + sc, end);
                continue;
            }
            int next = findStartCode(d, pos + sc, end);
            int nalEnd = next < 0 ? end : next;
            byte[] copy = new byte[nalEnd - pos];
            System.arraycopy(d, pos, copy, 0, copy.length);
            if (type == 7) sps = copy; else pps = copy;
            pos = next;
        }

        if (codec == null) {
            if (!key || sps == null || pps == null) return; // cannot start mid-stream
            startCodec();
            if (codec == null) return;
        }
        if (needKey) {
            if (!key) return;
            needKey = false;
        }
        // Patient on purpose. A decoder that has just started can sit on its
        // first buffers for well over 100 ms; giving up after 60 ms threw one
        // frame away during exactly that and cost every session a freeze until
        // the next keyframe. Frames wait in the queue meanwhile, and the queue
        // overflowing is what says the decoder has really fallen behind.
        boolean fed = false;
        for (int tries = 0; tries < 30 && running && !fed; tries++) {
            int r = feedOnce(d, off, len, key, 20000);
            if (r > 0) fed = true;
            else if (r < 0) break;                          // decoder gone or buffer too small
        }
        if (!fed) {
            // Everything after a missing picture is built on that picture, so
            // skip ahead to a clean one.
            needKey = true;
            droppedFrames++;
        }
    }

    /** Raw-stream path: one NAL unit at a time, as before. */
    private synchronized void handleNal(byte[] data, int off, int len, int scLen) {
        int type = data[off + scLen] & 0x1F;

        if (type == 7) {                                    // SPS
            sps = new byte[len];
            System.arraycopy(data, off, sps, 0, len);
            return;
        }
        if (type == 8) {                                    // PPS
            pps = new byte[len];
            System.arraycopy(data, off, pps, 0, len);
            if (codec == null) startCodec();
            return;
        }
        if (codec == null) return;                          // wait for SPS/PPS
        feedOnce(data, off, len, type == 5, 10000);
    }

    private void startCodec() {
        Surface surface = outSurface;
        if (sps == null || pps == null || surface == null) return;
        // First with every vendor's own "decode now, do not queue" switch; a
        // decoder that chokes on a key it does not know gets the plain format.
        for (int pass = 0; pass < 2 && codec == null; pass++) {
            MediaCodec c = null;
            try {
                MediaFormat fmt = buildFormat(pass == 0);
                c = spareCodec;
                spareCodec = null;
                if (c == null) c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                c.configure(fmt, surface, null, 0);
                c.start();
                codec = c;
                setStatus("dang giai ma (" + transport + ")");
                startOutputPump(c);
            } catch (Exception e) {
                Log.w(TAG, "decoder start failed (pass " + pass + "): " + e);
                if (c != null) {
                    try { c.release(); } catch (Exception ignored) { }
                }
                if (pass == 1) setStatus("decoder failed: " + e.getMessage());
            }
        }
    }

    private MediaFormat buildFormat(boolean vendorKeys) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        // Whole keyframes go in as one buffer now, so it has to be big enough.
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 << 20);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);   // realtime
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        if (vendorKeys) {
            // The pre-Android-11 spellings of KEY_LOW_LATENCY, one per chipset
            // family. A decoder ignores the ones that are not its own.
            fmt.setInteger("vendor.qti-ext-dec-low-latency.enable", 1);
            fmt.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1);
            fmt.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1);
            fmt.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1);
            fmt.setInteger("vendor.low-latency.enable", 1);
        }
        return fmt;
    }

    /**
     * @return 1 when the decoder took the buffer, 0 when it had no input slot
     *         free within the timeout (worth trying again), -1 when it cannot
     *         take this buffer at all.
     */
    private int feedOnce(byte[] data, int off, int len, boolean keyframe, long timeoutUs) {
        MediaCodec c = codec;
        if (c == null) return -1;
        try {
            int idx = c.dequeueInputBuffer(timeoutUs);
            if (idx < 0) return 0;
            ByteBuffer bb = c.getInputBuffer(idx);
            if (bb == null || bb.capacity() < len) {
                c.queueInputBuffer(idx, 0, 0, ptsUs, 0);   // hand the buffer back empty
                return -1;
            }
            bb.clear();
            bb.put(data, off, len);
            ptsUs += frameDurUs;
            c.queueInputBuffer(idx, 0, len, ptsUs,
                    keyframe ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            return 1;
        } catch (IllegalStateException e) {
            if (running) setStatus("decoder lost: " + e.getMessage());
            stopCodec();
            return -1;
        }
    }

    private void startOutputPump(final MediaCodec c) {
        Thread t = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running && codec == c) {
                try {
                    int idx = c.dequeueOutputBuffer(info, 20000);
                    if (idx >= 0) {
                        c.releaseOutputBuffer(idx, true);   // render to the panel surface
                        rendered++;
                    }
                } catch (IllegalStateException e) {
                    break;
                } catch (Exception e) {
                    break;
                }
            }
        }, "vr-stream-out");
        t.setDaemon(true);
        t.start();
    }

    private void stopCodec() {
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) { }
            try { c.release(); } catch (Exception ignored) { }
        }
    }

    // ---- Wi-Fi power saving --------------------------------------------------

    /**
     * Keeps the Wi-Fi radio out of power-save while streaming. In power-save
     * the radio sleeps between beacons and the access point holds packets back
     * until it wakes - tens of milliseconds added to frames at random. This is
     * a no-op on the cable, where there is no radio in the path.
     */
    private void acquireWifi() {
        if (appCtx == null || wifiLock != null) return;
        try {
            WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            WifiManager.WifiLock l = wm.createWifiLock(mode, "vrcentury:stream");
            l.setReferenceCounted(false);
            l.acquire();
            wifiLock = l;
        } catch (Exception e) {
            Log.w(TAG, "wifi lock: " + e);
        }
    }

    private void releaseWifi() {
        WifiManager.WifiLock l = wifiLock;
        wifiLock = null;
        if (l != null) {
            try { if (l.isHeld()) l.release(); } catch (Exception ignored) { }
        }
    }

    // ---- input ---------------------------------------------------------------

    /**
     * Turns the gaze into desktop mouse input, or leaves the desktop alone.
     * Switched off, the phone is a screen and nothing else - which is what you
     * want when you are sitting at the PC using its own mouse.
     */
    public void setGazeControl(boolean on) { gazeControl = on; }
    public boolean gazeControl() { return gazeControl; }

    /** Maps a gaze hit on the panel to an absolute mouse position on the desktop. */
    @Override
    public void onGaze(float u, float v, int action) {
        if (!gazeControl || !link.isConnected()) return;
        link.sendMouseAbs(u, v);
        if (action == GAZE_CLICK) {
            link.sendMouseButton(1, true);
            link.sendMouseButton(1, false);
        }
    }

    @Override
    public void onScroll(float dx, float dy) {
        if (gazeControl && link.isConnected()) link.sendWheel((int) -dy);
    }

    /**
     * Drops the socket, decoder and threads without touching GL. The activity
     * calls this the moment it goes away: if the connection were left open the
     * desktop server would still consider the phone connected and refuse the
     * next session, which showed up as a black screen on re-entry.
     */
    @Override
    public void stopIo() {
        running = false;
        UdpVideoReceiver u = udp;
        udp = null;
        if (u != null) u.close();
        link.close("client stopped");
        stopCodec();
        if (audio != null) { audio.release(); audio = null; }
        if (netThread != null) { netThread.interrupt(); netThread = null; }
        releaseWifi();
    }

    @Override
    public void release() {
        stopIo();
        super.release();
    }
}
