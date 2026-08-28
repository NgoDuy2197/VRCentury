package com.dsoft.vrcentury.host;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.dsoft.vrcentury.Prefs;
import com.dsoft.vrcentury.Themes;

import java.util.List;

/**
 * "This phone is the server" screen: mirrors the phone's screen (and its sound)
 * to any other VR Century client on the same Wi-Fi, using the same protocol as
 * the desktop server. Useful when there is no PC around - one phone plays, the
 * other one watches inside the headset.
 */
public class HostActivity extends Activity {

    private static final int REQ_PROJECTION = 2001;
    private static final int REQ_PERMS = 2002;

    private static final int[][] SIZES = {
            {854, 480}, {1280, 720}, {1600, 900}, {1920, 1080}
    };

    private Prefs prefs;
    private Themes.Theme th;

    private TextView statusView, ipView, infoView;
    private Button startButton, stopButton;
    private EditText portField;
    private final Handler handler = new Handler();
    private Runnable poller;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = new Prefs(this);
        th = Themes.byId(prefs.theme());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(buildUi());
        HostService.setWatcher((status, clients) -> refresh());
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        poller = new Runnable() {
            @Override public void run() {
                refresh();
                handler.postDelayed(this, 900);
            }
        };
        handler.post(poller);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        HostService.setWatcher(null);
        super.onDestroy();
    }

    // ---- ui ----------------------------------------------------------------

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.parseColor(th.bg));
        scroll.addView(root);

        root.addView(title("DIEN THOAI LAM SERVER"));
        root.addView(hint("May nay se phat man hinh + tieng cua chinh no ra mang Wi-Fi. "
                + "May kia mo VR Century, chon 'Ket noi may tinh (stream)' va nhap dia chi IP "
                + "hien ben duoi (hoac bam 'Tim may tinh trong mang' de tu do ra)."));

        statusView = new TextView(this);
        statusView.setTextSize(17);
        statusView.setTextColor(Color.parseColor(th.accent));
        statusView.setPadding(0, dp(10), 0, dp(4));
        root.addView(statusView);

        ipView = new TextView(this);
        ipView.setTextSize(20);
        ipView.setTextColor(Color.parseColor(th.text));
        ipView.setPadding(0, dp(4), 0, dp(4));
        root.addView(ipView);

        infoView = new TextView(this);
        infoView.setTextSize(13);
        infoView.setTextColor(Color.parseColor(th.dim));
        infoView.setPadding(0, dp(2), 0, dp(8));
        root.addView(infoView);

        startButton = bigButton("BẮT ĐẦU PHÁT", this::requestProjection);
        root.addView(startButton);
        stopButton = bigButton("DỪNG PHÁT", this::stopHost);
        root.addView(stopButton);

        root.addView(section("Chat luong"));
        root.addView(hint("Do phan giai la muc TOI DA; may xem se xin kich thuoc cua no va "
                + "server cat bot cho vua muc nay."));
        root.addView(sizeRow());
        root.addView(slider("FPS tối đa", "hostFps", 15, 60, prefs.hostFps()));
        root.addView(slider("Bitrate tối đa (Mbps)", "hostMbps", 1, 20, prefs.hostMbps()));

        root.addView(section("Âm thanh"));
        root.addView(audioRow());
        root.addView(hint("Trong may = thu tieng dang phat tren may nay (can Android 10+, va chi "
                + "bat duoc nhung app cho phep ghi lai tieng cua chung). "
                + "Micro = thu tieng ngoai qua micro."));

        root.addView(section("Cổng mạng"));
        portField = new EditText(this);
        portField.setText(String.valueOf(prefs.hostPort()));
        portField.setInputType(InputType.TYPE_CLASS_NUMBER);
        portField.setTextColor(Color.parseColor(th.text));
        root.addView(portField);
        root.addView(smallButton("Lưu cổng", () -> {
            int p = parseInt(portField.getText().toString(), PhoneHost.DEFAULT_PORT);
            prefs.setI("hostPort", Math.max(1024, Math.min(65535, p)));
            toast("Da luu cong " + prefs.hostPort());
        }));

        root.addView(hint("Luu y: Android khong cho app dieu khien chuot/ban phim cua may khac, "
                + "nen o che do nay may xem chi NHIN, khong bam duoc vao man hinh may phat. "
                + "Man hinh may phat phai dang bat thi moi co hinh de quay."));
        return scroll;
    }

    private View sizeRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (final int[] size : SIZES) {
            Button b = new Button(this);
            b.setText(size[1] + "p");
            b.setAllCaps(false);
            b.setTextSize(14);
            b.setTextColor(Color.parseColor(th.text));
            boolean on = prefs.hostMaxW() == size[0] && prefs.hostMaxH() == size[1];
            b.setBackgroundColor(Color.parseColor(on ? th.accent : th.panel2));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
            lp.setMargins(dp(2), dp(4), dp(2), dp(4));
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                prefs.setI("hostMaxW", size[0]);
                prefs.setI("hostMaxH", size[1]);
                recreate();
            });
            row.addView(b);
        }
        return row;
    }

    private View audioRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"Tat", "Trong may", "Micro"};
        int[] modes = {PhoneHost.AUDIO_OFF, PhoneHost.AUDIO_INTERNAL, PhoneHost.AUDIO_MIC};
        for (int i = 0; i < names.length; i++) {
            final int mode = modes[i];
            Button b = new Button(this);
            b.setText(names[i]);
            b.setAllCaps(false);
            b.setTextSize(14);
            b.setTextColor(Color.parseColor(th.text));
            b.setBackgroundColor(Color.parseColor(prefs.hostAudio() == mode ? th.accent : th.panel2));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
            lp.setMargins(dp(2), dp(4), dp(2), dp(4));
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                prefs.setI("hostAudio", mode);
                recreate();
            });
            row.addView(b);
        }
        return row;
    }

    // ---- actions -----------------------------------------------------------

    private void requestProjection() {
        if (HostService.isRunning()) {
            toast("Dang phat roi");
            return;
        }
        if (!ensurePermissions()) return;
        MediaProjectionManager mgr =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mgr == null) {
            toast("May nay khong ho tro quay man hinh");
            return;
        }
        startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJECTION);
    }

    /** Notifications carry the foreground service; the mic path also needs RECORD_AUDIO. */
    private boolean ensurePermissions() {
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (prefs.hostAudio() != PhoneHost.AUDIO_OFF
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (need.isEmpty()) return true;
        requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (req == REQ_PERMS) requestProjection();
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        if (req != REQ_PROJECTION) {
            super.onActivityResult(req, result, data);
            return;
        }
        if (result != RESULT_OK || data == null) {
            toast("Ban da tu choi quyen quay man hinh");
            return;
        }
        int port = parseInt(portField.getText().toString(), prefs.hostPort());
        prefs.setI("hostPort", Math.max(1024, Math.min(65535, port)));

        Intent svc = new Intent(this, HostService.class)
                .setAction(HostService.ACTION_START)
                .putExtra(HostService.EXTRA_RESULT_CODE, result)
                .putExtra(HostService.EXTRA_RESULT_DATA, data)
                .putExtra(HostService.EXTRA_PORT, prefs.hostPort())
                .putExtra(HostService.EXTRA_MAX_W, prefs.hostMaxW())
                .putExtra(HostService.EXTRA_MAX_H, prefs.hostMaxH())
                .putExtra(HostService.EXTRA_FPS, prefs.hostFps())
                .putExtra(HostService.EXTRA_MBPS, prefs.hostMbps())
                .putExtra(HostService.EXTRA_AUDIO, prefs.hostAudio());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);
        refresh();
    }

    private void stopHost() {
        startService(new Intent(this, HostService.class).setAction(HostService.ACTION_STOP));
        handler.postDelayed(this::refresh, 300);
    }

    private void refresh() {
        boolean on = HostService.isRunning();
        startButton.setEnabled(!on);
        stopButton.setEnabled(on);
        startButton.setBackgroundColor(Color.parseColor(on ? th.panel : th.panel2));
        stopButton.setBackgroundColor(Color.parseColor(on ? th.panel2 : th.panel));

        String st = HostService.status();
        statusView.setText(on
                ? "DANG PHAT - " + st + " (" + HostService.clients() + " may dang xem)"
                : "Chua phat" + (st.isEmpty() ? "" : " - " + st));
        statusView.setTextColor(Color.parseColor(on ? th.accent2 : th.dim));

        List<String> ips = PhoneHost.localIps();
        StringBuilder sb = new StringBuilder();
        if (ips.isEmpty()) {
            sb.append("Chua co dia chi IP - hay bat Wi-Fi hoac phat hotspot");
        } else {
            for (String ip : ips) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(ip).append(':').append(prefs.hostPort());
            }
        }
        ipView.setText(sb.toString());

        String info = HostService.streamInfo();
        infoView.setText(info.isEmpty()
                ? ("Toi da " + prefs.hostMaxW() + "x" + prefs.hostMaxH()
                   + " @" + prefs.hostFps() + "fps, " + prefs.hostMbps() + " Mbps")
                : ("Dang phat: " + info));
    }

    // ---- widgets (same flat style as the launcher) -------------------------

    private TextView title(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(26);
        t.setTextColor(Color.parseColor(th.accent));
        t.setPadding(0, dp(8), 0, dp(4));
        return t;
    }

    private TextView section(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(17);
        t.setTextColor(Color.parseColor(th.text));
        t.setPadding(0, dp(22), 0, dp(6));
        return t;
    }

    private TextView hint(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setTextColor(Color.parseColor(th.dim));
        t.setPadding(0, dp(4), 0, dp(8));
        return t;
    }

    private Button bigButton(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(17);
        b.setTextColor(Color.parseColor(th.text));
        b.setBackgroundColor(Color.parseColor(th.panel2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
        lp.setMargins(0, dp(6), 0, dp(6));
        b.setLayoutParams(lp);
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private Button smallButton(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(th.accent));
        b.setBackgroundColor(Color.parseColor(th.panel));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private View slider(String label, String key, int min, int max, int current) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(this);
        tv.setTextColor(Color.parseColor(th.dim));
        tv.setTextSize(13);
        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        int cur = Math.max(min, Math.min(max, current));
        bar.setProgress(cur - min);
        tv.setText(label + ":  " + cur);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                int value = p + min;
                tv.setText(label + ":  " + value);
                prefs.setI(key, value);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) { }
        });
        box.addView(tv);
        box.addView(bar);
        return box;
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
