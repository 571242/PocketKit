package cn.xianhua.pocketkit.device;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.Locale;

/**
 * 072 尺子（含贴边全屏直尺、卡片/硬币/自定义竖直校准与量角器模式）。
 *
 * 事实边界（文案不得夸大）：
 * 1. DisplayMetrics.ydpi 只是系统给出的估计值，不保证是真实物理点距，首次使用建议用银行卡
 *    （ISO/IEC 7810 ID-1，长边 85.60 mm）、常见硬币或自定义已知长度实测校准；已保存的校准值必须保留，不被硬件估计值覆盖。
 * 2. 屏幕刻度只能贴到「应用可见显示区」的边界。带圆角/刘海的机型，显示区边界并不等于外壳或玻璃边缘，
 *    所以读数含义是「显示区内的长度」，靠边对齐时请让物体贴住刻度起点，而不是机身外沿。
 * 3. 校准做成竖直两参照线（间距等于所选参照物长度）的全屏模式：
 *    把参照物平放并竖直对齐两线。绝不把超宽/超高参考框缩放到 fit 来冒充物理尺度。
 */
public final class RulerTool {

    private static final String PREF_NAME = "pocketkit_ruler";
    private static final String KEY_PX_PER_MM = "px_per_mm";
    private static final String KEY_CALIBRATED = "calibrated";
    private static final String KEY_REFERENCE_ID = "reference_id";
    private static final String KEY_RIGHT_EDGE = "right_edge";
    private static final String KEY_CUSTOM_MM = "custom_reference_mm";
    private static final String KEY_SCALE_MODE = "scale_mode";
    private static final String KEY_CALIPER_MODE = "caliper_mode";

    static final float MM_PER_INCH = 25.4f;

    private static final float MIN_PX_PER_MM = SensorMath.RULER_MIN_PX_PER_MM;
    private static final float MAX_PX_PER_MM = SensorMath.RULER_MAX_PX_PER_MM;

    private static final String PRESET_ID_CARD = "card";
    private static final String PRESET_ID_CUSTOM = "custom";
    private static final String PRESET_ID_MANUAL = "manual";

    // 标准银行卡物理尺寸（ISO/IEC 7810 ID-1）作为默认参照物
    private static final float DEFAULT_CARD_MM = 85.60f;
    private static final float DEFAULT_CUSTOM_MM = 50.0f;

    /** 校准参照物预设（卡片、常见硬币及自定义）。 */
    static final class CalibrationPreset {
        final String id;
        final String chipLabel;
        final String displayLabel;
        final float lengthMm;

        CalibrationPreset(String id, String chipLabel, String displayLabel, float lengthMm) {
            this.id = id;
            this.chipLabel = chipLabel;
            this.displayLabel = displayLabel;
            this.lengthMm = lengthMm;
        }

        boolean isCustom() {
            return PRESET_ID_CUSTOM.equals(id);
        }
    }

    private static final CalibrationPreset[] PRESETS = {
            new CalibrationPreset(PRESET_ID_CARD, "ISO卡 85.6", "ISO 银行卡 (85.60 mm)", DEFAULT_CARD_MM),
            new CalibrationPreset("rmb_1", "RMB 1元 25.0", "RMB 1元 (25.00 mm)", 25.00f),
            new CalibrationPreset("rmb_5jiao", "RMB 5角 20.5", "RMB 5角 (20.50 mm)", 20.50f),
            new CalibrationPreset("rmb_1jiao", "RMB 1角 19.0", "RMB 1角 (19.00 mm)", 19.00f),
            new CalibrationPreset("us_quarter", "US 25¢ 24.26", "US Quarter (24.26 mm)", 24.26f),
            new CalibrationPreset("eur_1", "EUR 1€ 23.25", "EUR 1€ (23.25 mm)", 23.25f),
            new CalibrationPreset(PRESET_ID_CUSTOM, "自定义", "自定义", -1f)
    };

    /** 刻度模式：公制（cm/mm）、英制（in，1/16" 细分）、双边（左 cm/mm + 右 in）。 */
    enum ScaleMode {
        METRIC("metric", "刻度: cm/mm"),
        IMPERIAL("imperial", "刻度: in"),
        DUAL("dual", "刻度: cm+in");

        final String prefValue;
        final String buttonLabel;

        ScaleMode(String prefValue, String buttonLabel) {
            this.prefValue = prefValue;
            this.buttonLabel = buttonLabel;
        }

        ScaleMode next() {
            ScaleMode[] all = values();
            return all[(ordinal() + 1) % all.length];
        }

        static ScaleMode fromPref(String value) {
            if (value == null) return METRIC;
            for (ScaleMode mode : values()) {
                if (mode.prefValue.equalsIgnoreCase(value.trim())) {
                    return mode;
                }
            }
            return METRIC;
        }
    }

    private RulerTool() {
    }

    public static boolean supports(String id) {
        return "072".equals(id);
    }

    public static String limitation(String id) {
        return "072".equals(id)
                ? "刻度按每毫米像素数换算；系统上报的 ydpi 只是估计值，建议用银行卡、硬币或自定义长度实测校准并保存。"
                : "";
    }

    /** 读取硬件报告的默认竖向每毫米像素数（基于 ydpi 估计值，超界时回退 densityDpi 或 160）。 */
    public static float detectHardwarePxPerMm(Context context) {
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        return SensorMath.hardwarePxPerMm(dm.ydpi, dm.densityDpi);
    }

    private static CalibrationPreset findPreset(String id) {
        if (id != null) {
            for (CalibrationPreset p : PRESETS) {
                if (p.id.equals(id)) {
                    return p;
                }
            }
        }
        return PRESETS[0];
    }

    private static String referenceLabelFor(String refId, float customMm) {
        if (PRESET_ID_CUSTOM.equals(refId)) {
            float mm = SensorMath.isValidCustomReferenceMm(customMm) ? customMm : DEFAULT_CUSTOM_MM;
            return String.format(Locale.US, "自定义 (%.2f mm)", mm);
        }
        if (PRESET_ID_MANUAL.equals(refId)) {
            return "手动微调";
        }
        if (refId == null || refId.isEmpty()) {
            return "已保存校准";
        }
        for (CalibrationPreset p : PRESETS) {
            if (p.id.equals(refId)) {
                return p.displayLabel;
            }
        }
        return refId;
    }

