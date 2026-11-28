package com.dsoft.vrcentury;

import android.content.Context;
import android.content.SharedPreferences;

/** All tunable VR settings in one place. Backed by SharedPreferences. */
public class Prefs {

    public static final String MODE_STANDALONE = "standalone";
    public static final String MODE_PC = "pc";
    public static final String MODE_MEDIA = "media";

    private static final String FILE = "vrcentury";
    private final SharedPreferences sp;

    /** Bumped whenever a stored default changes meaning; see {@link #migrate()}. */
    private static final int SETTINGS_VERSION = 3;

    public Prefs(Context ctx) {
        sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        migrate();
    }

    /**
     * "Ca man: lat doc" used to be the only way to correct panels that arrived
     * upside down, because the SurfaceTexture matrix was applied against the
     * wrong V convention. That is fixed in the renderer now, so an inherited
     * flipY would turn the whole world over again - drop it once.
     */
    private void migrate() {
        int was = sp.getInt("prefsVer", 0);
        if (was >= SETTINGS_VERSION) return;
        SharedPreferences.Editor e = sp.edit();
        if (was < 2) e.remove("flipY");
        // v3: the default theme went from light to dark. A stored "paper" from
        // before that would quietly win over the new default, so the key is
        // cleared once - anyone who has since picked a theme on purpose gets it
        // back by picking it again, which is one tap.
        if (was < 3) e.remove("theme");
        e.putInt("prefsVer", SETTINGS_VERSION).apply();
    }

    // ---- lens / optics -------------------------------------------------
    public float ipd()            { return f("ipd", 0.064f); }          // meters
    public float lensK1()         { return f("k1", 0.34f); }
    public float lensK2()         { return f("k2", 0.18f); }
    public float lensScale()      { return f("lensScale", 0.72f); }     // <1 = keep more FOV
    public float lensCenterX()    { return f("lensCx", 0.5f); }         // per-eye, 0..1
    public float chroma()         { return f("chroma", 0.012f); }
    public float fovY()           { return f("fov", 82f); }             // degrees
    public float superSample()    { return f("ss", 1.15f); }
    public boolean distortion()   { return b("distortion", true); }
    // ---- getting the picture the right way round -----------------------
    /** Mirror each eye left-right (fixes text that reads backwards). */
    public boolean flipX()        { return b("flipX", false); }
    /** Flip each eye top-bottom. flipX + flipY together = turned 180 degrees. */
    public boolean flipY()        { return b("flipY", false); }
    /** Send the left eye's image to the right half of the screen and back. */
    public boolean swapEyes()     { return b("swapEyes", false); }
    /**
     * Mirror only the PICTURE (desktop stream, photo, video, passthrough) and
     * leave the app's own buttons and text alone. flipX/flipY mirror the whole
     * eye buffer, which also mirrors every label - useless when the thing that
     * arrives reversed is the streamed image itself: the Windows icon on the
     * left of the real monitor showing up on the right inside the headset.
     */
    public boolean srcFlipX()     { return b("srcFlipX", false); }
    public boolean srcFlipY()     { return b("srcFlipY", false); }
    /** Last resort for a phone whose rotation sensor is genuinely reversed. */
    public boolean invertHead()   { return b("invertHead", false); }

    /** Which of the ten procedural environments fills the space, 0..9. */
    public int spaceStyle()       { return i("spaceStyle", 0); }

    // ---- panel / zoom --------------------------------------------------
    public float panelSpan()      { return f("panelSpan", 78f); }       // horizontal arc, degrees
    public float panelDistance()  { return f("panelDist", 3.0f); }      // meters
    public float panelCurve()     { return f("panelCurve", 1.0f); }     // 0 flat .. 1 curved
    public float mediaZoom()      { return f("mediaZoom", 1.0f); }      // extra multiplier

    // ---- interaction ---------------------------------------------------
    public int dwellMs()          { return i("dwell", 2000); }

