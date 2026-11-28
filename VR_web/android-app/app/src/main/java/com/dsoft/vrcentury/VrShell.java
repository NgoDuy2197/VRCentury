package com.dsoft.vrcentury;

import android.content.Context;
import android.net.Uri;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Log;
import android.view.ViewGroup;

import com.dsoft.vrcentury.gl.BallGame;
import com.dsoft.vrcentury.gl.HandTracker;
import com.dsoft.vrcentury.gl.HeadTracker;
import com.dsoft.vrcentury.gl.FbxModel;
import com.dsoft.vrcentury.gl.GlbModel;
import com.dsoft.vrcentury.gl.ObjModel;
import com.dsoft.vrcentury.gl.Panel;
import com.dsoft.vrcentury.gl.VrRenderer;
import com.dsoft.vrcentury.net.LocalServer;
import com.dsoft.vrcentury.source.CameraSource;
import com.dsoft.vrcentury.source.ContentSource;
import com.dsoft.vrcentury.source.MediaSource;
import com.dsoft.vrcentury.source.StreamSource;
import com.dsoft.vrcentury.source.WebPanelSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The world model: which panels exist, what they show, and how the gaze
 * cursor talks to them. The renderer only reads from here.
 */
public class VrShell {

    private static final String TAG = "VrShell";

    public static final int PANEL_W = 1280;
    public static final int PANEL_H = 800;

    /**
     * Widest a page-of-buttons panel is allowed to get, in degrees.
     *
     * A Cardboard lens only passes the middle of the rendered picture cleanly -
     * the outer ring is where the barrel warp squeezes hardest and where the
     * lens itself cuts the picture off. A panel wider than that has its own
     * edges chewed off, which is what "the buttons are cut" looked like: the
     * page was not clipped, the panel simply ran past the glass.
     *
     * This is only the ceiling. The real limit is a fraction of the field of
     * view actually being rendered, which depends on the phone: a 16:9 screen
     * gives about 75 degrees per eye and a 20:9 screen about 88, so a span that
     * is comfortable on one phone runs off the edge of the other. See
     * {@link #uiMaxSpan()}.
     */
    public static final float UI_MAX_SPAN = 72f;

    /** Where the fittings want to sit, before the field of view is known. */
    private static final float BAR_SPAN = 62f;
    private static final float SKY_SPAN = 58f;
    private static final float DOCK_SPAN = 52f;
    private static final float PC_SPAN = 56f;

    /** Fraction of the rendered FOV a page read edge to edge may occupy. */
    private static final float UI_FOV_SHARE = 0.72f;
    /** Same for a web page: it is looked at, not scanned, so it may be wider. */
    private static final float WEB_FOV_SHARE = 0.82f;

    /**
     * Where the control board sits, in degrees around the viewer. Positive yaw
     * turns left, so this is to the RIGHT, and past 90 puts it slightly behind
     * the shoulder - out of the way of the content, but one head turn away.
     */
    public static final float BAR_YAW = -122f;

    /** The ceiling tab strip: look up and the open tabs are there. */
    public static final float SKY_PITCH = 54f;
    /** The app buttons, pinned low in front so a glance down always finds them. */
    public static final float DOCK_PITCH = -40f;
    /**
     * Where the collapsed dock goes once every button is hidden: straight
     * BEHIND the viewer. Hiding the buttons is for watching something, and a
     * tab tucked under the chin is still inside the picture - a glance down
     * mid-film found it, and it is exactly the sort of thing a headset should
     * not have hovering in shot. Behind the back it cannot be in the way of
     * anything, and turning round is a deliberate act rather than an
     * accident. Slightly below the horizon so a half turn lands on it
     * without also having to look up.
     */
    public static final float DOCK_HIDDEN_YAW = 180f;
    public static final float DOCK_HIDDEN_PITCH = -8f;

    private final Context ctx;
    private final Prefs prefs;
    private final HeadTracker head;
    private final ViewGroup webHost;
    private final LocalServer server;
    private GLSurfaceView glView;
    private VrRenderer renderer;

    private final CopyOnWriteArrayList<Panel> panels = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Runnable> glTasks = new ConcurrentLinkedQueue<>();
    private int nextPanelId = 1;

    private Panel barPanel;                   // control board, off to the right
    private Panel skyPanel;                   // tab strip on the ceiling
    private Panel dockPanel;                  // app buttons, below the content
    private Panel pcPanel;                    // status card while the PC stream has no picture
    private Panel cameraPanel;                // the phone's camera shown as a window
    private Panel overlayPanel;               // picture floating over the camera view
    private volatile Panel focused;
    private volatile BallGame ball;

    private CameraSource camera;
    private volatile MediaSource environment; // 180/360 photo or video used as the world
    private StreamSource stream;
    private HandTracker hands;

    private final float[] camTexM = new float[16];

    /**
     * Horizontal field of view being rendered, in degrees. Pushed in by the
     * renderer because it is the only place that knows both the eye viewport
     * and the FOV setting, and it changes when the user tunes the lens.
     */
    private volatile float hFovDeg = 88f;

    // ---- gaze state ------------------------------------------------------
    private volatile boolean onTarget = false;
    private volatile float dwellProgress = 0f;
    private volatile float gazeDistance = 3f;
    private Panel dwellPanel;
    private float dwellU, dwellV, dwellMs;
    /** Box of the button the countdown is anchored to; null = unknown, use a radius. */
    private float[] dwellRect;
    private long lastClickAt = 0;
    private Panel blockPanel;                 // spot already clicked: must look away first
    private float blockU, blockV;
    private float[] blockRect;
    private float calibCountdownMs = 0f;      // delayed recenter, see recenterIn()
    private float noHandMs = 0f;              // how long the tracker has seen nothing
    private boolean handWasSeen = false;
    private long lastHoverAt = 0;
    private float scrollAccum = 0f;
    private float lastYaw = 0f, lastPitch = 0f;
    private boolean haveLastAngles = false;
    private volatile String toast = "";

    // last spot the gaze touched, so a hand gesture can click it
    private volatile Panel lastHitPanel;
    private volatile float lastHitU, lastHitV;
    private volatile boolean gestureClickPending = false;
    private float gestureBaseSpan = 0f;
    private volatile float gestureSpanWanted = 0f;

    public VrShell(Context ctx, Prefs prefs, HeadTracker head, ViewGroup webHost, LocalServer server) {
        this.ctx = ctx;
        this.prefs = prefs;
        this.head = head;
        this.webHost = webHost;
        this.server = server;
        Matrix.setIdentityM(camTexM, 0);
    }

    public void attach(GLSurfaceView view, VrRenderer r) {
        this.glView = view;
        this.renderer = r;
    }

    public Prefs prefs() { return prefs; }
    public HeadTracker head() { return head; }
    public List<Panel> panels() { return panels; }
    public Panel focused() { return focused; }
    public String consumeToast() { String t = toast; toast = ""; return t; }
    /** Shows a line on the status bars; read once by the UI. */
    public void toast(String msg) { toast = msg == null ? "" : msg; }

    /**
     * Called by the renderer with the horizontal FOV it is actually drawing.
     * Panel widths are re-derived from it, so the fittings stay inside the glass
     * on a narrow 16:9 phone as well as on a wide one.
     */
    public void setRenderedHFov(float deg) {
        if (deg < 40f || deg > 170f) return;
        if (Math.abs(deg - hFovDeg) < 0.5f) return;
        hFovDeg = deg;
        post(this::applyFovLimits);
    }

    /** Widest a web page may be drawn, given the FOV actually available. */
    public float uiMaxSpan() {
        return Math.min(UI_MAX_SPAN, hFovDeg * WEB_FOV_SHARE);
    }

    /** Widest one of the app's own fittings may be drawn. */
    private float furnitureSpan(float wanted) {
        return Math.min(wanted, hFovDeg * UI_FOV_SHARE);
    }

    private void applyFovLimits() {
        if (barPanel != null) barPanel.spanDeg = furnitureSpan(BAR_SPAN);
        if (skyPanel != null) skyPanel.spanDeg = furnitureSpan(SKY_SPAN);
        if (dockPanel != null && !chromeHidden) dockPanel.spanDeg = furnitureSpan(DOCK_SPAN);
        if (pcPanel != null) pcPanel.spanDeg = furnitureSpan(PC_SPAN);
        applyPanelSizes();                   // sizes only: never move a window
    }

    /** Runs a task on the GL thread (GL objects must only be touched there). */
    public void post(Runnable r) {
        if (glView != null) glView.queueEvent(r);
        else glTasks.add(r);
    }

    public void runGlTasks() {
        Runnable r;
        while ((r = glTasks.poll()) != null) {
            try { r.run(); } catch (Throwable t) { Log.w(TAG, "gl task failed", t); }
        }
    }

    /** Called once the GL context exists; builds the default scene. */
    public void onGlReady() {
        if (!panels.isEmpty()) return;
        post(this::buildDefaultScene);
    }

    private void buildDefaultScene() {
        barPanel = new Panel(0);
        // Every in-VR control lives on this one board, and it is NOT head
        // locked: a panel that follows your head slides away exactly when you
        // turn to read it, so it can never be looked at squarely. It is parked
        // off to the right and a little behind instead - turn your head to it,
        // and it stays where you left it.
        barPanel.onTop = true;
        barPanel.headLocked = false;
        barPanel.radius = 2.3f;
        // Comfortably inside the field of view, edges included: at 78 degrees
        // the left and right columns of buttons sat in the part of the picture
        // the lens crops away.
        barPanel.spanDeg = furnitureSpan(BAR_SPAN);
        barPanel.yawDeg = BAR_YAW;
        barPanel.pitchDeg = -6f;
        barPanel.curve = 1f;
        barPanel.title = "bar";
        WebPanelSource bar = new WebPanelSource(ctx, webHost, 1280, 900);
        bar.setListener(new WebPanelSource.Listener() {
            @Override public void onNewWindowRequested(String url) { openWindow(url); }
            @Override public void onTitleChanged(WebPanelSource s, String t) { }
        });
        barPanel.source = bar;
        bar.setSoftwareDraw(true);           // furniture: see furniturePanel
        barPanel.uiPanel = true;
        panels.add(barPanel);
        attachBridge(bar);
        bar.loadUrl(server.baseUrl() + "/bar.html");

        skyPanel = furniturePanel("/tabs.html", 1180, 640, 2.5f,
                furnitureSpan(SKY_SPAN), 0f, SKY_PITCH);
        // Three rows of three buttons plus the volume and brightness strips.
        dockPanel = furniturePanel("/dock.html", 1180, 660, 2.0f,
                furnitureSpan(DOCK_SPAN), 0f, DOCK_PITCH);

        String mode = prefs.startMode();
        if (Prefs.MODE_PC.equals(mode) && !prefs.pcHost().isEmpty()) {
            connectPc(prefs.pcHost(), prefs.pcPort());
        } else if (Prefs.MODE_MEDIA.equals(mode)) {
            // Straight into the album list instead of the web tab: this mode is
            // for looking at photos, so that is what it should open on.
            openWindow(server.baseUrl() + "/?tab=gallery");
        } else {
            openWindow(server.baseUrl() + "/");
        }
    }

    /**
     * One of the app's fixed fittings: a small page pinned somewhere around the
     * viewer, world-fixed so it can be looked at squarely, and never counted as
     * content - it is not a tab and it does not move when windows are laid out.
     */
    private Panel furniturePanel(String path, int w, int h,
                                 float radius, float span, float yaw, float pitch) {
        Panel p = new Panel(nextPanelId++);
        p.headLocked = false;
        p.radius = radius;
        p.spanDeg = span;
        p.yawDeg = yaw;
        p.pitchDeg = pitch;
        p.curve = 1f;
        p.uiPanel = true;
        p.onTop = true;                          // the fittings are the top layer
        p.title = path;
        WebPanelSource src = new WebPanelSource(ctx, webHost, w, h);
        src.setListener(new WebPanelSource.Listener() {
            @Override public void onNewWindowRequested(String u) { openWindow(u); }
            @Override public void onTitleChanged(WebPanelSource s, String t) { }
        });
        p.source = src;
        // Furniture is static and never holds a video, so it is PINNED to the
        // cheap path - setSoftwareDraw turns the automatic choice off, which is
        // what we want here: no amount of polling will ever find a video in the
        // control board. See WebPanelSource.softwareDraw.
        src.setSoftwareDraw(true);
        panels.add(p);
        attachBridge(src);
        src.loadUrl(server.baseUrl() + path);
        return p;
    }

    private boolean isFurniture(Panel p) {
        return p == barPanel || p == skyPanel || p == dockPanel || p == pcPanel
                || p == overlayPanel;
    }

    private void attachBridge(WebPanelSource src) {
        src.addJsInterface(new VrBridge(this, src), "VR");
    }

    // ---- panel management -------------------------------------------------

    public Panel openWindow(String url) {
        WebPanelSource src = new WebPanelSource(ctx, webHost, PANEL_W, PANEL_H);
        final Panel p = newPanel();
        src.setListener(new WebPanelSource.Listener() {
            @Override public void onNewWindowRequested(String u) {
                if (prefs.blockPopups()) {
                    toast = "\u0110\u00e3 ch\u1eb7n trang t\u1ef1 m\u1edf tab m\u1edbi";
                    return;
                }
                post(() -> openWindow(u));
            }
            @Override public void onTitleChanged(WebPanelSource s, String t) { }
            @Override public void onPageLoaded(WebPanelSource s, String u, String t) {
                // Where the window IS, not where it was sent. A link followed
                // inside the page, a redirect, a single-page app pushing its own
                // history: all of them land here and none of them go through
                // navigateHere, so this is the only place that sees them.
                if (u == null || u.isEmpty()) return;
                final boolean ours = u.startsWith(server.baseUrl());
                post(() -> p.uiPanel = ours);
                prefs.addHistory(u, t);
            }
        });
        p.source = src;
        p.title = url;
        // No stored cap: whether this window is a page of our own buttons (and
        // therefore capped) is decided by uiPanel, which changes as it is
        // navigated. See spanFor().
        // Our own pages may be dwell-clicked; a website may not.
        p.uiPanel = url != null && url.startsWith(server.baseUrl());
        panels.add(p);
        focused = p;
        attachBridge(src);
        src.setPageZoom(prefs.pageZoom());
        src.loadUrl(url);
        placeNewWindow(p);               // beside the others, not instead of them
        prefs.setS("lastUrl", url);
        // History is NOT written here. What was asked for and what the window
        // arrives at are different things - a redirect, a search that resolves,
        // a login wall - and the history wants the second one. onPageLoaded has
        // it, and it also has every page reached after this one.
        return p;
    }

