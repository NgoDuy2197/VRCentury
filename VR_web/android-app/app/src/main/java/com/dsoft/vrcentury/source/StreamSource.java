package com.dsoft.vrcentury.source;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import com.dsoft.vrcentury.net.PcLink;
import com.dsoft.vrcentury.net.UdpVideoReceiver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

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
    private boolean needKey = false;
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
                    link.connect(host, port, width, height, fps, mbps, allowInput, udpPort);
                    connectedAt = System.currentTimeMillis();
                    needKey = false;
                    droppedFrames = 0;

                    String road = roadName(link.route());
                    if (rx != null && link.videoUdp()) {
                        transport = road + "UDP";
                        udp = rx;
                        rx.start(link.udpSid(), udpSink);
                    } else {
                        if (rx != null) { rx.close(); rx = null; }
                        transport = road + "TCP";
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
                    if (running) {
                        setStatus(udpBroken && rx != null
                                ? "UDP khong toi duoc dien thoai - chuyen sang TCP"
                                : "mat ket noi, dang thu lai...");
                    }
                } catch (IOException e) {
                    if (running) {
                        // Closing the link is how the UDP watchdog ends the
                        // attempt, so that shows up here as a socket error.
                        setStatus(udpBroken && rx != null
                                ? "UDP khong toi duoc dien thoai - chuyen sang TCP"
                                : "khong ket noi duoc: " + e.getMessage());
                    }
                } finally {
                    udp = null;
                    if (rx != null) rx.close();
                    stopCodec();
                    if (audio != null) { audio.release(); audio = null; }
                    link.close("stream ended");
                    sps = null;
                    pps = null;
                    transport = "";
                }
                if (!running) break;
                // Falling back from UDP is not a failure worth waiting out.
                if (!(udpBroken && rx != null)) waitBeforeRetry();
            }
        } finally {
            releaseWifi();
        }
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
        link.close("retry requested");
    }

    // ---- video over UDP ----------------------------------------------------

    private final UdpVideoReceiver.Sink udpSink = new UdpVideoReceiver.Sink() {
        @Override public void onFrame(byte[] data, int len, boolean keyframe) {
            if (running) onAccessUnit(data, 0, len);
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
            }
        }
    };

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
        if (!feed(d, off, len, key, key ? 50000 : 20000)) {
            // The decoder would not take it. Everything after a missing
            // picture is built on that picture, so skip ahead to a clean one.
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
        feed(data, off, len, type == 5, 10000);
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
                c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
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

    /** @return false when the decoder did not accept the buffer. */
    private boolean feed(byte[] data, int off, int len, boolean keyframe, long timeoutUs) {
        MediaCodec c = codec;
        if (c == null) return false;
        try {
            int idx = c.dequeueInputBuffer(timeoutUs);
            if (idx < 0) return false;
            ByteBuffer bb = c.getInputBuffer(idx);
            if (bb == null || bb.capacity() < len) {
                c.queueInputBuffer(idx, 0, 0, ptsUs, 0);   // hand the buffer back empty
                return false;
            }
            bb.clear();
            bb.put(data, off, len);
            ptsUs += frameDurUs;
            c.queueInputBuffer(idx, 0, len, ptsUs,
                    keyframe ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            return true;
        } catch (IllegalStateException e) {
            setStatus("decoder lost: " + e.getMessage());
            stopCodec();
            return false;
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