    /** How a button gets pressed: {@link #SELECT_TAP} or {@link #SELECT_GAZE}. */
    public static final int SELECT_TAP = 0;
    public static final int SELECT_GAZE = 1;

    public int selectMode()       { return i("selectMode", SELECT_TAP); }
    public void setSelectMode(int m) { setI("selectMode", m == SELECT_GAZE ? SELECT_GAZE : SELECT_TAP); }
    public boolean tapToSelect()  { return selectMode() == SELECT_TAP; }
    /** How long the gaze must leave a button before it can fire again, ms. */
    public int dwellCooldownMs()  { return i("dwellCool", 900); }

    /**
     * Whether a page may open a second window - target="_blank", window.open,
     * and everything a popup script tries.
     *
     * On by default, which means BLOCKED by default. A tab in here is a screen
     * hanging in the room, and a site that opens three of them has furnished
     * the room for you; worse, the ones nobody asked for are the ones that open
     * by themselves. Links that need their own window still have "Tab mới".
     */
    public boolean blockPopups()  { return b("blockPopups", true); }
    /**
     * Scroll by staring at the top/bottom edge of a panel. Off by default now
     * that every scrollable page carries its own translucent scroll buttons -
     * edge-staring fired whenever you merely glanced at the top of a page.
     */
    public boolean edgeScroll()   { return b("edgeScroll", false); }
    public float headMouseSens()  { return f("headMouse", 3.2f); }
    public boolean headMouse()    { return b("headMouseOn", false); }
    /**
     * Whether looking at the streamed desktop moves its mouse pointer. Off by
     * default: turning your head should not drag the mouse across the desktop
     * of the machine you are trying to read.
     */
    public boolean gazeMouse()    { return b("gazeMouse", false); }

    // ---- background ----------------------------------------------------
    /** 0 = void grid, 1 = camera passthrough, 2 = plain black */
    public int background()       { return i("bg", 0); }
    public int cameraRotation()   { return i("camRot", 0); }
    /**
     * Screen brightness while in VR, 0..1, or -1 for "leave it to the system".
     * Set on the WINDOW, which overrides automatic brightness for as long as VR
     * is in front - otherwise the room lights decide how bright your headset is,
     * mid-film.
     */
    public float brightness()     { return f("brightness", -1f); }

    /** Digital zoom of the passthrough lens, 1 = wide. */
    public float cameraZoom()     { return f("camZoom", 1f); }
    /**
     * Extra quarter turns for the HAND mask, on top of the camera's own sensor
     * orientation. Separate from camRot on purpose: the passthrough picture goes
     * through the SurfaceTexture's transform matrix, the hand mask is read
     * straight off the YUV planes, and the two do not need the same correction.
     */
    public int handRotation()     { return i("handRot", 0); }
    /** Mirror the hand mask left-right (independent of the front-lens mirror). */
    public boolean handMirror()   { return b("handMirror", false); }
    /** 0 = back lens, 1 = front lens (CameraSource.FACING_*). */
    public int camFacing()        { return i("camFacing", 0); }
    /**
     * Whether the camera's hand tracker runs at all. On by itself this only
     * DRAWS and measures - it presses nothing.
     */
    public boolean handGestures() { return b("handGestures", false); }

    /**
     * Whether a PINCH may press what you are looking at, and two hands may
     * resize the screen.
     *
     * Still off by default and still separate from {@link #handGestures()}: the
     * tracker running is not consent to be clicked, and the ball game wants the
     * tracker without wanting presses. The old reason was stronger than that -
     * the tracker was a skin-colour blob detector, so a face, a wooden door or a
     * change of light all read as "the blob got smaller", which WAS the gesture,
     * and presses fired with nobody touching anything. That tracker is gone; a
     * pinch is now two fingertips measured against the hand's own span. Kept as
     * a switch on consent grounds, not on accuracy grounds.
     */
    public boolean handClick()    { return b("handClick", false); }
    public float overlayAlpha()   { return f("overlayAlpha", 1.0f); }

