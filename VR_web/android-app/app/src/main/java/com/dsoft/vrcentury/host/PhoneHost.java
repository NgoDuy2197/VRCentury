package com.dsoft.vrcentury.host;

import android.annotation.TargetApi;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import com.dsoft.vrcentury.net.PcLink;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The phone playing the part the desktop normally plays: it captures its own
 * screen with MediaProjection, encodes H.264 in hardware and speaks exactly the
 * wire protocol of {@code pc-server/server.py}, so any VR Century client can
 * connect to it without knowing the difference.
 *
 *   client -> host : one JSON line (hello), then [4-byte length][json] control frames
 *   host -> client : one JSON line (reply), then [1 byte type][4 byte length][payload]
 *                      type 1 = H.264 Annex-B, type 2 = PCM s16le
 *   discovery      : answers UDP "VRCENTURY?" on port 47811
 *
 * One encoder feeds every viewer: the first client picks the resolution (within
 * the caps set on this phone) and later ones join the running stream and get a
 * fresh keyframe on arrival. A phone cannot run several screen encoders at a
 * sane frame rate, so sharing one is the only honest design here.
 *
 * Input injection is NOT supported - Android gives an app no way to move the
 * pointer of other apps - so the handshake answers {@code "input":false} and the
 * control channel is only drained.
 */
public class PhoneHost {

    private static final String TAG = "PhoneHost";

    public static final int DEFAULT_PORT = 47810;
    public static final int DISCOVERY_PORT = 47811;

    private static final int PKT_VIDEO = 1;
    private static final int PKT_AUDIO = 2;

    public static final int AUDIO_OFF = 0;
    public static final int AUDIO_INTERNAL = 1;
    public static final int AUDIO_MIC = 2;

    /** A few seconds of slack before a slow viewer starts losing frames. */
    private static final int QUEUE_CAPACITY = 240;

    private static final int AUDIO_RATE = 48000;

    public static class Config {
        public int port = DEFAULT_PORT;
        public int maxW = 1280;
        public int maxH = 720;
        public int fps = 30;
        public int mbps = 8;
        public int audioMode = AUDIO_INTERNAL;
        public String name = Build.MODEL;
    }

    public interface Listener {
        void onHostChanged(String status, int clients);
    }

    private final Context ctx;
    private final MediaProjection projection;
    private final Config cfg;
    private volatile Listener listener;

    private ServerSocket server;
    private DatagramSocket discovery;
    private volatile boolean running = false;
    private volatile String status = "chua chay";

    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();

    // ---- capture state, guarded by captureLock -----------------------------
    private final Object captureLock = new Object();
    private volatile boolean capturing = false;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private VirtualDisplay display;
    private volatile byte[] csd;                       // SPS+PPS, Annex-B
    private int curW, curH, curFps, curMbps;

    private AudioRecord audioRec;
    private volatile boolean audioOn = false;
    private int audioCh = 2;
    private String audioBackend = "none";
    private String audioNote = "";

    public PhoneHost(Context ctx, MediaProjection projection, Config cfg) {
        this.ctx = ctx.getApplicationContext();
        this.projection = projection;
        this.cfg = cfg;
    }

    public void setListener(Listener l) { listener = l; }
    public String status() { return status; }
    public int clientCount() { return clients.size(); }
    public boolean isRunning() { return running; }
    public int port() { return cfg.port; }

    /** "1280x720 @30fps ..." once someone is watching, empty otherwise. */
    public String streamInfo() {
        synchronized (captureLock) {
            if (!capturing) return "";
            return curW + "x" + curH + " @" + curFps + "fps, " + curMbps + " Mbps"
                    + (audioOn ? ", tieng: " + audioBackend : ", khong tieng");
        }
    }

    // ---- lifecycle ---------------------------------------------------------

