package com.dsoft.vrcentury.net;

import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Transport to the desktop server.
 *
 * Protocol (one TCP socket for control and sound, both directions independent):
 *   client -> server : one JSON line (hello), then framed control messages
 *                      [4-byte big-endian length][utf8 json]
 *   server -> client : one JSON line (hello reply), then [1 byte type][4 byte length][payload]
 *                      packets: type 1 = video, type 2 = PCM sound
 *
 * The hello may name a UDP port ("udp":N). A server that can use it answers
 * "udp":true and sends the picture there instead (see {@link UdpVideoReceiver});
 * one that cannot simply keeps the video on the TCP socket.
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
    private volatile boolean videoUdp = false;
    private volatile boolean wholeFrames = false;
    private volatile int udpSid = 0;
    private volatile String route = "";
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean connected = false;
    private Listener listener;
    private final Object writeLock = new Object();

    public void setListener(Listener l) { listener = l; }
    public boolean isConnected() { return connected; }

    /** True when the server agreed to send the picture to our UDP port. */
    public boolean videoUdp() { return videoUdp; }

    /** True when every TCP video packet is one complete access unit. */
    public boolean wholeFrames() { return wholeFrames; }

    public int udpSid() { return udpSid; }

    /** Which link the connection runs over: "usb", "wifi", "hotspot", "lan" or "". */
    public String route() { return route; }

    /**
     * @param udpPort the local UDP port video may be sent to, or 0 to keep the
     *                picture on this TCP socket.
     */
    public void connect(String host, int port, int w, int h, int fps, int mbps, boolean allowInput,
                        int udpPort) throws IOException {
        videoUdp = false;
        wholeFrames = false;
        udpSid = 0;
        route = "";
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 5000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15000);
        in = socket.getInputStream();
        out = new BufferedOutputStream(socket.getOutputStream(), 4096);

        String hello = "{\"v\":3,\"w\":" + w + ",\"h\":" + h + ",\"fps\":" + fps
                + ",\"mbps\":" + mbps + ",\"input\":" + allowInput + ",\"audio\":true"
                + (udpPort > 0 ? ",\"udp\":" + udpPort : "") + "}\n";
        out.write(hello.getBytes(StandardCharsets.UTF_8));
        out.flush();

        String reply = readLine(in);
        if (reply == null) throw new IOException("server closed during handshake");
        if (!jsonBool(reply, "ok", true)) {
            throw new IOException("server refused: " + jsonStr(reply, "error", reply));
        }
        int rw = jsonInt(reply, "w", w);
        int rh = jsonInt(reply, "h", h);
        int rf = jsonInt(reply, "fps", fps);

        // jsonBool, not contains("\"audio_on\":true"): the desktop server writes
        // its JSON with a space after the colon, so the literal match never hit
        // and the PC's sound was switched off on every connection.
        audioInfo.enabled = jsonBool(reply, "audio_on", false);
        audioInfo.rate = jsonInt(reply, "audio_rate", 48000);
        audioInfo.channels = jsonInt(reply, "audio_ch", 2);
        audioInfo.backend = jsonStr(reply, "audio_backend", "none");
        audioInfo.note = jsonStr(reply, "audio_note", "");
        videoUdp = udpPort > 0 && jsonBool(reply, "udp", false);
        udpSid = jsonInt(reply, "udp_sid", 0);
        wholeFrames = jsonBool(reply, "au", false);
        route = routeKind(socket.getInetAddress());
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

    /** Asks the server to send these video datagrams again. */
    public void sendNack(long[] seqs, int count) {
        if (count <= 0) return;
        StringBuilder sb = new StringBuilder(24 + count * 8);
        sb.append("{\"t\":\"nack\",\"s\":[");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append(seqs[i]);
        }
        sb.append("]}");
        send(sb.toString());
    }

    private static float r2(float v) { return Math.round(v * 100f) / 100f; }

    public void close(String reason) {
        // Called from several threads (reader, UDP watchdog, UI): work on a
        // local copy so a concurrent close cannot null the field under us.
        Socket s = socket;
        if (!connected && s == null) return;
        connected = false;
        try { if (s != null) s.close(); } catch (IOException ignored) { }
        socket = null; in = null; out = null;
        Log.i(TAG, "closed: " + reason);
        if (listener != null) listener.onDisconnected(reason);
    }

    // ---- discovery -------------------------------------------------------

    /** One IPv4 network this phone is attached to. */
    private static final class Net {
        String kind;
        int addr, mask;
        InetAddress broadcast;
    }

    /**
     * What a network interface is, going by the name Android gives it. USB
     * tethering shows up as rndis0 / usb0 / ncm0, the phone's own hotspot as
     * ap0 / swlan0 / wlan1, the Wi-Fi it joined as wlan0.
     */
    private static String kindOf(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm")) return "usb";
        if (n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap")
                || n.startsWith("wlan1") || n.startsWith("wlan2")) return "hotspot";
        if (n.startsWith("wlan")) return "wifi";
        if (n.startsWith("eth")) return "lan";
        return "";
    }

    private static int toInt(InetAddress a) {
        byte[] b = a.getAddress();
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
    }

    /** The local networks a PC could be on - never the mobile-data interface. */
    private static List<Net> localNets() {
        List<Net> out = new ArrayList<>();
        try {
            for (Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces();
                 e != null && e.hasMoreElements(); ) {
                NetworkInterface ni = e.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp")
                        || name.startsWith("tun") || name.startsWith("dummy")) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address)) continue;
                    int prefix = ia.getNetworkPrefixLength();
                    if (prefix <= 0 || prefix > 30) continue;
                    Net n = new Net();
                    n.kind = kindOf(name);
                    n.addr = toInt(a);
                    n.mask = -1 << (32 - prefix);
                    n.broadcast = ia.getBroadcast();
                    out.add(n);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "interface lookup failed: " + e);
        }
        return out;
    }

    /** "usb" / "wifi" / "hotspot" / "lan" for the link that reaches this address, else "". */
    public static String routeKind(InetAddress remote) {
        if (!(remote instanceof Inet4Address)) return "";
        int r = toInt(remote);
        for (Net n : localNets()) {
            if ((r & n.mask) == (n.addr & n.mask)) return n.kind;
        }
        return "";
    }

    /**
     * Broadcasts on every local network and returns the servers that answered
     * within timeoutMs, cable first.
     *
     * 255.255.255.255 alone only ever leaves through the default network, which
     * is Wi-Fi or mobile data - never the USB-tethering interface. So the PC on
     * the other end of the cable, the one link with no radio in it, was the one
     * server this could not find. Each interface's own broadcast address goes
     * out through that interface.
     */
    public static List<String> discover(int timeoutMs) {
        List<String> found = new ArrayList<>();
        List<String> seenIps = new ArrayList<>();
        List<Net> nets = localNets();
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setBroadcast(true);
            ds.setSoTimeout(250);
            byte[] q = "VRCENTURY?".getBytes(StandardCharsets.UTF_8);
            List<InetAddress> targets = new ArrayList<>();
            targets.add(InetAddress.getByName("255.255.255.255"));
            for (Net n : nets) {
                if (n.broadcast != null && !targets.contains(n.broadcast)) targets.add(n.broadcast);
            }
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                for (InetAddress t : targets) {
                    try {
                        ds.send(new DatagramPacket(q, q.length, t, DISCOVERY_PORT));
                    } catch (IOException ignored) { }
                }
                byte[] buf = new byte[512];
                // Drain every answer to this round before broadcasting again.
                while (System.currentTimeMillis() < deadline) {
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    try {
                        ds.receive(resp);
                    } catch (IOException timeout) {
                        break;
                    }
                    String ip = resp.getAddress().getHostAddress();
                    if (seenIps.contains(ip)) continue;
                    seenIps.add(ip);
                    String body = new String(resp.getData(), 0, resp.getLength(),
                            StandardCharsets.UTF_8).trim();
                    if (!body.startsWith("{") || !body.endsWith("}")) body = "{}";
                    String via = "";
                    int r = toInt(resp.getAddress());
                    for (Net n : nets) {
                        if ((r & n.mask) == (n.addr & n.mask)) { via = n.kind; break; }
                    }
                    String entry = "{\"ip\":\"" + ip + "\",\"via\":\"" + via
                            + "\",\"info\":" + body + "}";
                    if ("usb".equals(via)) found.add(0, entry);
                    else found.add(entry);
                }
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
            // Skip the space a JSON writer may put after the colon; without
            // this every number from the desktop server fell back to `def`.
            while (i < json.length() && json.charAt(i) == ' ') i++;
            int j = i;
            while (j < json.length() && "-0123456789".indexOf(json.charAt(j)) >= 0) j++;
            return Integer.parseInt(json.substring(i, j).trim());
        } catch (Exception e) {
            return def;
        }
    }

    /** Reads a true/false value whatever whitespace surrounds the colon. */
    public static boolean jsonBool(String json, String key, boolean def) {
        try {
            String k = "\"" + key + "\"";
            int i = json.indexOf(k);
            if (i < 0) return def;
            i = json.indexOf(':', i + k.length()) + 1;
            while (i < json.length() && json.charAt(i) == ' ') i++;
            if (json.startsWith("true", i)) return true;
            if (json.startsWith("false", i)) return false;
            return def;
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
