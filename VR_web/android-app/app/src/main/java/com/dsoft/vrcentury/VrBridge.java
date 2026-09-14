package com.dsoft.vrcentury;

import android.webkit.JavascriptInterface;

import com.dsoft.vrcentury.gl.Panel;
import com.dsoft.vrcentury.net.PcLink;
import com.dsoft.vrcentury.source.MediaSource;
import com.dsoft.vrcentury.source.WebPanelSource;

import java.util.List;

/**
 * Everything the in-headset web UI can ask the app to do.
 * Exposed to JavaScript as the global object "VR".
 */
public class VrBridge {

    private final VrShell shell;
    private final WebPanelSource owner;

    public VrBridge(VrShell shell, WebPanelSource owner) {
        this.shell = shell;
        this.owner = owner;
    }

    // ---- windows ---------------------------------------------------------

    /**
     * Goes to an address in the window already in front of you. A browser does
     * not spawn a window per link and neither does this - see
     * {@link #newTab(String)} for when you actually want another screen.
     */
    @JavascriptInterface
    public void open(String url) {
        shell.post(() -> shell.navigateHere(normalize(url)));
    }

    @JavascriptInterface
    public void newTab(String url) { shell.post(() -> shell.openWindow(normalize(url))); }

    /** Open an address asking for the MOBILE site (m.* hosts need this). */
    @JavascriptInterface
    public void openMobile(String url) { shell.post(() -> shell.openMobile(normalize(url))); }

    /** Page zoom for the window in front, in per cent steps. */
    @JavascriptInterface
    public void pageZoomBy(int delta) { shell.nudgePageZoom(delta); }

    @JavascriptInterface
    public int pageZoom() { return shell.pageZoom(); }

    /** Which element a swipe would scroll, and how far it can go. Diagnostic. */
    @JavascriptInterface
    public String scrollTarget() { return shell.scrollTargetInfo(); }

    /** How the page in front is being rasterised, and whether that is failing. */
    @JavascriptInterface
    public String panelDraw() { return shell.panelDrawInfo(); }

    @JavascriptInterface
    public boolean panelSoftwareDraw() { return shell.panelSoftwareDraw(); }

    /** True while a page has handed us a fullscreen view; see VrShell. */
    @JavascriptInterface
    public boolean panelFullscreen() { return shell.panelFullscreen(); }

    /** Software <-> GPU rasterisation for every panel. See WebPanelSource. */
    @JavascriptInterface
    public void toggleSoftwareDraw() { shell.toggleSoftwareDraw(); }

    /** Desktop site <-> mobile site for the window in front. */
    @JavascriptInterface
    public void toggleSiteMode() { shell.toggleSiteMode(); }

    @JavascriptInterface
    public boolean frontIsDesktop() { return shell.frontIsDesktop(); }

    @JavascriptInterface
    public void home() { shell.post(shell::openHome); }

    /** The phone's rear camera as a window, for looking at the room. */
    @JavascriptInterface
    public void openCamera() { shell.openCameraWindow(); }

    /**
     * The rear lens on the whole screen, with whatever was ticked on the
     * launcher floating in the middle of it. Pressing it again turns it off.
     */
    @JavascriptInterface
    public void toggleCameraView() {
        if (shell.cameraViewOn()) shell.stopCameraView();
        else shell.startCameraView();
    }

    @JavascriptInterface
    public boolean cameraViewOn() { return shell.cameraViewOn(); }

    /** Swap the floating picture / model for the next ticked one. */
    @JavascriptInterface
    public void nextOverlay() { shell.nextOverlay(); }

    /** Name of what is floating in front of you, "" when nothing is. */
    @JavascriptInterface
    public String overlayName() { return shell.overlayName(); }

    /** How many items are ticked on the launcher screen. */
    @JavascriptInterface
    public int overlayCount() { return shell.overlayCount(); }

    /** Back to the default viewing distance for the floating thing. */
    @JavascriptInterface
    public void recentreOverlay() { shell.recentreOverlay(); }

