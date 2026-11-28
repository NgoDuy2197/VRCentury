package com.dsoft.vrcentury;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.dsoft.vrcentury.gl.HeadTracker;
import com.dsoft.vrcentury.host.HostActivity;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Flat launcher: pick a mode, tune the lens, then put the phone in the headset.
 * Everything after this point is driven by the gaze cursor inside VR.
 *
 * Laid out entirely in code, on purpose - there is no XML layout in this project
 * and the palette lives in {@link Themes}, so a screen built from resources
 * could not follow the theme the headset uses. What that costs is a set of small
 * builders below (cards, pickers, switch rows); what it buys is one source of
 * colour for the launcher, the in-headset pages and the VR space alike.
 *
 * Anything that is a choice of one out of several is a PICKER - a row you tap to
 * get a list - not a strip of buttons. Ten space styles as ten buttons is a wall
 * of tiny text where nine of them are wrong.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1001;
    private static final int REQ_PICK_IMAGE = 1002;
    private static final int REQ_PICK_MODEL = 1003;
    private static final int COUNTDOWN_SECONDS = 3;

    /** Ready-made screen sizes; the number lands in the box so it can be tuned by hand. */
    private static final float[] SIZE_PRESETS = {70f, 90f, 120f, 160f, 220f};
    private static final String[] SIZE_NAMES = {"Làm việc", "Lớn", "Rạp phim", "IMAX", "Bao quanh"};

    /**
     * Independent switches, one per symptom - no guessing which combo it is.
     * The first two only touch the incoming picture (desktop stream, photo,
     * video); the rest touch the whole view.
     */
    private static final String[][] VIEW_FLAGS = {
            {"srcFlipX", "Ảnh: đảo trái - phải"},
            {"srcFlipY", "Ảnh: đảo trên - dưới"},
            {"flipX", "Cả màn: gương ngang"},
            {"flipY", "Cả màn: lật dọc"},
            {"swapEyes", "Đổi mắt trái / phải"},
            {"invertHead", "Điện thoại lật ngược"}
    };

    private static final String[] SPACE_STYLES = {
            "Lưới", "Trơn", "Sao đêm", "Rạp phim", "Dải ngang",
            "Tinh vân", "Hoàng hôn", "Sân bàn cờ", "Chân trời", "Neon dọc"
    };

    private static final String[] SELECT_MODES = {
            "Chạm màn hình điện thoại", "Nhìn giữ vào nút"
    };

    private Prefs prefs;
    private Themes.Theme th;
    private EditText hostField;
    private EditText spanField;
    private TextView spanLabel;

    private HeadTracker tracker;
    private TextView calibStatus;
    private TextView calibLive;
    private Button calibButton;
    private final android.os.Handler handler = new android.os.Handler();
    private Runnable liveUpdater;
    private int countdown = 0;

    /** Callback for a picker row. */
    private interface Pick { void on(int index); }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = new Prefs(this);
        th = Themes.byId(prefs.theme());
        tracker = new HeadTracker(this);
        tracker.loadCalibration(prefs.calibration());
        setContentView(buildUi());
        requestNeededPermissions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        tracker.start();
        startLiveReadout();
    }

    @Override
    protected void onPause() {
        tracker.stop();
        handler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    // ---- the screen ------------------------------------------------------

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(col(th.bg));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(18), dp(16), dp(28));
        scroll.addView(root);

        // ---- header ----
        root.addView(title("VR Century"));
        root.addView(subtitle("Chia đôi màn hình, bù méo thấu kính, xoay 360 độ theo đầu. "
                + "Chọn xong thì đặt điện thoại vào kính."));

        // ---- modes: the reason the screen exists, so it comes first ----
        LinearLayout modes = card("Chế độ");
        modes.addView(primaryButton("VR Browser / Standalone",
                () -> launch(Prefs.MODE_STANDALONE)));
        modes.addView(primaryButton("Kết nối máy tính (stream)", () -> launch(Prefs.MODE_PC)));
        modes.addView(primaryButton("Thư viện ảnh / video", () -> launch(Prefs.MODE_MEDIA)));
        modes.addView(ghostButton("Điện thoại này làm server (phát màn hình)",
                () -> startActivity(new Intent(this, HostActivity.class))));
        modes.addView(hint("Server trên điện thoại: máy này phát màn hình + tiếng của nó, "
                + "máy kia đeo kính và xem. Dùng khi không có máy tính."));
        root.addView(modes);

        // ---- look and feel ----
        LinearLayout looks = card("Giao diện");
        final String[] themeNames = new String[Themes.ALL.length];
        int themeIdx = 0;
        for (int i = 0; i < Themes.ALL.length; i++) {
            themeNames[i] = Themes.ALL[i].name;
            if (Themes.ALL[i].id.equals(th.id)) themeIdx = i;
        }
        looks.addView(pickerRow("Theme", themeNames, themeIdx, i -> {
            prefs.setTheme(Themes.ALL[i].id);
            recreate();                       // every colour on the screen changes
        }));
        looks.addView(pickerRow("Kiểu không gian trong kính", SPACE_STYLES,
                Math.max(0, Math.min(SPACE_STYLES.length - 1, prefs.spaceStyle())),
                i -> prefs.setI("spaceStyle", i)));
        looks.addView(hint("Theme đổi màu nút bấm ở đây, giao diện trong kính và cả màu không "
                + "gian VR. Mười kiểu không gian đều vẽ bằng code, không có tệp ảnh nào."));
        root.addView(looks);

        // ---- calibration ----
        LinearLayout calib = card("1. Căn chỉnh góc nhìn");
        calib.addView(hint("Chỉ cần HƯỚNG đúng: quay người về phía muốn thấy màn hình ảo, bấm "
                + "nút rồi giữ yên đến khi đếm xong. Nghiêng điện thoại bao nhiêu cũng không "
                + "ảnh hưởng - phương thẳng đứng luôn lấy theo trọng lực, nên quay ngang đầu là "
                + "panning ngang, không bao giờ bị xoay màn hình. Trong kính, cúi xuống chân "
                + "bấm \"Căn chỉnh sau 3s\" để đặt lại bất cứ lúc nào."));

        calibLive = new TextView(this);
        calibLive.setTextColor(col(th.dim));
        calibLive.setTextSize(13);
        calibLive.setPadding(0, dp(2), 0, dp(8));
        calibLive.setText("Cảm biến: đang chờ...");
        calib.addView(calibLive);

        calibButton = primaryButton("Căn chỉnh ngay (giữ yên " + COUNTDOWN_SECONDS + " giây)",
                this::startCalibration);
        calib.addView(calibButton);

        calibStatus = new TextView(this);
        calibStatus.setTextSize(14);
        calibStatus.setPadding(0, dp(8), 0, dp(6));
        calib.addView(calibStatus);
        updateCalibStatus();

        calib.addView(ghostButton("Xoá căn chỉnh", () -> {
            tracker.clearCalibration();
            prefs.clearCalibration();
            updateCalibStatus();
            toast("Đã xoá căn chỉnh");
        }));
        root.addView(calib);

        // ---- how a button gets pressed ----
        LinearLayout press = card("2. Cách bấm nút trong kính");
        press.addView(pickerRow("Cách bấm", SELECT_MODES, prefs.selectMode(),
                i -> prefs.setSelectMode(i)));
        press.addView(hint("Chạm màn hình: nhìn vào nút rồi chạm một cái vào mặt kính - nhanh, "
                + "không bao giờ bấm oan, và bấm được cả link trên trang web. "
                + "Nhìn giữ: nhìn nguyên vào nút cho đủ thời gian; chế độ này CHỈ bấm các nút "
                + "của ứng dụng, không tự bấm vào nội dung trang web. "
                + "Trong kính bấm Volume+ để đổi qua lại, Volume- để căn giữa lại."));
        root.addView(press);

        // ---- overlay files ----
        LinearLayout ov = card("3. Ảnh / GIF / mô hình 3D đè lên camera");
        ov.addView(hint("Thêm tệp rồi tích chọn cái nào sẽ dùng. Trong kính, hàng nút dưới chân "
                + "có nút \"Camera sau\": camera sau hiện lên cả màn hình và thứ đã tích nổi ở "
                + "chính giữa; nút \"Đổi hình đè\" chuyển sang cái kế tiếp.\n"
                + "Ảnh: PNG / JPG / GIF / WEBP - GIF chạy động, PNG giữ nền trong suốt.\n"
                + "Mô hình 3D: **.glb** (glTF 2.0) mang cả hình khối lẫn texture trong MỘT tệp - "
                + "nên dùng cái này. Tệp .fbx cũng có màu và texture, nhưng chỉ khi ảnh được "
                + "nhúng thẳng vào tệp (khi xuất nhớ chọn Embed Media). Tệp .obj cũng đọc được "
                + "nhưng không có vật liệu, chỉ hiện một màu theo theme. Mô hình tự quay chậm."));
        ov.addView(overlayPickRow());
        ov.addView(overlayList());
        root.addView(ov);

        // ---- pc ----
        LinearLayout pc = card("4. Máy tính");
        hostField = field("IP máy tính, ví dụ 192.168.1.10", prefs.pcHost(),
                InputType.TYPE_CLASS_TEXT);
        pc.addView(hostField);
        pc.addView(ghostButton("Lưu IP", () -> {
            prefs.setS("pcHost", hostField.getText().toString().trim());
            toast("Đã lưu");
        }));
        root.addView(pc);

        // ---- picture orientation ----
        LinearLayout flip = card("5. Chiều hình ảnh (khi hình bị ngược)");
        flip.addView(hint("Bật đúng công tắc theo đúng triệu chứng, mỗi cái chữa một kiểu. "
                + "Icon Windows ở góc TRÁI màn hình thật mà trong kính thấy bên PHẢI: Ảnh đảo "
                + "trái-phải. Hình máy tính lật ngược trên-dưới: Ảnh đảo trên-dưới. Hai cái này "
                + "chỉ đảo hình nhận vào, không đảo chữ và nút của app. Chữ của chính app đọc "
                + "ngược như soi gương: Cả màn gương ngang. Chiều sâu bị lộn (thấy lõm): Đổi "
                + "mắt. Đặt điện thoại úp ngược trong kính: Điện thoại lật ngược."));
        for (String[] f : VIEW_FLAGS) flip.addView(switchRow(f[1], f[0]));
        root.addView(flip);

        // ---- virtual screen size ----
        LinearLayout size = card("6. Độ to màn hình ảo");
        final String[] sizeLabels = new String[SIZE_PRESETS.length];
        for (int i = 0; i < SIZE_PRESETS.length; i++) {
            sizeLabels[i] = SIZE_NAMES[i] + " - " + (int) SIZE_PRESETS[i] + " độ";
        }
        int sizeIdx = 0;
        for (int i = 0; i < SIZE_PRESETS.length; i++) {
            if (Math.abs(prefs.panelSpan() - SIZE_PRESETS[i])
                    < Math.abs(prefs.panelSpan() - SIZE_PRESETS[sizeIdx])) sizeIdx = i;
        }
        size.addView(pickerRow("Cỡ sẵn", sizeLabels, sizeIdx, i -> {
            spanField.setText(fmt(SIZE_PRESETS[i]));
            applySpan(String.valueOf(SIZE_PRESETS[i]));
        }));
        spanField = field("độ rộng màn hình (30 - 320 độ)", fmt(prefs.panelSpan()),
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        size.addView(spanField);
        size.addView(ghostButton("Áp dụng độ to",
                () -> applySpan(spanField.getText().toString())));
        spanLabel = new TextView(this);
        spanLabel.setTextSize(13);
        spanLabel.setTextColor(col(th.dim));
        spanLabel.setPadding(0, dp(6), 0, 0);
        size.addView(spanLabel);
        updateSpanLabel(prefs.panelSpan());
        size.addView(pickerRow("Viền màn hình", Prefs.EDGE_NAMES, prefs.edgeStyle(),
                i -> prefs.setI("edgeStyle", i)));
        size.addView(sliderRow("Độ rộng viền mềm (theo chiều cao màn hình)", "edgeSoft", 1, 25,
                prefs.edgeSoft(), 0f, "%"));
        size.addView(hint("Viền áp cho màn hình máy tính, video, ảnh và trang web trong kính; "
                + "các bảng nút luôn giữ viền sắc. \"Mờ dần\" và \"Bo góc\" ăn vào mép hình, "
                + "\"Quầng sáng\" thì giữ nguyên hình và toả màu mép ra ngoài."));
        root.addView(size);

        // ---- optics ----
        LinearLayout optics = card("7. Quang học và thoải mái");
        optics.addView(sliderRow("Khoảng cách màn hình", "panelDist", 12, 120,
                prefs.panelDistance() * 10f, 0.1f, "x0,1 m"));
        optics.addView(sliderRow("IPD - khoảng cách hai mắt", "ipd", 52, 74,
                prefs.ipd() * 1000f, 0.001f, "mm"));
        optics.addView(sliderRow("Trường nhìn FOV", "fov", 60, 110, prefs.fovY(), 0f, "độ"));
        optics.addView(sliderRow("Méo ống kính k1", "k1", 0, 80,
                prefs.lensK1() * 100f, 0.01f, "x100"));
        optics.addView(sliderRow("Méo ống kính k2", "k2", 0, 60,
                prefs.lensK2() * 100f, 0.01f, "x100"));
        optics.addView(sliderRow("Tỷ lệ ảnh sau biến dạng", "lensScale", 50, 120,
                prefs.lensScale() * 100f, 0.01f, "x100"));
        optics.addView(sliderRow("Siêu lấy mẫu (nét hơn, nặng hơn)", "ss", 70, 180,
                prefs.superSample() * 100f, 0.01f, "x100"));
        optics.addView(sliderRow("Thời gian nhìn để bấm", "dwell", 500, 6000,
                prefs.dwellMs(), 0f, "ms"));
        optics.addView(sliderRow("Nghỉ giữa hai lần bấm", "dwellCool", 200, 3000,
                prefs.dwellCooldownMs(), 0f, "ms"));
        optics.addView(hint("Mặc định 2000 ms. Đồng hồ chỉ đếm lại khi mắt rời khỏi nút, rung "
                + "tay một chút không làm mất tiến trình. Sau mỗi lần bấm phải nhìn ra khỏi nút "
                + "đó mới bấm lại được."));
        optics.addView(ghostButton("Khôi phục thông số ống kính", () -> {
            prefs.resetOptics();
            recreate();
        }));
        root.addView(optics);

        // ---- stream ----
        LinearLayout stream = card("8. Stream từ máy tính");
        stream.addView(sliderRow("Chiều rộng stream", "streamW", 640, 2560,
                prefs.streamW(), 0f, "px"));
        stream.addView(sliderRow("Chiều cao stream", "streamH", 360, 1440,
                prefs.streamH(), 0f, "px"));
        stream.addView(sliderRow("FPS", "streamFps", 24, 90, prefs.streamFps(), 0f, "fps"));
        stream.addView(sliderRow("Bitrate", "streamMbps", 2, 40, prefs.streamMbps(), 0f, "Mbps"));
        root.addView(stream);

        root.addView(hint("Trong kính: Volume+ đổi cách bấm, Volume- căn giữa lại hướng nhìn. "
                + "Bảng điều khiển nằm chếch bên phải sau vai; danh sách tab nằm trên trần, "
                + "ngửa mặt lên là thấy; hàng nút chính ở dưới chân."));
        return scroll;
    }

    // ---- building blocks -------------------------------------------------

    private int col(String hex) { return Color.parseColor(hex); }

    /** Rounded rectangle, optionally outlined - the shape everything here uses. */
    private GradientDrawable rounded(int fill, int stroke, int strokeDp, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), stroke);
        return g;
    }

    /** Same, with a touch ripple, so a tap looks like a tap. */
    private Drawable tappable(int fill, int stroke, int strokeDp, int radiusDp) {
        GradientDrawable shape = rounded(fill, stroke, strokeDp, radiusDp);
        int ripple = (0x30 << 24) | (col(th.text) & 0xFFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(ripple), shape, null);
    }

    /** A section, as a panel with its heading inside it. */
    private LinearLayout card(String heading) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(rounded(col(th.panel), col(th.line), 1, 18));
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(7), 0, dp(7));
        box.setLayoutParams(lp);
        if (heading != null) box.addView(section(heading));
        return box;
    }

    private TextView title(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(30);
        t.setTextColor(col(th.accent));
        t.setLetterSpacing(0.01f);
        t.setPadding(dp(2), dp(6), 0, dp(2));
        return t;
    }

    private TextView subtitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setLineSpacing(dp(3), 1f);
        t.setTextColor(col(th.dim));
        t.setPadding(dp(2), 0, dp(2), dp(10));
        return t;
    }

    private TextView section(String s) {
        TextView t = new TextView(this);
        t.setText(s.toUpperCase(new Locale("vi")));
        t.setTextSize(12);
        t.setLetterSpacing(0.09f);
        t.setTextColor(col(th.dim));
        t.setPadding(0, dp(2), 0, dp(10));
        return t;
    }

    private TextView hint(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setLineSpacing(dp(3), 1f);
        t.setTextColor(col(th.dim));
        t.setPadding(0, dp(8), 0, dp(2));
        return t;
    }

    /** Text on an accent fill: white unless the accent itself is pale. */
    private int onAccent() {
        int c = col(th.accent);
        double lum = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0;
        return lum > 0.68 ? col(th.text) : Color.WHITE;
    }

    private Button baseButton(String label, Runnable action, int height) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setGravity(Gravity.CENTER);
        b.setElevation(0f);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(height));
        lp.setMargins(0, dp(5), 0, dp(5));
        b.setLayoutParams(lp);
        if (action != null) b.setOnClickListener(v -> action.run());
        return b;
    }

    /** The thing you are meant to press. */
    private Button primaryButton(String label, Runnable action) {
        Button b = baseButton(label, action, 56);
        b.setBackground(tappable(col(th.accent), col(th.accent), 0, 14));
        b.setTextColor(onAccent());
        return b;
    }

    /** Secondary action: outlined, quieter, same size target. */
    private Button ghostButton(String label, Runnable action) {
        Button b = baseButton(label, action, 50);
        b.setBackground(tappable(col(th.panel2), col(th.line), 1, 14));
        b.setTextColor(col(th.text));
        b.setTextSize(15);
        return b;
    }

    private EditText field(String hint, String value, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setInputType(inputType);
        e.setTextSize(16);
        e.setTextColor(col(th.text));
        e.setHintTextColor(col(th.dim));
        e.setBackground(rounded(col(th.panel2), col(th.line), 1, 14));
        e.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(5), 0, dp(5));
        e.setLayoutParams(lp);
        return e;
    }

    /**
     * One choice out of a list: a row showing the label and what is chosen, and a
     * tap opens the list itself. Ten space styles as ten buttons was a wall of
     * tiny text of which nine were the wrong answer.
     */
    private View pickerRow(final String label, final String[] options,
                           final int selected, final Pick pick) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(tappable(col(th.panel2), col(th.line), 1, 14));
        row.setPadding(dp(14), dp(11), dp(14), dp(11));
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(5), 0, dp(5));
        row.setLayoutParams(lp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView lab = new TextView(this);
        lab.setText(label);
        lab.setTextSize(12);
        lab.setTextColor(col(th.dim));
        texts.addView(lab);

        final TextView val = new TextView(this);
        val.setText(options.length == 0 ? "-"
                : options[Math.max(0, Math.min(options.length - 1, selected))]);
        val.setTextSize(17);
        val.setTextColor(col(th.text));
        val.setPadding(0, dp(2), 0, 0);
        texts.addView(val);

        TextView caret = new TextView(this);
        caret.setText("▾");
        caret.setTextSize(18);
        caret.setTextColor(col(th.accent));
        caret.setPadding(dp(10), 0, 0, 0);

        row.addView(texts);
        row.addView(caret);

        final int[] cur = {selected};
        row.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(label)
                .setSingleChoiceItems(options, cur[0], (d, which) -> {
                    d.dismiss();
                    cur[0] = which;
                    val.setText(options[which]);
                    pick.on(which);
                })
                .setNegativeButton("Đóng", null)
                .show());
        return row;
    }

    /**
     * An on/off setting as a row with a pill on the right. Flips in place: the
     * old buttons called recreate() on every tap, which rebuilt the whole screen
     * and threw you back to the top of it.
     */
    private View switchRow(final String label, final String key) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(tappable(col(th.panel2), col(th.line), 1, 14));
        row.setPadding(dp(14), dp(12), dp(12), dp(12));
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        row.setLayoutParams(lp);

        TextView lab = new TextView(this);
        lab.setText(label);
        lab.setTextSize(15);
        lab.setTextColor(col(th.text));
        lab.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(lab);

        final TextView pill = new TextView(this);
        pill.setTextSize(13);
        pill.setPadding(dp(14), dp(6), dp(14), dp(6));
        row.addView(pill);

        final Runnable paint = () -> {
            boolean on = prefs.b(key, false);
            pill.setText(on ? "BẬT" : "TẮT");
            pill.setTextColor(on ? onAccent() : col(th.dim));
            pill.setBackground(rounded(on ? col(th.accent) : col(th.panel),
                    col(th.line), 1, 999));
        };
        paint.run();
        row.setOnClickListener(v -> {
            prefs.setB(key, !prefs.b(key, false));
            paint.run();
        });
        return row;
    }

    /**
     * A slider with its value on the right. Stores value * scale, or the raw
     * integer when scale is 0.
     */
    private View sliderRow(final String label, final String key, final int min, final int max,
                           float current, final float scale, final String unit) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(6), 0, dp(2));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView lab = new TextView(this);
        lab.setText(label);
        lab.setTextSize(14);
        lab.setTextColor(col(th.text));
        lab.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(lab);

        final TextView val = new TextView(this);
        val.setTextSize(14);
        val.setTextColor(col(th.accent));
        head.addView(val);

        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        int cur = Math.max(min, Math.min(max, Math.round(current)));
        bar.setProgress(cur - min);
        val.setText(cur + (unit.isEmpty() ? "" : " " + unit));
        bar.setProgressTintList(ColorStateList.valueOf(col(th.accent)));
        bar.setThumbTintList(ColorStateList.valueOf(col(th.accent)));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(col(th.line)));

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                int value = p + min;
                val.setText(value + (unit.isEmpty() ? "" : " " + unit));
                if (scale > 0f) prefs.setF(key, value * scale);
                else prefs.setI(key, value);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) { }
        });

        box.addView(head);
        box.addView(bar);
        return box;
    }

    /** Stores the typed screen width, clamped to what the panel geometry can draw. */
    private void applySpan(String text) {
        float v;
        try {
            v = Float.parseFloat(text.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            toast("Nhập một con số, ví dụ 120");
            return;
        }
        float clamped = Math.max(30f, Math.min(320f, v));
        prefs.setF("panelSpan", clamped);
        spanField.setText(fmt(clamped));
        updateSpanLabel(clamped);
        toast("Độ to màn hình: " + fmt(clamped) + " độ");
    }

    private void updateSpanLabel(float deg) {
        if (spanLabel == null) return;
        String feel;
        if (deg < 85f) feel = "như màn hình máy tính trước mặt";
        else if (deg < 115f) feel = "như TV lớn trong phòng khách";
        else if (deg < 150f) feel = "như màn hình rạp phim";
        else if (deg < 200f) feel = "như màn hình IMAX cong";
        else feel = "bao quanh gần hết tầm nhìn";
        spanLabel.setText("Đang dùng " + fmt(deg) + " độ - " + feel
                + ". Trong kính có nút \"Cỡ màn hình\" ở hàng nút dưới chân để đổi nhanh.");
    }

    private static String fmt(float v) {
        return v == Math.round(v) ? String.valueOf(Math.round(v))
                                  : String.format(Locale.US, "%.1f", v);
    }

    // ---- overlay list ----------------------------------------------------

    private View overlayPickRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(pickButton("Thêm ảnh / GIF", REQ_PICK_IMAGE));
        row.addView(pickButton("Thêm mô hình 3D (.glb/.fbx/.obj)", REQ_PICK_MODEL));
        return row;
    }

    private Button pickButton(String label, final int req) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(col(th.text));
        b.setElevation(0f);
        b.setStateListAnimator(null);
        b.setBackground(tappable(col(th.panel2), col(th.line), 1, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        lp.setMargins(0, dp(6), dp(8), dp(6));
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> pickOverlay(req));
        return b;
    }

    /**
     * One row per file: a wide row that ticks it on or off, and a narrow one that
     * forgets it. No dialogs - a list this short does not need them.
     */
    private View overlayList() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        final List<Overlays.Item> items = Overlays.load(prefs);
        if (items.isEmpty()) {
            box.addView(hint("Chưa thêm tệp nào."));
            return box;
        }

        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            final Overlays.Item it = items.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMargins(0, dp(4), 0, dp(4));
            row.setLayoutParams(rlp);

            LinearLayout tick = new LinearLayout(this);
            tick.setOrientation(LinearLayout.HORIZONTAL);
            tick.setGravity(Gravity.CENTER_VERTICAL);
            tick.setBackground(tappable(it.on ? col(th.accent) : col(th.panel2),
                    col(th.line), 1, 14));
            tick.setPadding(dp(12), dp(12), dp(12), dp(12));
            tick.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView mark = new TextView(this);
            mark.setText(it.on ? "☑" : "☐");
            mark.setTextSize(18);
            mark.setTextColor(it.on ? onAccent() : col(th.dim));
            mark.setPadding(0, 0, dp(10), 0);
            tick.addView(mark);

            TextView name = new TextView(this);
            name.setText(it.name);
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            name.setTextColor(it.on ? onAccent() : col(th.dim));
            name.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            tick.addView(name);

            TextView kind = new TextView(this);
            kind.setText(it.isModel() ? "3D" : "ảnh");
            kind.setTextSize(12);
            kind.setTextColor(it.on ? onAccent() : col(th.dim));
            kind.setPadding(dp(8), 0, 0, 0);
            tick.addView(kind);

            tick.setOnClickListener(v -> {
                List<Overlays.Item> cur = Overlays.load(prefs);
                if (idx < cur.size()) {
                    cur.get(idx).on = !cur.get(idx).on;
                    Overlays.save(prefs, cur);
                }
                recreate();
            });
            row.addView(tick);

            TextView del = new TextView(this);
            del.setText("Xoá");
            del.setTextSize(14);
            del.setGravity(Gravity.CENTER);
            del.setTextColor(col(th.danger));
            del.setBackground(tappable(col(th.panel), col(th.line), 1, 14));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(72), dp(48));
            dlp.setMargins(dp(8), 0, 0, 0);
            del.setLayoutParams(dlp);
            del.setOnClickListener(v -> {
                List<Overlays.Item> cur = Overlays.load(prefs);
                if (idx < cur.size()) {
                    Overlays.Item gone = cur.remove(idx);
                    Overlays.save(prefs, cur);
                    releaseUri(gone.uri);
                }
                recreate();
            });
            row.addView(del);
            box.addView(row);
        }
        return box;
    }

    private void pickOverlay(int req) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        // Neither .obj nor .fbx has a registered MIME type on most devices, so
        // the model picker has to offer everything and check the name afterwards.
        i.setType(req == REQ_PICK_MODEL ? "*/*" : "image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, req);
        } catch (Exception e) {
            toast("Không mở được bộ chọn tệp");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if ((req != REQ_PICK_IMAGE && req != REQ_PICK_MODEL) || res != RESULT_OK || data == null) {
            return;
        }

        List<android.net.Uri> picked = new ArrayList<>();
        if (data.getClipData() != null) {
            int n = data.getClipData().getItemCount();
            for (int i = 0; i < n; i++) picked.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            picked.add(data.getData());
        }

        List<Overlays.Item> items = Overlays.load(prefs);
        int added = 0;
        for (android.net.Uri u : picked) {
            if (u == null) continue;
            // Without this the URI dies with the activity and the overlay is
            // unreadable the next time the app starts.
            try {
                getContentResolver().takePersistableUriPermission(
                        u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }

            String uri = u.toString();
            boolean dup = false;
            for (Overlays.Item o : items) if (uri.equals(o.uri)) dup = true;
            if (dup) continue;

            String mime = getContentResolver().getType(u);
            boolean isImage = mime != null && mime.startsWith("image/");
            Overlays.Item it = new Overlays.Item();
            it.uri = uri;
            it.name = displayName(u);
            it.kind = (req == REQ_PICK_MODEL && !isImage)
                    ? Overlays.KIND_MODEL
                    : Overlays.guessKind(mime, it.name);
            it.on = true;
            items.add(it);
            added++;
        }
        Overlays.save(prefs, items);
        toast(added > 0 ? ("Đã thêm " + added + " tệp") : "Không thêm gì mới");
        recreate();
    }

    private String displayName(android.net.Uri u) {
        String[] cols = {android.provider.OpenableColumns.DISPLAY_NAME};
        try (android.database.Cursor c = getContentResolver().query(u, cols, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) { }
        String last = u.getLastPathSegment();
        return last == null ? "tệp" : last;
    }

    private void releaseUri(String uri) {
        try {
            getContentResolver().releasePersistableUriPermission(
                    android.net.Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) { }
    }

    // ---- calibration -----------------------------------------------------

    /** Live yaw/pitch so it is obvious whether the sensor is actually alive. */
    private void startLiveReadout() {
        liveUpdater = new Runnable() {
            @Override public void run() {
                if (calibLive != null) {
                    if (!tracker.available()) {
                        calibLive.setText("Cảm biến: máy này không có cảm biến xoay");
                    } else if (!tracker.hasData()) {
                        calibLive.setText("Cảm biến: đang chờ dữ liệu...");
                    } else if (countdown > 0) {
                        calibLive.setText("GIỮ YÊN... " + countdown);
                    } else {
                        // yaw()/pitch() update on every sensor sample; the
                        // "relative" pair only moves while a renderer is
                        // pulling view matrices, so here it would read 0/0.
                        calibLive.setText(String.format(Locale.US,
                                "Cảm biến OK - hướng hiện tại: %.0f độ ngang, %.0f độ dọc",
                                tracker.yaw(), tracker.pitch()));
                    }
                }
                handler.postDelayed(this, 200);
            }
        };
        handler.post(liveUpdater);
    }

    private void startCalibration() {
        if (!tracker.available()) {
            toast("Máy không có cảm biến xoay, không căn chỉnh được");
            return;
        }
        if (countdown > 0) return;
        countdown = COUNTDOWN_SECONDS;
        calibButton.setEnabled(false);
        tickCalibration();
    }

    private void tickCalibration() {
        calibButton.setText("GIỮ YÊN... " + countdown);
        handler.postDelayed(() -> {
            countdown--;
            if (countdown > 0) {
                tickCalibration();
                return;
            }
            tracker.calibrate();
            String data = tracker.saveCalibration();
            if (data.isEmpty()) {
                toast("Chưa có dữ liệu cảm biến, thử lại");
            } else {
                prefs.setCalibration(data);
                prefs.setCalibratedAt(System.currentTimeMillis());
                toast("Đã căn chỉnh xong");
            }
            calibButton.setEnabled(true);
            calibButton.setText("Căn chỉnh ngay (giữ yên " + COUNTDOWN_SECONDS + " giây)");
            updateCalibStatus();
        }, 1000);
    }

    private void updateCalibStatus() {
        long at = prefs.calibratedAt();
        if (at <= 0 || prefs.calibration().isEmpty()) {
            calibStatus.setTextColor(Color.parseColor("#FF9F43"));
            calibStatus.setText("Chưa căn chỉnh - vào VR có thể bị lệch hướng. Bấm nút trên.");
        } else {
            calibStatus.setTextColor(col(th.accent2));
            calibStatus.setText("Đã căn chỉnh lúc "
                    + new SimpleDateFormat("HH:mm dd/MM", Locale.US).format(new Date(at)));
        }
    }

    // ---- actions ---------------------------------------------------------

    private void launch(String mode) {
        if (Prefs.MODE_PC.equals(mode)) {
            String h = hostField.getText().toString().trim();
            if (!h.isEmpty()) prefs.setS("pcHost", h);
            if (prefs.pcHost().isEmpty()) {
                toast("Nhập IP máy tính trước");
                return;
            }
        }
        prefs.setS("mode", mode);
        Intent i = new Intent(this, VrActivity.class);
        i.putExtra("mode", mode);
        startActivity(i);
    }

    private void requestNeededPermissions() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.CAMERA);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.READ_MEDIA_IMAGES);
            }
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.READ_MEDIA_VIDEO);
            }
        } else if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
