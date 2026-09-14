package com.dsoft.vrcentury.source;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

/**
 * A real WebView rendered off-screen into a SurfaceTexture, so it can be mapped
 * onto a curved VR panel. Gaze events are replayed as genuine touch events, which
 * means every website behaves normally.
 */
public class WebPanelSource extends SurfaceSource {

    public interface Listener {
        /** target=_blank / window.open -> the shell may spawn another panel. */
        void onNewWindowRequested(String url);
        void onTitleChanged(WebPanelSource src, String title);

        /**
         * The window has arrived somewhere: a load finished, or the page pushed
         * a history entry of its own. Fires for every page the panel reaches,
         * not only for addresses the user typed, which is what makes a history
         * a history. The title may still be empty at this point - it arrives on
         * its own callback and often lands a moment later.
         */
        default void onPageLoaded(WebPanelSource src, String url, String title) { }
    }

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ViewGroup host;
    private WebView web;
    private Listener listener;

    private volatile boolean drawing = false;
    private volatile boolean dirty = true;
    private long lastForcedDraw = 0L;
    /* ---- how often it actually draws ---------------------------------------
       Measured on the device: the hardware draw path cost 150% of one core with
       nothing but a static page open, against 49% for the software one. The
       reason is not that the draw is dear, it is that it happens on every single
       vsync - Chromium's draw functor invalidates the view continuously to keep
       compositing, TrackedWebView.invalidate() turns that into dirty=true, and a
       page that has not changed a pixel gets redrawn sixty times a second.

       Nothing needs sixty. Video is thirty, a web page is far less, and the
       panel is a texture on a curved quad being resampled through a lens. */
    private static final long MIN_DRAW_GAP_MS = 33;      // 30 fps ceiling
    private long lastDrawAt = 0L;
    private int drawsThisWindow = 0;
    private long rateWindowAt = 0L;
    private volatile int drawsPerSec = 0;
    private String pendingUrl;
    private String pendingHtml;
    private Object pendingJsObject;
    private String pendingJsName;
    private volatile String currentUrl = "";
    private volatile String currentTitle = "";
    /**
     * Which site to ask for. MOBILE by default now.
     *
     * Desktop was the default on the grounds that a big virtual screen suits a
     * desktop layout. In practice a phone layout is the better fit: the panel is
     * 465 CSS pixels across, which is a phone, and a desktop page shrunk to that
     * width has text you cannot read and controls too small to hit with a gaze.
     * Mobile hosts also stop fighting - ask m.youtube.com with a desktop agent
     * and it bounces you to www.
     *
     * Still per panel and still switchable, so a page that only works as a
     * desktop site is one press away.
     */
    private boolean desktopUa = false;

    private static final String UA_DESKTOP =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final String UA_MOBILE =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    /** Page zoom in per cent, applied to every page this panel loads. */
    private int pageZoom = 100;
    /** Draw the page over whatever is behind the panel, not on a filled card. */
    private boolean transparent = false;

    private Choreographer.FrameCallback frameCallback;

    /**
     * The view a page hands over when it wants to go fullscreen, and the
     * callback that takes it back.
     *
     * Without handling this, WebChromeClient refuses the request silently and
     * the fullscreen button on a player does nothing at all - which is what was
     * reported. A page cannot go fullscreen by itself: it asks the host for
     * somewhere to put a view, and if the host does not answer, nothing happens.
     *
     * Here "fullscreen" means the panel, which is the whole screen as far as the
     * page is concerned. The view is put in the same host and DRAWN INSTEAD of
     * the WebView - see drawOnce - so it fills the panel it was already on.
     */
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;

    public boolean isFullscreen() { return fullscreenView != null; }

    private static final String TAG = "WebPanel";

    /**
     * What the panel shows where the page has not painted anything yet.
     *
     * Read the history here carefully, because it is a lesson. This was black,
     * and a "black band under the content while scrolling" was reported. It was
     * changed to a light neutral - and the band did not go away, it went WHITE.
     * The fill was never the bug: the bug is that the WebView hands back nothing
     * for the region that has just been scrolled into view, and all that changed
     * was the colour of the nothing. See {@link #softwareDraw}.
     */
    private static final int PANEL_BG = 0xFFEDEFF3;

    /**
     * Draw the page through a Bitmap instead of straight into the surface's
     * hardware canvas.
     *
     * Off for CONTENT, on for the app's own pages - VrShell sets it when it
     * builds them. The reason for each half is a measurement:
     *
     *                    hardware        software
     *   static page   137%, 29 fps     46%,  2 fps
     *   video         138%, 27 fps     91%, 20 fps
     *
     * The hardware path redraws about thirty times a second WHATEVER is on the
     * page, because Chromium's draw functor invalidates the view continuously to
     * keep compositing and TrackedWebView turns that into dirty=true. The
     * software path only redraws when the page really changed, which for a page
     * of buttons is twice a second. So the app's own furniture - control board,
     * tab strip, dock - is drawn in software: it is static, it is three of the
     * four panels open at rest, and it can never contain a video.
     *
     * Content stays on hardware, because VIDEO CANNOT BE CAPTURED ANY OTHER WAY.
     *
     * A page's video is not painted by the page. It lives on its own hardware
     * layer that Chromium's draw functor composites in - so it appears on the
     * hardware canvas and is simply absent from a software rasterisation of the
     * DOM. That is the "YouTube plays the sound but there is no picture" report:
     * the audio has nothing to do with the drawing, and the video rectangle came
     * back empty because the only thing that can fill it was never asked.
     *
     * This path was never the fix for the blank band either - that was the
     * scroll offset, see {@link #drawPage}, and the compensation applies to both
     * paths. It is kept for two reasons: it is the path the fix was measured on,
     * and it is the only one that can be measured at all, because the finished
     * pixels pass through a bitmap we own. See {@link #coverage}.
     */
    private volatile boolean softwareDraw = true;

    /**
     * Pick the path from what the page is doing, rather than picking one and
     * living with its worst case.
     *
     * The expensive half of hardware drawing is that it redraws about 25 times a
     * second whatever is on the page - and the only thing that NEEDS it is
     * video, which cannot be captured any other way. A page with no video
     * playing has nothing to gain from it. So: software until something starts
     * playing, hardware while it does, back to software when it stops. Measured
     * on the device, that is 47% of one core sitting on a page against 100% with
     * a film running, instead of paying the 100% the whole time.
     *
     * The control-board button turns this off and pins whichever path it sets,
     * so there is still a manual escape.
     */
    private volatile boolean autoDraw = true;
    private long lastMediaPollAt = 0L;

