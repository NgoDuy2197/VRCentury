package com.dsoft.vrcentury.gl;

import android.content.Context;
import android.media.Image;
import android.util.Log;

import com.google.mediapipe.framework.image.ByteBufferImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * Hands, from MediaPipe's hand landmarker: 21 joints per hand, up to two hands.
 *
 * What this replaces, and why. The old tracker looked for skin colour, grew
 * blobs out of it and read gestures off the blob's fill ratio. Every failure it
 * had came from the same place - it was guessing. A face is skin coloured. So is
 * a wooden door. "The hand closed" was "the blob got smaller", which is equally
 * what a hand leaving the frame looks like, so presses fired at nothing; it
 * needed a four-second calibration ritual and two override buttons for image
 * orientation, and it still came out as a lump with no fingers below 640x480.
 *
 * A landmarker measures instead. A fist is four curled fingers, a pinch is two
 * fingertips touching, and both are geometry - no thresholds on colour, no
 * lighting dependency, no calibration. It costs an 8 MB model in assets and one
 * dependency; see app/build.gradle.
 *
 * The class deliberately keeps the old public surface, {@link HandShape}
 * included, so the ball game and the renderer did not have to change: the shape
 * is now the SKELETON rasterised into the same grid, which is why the drawn hand
 * has fingers on it.
 */
public class HandTracker implements com.dsoft.vrcentury.source.CameraSource.Analyzer {

    private static final String TAG = "HandTracker";

    public interface Listener {
        /**
         * A pinch: thumb and index tip together. This used to be a fist, which
         * collided with the ball game's grab - one gesture meaning both "press
         * this" and "pick that up". A pinch and a fist are different shapes and
         * a landmarker can tell them apart, so now they mean different things.
         */
        void onGrabClick();

        /** Two hands moved: ratio = current distance / distance at gesture start. */
        void onZoom(float ratio);
    }

    /**
     * One frame's worth of hand, as an immutable snapshot: the GL thread draws
     * this while the camera thread is already building the next one. The mask is
     * cropped to the hand's bounding box, because a full grid is mostly empty
     * and this is copied every frame.
     */
    public static final class HandShape {
        /** Full grid size, in cells. */
        public final int gw, gh;
        /** Crop offset and size, in cells. */
        public final int x0, y0, w, h;
        /** w*h, 1 = part of the hand. */
        public final byte[] cells;
        /** How many cells are set. */
        public final int count;
        /** Centroid, in oriented frame uv (0..1). */
        public final float cx, cy;
        /** Share of the whole frame the hand covers. */
        public final float fill;
        /** One cell's size in oriented uv - the axes swap on a quarter turn. */
        public final float cellW, cellH;
        public final boolean closed;

        private final float cos, sin;
        private final boolean mirror;

        HandShape(int gw, int gh, int x0, int y0, int w, int h, byte[] cells, int count,
                  float rawCx, float rawCy, float fill, boolean closed,
                  int rotDeg, boolean mirror) {
            this.gw = gw; this.gh = gh;
            this.x0 = x0; this.y0 = y0; this.w = w; this.h = h;
            this.cells = cells; this.count = count;
            this.fill = fill; this.closed = closed;
            this.mirror = mirror;
            double a = Math.toRadians(rotDeg);
            this.cos = (float) Math.cos(a);
            this.sin = (float) Math.sin(a);
            boolean quarter = ((rotDeg / 90) & 1) == 1;
            this.cellW = quarter ? 1f / gh : 1f / gw;
            this.cellH = quarter ? 1f / gw : 1f / gh;
            float[] c = new float[2];
            map(rawCx, rawCy, c);
            this.cx = c[0];
            this.cy = c[1];
        }

        public boolean at(int ix, int iy) {
            return ix >= 0 && iy >= 0 && ix < w && iy < h && cells[iy * w + ix] != 0;
        }

        /** Centre of cell (ix, iy) in oriented frame uv. */
        public void uv(int ix, int iy, float[] out) {
            map((x0 + ix + 0.5f) / gw, (y0 + iy + 0.5f) / gh, out);
        }