    public static void build(Ui ui) {
        final Activity act = ui.activity();
        final SharedPreferences sp = act.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        final float hwDefault = detectHardwarePxPerMm(act);
        final boolean hasStoredPx = sp.contains(KEY_PX_PER_MM);
        final float stored = sp.getFloat(KEY_PX_PER_MM, hwDefault);
        final float[] pxPerMm = { clampPxPerMm(stored) };
        final boolean[] calibrated = {
                sp.contains(KEY_CALIBRATED)
                        ? sp.getBoolean(KEY_CALIBRATED, false)
                        : SensorMath.inferLegacyCalibrated(hasStoredPx, pxPerMm[0], hwDefault)
        };
        final String[] referenceId = { sp.getString(KEY_REFERENCE_ID, "") };
        final float savedCustom = sp.getFloat(KEY_CUSTOM_MM, DEFAULT_CUSTOM_MM);
        final float[] customMm = { SensorMath.isValidCustomReferenceMm(savedCustom) ? savedCustom : DEFAULT_CUSTOM_MM };
        final boolean[] rightEdge = { sp.getBoolean(KEY_RIGHT_EDGE, false) };
        final ScaleMode[] scaleMode = { ScaleMode.fromPref(sp.getString(KEY_SCALE_MODE, ScaleMode.METRIC.prefValue)) };
        final boolean[] caliperMode = { sp.getBoolean(KEY_CALIPER_MODE, false) };
        final SeekBar bar = new SeekBar(act);
        final RulerPreviewView rulerView = new RulerPreviewView(act, ui.accent(), ui.ink(), ui.muted());
        rulerView.setPxPerMm(pxPerMm[0]);
        rulerView.setScaleMode(scaleMode[0]);

        // 只注册一次：Activity 销毁或离开可见时，自动关掉当前打开的全屏对话框
        final DialogHolder dialogHolder = new DialogHolder();
        ui.addCleanup(dialogHolder);
        ui.onStopAction(dialogHolder);

        final TextView calibLabel = (TextView) ui.note(
                formatCalibText(pxPerMm[0], calibrated[0], referenceLabelFor(referenceId[0], customMm[0])));

        // 顶层操作区：直接进入最实用的「全屏贴边直尺」与「全屏交互量角器」
        final Runnable openProtractor = () -> showProtractorDialog(dialogHolder, act, ui.accent());
        ui.button("📐 进入全屏贴边直尺（贴紧显示区边缘测量 + 水平仪）", () -> {
            showEdgeRulerDialog(dialogHolder, act, pxPerMm[0], ui.accent(),
                    rightEdge[0], isRight -> {
                        rightEdge[0] = isRight;
                        sp.edit().putBoolean(KEY_RIGHT_EDGE, isRight).apply();
                    },
                    scaleMode[0], caliperMode[0], (newScale, newCaliper) -> {
                        scaleMode[0] = newScale;
                        caliperMode[0] = newCaliper;
                        rulerView.setScaleMode(newScale);
                        sp.edit()
                                .putString(KEY_SCALE_MODE, newScale.prefValue)
                                .putBoolean(KEY_CALIPER_MODE, newCaliper)
                                .apply();
                    }, openProtractor);
        });

        ui.button("🧭 打开全屏交互量角器（拖动射线 / 零位参考 / 重力线）", openProtractor);

        // 实物竖直全屏校准入口：支持银行卡、常见硬币及自定义长度
        ui.button("💳 实物全屏校准（银行卡 / 硬币 / 自定义）", () -> {
            showCardCalibrateDialog(dialogHolder, act, pxPerMm[0], hwDefault,
                    referenceId[0], customMm[0],
                    Color.parseColor("#65CEC1"), Color.parseColor("#E4F0EE"),
                    (newPx, newRefId, newRefMm) -> {
                        pxPerMm[0] = clampPxPerMm(newPx);
                        calibrated[0] = true;
                        referenceId[0] = newRefId;
                        if (PRESET_ID_CUSTOM.equals(newRefId) && SensorMath.isValidCustomReferenceMm(newRefMm)) {
                            customMm[0] = newRefMm;
                        }
                        bar.setProgress(progressOf(pxPerMm[0]));
                        rulerView.setPxPerMm(pxPerMm[0]);
                        calibLabel.setText(formatCalibText(
                                pxPerMm[0], calibrated[0], referenceLabelFor(referenceId[0], customMm[0])));
                        SharedPreferences.Editor editor = sp.edit()
                                .putFloat(KEY_PX_PER_MM, pxPerMm[0])
                                .putBoolean(KEY_CALIBRATED, true)
                                .putString(KEY_REFERENCE_ID, referenceId[0]);
                        if (PRESET_ID_CUSTOM.equals(newRefId)) {
                            editor.putFloat(KEY_CUSTOM_MM, customMm[0]);
                        }
                        editor.apply();
                        ui.show("校准已保存，主页面滑块和刻度已同步。下次打开会继续使用这个值。");
                    });
        });

        int maxProgress = Math.round((MAX_PX_PER_MM - MIN_PX_PER_MM) * 100);
        bar.setMax(maxProgress);
        bar.setProgress(progressOf(pxPerMm[0]));

        Runnable applyManualChange = () -> {
            calibrated[0] = true;
            if (referenceId[0] == null || referenceId[0].isEmpty()) {
                referenceId[0] = PRESET_ID_MANUAL;
            }
            calibLabel.setText(formatCalibText(
                    pxPerMm[0], calibrated[0], referenceLabelFor(referenceId[0], customMm[0])));
            rulerView.setPxPerMm(pxPerMm[0]);
            sp.edit()
                    .putFloat(KEY_PX_PER_MM, pxPerMm[0])
                    .putBoolean(KEY_CALIBRATED, true)
                    .putString(KEY_REFERENCE_ID, referenceId[0])
                    .apply();
        };

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    pxPerMm[0] = clampPxPerMm(MIN_PX_PER_MM + (progress / 100f));
                    applyManualChange.run();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                applyManualChange.run();
            }
        });
        ui.body().addView(bar, new LinearLayout.LayoutParams(-1, ui.dp(48)));

        // 微调按钮行
        LinearLayout adjustRow = new LinearLayout(act);
        adjustRow.setOrientation(LinearLayout.HORIZONTAL);
        adjustRow.setGravity(Gravity.CENTER);

        Button btnMinus = createSmallButton(act, "微调 -0.1", ui.muted(), () -> {
            pxPerMm[0] = clampPxPerMm(pxPerMm[0] - 0.1f);
            bar.setProgress(progressOf(pxPerMm[0]));
            applyManualChange.run();
        });
        Button btnPlus = createSmallButton(act, "微调 +0.1", ui.muted(), () -> {
            pxPerMm[0] = clampPxPerMm(pxPerMm[0] + 0.1f);
            bar.setProgress(progressOf(pxPerMm[0]));
            applyManualChange.run();
        });
        Button btnReset = createSmallButton(act, "重置为屏幕估计值", ui.accent(), () -> {
            pxPerMm[0] = hwDefault;
            calibrated[0] = false;
            bar.setProgress(progressOf(pxPerMm[0]));
            rulerView.setPxPerMm(pxPerMm[0]);
            calibLabel.setText(formatCalibText(
                    pxPerMm[0], calibrated[0], referenceLabelFor(referenceId[0], customMm[0])));
            sp.edit()
                    .putFloat(KEY_PX_PER_MM, pxPerMm[0])
                    .putBoolean(KEY_CALIBRATED, false)
                    .apply();
        });

        int btnMargin = ui.dp(4);
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, ui.dp(48), 1f);
        p1.setMargins(btnMargin, 0, btnMargin, 0);
        adjustRow.addView(btnMinus, p1);
        adjustRow.addView(btnPlus, p1);
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, ui.dp(48), 1.2f);
        p2.setMargins(btnMargin, 0, btnMargin, 0);
        adjustRow.addView(btnReset, p2);
        ui.body().addView(adjustRow, new LinearLayout.LayoutParams(-1, -2));

        // 嵌入式预览与量角器画布（按当前校准比例示意与测角，不作为物理参照）
        ui.body().addView(rulerView, new LinearLayout.LayoutParams(-1, ui.dp(110)));

        ui.button("切换量角器模式", () -> {
            rulerView.setProtractor(!rulerView.isProtractor());
            ui.note(rulerView.isProtractor()
                    ? "已切到量角器模式：在上方画布依次点击三个点（顶点 → 边1 → 边2）测夹角。"
                    : "已切回直尺预览模式。");
        });

        ui.show("校准值已持久化保存。刻度表示的是「应用可见显示区」内的长度：带圆角/刘海的机型显示区边界不等于外壳或玻璃边缘，"
                + "靠边对齐时请让物体贴住刻度起点。系统上报的 ydpi 只是估计值，首次建议用银行卡或硬币实测校准。");
    }

    private static float clampPxPerMm(float value) {
        return SensorMath.clampRulerPxPerMm(value);
    }

    private static int progressOf(float pxPerMm) {
        int max = Math.round((MAX_PX_PER_MM - MIN_PX_PER_MM) * 100);
        return Math.max(0, Math.min(max, Math.round((pxPerMm - MIN_PX_PER_MM) * 100)));
    }

    static String formatCalibText(float px, boolean calibrated, String referenceLabel) {
        if (!calibrated) {
            return String.format(Locale.US, "当前校准：%.2f px/mm（未校准，当前为屏幕 ydpi 估计值）", px);
        }
        String label = (referenceLabel == null || referenceLabel.isEmpty()) ? "已保存校准" : referenceLabel;
        return String.format(Locale.US, "当前校准：%.2f px/mm（已校准｜%s）", px, label);
    }

    private static Button createSmallButton(Context context, String text, int color, Runnable action) {
        Button b = new Button(context);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(color);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private static float dpF(Context context, float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics());
    }

    private static float spF(Context context, float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value,
                context.getResources().getDisplayMetrics());
    }

    private static int dp(Context context, float value) {
        return Math.round(dpF(context, value));
    }

    // ---- 纯 Java 刻度换算、1/16" 格式化与卡尺定位辅助（供宿主 JVM 单元测试直接验证） ----

    static float mmToInches(float mm) {
        if (!Float.isFinite(mm) || mm <= 0f) return 0f;
        return mm / MM_PER_INCH;
    }

    /** 计算第 sixteenths 个 1/16 英寸刻度的像素坐标，确保 16 个刻度精确等于 25.4 * pxPerMm。 */
    static float inchSixteenthPx(int sixteenths, float pxPerMm) {
        if (sixteenths <= 0 || !Float.isFinite(pxPerMm) || pxPerMm <= 0f) return 0f;
        return (float) ((sixteenths * (double) MM_PER_INCH / 16.0d) * pxPerMm);
    }

    /** 将英寸数值四舍五入到最近的 1/16" 并化简分数，例如 0"、3/16"、1/4"、1 1/2"、2"。 */
    static String formatNearestSixteenth(float inches) {
        if (!Float.isFinite(inches) || inches <= 0f) {
            return "0\"";
        }
        long totalSixteenths = Math.round(inches * 16.0d);
        if (totalSixteenths <= 0L) {
            return "0\"";
        }
        long whole = totalSixteenths / 16L;
        int rem = (int) (totalSixteenths % 16L);
        if (rem == 0) {
            return whole + "\"";
        }
        int g = gcd(rem, 16);
        int num = rem / g;
        int den = 16 / g;
        if (whole == 0L) {
            return num + "/" + den + "\"";
        }
        return whole + " " + num + "/" + den + "\"";
    }

    private static int gcd(int a, int b) {
        int x = Math.abs(a);
        int y = Math.abs(b);
        while (y != 0) {
            int t = x % y;
            x = y;
            y = t;
        }
        return x == 0 ? 1 : x;
    }

    static String formatReadoutPrimary(float mm, ScaleMode mode) {
        float safeMm = (!Float.isFinite(mm) || mm < 0f) ? 0f : mm;
        ScaleMode m = mode == null ? ScaleMode.METRIC : mode;
        switch (m) {
            case IMPERIAL:
                return String.format(Locale.US, "%.2f in", mmToInches(safeMm));
            case DUAL:
                return String.format(Locale.US, "%.1f mm · %.2f cm", safeMm, safeMm / 10f);
            case METRIC:
            default:
                return String.format(Locale.US, "%.1f mm", safeMm);
        }
    }

    static String formatReadoutSecondary(float mm, ScaleMode mode) {
        float safeMm = (!Float.isFinite(mm) || mm < 0f) ? 0f : mm;
        ScaleMode m = mode == null ? ScaleMode.METRIC : mode;
        switch (m) {
            case IMPERIAL:
                return String.format(Locale.US, "≈ %s", formatNearestSixteenth(mmToInches(safeMm)));
            case DUAL: {
                float inches = mmToInches(safeMm);
                return String.format(Locale.US, "%.2f in (%s)", inches, formatNearestSixteenth(inches));
            }
            case METRIC:
            default:
                return String.format(Locale.US, "( %.2f cm )", safeMm / 10f);
        }
    }

    static float clampCursorY(float y, float usableHeight) {
        if (!Float.isFinite(usableHeight) || usableHeight <= 0f) return 0f;
        if (!Float.isFinite(y) || y < 0f) return 0f;
        return Math.min(usableHeight, y);
    }

    /** 计算两条竖直卡尺游标线在可测量区域内夹取后的物理距离（mm）。 */
    static float caliperDeltaMm(float y1, float y2, float usableHeight, float pxPerMm) {
        if (!Float.isFinite(usableHeight) || usableHeight <= 0f
                || !Float.isFinite(pxPerMm) || pxPerMm <= 0f) {
            return 0f;
        }
        float c1 = clampCursorY(y1, usableHeight);
        float c2 = clampCursorY(y2, usableHeight);
        return Math.abs(c2 - c1) / pxPerMm;
    }

    /** 根据触摸纵坐标选择离得更近的卡尺游标（1 或 2）；两线重合时按上下方向分离。 */
    static int selectCaliperHandle(float touchY, float y1, float y2) {
        float d1 = Math.abs(touchY - y1);
        float d2 = Math.abs(touchY - y2);
        if (Math.abs(d1 - d2) <= 0.5f) {
            if (y1 <= y2) {
                return touchY < y1 ? 1 : 2;
            }
            return touchY < y2 ? 2 : 1;
        }
        return d1 < d2 ? 1 : 2;
    }

    /**
     * 为水平仪 HUD 或传感器提示选择顶部 Y 坐标：优先停靠在顶部安全区下方，
     * 若会遮挡活动游标线且底部仍有空间，则自动移至底部保留区上方。
     */
    static float pickOverlayTop(float safeTopInset, float usableHeight, float overlayH,
                                float topMargin, float bottomReserve, float cursorPad,
                                boolean caliperMode, float y1, float y2) {
        float safeTop = Float.isFinite(safeTopInset) ? Math.max(0f, safeTopInset) : 0f;
        float safeH = Float.isFinite(overlayH) ? Math.max(0f, overlayH) : 0f;
        float safeTopMargin = Float.isFinite(topMargin) ? Math.max(0f, topMargin) : 0f;
        float safeBottomReserve = Float.isFinite(bottomReserve) ? Math.max(0f, bottomReserve) : 0f;
        float safePad = Float.isFinite(cursorPad) ? Math.max(0f, cursorPad) : 0f;
        float top = safeTop + safeTopMargin;
        if (overlapsCursorBand(top, top + safeH, safePad, caliperMode, y1, y2)
                && Float.isFinite(usableHeight) && usableHeight > 0f) {
            float altTop = usableHeight - safeH - safeBottomReserve;
            if (altTop > top) {
                top = altTop;
            }
        }
        return top;
    }

    private static boolean overlapsCursorBand(float top, float bottom, float pad,
                                              boolean caliperMode, float y1, float y2) {
        float lo = top - pad;
        float hi = bottom + pad;
        if (caliperMode) {
            return (y1 >= lo && y1 <= hi) || (y2 >= lo && y2 <= hi);
        }
        return y1 >= lo && y1 <= hi;
    }

    /** 判断两个水平区间是否存在重叠（宽屏左右分离时不触发纵向避让）。 */
    static boolean horizontalSpansOverlap(float leftA, float rightA, float leftB, float rightB) {
        if (!Float.isFinite(leftA) || !Float.isFinite(rightA)
                || !Float.isFinite(leftB) || !Float.isFinite(rightB)) {
            return false;
        }
        return rightA > leftB && leftA < rightB;
    }

    /**
     * 为读数卡片挑选尽量不遮挡活动游标线的中心 Y 坐标。
     * 单线模式下避开 y1；双线卡尺模式下同时避开 y1 与 y2。
     */
    static float pickCardCenterY(float usableHeight, float cardH, float margin,
                                 boolean caliperMode, float y1, float y2) {
        return pickCardCenterY(usableHeight, cardH, margin, 0f, Float.NaN, Float.NaN,
                caliperMode, y1, y2);
    }

    /**
     * 为读数卡片挑选中心 Y 坐标：避开顶部安全区（状态栏/挖孔）、活动游标线以及与卡片
     * 水平相交的浮层纵向区间 {@code [avoidTop, avoidBottom]}。
     */
    static float pickCardCenterY(float usableHeight, float cardH, float margin,
                                 float topInset, float avoidTop, float avoidBottom,
                                 boolean caliperMode, float y1, float y2) {
        if (!Float.isFinite(usableHeight) || usableHeight <= 0f) return 0f;
        float safeCardH = Float.isFinite(cardH) ? Math.max(0f, cardH) : 0f;
        float safeMargin = Float.isFinite(margin) ? Math.max(0f, margin) : 0f;
        float safeTopInset = Float.isFinite(topInset) ? Math.max(0f, topInset) : 0f;
        float half = safeCardH / 2f;
        float minCenter = safeTopInset + half + safeMargin;
        float maxCenter = usableHeight - half - safeMargin;
        if (minCenter >= maxCenter) {
            if (safeTopInset > 0f && safeTopInset < usableHeight) {
                return (safeTopInset + usableHeight) * 0.5f;
            }
            return usableHeight * 0.5f;
        }

        float clearance = half + safeMargin;
        boolean hasAvoid = Float.isFinite(avoidTop) && Float.isFinite(avoidBottom)
                && avoidBottom > avoidTop;
        if (!hasAvoid) {
            if (!caliperMode) {
                float cy = clampBetween(usableHeight * 0.48f, minCenter, maxCenter);
                if (Math.abs(cy - y1) >= clearance) {
                    return cy;
                }
                float upper = clampBetween(usableHeight * 0.22f, minCenter, maxCenter);
                float lower = clampBetween(usableHeight * 0.74f, minCenter, maxCenter);
                return Math.abs(upper - y1) >= Math.abs(lower - y1) ? upper : lower;
            }

            float topLine = Math.min(y1, y2);
            float bottomLine = Math.max(y1, y2);
            float[] candidates = {
                    clampBetween((topLine + bottomLine) * 0.5f, minCenter, maxCenter),
                    clampBetween(topLine - clearance, minCenter, maxCenter),
                    clampBetween(bottomLine + clearance, minCenter, maxCenter),
                    minCenter,
                    maxCenter
            };
            float best = candidates[0];
            float bestScore = -1f;
            for (float c : candidates) {
                float dist = Math.min(Math.abs(c - topLine), Math.abs(c - bottomLine));
                if (dist >= clearance) {
                    return c;
                }
                if (dist > bestScore) {
                    bestScore = dist;
                    best = c;
                }
            }
            return best;
        }

        float topLine = caliperMode ? Math.min(y1, y2) : y1;
        float bottomLine = caliperMode ? Math.max(y1, y2) : y1;
        float[] candidates;
        if (!caliperMode) {
            float upper = clampBetween(usableHeight * 0.22f, minCenter, maxCenter);
            float lower = clampBetween(usableHeight * 0.74f, minCenter, maxCenter);
            float firstAlt = Math.abs(upper - y1) >= Math.abs(lower - y1) ? upper : lower;
            float secondAlt = (firstAlt == upper) ? lower : upper;
            candidates = new float[] {
                    clampBetween(usableHeight * 0.48f, minCenter, maxCenter),
                    firstAlt,
                    secondAlt,
                    clampBetween(avoidBottom + clearance, minCenter, maxCenter),
                    clampBetween(avoidTop - clearance, minCenter, maxCenter),
                    clampBetween(y1 - clearance, minCenter, maxCenter),
                    clampBetween(y1 + clearance, minCenter, maxCenter),
                    minCenter,
                    maxCenter,
                    clampBetween(avoidBottom + half, minCenter, maxCenter),
                    clampBetween(avoidTop - half, minCenter, maxCenter)
            };
        } else {
            candidates = new float[] {
                    clampBetween((topLine + bottomLine) * 0.5f, minCenter, maxCenter),
                    clampBetween(topLine - clearance, minCenter, maxCenter),
                    clampBetween(bottomLine + clearance, minCenter, maxCenter),
                    clampBetween(avoidBottom + clearance, minCenter, maxCenter),
                    clampBetween(avoidTop - clearance, minCenter, maxCenter),
                    minCenter,
                    maxCenter,
                    clampBetween(avoidBottom + half, minCenter, maxCenter),
                    clampBetween(avoidTop - half, minCenter, maxCenter)
            };
        }

        float best = candidates[0];
        int bestTier = -1;
        float bestPrimary = Float.NEGATIVE_INFINITY;
        float bestSecondary = Float.NEGATIVE_INFINITY;
        for (float c : candidates) {
            float cursorDist = caliperMode
                    ? Math.min(Math.abs(c - topLine), Math.abs(c - bottomLine))
                    : Math.abs(c - y1);
            boolean clearsCursor = cursorDist >= clearance;
            float avoidSep = bandSeparation(c, half, avoidTop, avoidBottom);
            boolean clearsAvoidMargin = avoidSep >= safeMargin;
            boolean zeroAvoidOverlap = avoidSep >= 0f;

            if (clearsCursor && clearsAvoidMargin) {
                return c;
            }

            int tier;
            float primary;
            float secondary;
            if (clearsCursor && zeroAvoidOverlap) {
                tier = 4;
                primary = avoidSep;
                secondary = cursorDist;
            } else if (clearsAvoidMargin) {
                tier = 3;
                primary = cursorDist;
                secondary = avoidSep;
            } else if (zeroAvoidOverlap) {
                tier = 2;
                primary = cursorDist;
                secondary = avoidSep;
            } else if (clearsCursor) {
                tier = 1;
                primary = avoidSep;
                secondary = cursorDist;
            } else {
                tier = 0;
                primary = avoidSep;
                secondary = cursorDist;
            }

            if (tier > bestTier
                    || (tier == bestTier && primary > bestPrimary)
                    || (tier == bestTier && primary == bestPrimary && secondary > bestSecondary)) {
                bestTier = tier;
                bestPrimary = primary;
                bestSecondary = secondary;
                best = c;
            }
        }
        return best;
    }

    private static float bandSeparation(float center, float half, float bandTop, float bandBottom) {
        float cardTop = center - half;
        float cardBottom = center + half;
        if (cardBottom <= bandTop) {
            return bandTop - cardBottom;
        }
        if (cardTop >= bandBottom) {
            return cardTop - bandBottom;
        }
        return -(Math.min(cardBottom, bandBottom) - Math.max(cardTop, bandTop));
    }

    private static float clampBetween(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 全屏尺子状态回写通道：切换刻度制式或卡尺模式时同步持久化与预览画布。 */
    private interface RulerStateSink {
        void onStateChanged(ScaleMode scaleMode, boolean caliperMode);
    }

    /** 校准结果回写通道：只有用户点了「保存校准」才会调用。 */
    private interface CalibrationSink {
        void onCalibrated(float pxPerMm, String referenceId, float referenceMm);
    }

    /** 贴边方向切换回调：持久化左/右贴边选择。 */
    private interface EdgeSideListener {
        void onEdgeSideChanged(boolean rightEdge);
    }

    /**
     * 对话框持有者：build() 时只注册一次清理，之后每次打开只替换内部引用。
     * Activity 销毁（addCleanup）与离开可见（onStopAction）都确保先停止传感器再关闭对话框，
     * 避免窗口泄漏、残留 Activity 引用或后台继续占用传感器。
     */
    private static final class DialogHolder implements Runnable {
        private Dialog current;
        private Runnable sensorCleanup;

        void hold(Dialog dialog) {
            hold(dialog, null);
        }

        void hold(Dialog dialog, Runnable sensorCleanup) {
            stopSensor();
            Dialog prev = this.current;
            this.current = dialog;
            this.sensorCleanup = sensorCleanup;
            if (prev != null && prev != dialog && prev.isShowing()) {
                prev.dismiss();
            }
        }

        /** 正常 dismiss 后立刻松引用并停掉关联传感器，不把已关闭的 Dialog 留到下次打开。 */
        void release(Dialog dialog) {
            if (this.current == dialog) {
                stopSensor();
                this.current = null;
            }
        }

        private void stopSensor() {
            Runnable cleanup = sensorCleanup;
            sensorCleanup = null;
            if (cleanup != null) {
                cleanup.run();
            }
        }

        @Override public void run() {
            stopSensor();
            Dialog d = current;
            current = null;
            if (d != null && d.isShowing()) {
                d.dismiss();
            }
        }
    }

    /**
     * 弹出全屏沉浸式的贴边直尺对话框（内置可开关实时水平仪 HUD 与全屏量角器入口）。
     *
     * 关键次序（修复 Attempt to invoke WindowInsetsController on null DecorView）：
     * 先 setContentView + show()，DecorView 才 attached 到 Window，getInsetsController() 才安全可调用；
     * 全屏 layout/insets 一律在 show() 之后设置。
     */
    private static void showEdgeRulerDialog(DialogHolder holder, Activity act, float pxPerMm,
                                            int accentColor, boolean initialRightEdge,
                                            EdgeSideListener edgeSideListener,
                                            ScaleMode initialScale, boolean initialCaliper,
                                            RulerStateSink stateSink,
                                            Runnable onOpenProtractor) {
        final Dialog dialog = new Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        final EdgeRulerView edgeView = new EdgeRulerView(act, pxPerMm, accentColor,
                initialRightEdge, edgeSideListener, initialScale, initialCaliper,
                stateSink, dialog::dismiss, onOpenProtractor);
        holder.hold(dialog, edgeView::stopSensor);
        dialog.setOnDismissListener(d -> {
            edgeView.stopSensor();
            holder.release(dialog);
        });

        // 尺子画布保持零 padding：刻度与游标线直接画到显示区边界，才有物理意义
        dialog.setContentView(edgeView);
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();

        // 只在 attached 之后才碰 window / insets
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0xFF0F1718));
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            applyFullscreenAfterAttach(window);
        }

        // 只有底部控制条避开系统栏/手势区，尺子绘制区（本 View 自身 padding 保持 0）不受影响
        final int barPadH = dp(act, 12f);
        final int barPadV = dp(act, 12f);
        edgeView.setOnApplyWindowInsetsListener((v, insets) -> {
            if (v.getPaddingTop() != 0 || v.getPaddingBottom() != 0) {
                v.setPadding(0, 0, 0, 0);
            }
            edgeView.applySafeTop(safeTop(insets));
            edgeView.applyBarInsets(barPadH, barPadV, safeBottom(insets));
            return insets;
        });
        edgeView.requestApplyInsets();
    }

    /**
     * 弹出全屏交互式量角器对话框：可拖动顶点与两条射线，支持内角/补角实时读数、
     * 自定义零位参考、5° 角度吸附以及按需开启的重力水平参考线。
     */
    private static void showProtractorDialog(DialogHolder holder, Activity act, int accentColor) {
        final Dialog dialog = new Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        final ProtractorDialogView protractorView = new ProtractorDialogView(act, accentColor, dialog::dismiss);
        holder.hold(dialog, protractorView::stopSensor);
        dialog.setOnDismissListener(d -> {
            protractorView.stopSensor();
            holder.release(dialog);
        });

        dialog.setContentView(protractorView);
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.parseColor("#0F1718")));
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            applyFullscreenAfterAttach(window);
        }

        protractorView.setOnApplyWindowInsetsListener((v, insets) -> {
            protractorView.applySafeInsets(safeTop(insets), safeBottom(insets));
            return insets;
        });
        protractorView.requestApplyInsets();
    }

    /**
     * 实物全屏竖直校准：支持银行卡、硬币预设与自定义长度，拖动下线或滑杆微调，
     * 明确「保存校准」才写回；线条动态限制在可显示区域内，不缩放冒充物理尺度。
     */
    private static void showCardCalibrateDialog(DialogHolder holder, Activity act, float pxPerMm,
                                                float hwDefault, String initialRefId, float initialCustomMm,
                                                int accentColor, int inkColor,
                                                CalibrationSink sink) {
        final Dialog dialog = new Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        CardCalibrateView calibrateView = new CardCalibrateView(act, pxPerMm, hwDefault,
                initialRefId, initialCustomMm, accentColor, inkColor, sink, dialog::dismiss);
        holder.hold(dialog);
        dialog.setOnDismissListener(d -> holder.release(dialog));

        dialog.setContentView(calibrateView);
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.parseColor("#0F1718")));
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            applyFullscreenAfterAttach(window);
        }

        calibrateView.setOnApplyWindowInsetsListener((v, insets) -> {
            int left = dp(v.getContext(), 16f);
            int top = safeTop(insets) + dp(v.getContext(), 8f);
            int bottom = safeBottom(insets) + dp(v.getContext(), 8f);
            if (v.getPaddingLeft() != left || v.getPaddingTop() != top || v.getPaddingBottom() != bottom) {
                v.setPadding(left, top, left, bottom);
            }
            return insets;
        });
        calibrateView.requestApplyInsets();
    }

    /**
     * 安全区顶部：用「忽略可见性」的 insets，因为本页是全屏隐藏系统栏的，
     * getInsets() 会把已隐藏的状态栏/刘海报成 0，导致控制部件被刘海压住。
     */
    private static int safeTop(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            return insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
        }
        int visible = insets.getSystemWindowInsetTop();
        if (Build.VERSION.SDK_INT >= 28) {
            return Math.max(visible, insets.getStableInsetTop());
        }
        return visible;
    }

    /** 安全区底部：同上，避免按钮落进导航栏 / 手势区。 */
    private static int safeBottom(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            return insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.navigationBars() | WindowInsets.Type.systemGestures()).bottom;
        }
        int visible = insets.getSystemWindowInsetBottom();
        if (Build.VERSION.SDK_INT >= 28) {
            return Math.max(visible, insets.getStableInsetBottom());
        }
        return visible;
    }

    /** 应用沉浸式全屏。只在 Dialog.show() 之后调用：此时 DecorView 已 attached。 */
    private static void applyFullscreenAfterAttach(final Window window) {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    /** 全屏贴边直尺视图：支持公制/英制/双边刻度、单线/双线竖直卡尺测量与可开关水平仪 HUD。 */
    static final class EdgeRulerView extends FrameLayout {
        private static final float LEVEL_LOCK_TOLERANCE_DEG = 0.5f;
        private static final float BUBBLE_MAX_DEG = 15f;
        private static final float LEVEL_SMOOTH_ALPHA = 0.22f;

        private final float pxPerMm;
        private final int accentColor;
        private final RulerStateSink stateSink;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path triPath = new Path();
        private final RectF cardRect = new RectF();
        private final RectF overlayRect = new RectF();
        private final RectF handleRect = new RectF();
        private final LinearLayout bar;
        private final Button scaleBtn;
        private final Button caliperBtn;
        private final Button flipBtn;
        private final Button levelBtn;
        private final Button zeroBtn;
        private final SensorSession sensorSession;
        private final boolean hasLevelSensor;
        private final boolean usingAccelerometer;

        private ScaleMode scaleMode;
        private boolean caliperMode;
        private boolean rightEdge = false;
        private int safeTopInset = 0;

        private float cursorY = 0f;
        private boolean cursorInit = false;

        private float caliperY1 = 0f;
        private float caliperY2 = 0f;
        private boolean caliperInit = false;
        private int activeCaliperHandle = 0; // 0=无, 1=游标1, 2=游标2
        private float dragOffset = 0f;
        private boolean singleDragging = false;

        // 水平仪状态：默认关闭，不注册任何传感器
        private boolean levelEnabled = false;
        private boolean levelPrimed = false;
        private float filteredTiltDeg = 0f;
        private float zeroOffsetDeg = 0f;
        private boolean zeroActive = false;
        private String sensorNotice = null;

        EdgeRulerView(Context context, float pxPerMm, int accentColor,
                      boolean initialRightEdge, EdgeSideListener edgeSideListener,
                      ScaleMode initialScale, boolean initialCaliper,
                      RulerStateSink stateSink, Runnable onClose,
                      Runnable onOpenProtractor) {
            super(context);
            this.pxPerMm = Math.max(0.1f, pxPerMm);
            this.accentColor = accentColor;
            this.rightEdge = initialRightEdge;
            this.scaleMode = initialScale == null ? ScaleMode.METRIC : initialScale;
            this.caliperMode = initialCaliper;
            this.stateSink = stateSink;
            setWillNotDraw(false);
            setBackgroundColor(0xFF0D1719);
            // 尺子画布自身零 padding：刻度从显示区内容顶部（y=0）起算
            setPadding(0, 0, 0, 0);

            SensorManager sm = Sensors.manager(context);
            Sensor gravity = Sensors.firstOf(sm, Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER);
            this.hasLevelSensor = gravity != null;
            this.usingAccelerometer = gravity != null && gravity.getType() == Sensor.TYPE_ACCELEROMETER;
            if (!hasLevelSensor) {
                this.sensorNotice = "本机没有重力或加速度传感器，水平仪已禁用。";
            }

            SensorEventListener levelListener = new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent e) {
                    if (e.values == null || e.values.length < 2) {
                        return;
                    }
                    float rawDeg = SensorMath.edgeTiltDeg(e.values);
                    if (!levelPrimed) {
                        filteredTiltDeg = rawDeg;
                        levelPrimed = true;
                    } else {
                        filteredTiltDeg = SensorMath.smoothSignedAngle(
                                filteredTiltDeg, rawDeg, LEVEL_SMOOTH_ALPHA);
                    }
                    invalidate();
                }

                @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {
                }
            };
            this.sensorSession = hasLevelSensor ? new SensorSession(sm, levelListener, gravity) : null;

            // 控制条放底部：上面留出完整、干净的贴边刻度区
            bar = new LinearLayout(context);
            bar.setOrientation(LinearLayout.VERTICAL);
            bar.setBackgroundColor(0xCC0D1719);
            bar.setClickable(true);
            applyBarInsets(dpInt(12), dpInt(12), 0);

            HorizontalScrollView scroller = new HorizontalScrollView(context);
            scroller.setHorizontalScrollBarEnabled(false);
            scroller.setFillViewport(true);

            LinearLayout btnRow = new LinearLayout(context);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

            int gap = dpInt(6);

            scaleBtn = createBarButton(context, scaleMode.buttonLabel, 0xFF26383B, () -> {
                scaleMode = scaleMode.next();
                syncControls();
                notifyStateChanged();
                invalidate();
            });
            btnRow.addView(scaleBtn, barBtnParams(0));

            caliperBtn = createBarButton(context, caliperButtonText(), 0xFF26383B, () -> {
                caliperMode = !caliperMode;
                activeCaliperHandle = 0;
                clampCursor();
                syncControls();
                notifyStateChanged();
                invalidate();
            });
            btnRow.addView(caliperBtn, barBtnParams(gap));

            levelBtn = createBarButton(context, hasLevelSensor ? "水平仪：关" : "无传感器",
                    hasLevelSensor ? 0xFF26383B : 0xFF3B4648);
            levelBtn.setEnabled(hasLevelSensor);
            levelBtn.setOnClickListener(v -> toggleLevel());
            btnRow.addView(levelBtn, barBtnParams(gap));

            zeroBtn = createBarButton(context, "归零", 0xFF26383B);
            zeroBtn.setEnabled(false);
            zeroBtn.setOnClickListener(v -> toggleZero());
            btnRow.addView(zeroBtn, barBtnParams(gap));

            Button protractorBtn = createBarButton(context, "量角器", 0xFF26383B, () -> {
                stopSensor();
                if (onOpenProtractor != null) {
                    onOpenProtractor.run();
                }
            });
            btnRow.addView(protractorBtn, barBtnParams(gap));

            flipBtn = createBarButton(context, "靠左/靠右", 0xFF26383B, () -> {
                rightEdge = !rightEdge;
                if (edgeSideListener != null) {
                    edgeSideListener.onEdgeSideChanged(rightEdge);
                }
                clampCursor();
                invalidate();
            });
            btnRow.addView(flipBtn, barBtnParams(gap));

            Button closeBtn = createBarButton(context, "✕ 退出", accentColor, () -> {
                stopSensor();
                onClose.run();
            });
            btnRow.addView(closeBtn, barBtnParams(gap));

            scroller.addView(btnRow, new FrameLayout.LayoutParams(-2, -2));
            bar.addView(scroller, new LinearLayout.LayoutParams(-1, -2));

            syncControls();
            addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        }

        private Button createBarButton(Context context, String text, int bgColor) {
            Button b = new Button(context);
            b.setText(text);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setTextColor(Color.WHITE);
            b.setBackgroundColor(bgColor);
            b.setAllCaps(false);
            b.setSingleLine(true);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinHeight(dpInt(48));
            b.setMinimumHeight(dpInt(48));
            int padH = dpInt(10);
            int padV = dpInt(6);
            b.setPadding(padH, padV, padH, padV);
            return b;
        }

        private Button createBarButton(Context context, String text, int bgColor, Runnable action) {
            Button b = createBarButton(context, text, bgColor);
            b.setOnClickListener(v -> action.run());
            return b;
        }

        private LinearLayout.LayoutParams barBtnParams(int leftMargin) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = leftMargin;
            return lp;
        }

        private String caliperButtonText() {
            return caliperMode ? "卡尺: 开" : "卡尺: 关";
        }

        private void syncControls() {
            scaleBtn.setText(scaleMode.buttonLabel);
            caliperBtn.setText(caliperButtonText());
            caliperBtn.setBackgroundColor(caliperMode ? 0xFF2E6B64 : 0xFF26383B);
            // 双边模式同时占用左右两侧边缘，自动隐藏单边翻转按钮
            flipBtn.setVisibility(scaleMode == ScaleMode.DUAL ? View.GONE : View.VISIBLE);
        }

        private void notifyStateChanged() {
            if (stateSink != null) {
                stateSink.onStateChanged(scaleMode, caliperMode);
            }
        }

        private void toggleLevel() {
            if (!hasLevelSensor || sensorSession == null) {
                return;
            }
            if (levelEnabled) {
                stopSensor();
            } else {
                levelPrimed = false;
                if (sensorSession.start()) {
                    levelEnabled = true;
                    sensorNotice = usingAccelerometer
                            ? "已改用加速度计代替重力传感器，静止测量更准。"
                            : null;
                    updateLevelButtons();
                    invalidate();
                } else {
                    levelEnabled = false;
                    sensorNotice = "传感器注册失败，无法启动水平仪。";
                    updateLevelButtons();
                    invalidate();
                }
            }
        }

        private void toggleZero() {
            if (!levelEnabled) {
                return;
            }
            if (zeroActive) {
                zeroOffsetDeg = 0f;
                zeroActive = false;
            } else {
                zeroOffsetDeg = filteredTiltDeg;
                zeroActive = true;
            }
            updateLevelButtons();
            invalidate();
        }

        /** 停止水平仪传感器监听并复位按钮状态；重复调用安全。 */
        void stopSensor() {
            if (sensorSession != null) {
                sensorSession.stop();
            }
            levelEnabled = false;
            levelPrimed = false;
            updateLevelButtons();
            invalidate();
        }

        private void updateLevelButtons() {
            if (!hasLevelSensor) {
                levelBtn.setText("无传感器");
                levelBtn.setEnabled(false);
                levelBtn.setBackgroundColor(0xFF3B4648);
                zeroBtn.setEnabled(false);
                return;
            }
            levelBtn.setText(levelEnabled ? "水平仪：开" : "水平仪：关");
            levelBtn.setBackgroundColor(levelEnabled ? accentColor : 0xFF26383B);
            zeroBtn.setEnabled(levelEnabled);
            zeroBtn.setText(zeroActive ? "清零" : "归零");
            zeroBtn.setBackgroundColor(levelEnabled && zeroActive ? 0xFF3A635E : 0xFF26383B);
        }
        int dpInt(float value) {
            return dp(getContext(), value);
        }

        float dpPx(float value) {
            return dpF(getContext(), value);
        }

        float spPx(float value) {
            return spF(getContext(), value);
        }

        /** 仅记录顶部安全区高度用于 HUD 避让刘海，不改变直尺 View 自身的零 padding。 */
        void applySafeTop(int topInset) {
            int clamped = Math.max(0, topInset);
            if (safeTopInset != clamped) {
                safeTopInset = clamped;
                invalidate();
            }
        }

        /** 系统栏/手势区只在控制条上让位，尺子绘制区不受影响。值未变时不动，避免多余的布局请求。 */
        void applyBarInsets(int padH, int padV, int bottomInset) {
            int left = padH;
            int top = padV;
            int right = padH;
            int bottom = padV + Math.max(0, bottomInset);
            if (bar.getPaddingLeft() == left && bar.getPaddingTop() == top
                    && bar.getPaddingRight() == right && bar.getPaddingBottom() == bottom) {
                return;
            }
            bar.setPadding(left, top, right, bottom);
            invalidate();
        }

        /** 可测量高度：整屏减去底部控制条高度。 */
        private float usableHeight() {
            float barH = bar == null ? 0f : bar.getHeight();
            return Math.max(0f, getHeight() - barH);
        }

        private void clampCursor() {
            float max = usableHeight();
            if (max <= 0f) return; // 尚未完成布局，先不夹取，避免把游标钉死在 0
            if (!cursorInit) {
                cursorInit = true;
                cursorY = max * 0.35f;
            } else {
                cursorY = clampCursorY(cursorY, max);
            }
            if (!caliperInit) {
                caliperInit = true;
                caliperY1 = max * 0.25f;
                caliperY2 = max * 0.60f;
            } else {
                caliperY1 = clampCursorY(caliperY1, max);
                caliperY2 = clampCursorY(caliperY2, max);
            }
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            clampCursor();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            float usable = usableHeight();
            if (usable <= 0f) {
                return super.onTouchEvent(event);
            }
            float touchY = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    if (touchY > usable) {
                        return false;
                    }
                    clampCursor();
                    if (caliperMode) {
                        activeCaliperHandle = selectCaliperHandle(touchY, caliperY1, caliperY2);
                        float lineY = activeCaliperHandle == 1 ? caliperY1 : caliperY2;
                        float grabRadius = dpPx(36f);
                        if (Math.abs(touchY - lineY) <= grabRadius) {
                            dragOffset = lineY - touchY;
                        } else {
                            dragOffset = 0f;
                            if (activeCaliperHandle == 1) {
                                caliperY1 = clampCursorY(touchY, usable);
                            } else {
                                caliperY2 = clampCursorY(touchY, usable);
                            }
                        }
                    } else {
                        singleDragging = true;
                        cursorY = clampCursorY(touchY, usable);
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (caliperMode) {
                        if (activeCaliperHandle == 0) {
                            activeCaliperHandle = selectCaliperHandle(touchY, caliperY1, caliperY2);
                            dragOffset = 0f;
                        }
                        float nextY = clampCursorY(touchY + dragOffset, usable);
                        if (activeCaliperHandle == 1) {
                            caliperY1 = nextY;
                        } else {
                            caliperY2 = nextY;
                        }
                    } else if (singleDragging) {
                        cursorY = clampCursorY(touchY, usable);
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    activeCaliperHandle = 0;
                    dragOffset = 0f;
                    singleDragging = false;
                    clampCursor();
                    invalidate();
                    performClick();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    activeCaliperHandle = 0;
                    dragOffset = 0f;
                    singleDragging = false;
                    clampCursor();
                    invalidate();
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            clampCursor();
            float w = getWidth();
            float usable = usableHeight();
            if (usable <= 0f || w <= 0f) return;

            // 1. 绘制贴边刻度
            if (scaleMode == ScaleMode.DUAL) {
                drawMetricScale(canvas, w, usable, false, true);
                drawImperialScale(canvas, w, usable, true, true);
            } else if (scaleMode == ScaleMode.IMPERIAL) {
                drawImperialScale(canvas, w, usable, rightEdge, false);
            } else {
                drawMetricScale(canvas, w, usable, rightEdge, false);
            }

            // 起点 / 卡尺操作说明
            textPaint.setTextSize(spPx(10.5f));
            textPaint.setFakeBoldText(false);
            textPaint.setColor(0xFF5E7A7C);
            float hintPad = dpPx(8f);
            String hintText = caliperMode
                    ? "拖动上下两条黄线卡住物体两端（避开挖孔/圆角）"
                    : "0 = 屏幕显示顶层（挖孔/刘海处刻度可能被遮挡）";
            if (scaleMode == ScaleMode.DUAL) {
                textPaint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(hintText, w * 0.5f, usable - hintPad, textPaint);
            } else {
                textPaint.setTextAlign(rightEdge ? Paint.Align.RIGHT : Paint.Align.LEFT);
                canvas.drawText(hintText, rightEdge ? w - hintPad : hintPad, usable - hintPad, textPaint);
            }

            // 2. 游标线与卡尺高亮带
            float measuredMm;
            if (caliperMode) {
                float topY = Math.min(caliperY1, caliperY2);
                float botY = Math.max(caliperY1, caliperY2);
                measuredMm = caliperDeltaMm(caliperY1, caliperY2, usable, pxPerMm);

                // 半透明高亮测量区间
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x2865CEC1);
                canvas.drawRect(0f, topY, w, botY, paint);

                drawCursorLine(canvas, w, caliperY1, activeCaliperHandle == 1, true, "▲");
                drawCursorLine(canvas, w, caliperY2, activeCaliperHandle == 2, true, "▼");
            } else {
                measuredMm = Math.max(0f, cursorY / pxPerMm);
                drawCursorLine(canvas, w, cursorY, singleDragging, false, null);
            }

            // 3. 实时水平仪 HUD 或无传感器说明（先定位并绘制，记录边界供读数卡片避让）
            boolean hasOverlay = false;
            if (levelEnabled) {
                drawLevelHud(canvas, w, usable, overlayRect);
                hasOverlay = true;
            } else if (sensorNotice != null) {
                drawSensorNotice(canvas, w, usable, sensorNotice, overlayRect);
                hasOverlay = true;
            }

            // 4. 读数卡片（最后绘制，避让顶部安全区、活动游标线与浮层，窄高下也保持可读）
            drawMeasureCard(canvas, w, usable, measuredMm, hasOverlay ? overlayRect : null);
        }

        private void drawMetricScale(Canvas canvas, float w, float usable, boolean onRight, boolean dualMode) {
            float baselineStroke = dpPx(1f);
            float baseLineX = onRight ? (w - baselineStroke * 0.5f) : (baselineStroke * 0.5f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xFF344E52);
            paint.setStrokeWidth(baselineStroke);
            canvas.drawLine(baseLineX, 0f, baseLineX, usable, paint);

            float labelSize = spPx(11f);
            textPaint.setColor(0xFFC3D6D4);
            textPaint.setTextSize(labelSize);
            textPaint.setFakeBoldText(false);
            textPaint.setTextAlign(onRight ? Paint.Align.RIGHT : Paint.Align.LEFT);

            float cmLen = dpPx(dualMode ? 24f : 28f);
            float halfCmLen = dpPx(dualMode ? 16f : 18f);
            float mmLen = dpPx(dualMode ? 9f : 10f);
            float cmStroke = dpPx(1.5f);
            float halfCmStroke = dpPx(1.1f);
            float mmStroke = dpPx(0.7f);
            float labelGap = dpPx(5f);
            float textOffset = labelSize * 0.35f;

            int totalMm = (int) (usable / pxPerMm);
            for (int mm = 0; mm <= totalMm; mm++) {
                float y = mm * pxPerMm;
                boolean isCm = mm % 10 == 0;
                boolean isHalfCm = mm % 5 == 0;

                float markLen;
                if (isCm) {
                    markLen = cmLen;
                    paint.setStrokeWidth(cmStroke);
                    paint.setColor(accentColor);
                } else if (isHalfCm) {
                    markLen = halfCmLen;
                    paint.setStrokeWidth(halfCmStroke);
                    paint.setColor(0xFF7E9896);
                } else {
                    markLen = mmLen;
                    paint.setStrokeWidth(mmStroke);
                    paint.setColor(0xFF446266);
                }

                float labelY = (y < labelSize) ? labelSize : (y + textOffset);
                if (onRight) {
                    canvas.drawLine(w, y, w - markLen, y, paint);
                    if (isCm) {
                        String text = (mm == 0) ? "0 cm" : String.valueOf(mm / 10);
                        canvas.drawText(text, w - markLen - labelGap, labelY, textPaint);
                    }
                } else {
                    canvas.drawLine(0f, y, markLen, y, paint);
                    if (isCm) {
                        String text = (mm == 0) ? "0 cm" : String.valueOf(mm / 10);
                        canvas.drawText(text, markLen + labelGap, labelY, textPaint);
                    }
                }
            }
        }

        private void drawLevelHud(Canvas canvas, float w, float usable, RectF outBounds) {
            float displayDeg = zeroActive
                    ? SensorMath.relativeAngle(filteredTiltDeg, zeroOffsetDeg)
                    : filteredTiltDeg;
            boolean locked = SensorMath.isLevelLocked(displayDeg, LEVEL_LOCK_TOLERANCE_DEG);
            float cardOff = SensorMath.signedOffsetFromCardinal(displayDeg);
            float bubbleNorm = SensorMath.bubble(cardOff, BUBBLE_MAX_DEG);

            float margin = dpPx(12f);
            float rulerKeepout = Math.min(w * 0.32f, dpPx(118f));
            float hudW = Math.min(dpPx(212f), Math.max(dpPx(156f), w - rulerKeepout - margin * 2f));
            float hudH = dpPx(usingAccelerometer ? 116f : 98f);
            float hudLeft = (scaleMode == ScaleMode.DUAL)
                    ? (w - hudW) * 0.5f
                    : (rightEdge ? margin : (w - hudW - margin));
            float hudTop = pickOverlayTop(
                    safeTopInset, usable, hudH,
                    dpPx(12f), dpPx(38f), dpPx(16f),
                    caliperMode,
                    caliperMode ? caliperY1 : cursorY,
                    caliperY2);

            outBounds.set(hudLeft, hudTop, hudLeft + hudW, hudTop + hudH);
            float cornerR = dpPx(12f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xE6162427);
            canvas.drawRoundRect(outBounds, cornerR, cornerR, paint);

            int lockColor = 0xFF4CD964;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dpPx(locked ? 1.8f : 1f));
            paint.setColor(locked ? lockColor : accentColor);
            canvas.drawRoundRect(outBounds, cornerR, cornerR, paint);

            // 顶部标题与锁定状态
            float cx = hudLeft + hudW / 2f;
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSize(spPx(11f));
            textPaint.setColor(0xFF92ABAB);
            canvas.drawText(zeroActive ? "水平仪（相对零位）" : "水平仪", hudLeft + dpPx(10f), hudTop + dpPx(17f), textPaint);

            String lockBadge;
            if (locked) {
                boolean nearNinety = Math.abs(Math.abs(displayDeg) - 90f) <= 45f;
                lockBadge = nearNinety ? "✓ 90° 锁定" : "✓ 0° 锁定";
            } else {
                lockBadge = String.format(Locale.US, "偏 %.1f°", SensorMath.distanceToCardinal(displayDeg));
            }
            textPaint.setTextAlign(Paint.Align.RIGHT);
            textPaint.setColor(locked ? lockColor : 0xFFFFD166);
            textPaint.setFakeBoldText(locked);
            canvas.drawText(lockBadge, hudLeft + hudW - dpPx(10f), hudTop + dpPx(17f), textPaint);

            // 主角度数字读数
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(spPx(22f));
            textPaint.setFakeBoldText(true);
            textPaint.setColor(locked ? lockColor : Color.WHITE);
            String degText = levelPrimed
                    ? String.format(Locale.US, "%+.1f°", displayDeg)
                    : "读取中…";
            canvas.drawText(degText, cx, hudTop + dpPx(46f), textPaint);

            // 水平气泡条
            float trackLeft = hudLeft + dpPx(14f);
            float trackRight = hudLeft + hudW - dpPx(14f);
            float trackCy = hudTop + dpPx(72f);
            float trackH = dpPx(14f);
            RectF track = new RectF(trackLeft, trackCy - trackH / 2f, trackRight, trackCy + trackH / 2f);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFF0D1719);
            canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dpPx(0.8f));
            paint.setColor(0xFF3B5559);
            canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, paint);

            // 中央 ±0.5° 锁定标记线
            float centerGap = dpPx(9f);
            paint.setColor(locked ? lockColor : 0xFF65CEC1);
            paint.setStrokeWidth(dpPx(1f));
            canvas.drawLine(cx - centerGap, trackCy - trackH / 2f, cx - centerGap, trackCy + trackH / 2f, paint);
            canvas.drawLine(cx + centerGap, trackCy - trackH / 2f, cx + centerGap, trackCy + trackH / 2f, paint);

            // 气泡圆点
            float bubbleR = trackH * 0.42f;
            float travel = Math.max(0f, (trackRight - trackLeft) / 2f - bubbleR - dpPx(2f));
            float bx = cx + bubbleNorm * travel;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(locked ? lockColor : 0xFFFFD166);
            canvas.drawCircle(bx, trackCy, bubbleR, paint);

            if (usingAccelerometer) {
                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setFakeBoldText(false);
                textPaint.setTextSize(spPx(10f));
                textPaint.setColor(0xFF92ABAB);
                canvas.drawText("加速度计模式：静止测量更准", cx, hudTop + hudH - dpPx(8f), textPaint);
            }
        }

        private void drawSensorNotice(Canvas canvas, float w, float usable, String note, RectF outBounds) {
            float margin = dpPx(12f);
            float rulerKeepout = Math.min(w * 0.28f, dpPx(100f));
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSize(spPx(10f));
            float maxW = Math.max(dpPx(140f), w - rulerKeepout - margin * 2f);
            float boxW = Math.min(maxW, Math.max(dpPx(150f), textPaint.measureText(note) + dpPx(20f)));
            float boxH = dpPx(34f);
            float left = (scaleMode == ScaleMode.DUAL)
                    ? (w - boxW) * 0.5f
                    : (rightEdge ? margin : (w - boxW - margin));
            float top = pickOverlayTop(
                    safeTopInset, usable, boxH,
                    dpPx(12f), dpPx(38f), dpPx(12f),
                    caliperMode,
                    caliperMode ? caliperY1 : cursorY,
                    caliperY2);
            outBounds.set(left, top, left + boxW, top + boxH);
            float cornerR = dpPx(8f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xCC1B2B2E);
            canvas.drawRoundRect(outBounds, cornerR, cornerR, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dpPx(0.8f));
            paint.setColor(0xFF5B6E72);
            canvas.drawRoundRect(outBounds, cornerR, cornerR, paint);

            textPaint.setColor(0xFFC3D6D4);
            canvas.drawText(note, left + boxW / 2f, top + boxH * 0.65f, textPaint);
        }

        private void drawImperialScale(Canvas canvas, float w, float usable, boolean onRight, boolean dualMode) {
            float baselineStroke = dpPx(1f);
            float baseLineX = onRight ? (w - baselineStroke * 0.5f) : (baselineStroke * 0.5f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xFF344E52);
            paint.setStrokeWidth(baselineStroke);
            canvas.drawLine(baseLineX, 0f, baseLineX, usable, paint);

            float labelSize = spPx(11f);
            textPaint.setColor(0xFFC3D6D4);
            textPaint.setTextSize(labelSize);
            textPaint.setFakeBoldText(false);
            textPaint.setTextAlign(onRight ? Paint.Align.RIGHT : Paint.Align.LEFT);

            float inchLen = dpPx(dualMode ? 24f : 28f);
            float halfLen = dpPx(dualMode ? 19f : 22f);
            float quarterLen = dpPx(dualMode ? 15f : 17f);
            float eighthLen = dpPx(dualMode ? 11f : 12.5f);
            float sixteenthLen = dpPx(dualMode ? 7.5f : 8.5f);

            float inchStroke = dpPx(1.5f);
            float halfStroke = dpPx(1.2f);
            float quarterStroke = dpPx(1.0f);
            float eighthStroke = dpPx(0.8f);
            float sixteenthStroke = dpPx(0.6f);
            float labelGap = dpPx(5f);
            float textOffset = labelSize * 0.35f;

            double pxPerSixteenth = (MM_PER_INCH / 16.0d) * pxPerMm;
            int totalSixteenths = pxPerSixteenth > 0d ? (int) (usable / pxPerSixteenth) : 0;
            for (int s = 0; s <= totalSixteenths; s++) {
                float y = inchSixteenthPx(s, pxPerMm);
                boolean isInch = s % 16 == 0;
                boolean isHalf = s % 8 == 0;
                boolean isQuarter = s % 4 == 0;
                boolean isEighth = s % 2 == 0;

                float markLen;
                if (isInch) {
                    markLen = inchLen;
                    paint.setStrokeWidth(inchStroke);
                    paint.setColor(accentColor);
                } else if (isHalf) {
                    markLen = halfLen;
                    paint.setStrokeWidth(halfStroke);
                    paint.setColor(0xFF9EB5B3);
                } else if (isQuarter) {
                    markLen = quarterLen;
                    paint.setStrokeWidth(quarterStroke);
                    paint.setColor(0xFF7E9896);
                } else if (isEighth) {
                    markLen = eighthLen;
                    paint.setStrokeWidth(eighthStroke);
                    paint.setColor(0xFF5C7B7E);
                } else {
                    markLen = sixteenthLen;
                    paint.setStrokeWidth(sixteenthStroke);
                    paint.setColor(0xFF446266);
                }

                float labelY = (y < labelSize) ? labelSize : (y + textOffset);
                if (onRight) {
                    canvas.drawLine(w, y, w - markLen, y, paint);
                    if (isInch) {
                        String text = (s == 0) ? "0 in" : (s / 16) + "\"";
                        canvas.drawText(text, w - markLen - labelGap, labelY, textPaint);
                    }
                } else {
                    canvas.drawLine(0f, y, markLen, y, paint);
                    if (isInch) {
                        String text = (s == 0) ? "0 in" : (s / 16) + "\"";
                        canvas.drawText(text, markLen + labelGap, labelY, textPaint);
                    }
                }
            }
        }

        private void drawCursorLine(Canvas canvas, float w, float y, boolean active,
                                    boolean drawGripPill, String gripGlyph) {
            int lineColor = active ? 0xFFFFE082 : 0xFFFFD166;
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(lineColor);
            paint.setStrokeWidth(dpPx(active ? 2.4f : 1.6f));
            canvas.drawLine(0f, y, w, y, paint);

            // 边缘三角滑块指示
            float triW = dpPx(12f);
            float triHalfH = dpPx(7f);
            paint.setStyle(Paint.Style.FILL);
            if (scaleMode == ScaleMode.DUAL) {
                drawEdgeTriangle(canvas, 0f, triW, y, triHalfH);
                drawEdgeTriangle(canvas, w, w - triW, y, triHalfH);
            } else if (rightEdge) {
                drawEdgeTriangle(canvas, w, w - triW, y, triHalfH);
            } else {
                drawEdgeTriangle(canvas, 0f, triW, y, triHalfH);
            }

            // 卡尺模式下在游标线上绘制清晰的圆角拖动把手
            if (drawGripPill) {
                float pillW = dpPx(44f);
                float pillH = dpPx(20f);
                float pillR = dpPx(10f);
                float pillCx = scaleMode == ScaleMode.DUAL
                        ? w * 0.5f
                        : (rightEdge ? w * 0.32f : w * 0.68f);
                handleRect.set(pillCx - pillW * 0.5f, y - pillH * 0.5f,
                        pillCx + pillW * 0.5f, y + pillH * 0.5f);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(active ? 0xFFFFE082 : 0xFFFFD166);
                canvas.drawRoundRect(handleRect, pillR, pillR, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dpPx(1f));
                paint.setColor(0xFF0D1719);
                canvas.drawRoundRect(handleRect, pillR, pillR, paint);

                if (gripGlyph != null) {
                    textPaint.setColor(0xFF0D1719);
                    textPaint.setTextSize(spPx(10f));
                    textPaint.setFakeBoldText(true);
                    textPaint.setTextAlign(Paint.Align.CENTER);
                    canvas.drawText(gripGlyph, pillCx, y + spPx(3.5f), textPaint);
                }
            }
        }

        private void drawEdgeTriangle(Canvas canvas, float tipX, float baseX, float y, float halfH) {
            triPath.reset();
            triPath.moveTo(tipX, y);
            triPath.lineTo(baseX, y - halfH);
            triPath.lineTo(baseX, y + halfH);
            triPath.close();
            canvas.drawPath(triPath, paint);
        }

        private void drawMeasureCard(Canvas canvas, float w, float usable, float mm,
                                     RectF overlayBounds) {
            float sideReserve = scaleMode == ScaleMode.DUAL ? dpPx(112f) : dpPx(32f);
            float cardW = Math.min(dpPx(216f), Math.max(dpPx(148f), w - sideReserve));
            float cardH = dpPx(88f);
            float cardMargin = dpPx(14f);
            float cornerR = dpPx(12f);

            float cx = w * 0.5f;
            float cardLeft = cx - cardW * 0.5f;
            float cardRight = cx + cardW * 0.5f;
            float avoidTop = Float.NaN;
            float avoidBottom = Float.NaN;
            if (overlayBounds != null
                    && horizontalSpansOverlap(cardLeft, cardRight, overlayBounds.left, overlayBounds.right)) {
                avoidTop = overlayBounds.top;
                avoidBottom = overlayBounds.bottom;
            }
            float cy = caliperMode
                    ? pickCardCenterY(usable, cardH, cardMargin, safeTopInset, avoidTop, avoidBottom, true, caliperY1, caliperY2)
                    : pickCardCenterY(usable, cardH, cardMargin, safeTopInset, avoidTop, avoidBottom, false, cursorY, cursorY);

            cardRect.set(cardLeft, cy - cardH * 0.5f, cardRight, cy + cardH * 0.5f);
            paint.setColor(0xEE1B2B2E);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(cardRect, cornerR, cornerR, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dpPx(1.2f));
            paint.setColor(accentColor);
            canvas.drawRoundRect(cardRect, cornerR, cornerR, paint);

            float maxTextW = cardW - dpPx(16f);
            String caption = caliperMode ? "卡尺间距（拖动双黄线）" : "滑动黄线对齐物体边缘";
            String primary = formatReadoutPrimary(mm, scaleMode);
            String secondary = formatReadoutSecondary(mm, scaleMode);

            textPaint.setTextAlign(Paint.Align.CENTER);

            textPaint.setColor(0xFF92ABAB);
            textPaint.setFakeBoldText(false);
            drawFittedCenteredText(canvas, caption, cx, cy - dpPx(20f), spPx(11f), maxTextW);

            textPaint.setColor(0xFFFFFFFF);
            textPaint.setFakeBoldText(true);
            float primarySp = scaleMode == ScaleMode.DUAL ? 17f : 21f;
            drawFittedCenteredText(canvas, primary, cx, cy + dpPx(8f), spPx(primarySp), maxTextW);

            textPaint.setColor(0xFF65CEC1);
            textPaint.setFakeBoldText(false);
            drawFittedCenteredText(canvas, secondary, cx, cy + dpPx(29f), spPx(13f), maxTextW);
        }

        private void drawFittedCenteredText(Canvas canvas, String text, float cx, float baselineY,
                                            float desiredSizePx, float maxWidthPx) {
            textPaint.setTextSize(desiredSizePx);
            float measured = textPaint.measureText(text);
            if (measured > maxWidthPx && maxWidthPx > 0f) {
                float scale = maxWidthPx / measured;
                textPaint.setTextSize(Math.max(spPx(9f), desiredSizePx * scale));
            }
            canvas.drawText(text, cx, baselineY, textPaint);
        }
    }

    /** 全屏交互式量角器视图：顶部读数区 + 可拖动顶点与双射线画布 + 底部控制条。 */
    static final class ProtractorDialogView extends LinearLayout {
        private static final float GRAVITY_SMOOTH_ALPHA = 0.22f;

        private final int accentColor;
        private final LinearLayout topHud;
        private final TextView angleReadout;
        private final TextView detailReadout;
        private final TextView sensorNoteView;
        private final ProtractorCanvasView canvasView;
        private final LinearLayout bottomBar;
        private final Button zeroRefBtn;
        private final Button snapBtn;
        private final Button gravityBtn;

        private final SensorSession sensorSession;
        private final boolean hasGravitySensor;
        private final boolean usingAccelerometer;
        private boolean gravityEnabled = false;
        private boolean gravityPrimed = false;
        private float gravityTiltDeg = 0f;

        ProtractorDialogView(Context context, int accentColor, Runnable onClose) {
            super(context);
            this.accentColor = accentColor;
            setOrientation(VERTICAL);
            setBackgroundColor(Color.parseColor("#0D1719"));

            SensorManager sm = Sensors.manager(context);
            Sensor gravity = Sensors.firstOf(sm, Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER);
            this.hasGravitySensor = gravity != null;
            this.usingAccelerometer = gravity != null && gravity.getType() == Sensor.TYPE_ACCELEROMETER;

            SensorEventListener gravityListener = new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent e) {
                    if (e.values == null || e.values.length < 2) {
                        return;
                    }
                    float raw = SensorMath.edgeTiltDeg(e.values);
                    if (!gravityPrimed) {
                        gravityTiltDeg = raw;
                        gravityPrimed = true;
                    } else {
                        gravityTiltDeg = SensorMath.smoothSignedAngle(
                                gravityTiltDeg, raw, GRAVITY_SMOOTH_ALPHA);
                    }
                    canvasView.setGravityReference(true, gravityTiltDeg);
                    refreshReadouts();
                }

                @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {
                }
            };
            this.sensorSession = hasGravitySensor ? new SensorSession(sm, gravityListener, gravity) : null;

            // 顶部读数 HUD（安全区由 applySafeInsets 负责）
            topHud = new LinearLayout(context);
            topHud.setOrientation(VERTICAL);
            topHud.setBackgroundColor(Color.parseColor("#132023"));
            int padH = dp(context, 14);
            int padV = dp(context, 10);
            topHud.setPadding(padH, padV, padH, padV);

            angleReadout = new TextView(context);
            angleReadout.setTextSize(20);
            angleReadout.setTextColor(Color.WHITE);
            topHud.addView(angleReadout, new LinearLayout.LayoutParams(-1, -2));

            detailReadout = new TextView(context);
            detailReadout.setTextSize(12);
            detailReadout.setTextColor(Color.parseColor("#92ABAB"));
            topHud.addView(detailReadout, new LinearLayout.LayoutParams(-1, -2));

            sensorNoteView = new TextView(context);
            sensorNoteView.setTextSize(11);
            sensorNoteView.setTextColor(Color.parseColor("#FFD166"));
            sensorNoteView.setVisibility(View.GONE);
            topHud.addView(sensorNoteView, new LinearLayout.LayoutParams(-1, -2));

            addView(topHud, new LinearLayout.LayoutParams(-1, -2));

            // 交互式量角器画布
            canvasView = new ProtractorCanvasView(context, accentColor, this::refreshReadouts);
            addView(canvasView, new LinearLayout.LayoutParams(-1, 0, 1f));

            // 底部控制条
            bottomBar = new LinearLayout(context);
            bottomBar.setOrientation(VERTICAL);
            bottomBar.setBackgroundColor(Color.parseColor("#CC0D1719"));
            bottomBar.setPadding(dp(context, 10), dp(context, 10), dp(context, 10), dp(context, 10));

            HorizontalScrollView scroller = new HorizontalScrollView(context);
            scroller.setHorizontalScrollBarEnabled(false);
            scroller.setFillViewport(true);

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int gap = dp(context, 8);

            zeroRefBtn = createActionBtn(context, "设边1为零位", Color.parseColor("#26383B"));
            zeroRefBtn.setOnClickListener(v -> {
                canvasView.toggleZeroReference();
                updateControls();
                refreshReadouts();
            });
            row.addView(zeroRefBtn, btnLp(0));

            snapBtn = createActionBtn(context, "5°吸附：关", Color.parseColor("#26383B"));
            snapBtn.setOnClickListener(v -> {
                canvasView.toggleSnap();
                updateControls();
                refreshReadouts();
            });
            row.addView(snapBtn, btnLp(gap));

            gravityBtn = createActionBtn(context, hasGravitySensor ? "重力线：关" : "无重力传感器",
                    hasGravitySensor ? Color.parseColor("#26383B") : Color.parseColor("#3B4648"));
            gravityBtn.setEnabled(hasGravitySensor);
            gravityBtn.setOnClickListener(v -> toggleGravityRef());
            row.addView(gravityBtn, btnLp(gap));

            Button resetBtn = createActionBtn(context, "重置", Color.parseColor("#26383B"));
            resetBtn.setOnClickListener(v -> {
                canvasView.resetGeometry();
                updateControls();
                refreshReadouts();
            });
            row.addView(resetBtn, btnLp(gap));

            Button closeBtn = createActionBtn(context, "✕ 退出", accentColor);
            closeBtn.setOnClickListener(v -> {
                stopSensor();
                onClose.run();
            });
            row.addView(closeBtn, btnLp(gap));

            scroller.addView(row, new FrameLayout.LayoutParams(-2, -2));
            bottomBar.addView(scroller, new LinearLayout.LayoutParams(-1, -2));
            addView(bottomBar, new LinearLayout.LayoutParams(-1, -2));

            if (!hasGravitySensor) {
                sensorNoteView.setText("本机没有重力或加速度传感器，重力水平参考线已禁用。");
                sensorNoteView.setVisibility(View.VISIBLE);
            }
            updateControls();
            refreshReadouts();
        }

        private Button createActionBtn(Context context, String label, int bgColor) {
            Button b = new Button(context);
            b.setText(label);
            b.setTextSize(12);
            b.setTextColor(Color.WHITE);
            b.setBackgroundColor(bgColor);
            b.setAllCaps(false);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            int ph = dp(context, 12);
            int pv = dp(context, 8);
            b.setPadding(ph, pv, ph, pv);
            return b;
        }

        private LinearLayout.LayoutParams btnLp(int leftMargin) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = leftMargin;
            return lp;
        }

        void applySafeInsets(int topInset, int bottomInset) {
            int ph = dp(getContext(), 14);
            int pt = dp(getContext(), 10) + Math.max(0, topInset);
            int pbTop = dp(getContext(), 10);
            if (topHud.getPaddingTop() != pt) {
                topHud.setPadding(ph, pt, ph, pbTop);
            }
            int bh = dp(getContext(), 10);
            int bb = dp(getContext(), 10) + Math.max(0, bottomInset);
            if (bottomBar.getPaddingBottom() != bb) {
                bottomBar.setPadding(bh, bh, bh, bb);
            }
        }

        private void toggleGravityRef() {
            if (!hasGravitySensor || sensorSession == null) {
                return;
            }
            if (gravityEnabled) {
                stopSensor();
            } else {
                gravityPrimed = false;
                if (sensorSession.start()) {
                    gravityEnabled = true;
                    canvasView.setGravityReference(true, gravityTiltDeg);
                    if (usingAccelerometer) {
                        sensorNoteView.setText("已改用加速度计代替重力传感器，静止测量更准。");
                        sensorNoteView.setVisibility(View.VISIBLE);
                    } else {
                        sensorNoteView.setVisibility(View.GONE);
                    }
                    updateControls();
                    refreshReadouts();
                } else {
                    gravityEnabled = false;
                    sensorNoteView.setText("传感器注册失败，无法开启重力参考线。");
                    sensorNoteView.setVisibility(View.VISIBLE);
                    updateControls();
                }
            }
        }

        void stopSensor() {
            if (sensorSession != null) {
                sensorSession.stop();
            }
            gravityEnabled = false;
            gravityPrimed = false;
            canvasView.setGravityReference(false, 0f);
            if (hasGravitySensor) {
                sensorNoteView.setVisibility(View.GONE);
            }
            updateControls();
            refreshReadouts();
        }

        private void updateControls() {
            boolean zeroOn = canvasView.isZeroRefActive();
            zeroRefBtn.setText(zeroOn ? "清除零位" : "设边1为零位");
            zeroRefBtn.setBackgroundColor(zeroOn ? Color.parseColor("#3A635E") : Color.parseColor("#26383B"));

            boolean snapOn = canvasView.isSnapEnabled();
            snapBtn.setText(snapOn ? "5°吸附：开" : "5°吸附：关");
            snapBtn.setBackgroundColor(snapOn ? Color.parseColor("#3A635E") : Color.parseColor("#26383B"));

            if (hasGravitySensor) {
                gravityBtn.setText(gravityEnabled ? "重力线：开" : "重力线：关");
                gravityBtn.setBackgroundColor(gravityEnabled ? accentColor : Color.parseColor("#26383B"));
            }
        }

        private void refreshReadouts() {
            float interior = canvasView.interiorAngleDeg();
            float supplementary = SensorMath.supplementaryAngle(interior);
            angleReadout.setText(String.format(Locale.US, "夹角 %.1f°   ｜   补角 %.1f°", interior, supplementary));

            float rayA = canvasView.rayARelativeDeg();
            float rayB = canvasView.rayBRelativeDeg();
            StringBuilder detail = new StringBuilder();
            detail.append(String.format(Locale.US, "边1 %.1f° · 边2 %.1f°", rayA, rayB));
            if (canvasView.isZeroRefActive()) {
                detail.append(" · 自定义零位");
            }
            if (canvasView.isSnapEnabled()) {
                detail.append(" · 5°吸附");
            }
            if (gravityEnabled) {
                detail.append(gravityPrimed
                        ? String.format(Locale.US, " · 重力倾角 %+.1f°", gravityTiltDeg)
                        : " · 重力读取中…");
            }
            detailReadout.setText(detail.toString());
        }
    }

    /**
     * 全屏交互量角器画布：支持拖动顶点 V 与两条射线手柄 A、B，绘制 360° 刻度盘、
     * 夹角扇形与可选重力水平参考线。
     */
    static final class ProtractorCanvasView extends View {
        private static final int DRAG_NONE = 0;
        private static final int DRAG_VERTEX = 1;
        private static final int DRAG_RAY_A = 2;
        private static final int DRAG_RAY_B = 3;
        private static final float SNAP_STEP_DEG = 5f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dashedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int accentColor;
        private final Runnable onChange;

        private boolean initialized = false;
        private float vx, vy;
        private float ax, ay;
        private float bx, by;
        private int activeDrag = DRAG_NONE;

        private float zeroRefDeg = 0f;
        private boolean zeroRefActive = false;
        private boolean snapEnabled = false;
        private boolean gravityRefActive = false;
        private float gravityTiltDeg = 0f;

        ProtractorCanvasView(Context context, int accentColor, Runnable onChange) {
            super(context);
            this.accentColor = accentColor;
            this.onChange = onChange;
            paint.setStrokeCap(Paint.Cap.ROUND);
            dashedPaint.setStyle(Paint.Style.STROKE);
            dashedPaint.setStrokeWidth(3f);
            dashedPaint.setColor(Color.parseColor("#4CD964"));
            dashedPaint.setPathEffect(new DashPathEffect(new float[]{18f, 12f}, 0f));
        }

        boolean isZeroRefActive() {
            return zeroRefActive;
        }

        boolean isSnapEnabled() {
            return snapEnabled;
        }

        void toggleZeroReference() {
            if (zeroRefActive) {
                zeroRefDeg = 0f;
                zeroRefActive = false;
            } else {
                zeroRefDeg = SensorMath.rayAngleDeg(vx, vy, ax, ay);
                zeroRefActive = true;
            }
            invalidate();
        }

        void toggleSnap() {
            snapEnabled = !snapEnabled;
            if (snapEnabled && initialized) {
                snapHandleToStep(true);
                snapHandleToStep(false);
            }
            invalidate();
        }

        void setGravityReference(boolean active, float tiltDeg) {
            this.gravityRefActive = active;
            this.gravityTiltDeg = tiltDeg;
            invalidate();
        }

        void resetGeometry() {
            zeroRefDeg = 0f;
            zeroRefActive = false;
            initialized = false;
            initGeometryIfNeeded(getWidth(), getHeight());
            if (snapEnabled && initialized) {
                snapHandleToStep(true);
                snapHandleToStep(false);
            }
            invalidate();
        }

        float interiorAngleDeg() {
            if (!initialized) {
                return 45f;
            }
            return SensorMath.angleBetweenPoints(vx, vy, ax, ay, bx, by);
        }

        float rayARelativeDeg() {
            if (!initialized) {
                return 0f;
            }
            return SensorMath.normalizeHeading(SensorMath.rayAngleDeg(vx, vy, ax, ay) - zeroRefDeg);
        }

        float rayBRelativeDeg() {
            if (!initialized) {
                return 45f;
            }
            return SensorMath.normalizeHeading(SensorMath.rayAngleDeg(vx, vy, bx, by) - zeroRefDeg);
        }

        private void initGeometryIfNeeded(int w, int h) {
            if (w <= 0 || h <= 0) {
                return;
            }
            float margin = dp(getContext(), 28f);
            if (!initialized) {
                vx = w * 0.5f;
                vy = h * 0.55f;
                float r = Math.max(dp(getContext(), 90f), Math.min(w, h) * 0.34f);
                ax = clampX(vx + r, w, margin);
                ay = clampY(vy, h, margin);
                double radB = Math.toRadians(-45d);
                bx = clampX(vx + (float) (Math.cos(radB) * r), w, margin);
                by = clampY(vy + (float) (Math.sin(radB) * r), h, margin);
                initialized = true;
            } else {
                vx = clampX(vx, w, margin);
                vy = clampY(vy, h, margin);
                ax = clampX(ax, w, margin);
                ay = clampY(ay, h, margin);
                bx = clampX(bx, w, margin);
                by = clampY(by, h, margin);
            }
        }

        private void snapHandleToStep(boolean isA) {
            float hx = isA ? ax : bx;
            float hy = isA ? ay : by;
            float dist = (float) Math.hypot(hx - vx, hy - vy);
            float minDist = dp(getContext(), 48f);
            if (dist < minDist) {
                dist = minDist;
            }
            float rawDeg = SensorMath.rayAngleDeg(vx, vy, hx, hy);
            float snappedDeg = SensorMath.snapAngleDeg(rawDeg - zeroRefDeg, SNAP_STEP_DEG) + zeroRefDeg;
            double rad = Math.toRadians(snappedDeg);
            float margin = dp(getContext(), 24f);
            float nx = clampX(vx + (float) (Math.cos(rad) * dist), getWidth(), margin);
            float ny = clampY(vy + (float) (Math.sin(rad) * dist), getHeight(), margin);
            if (isA) {
                ax = nx;
                ay = ny;
            } else {
                bx = nx;
                by = ny;
            }
        }

        private static float clampX(float x, float w, float margin) {
            return Math.max(margin, Math.min(Math.max(margin, w - margin), x));
        }

        private static float clampY(float y, float h, float margin) {
            return Math.max(margin, Math.min(Math.max(margin, h - margin), y));
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            initGeometryIfNeeded(w, h);
            if (onChange != null) {
                onChange.run();
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!initialized) {
                return super.onTouchEvent(event);
            }
            float x = event.getX();
            float y = event.getY();
            float margin = dp(getContext(), 24f);
            float hitRadius = dp(getContext(), 42f);

            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float dV = (float) Math.hypot(x - vx, y - vy);
                    float dA = (float) Math.hypot(x - ax, y - ay);
                    float dB = (float) Math.hypot(x - bx, y - by);
                    if (dV <= hitRadius && dV <= dA && dV <= dB) {
                        activeDrag = DRAG_VERTEX;
                    } else if (dA <= hitRadius && dA <= dB) {
                        activeDrag = DRAG_RAY_A;
                    } else if (dB <= hitRadius) {
                        activeDrag = DRAG_RAY_B;
                    } else {
                        // 点在空白处时就近吸附最近的一条射线，便于单手快速测角
                        activeDrag = (dA <= dB) ? DRAG_RAY_A : DRAG_RAY_B;
                        updateRayPosition(activeDrag == DRAG_RAY_A, x, y, margin);
                    }
                    ViewParent parent = getParent();
                    if (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true);
                    }
                    if (onChange != null) {
                        onChange.run();
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (activeDrag == DRAG_VERTEX) {
                        float nx = clampX(x, getWidth(), margin);
                        float ny = clampY(y, getHeight(), margin);
                        float dx = nx - vx;
                        float dy = ny - vy;
                        vx = nx;
                        vy = ny;
                        ax = clampX(ax + dx, getWidth(), margin);
                        ay = clampY(ay + dy, getHeight(), margin);
                        bx = clampX(bx + dx, getWidth(), margin);
                        by = clampY(by + dy, getHeight(), margin);
                    } else if (activeDrag == DRAG_RAY_A) {
                        updateRayPosition(true, x, y, margin);
                    } else if (activeDrag == DRAG_RAY_B) {
                        updateRayPosition(false, x, y, margin);
                    }
                    if (onChange != null) {
                        onChange.run();
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    activeDrag = DRAG_NONE;
                    performClick();
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    activeDrag = DRAG_NONE;
                    invalidate();
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        private void updateRayPosition(boolean isA, float tx, float ty, float margin) {
            float clampedX = clampX(tx, getWidth(), margin);
            float clampedY = clampY(ty, getHeight(), margin);
            if (snapEnabled) {
                float dist = Math.max(dp(getContext(), 48f), (float) Math.hypot(clampedX - vx, clampedY - vy));
                float rawDeg = SensorMath.rayAngleDeg(vx, vy, clampedX, clampedY);
                float snapped = SensorMath.snapAngleDeg(rawDeg - zeroRefDeg, SNAP_STEP_DEG) + zeroRefDeg;
                double rad = Math.toRadians(snapped);
                clampedX = clampX(vx + (float) (Math.cos(rad) * dist), getWidth(), margin);
                clampedY = clampY(vy + (float) (Math.sin(rad) * dist), getHeight(), margin);
            }
            if (isA) {
                ax = clampedX;
                ay = clampedY;
            } else {
                bx = clampedX;
                by = clampedY;
            }
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            initGeometryIfNeeded(w, h);

            float dialRadius = Math.max(dp(getContext(), 88f), Math.min(w, h) * 0.36f);

            // 1. 360° 刻度盘（跟随零位参考旋转）
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f);
            paint.setColor(Color.parseColor("#2B4246"));
            canvas.drawCircle(vx, vy, dialRadius, paint);
            canvas.drawCircle(vx, vy, dialRadius * 0.55f, paint);

            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSize(dp(getContext(), 10f));
            for (int deg = 0; deg < 360; deg += 5) {
                double rad = Math.toRadians(deg + zeroRefDeg);
                boolean isMajor = deg % 30 == 0;
                boolean isMid = deg % 10 == 0;
                float tickLen = isMajor ? dp(getContext(), 14f)
                        : (isMid ? dp(getContext(), 9f) : dp(getContext(), 5f));
                paint.setStrokeWidth(isMajor ? 2.4f : 1.2f);
                paint.setColor(deg == 0 ? accentColor : (isMajor ? Color.parseColor("#87A6A4") : Color.parseColor("#3E585C")));
                float cos = (float) Math.cos(rad);
                float sin = (float) Math.sin(rad);
                canvas.drawLine(vx + cos * (dialRadius - tickLen), vy + sin * (dialRadius - tickLen),
                        vx + cos * dialRadius, vy + sin * dialRadius, paint);

                if (isMajor) {
                    float labelR = dialRadius + dp(getContext(), 14f);
                    textPaint.setColor(deg == 0 ? accentColor : Color.parseColor("#92ABAB"));
                    canvas.drawText(deg + "°", vx + cos * labelR,
                            vy + sin * labelR + dp(getContext(), 3.5f), textPaint);
                }
            }

            // 零位基准线
            double zeroRad = Math.toRadians(zeroRefDeg);
            paint.setStrokeWidth(1.6f);
            paint.setColor(Color.parseColor("#4D65CEC1"));
            canvas.drawLine(vx - (float) Math.cos(zeroRad) * dialRadius,
                    vy - (float) Math.sin(zeroRad) * dialRadius,
                    vx + (float) Math.cos(zeroRad) * dialRadius,
                    vy + (float) Math.sin(zeroRad) * dialRadius, paint);

            // 2. 可选重力水平参考线（穿过顶点，实时随手机姿态水平）
            if (gravityRefActive) {
                double gRad = Math.toRadians(gravityTiltDeg);
                float span = Math.max(w, h);
                float gx = (float) Math.cos(gRad) * span;
                float gy = (float) Math.sin(gRad) * span;
                canvas.drawLine(vx - gx, vy - gy, vx + gx, vy + gy, dashedPaint);

                textPaint.setTextAlign(Paint.Align.LEFT);
                textPaint.setColor(Color.parseColor("#4CD964"));
                textPaint.setTextSize(dp(getContext(), 11f));
                canvas.drawText("重力水平线", vx + (float) Math.cos(gRad) * (dialRadius * 0.62f),
                        vy + (float) Math.sin(gRad) * (dialRadius * 0.62f) - dp(getContext(), 6f), textPaint);
            }

            // 3. 两条射线之间的内角扇形弧
            float angleA = SensorMath.rayAngleDeg(vx, vy, ax, ay);
            float angleB = SensorMath.rayAngleDeg(vx, vy, bx, by);
            float sweep = SensorMath.wrapSignedAngle(angleB - angleA);
            float arcR = dialRadius * 0.42f;
            RectF arcOval = new RectF(vx - arcR, vy - arcR, vx + arcR, vy + arcR);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.parseColor("#3365CEC1"));
            canvas.drawArc(arcOval, angleA, sweep, true, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f);
            paint.setColor(accentColor);
            canvas.drawArc(arcOval, angleA, sweep, false, paint);

            // 扇形中点标出当前夹角
            double midRad = Math.toRadians(angleA + sweep / 2f);
            float textR = arcR + dp(getContext(), 22f);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(true);
            textPaint.setTextSize(dp(getContext(), 15f));
            textPaint.setColor(Color.WHITE);
            canvas.drawText(String.format(Locale.US, "%.1f°", interiorAngleDeg()),
                    vx + (float) Math.cos(midRad) * textR,
                    vy + (float) Math.sin(midRad) * textR + dp(getContext(), 5f), textPaint);

            // 4. 两条射线与拖拽手柄
            drawRay(canvas, ax, ay, Color.parseColor("#FFD166"), "边1", activeDrag == DRAG_RAY_A);
            drawRay(canvas, bx, by, Color.parseColor("#65CEC1"), "边2", activeDrag == DRAG_RAY_B);

            // 5. 可拖动顶点
            float vR = dp(getContext(), 11f);
            if (activeDrag == DRAG_VERTEX) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(3f);
                paint.setColor(Color.parseColor("#80FFFFFF"));
                canvas.drawCircle(vx, vy, vR + dp(getContext(), 8f), paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(vx, vy, vR, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f);
            paint.setColor(accentColor);
            canvas.drawCircle(vx, vy, vR, paint);

            // 底部交互提示
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSize(dp(getContext(), 11f));
            textPaint.setColor(Color.parseColor("#6F8D90"));
            canvas.drawText("拖动白色顶点移动圆心，拖动边1/边2手柄对齐物体夹角",
                    w / 2f, h - dp(getContext(), 10f), textPaint);
        }

        private void drawRay(Canvas canvas, float hx, float hy, int color, String label, boolean active) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(active ? 5f : 3.5f);
            paint.setColor(color);
            canvas.drawLine(vx, vy, hx, hy, paint);

            float handleR = dp(getContext(), 14f);
            if (active) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(3f);
                paint.setColor(color);
                canvas.drawCircle(hx, hy, handleR + dp(getContext(), 8f), paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            canvas.drawCircle(hx, hy, handleR, paint);

            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(true);
            textPaint.setTextSize(dp(getContext(), 10f));
            textPaint.setColor(Color.parseColor("#0D1719"));
            canvas.drawText(label, hx, hy + dp(getContext(), 3.5f), textPaint);
        }
    }

    /** 实物全屏竖直校准视图：参照物预设条 + 两参照线 + 拖动/微调 + 明确保存。 */
    static final class CardCalibrateView extends LinearLayout {
        private final float hwDefault;
        private final Runnable onClose;
        private final int accentColor;
        private final int inkColor;
        private final RulerCalibrateCanvas canvasView;
        private final TextView readout;
        private final SeekBar bar;
        private final Button saveBtn;
        private final Button[] presetButtons = new Button[PRESETS.length];
        private final LinearLayout customRow;
        private final EditText customInput;
        private final TextView customHint;
        private final float[] pxPerMm;
        private String referenceId;
        private float referenceMm;
        private String referenceLabel;
        private float customMm;
        private boolean customInputValid = true;
        private boolean updatingCustomField = false;

        CardCalibrateView(Context context, float initialPxPerMm, float hwDefault,
                          String initialRefId, float initialCustomMm,
                          int accentColor, int inkColor, CalibrationSink sink, Runnable onClose) {
            super(context);
            this.hwDefault = hwDefault;
            this.onClose = onClose;
            this.accentColor = accentColor;
            this.inkColor = inkColor;
            this.pxPerMm = new float[] { clampPxPerMm(initialPxPerMm) };
            this.customMm = SensorMath.isValidCustomReferenceMm(initialCustomMm)
                    ? initialCustomMm : DEFAULT_CUSTOM_MM;

            CalibrationPreset initialPreset = findPreset(initialRefId);
            this.referenceId = initialPreset.id;
            this.referenceMm = initialPreset.isCustom() ? this.customMm : initialPreset.lengthMm;
            this.referenceLabel = referenceLabelFor(this.referenceId, this.customMm);

            setOrientation(VERTICAL);
            setBackgroundColor(Color.parseColor("#0D1719"));
            int pad = dp(context, 16);
            setPadding(pad, pad, pad, pad);

            addText(context, "选择参照物并平放在屏幕上，竖直对齐两参照线", 15, 0xFFFFFFFF, 0);
            addText(context, "让参照物上下边缘分别贴合两线；拖动下线或用滑杆微调。"
                    + "两线按真实毫米间距绘制，不缩放。若空间不足，请换用更短参照物或竖屏校准。",
                    12, 0xFF92ABAB, 4);

            // 预设选择条：ISO 银行卡、常见硬币、自定义长度
            HorizontalScrollView presetScroll = new HorizontalScrollView(context);
            presetScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout presetStrip = new LinearLayout(context);
            presetStrip.setOrientation(HORIZONTAL);
            presetStrip.setGravity(Gravity.CENTER_VERTICAL);
            int chipGap = dp(context, 6);
            for (int i = 0; i < PRESETS.length; i++) {
                final CalibrationPreset preset = PRESETS[i];
                Button chip = new Button(context);
                chip.setText(preset.chipLabel);
                chip.setTextSize(12);
                chip.setTextColor(Color.WHITE);
                chip.setAllCaps(false);
                int padH = dp(context, 10);
                int padV = dp(context, 4);
                chip.setPadding(padH, padV, padH, padV);
                chip.setMinWidth(0);
                chip.setMinimumWidth(0);
                chip.setOnClickListener(v -> selectPreset(preset));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, dp(context, 48));
                if (i > 0) clp.leftMargin = chipGap;
                presetStrip.addView(chip, clp);
                presetButtons[i] = chip;
            }
            presetScroll.addView(presetStrip, new ViewGroup.LayoutParams(-2, -2));
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, -2);
            scrollLp.topMargin = dp(context, 8);
            addView(presetScroll, scrollLp);

            // 自定义毫米输入行（仅在选择「自定义」时展示）
            customRow = new LinearLayout(context);
            customRow.setOrientation(HORIZONTAL);
            customRow.setGravity(Gravity.CENTER_VERTICAL);
            customInput = new EditText(context);
            customInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            customInput.setTextColor(Color.WHITE);
            customInput.setHintTextColor(0xFF78909C);
            customInput.setHint("10.0 ~ 150.0");
            customInput.setTextSize(13);
            customInput.setSingleLine(true);
            customInput.setBackgroundColor(Color.parseColor("#18282B"));
            int inputPad = dp(context, 8);
            customInput.setPadding(inputPad, dp(context, 4), inputPad, dp(context, 4));
            customInput.setText(String.format(Locale.US, "%.1f", this.customMm));
            customInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    if (updatingCustomField) return;
                    if (PRESET_ID_CUSTOM.equals(referenceId)) {
                        applyCustomInputText(s == null ? "" : s.toString());
                    }
                }
            });

            customHint = new TextView(context);
            customHint.setText("mm（10.0 ~ 150.0）");
            customHint.setTextSize(12);
            customHint.setTextColor(0xFF92ABAB);

            Button applyCustomBtn = createSmallButton(context, "应用", Color.parseColor("#26383B"),
                    () -> applyCustomInputText(customInput.getText() == null ? "" : customInput.getText().toString()));

            LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(dp(context, 108), dp(context, 48));
            customRow.addView(customInput, inputLp);
            LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(0, -2, 1f);
            hintLp.leftMargin = dp(context, 8);
            customRow.addView(customHint, hintLp);
            LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(-2, dp(context, 48));
            applyLp.leftMargin = dp(context, 6);
            customRow.addView(applyCustomBtn, applyLp);

            LinearLayout.LayoutParams customRowLp = new LinearLayout.LayoutParams(-1, -2);
            customRowLp.topMargin = dp(context, 6);
            addView(customRow, customRowLp);

            readout = new TextView(context);
            readout.setTextSize(13);
            readout.setTextColor(0xFF65CEC1);
            LinearLayout.LayoutParams readoutLp = new LinearLayout.LayoutParams(-1, -2);
            readoutLp.topMargin = dp(context, 6);
            addView(readout, readoutLp);

            canvasView = new RulerCalibrateCanvas(context, this.accentColor, this.inkColor);
            canvasView.setReference(this.referenceMm, this.referenceLabel);
            canvasView.setPxPerMm(pxPerMm[0]);
            canvasView.setOnCalibrateListener(this::applyCalibration);
            // 画布量出真实高度后才能判断「是否越界」，量完要重算一次状态文案
            canvasView.setOnLayoutListener(this::refreshStatus);
            LinearLayout.LayoutParams canvasLp = new LinearLayout.LayoutParams(-1, 0, 1f);
            canvasLp.topMargin = dp(context, 6);
            addView(canvasView, canvasLp);

            bar = new SeekBar(context);
            bar.setMax(Math.round((MAX_PX_PER_MM - MIN_PX_PER_MM) * 100));
            bar.setProgress(progressOf(pxPerMm[0]));
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser) {
                        applyCalibration(MIN_PX_PER_MM + progress / 100f);
                    }
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {
                    applyCalibration(pxPerMm[0]);
                }
            });
            addView(bar, new LinearLayout.LayoutParams(-1, dp(context, 48)));

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            int margin = dp(context, 4);
            row.addView(createSmallButton(context, "-0.1", Color.parseColor("#26383B"),
                    () -> applyCalibration(pxPerMm[0] - 0.1f)), weightParams(margin, dp(context, 40), 1f));
            row.addView(createSmallButton(context, "+0.1", Color.parseColor("#26383B"),
                    () -> applyCalibration(pxPerMm[0] + 0.1f)), weightParams(margin, dp(context, 40), 1f));
            row.addView(createSmallButton(context, "还原估计值", Color.parseColor("#5B6E72"),
                    () -> applyCalibration(this.hwDefault)), weightParams(margin, dp(context, 40), 1.2f));
            addView(row, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout actionRow = new LinearLayout(context);
            actionRow.setOrientation(HORIZONTAL);
            actionRow.addView(createSmallButton(context, "取消（不保存）", Color.parseColor("#5B6E72"), onClose),
                    weightParams(margin, dp(context, 44), 1f));
            saveBtn = createSmallButton(context, "✓ 保存校准", accentColor, () -> {
                sink.onCalibrated(pxPerMm[0], referenceId, referenceMm);
                onClose.run();
            });
            actionRow.addView(saveBtn, weightParams(margin, dp(context, 44), 1.3f));
            addView(actionRow, new LinearLayout.LayoutParams(-1, -2));

            updatePresetUi();
            refreshStatus();
        }

        private void selectPreset(CalibrationPreset preset) {
            this.referenceId = preset.id;
            if (preset.isCustom()) {
                updatingCustomField = true;
                customInput.setText(String.format(Locale.US, "%.1f", customMm));
                updatingCustomField = false;
                customInputValid = SensorMath.isValidCustomReferenceMm(customMm);
                this.referenceMm = customMm;
            } else {
                customInputValid = true;
                this.referenceMm = preset.lengthMm;
            }
            this.referenceLabel = referenceLabelFor(this.referenceId, this.customMm);
            canvasView.setReference(this.referenceMm, this.referenceLabel);
            updatePresetUi();
            refreshStatus();
        }

        private void applyCustomInputText(String raw) {
            String trimmed = raw == null ? "" : raw.trim();
            try {
                float parsed = Float.parseFloat(trimmed);
                if (SensorMath.isValidCustomReferenceMm(parsed)) {
                    customMm = parsed;
                    customInputValid = true;
                    referenceMm = parsed;
                    referenceLabel = referenceLabelFor(PRESET_ID_CUSTOM, customMm);
                    customHint.setText("mm（10.0 ~ 150.0）");
                    customHint.setTextColor(0xFF92ABAB);
                    canvasView.setReference(referenceMm, referenceLabel);
                } else {
                    customInputValid = false;
                    customHint.setText("范围需在 10.0 ~ 150.0 mm");
                    customHint.setTextColor(0xFFD98A5B);
                }
            } catch (NumberFormatException ignored) {
                customInputValid = false;
                customHint.setText("请输入有效数字（10.0 ~ 150.0）");
                customHint.setTextColor(0xFFD98A5B);
            }
            refreshStatus();
        }

        private void updatePresetUi() {
            int inactiveColor = Color.parseColor("#26383B");
            for (int i = 0; i < PRESETS.length; i++) {
                boolean active = PRESETS[i].id.equals(referenceId);
                presetButtons[i].setBackgroundColor(active ? accentColor : inactiveColor);
                presetButtons[i].setTextColor(active ? Color.parseColor("#0D1719") : Color.WHITE);
            }
            boolean isCustom = PRESET_ID_CUSTOM.equals(referenceId);
            customRow.setVisibility(isCustom ? VISIBLE : GONE);
        }

        private static LinearLayout.LayoutParams weightParams(int margin, int height, float weight) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, height, weight);
            lp.setMargins(margin, 0, margin, 0);
            return lp;
        }

        private void addText(Context context, String text, int sizeSp, int color, int topMargin) {
            TextView tv = new TextView(context);
            tv.setText(text);
            tv.setTextSize(sizeSp);
            tv.setTextColor(color);
            tv.setLineSpacing(dp(context, 3), 1f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = topMargin;
            addView(tv, lp);
        }

        /** 唯一写入口：拖动、滑杆、微调都走这里，保证 UI 与画布始终同步。 */
        private void applyCalibration(float value) {
            pxPerMm[0] = clampPxPerMm(value);
            canvasView.setPxPerMm(pxPerMm[0]);
            bar.setProgress(progressOf(pxPerMm[0]));
            refreshStatus();
        }

        private void refreshStatus() {
            float spacing = canvasView.drawnSpacingMm();
            boolean clipped = canvasView.isClipped();
            readout.setText(String.format(Locale.US,
                    "当前设定 %.2f px/mm｜%s｜两线间距 %.2f mm（目标 %.2f mm）%s",
                    pxPerMm[0], referenceLabel, spacing, referenceMm,
                    clipped ? String.format(Locale.US,
                            "｜已顶到可显示区域边界，两线间距不再是 %.2f mm，请调小或换短参照物", referenceMm) : ""));
            boolean feasible = canvasView.canFitReference();
            boolean canSave = customInputValid && feasible;
            saveBtn.setEnabled(canSave);
            if (!customInputValid) {
                saveBtn.setText("请输入 10.0 ~ 150.0 mm");
            } else {
                saveBtn.setText(feasible ? "✓ 保存校准" : "当前间距已越界，不能保存");
            }
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            canvasView.setPxPerMm(pxPerMm[0]);
            refreshStatus();
        }
    }

    /**
     * 两参照线画布：顶部固定线为 0，第二线与之相距 referenceMm × px/mm 像素。
     * 拖动改变的是 px/mm（物理尺度），不是图形缩放；线条被动态限制在可显示区域内。
     */
    static final class RulerCalibrateCanvas extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int accentColor;
        private final int inkColor;
        private float pxPerMm = MIN_PX_PER_MM;
        private float referenceMm = DEFAULT_CARD_MM;
        private String referenceLabel = PRESETS[0].displayLabel;
        private float dragOffset = 0f;
        private boolean dragging = false;
        private CalibrateListener listener;
        private Runnable layoutListener;

        interface CalibrateListener {
            void onCalibrate(float pxPerMm);
        }

        RulerCalibrateCanvas(Context context, int accentColor, int inkColor) {
            super(context);
            this.accentColor = accentColor;
            this.inkColor = inkColor;
            setBackgroundColor(Color.parseColor("#0A1113"));
            setPadding(0, 0, 0, 0);
        }

        void setOnCalibrateListener(CalibrateListener l) {
            this.listener = l;
        }

        void setOnLayoutListener(Runnable l) {
            this.layoutListener = l;
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (layoutListener != null) {
                layoutListener.run();
            }
        }

        void setReference(float mm, String label) {
            if (mm > 0f && !Float.isNaN(mm) && !Float.isInfinite(mm)) {
                this.referenceMm = mm;
            }
            if (label != null && !label.isEmpty()) {
                this.referenceLabel = label;
            }
            invalidate();
        }

        void setPxPerMm(float value) {
            this.pxPerMm = clampPxPerMm(value);
            invalidate();
        }

        private float availableHeight() {
            return Math.max(0f, getHeight() - getPaddingTop() - getPaddingBottom());
        }

        /** 顶部参照线位置：固定为内容顶部。 */
        private float anchor() {
            return getPaddingTop();
        }

        /** 当前实际绘制的两线间距（px），顶到边界时会被夹住。 */
        private float spacingPx() {
            return SensorMath.referenceSpacingPx(referenceMm, pxPerMm, availableHeight());
        }

        /** 当前实际绘制的两线间距（mm）；顶到边界时小于目标值。 */
        float drawnSpacingMm() {
            if (availableHeight() <= 0f) {
                return referenceMm; // 尚未布局：先按目标值显示，避免闪出 0.00 mm
            }
            return spacingPx() / Math.max(0.1f, pxPerMm);
        }

        boolean isClipped() {
            float avail = availableHeight();
            if (avail <= 0f) return false; // 尚未布局，先不报警
            return SensorMath.isReferenceClipped(referenceMm, pxPerMm, avail);
        }

        /**
         * 是否还能做「全尺度」校准：当前设定的参照长度在可见高度内不越界。
         * 越界时两线间距已不等于 referenceMm，此时保存出来的比例是错的，必须拦住。
         */
        boolean canFitReference() {
            float avail = availableHeight();
            if (avail <= 0f) return true; // 尚未布局，先允许
            return SensorMath.canFitReference(referenceMm, pxPerMm, avail);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;

            float a = anchor();
            float b = a + spacingPx();
            boolean clipped = isClipped();

            // 参照线
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f);
            paint.setColor(accentColor);
            canvas.drawLine(0, a, w, a, paint);
            paint.setColor(clipped ? Color.parseColor("#D98A5B") : Color.parseColor("#FFD166"));
            canvas.drawLine(0, b, w, b, paint);

            // 每 5 mm 的辅助格纹，方便目视判断是否贴合边缘
            paint.setStrokeWidth(1.2f);
            paint.setColor(Color.parseColor("#3A5459"));
            int count = (int) ((b - a) / (5f * pxPerMm));
            float tickLen = Math.min(w * 0.22f, 90f);
            for (int i = 1; i < count; i++) {
                float y = a + i * 5f * pxPerMm;
                canvas.drawLine(0, y, tickLen, y, paint);
                if (i % 2 == 0) {
                    canvas.drawLine(w - tickLen, y, w, y, paint);
                }
            }

            // 标注
            textPaint.setTextSize(26f);
            textPaint.setColor(inkColor);
            textPaint.setTextAlign(Paint.Align.LEFT);
            canvas.drawText("上线（固定 0｜" + referenceLabel + "）", 18f, Math.max(30f, a - 14f), textPaint);

            textPaint.setColor(clipped ? Color.parseColor("#D98A5B") : Color.parseColor("#FFD166"));
            canvas.drawText(String.format(Locale.US, "下线：拖动贴合物体｜间距 %.2f mm", (b - a) / pxPerMm),
                    18f, (b + 34f <= h - 6f) ? b + 34f : Math.max(24f, b - 16f), textPaint);

            textPaint.setColor(Color.parseColor("#78909C"));
            textPaint.setTextSize(22f);
            textPaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("↕ 按住并上下拖动", w - 18f, Math.max(58f, a + 42f), textPaint);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float b = anchor() + spacingPx();
                    float t = event.getY();
                    // 记住手指与下线的相对位置；若从空白处按下就直接吸附到手指
                    dragOffset = (Math.abs(t - b) <= 140f) ? (b - t) : 0f;
                    dragging = true;
                    ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (!dragging) return true;
                    float wantedPx = (event.getY() + dragOffset) - anchor();
                    // 拖动上限受可显示区域约束：线始终跟着手指，不会一边越界一边读数
                    float value = SensorMath.draggedPxPerMm(wantedPx, referenceMm, availableHeight());
                    if (Math.abs(value - pxPerMm) > 0.001f) {
                        pxPerMm = value;
                        if (listener != null) listener.onCalibrate(pxPerMm);
                        invalidate();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    dragging = false;
                    dragOffset = 0f;
                    if (listener != null) listener.onCalibrate(pxPerMm);
                    performClick();
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    dragging = false;
                    dragOffset = 0f;
                    invalidate();
                    return true;
                }
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override public boolean performClick() {
            return super.performClick();
        }
    }

    /** 嵌入式预览与量角器画布（按当前校准比例示意与测角，不作为物理参照）。 */
    static final class RulerPreviewView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final int accentColor;
        private final int inkColor;
        private final int mutedColor;
        private float pxPerMm;
        private ScaleMode scaleMode = ScaleMode.METRIC;
        private boolean protractor;
        private final float[] points = new float[6];
        private int pointCount;

        RulerPreviewView(Context context, int accentColor, int inkColor, int mutedColor) {
            super(context);
            this.accentColor = accentColor;
            this.inkColor = inkColor;
            this.mutedColor = mutedColor;
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setPxPerMm(float value) {
            this.pxPerMm = value;
            invalidate();
        }

        void setScaleMode(ScaleMode mode) {
            this.scaleMode = mode == null ? ScaleMode.METRIC : mode;
            invalidate();
        }

        boolean isProtractor() {
            return protractor;
        }

        void setProtractor(boolean value) {
            this.protractor = value;
            this.pointCount = 0;
            invalidate();
        }

        private float dpPx(float value) {
            return dpF(getContext(), value);
        }

        private float spPx(float value) {
            return spF(getContext(), value);
        }

        /** 旋转/尺寸变化后把已记录的三个点夹回新边界，避免旧坐标画到画布外。 */
        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            for (int i = 0; i < pointCount; i++) {
                points[i * 2] = Math.max(0f, Math.min(w, points[i * 2]));
                points[i * 2 + 1] = Math.max(0f, Math.min(h, points[i * 2 + 1]));
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (pxPerMm <= 0f || w <= 0f || h <= 0f) return;

            if (protractor) {
                drawProtractor(canvas, w, h);
            } else {
                drawRuler(canvas, w, h);
            }
        }

        private void drawRuler(Canvas canvas, float w, float h) {
            if (scaleMode == ScaleMode.IMPERIAL) {
                drawImperialPreview(canvas, w, h, false);
            } else if (scaleMode == ScaleMode.DUAL) {
                drawMetricPreview(canvas, w, h, true);
                drawImperialPreview(canvas, w, h, true);
            } else {
                drawMetricPreview(canvas, w, h, false);
            }
        }

        private void drawMetricPreview(Canvas canvas, float w, float h, boolean compactDual) {
            float baseStroke = dpPx(1f);
            float baseY = h - baseStroke;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(baseStroke);
            paint.setColor(mutedColor);
            canvas.drawLine(0f, baseY, w, baseY, paint);

            float textSize = spPx(compactDual ? 10.5f : 11.5f);
            paint.setTextSize(textSize);
            float majorLen = compactDual ? Math.min(h * 0.28f, dpPx(28f)) : Math.min(h * 0.45f, dpPx(44f));
            float midLen = compactDual ? Math.min(h * 0.19f, dpPx(19f)) : Math.min(h * 0.28f, dpPx(28f));
            float minorLen = compactDual ? Math.min(h * 0.11f, dpPx(11f)) : Math.min(h * 0.16f, dpPx(16f));
            float majorStroke = dpPx(1.2f);
            float minorStroke = dpPx(0.7f);
            float labelGap = dpPx(3f);
            float zeroMargin = dpPx(2f);

            int totalMm = (int) (w / pxPerMm);
            for (int mm = 0; mm <= totalMm; mm++) {
                float x = mm * pxPerMm;
                boolean major = mm % 10 == 0;
                boolean mid = mm % 5 == 0;
                float len = major ? majorLen : (mid ? midLen : minorLen);
                paint.setStrokeWidth(major ? majorStroke : minorStroke);
                paint.setColor(major ? accentColor : mutedColor);
                canvas.drawLine(x, baseY, x, baseY - len, paint);
                if (major) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(inkColor);
                    paint.setTextAlign(mm == 0 ? Paint.Align.LEFT : Paint.Align.CENTER);
                    String label = mm == 0 ? "0 cm" : String.valueOf(mm / 10);
                    float lx = mm == 0 ? zeroMargin : x;
                    canvas.drawText(label, lx, baseY - len - labelGap, paint);
                    paint.setStyle(Paint.Style.STROKE);
                }
            }
        }

        private void drawImperialPreview(Canvas canvas, float w, float h, boolean topEdge) {
            float baseStroke = dpPx(1f);
            float baseY = topEdge ? baseStroke : (h - baseStroke);
            float dir = topEdge ? 1f : -1f;

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(baseStroke);
            paint.setColor(mutedColor);
            canvas.drawLine(0f, baseY, w, baseY, paint);

            float textSize = spPx(topEdge ? 10.5f : 11.5f);
            paint.setTextSize(textSize);
            float inchLen = topEdge ? Math.min(h * 0.28f, dpPx(28f)) : Math.min(h * 0.45f, dpPx(44f));
            float halfLen = inchLen * 0.76f;
            float quarterLen = inchLen * 0.58f;
            float eighthLen = inchLen * 0.42f;
            float sixteenthLen = inchLen * 0.28f;
            float majorStroke = dpPx(1.2f);
            float minorStroke = dpPx(0.7f);
            float labelGap = dpPx(3f);
            float zeroMargin = dpPx(2f);

            double pxPerSixteenth = (MM_PER_INCH / 16.0d) * pxPerMm;
            int totalSixteenths = pxPerSixteenth > 0d ? (int) (w / pxPerSixteenth) : 0;
            for (int s = 0; s <= totalSixteenths; s++) {
                float x = inchSixteenthPx(s, pxPerMm);
                boolean isInch = s % 16 == 0;
                boolean isHalf = s % 8 == 0;
                boolean isQuarter = s % 4 == 0;
                boolean isEighth = s % 2 == 0;
                float len = isInch ? inchLen
                        : (isHalf ? halfLen : (isQuarter ? quarterLen : (isEighth ? eighthLen : sixteenthLen)));
                paint.setStrokeWidth(isInch ? majorStroke : minorStroke);
                paint.setColor(isInch ? accentColor : mutedColor);
                canvas.drawLine(x, baseY, x, baseY + dir * len, paint);
                if (isInch) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(inkColor);
                    paint.setTextAlign(s == 0 ? Paint.Align.LEFT : Paint.Align.CENTER);
                    String label = s == 0 ? "0 in" : (s / 16) + "\"";
                    float lx = s == 0 ? zeroMargin : x;
                    float ly = topEdge
                            ? (baseY + len + textSize + labelGap * 0.5f)
                            : (baseY - len - labelGap);
                    canvas.drawText(label, lx, ly, paint);
                    paint.setStyle(Paint.Style.STROKE);
                }
            }
        }

        private void drawProtractor(Canvas canvas, float w, float h) {
            float bottomPad = dpPx(2f);
            float sidePad = dpPx(2f);
            float cy = h - bottomPad;
            float radius = Math.max(dpPx(8f), Math.min(w * 0.5f - sidePad, h - dpPx(4f)));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dpPx(1.2f));
            paint.setColor(inkColor);
            arcRect.set(w * 0.5f - radius, cy - radius, w * 0.5f + radius, cy + radius);
            canvas.drawArc(arcRect, 180f, 180f, false, paint);

            paint.setColor(mutedColor);
            paint.setStrokeWidth(dpPx(0.7f));
            float majorTick = dpPx(7f);
            float minorTick = dpPx(3.5f);
            for (int deg = 0; deg <= 180; deg += 5) {
                double rad = Math.toRadians(180 - deg);
                float inner = deg % 10 == 0 ? radius - majorTick : radius - minorTick;
                canvas.drawLine(w * 0.5f + (float) Math.cos(rad) * inner, cy - (float) Math.sin(rad) * inner,
                        w * 0.5f + (float) Math.cos(rad) * radius, cy - (float) Math.sin(rad) * radius, paint);
            }

            paint.setColor(accentColor);
            paint.setStyle(Paint.Style.FILL);
            float dotRadius = dpPx(4f);
            for (int i = 0; i < pointCount; i++) {
                canvas.drawCircle(points[i * 2], points[i * 2 + 1], dotRadius, paint);
            }
            paint.setColor(inkColor);
            paint.setTextAlign(Paint.Align.CENTER);
            if (pointCount == 3) {
                float angle = angleBetween();
                paint.setTextSize(spPx(14f));
                canvas.drawText(String.format(Locale.US, "%.1f°", angle), w * 0.5f, dpPx(17f), paint);
            } else {
                paint.setTextSize(spPx(11.5f));
                canvas.drawText("依次点：顶点 → 一条边 → 另一条边", w * 0.5f, dpPx(15f), paint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!protractor || pxPerMm <= 0f) {
                return super.onTouchEvent(event);
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    // 每轮重新开始，避免越界写入 points[i] 与旧点残留
                    if (pointCount >= 3) {
                        pointCount = 0;
                    }
                    float w = getWidth();
                    float h = getHeight();
                    points[pointCount * 2] = Math.max(0f, Math.min(w, event.getX()));
                    points[pointCount * 2 + 1] = Math.max(0f, Math.min(h, event.getY()));
                    pointCount++;
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    performClick();
                    return true;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_CANCEL:
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        private float angleBetween() {
            return SensorMath.angleBetweenPoints(
                    points[0], points[1], points[2], points[3], points[4], points[5]);
        }
    }
}
