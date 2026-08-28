package com.dsoft.vrcentury.source;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.util.Collections;

/**
 * Camera preview used as an augmented-reality background: the real room behind
 * the panels. Either lens can be selected, and an optional analyzer receives
 * small YUV frames of the same feed - that is what hand-gesture tracking eats.
 */
public class CameraSource extends SurfaceSource {

    private static final String TAG = "CameraSource";

    /** Consumes low-resolution frames on the camera thread. */
    public interface Analyzer {
        void onFrame(android.media.Image image);
    }

    public static final int FACING_BACK = 0;
    public static final int FACING_FRONT = 1;

    private final Context ctx;
    private final int wantFacing;
    private final Analyzer analyzer;
    private android.media.ImageReader reader;
    /** Kept from open(), so the analysis stream can be sized from the real list. */
    private volatile StreamConfigurationMap configMap;

    /**
     * Smallest YUV frame worth handing a hand tracker, in pixels across. Below
     * this a hand is a few pixels wide and no tracker - blob or model - can say
     * anything useful about it; above it, cost rises for nothing, because every
     * tracker downsamples its input anyway.
     */
    private static final int ANALYSIS_MIN_W = 256;
    private CameraManager manager;
    private CameraDevice device;
    private CameraCaptureSession session;
    private HandlerThread thread;
    private Handler handler;
    private volatile boolean opening = false;
    private volatile String error = null;
    private int sensorOrientation = 90;

    /**
     * Digital zoom, done by cropping the sensor read-out (SCALER_CROP_REGION).
     * CONTROL_ZOOM_RATIO would be tidier but only exists from API 30; cropping
     * works on every camera2 device and means the same thing.
     */
    private CaptureRequest.Builder request;
    private android.graphics.Rect sensorArea;
    private float maxZoom = 1f;
    private volatile float zoom = 1f;

    /**
     * The lens's real field of view, in degrees, from the sensor size and the
     * focal length. Anything that has to turn a position in the camera image
     * into a direction in the world needs this - guessing it is what put the
     * drawn hand next to the real one instead of on it.
     */
    private volatile float fovXDeg = 62f, fovYDeg = 48f;

    public CameraSource(Context ctx) {
        this(ctx, FACING_BACK, null);
    }

    public CameraSource(Context ctx, int facing, Analyzer analyzer) {
        super(1280, 720);
        this.ctx = ctx;
        this.wantFacing = facing;
        this.analyzer = analyzer;
    }

    public int facing() { return wantFacing; }

    /** Horizontal field of view of the captured image, in degrees. */
    public float fovXDeg() { return fovXDeg / Math.max(1f, zoom); }
    /** Vertical field of view of the captured image, in degrees. */
    public float fovYDeg() { return fovYDeg / Math.max(1f, zoom); }

    public float zoom() { return zoom; }
    /** 1 = this camera cannot zoom at all. */
    public float maxZoom() { return maxZoom; }

    public void setZoom(float z) {
        zoom = Math.max(1f, Math.min(Math.max(1f, maxZoom), z));
        applyZoom();
    }

    private void applyZoom() {
        CameraCaptureSession s = session;
        CaptureRequest.Builder b = request;
        if (s == null || b == null || sensorArea == null || handler == null) return;
        int w = Math.max(64, Math.round(sensorArea.width() / zoom));
        int h = Math.max(64, Math.round(sensorArea.height() / zoom));
        int x = sensorArea.centerX() - w / 2;
        int y = sensorArea.centerY() - h / 2;
        b.set(CaptureRequest.SCALER_CROP_REGION,
                new android.graphics.Rect(x, y, x + w, y + h));
        try {
            s.setRepeatingRequest(b.build(), null, handler);
        } catch (Exception e) {
            Log.w(TAG, "zoom failed: " + e);
        }
    }

    public String error() { return error; }
    public int sensorOrientation() { return sensorOrientation; }

    public static boolean hasPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    protected void onSurfaceReady(Surface surface, int w, int h) {
        open(surface);
    }

