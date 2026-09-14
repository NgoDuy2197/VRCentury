package com.dsoft.vrcentury;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * The pictures and 3D models the user has added on the launcher screen to be
 * shown floating in front of them in VR, over the camera view.
 *
 * Stored as one line per item in a single preference, because that is all this
 * needs: a handful of files a person picked by hand. Fields are URL-encoded, so
 * a content URI or a filename containing the separator cannot corrupt the list.
 *
 *     kind|on|uri|name
 */
public final class Overlays {

    public static final String KIND_IMAGE = "img";
    public static final String KIND_MODEL = "obj";

    private static final String KEY = "overlays";

    private Overlays() { }

    public static final class Item {
        /** Position in the saved list; what the local server serves by index. */
        public int index;
        public String kind = KIND_IMAGE;
        public boolean on = true;
        public String uri = "";
        public String name = "";

        public boolean isModel() { return KIND_MODEL.equals(kind); }
    }

    public static List<Item> load(Prefs prefs) {
        List<Item> out = new ArrayList<>();
        String raw = prefs.s(KEY, "");
        if (raw.isEmpty()) return out;
        for (String line : raw.split("\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            String[] f = l.split("\\|", -1);
            if (f.length < 4) continue;
            Item it = new Item();
            it.index = out.size();
            it.kind = KIND_MODEL.equals(f[0]) ? KIND_MODEL : KIND_IMAGE;
            it.on = "1".equals(f[1]);
            it.uri = dec(f[2]);
            it.name = dec(f[3]);
            if (it.uri.isEmpty()) continue;
            out.add(it);
        }
        return out;
    }

    public static void save(Prefs prefs, List<Item> items) {
        StringBuilder sb = new StringBuilder();
        for (Item it : items) {
            if (it == null || it.uri == null || it.uri.isEmpty()) continue;
            sb.append(it.isModel() ? KIND_MODEL : KIND_IMAGE).append('|')
              .append(it.on ? '1' : '0').append('|')
              .append(enc(it.uri)).append('|')
              .append(enc(it.name == null ? "" : it.name)).append('\n');
        }
        prefs.setS(KEY, sb.toString());
    }

    /** Only the ticked ones, in list order - what VR actually cycles through. */
    public static List<Item> enabled(Prefs prefs) {
        List<Item> out = new ArrayList<>();
        for (Item it : load(prefs)) if (it.on) out.add(it);
        return out;
    }

    public static Item at(Prefs prefs, int index) {
        List<Item> all = load(prefs);
        return index >= 0 && index < all.size() ? all.get(index) : null;
    }

    /** Best guess from a MIME type and a filename. */
    public static String guessKind(String mime, String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        if (n.endsWith(".obj") || n.endsWith(".glb") || n.endsWith(".gltf")
                || n.endsWith(".fbx")) {
            return KIND_MODEL;
        }
        if (mime != null && mime.startsWith("image/")) return KIND_IMAGE;
        if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".gif") || n.endsWith(".webp") || n.endsWith(".bmp")) {
            return KIND_IMAGE;
        }
        return KIND_IMAGE;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return "";
        }
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