        /** Sensor uv -> the uv the same point has on screen. */
        private void map(float u, float v, float[] out) {
            if (mirror) u = 1f - u;
            float a = u - 0.5f, b = v - 0.5f;
            out[0] = 0.5f + a * cos - b * sin;
            out[1] = 0.5f + a * sin + b * cos;
        }
    }

    /* ---- landmark indices, from the MediaPipe hand topology ---------------- */
    private static final int WRIST = 0;
    private static final int THUMB_TIP = 4;
    private static final int INDEX_MCP = 5, INDEX_PIP = 6, INDEX_TIP = 8;
    private static final int MIDDLE_MCP = 9, MIDDLE_PIP = 10, MIDDLE_TIP = 12;
    private static final int RING_MCP = 13, RING_PIP = 14, RING_TIP = 16;
    private static final int PINKY_MCP = 17, PINKY_PIP = 18, PINKY_TIP = 20;

    /** The bones, as index pairs. Used to rasterise the shape. */
    private static final int[] BONES = {
            0, 1, 1, 2, 2, 3, 3, 4,            // thumb
            0, 5, 5, 6, 6, 7, 7, 8,            // index
            9, 10, 10, 11, 11, 12,             // middle
            13, 14, 14, 15, 15, 16,            // ring
            0, 17, 17, 18, 18, 19, 19, 20,     // pinky
            5, 9, 9, 13, 13, 17                // knuckles
    };

    /**
     * Grid the skeleton is rasterised into. Unchanged from the blob version so
     * the ball game's contact test and the renderer's mesh keep their tuning.
     */
    private static final int GW = 120, GH = 90;

    /** A pinch, as a fraction of the hand's own span. Scale-free, so distance from the lens does not matter. */
    private static final float PINCH_ON = 0.32f, PINCH_OFF = 0.45f;
    private static final long CLICK_COOLDOWN_MS = 900;
    /**
     * A finger counts as curled when its tip is closer to its own knuckle than
     * this, as a fraction of the hand's span. Extended, a finger's tip sits
     * about a span from its knuckle; folded, about a third of one.
     *
     * The first version asked instead whether the tip was nearer the WRIST than
     * the middle joint was, which is true of a fist and, on paper, false of an
     * open hand. On the device it was false of almost nothing: the landmarks are
     * projected to 2D, so a hand tilted towards the lens is foreshortened and
     * every finger reads as folded. Measured, it called an open hand a fist most
     * of the time. Tip-to-knuckle against the span survives foreshortening,
     * because the span is measured across the palm and shrinks with it.
     */
    private static final float CURL_ON = 0.62f, CURL_OFF = 0.78f;
    /** ALL four, not three. A pinch folds the other three fingers on its own. */
    private static final int FIST_FINGERS = 4;

    /**
     * Minimum gap between detections. Hands do not need thirty a second: at 15
     * the gesture still feels immediate, and it is half the work. Measured on
     * the device, the tracker cost about 125% of one core before this and the
     * switch to VIDEO mode below.
     */
    private static final long MIN_FRAME_GAP_MS = 66;

    private final Context ctx;
    private final Listener listener;

    /** Inference thread. Created on first use, stopped by release(). */
    private android.os.HandlerThread thread;
    private android.os.Handler handler;
    private volatile boolean busy = false;

    private synchronized android.os.Handler worker() {
        if (handler == null) {
            thread = new android.os.HandlerThread("hand-detect",
                    android.os.Process.THREAD_PRIORITY_DEFAULT);
            thread.start();
            handler = new android.os.Handler(thread.getLooper());
        }
        return handler;
    }

    private volatile HandLandmarker landmarker;
    private volatile boolean initFailed = false;

    /** Reused RGB scratch for the conversion; the frame size never changes mid-session. */
    private ByteBuffer rgb;
    private byte[] rgbRow;
    private int rgbW = 0, rgbH = 0;

    private volatile int handCount = 0;
    private volatile String status = "";
    private volatile HandShape shape;