    // ---- screen edge ------------------------------------------------------
    /** What the border of a virtual screen looks like; see Shaders.VS_PANEL. */
    public static final int EDGE_SHARP = 0, EDGE_FADE = 1, EDGE_ROUND = 2,
            EDGE_VIGNETTE = 3, EDGE_HALO = 4;
    public static final String[] EDGE_NAMES = {
            "Sắc nét (như màn hình thật)",
            "Mờ dần vào không gian",
            "Bo góc, viền mềm",
            "Tối dần về viền",
            "Quầng sáng ngoài viền"
    };
    public int edgeStyle() {
        return Math.max(0, Math.min(EDGE_NAMES.length - 1, i("edgeStyle", EDGE_SHARP)));
    }
    /** Width of the soft band, as a percentage of the screen's height. */
    public int edgeSoft()         { return i("edgeSoft", 6); }

    // ---- pc streaming ---------------------------------------------------
    public String pcHost()        { return s("pcHost", ""); }
    public int pcPort()           { return i("pcPort", 47810); }
    public int streamW()          { return i("streamW", 1600); }
    public int streamH()          { return i("streamH", 900); }
    public int streamFps()        { return i("streamFps", 60); }
    /** 25 Mbps: this is a LAN, and 12 was leaving the picture soft on movement. */
    public int streamMbps()       { return i("streamMbps", 25); }

    // ---- this phone acting as the server ---------------------------------
    public int hostPort()         { return i("hostPort", 47810); }
    public int hostMaxW()         { return i("hostMaxW", 1280); }
    public int hostMaxH()         { return i("hostMaxH", 720); }
    public int hostFps()          { return i("hostFps", 30); }
    public int hostMbps()         { return i("hostMbps", 8); }
    /** 0 = off, 1 = internal playback capture, 2 = microphone. */
    public int hostAudio()        { return i("hostAudio", 1); }

    public String lastUrl()       { return s("lastUrl", "https://www.google.com"); }
    /** Page zoom for web panels, per cent. */
    public int pageZoom()         { return i("pageZoom", 100); }

    // ---- browsing history ---------------------------------------------------
    /**
     * Every page visited, newest first, one per line as {@code url \t title}.
     *
     * It used to hold only what had been TYPED into the address bar, which on
     * any real site is one entry - the domain you started at - while the twenty
     * pages you actually read left no trace. The pages are what a history is
     * for, so they are recorded as the window arrives at them; see
     * WebPanelSource.doUpdateVisitedHistory.
     *
     * A page seen again moves back to the front rather than appearing twice,
     * and the title is allowed to arrive late: it comes from a different
     * callback than the address does, so the first record of a page is often
     * addressed but unnamed and gets its name a moment later.
     */
    private static final int HISTORY_MAX = 60;

    private static final char HISTORY_SEP = '\t';

    public String history()       { return s("urlHistory", ""); }

    public void addHistory(String url) { addHistory(url, null); }

    public void addHistory(String url, String title) {
        String next = pushHistory(history(), url, title);
        if (next != null) setS("urlHistory", next);
    }