    /** Scratch for the software path; allocated on first use, on the UI thread. */
    private Bitmap softBitmap;
    private Canvas softCanvas;
    /**
     * How much of the last software frame was actually PAINTED, 0..1, sampled on
     * a sparse grid. This is the blank band, as a number.
     *
     * The band is invisible to every other kind of test: the page reports the
     * right scroll offset, no exception is thrown, the draw returns normally,
     * and the only witness is a human looking at a panel inside a headset. With
     * the software path the finished pixels are in a bitmap we own for a moment,
     * so it costs a few hundred reads to ask how many of them are not still the
     * fill colour. Coverage that falls off a cliff after a scroll IS the bug.
     */
    private volatile float coverage = -1f;
    private long lastCoverageAt = 0L;
    /** While this is in the future, the ink probe may rasterise. See measureViaBitmap. */
    private volatile long inkWantedUntil = 0L;


    /** Non-empty when the last draw threw. Reported on the status line. */
    private volatile String drawError = "";
    private long lastDrawErrorLogAt = 0L;

    /**
     * Box of the clickable element currently under the gaze, as {u0,v0,u1,v1} in
     * panel coordinates, or null when the gaze is not on anything clickable.
     * VrShell anchors the dwell timer to this so a shaking head does not keep
     * restarting the countdown while it is still on the same button.
     */
    private volatile float[] hoverRect;
    private long lastRectQueryAt = 0L;

    public float[] hoverRect() { return hoverRect; }

    /**
     * Whether the thing under the gaze asked to be pressable by staring whatever
     * the select mode is, with data-dwell="always". The page decides, because
     * the page is what knows which of its buttons is the one you cannot do
     * without - see the show/hide-buttons pair.
     */
    private volatile boolean hoverAlways = false;

    public boolean hoverAlwaysDwell() { return hoverAlways; }

    public WebPanelSource(Context ctx, ViewGroup host, int w, int h) {
        super(w, h);
        this.ctx = ctx;
        this.host = host;
    }

    public void setListener(Listener l) { this.listener = l; }

    /**
     * Makes the panel's background see-through, for a page that is one
     * picture floating in front of the camera view rather than a window.
     * Must be set before the WebView is created, which happens on the first
     * GL frame after the source is attached to a panel.
     */
    public void setTransparent(boolean t) { this.transparent = t; }

