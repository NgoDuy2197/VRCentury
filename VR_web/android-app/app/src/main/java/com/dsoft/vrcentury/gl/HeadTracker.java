package com.dsoft.vrcentury.gl;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.opengl.Matrix;
import android.view.Surface;
import android.view.WindowManager;

/**
 * Turns the rotation-vector sensor into an OpenGL view matrix (scene -> camera).
 *
 * The scene is GRAVITY-ALIGNED: +Y is straight up on every single frame, taken
 * from the sensor, never from a stored snapshot. Recentering therefore stores
 * one number - a YAW angle - and nothing else. That is what guarantees:
 *
 *   - turning the head left/right can only ever pan (yaw),
 *   - looking up/down can only ever tilt (pitch),
 *   - leaning the head can only ever roll, by exactly as much as the head leans.
 *
 * The previous version calibrated on the FULL orientation of the moment the
 * button was pressed. Everyone presses that button with the phone in their
 * hand, screen tipped back 30-50 degrees, so the world's up-axis was baked in
 * tipped by the same amount. From then on, turning the head sideways rotated
 * the picture around its own centre - "quay ngang thi man hinh xoay xoay" -
 * because yaw about real gravity was landing partly on the scene's roll axis.
 * Gravity cannot be mis-calibrated, so that failure mode is gone by
 * construction: a bad recenter can now only leave the front direction wrong,
 * which one more recenter fixes.
 */
public class HeadTracker implements SensorEventListener {

    /**
     * Sensor world is Z-up (X east, Y north, Z up); the GL scene is Y-up.
     * This is the scene -> world rotation, so
     *
     *     view = (world -> display basis) * WORLD_FROM_SCENE
     *
     * Column-major, i.e. each line below is a COLUMN: the rows work out to
     * (1,0,0), (0,0,-1), (0,1,0) - scene up (0,1,0) maps to world +Z (up) and
     * scene forward (0,0,-1) maps to world +Y (north).
     */
    private static final float[] WORLD_FROM_SCENE = {
            1f,  0f, 0f, 0f,
            0f,  0f, 1f, 0f,
            0f, -1f, 0f, 0f,
            0f,  0f, 0f, 1f
    };

    private final SensorManager sm;
    private final Sensor sensor;
    private final WindowManager wm;

    private final float[] raw = new float[16];          // device -> world, from the sensor
    private final float[] display = new float[16];      // world -> display (eye) basis
    private final float[] gravityView = new float[16];  // scene -> camera, before recentering

    private volatile boolean hasData = false;
    private volatile float rawYawDeg = 0f, rawPitchDeg = 0f;
    private volatile float viewYawDeg = 0f, viewPitchDeg = 0f;
    private volatile boolean calibrated = false;
    /** Recentering is yaw only: this is the angle of "front", in degrees. */
    private volatile float yawRefDeg = 0f;
    private volatile boolean hasRef = false;
    /** Phone sitting the other way round in the holder; see flipInPlane. */
    private volatile boolean invertMotion = false;

    /* ---- why there is no position tracking here -------------------------
       A phone cannot know where it IS. It has linear acceleration, and position
       is that integrated twice - any bias at all becomes a velocity, and a
       velocity becomes metres within seconds. It was tried, both as a sprung
       lean and as a step counter, and neither is a thing you would want to look
       at something through. Cameras and SLAM are how headsets solve this, which
       means ARCore, which this build has no dependencies for.

       So the eye stays at the origin and only ever ROTATES. Getting closer to
       something is a deliberate press now - see VrShell.dolly - and looking
       round an object is done by moving the object, not the viewer. That is
       exact, repeatable and cannot drift. */

    public HeadTracker(Context ctx) {
        sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (s == null) s = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        sensor = s;
        Matrix.setIdentityM(gravityView, 0);
        Matrix.setIdentityM(display, 0);
    }

    public void setInvertMotion(boolean invert) { invertMotion = invert; }
    public boolean invertMotion() { return invertMotion; }

    public boolean available() { return sensor != null; }
    public boolean hasData()   { return hasData; }
    public boolean calibrated() { return calibrated; }

    public void start() {
        if (sensor != null) sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
    }


