package com.dsoft.vrcentury;

import android.app.Activity;
import android.content.Intent;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.dsoft.vrcentury.gl.HeadTracker;
import com.dsoft.vrcentury.gl.VrRenderer;
import com.dsoft.vrcentury.host.HostActivity;
import com.dsoft.vrcentury.net.LocalServer;

import java.io.IOException;

/**
 * The immersive activity: a full-screen stereo GL view, an off-screen host for
 * the WebViews that feed the panels, and the sensors that drive the camera.
 */
public class VrActivity extends Activity implements VrShell.ExitListener {

    private static final String TAG = "VrActivity";

    private GLSurfaceView glView;
    private FrameLayout webHost;
    private HeadTracker head;
    private VrShell shell;
    private VrRenderer renderer;
    private LocalServer server;
    private Prefs prefs;

    // gamepad state, forwarded to the desktop server when streaming
    private float padLx, padLy, padRx, padRy, padLt, padRt;
    private int padButtons;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = new Prefs(this);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        goImmersive();

        String mode = getIntent().getStringExtra("mode");
        if (mode != null) prefs.setS("mode", mode);

        server = new LocalServer(this);
        try {
            server.startServer();
        } catch (IOException e) {
            Log.e(TAG, "local server failed", e);
            Toast.makeText(this, "Local UI server failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }

        FrameLayout root = new FrameLayout(this);
        webHost = new FrameLayout(this);
        root.addView(webHost, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        head = new HeadTracker(this);
        shell = new VrShell(this, prefs, head, webHost, server);
        shell.setExitListener(this);
        shell.loadCalibration();

        glView = new GLSurfaceView(this);
        glView.setEGLContextClientVersion(2);
        glView.setPreserveEGLContextOnPause(true);
        renderer = new VrRenderer(shell, prefs, head);
        glView.setRenderer(renderer);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        root.addView(glView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // The whole gesture, not just the press: holding and dragging on the
        // glass drags the page under the gaze the way a thumb drags a phone.
        // A press that never moves is still a press.
        glView.setOnTouchListener((v, e) -> {
            float x = v.getWidth() > 0 ? e.getX() / v.getWidth() : 0f;
            float y = v.getHeight() > 0 ? e.getY() / v.getHeight() : 0f;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:   shell.onGlassTouch(0, x, y); break;
                case MotionEvent.ACTION_MOVE:   shell.onGlassTouch(1, x, y); break;
                case MotionEvent.ACTION_UP:     shell.onGlassTouch(2, x, y); break;
                case MotionEvent.ACTION_CANCEL: shell.onGlassTouch(3, x, y); break;
                default: break;
            }
            return true;
        });

        shell.attach(glView, renderer);
        setContentView(root);

        if (!head.available()) {
            Toast.makeText(this, "No rotation sensor found - head tracking disabled",
                    Toast.LENGTH_LONG).show();
        } else if (prefs.calibration().isEmpty()) {
            Toast.makeText(this, "Ch\u01b0a c\u0103n ch\u1ec9nh h\u01b0\u1edbng nh\u00ecn"
                    + " - b\u1ea5m Volume- khi \u0111ang nh\u00ecn th\u1eb3ng",
                    Toast.LENGTH_LONG).show();
        }
        cameraOffAtLaunch();
    }

    /**
     * Nothing opens the lens on the way in. Ever.
     *
     * Both of the settings below are STORED, so once either had been switched on
     * it came back by itself on every later launch - go in to watch a video and
     * the phone is holding the camera open, with the system's camera-in-use dot
     * on top of the film. A live sensor is not a preference that should quietly
     * resume days later; it is something you ask for when you want it.
     *
     * So they are cleared here, at the one place that can open the camera, and
     * both are one press away inside VR: the camera background on the control
     * board, hand control next to it. Everything that needs the lens - the
     * rear-camera view, the ball game, the camera window - turns it on itself
     * when asked.
     */
    private void cameraOffAtLaunch() {
        if (prefs.background() == 1) prefs.setI("bg", 0);   // passthrough world
        if (prefs.handGestures()) prefs.setB("handGestures", false);
    }

    private void goImmersive() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
              | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
              | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
              | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
              | View.SYSTEM_UI_FLAG_FULLSCREEN
              | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goImmersive();
    }

    @Override
    protected void onResume() {
        applyBrightness(prefs.brightness());
        super.onResume();
        head.start();
        glView.onResume();
    }

    @Override
    protected void onPause() {
        head.stop();
        glView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        shell.release();
        if (server != null) server.stopServer();
        super.onDestroy();
    }

    @Override
    public void onExitRequested() {
        runOnUiThread(this::finish);
    }

    /**
     * Brightness is set on the WINDOW, not on the system setting: it applies
     * while this window is in front and it survives automatic brightness, which
     * would otherwise dim the headset every time the room changes.
     */
    @Override
    public void onBrightness(float value) {
        runOnUiThread(() -> applyBrightness(value));
    }

    private void applyBrightness(float value) {
        try {
            android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = value < 0f
                    ? android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    : Math.max(0.02f, Math.min(1f, value));
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) { }
    }

    @Override
    public void onHostServerRequested() {
        runOnUiThread(() -> {
            startActivity(new Intent(this, HostActivity.class));
            finish();
        });
    }

    // ---- physical keys ---------------------------------------------------

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
                shell.onVolumeUp();
                return true;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                shell.onVolumeDown();
                return true;
            case KeyEvent.KEYCODE_BACK:
                // Handled on the way UP, so the key can also be HELD - see
                // onKeyLongPress. Tracking has to be started here or the long
                // press is never reported.
                event.startTracking();
                return true;
            default:
                break;
        }
        if (isGamepad(event) && forwardKey(keyCode, true)) return true;
        return super.onKeyDown(keyCode, event);
    }

    /**
     * Back held down leaves VR outright.
     *
     * A short press is one step out of what you are in, and once the layers are
     * off that step is the PREVIOUS PAGE - so a window that has been anywhere
     * has a history to walk and Back stops being a way out of the app at all.
     * Holding it is the way out that does not depend on where you have been.
     */
    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish();
            return true;
        }
        return super.onKeyLongPress(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return true;
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            // Cancelled means the long press already fired and took the app out.
            if (event.isTracking() && !event.isCanceled() && !shell.goBack()) finish();
            return true;
        }
        if (isGamepad(event) && forwardKey(keyCode, false)) return true;
        return super.onKeyUp(keyCode, event);
    }

    private static boolean isGamepad(KeyEvent e) {
        int s = e.getSource();
        return (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private boolean forwardKey(int keyCode, boolean down) {
        int bit = padBit(keyCode);
        if (bit == 0) return false;
        if (down) padButtons |= bit; else padButtons &= ~bit;
        sendPad();
        return true;
    }

    private static int padBit(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A: return 1;
            case KeyEvent.KEYCODE_BUTTON_B: return 1 << 1;
            case KeyEvent.KEYCODE_BUTTON_X: return 1 << 2;
            case KeyEvent.KEYCODE_BUTTON_Y: return 1 << 3;
            case KeyEvent.KEYCODE_BUTTON_L1: return 1 << 4;
            case KeyEvent.KEYCODE_BUTTON_R1: return 1 << 5;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 1 << 6;
            case KeyEvent.KEYCODE_BUTTON_START: return 1 << 7;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 1 << 8;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 1 << 9;
            case KeyEvent.KEYCODE_DPAD_UP: return 1 << 10;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 1 << 11;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 1 << 12;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 1 << 13;
            default: return 0;
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                && event.getAction() == MotionEvent.ACTION_MOVE) {
            padLx = axis(event, MotionEvent.AXIS_X);
            padLy = axis(event, MotionEvent.AXIS_Y);
            padRx = axis(event, MotionEvent.AXIS_Z);
            padRy = axis(event, MotionEvent.AXIS_RZ);
            padLt = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                             event.getAxisValue(MotionEvent.AXIS_BRAKE));
            padRt = Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                             event.getAxisValue(MotionEvent.AXIS_GAS));
            sendPad();
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    private static float axis(MotionEvent e, int axis) {
        float v = e.getAxisValue(axis);
        return Math.abs(v) < 0.12f ? 0f : v;      // dead zone
    }

    private void sendPad() {
        if (shell.stream() != null && shell.stream().link().isConnected()) {
            shell.stream().link().sendPad(padLx, padLy, padRx, padRy, padLt, padRt, padButtons);
        }
    }
}
