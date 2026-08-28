package com.dsoft.vrcentury;

/**
 * Colour themes, defined once here and used by both worlds:
 * the web UI reads them through the bridge and writes them into CSS variables,
 * while the renderer feeds the environment colours straight into the sky shader.
 * One source of truth means the buttons and the space around them always match.
 */
public final class Themes {

    public static final class Theme {
        public final String id, name;
        // interface palette
        public final String bg, panel, panel2, line, text, dim, accent, accent2, danger;
        // environment palette (the VR space itself)
        public final String skyTop, skyBottom, gridLine, horizon;

        Theme(String id, String name,
              String bg, String panel, String panel2, String line,
              String text, String dim, String accent, String accent2, String danger,
              String skyTop, String skyBottom, String gridLine, String horizon) {
            this.id = id; this.name = name;
            this.bg = bg; this.panel = panel; this.panel2 = panel2; this.line = line;
            this.text = text; this.dim = dim;
            this.accent = accent; this.accent2 = accent2; this.danger = danger;
            this.skyTop = skyTop; this.skyBottom = skyBottom;
            this.gridLine = gridLine; this.horizon = horizon;
        }

        public String toJson() {
            return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\""
                    + ",\"bg\":\"" + bg + "\",\"panel\":\"" + panel + "\",\"panel2\":\"" + panel2 + "\""
                    + ",\"line\":\"" + line + "\",\"text\":\"" + text + "\",\"dim\":\"" + dim + "\""
                    + ",\"accent\":\"" + accent + "\",\"accent2\":\"" + accent2 + "\""
                    + ",\"danger\":\"" + danger + "\",\"sky\":\"" + skyTop + "\"}";
        }
    }

    /**
     * ALL[0] doubles as the fallback for an unknown id, but it is NOT the
     * default any more - see Prefs.theme(). The light themes were first on the
     * grounds that a bright interface reads best through cheap lenses in a lit
     * room; asked for in use, a dark one was preferred, and a bright panel in a
     * headset is a lamp pointed at your eye. Both sets are still here.
     */
    public static final Theme[] ALL = {
            new Theme("paper", "Sang: Giay trang",
                    "#EDEFF3", "#FFFFFF", "#E3E7EE", "#C7CEDA",
                    "#1B2230", "#5C6779", "#1E6BD6", "#12885E", "#D63B4A",
                    "#C9D4E4", "#8FA2BC", "#FFFFFF", "#DCE6F2"),

            new Theme("linen", "Sang: Kem am",
                    "#F6F1E7", "#FFFDF8", "#EFE7D8", "#D8CDB8",
                    "#2A2318", "#6E6350", "#C0761B", "#4F8A3D", "#C0392B",
                    "#E6D9C0", "#B39C77", "#FFFBF0", "#F0E4CC"),

            new Theme("mint", "Sang: Xanh la nhat",
                    "#EBF5EF", "#FFFFFF", "#DDEDE3", "#BCD8C7",
                    "#14231A", "#4F6B59", "#128A5E", "#2E7DD1", "#CE3B47",
                    "#CFE8D9", "#93BBA5", "#FFFFFF", "#E0F0E7"),

            new Theme("sky", "Sang: Troi xanh",
                    "#EAF2FB", "#FFFFFF", "#DAE8F7", "#B7CFE8",
                    "#10203A", "#4E6684", "#1173D4", "#0E9C8A", "#D2382F",
                    "#CFE3F7", "#93B6DA", "#FFFFFF", "#E2EEFA"),

            new Theme("midnight", "Toi: Midnight",
                    "#0B0E14", "#141A26", "#1B2536", "#26314A",
                    "#E6EAF2", "#8B97AC", "#4EA1FF", "#23C58A", "#FF5C6C",
                    "#0A1020", "#02030A", "#0F2E4D", "#0D2440"),

            new Theme("carbon", "Toi: Carbon",
                    "#101010", "#181818", "#222222", "#333333",
                    "#EDEDED", "#8A8A8A", "#FF8A3D", "#4ECB71", "#FF5252",
                    "#141210", "#050505", "#3A2A18", "#2E2013"),

            new Theme("forest", "Toi: Forest",
                    "#08130E", "#0F1F17", "#162C21", "#22402F",
                    "#E4F0E8", "#7E9C8A", "#3DD68C", "#9BE870", "#FF6B6B",
                    "#08170F", "#020604", "#134028", "#0F3320"),

            new Theme("sunset", "Toi: Sunset",
                    "#140A18", "#1E1024", "#2A1732", "#3D2247",
                    "#F5E9F7", "#A98CB3", "#FF7AA2", "#FFC46B", "#FF5470",
                    "#1B0C1E", "#070209", "#4A1C3D", "#3A162F"),

            new Theme("ocean", "Toi: Ocean",
                    "#04141A", "#0A1F27", "#0F2D38", "#17414F",
                    "#E2F4F9", "#79A3B0", "#2FD3E0", "#57E39A", "#FF6482",
                    "#04161D", "#010507", "#0C3F4A", "#0A3440"),
    };

    private Themes() { }

    public static Theme byId(String id) {
        if (id != null) {
            for (Theme t : ALL) if (t.id.equals(id)) return t;
        }
        return ALL[0];
    }

    public static String allJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < ALL.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(ALL[i].toJson());
        }
        return sb.append(']').toString();
    }

    /** "#RRGGBB" -> {r, g, b} in 0..1, falling back to black on anything unparseable. */
    public static float[] rgb(String hex) {
        float[] out = new float[]{0f, 0f, 0f};
        if (hex == null) return out;
        String h = hex.trim();
        if (h.startsWith("#")) h = h.substring(1);
        if (h.length() != 6) return out;
        try {
            out[0] = Integer.parseInt(h.substring(0, 2), 16) / 255f;
            out[1] = Integer.parseInt(h.substring(2, 4), 16) / 255f;
            out[2] = Integer.parseInt(h.substring(4, 6), 16) / 255f;
        } catch (NumberFormatException ignored) { }
        return out;
    }
}
