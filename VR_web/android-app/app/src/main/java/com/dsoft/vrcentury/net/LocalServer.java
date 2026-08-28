package com.dsoft.vrcentury.net;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import android.util.Size;

import com.dsoft.vrcentury.Overlays;
import com.dsoft.vrcentury.Prefs;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import java.util.HashMap;

import java.util.Map;

/**
 * Minimal loopback HTTP server. It serves the VR UI (assets) and exposes the
 * device gallery to it, so the whole in-headset interface is just a web page
 * that the gaze cursor can click.
 */
public class LocalServer extends Thread {

    private static final String TAG = "LocalServer";

    private final Context ctx;
    /** Only read here, for the overlay list; the list itself lives in Prefs. */
    private final Prefs prefs;
    private ServerSocket server;
    private volatile boolean running = false;
    private int port = -1;

    public LocalServer(Context ctx) {
        super("vr-http");
        this.ctx = ctx.getApplicationContext();
        this.prefs = new Prefs(this.ctx);
        setDaemon(true);
    }

    public int port() { return port; }
    public String baseUrl() { return "http://127.0.0.1:" + port; }

    public void startServer() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        running = true;
        start();
        Log.i(TAG, "listening on " + baseUrl());
    }

    public void stopServer() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
    }

    @Override
    public void run() {
        while (running) {
            try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                Thread t = new Thread(() -> handle(s), "vr-http-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept failed: " + e);
            }
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            InputStream in = sock.getInputStream();
            OutputStream rawOut = sock.getOutputStream();
            BufferedOutputStream out = new BufferedOutputStream(rawOut, 1 << 16);

            String line = readLine(in);
            if (line == null) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String path = parts[1];
            while (true) {                       // skip headers
                String h = readLine(in);
                if (h == null || h.isEmpty()) break;
            }

            String query = "";
            int q = path.indexOf('?');
            if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }
            Map<String, String> params = parseQuery(query);

            switch (path) {
                case "/":
                case "/index.html":
                    serveAsset(out, "home.html", "text/html; charset=utf-8"); break;
                case "/bar.html":
                    serveAsset(out, "bar.html", "text/html; charset=utf-8"); break;
                case "/pc.html":
                    serveAsset(out, "pc.html", "text/html; charset=utf-8"); break;
                case "/tabs.html":
                    serveAsset(out, "tabs.html", "text/html; charset=utf-8"); break;
                case "/dock.html":
                    serveAsset(out, "dock.html", "text/html; charset=utf-8"); break;
                case "/app.css":
                    serveAsset(out, "app.css", "text/css; charset=utf-8"); break;
                case "/app.js":
                    serveAsset(out, "app.js", "application/javascript; charset=utf-8"); break;
                case "/api/media":
                    serveMediaList(out, params); break;
                case "/api/albums":
                    serveAlbums(out, params); break;
                case "/thumb":
                    serveThumb(out, params); break;
                case "/overlay.html":
                    serveAsset(out, "overlay.html", "text/html; charset=utf-8"); break;
                case "/overlay":
                    serveOverlay(out, params); break;
                default:
                    send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8)); break;
            }
            out.flush();
        } catch (Exception e) {
            Log.w(TAG, "request failed: " + e);
        }
    }

    // ---- handlers --------------------------------------------------------

    private void serveAsset(OutputStream out, String name, String mime) throws IOException {
        try (InputStream is = ctx.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            send(out, 200, mime, bos.toByteArray());
        } catch (IOException e) {
            send(out, 404, "text/plain", ("missing asset " + name).getBytes(StandardCharsets.UTF_8));
        }
    }

    private void serveMediaList(OutputStream out, Map<String, String> p) throws IOException {
        String type = p.containsKey("type") ? p.get("type") : "image";
        int limit = intOf(p.get("limit"), 300);
        boolean video = "video".equals(type);

        Uri collection = video
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] cols = video
                ? new String[]{MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME,
                               MediaStore.Video.Media.DURATION, MediaStore.Video.Media.SIZE}
                : new String[]{MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
                               MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.SIZE};
        String order = (video ? MediaStore.Video.Media.DATE_ADDED : MediaStore.Images.Media.DATE_ADDED) + " DESC";

        String bucket = p.get("bucket");
        String where = null;
        String[] args = null;
        if (bucket != null && !bucket.isEmpty()) {
            where = (video ? MediaStore.Video.Media.BUCKET_ID : MediaStore.Images.Media.BUCKET_ID) + "=?";
            args = new String[]{bucket};
        }

        StringBuilder sb = new StringBuilder("{\"items\":[");
        boolean first = true;
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(collection, cols, where, args, order)) {
            int count = 0;
            while (c != null && c.moveToNext() && count < limit) {
                long id = c.getLong(0);
                String name = c.getString(1);
                long extra = c.isNull(2) ? 0 : c.getLong(2);
                long size = c.isNull(3) ? 0 : c.getLong(3);
                Uri uri = ContentUris.withAppendedId(collection, id);
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"id\":").append(id)
                  .append(",\"name\":\"").append(esc(name)).append('"')
                  .append(",\"uri\":\"").append(esc(uri.toString())).append('"')
                  .append(",\"video\":").append(video)
                  .append(",\"extra\":").append(extra)
                  .append(",\"size\":").append(size)
                  .append(",\"thumb\":\"/thumb?type=").append(video ? "video" : "image")
                  .append("&id=").append(id).append("\"}");
                count++;
            }
        } catch (SecurityException e) {
            send(out, 200, "application/json",
                    ("{\"error\":\"permission\",\"items\":[]}").getBytes(StandardCharsets.UTF_8));
            return;
        }
        sb.append("]}");
        send(out, 200, "application/json", sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Groups the gallery into albums (MediaStore "buckets") so the VR UI can
     * offer "open this whole folder" instead of one endless scroll.
     */
    private void serveAlbums(OutputStream out, Map<String, String> p) throws IOException {
        boolean video = "video".equals(p.get("type"));
        Uri collection = video
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String idCol = video ? MediaStore.Video.Media._ID : MediaStore.Images.Media._ID;
        String bucketIdCol = video
                ? MediaStore.Video.Media.BUCKET_ID : MediaStore.Images.Media.BUCKET_ID;
        String bucketNameCol = video
                ? MediaStore.Video.Media.BUCKET_DISPLAY_NAME
                : MediaStore.Images.Media.BUCKET_DISPLAY_NAME;
        String order = (video ? MediaStore.Video.Media.DATE_ADDED
                              : MediaStore.Images.Media.DATE_ADDED) + " DESC";

        // Keeps insertion order, so albums stay sorted by most recent item.
        java.util.LinkedHashMap<String, long[]> counts = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String, String> names = new java.util.LinkedHashMap<>();

        try (Cursor c = ctx.getContentResolver().query(
                collection, new String[]{idCol, bucketIdCol, bucketNameCol}, null, null, order)) {
            while (c != null && c.moveToNext()) {
                String bid = c.isNull(1) ? "0" : String.valueOf(c.getLong(1));
                String bname = c.isNull(2) ? "(khong ten)" : c.getString(2);
                long id = c.getLong(0);
                long[] entry = counts.get(bid);
                if (entry == null) {
                    counts.put(bid, new long[]{1, id});     // count, first (newest) item id
                    names.put(bid, bname);
                } else {
                    entry[0]++;
                }
            }
        } catch (SecurityException e) {
            send(out, 200, "application/json",
                    "{\"error\":\"permission\",\"albums\":[]}".getBytes(StandardCharsets.UTF_8));
            return;
        }

        StringBuilder sb = new StringBuilder("{\"albums\":[");
        boolean first = true;
        for (Map.Entry<String, long[]> e : counts.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":\"").append(esc(e.getKey())).append('"')
              .append(",\"name\":\"").append(esc(names.get(e.getKey()))).append('"')
              .append(",\"count\":").append(e.getValue()[0])
              .append(",\"thumb\":\"/thumb?type=").append(video ? "video" : "image")
              .append("&id=").append(e.getValue()[1]).append("\"}");
        }
        sb.append("]}");
        send(out, 200, "application/json", sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The bytes of one of the user's overlay files, by its position in the saved
     * list. Deliberately by index and not by URI: a page loaded in the VR
     * browser can reach this server too, and "give me the bytes of any content
     * URI this app can read" is not something a web page gets to ask for.
     */
    private void serveOverlay(OutputStream out, Map<String, String> p) throws IOException {
        int idx = intOf(p.get("i"), -1);
        Overlays.Item it = Overlays.at(prefs, idx);
        if (it == null) {
            send(out, 404, "text/plain", "no overlay".getBytes(StandardCharsets.UTF_8));
            return;
        }
        Uri uri = Uri.parse(it.uri);
        String mime = ctx.getContentResolver().getType(uri);
        if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
        try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
            if (is == null) {
                send(out, 404, "text/plain", "unreadable".getBytes(StandardCharsets.UTF_8));
                return;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            // A picture the user picked by hand, not a video stream: read it, but
            // do not let a 200 MB file take the app with it.
            while ((n = is.read(buf)) > 0 && bos.size() < 48 * 1024 * 1024) bos.write(buf, 0, n);
            send(out, 200, mime, bos.toByteArray());
        } catch (SecurityException e) {
            send(out, 403, "text/plain", "no permission".getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            send(out, 500, "text/plain", String.valueOf(e.getMessage())
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    private void serveThumb(OutputStream out, Map<String, String> p) throws IOException {
        long id = Long.parseLong(p.containsKey("id") ? p.get("id") : "-1");
        boolean video = "video".equals(p.get("type"));
        if (id < 0) { send(out, 400, "text/plain", "bad id".getBytes(StandardCharsets.UTF_8)); return; }

        Uri collection = video
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        Uri uri = ContentUris.withAppendedId(collection, id);

        Bitmap bmp = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                bmp = ctx.getContentResolver().loadThumbnail(uri, new Size(320, 320), null);
            } else if (video) {
                bmp = MediaStore.Video.Thumbnails.getThumbnail(ctx.getContentResolver(), id,
                        MediaStore.Video.Thumbnails.MINI_KIND, null);
            } else {
                bmp = MediaStore.Images.Thumbnails.getThumbnail(ctx.getContentResolver(), id,
                        MediaStore.Images.Thumbnails.MINI_KIND, null);
            }
        } catch (Exception e) {
            Log.w(TAG, "thumb failed: " + e);
        }
        // MediaStore has no cached thumbnail for a lot of items - anything copied
        // onto the phone rather than shot with it - and loadThumbnail simply
        // throws for those, which is why whole albums came up as empty tiles.
        // Reading the file itself always works and is still cheap at this size.
        if (bmp == null) bmp = fallbackThumb(uri, video, 320);
        if (bmp == null) { send(out, 404, "text/plain", "no thumb".getBytes(StandardCharsets.UTF_8)); return; }

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 78, bos);
        bmp.recycle();
        send(out, 200, "image/jpeg", bos.toByteArray());
    }

    /** Last-resort thumbnail: decode the media itself, scaled down. */
    private Bitmap fallbackThumb(Uri uri, boolean video, int max) {
        if (video) {
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(ctx, uri);
                return mmr.getFrameAtTime(0);
            } catch (Exception e) {
                Log.w(TAG, "video frame failed: " + e);
                return null;
            } finally {
                try { mmr.release(); } catch (Exception ignored) { }
            }
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            int sample = 1;
            while (bounds.outWidth / sample > max * 2 || bounds.outHeight / sample > max * 2) {
                sample *= 2;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = Math.max(1, sample);
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                return BitmapFactory.decodeStream(in, null, o);
            }
        } catch (Exception e) {
            Log.w(TAG, "decode thumb failed: " + e);
            return null;
        }
    }

    // ---- plumbing --------------------------------------------------------

    private static void send(OutputStream out, int code, String mime, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) return sb.toString();
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        if (q == null || q.isEmpty()) return m;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            try {
                if (i < 0) m.put(URLDecoder.decode(kv, "UTF-8"), "");
                else m.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"),
                           URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
            } catch (Exception ignored) { }
        }
        return m;
    }

    private static int intOf(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': break;
                default:
                    if (c < 0x20) sb.append(' '); else sb.append(c);
            }
        }
        return sb.toString();
    }
}