    /** Idle turn on the spot, on or off. Off = a thing you can look round. */
    @JavascriptInterface
    public void toggleOverlaySpin() { shell.toggleOverlaySpin(); }

    @JavascriptInterface
    public boolean overlaySpinning() { return shell.overlaySpinning(); }

    // ---- camera zoom, buttons, sizes, volume ------------------------------

    /** factor above 1 zooms the passthrough lens in, below 1 out. */
    @JavascriptInterface
    public void cameraZoomBy(float factor) { shell.nudgeCameraZoom(factor); }

    @JavascriptInterface
    public void resetCameraZoom() { shell.resetCameraZoom(); }

    @JavascriptInterface
    public float cameraZoom() { return shell.cameraZoom(); }

    @JavascriptInterface
    public float cameraMaxZoom() { return shell.cameraMaxZoom(); }

    /** Hide every button and leave only what is being watched, or bring them back. */
    @JavascriptInterface
    public void toggleChrome() { shell.toggleChrome(); }

    @JavascriptInterface
    public void showChrome() { shell.showChrome(); }

    @JavascriptInterface
    public boolean chromeHidden() { return shell.chromeHidden(); }

    /** Next of the five screen sizes. */
    @JavascriptInterface
    public void cycleScreenSize() { shell.cycleScreenSize(); }

    @JavascriptInterface
    public String screenSizeName() { return shell.screenSizeName(); }

    /**
     * Closer / further away. Moves the OBJECT when there is one being looked at,
     * otherwise the windows. See VrShell.dolly - there is no walking any more.
     */
    @JavascriptInterface
    public void dollyIn() { shell.dolly(-1); }

    @JavascriptInterface
    public void dollyOut() { shell.dolly(1); }

    /** Distance in metres, for the buttons to label themselves. */
    @JavascriptInterface
    public float dollyMeters() { return shell.dollyMeters(); }

    /** True while the arrows are moving an object rather than the windows. */
    @JavascriptInterface
    public boolean dollyIsObject() { return shell.dollyIsObject(); }

    /**
     * Which way up everything thinks it is: the display's turn from the device's
     * natural orientation, the camera sensor's own mounting angle, and the turn
     * actually applied to the picture and the hand. If the room looks upside
     * down, these three numbers say which one disagrees.
     */
    @JavascriptInterface
    public String orientInfo() {
        return "display " + shell.displayRotationDeg() + ", cam applied "
                + shell.cameraRotationDeg() + ", camRot pref "
                + shell.prefs().cameraRotation() + ", handRot pref "
                + shell.prefs().handRotation();
    }

    /** Raw and mapped hand position, for checking the orientation mapping. */
    @JavascriptInterface
    public String handPos() { return shell.handPos(); }

    @JavascriptInterface
    public void rotateHand() { shell.rotateHand(); }

    /** Measures the right hand orientation from one sample. See VrShell. */
    @JavascriptInterface
    public void calibrateHand() { shell.startHandCalibration(); }

    @JavascriptInterface
    public int handCalibCountdown() { return shell.handCalibCountdown(); }

    @JavascriptInterface
    public int handRotation() { return shell.handRotation(); }

    @JavascriptInterface
    public void toggleHandMirror() { shell.toggleHandMirror(); }

    /** Whether closing your hand may press what you are looking at. Off by default. */
    @JavascriptInterface
    public void toggleHandClick() { shell.setHandClick(!shell.handClick()); }

    @JavascriptInterface
    public boolean handClick() { return shell.handClick(); }

    @JavascriptInterface
    public boolean handMirror() { return shell.handMirror(); }

    /** Media volume in per cent, for plain 20/40/60/80/100 buttons. */
    @JavascriptInterface
    public void setVolumePercent(int percent) { shell.setVolumePercent(percent); }

    @JavascriptInterface
    public int volumePercent() { return shell.volumePercent(); }

    /** Screen brightness in per cent; 0 hands it back to the system. */
    @JavascriptInterface
    public void setBrightnessPercent(int percent) { shell.setBrightnessPercent(percent); }