    /** Dark in-page error card, used instead of the white system error page. */
    private void showError(String what, String where) {
        // Sized in vw, not px: the CSS viewport of a panel is its texture size
        // divided by the phone's pixel ratio, so a fixed px size is a different
        // fraction of the panel on every phone - and a fixed viewport width is
        // how the rest of the UI ended up showing only its left third.
        String html = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                + "<body style='margin:0;background:#EDEFF3;color:#1B2230;overflow:hidden;"
                + "font-family:system-ui,sans-serif;padding:4vw;font-size:3.4vw'>"
                + "<div style='font-size:5vw;margin-bottom:1.6vw'>Khong mo duoc trang</div>"
                + "<div style='color:#C0561B;margin-bottom:2vw'>" + esc(what) + "</div>"
                + "<div style='font-size:2.8vw;color:#5C6779;word-break:break-all'>"
                + esc(where) + "</div></body></html>";
        if (web != null) web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    public String url() { return currentUrl; }
    public String title() { return currentTitle; }

    /**
     * Whether this window has somewhere to go back TO.
     *
     * WebView.canGoBack() may only be asked on the UI thread, and Back is
     * decided on the GL thread - so the answer is kept here, refreshed on every
     * arrival. See doUpdateVisitedHistory.
     */
    private volatile boolean canGoBack = false;

    public boolean canGoBackNow() { return canGoBack; }

    /** WebView that reports its own repaints so we only re-draw the texture when needed. */
    private class TrackedWebView extends WebView {
        TrackedWebView(Context c) { super(c); }

        @Override public void invalidate() { dirty = true; super.invalidate(); }

        @Override public void invalidate(int l, int t, int r, int b) {
            dirty = true; super.invalidate(l, t, r, b);
        }

        @Override public void postInvalidateOnAnimation() {
            dirty = true; super.postInvalidateOnAnimation();
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void createWebView() {
        web = new TrackedWebView(ctx);
        web.setLayoutParams(new FrameLayout.LayoutParams(width, height));
        web.setBackgroundColor(transparent ? 0x00000000 : PANEL_BG);
        applyDrawMode();
        web.setVerticalScrollBarEnabled(false);
        // No rubber band. Dragging at the top of a page used to translate the
        // whole page with the finger and spring back, which reads exactly as
        // "it drags the screen instead of scrolling the site".
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setHorizontalScrollBarEnabled(false);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(false);
        s.setSupportZoom(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(desktopUa ? UA_DESKTOP : UA_MOBILE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return false;
            }
            @Override public void onPageFinished(WebView v, String u) {
                currentUrl = u == null ? "" : u;
                canGoBack = v.canGoBack();
                dirty = true;
                injectScroller();
                applyPageZoom();             // a new page starts at the same zoom
                if (listener != null) listener.onPageLoaded(WebPanelSource.this, currentUrl, currentTitle);
            }

            /**
             * Every arrival, including the ones onPageFinished never sees: a
             * single-page app that pushes a history entry per click loads no
             * new document, so this is the only callback that fires. It is also
             * where canGoBack is refreshed, because a pushState is exactly the
             * kind of step Back has to be able to undo.
             */
            @Override public void doUpdateVisitedHistory(WebView v, String u, boolean isReload) {
                currentUrl = u == null ? "" : u;
                canGoBack = v.canGoBack();
                if (!isReload && listener != null) {
                    listener.onPageLoaded(WebPanelSource.this, currentUrl, currentTitle);
                }
            }

            /**
             * A failed load leaves the WebView showing the browser's own error
             * page, which is white - and a white panel in a headset looks
             * exactly like a broken app. Replace it with a dark card that says
             * what went wrong.
             */
            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (req != null && !req.isForMainFrame()) return;
                String what = err == null ? "khong tai duoc trang" : String.valueOf(err.getDescription());
                String where = req == null ? currentUrl : req.getUrl().toString();
                showError(what, where);
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) return;   // newer overload ran
                showError(desc == null ? ("loi " + code) : desc, failingUrl);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onReceivedTitle(WebView v, String t) {
                currentTitle = t == null ? "" : t;
                if (listener != null) {
                    listener.onTitleChanged(WebPanelSource.this, currentTitle);
                    // The name of a page the history has already recorded by
                    // address. Sent again so the entry can be given its title.
                    listener.onPageLoaded(WebPanelSource.this, currentUrl, currentTitle);
                }
            }
            @Override public void onProgressChanged(WebView v, int p) { dirty = true; }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreenView != null) {          // one at a time
                    callback.onCustomViewHidden();
                    return;
                }
                fullscreenView = view;
                fullscreenCallback = callback;
                view.setLayoutParams(new FrameLayout.LayoutParams(width, height));
                host.addView(view);
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                view.layout(0, 0, width, height);
                dirty = true;
            }

            @Override
            public void onHideCustomView() {
                View v = fullscreenView;
                fullscreenView = null;
                WebChromeClient.CustomViewCallback cb = fullscreenCallback;
                fullscreenCallback = null;
                if (v != null) host.removeView(v);
                if (cb != null) {
                    try { cb.onCustomViewHidden(); } catch (Throwable ignored) { }
                }
                dirty = true;
            }

            /**
             * A page asking for a second window: target="_blank", window.open,
             * or a popup script. The URL is not in the callback, so it is
             * fished out by handing the request a throwaway WebView and reading
             * the address it tries to load.
             *
             * Whether anything is opened is the shell's call, not this class's -
             * it owns the "block new tabs" switch and the panel it would have to
             * create. See VrShell.openWindow.
             */
            @Override
            public boolean onCreateWindow(WebView v, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                // Grab the target URL by handing the popup a throwaway WebView.
                WebView tmp = new WebView(ctx);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override public boolean shouldOverrideUrlLoading(WebView vv, WebResourceRequest r) {
                        if (listener != null) listener.onNewWindowRequested(r.getUrl().toString());
                        vv.destroy();
                        return true;
                    }
                });
                ((WebView.WebViewTransport) resultMsg.obj).setWebView(tmp);
                resultMsg.sendToTarget();
                return true;
            }
        });

        if (pendingJsObject != null) {
            web.addJavascriptInterface(pendingJsObject, pendingJsName);
        }

        host.addView(web);
        /*
         * Left at 0,0 inside the window - NOT pushed off-screen. Chromium only
         * rasterises the tiles it believes are on screen, so a WebView parked at
         * translationX = -20000 handed back blank tiles for anything that was
         * not already painted: scroll down and you got a black band instead of
         * the rest of the page. The host layer sits underneath the opaque GL
         * surface, so the view is genuinely on screen and genuinely invisible.
         */
        web.setTranslationX(0f);
        web.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        web.layout(0, 0, width, height);

        if (pendingHtml != null) {
            web.loadDataWithBaseURL(pendingUrl, pendingHtml, "text/html", "UTF-8", null);
            pendingHtml = null;
        } else if (pendingUrl != null) {
            web.loadUrl(pendingUrl);
            currentUrl = pendingUrl;
            pendingUrl = null;
        }
    }

    /** Exposed for debugging; may be null until the WebView has been created. */
    public WebView webView() { return web; }

    /**
     * Registers the JS bridge. The WebView is created lazily on the UI thread once
     * the GL surface exists, so the interface is remembered until then.
     */
    @SuppressLint("AddJavascriptInterface")
    public void addJsInterface(final Object obj, final String name) {
        ui.post(() -> {
            pendingJsObject = obj;
            pendingJsName = name;
            if (web != null) web.addJavascriptInterface(obj, name);
        });
    }

    public void runOnUi(Runnable r) { ui.post(r); }

    @Override
    protected void onSurfaceReady(Surface surface, int w, int h) {
        ui.post(() -> {
            if (web == null) createWebView();
            startDrawLoop();
        });
    }

    private void startDrawLoop() {
        if (drawing) return;
        drawing = true;
        frameCallback = new Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (!drawing) return;
                drawOnce();
                Choreographer.getInstance().postFrameCallback(this);
            }
        };
        Choreographer.getInstance().postFrameCallback(frameCallback);
    }

    private void drawOnce() {
        if (web == null || surface == null || !surface.isValid()) return;
        pollPlayingMedia();
        long now = System.currentTimeMillis();
        if (now - lastDrawAt < MIN_DRAW_GAP_MS) return;   // see MIN_DRAW_GAP_MS
        /*
         * A fullscreen view has to be treated as always dirty.
         *
         * dirty comes from TrackedWebView.invalidate() - the WEBVIEW's
         * invalidations. A page that goes fullscreen hands over a DIFFERENT view,
         * and nothing overrides invalidate() on that one, so its repaints were
         * invisible to us: measured on YouTube in fullscreen, the panel fell to
         * the 400 ms fallback and drew 2 frames a second while the video played
         * on happily underneath. Whatever is in there, we cannot know when it
         * changes, so it gets the full rate.
         */
        boolean force = now - lastForcedDraw > 400 || fullscreenView != null;
        if (!dirty && !force) return;
        dirty = false;
        lastForcedDraw = now;
        lastDrawAt = now;
        drawsThisWindow++;
        if (rateWindowAt == 0L) rateWindowAt = now;
        else if (now - rateWindowAt >= 1000) {
            drawsPerSec = (int) (drawsThisWindow * 1000L / (now - rateWindowAt));
            drawsThisWindow = 0;
            rateWindowAt = now;
        }

        Canvas canvas = null;
        try {
            canvas = surface.lockHardwareCanvas();
            if (canvas == null) return;
            if (transparent) {
                canvas.drawColor(0, PorterDuff.Mode.CLEAR);
            } else {
                canvas.drawColor(PANEL_BG);
            }
            if (softwareDraw) {
                drawViaBitmap(canvas);
            } else {
                drawPage(canvas);
                measureViaBitmap();
            }
            if (!drawError.isEmpty()) drawError = "";
        } catch (Throwable t) {
            // A transient lock failure really does just mean skip the frame -
            // but this used to swallow EVERY failure silently, including a draw
            // that never worked at all, which is a bug you cannot see. Keep the
            // last one and say so on the status line, and log it at most once a
            // second so a permanent failure does not flood.
            drawError = t.getClass().getSimpleName();
            long now2 = System.currentTimeMillis();
            if (now2 - lastDrawErrorLogAt > 1000) {
                lastDrawErrorLogAt = now2;
                Log.w(TAG, "panel draw failed", t);
            }
        } finally {
            if (canvas != null) {
                try { surface.unlockCanvasAndPost(canvas); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * Draws the page, supplying the translate a parent ViewGroup would have.
     *
     * THIS IS THE BLANK BAND. When the page scrolls, Chromium scrolls the
     * CONTAINER VIEW to match - getScrollY() tracks the document offset in
     * device pixels, measured on the device climbing to 2161 while the canvas is
     * 800 tall. AwContents.onDraw then offsets its composited frame by that
     * amount, because in a normal view tree ViewGroup.dispatchDraw has already
     * translated the canvas by MINUS the scroll. Nothing does that here: this
     * calls View.draw(Canvas) by hand. So the compensation was one-sided and the
     * content was drawn a page and a half below the bottom of the frame, leaving
     * the page's own background colour across the whole panel. White.
     *
     * Measured, not reasoned: with the offset uncompensated the panel's ink -
     * the share of sampled pixels differing from the frame's modal colour - was
     * 24% at the top of the page and 0% at every scrolled position. Translating
     * by MINUS the scroll brings it back to 16% at the same position;
     * translating by PLUS it leaves it at 0%.
     *
     * A no-op before anything has scrolled, which is exactly why the first
     * screenful always looked correct and why this hid for so long.
     */
    private void drawPage(Canvas c) {
        // A page that went fullscreen handed us a view to show instead of it.
        View fs = fullscreenView;
        if (fs != null) {
            fs.draw(c);
            return;
        }
        int sx = web.getScrollX(), sy = web.getScrollY();
        if (sx == 0 && sy == 0) {
            web.draw(c);
            return;
        }
        c.save();
        c.translate(-sx, -sy);
        web.draw(c);
        c.restore();
    }

    /**
     * Rasterise into a bitmap, then blit. The bitmap is what makes the canvas a
     * software one; see {@link #softwareDraw}.
     */
    private void drawViaBitmap(Canvas out) {
        if (softBitmap == null || softBitmap.getWidth() != width
                || softBitmap.getHeight() != height) {
            releaseSoftBitmap();
            softBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            softCanvas = new Canvas(softBitmap);
        }
        // The bitmap is reused, so it has to be cleared: a transparent panel
        // would otherwise accumulate every frame it has ever drawn.
        softCanvas.drawColor(transparent ? 0 : PANEL_BG, PorterDuff.Mode.SRC);
        /*
         * Undo the container's own scroll offset.
         *
         * When the page scrolls, Chromium also scrolls the CONTAINER VIEW to
         * match - web.getScrollY() tracks the document offset in device pixels,
         * and it was measured on the device climbing to 2881 while the canvas is
         * 800 tall. AwContents.onDraw offsets its composited frame by that
         * amount, on the assumption that a parent ViewGroup's dispatchDraw has
         * already translated the canvas the other way. Nobody has: this calls
         * View.draw(Canvas) by hand, so the compensation is one-sided and the
         * content is drawn thousands of pixels above the top of the bitmap.
         * What is left is the page's own background colour, full frame - which
         * is the white band, and why measuring "not the fill colour" called it
         * healthy.
         *
         * A no-op before anything has scrolled, which is exactly why the first
         * screenful always looked right.
         */
        drawPage(softCanvas);
        out.drawBitmap(softBitmap, 0f, 0f, null);
        measureCoverage();
    }

    /**
     * Sparse sample of the bitmap; see {@link #coverage}. Cheap, 5 times a second.
     *
     * It measures INK, not "not the fill colour". The first version asked the
     * latter and read 100% on a panel that was blank, because a page's own white
     * background is not the fill colour either - so it certified as healthy
     * exactly the failure it was built to catch. Ink is the share of samples
     * that differ from the most common colour in the frame, which is near zero
     * for any flat expanse whatever colour it happens to be.
     */
    private void measureCoverage() {
        long now = System.currentTimeMillis();
        if (now - lastCoverageAt < 200) return;
        lastCoverageAt = now;
        final int N = 24;
        int[] px = new int[N * N];
        int n = 0;
        for (int j = 0; j < N; j++) {
            int y = (int) ((j + 0.5f) / N * height);
            if (y >= height) y = height - 1;
            for (int i = 0; i < N; i++) {
                int x = (int) ((i + 0.5f) / N * width);
                if (x >= width) x = width - 1;
                px[n++] = softBitmap.getPixel(x, y);
            }
        }
        // Modal colour by a plain scan: n is 576, so this is nothing.
        int modal = px[0], modalCount = 0;
        for (int i = 0; i < n; i++) {
            int c = 0;
            for (int k = 0; k < n; k++) if (px[k] == px[i]) c++;
            if (c > modalCount) { modalCount = c; modal = px[i]; }
            if (modalCount > n / 2) break;              // cannot be beaten
        }
        int ink = 0;
        for (int i = 0; i < n; i++) if (px[i] != modal) ink++;
        coverage = ink / (float) n;
    }

    /**
     * Rasterise into the scratch bitmap for the ink probe only; nothing is shown.
     *
     * ONLY WHILE SOMEBODY IS LOOKING AT THE NUMBER. This ran unconditionally
     * five times a second, which is a full software rasterisation of the page on
     * the path that actually ships - free on a static page and very much not
     * free on one playing video, which is where "it lags a bit watching films"
     * came from. A diagnostic that costs frames when nothing is reading it is a
     * bug, so drawInfo() arms it and it disarms itself two seconds later.
     */
    private void measureViaBitmap() {
        long now = System.currentTimeMillis();
        if (now - inkWantedUntil > 0) return;         // nobody asked
        if (now - lastCoverageAt < 200) return;
        if (softBitmap == null || softBitmap.getWidth() != width
                || softBitmap.getHeight() != height) {
            releaseSoftBitmap();
            softBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            softCanvas = new Canvas(softBitmap);
        }
        softCanvas.drawColor(transparent ? 0 : PANEL_BG, PorterDuff.Mode.SRC);
        drawPage(softCanvas);
        measureCoverage();
    }

    private void releaseSoftBitmap() {
        softCanvas = null;
        if (softBitmap != null) { softBitmap.recycle(); softBitmap = null; }
    }

    public void invalidateContent() { dirty = true; }

    /**
     * Software or hardware rasterisation for this panel. See {@link #softwareDraw}.
     * Takes effect on the next frame; the page is not reloaded.
     */
    /** Manual override: pins the path and stops {@link #autoDraw} choosing. */
    public void setSoftwareDraw(final boolean on) {
        ui.post(() -> {
            autoDraw = false;
            if (softwareDraw == on) return;
            softwareDraw = on;
            if (!on) releaseSoftBitmap();          // 4 MB per panel, do not sit on it
            dirty = true;
        });
    }

    public boolean softwareDraw() { return softwareDraw; }

    /**
     * Asks the page whether anything is playing, once a second, and moves to the
     * path that suits the answer. Runs on the UI thread from the draw loop.
     */
    private void pollPlayingMedia() {
        if (!autoDraw || web == null) return;
        if (fullscreenView != null) {          // fullscreen video is video
            if (softwareDraw) { softwareDraw = false; releaseSoftBitmap(); dirty = true; }
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastMediaPollAt < 1000) return;
        lastMediaPollAt = now;
        web.evaluateJavascript(
                "(function(){try{var m=document.querySelectorAll('video,audio');"
              + "for(var i=0;i<m.length;i++){var e=m[i];"
              // Not merely present: PLAYING. A paused player is a still image
              // and the software path draws that perfectly well.
              + "if(!e.paused&&!e.ended&&e.readyState>2)return 'y';}"
              + "return 'n';}catch(e){return 'n';}})()",
                value -> {
                    boolean playing = value != null && value.contains("y");
                    if (!autoDraw) return;
                    if (softwareDraw == !playing) return;
                    softwareDraw = !playing;
                    if (!softwareDraw) releaseSoftBitmap();
                    dirty = true;
                });
    }

    /**
     * Never a layer. A cached hardware layer on top of a captured draw was tried
     * and was worse still - it froze the scrolled region entirely - and a
     * software LAYER does not reach a hand-called View.draw at all, which is why
     * the software path is a real bitmap instead. See {@link #softwareDraw}.
     */
    private void applyDrawMode() {
        if (web == null) return;
        web.setLayerType(View.LAYER_TYPE_NONE, null);
    }

    /**
     * What the capture is actually doing, for the status line. Every one of
     * these was a guess at some point in this bug; none of them has to be
     * guessed at again.
     */
    public String drawInfo() {
        // Asking for the number is what pays for it.
        inkWantedUntil = System.currentTimeMillis() + 2000;
        WebView w = web;
        if (w == null) return "no webview";
        Rect vis = new Rect();
        boolean any = w.getGlobalVisibleRect(vis);
        StringBuilder sb = new StringBuilder();
        sb.append(softwareDraw ? "sw-bmp" : "hw").append(autoDraw ? "-auto" : "-pinned");
        sb.append(' ').append(w.getWidth()).append('x').append(w.getHeight());
        sb.append(" vis=");
        if (any) sb.append(vis.width()).append('x').append(vis.height());
        else sb.append("none");
        // If this is not 0 the container is scrolled as well as the document,
        // and View.draw's own translate has to be compensated by Chromium.
        sb.append(" ").append(drawsPerSec).append("fps");
        sb.append(" viewY=").append(w.getScrollY());
        float cov = coverage;
        if (cov >= 0f) sb.append(" ink=").append(Math.round(cov * 100f)).append('%');
        else sb.append(" ink=?");
        sb.append(w.isAttachedToWindow() ? " att" : " DETACHED");
        if (w.getWindowVisibility() != View.VISIBLE) sb.append(" winhidden");
        if (!drawError.isEmpty()) sb.append(" ERR:").append(drawError);
        return sb.toString();
    }

    // ---- navigation ------------------------------------------------------

    public void loadUrl(final String u) {
        currentUrl = u;
        ui.post(() -> {
            if (web == null) { pendingUrl = u; return; }
            web.loadUrl(u);
            dirty = true;
        });
    }

    public void loadHtml(final String baseUrl, final String html) {
        ui.post(() -> {
            if (web == null) { pendingUrl = baseUrl; pendingHtml = html; return; }
            web.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null);
            dirty = true;
        });
    }

    public void goBack()    { ui.post(() -> { if (web != null && web.canGoBack()) { web.goBack(); dirty = true; } }); }

    /** Back if this page has been somewhere, otherwise to {@code fallbackUrl}. */
    public void goBackOr(final String fallbackUrl) {
        ui.post(() -> {
            if (web == null) return;
            if (web.canGoBack()) web.goBack();
            else if (fallbackUrl != null) loadUrl(fallbackUrl);
            dirty = true;
        });
    }

    public void goForward() { ui.post(() -> { if (web != null && web.canGoForward()) { web.goForward(); dirty = true; } }); }
    public void reload()    { ui.post(() -> { if (web != null) { web.reload(); dirty = true; } }); }

    public void js(final String code) {
        ui.post(() -> { if (web != null) { web.evaluateJavascript(code, null); dirty = true; } });
    }

    /** Desktop or mobile site, for this panel. Reloads, because the site decides. */
    public void setDesktopUa(final boolean on) {
        ui.post(() -> {
            desktopUa = on;
            if (web == null) return;
            web.getSettings().setUserAgentString(on ? UA_DESKTOP : UA_MOBILE);
            web.reload();
            dirty = true;
        });
    }

    public boolean desktopUa() { return desktopUa; }

    /**
     * Page zoom, as a percentage. Done with CSS zoom on the root element rather
     * than the WebView's own scale: the WebView's scale fights the wide-viewport
     * fit that makes a desktop page fit the panel at all, while CSS zoom just
     * re-lays the page out bigger, which is what "phong to trang" means.
     */
    public void setPageZoom(final int percent) {
        final int z = Math.max(50, Math.min(250, percent));
        ui.post(() -> {
            pageZoom = z;
            applyPageZoom();
        });
    }

    public int pageZoom() { return pageZoom; }

    private void applyPageZoom() {
        if (web == null) return;
        // Only when it CHANGES. CSS zoom on the root element affects layout, and
        // Blink drops the document scroll offset when the root re-lays out - so
        // an unconditional write is a free jump back to the top of the page.
        // onPageFinished fires more than once on a site with iframes or a
        // redirect, which is exactly the wrong moment for that.
        final String want = pageZoom == 100 ? "" : String.valueOf(pageZoom / 100f);
        web.evaluateJavascript(
                "(function(){try{var d=document.documentElement;"
              + "if(d.style.zoom!=='" + want + "')d.style.zoom='" + want + "';}catch(e){}})()",
                null);
        dirty = true;
    }


    // ---- interaction -----------------------------------------------------

    @Override
    public void onGaze(final float u, final float v, final int action) {
        final float px = u * width, py = v * height;
        ui.post(() -> {
            if (web == null) return;
            long t = android.os.SystemClock.uptimeMillis();
            if (action == GAZE_CLICK) {
                MotionEvent down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, px, py, 0);
                web.dispatchTouchEvent(down);
                down.recycle();
                ui.postDelayed(() -> {
                    long t2 = android.os.SystemClock.uptimeMillis();
                    MotionEvent up = MotionEvent.obtain(t2, t2, MotionEvent.ACTION_UP, px, py, 0);
                    web.dispatchTouchEvent(up);
                    up.recycle();
                    dirty = true;
                }, 60);
            } else {
                MotionEvent hover = MotionEvent.obtain(t, t, MotionEvent.ACTION_HOVER_MOVE, px, py, 0);
                hover.setSource(android.view.InputDevice.SOURCE_CLASS_POINTER);
                web.dispatchGenericMotionEvent(hover);
                hover.recycle();
                long now = System.currentTimeMillis();
                if (now - lastRectQueryAt > 120) {
                    lastRectQueryAt = now;
                    queryHoverRect(u, v);
                }
            }
            dirty = true;
        });
    }

    /* ---- scrolling ---------------------------------------------------------
       Scrolling moves the thing on the page that can actually scroll - which on
       a web app is usually an inner container, not the document - and it is done
       by setting that element's scrollTop, in fractions of its own height.

       This replaces replaying the drag as touch events. Touch events went to
       whatever was under the finger and, at the top of a page or on a page that
       does not scroll at all, Chromium answered with an overscroll: the whole
       page slid with the finger and sprang back. That is the "it drags the
       display frame instead of scrolling the app" behaviour.

       The helper below is injected into every page and remembers which element
       the current gesture belongs to, so a stroke that starts inside a scrolling
       list keeps scrolling that list. */

    private void injectScroller() {
        if (web == null) return;
        web.evaluateJavascript(SCROLLER_JS, null);
    }

    /** Runs {@code code} with the helper guaranteed to exist. */
    private void withScroller(final String code) {
        ui.post(() -> {
            if (web == null) return;
            web.evaluateJavascript(SCROLLER_JS + ";try{" + code + "}catch(e){}", null);
            dirty = true;
        });
    }

    /**
     * What a swipe at (u,v) would scroll, as text. Asked for once a second and
     * shown on the control board: "it will not scroll" is a much shorter
     * conversation when the app can say which element it is moving and how far
     * that element can go.
     */
    private volatile String scrollTargetInfo = "";

    public String scrollTargetInfo() { return scrollTargetInfo; }

    public void pollScrollTarget(final float u, final float v) {
        ui.post(() -> {
            if (web == null) return;
            web.evaluateJavascript(SCROLLER_JS + ";(function(){try{return window.__vrs.probe("
                    + u + "*innerWidth," + v + "*innerHeight);}catch(e){return '';}})()",
                    value -> {
                        String t = value == null ? "" : value.trim();
                        if (t.length() > 1 && t.charAt(0) == '"') t = t.substring(1, t.length() - 1);
                        scrollTargetInfo = "null".equals(t) ? "" : t.replace("\u0027", "'");
                    });
        });
    }

    /** Picks the scroller under (u,v) for the gesture that starts now. */
    public void scrollBegin(final float u, final float v) {
        ui.post(() -> { coasting = false; coastVel = 0f; });
        withScroller("window.__vrs.begin(" + u + "*innerWidth," + v + "*innerHeight)");
    }

    /** Moves it by a fraction of its own visible height / width. */
    public void scrollBy(final float fx, final float fy) {
        withScroller("window.__vrs.by(" + fx + "," + fy + ")");
    }

    /* ---- coasting -----------------------------------------------------------
       Driven from here, not from requestAnimationFrame inside the page. A page
       being captured with draw() is not guaranteed to be handed animation
       frames, and a coast that silently never runs is worse than no coast: the
       gesture just stops dead. A handler tick always runs. */

    private float coastVel = 0f;                 // screens per second
    private boolean coasting = false;

    private final Runnable coastStep = new Runnable() {
        @Override public void run() {
            if (web == null || !coasting) { coasting = false; return; }
            coastVel *= 0.90f;
            if (Math.abs(coastVel) < 0.06f) { coasting = false; return; }
            scrollByNow(0f, coastVel * 0.016f);
            ui.postDelayed(this, 16L);
        }
    };

    /** Lets it coast to a stop, {@code fy} being the speed at release. */
    public void scrollCoast(final float fy) {
        ui.post(() -> {
            coastVel = fy;
            if (!coasting) {
                coasting = true;
                ui.postDelayed(coastStep, 16L);
            }
        });
    }

    /** Already on the UI thread: no post, so a tick lands on the tick. */
    private void scrollByNow(float fx, float fy) {
        if (web == null) return;
        web.evaluateJavascript(SCROLLER_JS + ";try{window.__vrs.by(" + fx + "," + fy
                + ")}catch(e){}", null);
        dirty = true;
    }

    /** One smooth swipe-sized scroll, centred on (u,v). Used by the gaze pads. */
    public void scrollPage(final float u, final float v, final float fraction) {
        withScroller("window.__vrs.page(" + u + "*innerWidth," + v + "*innerHeight,"
                + fraction + ")");
    }

    public void scrollStop() {
        ui.post(() -> { coasting = false; coastVel = 0f; });
        withScroller("window.__vrs.stop()");
    }

    /*
     * The scroller injected into every page.
     *
     * Two things it does that the version before it did not:
     *
     *  - it keeps the whole CHAIN of scrollable ancestors under the point, and
     *    when one reaches its end the rest of the movement is spent on the next
     *    one up. Picking a single element and stopping when that element was
     *    finished is what "cuon xuong thi kich trang" was: the inner list ended,
     *    and the page behind it never moved. Measured on a page with an inner
     *    scroller inside a long one: the inner takes its 300 px and the outer
     *    carries on from there.
     *
     *  - it animates on setTimeout, never requestAnimationFrame, and never
     *    scrollBy({behavior:'smooth'}) either. Both of those are driven by the
     *    compositor, and this WebView is drawn by the app calling View.draw()
     *    into a texture, so it can be told it is not compositing - in which case
     *    they do nothing at all. Verified in exactly that state: the rAF version
     *    scrolled zero pixels, the timer version scrolled correctly.
     */
    private static final String SCROLLER_JS =
            "(function(){ "
          + "if (window.__vrs) return; "
          // Anchor scrolling and scroll-behavior:smooth are the enemy here, not a nicety.
          // Two reasons, both measured against the code this replaces:
          //
          //  - a page with html{scroll-behavior:smooth} ANIMATES an assignment to
          //    scrollTop, so reading scrollTop straight back returns the value from
          //    before the animation. spend() below reads it to work out how much of the
          //    stroke the element absorbed, so it concluded "absorbed nothing", handed
          //    the whole stroke to the next element in the chain, and scrolled that one
          //    too. One flick moved three different things, and the page appeared to
          //    fight back and snap to the top.
          //  - every 16 ms coast tick started a fresh animation that cancelled the last
          //    one, which is the visible jitter.
          //
          // So: instant behaviour per call, and a stylesheet as belt and braces for the
          // scrolling the page starts by itself.
          + "try { "
          + "var st = document.createElement('style'); "
          + "st.textContent = 'html,body,*{scroll-behavior:auto !important}'; "
          + "(document.head || document.documentElement).appendChild(st); "
          + "} catch (err) { } "
          // Which elements a stroke here should move, IN ORDER.
          //
          // Ranked by HOW MUCH ROOM THEY HAVE LEFT, not by how deeply nested they are.
          // Nesting was the wrong axis both ways round. Innermost-first let a 90 px
          // banner under the gaze eat a full-panel stroke. Outermost-first was worse on
          // a real site: plenty of pages leave the root element a hundred-odd pixels of
          // slack (a min-height trick, a margin) while the content that actually scrolls
          // lives in a container inside it, so a slow stroke went entirely into that
          // slack and nothing happened, and a fast one spilled the remainder into the
          // container - which is "scroll fast and you see a bit of the page, then it
          // goes mad".
          //
          // Room is the thing that says which element the content is in. An element with
          // less than a third of a screen to give is a wrapper, a sticky bar or a chip
          // row: it may have the leftovers, never first refusal.
          + "function chain(x, y) { "
          + "var vh = window.innerHeight || 1; "
          + "var MIN = vh * 0.35; "
          + "var prime = [], small = [], seen = []; "
          + "function room(e) { return (e.scrollHeight - e.clientHeight); } "
          + "var docScroller = document.scrollingElement; "
          + "function consider(e) { "
          + "if (!e || e.nodeType !== 1) return; "
          + "for (var k = 0; k < seen.length; k++) { if (seen[k] === e) return; } "
          + "var down = room(e), across = (e.scrollWidth - e.clientWidth); "
          + "if (down <= 24 && across <= 24) return; "
          + "var oy = '', ox = ''; "
          + "try { var cs = getComputedStyle(e); oy = cs.overflowY; ox = cs.overflowX; } catch (err) { } "
          + "var declared = (oy === 'auto' || oy === 'scroll' || oy === 'overlay' "
          + "|| ox === 'auto' || ox === 'scroll' || ox === 'overlay'); "
          // ONE element scrolls the document, and the browser will name it:
          // documentElement in standards mode, body in quirks. Taking both on trust
          // because of what they are called put a second copy of the same scroller in
          // the chain - and the wrong copy first, because both report the same room
          // while only one of them responds to being written to. The other silently
          // swallowed the whole stroke.
          + "if (!declared && e !== docScroller) return; "
          + "seen.push(e); "
          // Prime needs BOTH: enough room to be worth a full stroke, and enough
          // height to be what a full stroke meant. A 90 px banner with 400 px of
          // room passes the first test and fails the second, which is right - it is
          // a carousel, not the page.
          + "if (down >= MIN && e.clientHeight >= vh * 0.5) prime.push(e); "
          + "else small.push(e); "
          + "} "
          + "var e = null; "
          + "try { e = document.elementFromPoint(x, y); } catch (err) { e = null; } "
          // Only ancestors of the point, so a stroke in the article can never grab a
          // sidebar that happens to have more to scroll.
          + "while (e && e.nodeType === 1) { consider(e); e = e.parentElement; } "
          // The document itself, last, in case the point landed on nothing.
          + "consider(document.scrollingElement); "
          + "consider(document.documentElement); "
          + "consider(document.body); "
          // Innermost first WITHIN each tier - the thing being pointed at, which is
          // what makes a real inner scroller (a map, a chat log, a docs sidebar)
          // usable. Ranking the tier by room instead was measured on the device and
          // was wrong: a tall page containing a tall inner scroller sent a stroke
          // aimed at the scroller into the page behind it.
          //
          // The TIERS do the work that ordering used to be asked to do. That is the
          // whole fix: an ancestor only gets first refusal if it has real room AND is
          // tall enough to be what a full-panel stroke meant, so the wrapper with a
          // hundred-odd pixels of slack - the thing that ate every slow stroke and
          // let only fast ones through - is now leftovers-only.
          + "return prime.concat(small); "
          + "} "
          + "var S = { "
          + "c: [], timer: 0, "
          // Instant, and it returns where the element ACTUALLY ended up, which is what
          // makes the leftover arithmetic in spend() mean anything.
          + "put: function (el, top) { "
          + "try { "
          + "if (el.scrollTo) el.scrollTo({ top: top, left: el.scrollLeft, behavior: 'instant' }); "
          + "else el.scrollTop = top; "
          + "} catch (err) { "
          + "try { el.scrollTop = top; } catch (err2) { } "
          + "} "
          + "return el.scrollTop; "
          + "}, "
          + "spend: function (px) { "
          + "var left = px; "
          + "for (var i = 0; i < this.c.length && Math.abs(left) > 0.5; i++) { "
          + "var el = this.c[i]; "
          + "var before = el.scrollTop; "
          + "var after = this.put(el, before + left); "
          + "left -= (after - before); "
          + "} "
          + "return px - left; "
          + "}, "
          + "begin: function (x, y) { "
          + "if (this.timer) { clearTimeout(this.timer); this.timer = 0; } "
          + "this.c = chain(x, y); "
          + "return this.c.length > 0; "
          + "}, "
          + "by: function (fx, fy) { "
          + "if (!this.c.length) this.c = chain(innerWidth / 2, innerHeight / 2); "
          + "this.spend(fy * (window.innerHeight || 1)); "
          // Sideways only when the stroke was mainly sideways, and only on something
          // that genuinely scrolls sideways. Otherwise a vertical swipe with a little
          // wobble drags the row of chips across the top of a mobile site.
          + "if (Math.abs(fx) > Math.abs(fy) && Math.abs(fx) > 0.01) { "
          + "for (var k = 0; k < this.c.length; k++) { "
          + "var t = this.c[k]; "
          + "if ((t.scrollWidth - t.clientWidth) > 24) { "
          + "try { "
          + "if (t.scrollTo) t.scrollTo({ top: t.scrollTop, left: t.scrollLeft + fx * (t.clientWidth || 1), behavior: 'instant' }); "
          + "else t.scrollLeft += fx * (t.clientWidth || 1); "
          + "} catch (err) { } "
          + "break; "
          + "} "
          + "} "
          + "} "
          + "}, "
          + "page: function (x, y, f) { "
          + "this.begin(x, y); "
          + "var self = this, total = f * (window.innerHeight || 1), done = 0; "
          + "var t0 = Date.now(), ms = 300; "
          // setTimeout, never requestAnimationFrame and never behavior:'smooth'.
          // Both of those are driven by the compositor, and this WebView is drawn by
          // the app calling View.draw() into a texture, so it can be told it is not
          // compositing - in which case they do nothing at all. Verified in exactly
          // that state: the rAF version scrolled zero pixels.
          + "var step = function () { "
          + "var t = Math.min(1, (Date.now() - t0) / ms); "
          + "var e = 1 - (1 - t) * (1 - t); "
          + "var want = total * e; "
          + "self.spend(want - done); "
          + "done = want; "
          + "if (t < 1) self.timer = setTimeout(step, 16); else self.timer = 0; "
          + "}; "
          + "step(); "
          + "}, "
          + "stop: function () { if (this.timer) { clearTimeout(this.timer); this.timer = 0; } }, "
          // Read out on the status line, so "it will not scroll" stops being a
          // guessing game. Room first, because room is what decides the order.
          + "probe: function (x, y) { "
          + "var c = chain(x, y), out = []; "
          + "var vh = window.innerHeight || 1; "
          + "for (var i = 0; i < c.length && i < 4; i++) { "
          + "var e = c[i]; "
          + "var r = (e.scrollHeight - e.clientHeight); "
          + "out.push((e.tagName || '?') + (e.id ? '#' + e.id : '') "
          + "+ ((r >= vh * 0.35 && e.clientHeight >= vh * 0.5) ? '' : '~') "
          + "+ ' ' + Math.round(e.scrollTop) + '/' + r); "
          + "} "
          // The viewport as the PAGE sees it. A number nothing like the panel's own
          // size means the page is laid out wide and scaled down, which moves where
          // elementFromPoint lands.
          + "out.push('vp ' + Math.round(window.innerWidth || 0) + 'x' + Math.round(vh)); "
          + "return out.join(', '); "
          + "}, "
          + "coast: function () { } "
          + "}; "
          + "window.__vrs = S; "
          + "})() ";

    /**
     * Scrolling is done in the page, not on the View. WebView.scrollBy moves the
     * same compositor offset the script below moves, so doing both scrolled
     * twice as far as asked and regularly overshot the end of the document -
     * which renders as a black band under the content.
     *
     * The offset is also clamped to the document here. scrollBy() happily walks
     * past the last line, and a panel parked below the end of a page shows an
     * empty rectangle: "scrolling down makes the content disappear".
     */
    @Override
    public void onScroll(final float dx, final float dy) {
        // Through the same helper as everything else. This used to be a second,
        // separate scroller that picked document.activeElement - whatever the
        // page happened to have focused, which on a real site is a search box or
        // a link, not the content - and wrote scrollTop raw. Two scrollers that
        // disagree about what a scroll is means the same gesture does different
        // things depending on which route it took.
        withScroller("window.__vrs.begin(innerWidth*0.5, innerHeight*0.5);"
                + "window.__vrs.by(" + (dx / 400f) + "," + (dy / 400f) + ")");
    }

    /**
     * Asks the page which clickable element sits under (u, v) and remembers its
     * box. Normalised inside the page against innerWidth/innerHeight, so the
     * answer needs no knowledge of the WebView's pixel size or page zoom.
     */
    private void queryHoverRect(float u, float v) {
        if (web == null) return;
        String js = "(function(){try{"
                + "var vw=window.innerWidth,vh=window.innerHeight;"
                + "if(!vw||!vh)return '';"
                + "var e=document.elementFromPoint(" + u + "*vw," + v + "*vh);"
                + "if(!e||!e.closest)return '';"
                + "var t=e.closest('button,a,input,textarea,select,label,"
                + "[role=button],.tile,.key,.opt,.item');"
                + "if(!t)return '';"
                + "var r=t.getBoundingClientRect();"
                + "if(r.width<=0||r.height<=0)return '';"
                + "var al=t.getAttribute&&t.getAttribute('data-dwell')==='always'?1:0;"
                + "return (r.left/vw)+','+(r.top/vh)+','+(r.right/vw)+','+(r.bottom/vh)"
                + "+','+al;"
                + "}catch(err){return '';}})()";
        try {
            web.evaluateJavascript(js, value -> {
                float[] r = parseRect(value);
                hoverRect = r;
                hoverAlways = r != null && r.length > 4 && r[4] > 0.5f;
            });
        } catch (Throwable ignored) { }
    }

    /** evaluateJavascript hands back a JSON string, so "\"a,b,c,d\"" or "null". */
    private static float[] parseRect(String json) {
        if (json == null) return null;
        String s = json.trim();
        if (s.length() < 2 || "null".equals(s)) return null;
        if (s.charAt(0) == '"') s = s.substring(1, s.length() - 1);
        String[] parts = s.split(",");
        if (parts.length < 4) return null;
        try {
            float[] r = new float[parts.length];
            for (int i = 0; i < parts.length; i++) r[i] = Float.parseFloat(parts[i]);
            return r;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public void stopIo() {
        drawing = false;
        ui.post(() -> {
            if (frameCallback != null) Choreographer.getInstance().removeFrameCallback(frameCallback);
            releaseSoftBitmap();                 // a closed panel must not sit on 4 MB
            dropFullscreen();
            if (web != null) {
                host.removeView(web);
                web.loadUrl("about:blank");
                web.destroy();
                web = null;
            }
        });
    }

    /** Caller must be on the UI thread. */
    private void dropFullscreen() {
        View v = fullscreenView;
        fullscreenView = null;
        WebChromeClient.CustomViewCallback cb = fullscreenCallback;
        fullscreenCallback = null;
        if (v != null) host.removeView(v);
        if (cb != null) {
            try { cb.onCustomViewHidden(); } catch (Throwable ignored) { }
        }
    }

    @Override
    public void release() {
        drawing = false;
        ui.post(() -> {
            if (frameCallback != null) Choreographer.getInstance().removeFrameCallback(frameCallback);
            releaseSoftBitmap();                 // a closed panel must not sit on 4 MB
            dropFullscreen();
            if (web != null) {
                host.removeView(web);
                web.loadUrl("about:blank");
                web.destroy();
                web = null;
            }
        });
        super.release();
    }
}
