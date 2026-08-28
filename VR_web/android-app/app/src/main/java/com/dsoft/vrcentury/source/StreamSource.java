package com.dsoft.vrcentury.source;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import com.dsoft.vrcentury.net.PcLink;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Receives the desktop screen as an H.264 Annex-B stream and decodes it straight
 * into the panel texture with MediaCodec (hardware decoder, low latency).
 */
public class StreamSource extends SurfaceSource {

    private static final String TAG = "StreamSource";

    private static final int PKT_VIDEO = 1;
    private static final int PKT_AUDIO = 2;

    public interface StatusListener {
        void onStatus(String status);
    }

    private final PcLink link;
    private final String host;
    private final int port;
    private final int fps, mbps;
    private final boolean allowInput;

    private Thread netThread;
    private MediaCodec codec;
    private volatile boolean running = false;
    private volatile String status = "idle";
    private StatusListener statusListener;

    private byte[] sps, pps;
    private volatile boolean retryNow = false;
    private volatile boolean gazeControl = true;
    private long ptsUs = 0;
    private final long frameDurUs;
    private AudioPlayer audio;

    public StreamSource(String host, int port, int w, int h, int fps, int mbps, boolean allowInput) {
        super(w, h);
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
        int attempt = 0;
        while (running) {
            attempt++;
            try {
                setStatus(attempt == 1
                        ? "dang ket noi " + host + ":" + port
                        : "thu lai lan " + attempt + " -> " + host + ":" + port);
                link.connect(host, port, width, height, fps, mbps, allowInput);

                PcLink.AudioInfo ai = link.audioInfo();
                if (ai.enabled) {
                    audio = new AudioPlayer(ai.rate, ai.channels);
                    audio.start();
                    setStatus("da ket noi, co tieng (" + ai.backend + ")");
                } else {
                    setStatus("da ket noi, chi co hinh (" + ai.note + ")");
                }
                readStream(link.stream(), surface);
                if (running) setStatus("mat ket noi, dang thu lai...");
            } catch (IOException e) {
                if (running) setStatus("khong ket noi duoc: " + e.getMessage());
            } finally {
                stopCodec();
                if (audio != null) { audio.release(); audio = null; }
                link.close("stream ended");
                sps = null;
                pps = null;
            }
            if (!running) break;
            waitBeforeRetry();
        }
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
        link.close("retry requested");
    }

    /**
     * Reads the framed transport: [1 byte type][4 byte BE length][payload].
     * Video payload is appended to the Annex-B splitter, audio goes to AudioTrack.
     */
    private void readStream(InputStream in, Surface surface) throws IOException {
        byte[] header = new byte[5];
        byte[] payload = new byte[1 << 16];
        byte[] acc = new byte[1 << 20];
        int accLen = 0;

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
                if (audio != null) audio.enqueue(payload, len);
                continue;
            }
            if (type != PKT_VIDEO) continue;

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
                handleNal(acc, start, next - start, scLen, surface);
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

    private void handleNal(byte[] data, int off, int len, int scLen, Surface surface) {
        int type = data[off + scLen] & 0x1F;

        if (type == 7) {                                    // SPS
            sps = new byte[len];
            System.arraycopy(data, off, sps, 0, len);
            return;
        }
        if (type == 8) {                                    // PPS
            pps = new byte[len];
            System.arraycopy(data, off, pps, 0, len);
            if (codec == null) startCodec(surface);
            return;
        }
        if (codec == null) return;                          // wait for SPS/PPS
        feed(data, off, len, type == 5);
    }

    private void startCodec(Surface surface) {
        if (sps == null || pps == null) return;
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);   // realtime
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(fmt, surface, null, 0);
            codec.start();
            setStatus("decoding");
            startOutputPump();
        } catch (Exception e) {
            setStatus("decoder failed: " + e.getMessage());
            codec = null;
        }
    }

    private void feed(byte[] data, int off, int len, boolean keyframe) {
        try {
            int idx = codec.dequeueInputBuffer(10000);
            if (idx < 0) return;
            ByteBuffer bb = codec.getInputBuffer(idx);
            if (bb == null) return;
            bb.clear();
            if (bb.remaining() < len) return;
            bb.put(data, off, len);
            ptsUs += frameDurUs;
            codec.queueInputBuffer(idx, 0, len, ptsUs,
                    keyframe ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        } catch (IllegalStateException e) {
            setStatus("decoder lost: " + e.getMessage());
            stopCodec();
        }
    }

    private void startOutputPump() {
        Thread t = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running && codec != null) {
                try {
                    int idx = codec.dequeueOutputBuffer(info, 20000);
                    if (idx >= 0) {
                        codec.releaseOutputBuffer(idx, true);   // render to the panel surface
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
        link.close("client stopped");
        stopCodec();
        if (audio != null) { audio.release(); audio = null; }
        if (netThread != null) { netThread.interrupt(); netThread = null; }
    }

    @Override
    public void release() {
        stopIo();
        super.release();
    }
}