    /**
     * Navigates the window you are already looking at instead of stacking a new
     * one in front of it. Opening every address in its own panel meant that
     * three links in you had three overlapping screens fighting over the same
     * space; a browser replaces the page and offers a New Tab button, so this
     * does too.
     */
    public Panel navigateHere(String url) {
        Panel target = focused;
        if (target == null || isFurniture(target) || !(target.source instanceof WebPanelSource)) {
            target = null;
            List<Panel> content = contentPanels();
            for (int i = content.size() - 1; i >= 0; i--) {
                Panel p = content.get(i);
                if (p.visible && p.source instanceof WebPanelSource) { target = p; break; }
            }
        }
        if (target == null) return openWindow(url);

        ((WebPanelSource) target.source).loadUrl(url);
        target.title = url;
        target.uiPanel = url != null && url.startsWith(server.baseUrl());
        focused = target;
        prefs.setS("lastUrl", url);
        return target;
    }

    public Panel openHome() {
        return navigateHere(server.baseUrl() + "/");
    }

    /**
     * The phone's own camera as a window you can park anywhere, rather than as
     * the whole background. The lens is shared with passthrough, so this panel
     * must never release it.
     */
    public void openCameraWindow() {
        prefs.setI("camFacing", CameraSource.FACING_BACK);
        enableCamera();
        post(() -> {
            if (cameraPanel != null && panels.contains(cameraPanel)) {
                cameraPanel.source = camera;
                focused = cameraPanel;
                centerOn(cameraPanel);
                return;
            }
            Panel p = newPanel();
            p.source = camera;
            p.sharedSource = true;
            p.interactive = false;
            p.flipContent = true;
            p.title = "Camera";
            p.aspect = 16f / 9f;
            cameraPanel = p;
            panels.add(p);
            focused = p;
            layoutWindows();
            centerOn(p);
        });
    }

    private Panel newPanel() {
        Panel p = new Panel(nextPanelId++);
        p.radius = prefs.panelDistance();
        p.spanDeg = prefs.panelSpan() * prefs.mediaZoom();
        p.curve = prefs.panelCurve();
        p.aspect = 16f / 9f;
        return p;
    }

    /**
     * Arranges every content window in an arc around the viewer - and MOVES
     * them, so this is only for when the set of windows changes or the user asks
     * for it. Changing the screen size runs {@link #applyPanelSizes()} instead.
     */
    /**
     * Puts ONE new window next to the others without touching them.
     *
     * This is why the world lurched sideways while you were tapping. Anything
     * that opened a window - a link with target=_blank, a tap that landed on
     * one - called layoutWindows(), and that re-centres the whole arc:
     * start = -step * (n - 1) / 2. Going from one window to two moves the first
     * one from straight ahead to half a step off to the side, so the page you
     * were reading slides out from under your gaze at the moment you press
     * something. Nothing was wrong with the press; the furniture moved.
     *
     * A browser does not rearrange your other tabs when one opens, and neither
     * does this now. layoutWindows() is still there for the explicit "tidy
     * these up" action.
     */
    private void placeNewWindow(Panel fresh) {
        List<Panel> content = contentPanels();
        float span = prefs.panelSpan() * prefs.mediaZoom();
        float step = Math.min(span + 6f, 170f);
        float uiMax = uiMaxSpan();

        fresh.spanDeg = spanFor(fresh, span, uiMax);
        fresh.radius = prefs.panelDistance();
        fresh.curve = prefs.panelCurve();
        fresh.pitchDeg = 0f;

        // Beside whatever is furthest round already, on the right.
        float right = 0f;
        boolean any = false;
        for (int i = 0; i < content.size(); i++) {
            Panel p = content.get(i);
            if (p == fresh) continue;
            if (!any || p.yawDeg > right) { right = p.yawDeg; any = true; }
        }
        fresh.yawDeg = any ? right + step : 0f;
    }

    public void layoutWindows() {
        List<Panel> content = contentPanels();
        int n = content.size();
        if (n == 0) return;
        float span = prefs.panelSpan() * prefs.mediaZoom();
        float step = Math.min(span + 6f, 170f);
        float start = -step * (n - 1) / 2f;
        float uiMax = uiMaxSpan();
        for (int i = 0; i < n; i++) {
            Panel p = content.get(i);
            p.spanDeg = spanFor(p, span, uiMax);
            p.radius = prefs.panelDistance();
            p.curve = prefs.panelCurve();
            p.yawDeg = start + step * i;
            p.pitchDeg = 0f;
        }
    }

    /**
     * Re-derives size, distance and curvature for every window WITHOUT moving
     * anything. Changing the screen size used to run the full arranger, so a
     * window you had thrown to the left jumped back to the middle and the whole
     * world appeared to twitch on every press.
     */
    public void applyPanelSizes() {
        float span = prefs.panelSpan() * prefs.mediaZoom();
        float uiMax = uiMaxSpan();
        for (Panel p : contentPanels()) {
            p.spanDeg = spanFor(p, span, uiMax);
            p.radius = prefs.panelDistance();
            p.curve = prefs.panelCurve();
        }
    }

    /**
     * How wide this window may be. The cap is for the app's OWN pages, whose
     * whole point is that every button stays inside the glass; a website, a
     * video or the desktop stream may be as big as the user asks for. The cap
     * used to apply to every web panel, which is why cycling the screen size
     * looked broken: 90, 120, 160 and 220 all clamped to the same 72 degrees, so
     * most presses changed nothing at all.
     */
    private float spanFor(Panel p, float span, float uiMax) {
        if (p.uiPanel) return Math.min(span, uiMax);
        return p.maxSpanDeg > 0f ? Math.min(span, p.maxSpanDeg) : span;
    }

    /**
     * One step out of whatever is in front of you, in the order you would want
     * it: leave the game, stop the album, drop the 360 environment, close the
     * picture, then go back in the page's own history.
     *
     * "Quay lai" used to call goBack() on the WebView that hosts the button -
     * the control board - whose history is empty, so the button did nothing at
     * all while a video was playing. Back has to mean back out of the thing you
     * are looking at.
     *
     * Once those layers are off, Back is the PREVIOUS PAGE, the way it is in
     * every browser. It used to jump straight to the home page from anywhere,
     * on the argument that a site pushing a history entry per click makes
     * stepping back a slow walk sideways - but that trades a slow way home for
     * no way back at all, and the home page is one button away regardless. So:
     * one step back while the window has anywhere to step to, home when it does
     * not, and only then nothing.
     *
     * @return false only when there is genuinely nothing left to leave.
     */
    public boolean goBack() {
        if (chromeHidden) { showChrome(); return true; }
        if (ball != null) { stopBallGame(); post(this::openHome); return true; }
        if (slideshowOn || slidePanel != null || slideSource != null) {
            stopSlideshow();
            post(this::openHome);
            toast = "\u0110\u00e3 d\u1eebng chi\u1ec1u \u1ea3nh - v\u1ec1 trang ch\u1ee7";
            return true;
        }
        if (camViewOn) { stopCameraView(); post(this::openHome); return true; }
        if (environment != null) {
            clearEnvironment();
            post(this::openHome);
            toast = "\u0110\u00e3 t\u1eaft \u1ea3nh 360 - v\u1ec1 trang ch\u1ee7";
            return true;
        }

        Panel f = focused;
        if (f == null || isFurniture(f) || !f.visible) f = lastContentPanel();

        // A picture, a video, the desktop stream: leaving it means closing it,
        // un-parking the windows it was shown alone in front of, and landing on
        // the home page rather than opening a second copy of it.
        if (f != null && !(f.source instanceof WebPanelSource)) {
            closePanel(f.id);
            post(this::restoreContent);
            post(this::openHome);
            return true;
        }

        // One entry back inside the window in front. canGoBackNow is a cached
        // answer refreshed on every arrival, because WebView.canGoBack may only
        // be asked on the UI thread and this runs on the GL one.
        if (f != null && f.source instanceof WebPanelSource) {
            WebPanelSource w = (WebPanelSource) f.source;
            if (w.canGoBackNow()) {
                w.goBack();
                return true;
            }
        }

        // Nowhere back to go: the home page, and then nothing.
        if (f != null && onHomePage(f)) return false;      // already there
        post(this::openHome);
        return true;
    }

    /** True when this window is already showing the app's own home page. */
    private boolean onHomePage(Panel p) {
        if (!(p.source instanceof WebPanelSource)) return false;
        String u = ((WebPanelSource) p.source).url();
        if (u == null) return false;
        String home = server.baseUrl() + "/";
        return u.equals(home) || u.equals(server.baseUrl())
                || u.startsWith(home + "?") || u.startsWith(home + "index.html");
    }

    /** The last visible content window, or null when there are none. */
    private Panel lastContentPanel() {
        List<Panel> content = contentPanels();
        for (int i = content.size() - 1; i >= 0; i--) {
            Panel p = content.get(i);
            if (p.visible && p.source != null) return p;
        }
        return null;
    }

    public List<Panel> contentPanels() {
        List<Panel> out = new ArrayList<>();
        for (Panel p : panels) if (!isFurniture(p)) out.add(p);
        return out;
    }

    public void closePanel(final int id) {
        post(() -> {
            for (Panel p : panels) {
                if (p.id == id && !isFurniture(p)) {
                    panels.remove(p);
                    if (p == cameraPanel) { cameraPanel = null; releaseCameraIfUnused(); }
                    if (p.source != null && !p.sharedSource) p.source.release();
                    if (p.source == stream) stream = null;
                    if (p == pcPanel) pcPanel = null;
                    if (p == slidePanel) {
                        slidePanel = null;
                        slideshowOn = false;
                        slides.clear();
                        slideSource = null;
                        restoreContent();
                    }
                    if (focused == p) focused = panels.size() > 1 ? panels.get(panels.size() - 1) : null;
                    break;
                }
            }
            layoutWindows();
        });
    }

    public void closeAllContent() {
        post(() -> {
            for (Panel p : contentPanels()) {
                panels.remove(p);
                if (p.source != null && !p.sharedSource) p.source.release();
            }
            cameraPanel = null;
            removePcPanel();
            stream = null;
            focused = null;
        });
    }

    public void focusPanel(int id) {
        for (Panel p : panels) if (p.id == id) { focused = p; break; }
        centerOn(focused);
    }

    /** Moves a panel so it sits straight ahead, pushing the rest aside. */
    public void centerOn(Panel target) {
        if (target == null) return;
        List<Panel> content = contentPanels();
        float step = Math.min(prefs.panelSpan() * prefs.mediaZoom() + 6f, 170f);
        int idx = content.indexOf(target);
        if (idx < 0) return;
        for (int i = 0; i < content.size(); i++) {
            content.get(i).yawDeg = (i - idx) * step;
        }
    }

    /** Throws the focused window to the given slot: -1 left, 0 center, 1 right, 2 up. */
    public void moveFocused(int slot) {
        Panel p = focused;
        if (p == null || isFurniture(p)) return;
        float span = p.spanDeg;
        switch (slot) {
            case -1: p.yawDeg = -(span + 6f); p.pitchDeg = 0f; break;
            case 1:  p.yawDeg = span + 6f;    p.pitchDeg = 0f; break;
            case 2:  p.yawDeg = 0f;           p.pitchDeg = 34f; break;
            default: p.yawDeg = 0f;           p.pitchDeg = 0f; break;
        }
    }

    /** Opens the current page of the focused window in a brand new window. */
    public void detachTab() {
        Panel p = focused;
        if (p != null && !isFurniture(p) && p.source instanceof WebPanelSource) {
            String u = ((WebPanelSource) p.source).url();
            if (u != null && !u.isEmpty()) openWindow(u);
        }
    }

    // ---- media ------------------------------------------------------------

    public void openMedia(String uriString, boolean video, int projection) {
        Uri uri = Uri.parse(uriString);
        if (projection == MediaSource.PROJ_FLAT) {
            MediaSource src = new MediaSource(ctx, uri, video, projection);
            Panel p = newPanel();
            p.source = src;
            p.title = uriString;
            p.interactive = false;
            p.flipContent = true;
            panels.add(p);
            focused = p;
            layoutWindows();
            soloContent(p);
        } else {
            post(() -> {
                if (environment != null) environment.release();
                environment = new MediaSource(ctx, uri, video, projection);
            });
        }
    }

    public void clearEnvironment() {
        post(() -> {
            if (environment != null) { environment.release(); environment = null; }
        });
    }

    // ---- album slideshow ---------------------------------------------------

    /** One entry of the album being shown. */
    private static final class Slide {
        final String uri;
        final boolean video;
        Slide(String uri, boolean video) { this.uri = uri; this.video = video; }
    }

    private final List<Slide> slides = new ArrayList<>();
    private int slideIndex = 0;
    private int slideProjection = MediaSource.PROJ_FLAT;
    private float slideElapsedMs = 0f;
    private volatile boolean slideshowOn = false;
    private volatile Panel slidePanel;
    private volatile MediaSource slideSource;
    private String albumName = "";