    /** Palm centre of the primary hand, in RAW sensor uv. */
    private volatile float rawX = 0f, rawY = 0f;
    /** Share of the frame the hand's landmark box covers; 0 = no hand. */
    private volatile float rawArea = 0f;
    /**
     * Share of the frame the RASTERISED hand covers. This is what handSize()
     * returns, and it is deliberately the same quantity the blob classifier
     * used to report - set cells over total cells - so the ball game's depth
     * mapping and its "is there a hand" threshold keep the tuning they were
     * given. The bounding box would have been about twice as big for an open
     * hand, because it counts the gaps between the fingers, and every hand
     * would have read as much nearer than it is.
     */
    private volatile float rawFill = 0f;
    private volatile boolean rawClosed = false;

    private volatile int rotDeg = 0;
    private volatile boolean mirrorX = false;

    private boolean pinching = false;
    private boolean fisting = false;
    private long lastClickAt = 0L;
    private long lastFrameAt = 0L;
    /** Strictly increasing, as VIDEO mode requires. */
    private long lastStampMs = 0L;

    /* ---- what it costs, in the open ---------------------------------------
       Frames offered by the camera, detections actually run, and the average
       time inside detectForVideo. Reported on the status line, because "is the
       tracker expensive" is otherwise a question you can only answer by
       watching the battery. */
    private int framesOffered = 0, detectsRun = 0;
    private long detectNsTotal = 0L;
    private long rateWindowAt = 0L;
    private volatile String cost = "";
    private volatile String delegateName = "?";
    /** Distance between the two palms when the two-hand gesture started. */
    private float zoomBase = 0f;