    private void open(Surface target) {
        if (opening || device != null) return;
        if (!hasPermission(ctx)) { error = "camera permission denied"; return; }
        opening = true;

        thread = new HandlerThread("vr-cam");
        thread.start();
        handler = new Handler(thread.getLooper());

        manager = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        try {
            String id = pickCamera(wantFacing);
            if (id == null) { error = "no camera"; opening = false; return; }

            CameraCharacteristics cc = manager.getCameraCharacteristics(id);
            Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            if (so != null) sensorOrientation = so;

            sensorArea = cc.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Float mz = cc.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoom = (mz == null || mz < 1f) ? 1f : mz;

            // 2 * atan(sensor_size / (2 * focal_length)), the pinhole camera in
            // one line. Both numbers are published by every camera2 device.
            android.util.SizeF phys = cc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            float[] focal = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            if (phys != null && focal != null && focal.length > 0 && focal[0] > 0.1f) {
                fovXDeg = (float) Math.toDegrees(
                        2.0 * Math.atan(phys.getWidth() / (2.0 * focal[0])));
                fovYDeg = (float) Math.toDegrees(
                        2.0 * Math.atan(phys.getHeight() / (2.0 * focal[0])));
                Log.i(TAG, String.format(java.util.Locale.US,
                        "lens fov %.1f x %.1f deg", fovXDeg, fovYDeg));
            }

            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            configMap = map;
            if (map != null) {
                Size best = null;
                for (Size s : map.getOutputSizes(ImageFormat.PRIVATE)) {
                    if (s.getWidth() > 1920) continue;
                    if (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) best = s;
                }
                if (best != null && surfaceTexture != null) {
                    width = best.getWidth();
                    height = best.getHeight();
                    surfaceTexture.setDefaultBufferSize(width, height);
                }
            }

            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice cam) {
                    device = cam;
                    opening = false;
                    startPreview(target);
                }
                @Override public void onDisconnected(CameraDevice cam) { cam.close(); device = null; opening = false; }
                @Override public void onError(CameraDevice cam, int err) {
                    error = "camera error " + err;
                    cam.close(); device = null; opening = false;
                }
            }, handler);
        } catch (CameraAccessException | SecurityException e) {
            error = String.valueOf(e.getMessage());
            opening = false;
            Log.w(TAG, "open failed", e);
        }
    }

    private String pickCamera(int want) throws CameraAccessException {
        int lens = want == FACING_FRONT
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        String first = null;
        for (String id : manager.getCameraIdList()) {
            if (first == null) first = id;
            Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == lens) return id;
        }
        return first;
    }

    /**
     * The smallest advertised YUV_420_888 size at least {@link #ANALYSIS_MIN_W}
     * across. Falls back to 640x480, which every camera2 device must support.
     */
    private Size pickAnalysisSize() {
        StreamConfigurationMap map = configMap;
        Size best = null;
        if (map != null) {
            Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (sizes != null) {
                for (Size s : sizes) {
                    if (s.getWidth() < ANALYSIS_MIN_W) continue;
                    if (best == null
                            || s.getWidth() * s.getHeight() < best.getWidth() * best.getHeight()) {
                        best = s;
                    }
                }
                // Nothing at or above the floor: take the biggest of what there is
                // rather than refusing to track at all.
                if (best == null) {
                    for (Size s : sizes) {
                        if (best == null
                                || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) {
                            best = s;
                        }
                    }
                }
            }
        }
        return best != null ? best : new Size(640, 480);
    }

    private void startPreview(Surface target) {
        try {
            final CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request = b;                       // kept, so zoom can re-issue it
            b.addTarget(target);
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadataAuto.CONTROL_MODE_AUTO);

            java.util.List<Surface> outputs = new java.util.ArrayList<>();
            outputs.add(target);
            if (analyzer != null) {
                // YUV side-channel for gesture analysis, at the SMALLEST frame
                // this camera offers that is still big enough to see a hand in.
                // It used to be a hardcoded 640x480 on the grounds that a bigger
                // frame costs the blob classifier nothing - true of that
                // classifier, which samples one pixel per grid cell, and false
                // of everything else: the camera still has to produce the frame,
                // the ISP still has to scale it, and every byte crosses a buffer
                // per frame. Smaller is cheaper end to end.
                Size an = pickAnalysisSize();
                Log.i(TAG, "hand analysis frame " + an.getWidth() + "x" + an.getHeight());
                reader = android.media.ImageReader.newInstance(an.getWidth(), an.getHeight(),
                        ImageFormat.YUV_420_888, 2);
                reader.setOnImageAvailableListener(r -> {
                    android.media.Image img = r.acquireLatestImage();
                    if (img == null) return;
                    try {
                        analyzer.onFrame(img);
                    } catch (Throwable t) {
                        Log.w(TAG, "analyzer failed", t);
                    } finally {
                        img.close();
                    }
                }, handler);
                outputs.add(reader.getSurface());
                b.addTarget(reader.getSurface());
            }

            device.createCaptureSession(outputs,
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                s.setRepeatingRequest(b.build(), null, handler);
                            } catch (CameraAccessException e) {
                                error = String.valueOf(e.getMessage());
                            }
                            if (zoom > 1.001f) applyZoom();   // survives a lens swap
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            error = "capture session failed";
                        }
                    }, handler);
        } catch (CameraAccessException e) {
            error = String.valueOf(e.getMessage());
            Log.w(TAG, "preview failed", e);
        }
    }

    /** Small holder so we do not import the whole CameraMetadata class name inline. */
    private static final class CameraMetadataAuto {
        static final int CONTROL_MODE_AUTO = android.hardware.camera2.CameraMetadata.CONTROL_MODE_AUTO;
    }

    @Override
    public void stopIo() {
        try {
            if (session != null) { session.close(); session = null; }
            if (device != null) { device.close(); device = null; }
        } catch (Exception ignored) { }
        if (reader != null) { try { reader.close(); } catch (Exception ignored) { } reader = null; }
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
    }

    @Override
    public void release() {
        stopIo();
        super.release();
    }

    @Override
    public String toString() {
        return "CameraSource[" + width + "x" + height + " rot=" + sensorOrientation + " err=" + error + "]";
    }
}
