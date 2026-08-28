package com.dsoft.vrcentury.host;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import com.dsoft.vrcentury.MainActivity;
import com.dsoft.vrcentury.R;

/**
 * Keeps the phone-side server alive while the user is elsewhere in the system.
 *
 * MediaProjection may only run inside a foreground service of type
 * {@code mediaProjection}, and the notification has to be up BEFORE the
 * projection is created - so {@link #onStartCommand} does exactly that, in that
 * order, and only then hands the projection to {@link PhoneHost}.
 */
public class HostService extends Service {

    private static final String TAG = "HostService";

    public static final String ACTION_START = "com.dsoft.vrcentury.host.START";
    public static final String ACTION_STOP = "com.dsoft.vrcentury.host.STOP";

    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_MAX_W = "maxW";
    public static final String EXTRA_MAX_H = "maxH";
    public static final String EXTRA_FPS = "fps";
    public static final String EXTRA_MBPS = "mbps";
    public static final String EXTRA_AUDIO = "audio";

    private static final String CHANNEL_ID = "vrcentury_host";
    private static final int NOTIFICATION_ID = 4711;

    /** The activity watches the running service through this, no binding needed. */
    public interface Watcher { void onHostState(String status, int clients); }

    private static volatile HostService instance;
    private static volatile Watcher watcher;

    public static boolean isRunning() {
        HostService s = instance;
        return s != null && s.host != null && s.host.isRunning();
    }

    public static String status() {
        HostService s = instance;
        return s == null || s.host == null ? "" : s.host.status();
    }

    public static int clients() {
        HostService s = instance;
        return s == null || s.host == null ? 0 : s.host.clientCount();
    }

    public static String streamInfo() {
        HostService s = instance;
        return s == null || s.host == null ? "" : s.host.streamInfo();
    }

    public static void setWatcher(Watcher w) { watcher = w; }

    private MediaProjection projection;
    private PhoneHost host;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopEverything();
            return START_NOT_STICKY;
        }
        if (host != null) return START_STICKY;              // already serving

        instance = this;
        startForegroundNow("dang khoi dong...");

        int code = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        if (data == null) {
            Log.w(TAG, "no projection permission in the intent");
            stopEverything();
            return START_NOT_STICKY;
        }

        MediaProjectionManager mgr =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mgr == null ? null : mgr.getMediaProjection(code, data);
        if (projection == null) {
            Log.w(TAG, "media projection refused");
            stopEverything();
            return START_NOT_STICKY;
        }
        // Required from Android 14 on, and useful everywhere: the user can stop
        // the capture from the system UI, and then this service must go too.
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(HostService.this::stopEverything); }
        }, main);

        PhoneHost.Config cfg = new PhoneHost.Config();
        cfg.port = intent.getIntExtra(EXTRA_PORT, PhoneHost.DEFAULT_PORT);
        cfg.maxW = intent.getIntExtra(EXTRA_MAX_W, 1280);
        cfg.maxH = intent.getIntExtra(EXTRA_MAX_H, 720);
        cfg.fps = intent.getIntExtra(EXTRA_FPS, 30);
        cfg.mbps = intent.getIntExtra(EXTRA_MBPS, 8);
        cfg.audioMode = intent.getIntExtra(EXTRA_AUDIO, PhoneHost.AUDIO_INTERNAL);
        cfg.name = Build.MODEL;

        host = new PhoneHost(this, projection, cfg);
        host.setListener((status, clients) -> {
            updateNotification(status);
            Watcher w = watcher;
            if (w != null) main.post(() -> w.onHostState(status, clients));
        });
        try {
            host.start();
        } catch (Exception e) {
            Log.e(TAG, "host failed to start", e);
            updateNotification("loi: " + e.getMessage());
            Watcher w = watcher;
            if (w != null) main.post(() -> w.onHostState("loi: " + e.getMessage(), 0));
            stopEverything();
            return START_NOT_STICKY;
        }
        acquireLocks();
        return START_STICKY;
    }

    private void stopEverything() {
        if (host != null) { host.stop(); host = null; }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) { }
            projection = null;
        }
        releaseLocks();
        Watcher w = watcher;
        if (w != null) main.post(() -> w.onHostState("da dung", 0));
        instance = null;
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (host != null) { host.stop(); host = null; }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) { }
            projection = null;
        }
        releaseLocks();
        instance = null;
        super.onDestroy();
    }

    // ---- notification ------------------------------------------------------

    private void startForegroundNow(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                        "VR Century - phat man hinh", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), flags);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, HostService.class).setAction(ACTION_STOP), flags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("VR Century - dang lam server")
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Dung", stop).build())
                .build();
    }

    // ---- keep the radio and the CPU awake ----------------------------------

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vrcentury:host");
                wakeLock.acquire();
            }
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vrcentury:host");
                wifiLock.acquire();
                // Without this some phones drop the UDP broadcast used for discovery.
                multicastLock = wm.createMulticastLock("vrcentury:discovery");
                multicastLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "locks failed: " + e);
        }
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Exception ignored) { }
        wakeLock = null; wifiLock = null; multicastLock = null;
    }
}
