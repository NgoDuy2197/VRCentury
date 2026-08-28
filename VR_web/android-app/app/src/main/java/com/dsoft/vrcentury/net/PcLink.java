package com.dsoft.vrcentury.net;

import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Transport to the desktop server.
 *
 * Protocol (single TCP socket, both directions independent):
 *   client -> server : one JSON line (hello), then framed control messages
 *                      [4-byte big-endian length][utf8 json]
 *   server -> client : one JSON line (hello reply), then a raw H.264 Annex-B stream
 *
 * Discovery: UDP broadcast "VRCENTURY?" to port 47811, servers answer with JSON.
 */
public class PcLink {

    public static final String TAG = "PcLink";
    public static final int DISCOVERY_PORT = 47811;

    public interface Listener {
        void onConnected(int width, int height, int fps);
        void onDisconnected(String reason);
    }

    /** What the server told us about its audio capture during the handshake. */
    public static class AudioInfo {
        public boolean enabled;
        public int rate = 48000;
        public int channels = 2;
        public String backend = "none";
        public String note = "";
    }

    private final AudioInfo audioInfo = new AudioInfo();
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean connected = false;
    private Listener listener;
    private final Object writeLock = new Object();

    public void setListener(Listener l) { listener = l; }
    public boolean isConnected() { return connected; }

    public void connect(String host, int port, int w, int h, int fps, int mbps, boolean allowInput)
            throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 5000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15000);
        in = socket.getInputStream();
        out = new BufferedOutputStream(socket.getOutputStream(), 4096);

        String hello = "{\"v\":2,\"w\":" + w + ",\"h\":" + h + ",\"fps\":" + fps
                + ",\"mbps\":" + mbps + ",\"input\":" + allowInput + ",\"audio\":true}\n";
        out.write(hello.getBytes(StandardCharsets.UTF_8));
        out.flush();

        String reply = readLine(in);
        if (reply == null) throw new IOException("server closed during handshake");
        if (reply.contains("\"ok\":false")) {
            throw new IOException("server refused: " + jsonStr(reply, "error", reply));
        }
        int rw = jsonInt(reply, "w", w);
        int rh = jsonInt(reply, "h", h);
        int rf = jsonInt(reply, "fps", fps);

        audioInfo.enabled = reply.contains("\"audio_on\":true");
        audioInfo.rate = jsonInt(reply, "audio_rate", 48000);
        audioInfo.channels = jsonInt(reply, "audio_ch", 2);
        audioInfo.backend = jsonStr(reply, "audio_backend", "none");
        audioInfo.note = jsonStr(reply, "audio_note", "");
        connected = true;
        socket.setSoTimeout(0);
        if (listener != null) listener.onConnected(rw, rh, rf);
    }

    public InputStream stream() { return in; }

    public AudioInfo audioInfo() { return audioInfo; }

    /** Sends one control message. Silently ignored while disconnected. */
    public void send(String json) {
        if (!connected || out == null) return;
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            try {
                out.write((b.length >>> 24) & 0xFF);
                out.write((b.length >>> 16) & 0xFF);
                out.write((b.length >>> 8) & 0xFF);
                out.write(b.length & 0xFF);
                out.write(b);
                out.flush();
            } catch (IOException e) {
                close("write failed: " + e.getMessage());
            }
        }
    }

    // ---- input helpers ---------------------------------------------------

    public void sendMouseMove(float dx, float dy) {
        send("{\"t\":\"m\",\"dx\":" + (int) dx + ",\"dy\":" + (int) dy + "}");
    }

    public void sendMouseAbs(float x, float y) {
        send("{\"t\":\"ma\",\"x\":" + x + ",\"y\":" + y + "}");
    }

    public void sendMouseButton(int button, boolean down) {
        send("{\"t\":\"mb\",\"b\":" + button + ",\"d\":" + down + "}");
    }

    public void sendWheel(int amount) {
        send("{\"t\":\"w\",\"a\":" + amount + "}");
    }

    public void sendKey(int androidKeyCode, boolean down) {
        send("{\"t\":\"k\",\"k\":" + androidKeyCode + ",\"d\":" + down + "}");
    }

    public void sendPad(float lx, float ly, float rx, float ry, float lt, float rt, int buttons) {
        send("{\"t\":\"pad\",\"lx\":" + r2(lx) + ",\"ly\":" + r2(ly)
                + ",\"rx\":" + r2(rx) + ",\"ry\":" + r2(ry)
                + ",\"lt\":" + r2(lt) + ",\"rt\":" + r2(rt) + ",\"b\":" + buttons + "}");
    }

    public void sendPing() { send("{\"t\":\"ping\"}"); }

    private static float r2(float v) { return Math.round(v * 100f) / 100f; }

    public void close(String reason) {
        if (!connected && socket == null) return;
        connected = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        socket = null; in = null; out = null;
        Log.i(TAG, "closed: " + reason);
        if (listener != null) listener.onDisconnected(reason);
    }

    // ---- discovery -------------------------------------------------------

    /** Broadcasts on the LAN and returns the servers that answered within timeoutMs. */
    public static List<String> discover(int timeoutMs) {
        List<String> found = new ArrayList<>();
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setBroadcast(true);
            ds.setSoTimeout(300);
            byte[] q = "VRCENTURY?".getBytes(StandardCharsets.UTF_8);
            DatagramPacket p = new DatagramPacket(q, q.length,
                    InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                try { ds.send(p); } catch (IOException ignored) { }
                byte[] buf = new byte[512];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(resp);
                    String body = new String(resp.getData(), 0, resp.getLength(), StandardCharsets.UTF_8);
                    String entry = "{\"ip\":\"" + resp.getAddress().getHostAddress() + "\",\"info\":" + body + "}";
                    if (!found.contains(entry)) found.add(entry);
                } catch (IOException ignored) { }
            }
        } catch (IOException e) {
            Log.w(TAG, "discovery failed: " + e);
        } finally {
            if (ds != null) ds.close();
        }
        return found;
    }

    // ---- tiny json helpers (no dependencies) ------------------------------

    private static String readLine(InputStream is) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = is.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 4096) break;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    public static int jsonInt(String json, String key, int def) {
        try {
            String k = "\"" + key + "\"";
            int i = json.indexOf(k);
            if (i < 0) return def;
            i = json.indexOf(':', i + k.length()) + 1;
            int j = i;
            while (j < json.length() && "-0123456789".indexOf(json.charAt(j)) >= 0) j++;
            return Integer.parseInt(json.substring(i, j).trim());
        } catch (Exception e) {
            return def;
        }
    }

    public static String jsonStr(String json, String key, String def) {
        try {
            String k = "\"" + key + "\"";
            int i = json.indexOf(k);
            if (i < 0) return def;
            i = json.indexOf('"', json.indexOf(':', i + k.length()) + 1) + 1;
            int j = json.indexOf('"', i);
            return json.substring(i, j);
        } catch (Exception e) {
            return def;
        }
    }
}