    /**
     * The list with this page moved to the front. Kept pure and separate from
     * the store so the ordering rules can be read - and checked - on their own.
     *
     * @return the new list, or null when there is nothing to record.
     */
    static String pushHistory(String existing, String url, String title) {
        if (url == null) return null;
        String u = url.trim();
        if (!worthRecording(u)) return null;
        String t = clean(title);

        String[] lines = existing == null ? new String[0] : existing.split("\n");

        // The line this page will become. A record arriving without a title
        // inherits the one it had before - the address is reported the moment
        // the window commits to the page and the name follows on its own
        // callback, so the nameless record is the earlier of the two, not a
        // page that has lost its name.
        String head = t.isEmpty() ? u : (u + HISTORY_SEP + t);
        if (t.isEmpty()) {
            for (String old : lines) {
                String o = old.trim();
                int sep = o.indexOf(HISTORY_SEP);
                if (sep > 0 && o.substring(0, sep).equals(u)) { head = o; break; }
            }
        }

        StringBuilder sb = new StringBuilder(head);
        int n = 1;
        for (String old : lines) {
            String o = old.trim();
            if (o.isEmpty() || n >= HISTORY_MAX) continue;
            int sep = o.indexOf(HISTORY_SEP);
            String oldUrl = sep < 0 ? o : o.substring(0, sep);
            if (oldUrl.equals(u)) continue;      // this one just moved to the front
            sb.append('\n').append(o);
            n++;
        }
        return sb.toString();
    }

    /** The app's own pages are furniture, not places the user went. */
    private static boolean worthRecording(String u) {
        return !(u.isEmpty()
                || u.startsWith("http://127.0.0.1")
                || u.startsWith("http://localhost")
                || u.startsWith("about:")
                || u.startsWith("data:")
                || u.startsWith("file:"));
    }

    /** A title is one line: the separators are structure here. */
    private static String clean(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').replace(HISTORY_SEP, ' ').trim();
        return t.length() > 120 ? t.substring(0, 120) : t;
    }

    public void clearHistory()    { setS("urlHistory", ""); }
    public String startMode()     { return s("mode", MODE_STANDALONE); }

    // ---- theme / environment colour ---------------------------------------
    /**
     * Dark by default. A panel in a headset is a light source a few centimetres
     * from the eye, and the buttons are the part that is always on screen. The
     * light themes are all still selectable.
     */
    public String theme()         { return s("theme", "midnight"); }
    public void setTheme(String v){ setS("theme", v); }
    /** Custom space colour "#RRGGBB"; empty means follow the theme. */
    public String bgColor()       { return s("bgColor", ""); }
    public void setBgColor(String v) { setS("bgColor", v == null ? "" : v); }
    public boolean showGrid()     { return b("showGrid", true); }

    // ---- slideshow ---------------------------------------------------------
    public int slideSeconds()     { return i("slideSec", 6); }
    public boolean slideAuto()    { return b("slideAuto", true); }
    public boolean slideLoop()    { return b("slideLoop", true); }

    // ---- head-tracking calibration ---------------------------------------
    /** Serialised 4x4 reference orientation, empty when never calibrated. */
    public String calibration()   { return s("calib", ""); }
    public void setCalibration(String v) { setS("calib", v == null ? "" : v); }
    public long calibratedAt()    { return sp.getLong("calibAt", 0L); }
    public void setCalibratedAt(long t) { sp.edit().putLong("calibAt", t).apply(); }

    public void clearCalibration() {
        sp.edit().remove("calib").remove("calibAt").apply();
    }

    // ---- generic accessors ---------------------------------------------
    public float f(String k, float d)     { return sp.getFloat(k, d); }
    public int i(String k, int d)         { return sp.getInt(k, d); }
    public boolean b(String k, boolean d) { return sp.getBoolean(k, d); }
    public String s(String k, String d)   { return sp.getString(k, d); }

    public void setF(String k, float v)   { sp.edit().putFloat(k, v).apply(); }
    public void setI(String k, int v)     { sp.edit().putInt(k, v).apply(); }
    public void setB(String k, boolean v) { sp.edit().putBoolean(k, v).apply(); }
    public void setS(String k, String v)  { sp.edit().putString(k, v).apply(); }