    public void stop() {
        sm.unregisterListener(this);
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    @Override
    public void onSensorChanged(SensorEvent e) {
        SensorManager.getRotationMatrixFromVector(raw, e.values);
        int rotation = wm.getDefaultDisplay().getRotation();

        synchronized (this) {
            buildView(raw, rotation, display);
            if (invertMotion) flipInPlane(display);
            Matrix.multiplyMM(gravityView, 0, display, 0, WORLD_FROM_SCENE, 0);
            rawYawDeg = yawOf(gravityView);
            rawPitchDeg = pitchOf(gravityView);
            hasData = true;
            // First sample of a session with nothing stored: treat whatever the
            // user is looking at as front, so the scene is never off to one side
            // before they have pressed anything.
            if (!hasRef) { yawRefDeg = rawYawDeg; hasRef = true; }
        }
    }

    /**
     * Builds the world -> display-basis rotation straight from the sensor
     * matrix - no axis remapping helpers, no transposes.
     *
     * SensorManager fills `raw` ROW-major with the device->world rotation, so
     * the device's natural axes expressed in world coordinates are its COLUMNS:
     * X (screen right in portrait) = raw[0,4,8], Y (top edge) = raw[1,5,9],
     * Z (out of the screen, toward the viewer's face) = raw[2,6,10].
     *
     * A view matrix is those camera axes written as rows: right, up, back.
     * "Back" is always device Z (the user looks through the back of the phone),
     * and right/up are the natural axes rotated by the current display rotation.
     */
    private static void buildView(float[] raw, int rotation, float[] m) {
        // screen right / up expressed in the natural device axes
        float rx, ry, rz, ux, uy, uz;
        switch (rotation) {
            case Surface.ROTATION_90:                        // top edge to the left
                rx = -raw[1]; ry = -raw[5]; rz = -raw[9];    // right = -Y
                ux =  raw[0]; uy =  raw[4]; uz =  raw[8];    // up    = +X
                break;
            case Surface.ROTATION_180:
                rx = -raw[0]; ry = -raw[4]; rz = -raw[8];    // right = -X
                ux = -raw[1]; uy = -raw[5]; uz = -raw[9];    // up    = -Y
                break;
            case Surface.ROTATION_270:                       // top edge to the right
                rx =  raw[1]; ry =  raw[5]; rz =  raw[9];    // right = +Y
                ux = -raw[0]; uy = -raw[4]; uz = -raw[8];    // up    = -X
                break;
            default:                                         // portrait
                rx =  raw[0]; ry =  raw[4]; rz =  raw[8];    // right = +X
                ux =  raw[1]; uy =  raw[5]; uz =  raw[9];    // up    = +Y
                break;
        }
        // column-major: rows of the view matrix are (right, up, back)
        m[0] = rx;      m[4] = ry;      m[8]  = rz;      m[12] = 0f;
        m[1] = ux;      m[5] = uy;      m[9]  = uz;      m[13] = 0f;
        m[2] = raw[2];  m[6] = raw[6];  m[10] = raw[10]; m[14] = 0f;
        m[3] = 0f;      m[7] = 0f;      m[11] = 0f;      m[15] = 1f;
    }

    /**
     * Half turn inside the screen plane: right -> -right, up -> -up, gaze axis
     * unchanged. This is the phone sitting the other way up in the holder, the
     * one case the OS cannot detect, where image and motion both come out
     * upside-down and back-to-front. Still a proper rotation, so gravity
     * alignment survives it.
     */
    private static void flipInPlane(float[] m) {
        m[0] = -m[0]; m[4] = -m[4]; m[8] = -m[8];      // right row
        m[1] = -m[1]; m[5] = -m[5]; m[9] = -m[9];      // up row
    }

    /** Copies the recentred view matrix (scene -> camera) into dst. */
    public synchronized void getViewMatrix(float[] dst) {
        if (!hasData) { Matrix.setIdentityM(dst, 0); return; }
        System.arraycopy(gravityView, 0, dst, 0, 16);
        // Turn the scene about its own (gravity) up-axis so "front" is where the
        // user last recentred. Yaw only - pitch and roll stay with gravity.
        Matrix.rotateM(dst, 0, yawRefDeg, 0f, 1f, 0f);
        viewYawDeg = yawOf(dst);
        viewPitchDeg = pitchOf(dst);
    }

    /**
     * Makes the direction being looked at right now the new "front". Only the
     * yaw is taken, so it does not matter how the phone is tilted while the
     * button is pressed - the horizon stays level either way.
     */
    public synchronized void calibrate() {
        if (!hasData) return;
        yawRefDeg = yawOf(gravityView);
        hasRef = true;
        calibrated = true;
    }

    /** Drops the stored front; the next sensor sample recentres to the gaze. */
    public synchronized void clearCalibration() {
        calibrated = false;
        hasRef = false;
    }

    /** Serialises the recentering (one yaw angle) so it survives an app restart. */
    public synchronized String saveCalibration() {
        if (!calibrated) return "";
        return String.valueOf(yawRefDeg);
    }

    /**
     * Restores a value produced by {@link #saveCalibration()}. Anything in the
     * old 16-number matrix format is refused on purpose: it encoded a full
     * orientation, which is exactly the thing that used to tip the world over.
     */
    public synchronized boolean loadCalibration(String data) {
        if (data == null || data.isEmpty()) return false;
        if (data.indexOf(',') >= 0) return false;          // legacy 4x4, ignore
        try {
            yawRefDeg = Float.parseFloat(data.trim());
        } catch (NumberFormatException e) {
            return false;
        }
        hasRef = true;
        calibrated = true;
        return true;
    }

    /** Yaw of the recentred view, used to keep the control bar in front of the user. */
    public float yawRelative() { return viewYawDeg; }

    /** Pitch of the recentred view, in degrees. */
    public float pitchRelative() { return viewPitchDeg; }

    /** Absolute (un-recentred) yaw/pitch, used for head-as-mouse deltas. */
    public float yaw()   { return rawYawDeg; }
    public float pitch() { return rawPitchDeg; }

    /**
     * Yaw of the gaze direction, measured the same way the scene measures panel
     * yaw: positive = turned to the left, i.e. a rotation about +Y.
     *
     * The forward vector of a view matrix is -row2 = (-m[2], -m[6], -m[10]).
     * Rotating (0,0,-1) by +a about +Y gives (-sin a, 0, -cos a), so the angle
     * has to be read as atan2(-fx, -fz). Reading it as atan2(fx, -fz) returns
     * -a, which made every head-locked panel (the control bar) swing the wrong
     * way - it looked like a mirror.
     */
    private static float yawOf(float[] m) {
        float fx = -m[2], fz = -m[10];
        return (float) Math.toDegrees(Math.atan2(-fx, -fz));
    }

    private static float pitchOf(float[] m) {
        float fy = -m[6];
        return (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, fy))));
    }
}