    @JavascriptInterface
    public int brightnessPercent() { return shell.brightnessPercent(); }

    /**
     * This phone's own address on the Wi-Fi. Printed on the connection card so a
     * failed connection can be diagnosed from inside the headset: if the phone
     * is 192.168.1.x and the PC is 192.168.0.x, nothing else matters.
     */
    @JavascriptInterface
    public String deviceIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return "";
    }

    /** Navigates the window that currently has focus (the launcher page itself if none). */
    @JavascriptInterface
    public void navigate(String url) {
        shell.post(() -> {
            Panel f = shell.focused();
            if (f != null && f.source instanceof WebPanelSource && f.source != owner) {
                ((WebPanelSource) f.source).loadUrl(normalize(url));
            } else {
                owner.loadUrl(normalize(url));
            }
        });
    }

    @JavascriptInterface
    public void newWindow(String url) { shell.post(() -> shell.openWindow(normalize(url))); }

    // ---- selection mode ---------------------------------------------------

    /** 0 = tap the phone screen, 1 = stare at the button. */
    @JavascriptInterface
    public int selectMode() { return shell.prefs().selectMode(); }

    @JavascriptInterface
    public void setSelectMode(int mode) { shell.prefs().setSelectMode(mode); }

    @JavascriptInterface
    public String toggleSelectMode() { return shell.toggleSelectMode(); }

    // ---- browsing history ---------------------------------------------------

    /**
     * Every page visited, newest first, one per line as {@code url \t title}.
     * The title half is optional - a page recorded before it named itself has
     * only an address. See {@code VRX.historyList} for the reader.
     */
    @JavascriptInterface
    public String history() { return shell.prefs().history(); }

    @JavascriptInterface
    public void clearHistory() { shell.prefs().clearHistory(); }

    // ---- popups -------------------------------------------------------------

    /** True when a page is NOT allowed to open a second window by itself. */
    @JavascriptInterface
    public boolean blockPopups() { return shell.blockPopups(); }

    @JavascriptInterface
    public String toggleBlockPopups() { return shell.toggleBlockPopups(); }

    // ---- app switching ----------------------------------------------------

    @JavascriptInterface
    public void startHostServer() { shell.requestHostServer(); }

    @JavascriptInterface
    public void startBallGame() { shell.startBallGame(); }

    @JavascriptInterface
    public void stopBallGame() { shell.stopBallGame(); }

    @JavascriptInterface
    public boolean ballGameOn() { return shell.ballGameOn(); }

    /** Detaches the focused page into its own floating window. */
    @JavascriptInterface
    public void detachTab() { shell.post(shell::detachTab); }

    @JavascriptInterface
    public void closeWindow(int id) { shell.closePanel(id); }

    @JavascriptInterface
    public void closeFocused() {
        Panel f = shell.focused();
        if (f != null) shell.closePanel(f.id);
    }

    @JavascriptInterface
    public void focusWindow(int id) { shell.post(() -> shell.focusPanel(id)); }

    /** slot: -1 left, 0 center, 1 right, 2 above. */
    @JavascriptInterface
    public void moveFocused(int slot) { shell.post(() -> shell.moveFocused(slot)); }

    @JavascriptInterface
    public void back() {
        // Back leaves whatever layer you are in - the game, the album, the 360
        // picture - and once those are off it is the PREVIOUS PAGE, then the
        // home page when there is no previous page. See VrShell.goBack.
        if (!shell.goBack()) shell.toast("\u0110ang \u1edf trang ch\u1ee7");
    }

    /** One entry back inside the page in front of you, for a website's own history. */
    @JavascriptInterface
    public void pageBack() {
        shell.post(() -> {
            Panel f = shell.focused();
            if (f != null && f.source instanceof WebPanelSource) {
                ((WebPanelSource) f.source).goBack();
            }
        });
    }

    @JavascriptInterface
    public void forward() {
        Panel f = shell.focused();
        if (f != null && f.source instanceof WebPanelSource) ((WebPanelSource) f.source).goForward();
    }

    @JavascriptInterface
    public void reload() {
        Panel f = shell.focused();
        if (f != null && f.source instanceof WebPanelSource) ((WebPanelSource) f.source).reload();
    }

    @JavascriptInterface
    public void scrollFocused(int dy) {
        Panel f = shell.focused();
        if (f != null && f.source != null) f.source.onScroll(0, dy);
    }

    @JavascriptInterface
    public String windows() {
        StringBuilder sb = new StringBuilder("[");
        List<Panel> content = shell.contentPanels();
        Panel focused = shell.focused();
        for (int i = 0; i < content.size(); i++) {
            Panel p = content.get(i);
            String title = p.title;
            if (p.source instanceof WebPanelSource) {
                String t = ((WebPanelSource) p.source).title();
                if (t != null && !t.isEmpty()) title = t;
            }
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(p.id)
              .append(",\"title\":\"").append(escape(title)).append('"')
              .append(",\"yaw\":").append(Math.round(p.yawDeg))
              .append(",\"focused\":").append(p == focused).append('}');
        }
        return sb.append(']').toString();
    }

    // ---- view / comfort ---------------------------------------------------

    /** Full-orientation calibration: look straight ahead, then call this. */
    @JavascriptInterface
    public void recenter() { shell.calibrateNow(); }

    /** Recenter after a pause, so the user can look forward before it fires. */
    @JavascriptInterface
    public void recenterIn(int seconds) { shell.recenterIn(seconds); }

    @JavascriptInterface
    public int recenterCountdown() { return shell.recenterCountdown(); }

    /** Picture orientation switches: "flipX", "flipY", "swapEyes", "invertHead". */
    @JavascriptInterface
    public boolean flag(String key) { return shell.prefs().b(key, false); }

    @JavascriptInterface
    public boolean toggleFlag(String key) {
        boolean next = !shell.prefs().b(key, false);
        shell.prefs().setB(key, next);
        return next;
    }

    /** One of the ten procedural environments, 0..9. */
    @JavascriptInterface
    public int spaceStyle() { return shell.prefs().spaceStyle(); }

    @JavascriptInterface
    public void setSpaceStyle(int style) {
        shell.prefs().setI("spaceStyle", Math.max(0, Math.min(9, style)));
    }

    /** Gaze-driven desktop mouse: off = the PC keeps its own mouse to itself. */
    @JavascriptInterface
    public boolean gazeMouse() { return shell.prefs().gazeMouse(); }

    @JavascriptInterface
    public boolean toggleGazeMouse() {
        // Turning gaze control on turns head control off, because the two fight
        // over the same cursor. See VrShell.setPcMouseMode.
        boolean next = shell.pcMouseMode() != VrShell.PC_MOUSE_GAZE;
        shell.setPcMouseMode(next ? VrShell.PC_MOUSE_GAZE : VrShell.PC_MOUSE_OFF);
        return next;
    }

    /** Off -> point with the gaze -> point with the head -> off. */
    @JavascriptInterface
    public int cyclePcMouse() { return shell.cyclePcMouseMode(); }

    @JavascriptInterface
    public int pcMouseMode() { return shell.pcMouseMode(); }

    /** Dwell time in ms; also used by the feet panel's -/+ buttons. */
    @JavascriptInterface
    public int dwellMs() { return shell.prefs().dwellMs(); }

    @JavascriptInterface
    public void setDwellMs(int ms) {
        shell.prefs().setI("dwell", Math.max(500, Math.min(6000, ms)));
    }

    @JavascriptInterface
    public boolean calibrated() { return shell.head().calibrated(); }

    /**
     * Panel width in degrees: the main "how big is my screen" control. Through
     * VrShell.setPanelSpan like every other route to it, so the clamp and the
     * relayout cannot drift apart from the size button's.
     */
    @JavascriptInterface
    public void setZoom(float span) {
        shell.setPanelSpan(span, "settings");
    }

    @JavascriptInterface
    public void nudgeZoom(float delta) {
        shell.setPanelSpan(shell.panelSpan() + delta, "zoom buttons");
    }

    @JavascriptInterface
    public void setDistance(float meters) {
        shell.prefs().setF("panelDist", Math.max(1.2f, Math.min(12f, meters)));
        shell.applyLayoutSettings();
    }

    @JavascriptInterface
    public void setCurve(float c) {
        shell.prefs().setF("panelCurve", Math.max(0f, Math.min(1f, c)));
        shell.applyLayoutSettings();
    }

    /** Keys whose value changes panel geometry; everything else needs no work. */
    private static boolean affectsGeometry(String key) {
        return "panelSpan".equals(key) || "panelDist".equals(key)
                || "panelCurve".equals(key) || "mediaZoom".equals(key)
                || "fov".equals(key);
    }

    @JavascriptInterface
    public void setSetting(String key, String value) {
        shell.prefs().setAuto(key, value);
        // Only the work the change actually needs. Every tap used to relayout
        // every window AND reallocate both eye framebuffers - on settings as
        // innocent as the dwell time, or the keyboard opening and shortening it.
        if ("ss".equals(key)) shell.applyOpticsSettings();
        else if (affectsGeometry(key)) shell.applyLayoutSettings();
    }

    @JavascriptInterface
    public String getSetting(String key) { return shell.prefs().getAuto(key); }

    @JavascriptInterface
    public void resetOptics() {
        shell.prefs().resetOptics();
        shell.applyOpticsSettings();
    }

    // ---- background / passthrough ------------------------------------------

    /** 0 = grid world, 1 = camera passthrough, 2 = black. */
    @JavascriptInterface
    public void setBackground(int mode) { shell.setBackground(mode); }

    @JavascriptInterface
    public int background() { return shell.backgroundMode(); }

    /** One button: camera passthrough + gesture feed on/off. */
    @JavascriptInterface
    public void toggleCamera() { shell.toggleCamera(); }

    @JavascriptInterface
    public boolean cameraOn() { return shell.cameraRunning(); }

    @JavascriptInterface
    public void rotateCamera() {
        int r = (shell.prefs().cameraRotation() + 90) % 360;
        shell.prefs().setI("camRot", r);
    }

    // ---- media --------------------------------------------------------------

    /** projection: 0 flat panel, 1 = 180 dome, 2 = full 360 sphere. */
    @JavascriptInterface
    public void openMedia(String uri, boolean video, int projection) {
        shell.openMedia(uri, video, projection);
    }

    @JavascriptInterface
    public void clearEnvironment() { shell.clearEnvironment(); }

    // ---- album slideshow ------------------------------------------------------

    /**
     * items: one entry per line, "uri|0" photo or "uri|1" video, in display order.
     * Photos advance on the timer, clips play through and then advance.
     */
    @JavascriptInterface
    public void openAlbum(String items, int startIndex, int projection, String albumName) {
        shell.openAlbum(items, startIndex, projection, albumName);
    }

    @JavascriptInterface
    public void slideNext() { shell.slideNext(); }

    @JavascriptInterface
    public void slidePrev() { shell.slidePrev(); }

    @JavascriptInterface
    public void stopAlbum() { shell.stopSlideshow(); }

    @JavascriptInterface
    public String slideState() { return shell.slideStateJson(); }

    @JavascriptInterface
    public void setSlideSeconds(int seconds) {
        shell.prefs().setI("slideSec", Math.max(1, Math.min(120, seconds)));
    }

    @JavascriptInterface
    public void setSlideAuto(boolean on) { shell.prefs().setB("slideAuto", on); }

    @JavascriptInterface
    public void setSlideLoop(boolean on) { shell.prefs().setB("slideLoop", on); }

    // ---- theme -----------------------------------------------------------------

    @JavascriptInterface
    public String themes() { return Themes.allJson(); }

    @JavascriptInterface
    public String theme() { return shell.prefs().theme(); }

    @JavascriptInterface
    public void setTheme(String id) { shell.setTheme(id); }

    /** "#RRGGBB", or empty to follow the theme. */
    @JavascriptInterface
    public void setSpaceColor(String hex) { shell.setSpaceColor(hex); }

    @JavascriptInterface
    public String spaceColor() { return shell.prefs().bgColor(); }

    @JavascriptInterface
    public void togglePlay() {
        MediaSource m = shell.focusedMedia();
        if (m != null) m.togglePlay();
    }

    @JavascriptInterface
    public void seek(int ms) {
        MediaSource m = shell.focusedMedia();
        if (m != null) m.seekBy(ms);
    }

    @JavascriptInterface
    public String mediaState() {
        MediaSource m = shell.focusedMedia();
        if (m == null) return "{\"active\":false}";
        return "{\"active\":true,\"playing\":" + m.playing()
                + ",\"pos\":" + m.positionMs()
                + ",\"dur\":" + m.durationMs()
                + ",\"video\":" + m.isVideo() + "}";
    }

    // ---- pc streaming --------------------------------------------------------

    @JavascriptInterface
    public void connectPc(String host, int port) {
        shell.connectPc(host, port <= 0 ? 47810 : port);
    }

    @JavascriptInterface
    public void disconnectPc() { shell.disconnectPc(); }

    @JavascriptInterface
    public String pcStatus() { return shell.streamStatus(); }

    @JavascriptInterface
    public void pcRetry() { shell.retryPc(); }

    @JavascriptInterface
    public String pcAudio() { return shell.streamAudioStatus(); }

    // ---- camera + hand gestures -------------------------------------------

    /** 0 = back lens, 1 = front lens. */
    @JavascriptInterface
    public int camFacing() { return shell.prefs().camFacing(); }

    @JavascriptInterface
    public void toggleCamFacing() { shell.toggleCamFacing(); }

    @JavascriptInterface
    public boolean handGestures() { return shell.prefs().handGestures(); }

    @JavascriptInterface
    public boolean toggleHandGestures() {
        boolean next = !shell.prefs().handGestures();
        shell.setHandGestures(next);
        return next;
    }

    /** "2 tay, zoom x1.3" / "1 tay" / "khong thay tay", empty when off. */
    @JavascriptInterface
    public String handStatus() { return shell.handStatus(); }

    @JavascriptInterface
    public String discoverPc() {
        List<String> found = PcLink.discover(1200);
        return found.toString();
    }

    @JavascriptInterface
    public void setHeadMouse(boolean on) {
        shell.setPcMouseMode(on ? VrShell.PC_MOUSE_HEAD : VrShell.PC_MOUSE_OFF);
    }

    @JavascriptInterface
    public boolean headMouse() { return shell.prefs().headMouse(); }

    @JavascriptInterface
    public void pcKey(int keyCode, boolean down) {
        if (shell.stream() != null) shell.stream().link().sendKey(keyCode, down);
    }

    @JavascriptInterface
    public void pcButton(int button, boolean down) {
        if (shell.stream() != null) shell.stream().link().sendMouseButton(button, down);
    }

    @JavascriptInterface
    public void pcText(String text) {
        if (shell.stream() == null || text == null) return;
        shell.stream().link().send("{\"t\":\"text\",\"s\":\"" + escape(text) + "\"}");
    }

    // ---- misc ----------------------------------------------------------------

    @JavascriptInterface
    public String serverBase() { return shell.serverBase(); }

    /** Latest transient status message (stream connection, errors...). */
    @JavascriptInterface
    public String status() { return shell.consumeToast(); }

    @JavascriptInterface
    public void exitVr() { shell.requestExit(); }

    private static String normalize(String url) {
        if (url == null || url.trim().isEmpty()) return "about:blank";
        String u = url.trim();
        if (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("file://")
                || u.startsWith("about:") || u.startsWith("data:")) return u;
        if (u.contains(" ") || (!u.contains(".") && !u.contains(":"))) {
            return "https://www.google.com/search?q=" + android.net.Uri.encode(u);
        }
        return "https://" + u;
    }

    private static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': break;
                default: if (c < 0x20) sb.append(' '); else sb.append(c);
            }
        }
        return sb.toString();
    }
}