    public HandTracker(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    // ---- what the rest of the app reads -----------------------------------

    public float rawU() { return rawX; }
    public float rawV() { return rawY; }
    public boolean hasRaw() { return rawArea > 0f; }

    /** Sensor uv -> screen uv for a given orientation. Used by hand calibration. */
    public static void mapWith(int rotDeg, boolean mirror, float u, float v, float[] out) {
        if (mirror) u = 1f - u;
        double a = Math.toRadians(rotDeg);
        float cos = (float) Math.cos(a), sin = (float) Math.sin(a);
        float p = u - 0.5f, q = v - 0.5f;
        out[0] = 0.5f + p * cos - q * sin;
        out[1] = 0.5f + p * sin + q * cos;
    }

    public float handX() { return oriented(0); }
    public float handY() { return oriented(1); }

    private float oriented(int i) {
        float[] o = new float[2];
        mapWith(rotDeg, mirrorX, rawX, rawY, o);
        return o[i];
    }

    /** Share of the frame the hand covers. See {@link #rawFill}. */
    public float handSize() { return rawFill; }

    public boolean handClosed() { return rawClosed; }

    public HandShape shape() { return shape; }

    public int handCount() { return handCount; }

    public String status() { return status; }

    /**
     * Where the hand is, both before and after the orientation mapping, so the
     * two can be compared against a hand actually held somewhere known. The old
     * tracker needed a four-second calibration ritual and two override buttons
     * to get this right; this is how to check whether any of that is still
     * needed. Format: raw u,v -> screen u,v (rot, mirror).
     */
    public String posInfo() {
        if (rawArea <= 0f) return "";
        float[] o = new float[2];
        mapWith(rotDeg, mirrorX, rawX, rawY, o);
        return String.format(java.util.Locale.US,
                "raw %.2f,%.2f -> screen %.2f,%.2f (rot %d%s)",
                rawX, rawY, o[0], o[1], rotDeg, mirrorX ? ", mirror" : "");
    }

    public void setOrientation(int degrees, boolean mirror) {
        rotDeg = ((degrees % 360) + 360) % 360;
        mirrorX = mirror;
    }

    // ---- the frame --------------------------------------------------------

    /**
     * The camera's handler thread does the cheap part - unpack YUV into RGB -
     * and hands off. Inference used to run right here, blocking that thread for
     * 111 ms at a time; the same thread serves the preview session that feeds
     * the passthrough background, so every detection was a stall in the view of
     * the room. Now the worker takes the latest buffer and the camera thread
     * returns immediately. A frame that arrives while the worker is busy is
     * dropped, which is what you want: the newest hand position is the only one
     * worth having.
     */
    @Override
    public void onFrame(Image image) {
        if (initFailed) return;
        long nowMs = android.os.SystemClock.uptimeMillis();
        framesOffered++;
        if (rateWindowAt == 0L) rateWindowAt = nowMs;
        if (nowMs - rateWindowAt >= 2000) {
            float secs = (nowMs - rateWindowAt) / 1000f;
            cost = String.format(java.util.Locale.US, "%s %.0f/%.0f fps %.0fms",
                    delegateName, detectsRun / secs, framesOffered / secs,
                    detectsRun == 0 ? 0f : detectNsTotal / (float) detectsRun / 1e6f);
            framesOffered = 0;
            detectsRun = 0;
            detectNsTotal = 0L;
            rateWindowAt = nowMs;
        }
        if (nowMs - lastFrameAt < MIN_FRAME_GAP_MS) return;
        if (busy) return;                         // the worker has not finished
        lastFrameAt = nowMs;

        final int w = image.getWidth(), h = image.getHeight();
        try {
            toRgb(image, w, h);
        } catch (Throwable t) {
            Log.w(TAG, "frame convert failed", t);
            return;
        }
        busy = true;
        final long stampMs = nowMs;
        worker().post(() -> {
            try {
                detect(w, h, stampMs);
            } catch (Throwable t) {
                Log.w(TAG, "detect failed", t);
            } finally {
                busy = false;
            }
        });
    }

    /** Runs on the worker thread. */
    private void detect(int w, int h, long nowMs) {
        HandLandmarker lm = landmarker;
        if (lm == null) {
            lm = createLandmarker();
            if (lm == null) return;
            landmarker = lm;
        }

        MPImage mp;
        try {
            rgb.rewind();
            mp = new ByteBufferImageBuilder(rgb, w, h, MPImage.IMAGE_FORMAT_RGB).build();
        } catch (Throwable t) {
            Log.w(TAG, "image build failed", t);
            return;
        }

        HandLandmarkerResult res;
        try {
            // VIDEO, not IMAGE. IMAGE re-runs the palm DETECTOR on every single
            // frame; VIDEO keeps tracking between frames and only re-detects
            // when it loses the hand, which is the whole point of a camera feed.
            long stamp = Math.max(nowMs, lastStampMs + 1);
            lastStampMs = stamp;
            long t0 = System.nanoTime();
            res = lm.detectForVideo(mp, stamp);
            detectNsTotal += System.nanoTime() - t0;
            detectsRun++;
        } catch (Throwable t) {
            Log.w(TAG, "detect failed", t);
            return;
        }

        List<List<NormalizedLandmark>> all = res.landmarks();
        int n = all == null ? 0 : all.size();
        handCount = n;

        if (n == 0) {
            shape = null;
            rawArea = 0f;
            rawFill = 0f;
            rawClosed = false;
            zoomBase = 0f;
            pinching = false;
            status = "chua thay tay | " + cost;
            return;
        }

        // The primary hand is the biggest one in frame - the one being held up
        // deliberately, rather than one that happens to be in the background.
        int primary = 0;
        float bestArea = -1f;
        for (int i = 0; i < n; i++) {
            float a = boxArea(all.get(i));
            if (a > bestArea) { bestArea = a; primary = i; }
        }
        List<NormalizedLandmark> hand = all.get(primary);

        boolean wasPinching = pinching;
        float scale = span(hand);
        float gap = pinchGap(hand) / scale;
        int curled = curledFingers(hand, fisting ? CURL_OFF : CURL_ON);

        /*
         * Pinch and fist are separated by the INDEX FINGER, not by the thumb.
         *
         * The gap between thumb and index tip is small in both: in a fist the
         * thumb lies across the folded fingers, so it is right next to the index
         * tip. Measured, every fist came out as a pinch and "nam" never appeared
         * at all. What actually differs is whether the index is EXTENDED - a
         * pinch is one straight finger meeting the thumb, a fist has all four
         * folded - and that is a length against the hand's span, which the curl
         * test already computes.
         */
        boolean indexOut = dist(hand, INDEX_TIP, INDEX_MCP) > CURL_OFF * scale;
        boolean pinchNow = gap < (pinching ? PINCH_OFF : PINCH_ON) && indexOut;
        boolean fist = !pinchNow && curled >= FIST_FINGERS;
        pinching = pinchNow;
        fisting = fist;

        rawX = clamp01(x(hand, MIDDLE_MCP) * 0.5f + x(hand, WRIST) * 0.5f);
        rawY = clamp01(y(hand, MIDDLE_MCP) * 0.5f + y(hand, WRIST) * 0.5f);
        rawArea = bestArea;
        rawClosed = fist;
        HandShape sh = rasterise(hand, bestArea, fist);
        shape = sh;
        rawFill = sh == null ? 0f : sh.count / (float) (GW * GH);

        // ---- a pinch is a press, on the EDGE, once ------------------------
        if (pinchNow && !wasPinching) {
            long now = System.currentTimeMillis();
            if (now - lastClickAt > CLICK_COOLDOWN_MS) {
                lastClickAt = now;
                if (listener != null) listener.onGrabClick();
            }
        }

        // ---- two hands apart or together WAS a zoom ----------------------
        // Kept working if a second hand is ever asked for again, but numHands is
        // 1 now, so this cannot fire. See createLandmarker.
        if (n >= 2) {
            List<NormalizedLandmark> other = all.get(primary == 0 ? 1 : 0);
            float dx = x(hand, MIDDLE_MCP) - x(other, MIDDLE_MCP);
            float dy = y(hand, MIDDLE_MCP) - y(other, MIDDLE_MCP);
            float d = (float) Math.sqrt(dx * dx + dy * dy);
            if (zoomBase <= 0f) {
                zoomBase = d;
            } else if (d > 0.02f && listener != null) {
                listener.onZoom(d / zoomBase);
            }
        } else {
            zoomBase = 0f;                       // re-arms when both hands return
        }

        status = String.format(java.util.Locale.US,
                "%d tay, %s (curl %d, gap %.2f, idx %s) | %s",
                n, fist ? "nam" : (pinchNow ? "chum" : "mo"), curled, gap,
                indexOut ? "out" : "in", cost);
    }

    /**
     * CPU, and the GPU only if the CPU path will not start. Both were measured
     * on the test phone (Redmi Note 8, Adreno 610), searching an empty frame,
     * which is the worst case because there is no hand to track and the palm
     * detector runs every time:
     *
     *     CPU  111 ms per detection,  8 fps,  157% of one core
     *     GPU  208 ms per detection,  5 fps,   77% of one core
     *
     * The GPU is half the CPU load and twice the latency, and in a stereo VR
     * renderer the GPU is the scarce resource already - inference there competes
     * with drawing the scene. For a gesture, latency is the thing that matters,
     * so CPU wins. Do not swap these round without re-measuring both numbers.
     */
    private HandLandmarker createLandmarker() {
        HandLandmarker lm = tryDelegate(Delegate.CPU);
        if (lm != null) { delegateName = "cpu"; return lm; }
        lm = tryDelegate(Delegate.GPU);
        if (lm != null) { delegateName = "gpu"; return lm; }
        // A missing or unreadable model must not take the app down with it:
        // everything else still works without hand tracking.
        initFailed = true;
        status = "khong nap duoc mo hinh tay";
        return null;
    }

    private HandLandmarker tryDelegate(Delegate d) {
        try {
            BaseOptions base = BaseOptions.builder()
                    .setModelAssetPath("hand_landmarker.task")
                    .setDelegate(d)
                    .build();
            HandLandmarker.HandLandmarkerOptions opts =
                    HandLandmarker.HandLandmarkerOptions.builder()
                            .setBaseOptions(base)
                            .setRunningMode(RunningMode.VIDEO)
                            // ONE hand. The palm detector keeps searching for
                            // a second one on every frame even while the first is
                            // tracked, which is why detection cost MORE with a
                            // hand in frame (207-277 ms) than with an empty one
                            // (137-166 ms). The two-hand zoom it paid for was
                            // the fourth way to set the screen size, behind the
                            // size button, the settings page and the zoom
                            // buttons - see VrShell.setPanelSpan.
                            .setNumHands(1)
                            .setMinHandDetectionConfidence(0.5f)
                            .setMinHandPresenceConfidence(0.5f)
                            .setMinTrackingConfidence(0.3f)
                            .build();
            HandLandmarker lm = HandLandmarker.createFromOptions(ctx, opts);
            Log.i(TAG, "hand landmarker ready on " + d);
            return lm;
        } catch (Throwable t) {
            Log.w(TAG, "hand landmarker on " + d + " unavailable", t);
            return null;
        }
    }

    // ---- geometry ---------------------------------------------------------

    private static float x(List<NormalizedLandmark> h, int i) { return h.get(i).x(); }
    private static float y(List<NormalizedLandmark> h, int i) { return h.get(i).y(); }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    private static float dist(List<NormalizedLandmark> h, int a, int b) {
        float dx = x(h, a) - x(h, b), dy = y(h, a) - y(h, b);
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    /**
     * The hand's own size, as wrist to middle knuckle. Every threshold below is
     * expressed against this, so none of them care how far away the hand is.
     */
    private static float span(List<NormalizedLandmark> h) {
        return Math.max(1e-4f, dist(h, WRIST, MIDDLE_MCP));
    }

    private static float pinchGap(List<NormalizedLandmark> h) {
        return dist(h, THUMB_TIP, INDEX_TIP);
    }

    /** How many fingers are folded; see {@link #CURL_ON}. */
    private static int curledFingers(List<NormalizedLandmark> h, float limit) {
        float sp = span(h);
        int c = 0;
        if (dist(h, INDEX_TIP, INDEX_MCP) < limit * sp) c++;
        if (dist(h, MIDDLE_TIP, MIDDLE_MCP) < limit * sp) c++;
        if (dist(h, RING_TIP, RING_MCP) < limit * sp) c++;
        if (dist(h, PINKY_TIP, PINKY_MCP) < limit * sp) c++;
        return c;
    }

    /** Bounding box of all 21 points, as a share of the frame. */
    private static float boxArea(List<NormalizedLandmark> h) {
        float minX = 1f, minY = 1f, maxX = 0f, maxY = 0f;
        for (int i = 0; i < h.size(); i++) {
            float px = h.get(i).x(), py = h.get(i).y();
            if (px < minX) minX = px;
            if (px > maxX) maxX = px;
            if (py < minY) minY = py;
            if (py > maxY) maxY = py;
        }
        float w = maxX - minX, hh = maxY - minY;
        return (w <= 0f || hh <= 0f) ? 0f : w * hh;
    }

    // ---- skeleton -> the grid the renderer already knows how to draw -------

    /**
     * Stamps the bones into the grid as thick strokes, plus the palm. The result
     * is the same HandShape the blob classifier used to produce, so nothing
     * downstream changed - but it is a hand with fingers on it rather than
     * whatever the skin-colour threshold happened to catch.
     */
    private HandShape rasterise(List<NormalizedLandmark> h, float area, boolean closed) {
        byte[] grid = new byte[GW * GH];

        // Stroke thickness follows the hand's apparent size, so a hand held
        // close does not come out as a stick figure.
        float sp = span(h);
        int r = Math.max(1, Math.round(sp * GH * 0.22f));

        for (int i = 0; i < BONES.length; i += 2) {
            stroke(grid, x(h, BONES[i]), y(h, BONES[i]),
                    x(h, BONES[i + 1]), y(h, BONES[i + 1]), r);
        }
        // The palm as one blob, so it reads as a hand and not five sticks.
        float px = (x(h, WRIST) + x(h, INDEX_MCP) + x(h, MIDDLE_MCP)
                + x(h, RING_MCP) + x(h, PINKY_MCP)) / 5f;
        float py = (y(h, WRIST) + y(h, INDEX_MCP) + y(h, MIDDLE_MCP)
                + y(h, RING_MCP) + y(h, PINKY_MCP)) / 5f;
        disc(grid, px, py, Math.round(r * 1.9f));

        // Crop to what was actually set: the grid is mostly empty and this is
        // copied every frame.
        int minX = GW, minY = GH, maxX = -1, maxY = -1, count = 0;
        for (int gy = 0; gy < GH; gy++) {
            for (int gx = 0; gx < GW; gx++) {
                if (grid[gy * GW + gx] == 0) continue;
                count++;
                if (gx < minX) minX = gx;
                if (gx > maxX) maxX = gx;
                if (gy < minY) minY = gy;
                if (gy > maxY) maxY = gy;
            }
        }
        if (count == 0) return null;

        int w = maxX - minX + 1, hh = maxY - minY + 1;
        byte[] cells = new byte[w * hh];
        for (int gy = 0; gy < hh; gy++) {
            System.arraycopy(grid, (minY + gy) * GW + minX, cells, gy * w, w);
        }
        return new HandShape(GW, GH, minX, minY, w, hh, cells, count,
                px, py, area, closed, rotDeg, mirrorX);
    }

    /** A round-capped line in grid space, from normalised coords. */
    private static void stroke(byte[] grid, float ax, float ay, float bx, float by, int r) {
        int steps = Math.max(1, Math.round(
                Math.max(Math.abs(bx - ax) * GW, Math.abs(by - ay) * GH)));
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            disc(grid, ax + (bx - ax) * t, ay + (by - ay) * t, r);
        }
    }

    private static void disc(byte[] grid, float nx, float ny, int r) {
        int cx = Math.round(nx * (GW - 1)), cy = Math.round(ny * (GH - 1));
        int r2 = r * r;
        for (int dy = -r; dy <= r; dy++) {
            int gy = cy + dy;
            if (gy < 0 || gy >= GH) continue;
            for (int dx = -r; dx <= r; dx++) {
                if (dx * dx + dy * dy > r2) continue;
                int gx = cx + dx;
                if (gx < 0 || gx >= GW) continue;
                grid[gy * GW + gx] = 1;
            }
        }
    }

    // ---- YUV_420_888 -> packed RGB ---------------------------------------

    /**
     * The landmarker wants colour, and the camera gives YUV. Converted here into
     * a buffer that is allocated once: the camera is asked for the smallest
     * frame it offers (see CameraSource.pickAnalysisSize), so this is a few tens
     * of thousands of pixels, not a megapixel.
     */
    private void toRgb(Image image, int w, int h) {
        if (rgb == null || rgbW != w || rgbH != h) {
            rgb = ByteBuffer.allocateDirect(w * h * 3);
            // Hoisted out of the loop: this used to be allocated per frame,
            // which at 320x240 is 230 KB of garbage fifteen times a second.
            rgbRow = new byte[w * h * 3];
            rgbW = w;
            rgbH = h;
        }
        rgb.clear();

        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yb = planes[0].getBuffer();
        ByteBuffer ub = planes[1].getBuffer();
        ByteBuffer vb = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int uRow = planes[1].getRowStride(), uPix = planes[1].getPixelStride();
        int vRow = planes[2].getRowStride(), vPix = planes[2].getPixelStride();

        byte[] out = rgbRow;
        int o = 0;
        for (int j = 0; j < h; j++) {
            int yLine = j * yRow;
            int uvLine = (j >> 1);
            for (int i = 0; i < w; i++) {
                int Y = yb.get(yLine + i) & 0xFF;
                int uvCol = (i >> 1);
                int U = (ub.get(uvLine * uRow + uvCol * uPix) & 0xFF) - 128;
                int V = (vb.get(uvLine * vRow + uvCol * vPix) & 0xFF) - 128;
                // BT.601, integer form.
                int rr = Y + ((91881 * V) >> 16);
                int gg = Y - ((22554 * U + 46802 * V) >> 16);
                int bb = Y + ((116130 * U) >> 16);
                out[o++] = (byte) (rr < 0 ? 0 : (rr > 255 ? 255 : rr));
                out[o++] = (byte) (gg < 0 ? 0 : (gg > 255 ? 255 : gg));
                out[o++] = (byte) (bb < 0 ? 0 : (bb > 255 ? 255 : bb));
            }
        }
        rgb.clear();
        rgb.put(out);
        rgb.rewind();
    }

    /** Releases the model and the worker. Safe to call more than once. */
    public synchronized void release() {
        HandLandmarker lm = landmarker;
        landmarker = null;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
            handler = null;
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        if (lm != null) {
            try { lm.close(); } catch (Throwable ignored) { }
        }
    }
}