    /**
     * Opens a whole album. The payload is one item per line, "uri|0" for a photo
     * and "uri|1" for a clip - a plain format instead of JSON because it crosses
     * the JS bridge and must not depend on a hand-written parser being clever.
     * Order is exactly what the gallery page showed.
     */
    public void openAlbum(String itemsJson, int startIndex, int projection, String name) {
        final List<Slide> parsed = parseSlides(itemsJson);
        if (parsed.isEmpty()) { toast = "Th\u01b0 m\u1ee5c r\u1ed7ng"; return; }
        post(() -> {
            stopSlideshowInternal();
            slides.clear();
            slides.addAll(parsed);
            slideIndex = Math.max(0, Math.min(parsed.size() - 1, startIndex));
            slideProjection = projection;
            albumName = name == null ? "" : name;
            slideshowOn = true;
            showSlide(slideIndex);
        });
    }

    private static List<Slide> parseSlides(String payload) {
        List<Slide> out = new ArrayList<>();
        if (payload == null || payload.isEmpty()) return out;
        for (String line : payload.split("\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            int bar = l.lastIndexOf('|');
            if (bar <= 0) continue;
            out.add(new Slide(l.substring(0, bar), "1".equals(l.substring(bar + 1).trim())));
        }
        return out;
    }

    private void showSlide(int index) {
        if (slides.isEmpty()) return;
        slideIndex = ((index % slides.size()) + slides.size()) % slides.size();
        Slide s = slides.get(slideIndex);
        slideElapsedMs = 0f;

        MediaSource src = new MediaSource(ctx, Uri.parse(s.uri), s.video, slideProjection);
        src.setLoop(false);                       // must end so the next one can start

        if (slideProjection == MediaSource.PROJ_FLAT) {
            if (slidePanel == null) {
                slidePanel = newPanel();
                slidePanel.interactive = false;
                slidePanel.flipContent = true;
                panels.add(slidePanel);
            }
            MediaSource old = slideSource;
            slidePanel.source = src;
            slidePanel.title = "album " + (slideIndex + 1) + "/" + slides.size();
            focused = slidePanel;
            if (old != null) old.release();
            layoutWindows();
            // Looking at photos means looking at photos: park the web windows
            // instead of leaving them side by side with the picture.
            soloContent(slidePanel);
        } else {
            MediaSource old = environment;
            environment = src;
            if (old != null) old.release();
            soloContent(null);                 // 180/360 fills the world by itself
        }
        slideSource = src;
    }

    /** Shows only {@code keep} (null = none) and parks every other window. */
    private void soloContent(Panel keep) {
        for (Panel p : contentPanels()) {
            if (p == keep) {
                p.visible = true;
                p.yawDeg = 0f;
                p.pitchDeg = 0f;
            } else {
                p.visible = false;
            }
        }
    }

    private void restoreContent() {
        for (Panel p : contentPanels()) p.visible = true;
        layoutWindows();
    }

    /** Advances on the frame clock: images on a timer, videos when they end. */
    private void updateSlideshow(float dtMs) {
        if (!slideshowOn || slideSource == null || slides.isEmpty()) return;

        if (slideSource.isVideo()) {
            // "Tu dong chuyen" used to be honoured for photos only, so a video
            // album always rolled on to the next clip whatever the setting said.
            if (slideSource.finished() && prefs.slideAuto()) next(true);
            return;
        }
        if (!prefs.slideAuto()) return;
        if (!slideSource.hasFrame()) return;      // do not count while still decoding

        slideElapsedMs += dtMs;
        if (slideElapsedMs >= Math.max(1, prefs.slideSeconds()) * 1000f) next(true);
    }

    private void next(boolean automatic) {
        if (slides.isEmpty()) return;
        if (automatic && !prefs.slideLoop() && slideIndex == slides.size() - 1) {
            slideshowOn = false;
            toast = "het album";
            return;
        }
        showSlide(slideIndex + 1);
    }

    public void slideNext() { post(() -> { if (!slides.isEmpty()) showSlide(slideIndex + 1); }); }
    public void slidePrev() { post(() -> { if (!slides.isEmpty()) showSlide(slideIndex - 1); }); }

    public void stopSlideshow() { post(this::stopSlideshowInternal); }

    private void stopSlideshowInternal() {
        slideshowOn = false;
        slides.clear();
        if (slidePanel != null) {
            panels.remove(slidePanel);
            if (slidePanel.source != null) slidePanel.source.release();
            slidePanel = null;
        }
        if (slideSource != null && slideSource == environment) {
            environment.release();
            environment = null;
        }
        slideSource = null;
        albumName = "";
        restoreContent();
    }

    public String slideStateJson() {
        MediaSource s = slideSource;
        return "{\"on\":" + (slideshowOn && !slides.isEmpty())
                + ",\"index\":" + (slides.isEmpty() ? 0 : slideIndex + 1)
                + ",\"count\":" + slides.size()
                + ",\"album\":\"" + albumName.replace("\"", "") + "\""
                + ",\"video\":" + (s != null && s.isVideo())
                + ",\"seconds\":" + prefs.slideSeconds()
                + ",\"auto\":" + prefs.slideAuto()
                + ",\"loop\":" + prefs.slideLoop() + "}";
    }

    public MediaSource focusedMedia() {
        if (slideSource != null) return slideSource;
        Panel p = focused;
        if (p != null && p.source instanceof MediaSource) return (MediaSource) p.source;
        if (environment != null) return environment;
        return null;
    }

    // ---- camera passthrough ------------------------------------------------

    /* ---- who owns the lens -------------------------------------------------
       FIVE separate features want the rear camera: the passthrough background,
       hand-gesture control, the rear-camera object view, the camera-as-a-window
       panel, and the ball game. There is one lens.

       Every one of them used to close it with its own guard, and every one of
       those guards knew about only some of the others - the common one being
       "close it unless hand gestures are on". So:

         - open the camera WINDOW, then switch the passthrough background off,
           and the window went dead. Its own comment says "this panel must never
           release it", but nothing stopped anybody else from releasing it.
         - in the object view, press the camera button: the background went to 0,
           the lens closed, the model was left floating over nothing, and leaving
           the mode then wrote the saved background back over whatever you had
           just chosen.

       That is the whole shape of "I used this feature and it stopped working
       because another one like it was on". Now there is one question - does
       ANYTHING still need the lens - asked in one place. */

    /** True while any feature still needs the camera open. */
    private boolean cameraNeeded() {
        return prefs.background() == 1
                || prefs.handGestures()
                || camViewOn
                || cameraPanel != null
                || ball != null;
    }

    /** Closes the lens if, and only if, nothing is still using it. */
    private void releaseCameraIfUnused() {
        if (!cameraNeeded()) disableCamera();
    }

    /**
     * The camera background, on or off.
     *
     * A loaded 360 photo or video WINS over this in the renderer - drawBackground
     * draws the environment and returns before it ever looks at this setting - so
     * asking for the camera while one is open used to do nothing at all, with no
     * hint as to why. Asking for the camera is unambiguous, so the environment
     * goes.
     */
    public void setBackground(int mode) {
        prefs.setI("bg", mode);
        if (mode == 1) {
            if (environment != null) clearEnvironment();
            enableCamera();
        } else {
            releaseCameraIfUnused();
        }
    }

    public int backgroundMode() { return prefs.background(); }

    /** True while the lens is open, for either passthrough or gesture tracking. */
    public boolean cameraRunning() { return camera != null; }

    public void enableCamera() {
        post(() -> {
            if (camera != null) return;
            if (!CameraSource.hasPermission(ctx)) {
                toast = "Ch\u01b0a cho quy\u1ec1n camera - m\u1edf l\u1ea1i app v\u00e0 b\u1ea5m Cho ph\u00e9p";
                return;
            }
            if (prefs.handGestures() && hands == null) buildHandTracker();
            camera = new CameraSource(ctx, prefs.camFacing(),
                    prefs.handGestures() ? hands : null);
            camera.setZoom(prefs.cameraZoom());
        });
    }

    public void disableCamera() {
        post(() -> {
            if (camera != null) { camera.release(); camera = null; }
        });
    }

    /** Reopens the lens with the current facing / analyzer settings. */
    private void restartCamera() {
        post(() -> {
            boolean wanted = camera != null;
            if (camera != null) { camera.release(); camera = null; }
            if (!wanted) return;
            if (prefs.handGestures() && hands == null) buildHandTracker();
            camera = new CameraSource(ctx, prefs.camFacing(),
                    prefs.handGestures() ? hands : null);
            camera.setZoom(prefs.cameraZoom());
        });
    }

    /** Camera on/off as one button: passthrough background plus the gesture feed. */
    public void toggleCamera() {
        if (camera != null && prefs.background() == 1) {
            prefs.setI("bg", 0);
            releaseCameraIfUnused();
            // Say what actually happened. The lens legitimately stays open when
            // something else is still using it, and a button that reports "off"
            // while the camera light is on is how you lose trust in it.
            toast = cameraNeeded()
                    ? "N\u1ec1n camera: T\u1eaeT (\u1ed1ng k\u00ednh v\u1eabn m\u1edf cho "
                      + "ch\u1ee9c n\u0103ng kh\u00e1c)"
                    : "Camera: T\u1eaeT";
        } else {
            prefs.setI("bg", 1);
            if (environment != null) clearEnvironment();       // it would win otherwise
            enableCamera();
            toast = "Camera: B\u1eacT";
        }
    }

    /** Front <-> back. Gesture tracking follows whichever lens is active. */
    public void toggleCamFacing() {
        prefs.setI("camFacing", prefs.camFacing() == CameraSource.FACING_FRONT
                ? CameraSource.FACING_BACK : CameraSource.FACING_FRONT);
        restartCamera();
        toast = prefs.camFacing() == CameraSource.FACING_FRONT ? "Camera tr\u01b0\u1edbc" : "Camera sau";
    }

    /**
     * Turns hand-gesture control on/off. The lens is opened either way, but the
     * passthrough background is left exactly as the user had it: wanting to
     * click with your hands is not the same as wanting the room to replace the
     * VR space, and the old code forced the swap.
     */
    public void setHandGestures(boolean on) {
        prefs.setB("handGestures", on);
        if (on) {
            if (camera == null) enableCamera();               // needs a live feed
            else restartCamera();                             // attach the analyzer
            toast = "\u0110i\u1ec1u khi\u1ec3n b\u1eb1ng tay: B\u1eacT (th\u1eed nghi\u1ec7m)";
        } else {
            if (prefs.background() == 1 || cameraNeeded()) restartCamera();  // drop the analyzer
            else disableCamera();
            releaseHandTracker();
            toast = "\u0110i\u1ec1u khi\u1ec3n b\u1eb1ng tay: T\u1eaeT";
        }
    }

    /** Where the tracker thinks the hand is; see HandTracker.posInfo. */
    public String handPos() {
        HandTracker h = hands;
        return h == null ? "" : h.posInfo();
    }

    public String handStatus() {
        HandTracker h = hands;
        if (!prefs.handGestures() || h == null) return "";
        return h.status();
    }

    private void buildHandTracker() {
        hands = new HandTracker(ctx, new HandTracker.Listener() {
            @Override public void onGrabClick() {
                // Still gated on the press switch: the tracker running is not
                // consent to be clicked. What has changed is that the gesture is
                // now a PINCH measured from two fingertips, not "the blob got
                // smaller" - which was equally a hand leaving the frame, a face
                // turning or the light changing, and fired presses at whatever
                // the user happened to be looking at.
                if (prefs.handClick() && ball == null) gestureClickPending = true;
            }
            @Override public void onZoom(float ratio) {
                if (!prefs.handClick() || ball != null) return;
                if (gestureBaseSpan <= 0f) gestureBaseSpan = prefs.panelSpan();
                gestureSpanWanted = Math.max(30f, Math.min(320f, gestureBaseSpan * ratio));
            }
        });
    }

    /** Hand PRESSES on/off, separately from the tracker merely running. */
    public void setHandClick(boolean on) {
        prefs.setB("handClick", on);
        if (on && !prefs.handGestures()) setHandGestures(true);
        toast = on ? "N\u1eafm tay \u0111\u1ec3 b\u1ea5m: B\u1eacT (th\u1eed nghi\u1ec7m)"
                   : "N\u1eafm tay \u0111\u1ec3 b\u1ea5m: T\u1eaeT";
    }

    public boolean handClick() { return prefs.handClick(); }

    /** Applies pending hand gestures; runs on the GL thread inside updateGaze. */
    private void applyGestures() {
        if (gestureClickPending) {
            gestureClickPending = false;
            if (!prefs.handClick()) return;      // switched off while queued
            Panel p = lastHitPanel;
            if (p != null && p.source != null) {
                p.source.onGaze(lastHitU, lastHitV, ContentSource.GAZE_CLICK);
                toast = "N\u1eafm tay: \u0111\u00e3 b\u1ea5m";
            }
        }
        HandTracker h = hands;
        boolean twoHandsNow = h != null && h.handCount() == 2;
        // Only while two hands are genuinely in the frame, and never during the
        // ball game, which owns the tracker. A stale gesture value used to be
        // re-applied frame after frame, so no other control could change the
        // screen size and keep it.
        if (twoHandsNow && ball == null) {
            float want = gestureSpanWanted;
            if (want > 0f && Math.abs(want - prefs.panelSpan()) > 2f) {
                gestureSpanWanted = 0f;
                setPanelSpan(want, "two hands");
            }
        } else {
            gestureSpanWanted = 0f;
        }
        // the zoom baseline re-arms once both hands leave the frame
        if (!twoHandsNow) gestureBaseSpan = 0f;
    }

    public ContentSource cameraSource() { return camera; }
    public ContentSource environmentSource() { return environment; }

    public int environmentProjection() {
        return environment == null ? MediaSource.PROJ_360 : environment.projection;
    }

    /** Applies the user's manual camera rotation on top of the SurfaceTexture matrix. */
    /**
     * How many degrees the DISPLAY has been turned from the device's natural
     * orientation. 0/90/180/270.
     *
     * This is the missing term in both the camera picture and the hand. The
     * camera sensor is bolted to the CHASSIS, so what it hands over never turns;
     * the display does. With the activity pinned to one landscape the two
     * happened to line up, and holding the phone the other way round - left edge
     * down instead of right edge down - put the picture and the drawn hand 180
     * degrees out, because nothing in the chain knew the phone had been flipped.
     * The manifest asks for sensorLandscape now, so this reports the truth.
     */
    public int displayRotationDeg() {
        android.view.WindowManager wm =
                (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return 0;
        switch (wm.getDefaultDisplay().getRotation()) {
            case android.view.Surface.ROTATION_90:  return 90;
            case android.view.Surface.ROTATION_180: return 180;
            case android.view.Surface.ROTATION_270: return 270;
            default: return 0;
        }
    }

    /**
     * The turn the camera image needs to sit the right way up on screen: the
     * sensor's own mounting angle, less however far the display has been turned,
     * plus the manual override for a lens that reports something odd.
     */
    public int cameraRotationDeg() {
        CameraSource c = camera;
        int sensor = c == null ? 90 : c.sensorOrientation();
        return ((sensor - displayRotationDeg() + prefs.cameraRotation()) % 360 + 360) % 360;
    }

    public float[] cameraTexMatrix(float[] base) {
        int rot = cameraRotationDeg();
        if (rot == 0) return base;
        float[] r = new float[16];
        Matrix.setIdentityM(r, 0);
        Matrix.translateM(r, 0, 0.5f, 0.5f, 0f);
        Matrix.rotateM(r, 0, rot, 0f, 0f, 1f);
        Matrix.translateM(r, 0, -0.5f, -0.5f, 0f);
        Matrix.multiplyMM(camTexM, 0, base, 0, r, 0);
        return camTexM;
    }

    // ---- the page in front: zoom, and which site ---------------------------

    /** The web panel the user is looking at / last looked at, or null. */
    private WebPanelSource frontWeb() {
        Panel f = focused;
        if (f == null || isFurniture(f) || !(f.source instanceof WebPanelSource)) {
            f = lastContentPanel();
        }
        if (f == null || !(f.source instanceof WebPanelSource)) return null;
        return (WebPanelSource) f.source;
    }

    /** How the window in front is being rasterised; see WebPanelSource.softwareDraw. */
    public String panelDrawInfo() {
        WebPanelSource w = frontWeb();
        return w == null ? "" : w.drawInfo();
    }

    /**
     * Whether the window in front handed us a fullscreen view. Distinguishes the
     * two ways a page can be fullscreen: Chromium asked us for somewhere to put a
     * view (so what you see is that view, drawn by us), or it did it internally
     * inside the WebView (so what you see is the normal panel). They fail
     * differently, so it matters which one happened.
     */
    public boolean panelFullscreen() {
        WebPanelSource w = frontWeb();
        return w != null && w.isFullscreen();
    }

    public boolean panelSoftwareDraw() {
        WebPanelSource w = frontWeb();
        return w == null || w.softwareDraw();
    }

    /**
     * Flips every panel between software and hardware rasterisation. All of
     * them, not just the one in front: the point is to compare, and comparing
     * one window against another is not a comparison.
     */
    public void toggleSoftwareDraw() {
        boolean on = !panelSoftwareDraw();
        for (Panel p : panels) {
            // Furniture stays where it is: it is on the cheap path for a reason
            // and it has no video to lose.
            if (isFurniture(p)) continue;
            if (p.source instanceof WebPanelSource) ((WebPanelSource) p.source).setSoftwareDraw(on);
        }
        toast = on
                ? "V\u1ebd trang: ph\u1ea7n m\u1ec1m (\u0111\u00fang, ch\u1eadm h\u01a1n)"
                : "V\u1ebd trang: GPU (nhanh, c\u00f3 th\u1ec3 tr\u1eafng khi cu\u1ed9n)";
    }

    /** What a swipe would scroll in the window in front; polled once a second. */
    private long lastScrollProbeAt = 0L;
    private volatile String scrollTargetInfo = "";

    public String scrollTargetInfo() {
        WebPanelSource w = frontWeb();
        if (w == null) return "";
        long now = System.currentTimeMillis();
        if (now - lastScrollProbeAt > 1000L) {
            lastScrollProbeAt = now;
            w.pollScrollTarget(0.5f, 0.5f);
        }
        return w.scrollTargetInfo();
    }

    /** Page zoom for web panels, in steps. Remembered for the next page too. */
    public void nudgePageZoom(int delta) {
        int z = Math.max(50, Math.min(250, prefs.pageZoom() + delta));
        prefs.setI("pageZoom", z);
        WebPanelSource w = frontWeb();
        if (w != null) w.setPageZoom(z);
        toast = "Ph\u00f3ng trang: " + z + "%";
    }

    public int pageZoom() { return prefs.pageZoom(); }

    /** Desktop site or mobile site for the window in front. */
    public void toggleSiteMode() {
        WebPanelSource w = frontWeb();
        if (w == null) { toast = "Kh\u00f4ng c\u00f3 trang n\u00e0o \u0111ang m\u1edf"; return; }
        boolean desktop = !w.desktopUa();
        w.setDesktopUa(desktop);
        toast = desktop ? "Trang: b\u1ea3n desktop" : "Trang: b\u1ea3n mobile";
    }

    public boolean frontIsDesktop() {
        WebPanelSource w = frontWeb();
        return w == null || w.desktopUa();
    }

    /**
     * Opens an address as the MOBILE site. m.youtube.com and friends are mobile
     * hosts: asked with a desktop user agent they redirect to the desktop host,
     * so "open the mobile link" has to include asking as a phone.
     */
    public void openMobile(String url) {
        // The agent FIRST, then the load. It used to be the other way round:
        // navigateHere() started the load with whatever agent the panel already
        // had - desktop - m.youtube.com saw a desktop browser and bounced to
        // www.youtube.com, and setDesktopUa(false) arrived after the page had
        // already gone somewhere else. That is why the YouTube button did not
        // land on YouTube.
        Panel target = frontPanelForNav();
        if (target != null && target.source instanceof WebPanelSource) {
            WebPanelSource w = (WebPanelSource) target.source;
            w.setDesktopUa(false);
            w.setPageZoom(prefs.pageZoom());
        }
        navigateHere(url);
    }

    /** The window navigateHere would use, without navigating it. */
    private Panel frontPanelForNav() {
        Panel target = focused;
        if (target == null || isFurniture(target) || !(target.source instanceof WebPanelSource)) {
            target = null;
            List<Panel> content = contentPanels();
            for (int i = content.size() - 1; i >= 0; i--) {
                Panel p = content.get(i);
                if (p.visible && p.source instanceof WebPanelSource) { target = p; break; }
            }
        }
        return target;
    }

    // ---- camera zoom -------------------------------------------------------

    /**
     * Digital zoom of the passthrough lens; {@code factor} above 1 zooms in.
     * Done by cropping the sensor read-out, so it costs nothing and the picture
     * simply gets softer the further in you go.
     */
    public void nudgeCameraZoom(float factor) {
        CameraSource c = camera;
        if (c == null) { toast = "B\u1eadt camera tr\u01b0\u1edbc \u0111\u00e3"; return; }
        float max = c.maxZoom();
        if (max <= 1.01f) {
            toast = "Camera n\u00e0y kh\u00f4ng zoom \u0111\u01b0\u1ee3c";
            return;
        }
        float want = Math.max(1f, Math.min(max, c.zoom() * factor));
        c.setZoom(want);
        prefs.setF("camZoom", want);
        toast = String.format(java.util.Locale.US, "Zoom camera x%.1f (t\u1ed1i \u0111a x%.1f)",
                want, max);
    }

    public void resetCameraZoom() {
        CameraSource c = camera;
        prefs.setF("camZoom", 1f);
        if (c != null) c.setZoom(1f);
        toast = "Zoom camera x1";
    }

    /** Current zoom of the live lens, or the saved one when it is closed. */
    public float cameraZoom() {
        CameraSource c = camera;
        return c == null ? prefs.cameraZoom() : c.zoom();
    }

    public float cameraMaxZoom() {
        CameraSource c = camera;
        return c == null ? 1f : c.maxZoom();
    }

    // ---- hand calibration --------------------------------------------------

    /**
     * Measures which way the camera image has to be turned, instead of guessing.
     *
     * The user holds a hand inside a ring drawn deliberately OFF centre, and the
     * app then asks the only question that matters: of the eight ways a camera
     * image can be turned and mirrored, which one puts the blob where the ring
     * is? Off centre is the point - a hand in the middle of the frame maps to the
     * middle under all eight, and answers nothing.
     *
     * This replaces working through "Xoay tay 90" four times and then trying the
     * mirror as well.
     */
    private float handCalibMs = 0f;
    private static final float HAND_CALIB_U = 0.72f, HAND_CALIB_V = 0.68f;

    public void startHandCalibration() {
        if (ball == null) {
            toast = "M\u1edf tr\u00f2 ch\u01a1i qu\u1ea3 b\u00f3ng r\u1ed3i c\u0103n tay";
            return;
        }
        if (!prefs.handGestures()) setHandGestures(true);
        handCalibMs = 4000f;
        toast = "\u0110\u1eb7t b\u00e0n tay v\u00e0o v\u00f2ng tr\u00f2n... 4";
    }

    public int handCalibCountdown() {
        return handCalibMs <= 0f ? 0 : (int) Math.ceil(handCalibMs / 1000f);
    }

    private void tickHandCalibration(float dtMs) {
        BallGame bg = ball;
        if (bg == null) { handCalibMs = 0f; return; }
        if (handCalibMs <= 0f) {
            bg.setCalibTarget(false, HAND_CALIB_U, HAND_CALIB_V);
            return;
        }
        bg.setCalibTarget(true, HAND_CALIB_U, HAND_CALIB_V);
        int before = (int) Math.ceil(handCalibMs / 1000f);
        handCalibMs -= dtMs;
        int after = (int) Math.ceil(Math.max(0f, handCalibMs) / 1000f);
        if (after != before && after > 0) {
            toast = "\u0110\u1eb7t b\u00e0n tay v\u00e0o v\u00f2ng tr\u00f2n... " + after;
        }
        if (handCalibMs > 0f) return;

        handCalibMs = 0f;
        bg.setCalibTarget(false, HAND_CALIB_U, HAND_CALIB_V);
        calibrateHand();
    }

    private void calibrateHand() {
        HandTracker h = hands;
        if (h == null || !h.hasRaw()) {
            toast = "Kh\u00f4ng th\u1ea5y tay - th\u1eed l\u1ea1i ch\u1ed7 s\u00e1ng h\u01a1n";
            return;
        }
        float ru = h.rawU(), rv = h.rawV();
        // A blob in the middle tells us nothing: every candidate maps the centre
        // to the centre.
        if (Math.abs(ru - 0.5f) < 0.08f && Math.abs(rv - 0.5f) < 0.08f) {
            toast = "Tay \u0111ang \u1edf gi\u1eefa khung - \u0111\u1eb7t v\u00e0o "
                    + "v\u00f2ng tr\u00f2n r\u1ed3i c\u0103n l\u1ea1i";
            return;
        }

        int bestRot = 0;
        boolean bestMirror = false;
        float bestErr = Float.MAX_VALUE;
        float[] out = new float[2];
        for (int m = 0; m < 2; m++) {
            for (int r = 0; r < 4; r++) {
                HandTracker.mapWith(r * 90, m == 1, ru, rv, out);
                float dx = out[0] - HAND_CALIB_U, dy = out[1] - HAND_CALIB_V;
                float err = dx * dx + dy * dy;
                if (err < bestErr) {
                    bestErr = err;
                    bestRot = r * 90;
                    bestMirror = m == 1;
                }
            }
        }

        // The stored value is an offset on top of the sensor orientation, which
        // is what setOrientation() adds it to.
        CameraSource c = camera;
        int sensor = c == null ? 90 : c.sensorOrientation();
        boolean front = prefs.camFacing() == CameraSource.FACING_FRONT;
        int off = ((bestRot - sensor) % 360 + 360) % 360;
        prefs.setI("handRot", off);
        prefs.setB("handMirror", bestMirror != front);
        toast = "\u0110\u00e3 c\u0103n tay: quay " + bestRot + " \u0111\u1ed9"
                + (bestMirror ? ", l\u1eadt ngang" : "")
                + " (l\u1ec7ch " + Math.round(Math.sqrt(bestErr) * 100f) + "%)";
    }

    // ---- how close things are ----------------------------------------------

    /**
     * Closer or further away, one press at a time. What it moves depends on what
     * is in front of you, because those are two different things to be close to:
     *
     *   - looking at an OBJECT (the rear-camera view with a model or a picture
     *     floating in it): the object comes towards you or backs off. This is the
     *     orbit radius, so it is also the distance the whole inspection turns
     *     about - see {@link #overlayDistance()}.
     *   - otherwise: the windows come towards you or back off.
     *
     * There is no walking any more, and no sensor guessing where you are. See
     * the note at the top of HeadTracker for why: a press is exact, a double
     * integral is not.
     */
    private static final float OBJ_FAR = 6.0f, OBJ_STEP = 0.2f;
    private static final float WIN_NEAR = 1.2f, WIN_FAR = 12.0f, WIN_STEP = 0.35f;

    /**
     * How close the object may come. Derived from its own size rather than being
     * a round number, because the limit is geometric: the near clip plane is at
     * 0.05 m, {@link #overlaySize()} is the model's LONGEST side, so half of it
     * can stick out towards the eye. A flat 0.35 m left four centimetres and the
     * front of the model was sliced off at the closest setting.
     */
    private float objNear() { return overlaySize() * 0.5f + 0.15f; }

    /** dir < 0 closer, dir > 0 further. */
    public void dolly(int dir) {
        float d = dir < 0 ? -1f : 1f;
        if (camViewOn) {
            float v = clamp(overlayDist + d * OBJ_STEP, objNear(), OBJ_FAR);
            overlayDist = v;
            post(() -> { if (overlayPanel != null) overlayPanel.radius = overlayDist; });
            toast = String.format(java.util.Locale.US, "%s: %.2f m",
                    "V\u1eadt th\u1ec3", v);
        } else {
            float v = clamp(prefs.panelDistance() + d * WIN_STEP, WIN_NEAR, WIN_FAR);
            prefs.setF("panelDist", v);
            applyLayoutSettings();
            toast = String.format(java.util.Locale.US, "%s: %.1f m",
                    "M\u00e0n h\u00ecnh", v);
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** Metres, for the buttons to label themselves with. */
    public float dollyMeters() {
        return camViewOn ? overlayDist : prefs.panelDistance();
    }

    /** Which of the two things the arrows are currently moving. */
    public boolean dollyIsObject() { return camViewOn; }

    // ---- hand mapping ------------------------------------------------------

    /** One more quarter turn for the drawn hand, if the lens reports oddly. */
    public void rotateHand() {
        int r = (prefs.handRotation() + 90) % 360;
        prefs.setI("handRot", r);
        toast = "Xoay tay th\u00eam " + r + " \u0111\u1ed9";
    }

    public int handRotation() { return prefs.handRotation(); }

    public void toggleHandMirror() {
        boolean on = !prefs.handMirror();
        prefs.setB("handMirror", on);
        toast = on ? "L\u1eadt tay ngang: B\u1eacT" : "L\u1eadt tay ngang: T\u1eaeT";
    }

    public boolean handMirror() { return prefs.handMirror(); }

    // ---- hiding every button ------------------------------------------------

    private volatile boolean chromeHidden = false;

    public boolean chromeHidden() { return chromeHidden; }

    /**
     * Leaves only what you are watching: the control board, the ceiling tab
     * strip and the dock all go.
     *
     * The dock does not vanish completely - it shrinks to one small tab that
     * says "show the buttons again", and that tab moves round behind the
     * viewer. A headset with no visible control and no keyboard has no way
     * back, and a toggle you cannot untoggle is a trap - but the way back does
     * not have to sit in the picture. The Back key brings them back too.
     */
    public void toggleChrome() {
        final boolean hide = !chromeHidden;
        post(() -> {
            chromeHidden = hide;
            if (barPanel != null) barPanel.visible = !hide;
            if (skyPanel != null) skyPanel.visible = !hide;
            applyChromeToDock();
            toast = hide
                    ? "\u0110\u00e3 \u1ea9n n\u00fat - quay ng\u01b0\u1ee1i ra sau "
                      + "\u0111\u1ec3 hi\u1ec7n l\u1ea1i"
                    : "\u0110\u00e3 hi\u1ec7n l\u1ea1i c\u00e1c n\u00fat";
        });
    }

    /** Brings the buttons back; used by Back and by the small tab itself. */
    public void showChrome() {
        if (!chromeHidden) return;
        post(() -> {
            chromeHidden = false;
            if (barPanel != null) barPanel.visible = true;
            if (skyPanel != null) skyPanel.visible = true;
            applyChromeToDock();
        });
    }

    private void applyChromeToDock() {
        if (dockPanel == null) return;
        dockPanel.visible = true;
        dockPanel.spanDeg = chromeHidden ? 16f : furnitureSpan(DOCK_SPAN);
        // Behind the back while hidden, back to its place under the screen
        // when the buttons return. World-fixed either way, so "behind" means
        // behind the recentred FRONT and not behind wherever the head happens
        // to be pointing when the button is pressed.
        dockPanel.yawDeg = chromeHidden ? DOCK_HIDDEN_YAW : 0f;
        dockPanel.pitchDeg = chromeHidden ? DOCK_HIDDEN_PITCH : DOCK_PITCH;
        if (dockPanel.source instanceof WebPanelSource) {
            ((WebPanelSource) dockPanel.source).loadUrl(
                    server.baseUrl() + (chromeHidden ? "/dock.html?min=1" : "/dock.html"));
        }
    }

    // ---- screen size, as one button ---------------------------------------

    private static final float[] SIZE_STEPS = {70f, 90f, 120f, 160f, 220f};
    private static final String[] SIZE_NAMES = {"L\u00e0m vi\u1ec7c", "L\u1edbn",
            "R\u1ea1p phim", "IMAX", "Bao quanh"};

    /**
     * Steps through the same five sizes the launcher offers, so the size can be
     * changed without hunting for a slider. Pages of buttons stay capped at the
     * usable field of view; this moves video, photos and the desktop stream.
     */
    /* ---- how big the screen is: ONE writer ---------------------------------
       panelSpan had four of them - the launcher's slider, the settings page,
       the two-hand pinch, and the size button - and they overruled each other
       silently. The comment on the pinch admits one round of this ("a stale
       gesture value used to be re-applied frame after frame, so no other control
       could change the screen size and keep it"), and the size button carries
       another, reporting the span the window "actually ended up with, not the
       one that was asked for: if anything is overruling it".

       They all come through here now. The clamp lives in one place, the relayout
       happens once, and who asked is recorded so a fight shows up in the toast
       instead of having to be deduced. */
    public static final float SPAN_MIN = 30f, SPAN_MAX = 320f;

    public void setPanelSpan(float span, String why) {
        float v = Math.max(SPAN_MIN, Math.min(SPAN_MAX, span));
        prefs.setF("panelSpan", v);
        lastSpanSetBy = why;
        applyLayoutSettings();
    }

    public float panelSpan() { return prefs.panelSpan(); }

    /** Which control last changed the size. Diagnostic; see setPanelSpan. */
    private volatile String lastSpanSetBy = "";

    public String spanSetBy() { return lastSpanSetBy; }

    public void cycleScreenSize() {
        float cur = prefs.panelSpan();
        int idx = 0;
        for (int i = 0; i < SIZE_STEPS.length; i++) {
            if (cur >= SIZE_STEPS[i] - 1f) idx = i + 1;
        }
        if (idx >= SIZE_STEPS.length) idx = 0;
        setPanelSpan(SIZE_STEPS[idx], "size button");
        final float wanted = SIZE_STEPS[idx];
        final String name = SIZE_NAMES[idx];
        post(() -> {
            applyPanelSizes();
            // Report the span the window in front actually ended up with, not
            // the one that was asked for: if anything is overruling it, this is
            // where it shows.
            Panel f = focused;
            if (f == null || isFurniture(f)) f = lastContentPanel();
            int got = f == null ? 0 : Math.round(f.spanDeg);
            toast = "C\u1ee1 m\u00e0n h\u00ecnh: " + name + " (" + (int) wanted + " \u0111\u1ed9)"
                    + (f == null ? "" : " - c\u1eeda s\u1ed5 \u0111ang xem: " + got + " \u0111\u1ed9")
                    + (f != null && f.uiPanel && got < (int) wanted
                        ? " (trang menu gi\u1eef trong t\u1ea7m nh\u00ecn)" : "");
        });
    }

    /** Name of the size in use, or its angle when it is not one of the five. */
    public String screenSizeName() {
        float cur = prefs.panelSpan();
        for (int i = 0; i < SIZE_STEPS.length; i++) {
            if (Math.abs(cur - SIZE_STEPS[i]) < 2f) return SIZE_NAMES[i];
        }
        return Math.round(cur) + " \u0111\u1ed9";
    }

    // ---- media volume ------------------------------------------------------

    /**
     * The phone's media volume as a percentage, so the buttons can offer plain
     * 20/40/60/80/100 steps instead of a slider nobody can hit with their eyes.
     */
    public void setVolumePercent(int percent) {
        android.media.AudioManager am = (android.media.AudioManager)
                ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        int p = Math.max(0, Math.min(100, percent));
        int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        try {
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                    Math.round(max * p / 100f), 0);
            toast = p == 0 ? "\u0110\u00e3 t\u1eaft ti\u1ebfng" : ("\u00c2m l\u01b0\u1ee3ng " + p + "%");
        } catch (SecurityException e) {
            toast = "Kh\u00f4ng \u0111\u1ed5i \u0111\u01b0\u1ee3c \u00e2m l\u01b0\u1ee3ng";
        }
    }

    public int volumePercent() {
        android.media.AudioManager am = (android.media.AudioManager)
                ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return 0;
        int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        if (max <= 0) return 0;
        return Math.round(am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                * 100f / max);
    }

    // ---- rear camera view, with something floating over it -----------------

    /**
     * The rear lens on the whole screen plus one of the user's own pictures or
     * 3D models in the middle of it: the phone becomes a window onto the room
     * with a thing hanging in front of you. What can be shown is whatever was
     * ticked on the launcher screen (see {@link Overlays}), and the same button
     * row cycles through the list.
     */
    private volatile boolean camViewOn = false;
    private volatile ObjModel overlayModel;
    /**
     * A .glb or an .fbx: both bring geometry, colours and textures in one file,
     * and both end up in the same drawable form, so one field holds either.
     */
    private volatile GlbModel overlayGlb;
    private volatile String overlayName = "";
    private int overlayIdx = 0;
    private int savedBackground = 0;
    /** Degrees per millisecond of idle turn. 0 = a still object, which is the default. */
    private volatile float overlaySpin = 0f;

    public boolean cameraViewOn() { return camViewOn; }
    public ObjModel overlayModel() { return overlayModel; }
    public GlbModel overlayGlb() { return overlayGlb; }
    public String overlayName() { return overlayName; }
    public float overlaySpin() { return overlaySpin; }
    /**
     * How far away the thing being looked at sits - and, because the view now
     * orbits it, the radius of that orbit. Moved by the arrow buttons; see
     * {@link #dolly(int)}.
     */
    private volatile float overlayDist = 1.6f;

    public float overlayDistance() { return overlayDist; }
    public float overlaySize() { return 0.62f; }

    /**
     * Turn the idle spin on or off. Off means the model is a fixed object you can
     * walk round; on means it turns on the spot, which is the better look when
     * the phone cannot move at all.
     */
    public void toggleOverlaySpin() {
        overlaySpin = overlaySpin == 0f ? 0.018f : 0f;
        toast = overlaySpin == 0f
                ? "M\u00f4 h\u00ecnh: \u0111\u1ee9ng y\u00ean"
                : "M\u00f4 h\u00ecnh: t\u1ef1 quay";
    }

    public boolean overlaySpinning() { return overlaySpin != 0f; }

    /**
     * Back to the default distance. The thing is always straight ahead now - the
     * view orbits it rather than leaving it behind - so there is nothing left to
     * re-aim, only how close it is.
     */
    public void recentreOverlay() {
        overlayDist = 1.6f;
        post(() -> { if (overlayPanel != null) overlayPanel.radius = overlayDist; });
        toast = "Kho\u1ea3ng c\u00e1ch v\u1eadt th\u1ec3: 1.6 m";
    }

    public void startCameraView() {
        savedBackground = prefs.background();
        prefs.setI("camFacing", CameraSource.FACING_BACK);
        prefs.setI("bg", 1);                     // passthrough fills the world
        enableCamera();
        post(() -> {
            camViewOn = true;
            soloContent(null);                   // the room is the point; park the windows
            focused = null;
            overlayIdx = 0;
            applyOverlay();
        });
    }

    public void stopCameraView() {
        post(() -> {
            camViewOn = false;
            clearOverlay();
            prefs.setI("bg", savedBackground);   // exactly what they had before
            releaseCameraIfUnused();
            restoreContent();
            toast = "\u0110\u00e3 t\u1eaft camera";
        });
    }

    /** Next ticked item, wrapping round. */
    public void nextOverlay() {
        post(() -> {
            overlayIdx++;
            applyOverlay();
        });
    }

    /** How many items are ticked, for the UI to label its own button. */
    public int overlayCount() { return Overlays.enabled(prefs).size(); }

    private void applyOverlay() {
        List<Overlays.Item> list = Overlays.enabled(prefs);
        if (list.isEmpty()) {
            clearOverlay();
            toast = "Ch\u01b0a t\u00edch ch\u1ecdn \u1ea3nh hay m\u00f4 h\u00ecnh n\u00e0o "
                    + "\u1edf menu ngo\u00e0i";
            return;
        }
        int n = list.size();
        overlayIdx = ((overlayIdx % n) + n) % n;
        Overlays.Item it = list.get(overlayIdx);
        overlayName = it.name;
        if (it.isModel()) {
            removeOverlayPanel();
            loadOverlayModel(it);
        } else {
            overlayModel = null;
            showOverlayImage(it);
        }
        toast = (overlayIdx + 1) + "/" + n + " " + it.name;
    }

    /**
     * Pictures go on a see-through panel showing a one-image page, so an
     * animated GIF animates and a PNG keeps its transparent edges - both for
     * free, from the same WebView the rest of the UI uses.
     */
    private void showOverlayImage(Overlays.Item it) {
        if (overlayPanel == null) {
            overlayPanel = new Panel(nextPanelId++);
            // A BILLBOARD, unlike the 3D model. Orbiting a flat picture would
            // turn it edge-on and then show you its back, which is not looking
            // at it from another side - it is losing sight of it. So a picture
            // keeps facing the viewer, at whatever distance the arrows set, and
            // the orbit only means something for a model.
            overlayPanel.headLocked = true;
            overlayPanel.softEdge = false;       // a picture in the room, not a screen
            overlayPanel.interactive = false;    // never eats the gaze
            overlayPanel.radius = overlayDistance();
            overlayPanel.spanDeg = 46f;
            overlayPanel.curve = 0f;             // a thing in front of you is flat
            overlayPanel.title = "overlay";
            WebPanelSource src = new WebPanelSource(ctx, webHost, 900, 900);
            src.setTransparent(true);
            src.setListener(new WebPanelSource.Listener() {
                @Override public void onNewWindowRequested(String u) { }
                @Override public void onTitleChanged(WebPanelSource s2, String t) { }
            });
            overlayPanel.source = src;
            panels.add(overlayPanel);
        }
        overlayPanel.yawDeg = 0f;        // head-locked: 0 means straight ahead
        overlayPanel.radius = overlayDist;
        overlayPanel.visible = true;
        ((WebPanelSource) overlayPanel.source)
                .loadUrl(server.baseUrl() + "/overlay.html?i=" + it.index);
    }

    /**
     * Reading a model is file work, so it happens off the GL thread. The format
     * is picked by extension: a .glb through the glTF reader, an .fbx through
     * the FBX one - both of those carry colours and textures - and an .obj
     * through the plain one.
     */
    private void loadOverlayModel(final Overlays.Item it) {
        releaseOverlayGlb();
        overlayModel = null;
        final String uri = it.uri;
        final String name = it.name;
        final String lower = name.toLowerCase(java.util.Locale.US);
        final boolean glb = lower.endsWith(".glb") || lower.endsWith(".gltf");
        final boolean fbx = lower.endsWith(".fbx");
        new Thread(() -> {
            ObjModel m = null;
            GlbModel gm = null;
            String err = null;
            try {
                java.io.InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(uri));
                if (in == null) {
                    err = "kh\u00f4ng m\u1edf \u0111\u01b0\u1ee3c t\u1ec7p";
                } else {
                    try {
                        if (glb) gm = GlbModel.parse(in);
                        else if (fbx) gm = FbxModel.parse(in);
                        else m = ObjModel.parse(in);
                    } finally {
                        in.close();
                    }
                    if (glb && gm == null) {
                        err = "kh\u00f4ng \u0111\u1ecdc \u0111\u01b0\u1ee3c glb "
                                + "(c\u00f3 th\u1ec3 d\u00f9ng Draco ho\u1eb7c t\u1ec7p r\u1eddi)";
                    } else if (fbx && gm == null) {
                        err = "kh\u00f4ng \u0111\u1ecdc \u0111\u01b0\u1ee3c fbx "
                                + "(kh\u00f4ng t\u00ecm th\u1ea5y l\u01b0\u1edbi n\u00e0o)";
                    } else if (!glb && !fbx && m == null) {
                        err = "kh\u00f4ng c\u00f3 m\u1eb7t n\u00e0o trong t\u1ec7p";
                    }
                }
            } catch (Throwable t) {
                err = String.valueOf(t.getMessage());
            }
            final ObjModel doneObj = m;
            final GlbModel doneGlb = gm;
            final String message = err;
            post(() -> {
                overlayModel = doneObj;
                overlayGlb = doneGlb;
                if (doneGlb != null) {
                    toast = name + " - " + doneGlb.triangleCount() + " m\u1eb7t"
                            + (doneGlb.hasTexture() ? ", c\u00f3 texture" : ", kh\u00f4ng texture")
                            + (doneGlb.truncated() ? " (\u0111\u00e3 c\u1eaft b\u1edbt)" : "");
                } else if (doneObj != null) {
                    toast = name + " - " + doneObj.triangleCount() + " m\u1eb7t"
                            + (doneObj.truncated() ? " (\u0111\u00e3 c\u1eaft b\u1edbt)" : "");
                } else {
                    toast = name + ": " + message;
                }
            });
        }, "model-load").start();
    }

    /** GL objects, so it has to happen on the GL thread. */
    private void releaseOverlayGlb() {
        final GlbModel g = overlayGlb;
        overlayGlb = null;
        if (g != null) post(g::release);
    }

    private void clearOverlay() {
        overlayModel = null;
        releaseOverlayGlb();
        overlayName = "";
        removeOverlayPanel();
    }

    private void removeOverlayPanel() {
        if (overlayPanel == null) return;
        panels.remove(overlayPanel);
        if (overlayPanel.source != null) overlayPanel.source.release();
        overlayPanel = null;
    }

    // ---- pc streaming ------------------------------------------------------

    public void connectPc(String host, int port) {
        prefs.setS("pcHost", host);
        prefs.setI("pcPort", port);
        post(() -> {
            if (stream != null) {
                for (Panel p : panels) {
                    if (p.source == stream) { panels.remove(p); break; }
                }
                stream.release();
                stream = null;
            }
            stream = new StreamSource(ctx, host, port, prefs.streamW(), prefs.streamH(),
                    prefs.streamFps(), prefs.streamMbps(), true);
            stream.setStatusListener(s -> toast = s);
            ensurePcPanel();
            Panel p = newPanel();
            p.source = stream;
            p.title = "PC " + host;
            p.flipContent = true;
            p.spanDeg = Math.min(140f, prefs.panelSpan() * prefs.mediaZoom() * 1.25f);
            panels.add(p);
            focused = p;
            layoutWindows();
            centerOn(p);
        });
    }

    public void disconnectPc() {
        post(() -> {
            removePcPanel();
            if (stream == null) return;
            for (Panel p : panels) {
                if (p.source == stream) { panels.remove(p); break; }
            }
            stream.release();
            stream = null;
        });
    }

    /**
     * The card that says what the PC connection is doing. Without it a failed
     * connection is indistinguishable from a broken app: the stream panel is
     * simply not drawn until real pixels arrive, so the user sees an empty
     * world and no reason for it. It hides itself the moment the first frame is
     * decoded.
     *
     * NOT head-locked. It used to be, so that it could not be missed - but a
     * card that follows your head is a card you cannot look away from, and while
     * the connection is failing it is the only thing on screen, so the whole
     * world appeared glued to the middle of the view. It sits where the screen
     * itself will appear instead: straight ahead, and it stays there.
     */
    private void ensurePcPanel() {
        if (pcPanel != null) return;
        pcPanel = new Panel(nextPanelId++);
        pcPanel.headLocked = false;
        pcPanel.yawDeg = 0f;
        pcPanel.pitchDeg = 0f;
        pcPanel.uiPanel = true;
        pcPanel.onTop = true;
        pcPanel.radius = 2.4f;
        pcPanel.spanDeg = furnitureSpan(PC_SPAN);
        pcPanel.curve = 1f;
        pcPanel.aspect = 1000f / 560f;
        pcPanel.title = "pc-status";
        WebPanelSource src = new WebPanelSource(ctx, webHost, 1000, 560);
        src.setListener(new WebPanelSource.Listener() {
            @Override public void onNewWindowRequested(String u) { openWindow(u); }
            @Override public void onTitleChanged(WebPanelSource s, String t) { }
        });
        pcPanel.source = src;
        panels.add(pcPanel);
        attachBridge(src);
        src.loadUrl(server.baseUrl() + "/pc.html");
    }

    private void removePcPanel() {
        if (pcPanel == null) return;
        panels.remove(pcPanel);
        if (pcPanel.source != null) pcPanel.source.release();
        pcPanel = null;
    }

    /** Reconnect now instead of waiting out the retry timer. */
    public void retryPc() {
        StreamSource s = stream;
        if (s != null) s.retryNow();
        else if (!prefs.pcHost().isEmpty()) connectPc(prefs.pcHost(), prefs.pcPort());
    }

    public StreamSource stream() { return stream; }
    public String streamStatus() {
        StreamSource s = stream;
        if (s == null) return "not connected";
        String net = s.netStatus();
        return net.isEmpty() ? s.status() : s.status() + " | " + net;
    }

    public String streamAudioStatus() {
        StreamSource s = stream;
        return s == null ? "" : s.audioStatus();
    }

    // ---- gaze --------------------------------------------------------------

    /**
     * The cursor is for pressing buttons, so while the buttons are hidden it
     * only appears when the gaze is NOT on what you are watching: a dot parked
     * in the middle of a film is a dot in the middle of the film.
     */
    public boolean reticleVisible() {
        if (!chromeHidden) return true;
        Panel p = lastHitPanel;
        return p == null || p.onTop;
    }
    public boolean gazeOnTarget()   { return onTarget; }
    public float dwellProgress()    { return dwellProgress; }
    public float gazeDistance()     { return gazeDistance; }

    /**
     * Called by the renderer every frame with the world-space gaze direction.
     * Handles hover, dwell-to-click, edge scrolling and head-as-mouse.
     */
    public void updateGaze(float fx, float fy, float fz, float headYaw, float dtMs) {
        updateGaze(0f, 0f, 0f, fx, fy, fz, headYaw, dtMs);
    }

    /** Same, from an eye that has moved off the origin (position tracking). */
    public void updateGaze(float ex, float ey, float ez,
                           float fx, float fy, float fz, float headYaw, float dtMs) {
        // A billboard has to be aimed, and only this callback knows where the
        // gaze is. Yaw is handled by headLocked; the pitch is this.
        Panel ov = overlayPanel;
        if (ov != null && ov.visible) {
            ov.pitchDeg = (float) Math.toDegrees(
                    Math.asin(Math.max(-1f, Math.min(1f, fy))));
            ov.radius = overlayDist;
        }
        headAsMouse(dtMs);
        updateSlideshow(dtMs);
        /*
         * Landmarks arrive in SENSOR orientation - so the turn they need is the
         * camera's own sensor orientation (90 on nearly every rear lens), not
         * the camRot the passthrough texture uses. Tying it to camRot left the
         * hand a quarter turn out: a hand coming in from below grew out of the
         * right-hand edge, one from the left grew up from the bottom. handRot
         * stays as a manual override for a lens that reports something else.
         *
         * This used to sit INSIDE the ball-game block below, so outside the game
         * the tracker kept its default of no rotation at all. It happened not to
         * show, because the only things that read an oriented hand position -
         * the drawn hand and the calibration - also only run during the game;
         * a pinch clicks where you LOOK, and the two-hand zoom uses a distance,
         * which no rotation changes. A correct value that is only correct while
         * one particular feature is open is a trap, so it is set whenever the
         * tracker exists.
         */
        HandTracker ht = hands;
        if (ht != null) {
            boolean front = prefs.camFacing() == CameraSource.FACING_FRONT;
            // The same term the picture gets, so the drawn hand and the room it
            // is drawn over can never disagree about which way up they are.
            ht.setOrientation(cameraRotationDeg() + prefs.handRotation(),
                    prefs.handMirror() != front);
        }

        BallGame bg = ball;
        if (bg != null) {
            HandTracker h = ht;
            // Where a point in the camera image really is, in angle: taken from
            // the lens, not guessed. The axes swap on a quarter turn, because
            // that is what the mask was rotated by.
            CameraSource cam = camera;
            if (cam != null) {
                float tx = (float) Math.tan(Math.toRadians(cam.fovXDeg() * 0.5));
                float ty = (float) Math.tan(Math.toRadians(cam.fovYDeg() * 0.5));
                int q = ((cam.sensorOrientation() + prefs.handRotation()) / 90) & 1;
                bg.setCameraSpread(q == 1 ? ty : tx, q == 1 ? tx : ty);
            }
            bg.update(h, dtMs);
            tickHandCalibration(dtMs);
            ballHints(bg, h, dtMs);
        }
        updatePcPanel();
        tickRecenter(dtMs);
        applyGestures();

        // The buttons are drawn on top, so they are also hit first: a window
        // parked closer than the dock must not steal the ray from it.
        Panel hit = null;
        float hu = 0, hv = 0;
        for (int pass = 0; pass < 2 && hit == null; pass++) {
            for (int i = panels.size() - 1; i >= 0; i--) {
                Panel p = panels.get(i);
                if ((pass == 0) != p.onTop) continue;
                if (!p.visible || !p.interactive || p.source == null) continue;
                if (!p.source.hasFrame()) continue;      // not on screen yet
                float[] uv = p.hit(ex, ey, ez, fx, fy, fz, headYaw);
                if (uv != null) { hit = p; hu = uv[0]; hv = uv[1]; break; }
            }
        }

        lastHitPanel = hit;
        lastHitU = hu;
        lastHitV = hv;

        if (hit == null) {
            onTarget = false;
            dwellProgress = 0f;
            dwellPanel = null;
            dwellRect = null;
            dwellMs = 0f;
            gazeDistance = 3f;
            return;
        }

        onTarget = true;
        gazeDistance = hit.radius * 0.98f;
        if (focused != hit && !isFurniture(hit)) focused = hit;

        /*
         * A hover is a real pointer event inside the page - that is the whole
         * point of it, it is what lights up a link and what lets a stare find a
         * button. It is also exactly what a video player watches for to decide
         * you want its controls back.
         *
         * So with the buttons hidden it stops going to CONTENT. Hiding the
         * buttons means "I am watching this": the head still drifts, every drift
         * was a pointer move, and a film played from behind the play bar and the
         * seek bar and the volume slider, all of which the app itself put there
         * by looking at the page.
         *
         * Furniture still gets hovers, because the collapsed dock behind you is
         * the way back and it is pressed by staring. The reticle already follows
         * the same rule - see reticleVisible() - so what you can point at and
         * what shows a cursor now agree.
         */
        boolean gazeInert = chromeHidden && !isFurniture(hit);
        long now = System.currentTimeMillis();
        if (!gazeInert && now - lastHoverAt > 120) {
            lastHoverAt = now;
            hit.source.onGaze(hu, hv, ContentSource.GAZE_HOVER);
        }
        if (gazeInert) {
            // Nothing may accumulate towards a press either: a dwell that was
            // half-charged when the buttons went away must not go off later.
            dwellPanel = null;
            dwellMs = 0f;
            dwellProgress = 0f;
            return;
        }

        // The pads at the top and bottom edge of a website panel: a stare there
        // swipes the page instead of pressing anything.
        if (updateScrollPads(hit, hv, dtMs)) {
            dwellPanel = null;
            dwellMs = 0f;
            dwellProgress = 0f;
            return;
        }

        // Two things have to be true before a stare becomes a press: the user
        // asked for gaze selection at all, and the thing being stared at is one
        // of the app's own buttons. Auto-clicking a web page you are merely
        // reading is not navigation.
        //
        // One exception, and the page asks for it: a button marked
        // data-dwell="always" can be pressed by staring whatever the select mode
        // is. That is how "hide every button" and the tab that brings them back
        // stay reachable - the state where nothing else is on screen is exactly
        // the state where you cannot afford a control you cannot work.
        //
        // The permission belongs to that ONE element, so the gaze has to be
        // inside the box the page reported it in. The flag is a single slot per
        // panel, filled by an answer that arrives a query late; without the box
        // test it leaks onto whatever the gaze moved to next, so a neighbour of
        // the hide-every-button tab became stare-pressable in tap mode.
        float[] rect = hoverRectOf(hit);
        boolean alwaysDwell = hit.uiPanel && hit.source instanceof WebPanelSource
                && ((WebPanelSource) hit.source).hoverAlwaysDwell()
                && inside(rect, hu, hv);
        // There is no separate "allow dwell" switch any more. selectMode already
        // says whether a stare is a press, and the second gate could only ever
        // subtract: GAZE mode with dwell turned off was a state in which NOTHING
        // could be pressed - not by staring, because dwell was off, and not by
        // tapping, because the mode said gaze. Two switches, one of them able to
        // brick the other.
        if (!alwaysDwell && (prefs.tapToSelect() || !hit.uiPanel)) {
            dwellPanel = null;
            dwellMs = 0f;
            dwellProgress = 0f;
            return;
        }

        // Two guards against the same button firing over and over: a global
        // cooldown, and a rule that the gaze has to leave the spot it just
        // clicked before that spot can arm again.
        if (now - lastClickAt < prefs.dwellCooldownMs()) {
            dwellPanel = null;
            dwellMs = 0f;
            dwellProgress = 0f;
            return;
        }
        boolean stillOnClicked = blockRect != null
                ? inside(blockRect, hu, hv)
                : (Math.abs(hu - blockU) < 0.05f && Math.abs(hv - blockV) < 0.07f);
        if (blockPanel == hit && stillOnClicked) {
            dwellPanel = null;
            dwellMs = 0f;
            dwellProgress = 0f;
            return;
        }

        // The countdown is anchored to the BUTTON under the gaze, not to the
        // exact spot it started at. Comparing raw coordinates meant the smallest
        // tremor - a couple of pixels - threw the timer back to zero while the
        // gaze had never left the button. Now it only restarts when the gaze
        // actually leaves that element, or lands on a different one.
        //
        // A box that does NOT contain the gaze is not evidence that the gaze
        // moved: it is one query old and belongs to the button the gaze came
        // from. Treating it as evidence reset the countdown on every frame for
        // as long as the stale answer stood, and a countdown that restarts every
        // frame is a ring that never fills - "some buttons cannot be pressed by
        // looking at them". So the box only ever CONFIRMS; when it disagrees,
        // the question falls back to how far the gaze has actually moved.
        boolean same;
        if (dwellPanel != hit) {
            same = false;
        } else if (dwellRect != null) {
            same = inside(dwellRect, hu, hv);
        } else {
            same = inside(rect, hu, hv)
                    || (Math.abs(hu - dwellU) < 0.06f && Math.abs(hv - dwellV) < 0.08f);
        }

        if (!same) {
            dwellPanel = hit;
            dwellU = hu; dwellV = hv;
            dwellMs = 0f;
            dwellRect = inside(rect, hu, hv) ? rect : null;
        } else {
            dwellMs += dtMs;
            if (dwellRect == null && inside(rect, hu, hv)) dwellRect = rect;
        }

        int target = Math.max(200, prefs.dwellMs());
        dwellProgress = Math.min(1f, dwellMs / target);

        if (dwellMs >= target) {
            lastClickAt = now;
            dwellMs = 0f;
            dwellProgress = 0f;
            blockPanel = hit;
            blockU = hu;
            blockV = hv;
            blockRect = dwellRect;
            dwellRect = null;
            hit.source.onGaze(hu, hv, ContentSource.GAZE_CLICK);
        }
    }

    private static float[] hoverRectOf(Panel p) {
        if (p != null && p.source instanceof WebPanelSource) {
            return ((WebPanelSource) p.source).hoverRect();
        }
        return null;
    }

    /** Slightly generous, so the very edge of a button still counts as on it. */
    private static boolean inside(float[] r, float u, float v) {
        return r != null
                && u >= r[0] - 0.004f && u <= r[2] + 0.004f
                && v >= r[1] - 0.004f && v <= r[3] + 0.004f;
    }

    /**
     * A tap anywhere on the phone's screen presses whatever the gaze is on.
     * This is the default way to click: it is instant, it works on websites as
     * well as on the app's own buttons, and it cannot fire by accident.
     */
    public void tapSelect() {
        Panel p = lastHitPanel;
        if (p == null || p.source == null) return;
        lastClickAt = System.currentTimeMillis();
        dwellPanel = null;
        dwellMs = 0f;
        dwellProgress = 0f;
        // A tap ARMS the same "not this button again until you look away" guard
        // a stare does. It used to clear it, which had a nasty shape: tapping
        // the select-mode button switched to stare mode, the gaze was still on
        // that very button because you had just aimed at it, and the cooldown
        // expired while it sat there - so the button pressed itself and switched
        // straight back. Any button pressed by tap and then looked at did it.
        blockPanel = p;
        blockU = lastHitU;
        blockV = lastHitV;
        float[] r = hoverRectOf(p);
        blockRect = inside(r, lastHitU, lastHitV) ? r : null;
        p.source.onGaze(lastHitU, lastHitV, ContentSource.GAZE_CLICK);
    }

    /* ---- a finger on the glass -------------------------------------------
       Holding and dragging on the phone's screen scrolls the thing under the
       gaze, the way a thumb scrolls a phone: it follows the finger and coasts
       to a stop when you let go.

       What it does NOT do any more is replay the drag as touch events on the
       page. Those went wherever they landed, and at the top of a page - or on
       one that does not scroll at all - Chromium answered with an overscroll:
       the whole page slid with the finger and sprang back, which is exactly
       "it drags the display frame instead of scrolling the app". Now the page's
       own scroller is moved directly, and an inner container (a web app's list,
       a chat pane) is found and moved rather than the document behind it. */

    /** Movement, as a fraction of the screen, before a press becomes a drag. */
    private static final float DRAG_SLOP = 0.012f;
    /** Screen travel -> page travel. 1 = a full-screen stroke moves one screenful. */
    private static final float DRAG_GAIN = 1.15f;

    private Panel touchPanel;
    private float touchU0, touchV0;
    private float touchX0, touchY0;
    private float touchLastY, touchLastX;
    private long touchLastAt = 0L;
    private float touchVel = 0f;                 // screens per second, at release
    private boolean touchDragging = false;
    private boolean touchMoved = false;

    /**
     * @param phase 0 = down, 1 = move, 2 = up, 3 = cancel
     * @param x,y   position on the glass, 0..1 of the view
     */
    public void onGlassTouch(int phase, float x, float y) {
        if (phase == 0) {
            touchPanel = lastHitPanel;
            touchU0 = lastHitU;
            touchV0 = lastHitV;
            touchX0 = touchLastX = x;
            touchY0 = touchLastY = y;
            touchLastAt = System.currentTimeMillis();
            touchDragging = false;
            touchMoved = false;
            touchVel = 0f;
            return;
        }

        Panel p = touchPanel;
        if (p == null || !(p.source instanceof WebPanelSource)) {
            if (phase == 2 && !touchMoved) tapSelect();
            return;
        }
        WebPanelSource web = (WebPanelSource) p.source;

        if (phase == 1) {
            if (!touchDragging) {
                if (Math.abs(x - touchX0) < DRAG_SLOP && Math.abs(y - touchY0) < DRAG_SLOP) return;
                touchDragging = true;
                touchMoved = true;
                web.scrollBegin(touchU0, touchV0);
            }
            long now = System.currentTimeMillis();
            float dy = y - touchLastY;
            float dx = x - touchLastX;
            // Dragging DOWN shows what is above: the page moves with the finger,
            // so the scroll offset goes the other way. Same as a phone.
            web.scrollBy(-dx * 2f * DRAG_GAIN, -dy * DRAG_GAIN);
            float dt = Math.max(8L, now - touchLastAt) / 1000f;
            touchVel = -dy * DRAG_GAIN / dt;
            touchLastY = y;
            touchLastX = x;
            touchLastAt = now;
            return;
        }

        if (phase == 2) {
            if (touchDragging) {
                // Only coast off a stroke that was still moving when it ended.
                if (System.currentTimeMillis() - touchLastAt < 90
                        && Math.abs(touchVel) > 0.15f) {
                    web.scrollCoast(Math.max(-6f, Math.min(6f, touchVel)));
                }
            } else {
                tapSelect();                     // never moved: it was a tap
            }
            touchDragging = false;
            return;
        }
        touchDragging = false;
    }

    /* ---- scroll pads, for the stare-to-press mode -------------------------
       In gaze mode there is no finger, so the top and bottom edges of a website
       panel become pads: look at one and the page is swiped, again as a finger
       stroke rather than a jump, so it carries momentum and lands where a phone
       would land. Drawn by the renderer, which is the point - the old scroll
       buttons were injected into the page itself, where they covered content,
       moved with it, and had to be styled blind. */

    /** How much of the panel each pad covers, top and bottom. */
    public static final float PAD_V = 0.085f;
    private static final float PAD_REPEAT_MS = 520f;
    private static final float PAD_ARM_MS = 260f;

    private Panel padPanel;
    private int padZone = 0;                     // -1 = top, 1 = bottom, 0 = none
    private float padHeldMs = 0f;

    /** The window whose pads should be drawn, or null when there are none. */
    public Panel scrollPadPanel() { return padPanel; }
    /** -1 top, 1 bottom, 0 none - which pad the gaze is resting on. */
    public int scrollPadZone() { return padZone; }

    /** True for a window that a stare can scroll: a real page, in gaze mode. */
    private boolean padsApply(Panel p) {
        return p != null && !prefs.tapToSelect() && !p.uiPanel
                && p.source instanceof WebPanelSource && p.visible;
    }

    /**
     * Called from the gaze update with where the ray landed. Returns true when
     * the gaze is parked on a pad, so dwell-clicking is skipped there.
     */
    private boolean updateScrollPads(Panel hit, float hv, float dtMs) {
        if (!padsApply(hit)) {
            padPanel = null;
            padZone = 0;
            padHeldMs = 0f;
            return false;
        }
        padPanel = hit;
        int zone = hv < PAD_V ? -1 : (hv > 1f - PAD_V ? 1 : 0);
        if (zone == 0) {
            padZone = 0;
            padHeldMs = 0f;
            return false;
        }
        if (zone != padZone) {
            padZone = zone;
            padHeldMs = 0f;
        }
        padHeldMs += dtMs;
        // Arm briefly, then repeat: a glance at the edge should not scroll, a
        // rest there should keep scrolling.
        if (padHeldMs >= PAD_ARM_MS) {
            padHeldMs = PAD_ARM_MS - PAD_REPEAT_MS;
            // Looking at the BOTTOM edge means "go down the page". Aimed at the
            // middle of the panel, because that is where the content is - and
            // whatever scrolls there is what gets scrolled.
            float f = zone > 0 ? 0.78f : -0.78f;
            ((WebPanelSource) hit.source).scrollPage(0.5f, 0.5f, f);
        }
        return true;
    }

    /**
     * Whether a page is allowed to open a second window by itself. On means
     * blocked; see {@link Prefs#blockPopups()} for why that is the default.
     */
    public boolean blockPopups() { return prefs.blockPopups(); }

    public String toggleBlockPopups() {
        boolean on = !prefs.blockPopups();
        prefs.setB("blockPopups", on);
        toast = on
                ? "Ch\u1eb7n trang t\u1ef1 m\u1edf tab m\u1edbi"
                : "Cho ph\u00e9p trang t\u1ef1 m\u1edf tab m\u1edbi";
        return toast;
    }

    /** Switches between tap-to-press and stare-to-press, and says which won. */
    public String toggleSelectMode() {
        boolean tap = prefs.tapToSelect();
        prefs.setSelectMode(tap ? Prefs.SELECT_GAZE : Prefs.SELECT_TAP);
        toast = tap
                ? "Ch\u1ecdn b\u1eb1ng c\u00e1ch nh\u00ecn "
                  + (prefs.dwellMs() / 1000f) + "s"
                : "Ch\u1ecdn b\u1eb1ng c\u00e1ch ch\u1ea1m m\u00e0n h\u00ecnh";
        return toast;
    }

    /** Shows the status card exactly while the stream has nothing to show. */
    private void updatePcPanel() {
        StreamSource st = stream;
        if (st != null) st.setGazeControl(prefs.gazeMouse());
        if (pcPanel == null) return;
        boolean show = stream == null || !stream.hasFrame();
        pcPanel.visible = show;
        pcPanel.interactive = show;
    }

    /* ---- driving the desktop mouse: pick ONE ------------------------------
       There are two ways to do it and they are not the same thing:

         GAZE  sends an ABSOLUTE position - where you look on the panel is where
               the cursor goes. Right for using a desktop: menus, buttons, links.
         HEAD  sends RELATIVE deltas - turning your head nudges the cursor. Right
               for a game that has captured the pointer, where there is no
               absolute position to send.

       So neither is redundant. What was wrong is that nothing stopped both being
       on, and then every frame sent an absolute position AND a delta, so the
       cursor fought itself and neither control worked - which is exactly the
       shape of "I turned this on and it did nothing". They are one setting now:
       off, gaze, or head, and it cannot express the broken combination. */
    public static final int PC_MOUSE_OFF = 0, PC_MOUSE_GAZE = 1, PC_MOUSE_HEAD = 2;

    public int pcMouseMode() {
        if (prefs.headMouse()) return PC_MOUSE_HEAD;
        return prefs.gazeMouse() ? PC_MOUSE_GAZE : PC_MOUSE_OFF;
    }

    /** Sets the one mode, clearing whichever other was on. */
    public void setPcMouseMode(int mode) {
        prefs.setB("gazeMouse", mode == PC_MOUSE_GAZE);
        prefs.setB("headMouseOn", mode == PC_MOUSE_HEAD);
        toast = mode == PC_MOUSE_HEAD
                ? "Chu\u1ed9t PC: theo \u0111\u1ea7u (cho game)"
                : (mode == PC_MOUSE_GAZE
                    ? "Chu\u1ed9t PC: theo \u0111i\u1ec3m nh\u00ecn"
                    : "Chu\u1ed9t PC: T\u1eaeT");
    }

    /** Off -> gaze -> head -> off. */
    public int cyclePcMouseMode() {
        int next = (pcMouseMode() + 1) % 3;
        setPcMouseMode(next);
        return next;
    }

    /** Relative deltas, for a game that has captured the pointer. See above. */
    private void headAsMouse(float dtMs) {
        if (stream == null || !stream.link().isConnected() || !prefs.headMouse()) {
            haveLastAngles = false;
            return;
        }
        float yaw = head.yaw(), pitch = head.pitch();
        if (!haveLastAngles) {
            lastYaw = yaw; lastPitch = pitch; haveLastAngles = true;
            return;
        }
        float dy = yaw - lastYaw;
        while (dy > 180f) dy -= 360f;
        while (dy < -180f) dy += 360f;
        float dp = pitch - lastPitch;
        lastYaw = yaw; lastPitch = pitch;

        // yaw grows to the left (rotation about +Y), the mouse grows to the right.
        float s = prefs.headMouseSens();
        int mx = Math.round(-dy * s);
        int my = Math.round(-dp * s);
        if (mx != 0 || my != 0) stream.link().sendMouseMove(mx, my);
    }

    // ---- key handling ------------------------------------------------------

    /** Volume up flips how buttons are pressed: tap the screen, or stare. */
    public void onVolumeUp() { toggleSelectMode(); }

    /** Volume down re-centres the world on wherever you are looking now. */
    public void onVolumeDown() { calibrateNow(); }

    /**
     * Full-orientation calibration: the direction being looked at right now
     * becomes straight ahead, level and upright. Stored so it survives a restart.
     */
    /**
     * Recenter in {@code seconds}. Pressing a button with your gaze means you
     * are looking AT the button when it fires, so calibrating on the spot would
     * make "straight ahead" point at your feet. The countdown gives you time to
     * lift your head and look forward first.
     */
    public void recenterIn(int seconds) {
        calibCountdownMs = Math.max(1, Math.min(10, seconds)) * 1000f;
        toast = "Nh\u00ecn th\u1eb3ng v\u1ec1 ph\u00eda tr\u01b0\u1edbc... " + seconds;
    }

    public int recenterCountdown() {
        return calibCountdownMs <= 0f ? 0 : (int) Math.ceil(calibCountdownMs / 1000f);
    }

    private void tickRecenter(float dtMs) {
        if (calibCountdownMs <= 0f) return;
        int before = (int) Math.ceil(calibCountdownMs / 1000f);
        calibCountdownMs -= dtMs;
        int after = (int) Math.ceil(calibCountdownMs / 1000f);
        if (calibCountdownMs <= 0f) {
            calibCountdownMs = 0f;
            calibrateNow();
        } else if (after != before) {
            toast = "Nh\u00ecn th\u1eb3ng v\u1ec1 ph\u00eda tr\u01b0\u1edbc... " + after;
        }
    }

    public void calibrateNow() {
        head.calibrate();
        String data = head.saveCalibration();
        if (!data.isEmpty()) {
            prefs.setCalibration(data);
            prefs.setCalibratedAt(System.currentTimeMillis());
        }
        toast = "\u0110\u00e3 c\u0103n ch\u1ec9nh h\u01b0\u1edbng nh\u00ecn";
    }

    /**
     * Restores the recentering saved by the launcher screen.
     *
     * Only if it is fresh. The stored value is a yaw angle measured against the
     * game-rotation-vector's own heading origin, and that origin is only stable
     * while the sensor keeps running - after the phone has been put down for an
     * hour it means nothing. An old value would drop the desktop somewhere off
     * to the side; ignoring it lets HeadTracker recentre on the first sample
     * instead, which puts the desktop wherever the user is already looking.
     */
    private static final long CALIB_MAX_AGE_MS = 10 * 60 * 1000L;

    public void loadCalibration() {
        long at = prefs.calibratedAt();
        if (at <= 0 || System.currentTimeMillis() - at > CALIB_MAX_AGE_MS) return;
        head.loadCalibration(prefs.calibration());
    }

    // ---- ball game ---------------------------------------------------------

    /**
     * A ball in front of you that your hand can grab. Needs the rear lens and
     * the blob tracker running, so this turns both on; the content windows are
     * parked because the game owns the space while it is up.
     */
    /** Whether the user had hand gestures on before the game switched them on. */
    private boolean handGesturesBeforeGame = false;

    public void startBallGame() {
        prefs.setI("camFacing", CameraSource.FACING_BACK);
        handGesturesBeforeGame = prefs.handGestures();
        setHandGestures(true);
        post(() -> {
            if (ball == null) ball = new BallGame();
            ball.reset();
            soloContent(null);
            focused = null;
            noHandMs = 0f;
            handWasSeen = false;
            toast = "\u0110\u01b0a tay ra tr\u01b0\u1edbc camera: ch\u1ea1m l\u00e0 b\u00f3ng "
                    + "b\u1eadt \u0111i, n\u1eafm tay \u0111\u1ec3 c\u1ea7m, m\u1edf tay "
                    + "\u0111\u1ec3 n\u00e9m";
        });
    }

    public void stopBallGame() {
        post(() -> {
            ball = null;
            // Hand the tracker back exactly as it was. Leaving it running after
            // the game meant the two-hand ZOOM gesture stayed live, and any two
            // skin-coloured things in view - a face and a hand, two hands on a
            // desk - kept writing panelSpan every frame. That is why the
            // screen-size button "did nothing": whatever it set was overwritten
            // between one frame and the next.
            if (!handGesturesBeforeGame) setHandGestures(false);
            restoreContent();
            toast = "\u0110\u00e3 tho\u00e1t tr\u00f2 ch\u01a1i";
        });
    }

    /**
     * Says out loud what the tracker is doing while the game is up. A skin blob
     * either finds your hand or it does not, and when it does not the world
     * looks identical to a broken build - so the game reports it.
     */
    private void ballHints(BallGame bg, HandTracker h, float dtMs) {
        boolean seen = bg.handVisible();
        if (seen) {
            noHandMs = 0f;
            if (!handWasSeen) toast = "Th\u1ea5y tay r\u1ecdi";
        } else {
            noHandMs += dtMs;
            if (noHandMs > 2500f) {
                noHandMs = 0f;
                toast = h == null || !prefs.handGestures()
                        ? "Ch\u01b0a b\u1eadt \u0111i\u1ec1u khi\u1ec3n b\u1eb1ng tay"
                        : "Kh\u00f4ng th\u1ea5y tay: \u0111\u01b0a b\u00e0n tay v\u00e0o "
                          + "khung tr\u01b0\u1edbc m\u1eb7t, ch\u1ed7 s\u00e1ng";
            }
        }
        handWasSeen = seen;
    }

    public boolean ballGameOn() { return ball != null; }

    /** Read by the renderer; null when the game is not running. */
    public BallGame ballGame() { return ball; }

    public HandTracker handTracker() { return hands; }

    // ---- theme ------------------------------------------------------------

    private String cachedThemeKey = "";
    private float[] cSkyTop, cSkyBottom, cGridLine, cHorizon, cClear, cAccent, cAccent2;

    private void ensureThemeColors() {
        String key = prefs.theme() + "|" + prefs.bgColor() + "|" + prefs.background();
        if (key.equals(cachedThemeKey) && cSkyTop != null) return;
        cachedThemeKey = key;

        Themes.Theme t = Themes.byId(prefs.theme());
        String custom = prefs.bgColor();
        if (custom != null && !custom.isEmpty()) {
            // A custom space colour replaces the gradient; the darker end keeps
            // some depth so the world does not look like flat paint.
            cSkyTop = Themes.rgb(custom);
            cSkyBottom = new float[]{cSkyTop[0] * 0.35f, cSkyTop[1] * 0.35f, cSkyTop[2] * 0.35f};
        } else {
            cSkyTop = Themes.rgb(t.skyTop);
            cSkyBottom = Themes.rgb(t.skyBottom);
        }
        cGridLine = Themes.rgb(t.gridLine);
        cHorizon = Themes.rgb(t.horizon);
        cClear = prefs.background() == 2 ? cSkyTop : new float[]{0f, 0f, 0f};
        cAccent = Themes.rgb(t.accent);
        cAccent2 = Themes.rgb(t.accent2);
    }

    public float[] skyTopColor()    { ensureThemeColors(); return cSkyTop; }
    public float[] skyBottomColor() { ensureThemeColors(); return cSkyBottom; }
    public float[] gridLineColor()  { ensureThemeColors(); return cGridLine; }
    public float[] horizonColor()   { ensureThemeColors(); return cHorizon; }
    public float[] clearColor()     { ensureThemeColors(); return cClear; }
    public float[] accentColor()    { ensureThemeColors(); return cAccent; }
    public float[] accent2Color()   { ensureThemeColors(); return cAccent2; }
    public float gridAmount()       { return prefs.showGrid() ? 1f : 0f; }

    /** Applied by the bridge; forces the colour cache to rebuild next frame. */
    public void setTheme(String id) {
        prefs.setTheme(Themes.byId(id).id);
        cachedThemeKey = "";
    }

    public void setSpaceColor(String hex) {
        prefs.setBgColor(hex);
        cachedThemeKey = "";
    }

    public String serverBase() { return server.baseUrl(); }

    public interface ExitListener {
        void onExitRequested();
        /** Leave VR and open the "this phone streams its screen" activity. */
        void onHostServerRequested();
        /** Screen brightness, 0..1, or -1 to hand it back to the system. */
        void onBrightness(float value);
    }

    private ExitListener exitListener;

    public void setExitListener(ExitListener l) { exitListener = l; }

    public void requestExit() {
        if (exitListener != null) exitListener.onExitRequested();
    }

    public void requestHostServer() {
        if (exitListener != null) exitListener.onHostServerRequested();
    }

    /**
     * Screen brightness in per cent, held on the window so automatic brightness
     * cannot move it while you are inside the headset. 0 = hand it back to the
     * system.
     */
    public void setBrightnessPercent(int percent) {
        int p = Math.max(0, Math.min(100, percent));
        float v = p <= 0 ? -1f : Math.max(0.02f, p / 100f);
        prefs.setF("brightness", v);
        if (exitListener != null) exitListener.onBrightness(v);
        toast = p <= 0 ? "\u0110\u1ed9 s\u00e1ng: theo h\u1ec7 th\u1ed1ng"
                       : ("\u0110\u1ed9 s\u00e1ng " + p + "%");
    }

    /** 0 when brightness is left to the system. */
    public int brightnessPercent() {
        float v = prefs.brightness();
        return v < 0f ? 0 : Math.round(v * 100f);
    }

    /**
     * Panel geometry changed (size, distance, curvature). Note what this does
     * NOT do: rebuild the eye framebuffers. It used to, on every settings tap -
     * two texture allocations for a change of dwell time - and that is a visible
     * hitch. Only supersampling needs that; see {@link #applyOpticsSettings()}.
     */
    public void applyLayoutSettings() {
        post(this::applyPanelSizes);
    }

    /** Supersampling changed, so the eye buffers have to be reallocated. */
    public void applyOpticsSettings() {
        post(() -> {
            applyPanelSizes();
            if (renderer != null) renderer.requestFboRebuild();
        });
    }

    /**
     * Tears everything down. Sockets, decoders and players are closed straight
     * away on the calling thread - deferring that to the GL queue meant the work
     * never ran once the GL thread had already been paused, so the desktop
     * connection stayed open and the next session got nothing but black.
     * Only the GL object deletion is queued, and that is harmless to miss
     * because the EGL context dies with the activity anyway.
     */
    public void release() {
        slideshowOn = false;
        if (slideSource != null) slideSource.stopIo();
        for (Panel p : panels) if (p.source != null) p.source.stopIo();
        if (camera != null) camera.stopIo();
        if (environment != null) environment.stopIo();
        stream = null;

        post(() -> {
            for (Panel p : panels) if (p.source != null) p.source.release();
            panels.clear();
            if (camera != null) { camera.release(); camera = null; }
            if (environment != null) { environment.release(); environment = null; }
        });
        releaseHandTracker();
    }

    /**
     * The tracker owns an 8 MB model and the native memory behind it, so it is
     * not something to leave lying around once nothing is asking for hands.
     * buildHandTracker makes another on demand; loading the model again costs a
     * fraction of a second, which is cheaper than holding it all session.
     */
    private void releaseHandTracker() {
        HandTracker h = hands;
        hands = null;
        if (h != null) h.release();
    }
}