    public void start() throws IOException {
        if (running) return;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(cfg.port));
        running = true;
        Thread t = new Thread(this::acceptLoop, "vr-host-accept");
        t.setDaemon(true);
        t.start();
        startDiscovery();
        setStatus("dang cho may khac ket noi (cong " + cfg.port + ")");
    }

    public void stop() {
        if (!running) return;
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        server = null;
        if (discovery != null) { discovery.close(); discovery = null; }
        for (Client c : clients) c.close("host stopped");
        clients.clear();
        synchronized (captureLock) { stopCaptureLocked(); }
        setStatus("da dung");
    }

    private void setStatus(String s) {
        status = s;
        Log.i(TAG, s);
        Listener l = listener;
        if (l != null) l.onHostChanged(s, clients.size());
    }

    // ---- accept ------------------------------------------------------------

    private void acceptLoop() {
        while (running) {
            Socket sock;
            try {
                sock = server.accept();
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept failed: " + e);
                break;
            }
            Thread t = new Thread(() -> serve(sock), "vr-host-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private void serve(Socket sock) {
        Client client = null;
        String peer = sock.getInetAddress().getHostAddress();
        try {
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(10000);
            InputStream in = sock.getInputStream();
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 64 * 1024);

            String hello = readLine(in);
            if (hello == null) throw new IOException("no handshake");
            sock.setSoTimeout(0);

            int wantW = PcLink.jsonInt(hello, "w", 1280);
            int wantH = PcLink.jsonInt(hello, "h", 720);
            int wantFps = PcLink.jsonInt(hello, "fps", 30);
            int wantMbps = PcLink.jsonInt(hello, "mbps", 8);
            boolean wantAudio = !hello.contains("\"audio\":false");

            String reply;
            synchronized (captureLock) {
                if (!capturing) startCaptureLocked(wantW, wantH, wantFps, wantMbps, wantAudio);
                if (!capturing) {
                    out.write(("{\"ok\":false,\"error\":\"" + escape(status) + "\"}\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                reply = "{\"ok\":true,\"w\":" + curW + ",\"h\":" + curH + ",\"fps\":" + curFps
                        + ",\"framed\":true,\"input\":false"
                        + ",\"audio_on\":" + (audioOn && wantAudio)
                        + ",\"audio_rate\":" + AUDIO_RATE
                        + ",\"audio_ch\":" + audioCh
                        + ",\"audio_backend\":\"" + audioBackend + "\""
                        + ",\"audio_note\":\"" + escape(audioNote) + "\"}\n";
            }
            out.write(reply.getBytes(StandardCharsets.UTF_8));
            out.flush();

            client = new Client(sock, out, peer, wantAudio);
            clients.add(client);
            client.start();
            setStatus("dang phat cho " + clients.size() + " may");

            byte[] header = csd;
            if (header != null) client.enqueue(frame(PKT_VIDEO, header, header.length), false);
            requestKeyFrame();

            drainControl(in);
        } catch (IOException e) {
            Log.i(TAG, "client " + peer + " ended: " + e.getMessage());
        } finally {
            if (client != null) {
                clients.remove(client);
                client.close("gone");
            }
            try { sock.close(); } catch (IOException ignored) { }
            synchronized (captureLock) {
                if (clients.isEmpty()) stopCaptureLocked();
            }
            if (running) {
                setStatus(clients.isEmpty()
                        ? "dang cho may khac ket noi (cong " + cfg.port + ")"
                        : "dang phat cho " + clients.size() + " may");
            }
        }
    }

    /**
     * Reads the client's control frames and throws them away. Nothing here can
     * act on them, but the socket still has to be drained or the client's writes
     * would block once the kernel buffer fills.
     */
    private void drainControl(InputStream in) throws IOException {
        byte[] head = new byte[4];
        byte[] body = new byte[4096];
        while (running) {
            if (!readFully(in, head, 4)) return;
            int len = ((head[0] & 0xFF) << 24) | ((head[1] & 0xFF) << 16)
                    | ((head[2] & 0xFF) << 8) | (head[3] & 0xFF);
            if (len < 0 || len > (1 << 20)) return;
            if (body.length < len) body = new byte[len];
            if (!readFully(in, body, len)) return;
        }
    }

    // ---- capture -----------------------------------------------------------

    private void startCaptureLocked(int w, int h, int fps, int mbps, boolean wantAudio) {
        curW = even(clamp(w, 320, cfg.maxW));
        curH = even(clamp(h, 240, cfg.maxH));
        curFps = clamp(fps, 15, cfg.fps);
        curMbps = clamp(mbps, 1, cfg.mbps);

        startAudioLocked(wantAudio);

        try {
            MediaFormat fmt = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, curW, curH);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, curMbps * 1000000);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, curFps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            // A still screen produces no new frames at all; repeating the last
            // one keeps the pipe warm so a viewer joining mid-idle sees the
            // picture instead of a black panel.
            fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1000000L / curFps);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);            // realtime
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, curFps);
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            encoder.start();

            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) wm.getDefaultDisplay().getMetrics(dm);
            int dpi = dm.densityDpi > 0 ? dm.densityDpi : 320;

            display = projection.createVirtualDisplay("VRCenturyHost", curW, curH, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoderSurface, null, null);

            capturing = true;
            csd = null;
            Thread t = new Thread(this::encoderLoop, "vr-host-encode");
            t.setDaemon(true);
            t.start();
            Log.i(TAG, "capture started " + curW + "x" + curH + " @" + curFps
                    + " " + curMbps + "Mbps");
        } catch (Exception e) {
            Log.e(TAG, "capture failed", e);
            stopCaptureLocked();
            setStatus("loi quay man hinh: " + e.getMessage());
        }
    }

    private void stopCaptureLocked() {
        capturing = false;
        if (display != null) {
            try { display.release(); } catch (Exception ignored) { }
            display = null;
        }
        MediaCodec c = encoder;
        encoder = null;
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) { }
            try { c.release(); } catch (Exception ignored) { }
        }
        if (encoderSurface != null) { encoderSurface.release(); encoderSurface = null; }
        csd = null;
        stopAudioLocked();
    }

    private void encoderLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (capturing) {
            MediaCodec c = encoder;
            if (c == null) break;
            int idx;
            try {
                idx = c.dequeueOutputBuffer(info, 100000);
            } catch (IllegalStateException e) {
                break;
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try { csd = csdFrom(c.getOutputFormat()); } catch (Exception ignored) { }
                continue;
            }
            if (idx < 0) continue;

            try {
                ByteBuffer bb = c.getOutputBuffer(idx);
                if (bb != null && info.size > 0) {
                    bb.position(info.offset);
                    bb.limit(info.offset + info.size);
                    byte[] data = new byte[info.size];
                    bb.get(data);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        csd = data;                                 // SPS+PPS, already Annex-B
                    }
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    broadcastVideo(data, key);
                }
                c.releaseOutputBuffer(idx, false);
            } catch (IllegalStateException e) {
                break;
            }
        }
    }

    /** SPS+PPS out of the encoder's output format, as one Annex-B blob. */
    private static byte[] csdFrom(MediaFormat fmt) {
        ByteBuffer sps = fmt.getByteBuffer("csd-0");
        ByteBuffer pps = fmt.getByteBuffer("csd-1");
        if (sps == null) return null;
        int nSps = sps.remaining();
        int nPps = pps == null ? 0 : pps.remaining();
        byte[] out = new byte[nSps + nPps];
        sps.get(out, 0, nSps);
        if (pps != null) pps.get(out, nSps, nPps);
        return out;
    }

    /** Asks for an immediate keyframe: a viewer just joined, or one fell behind. */
    private void requestKeyFrame() {
        MediaCodec c;
        synchronized (captureLock) { c = encoder; }
        if (c == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Exception ignored) { }
    }

    // ---- audio -------------------------------------------------------------

    private void startAudioLocked(boolean wantAudio) {
        audioOn = false;
        audioBackend = "none";
        audioNote = "";
        if (!wantAudio || cfg.audioMode == AUDIO_OFF) {
            audioNote = "tat theo cai dat cua may phat";
            return;
        }
        if (cfg.audioMode == AUDIO_INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            audioNote = "can Android 10 tro len de thu tieng trong may";
            return;
        }
        try {
            audioRec = cfg.audioMode == AUDIO_INTERNAL ? buildPlaybackCapture() : buildMic();
            if (audioRec == null || audioRec.getState() != AudioRecord.STATE_INITIALIZED) {
                audioNote = "khong mo duoc duong thu tieng";
                stopAudioLocked();
                return;
            }
            audioRec.startRecording();
            audioOn = true;
            audioBackend = cfg.audioMode == AUDIO_INTERNAL ? "playback-capture" : "mic";
            audioNote = cfg.audioMode == AUDIO_INTERNAL
                    ? "chi thu duoc app cho phep ghi lai tieng"
                    : "micro cua may phat";
            Thread t = new Thread(this::audioLoop, "vr-host-audio");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            Log.w(TAG, "audio failed", e);
            audioNote = "loi thu tieng: " + e.getMessage();
            stopAudioLocked();
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private AudioRecord buildPlaybackCapture() {
        AudioPlaybackCaptureConfiguration conf =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
        audioCh = 2;
        return new AudioRecord.Builder()
                .setAudioFormat(pcmFormat(2))
                .setBufferSizeInBytes(bufBytes(2))
                .setAudioPlaybackCaptureConfig(conf)
                .build();
    }

    private AudioRecord buildMic() {
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, AUDIO_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT, bufBytes(2));
        audioCh = 2;
        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
            r.release();
            r = new AudioRecord(MediaRecorder.AudioSource.MIC, AUDIO_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes(1));
            audioCh = 1;
        }
        return r;
    }

    private static AudioFormat pcmFormat(int channels) {
        return new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_RATE)
                .setChannelMask(channels == 1 ? AudioFormat.CHANNEL_IN_MONO
                                              : AudioFormat.CHANNEL_IN_STEREO)
                .build();
    }

    private static int bufBytes(int channels) {
        int mask = channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
        int min = AudioRecord.getMinBufferSize(AUDIO_RATE, mask, AudioFormat.ENCODING_PCM_16BIT);
        int quarterSecond = AUDIO_RATE * channels * 2 / 4;
        return Math.max(min > 0 ? min * 2 : 0, quarterSecond);
    }

    /** ~20 ms chunks, the same shape the desktop server sends. */
    private void audioLoop() {
        int chunk = AUDIO_RATE * audioCh * 2 / 50;
        byte[] buf = new byte[chunk];
        while (capturing) {
            AudioRecord r = audioRec;
            if (r == null) break;
            int n;
            try {
                n = r.read(buf, 0, buf.length);
            } catch (IllegalStateException e) {
                break;
            }
            if (n <= 0) {
                if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_DEAD_OBJECT) break;
                continue;
            }
            broadcastAudio(buf, n);
        }
    }

    private void stopAudioLocked() {
        AudioRecord r = audioRec;
        audioRec = null;
        audioOn = false;
        if (r != null) {
            try { r.stop(); } catch (Exception ignored) { }
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    // ---- fan-out -----------------------------------------------------------

    private void broadcastVideo(byte[] data, boolean keyframe) {
        if (clients.isEmpty()) return;
        byte[] f = frame(PKT_VIDEO, data, data.length);
        boolean lagged = false;
        for (Client c : clients) {
            if (!c.enqueue(f, !keyframe)) lagged = true;
        }
        if (lagged) requestKeyFrame();
    }

    private void broadcastAudio(byte[] data, int len) {
        if (clients.isEmpty()) return;
        byte[] f = frame(PKT_AUDIO, data, len);
        for (Client c : clients) {
            if (c.wantsAudio) c.enqueue(f, true);
        }
    }

    private static byte[] frame(int type, byte[] data, int len) {
        byte[] f = new byte[5 + len];
        f[0] = (byte) type;
        f[1] = (byte) ((len >>> 24) & 0xFF);
        f[2] = (byte) ((len >>> 16) & 0xFF);
        f[3] = (byte) ((len >>> 8) & 0xFF);
        f[4] = (byte) (len & 0xFF);
        System.arraycopy(data, 0, f, 5, len);
        return f;
    }

    /**
     * One viewer. Frames go through a bounded queue drained by a dedicated
     * thread, so a viewer on a bad link falls behind alone instead of stalling
     * the encoder for everybody; when its queue overflows the oldest frames go
     * and the next keyframe repairs the picture.
     */
    private final class Client {
        final Socket socket;
        final OutputStream out;
        final String peer;
        final boolean wantsAudio;
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        volatile boolean alive = true;
        Thread writer;

        Client(Socket socket, OutputStream out, String peer, boolean wantsAudio) {
            this.socket = socket;
            this.out = out;
            this.peer = peer;
            this.wantsAudio = wantsAudio;
        }

        void start() {
            writer = new Thread(this::loop, "vr-host-write");
            writer.setDaemon(true);
            writer.start();
        }

        /** Returns false when frames had to be dropped, i.e. a keyframe is due. */
        boolean enqueue(byte[] f, boolean droppable) {
            if (!alive) return true;
            if (queue.offer(f)) return true;
            if (!droppable) {
                // Never drop a keyframe or the parameter sets: make room instead.
                for (int i = 0; i < QUEUE_CAPACITY / 2; i++) queue.poll();
                queue.offer(f);
                return false;
            }
            queue.poll();
            queue.offer(f);
            return false;
        }

        void loop() {
            try {
                while (alive) {
                    byte[] f = queue.take();
                    out.write(f);
                    if (queue.isEmpty()) out.flush();
                }
            } catch (InterruptedException ignored) {
            } catch (IOException e) {
                Log.i(TAG, "viewer " + peer + " write failed: " + e.getMessage());
            } finally {
                close("writer ended");
            }
        }

        void close(String reason) {
            if (!alive) return;
            alive = false;
            queue.clear();
            try { socket.close(); } catch (IOException ignored) { }
            if (writer != null) writer.interrupt();
            Log.i(TAG, "viewer " + peer + " closed: " + reason);
        }
    }

    // ---- discovery ---------------------------------------------------------

    private void startDiscovery() {
        try {
            discovery = new DatagramSocket(null);
            discovery.setReuseAddress(true);
            discovery.bind(new InetSocketAddress(DISCOVERY_PORT));
        } catch (IOException e) {
            Log.w(TAG, "discovery disabled: " + e);
            discovery = null;
            return;
        }
        final byte[] answer = ("{\"name\":\"" + escape(cfg.name) + " (dien thoai)\",\"port\":"
                + cfg.port + ",\"kind\":\"android\"}").getBytes(StandardCharsets.UTF_8);
        Thread t = new Thread(() -> {
            byte[] buf = new byte[256];
            while (running) {
                DatagramSocket ds = discovery;
                if (ds == null) break;
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    String q = new String(p.getData(), 0, p.getLength(),
                            StandardCharsets.UTF_8).trim();
                    if (q.startsWith("VRCENTURY")) {
                        ds.send(new DatagramPacket(answer, answer.length,
                                p.getAddress(), p.getPort()));
                    }
                } catch (IOException e) {
                    if (running) Log.w(TAG, "discovery: " + e);
                    break;
                }
            }
        }, "vr-host-discovery");
        t.setDaemon(true);
        t.start();
    }

    /** Every IPv4 address this phone has, for the "type this into the headset" hint. */
    public static List<String> localIps() {
        List<String> out = new ArrayList<>();
        try {
            for (Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces();
                 e != null && e.hasMoreElements(); ) {
                NetworkInterface ni = e.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (Enumeration<InetAddress> a = ni.getInetAddresses(); a.hasMoreElements(); ) {
                    InetAddress addr = a.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        out.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "ip lookup failed: " + e);
        }
        Collections.sort(out);
        return out;
    }

    // ---- small helpers -----------------------------------------------------

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static int even(int v) { return v - (v % 2); }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "/").replace("\"", "'");
    }

    private static boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 4096) break;
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