    private static final String[] FLOAT_KEYS = {
            "ipd", "k1", "k2", "lensScale", "lensCx", "chroma", "fov", "ss",
            "panelSpan", "panelDist", "panelCurve", "mediaZoom", "headMouse", "overlayAlpha",
            "camZoom", "brightness"
    };
    private static final String[] INT_KEYS = {
            "dwell", "bg", "camRot", "pcPort", "streamW", "streamH", "streamFps", "streamMbps",
            "slideSec", "dwellCool", "spaceStyle", "camFacing", "selectMode", "handRot",
            "pageZoom", "edgeStyle", "edgeSoft",
            "hostPort", "hostMaxW", "hostMaxH", "hostFps", "hostMbps", "hostAudio"
    };
    private static final String[] BOOL_KEYS = {
            "distortion", "edgeScroll", "headMouseOn", "handMirror", "handClick",
            "slideAuto", "slideLoop", "showGrid",
            "flipX", "flipY", "swapEyes", "invertHead", "gazeMouse", "handGestures",
            "srcFlipX", "srcFlipY", "blockPopups"
    };

    /** Stores a value coming from the web UI, using the declared type of the key. */
    public void setAuto(String key, String value) {
        String v = value == null ? "" : value.trim();
        for (String k : FLOAT_KEYS) {
            if (k.equals(key)) { setF(k, parseF(v, f(k, 0f))); return; }
        }
        for (String k : INT_KEYS) {
            if (k.equals(key)) { setI(k, (int) parseF(v, i(k, 0))); return; }
        }
        for (String k : BOOL_KEYS) {
            if (k.equals(key)) { setB(k, "true".equalsIgnoreCase(v) || "1".equals(v)); return; }
        }
        setS(key, v);
    }

    /** Reads any known key back as a string for the web UI. */
    public String getAuto(String key) {
        for (String k : FLOAT_KEYS) if (k.equals(key)) return String.valueOf(f(k, defF(k)));
        for (String k : INT_KEYS)   if (k.equals(key)) return String.valueOf(i(k, defI(k)));
        for (String k : BOOL_KEYS)  if (k.equals(key)) return String.valueOf(b(k, defB(k)));
        return s(key, "");
    }

    private float defF(String k) {
        switch (k) {
            case "ipd": return 0.064f;
            case "k1": return 0.34f;
            case "k2": return 0.18f;
            case "lensScale": return 0.72f;
            case "lensCx": return 0.5f;
            case "chroma": return 0.012f;
            case "fov": return 82f;
            case "ss": return 1.15f;
            case "camZoom": return 1f;
            case "brightness": return -1f;
            case "panelSpan": return 78f;
            case "panelDist": return 3.0f;
            case "panelCurve": return 1.0f;
            case "mediaZoom": return 1.0f;
            case "headMouse": return 3.2f;
            case "overlayAlpha": return 1.0f;
            default: return 0f;
        }
    }

    private int defI(String k) {
        switch (k) {
            case "pageZoom": return 100;
            case "edgeSoft": return 6;
            case "dwell": return 2000;
            case "dwellCool": return 900;
            case "spaceStyle": return 0;
            case "selectMode": return SELECT_TAP;
            case "pcPort": return 47810;
            case "streamW": return 1600;
            case "streamH": return 900;
            case "streamFps": return 60;
            case "streamMbps": return 12;
            case "slideSec": return 6;
            case "hostPort": return 47810;
            case "hostMaxW": return 1280;
            case "hostMaxH": return 720;
            case "hostFps": return 30;
            case "hostMbps": return 8;
            case "hostAudio": return 1;
            default: return 0;
        }
    }

    private boolean defB(String k) {
        switch (k) {
            case "distortion": return true;
            case "slideAuto": case "slideLoop": case "showGrid": return true;
            case "blockPopups": return true;
            default: return false;
        }
    }

    private static float parseF(String v, float fallback) {
        try { return Float.parseFloat(v); } catch (NumberFormatException e) { return fallback; }
    }

    public void resetOptics() {
        sp.edit().remove("k1").remove("k2").remove("lensScale").remove("lensCx")
                .remove("ipd").remove("fov").remove("chroma").remove("ss").apply();
    }
}
