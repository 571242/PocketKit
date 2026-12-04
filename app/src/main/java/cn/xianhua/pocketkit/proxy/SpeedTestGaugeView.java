package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 纯 Canvas 自绘专业网络测速仪表盘与实时双通道速率曲线视图。
 *
 * <p>特性：
 * <ul>
 *   <li>240° 非线性对数刻度表盘（0 / 5 / 20 / 50 / 100 / 250 / 500 / 1000 Mbps），兼顾普通宽带与千兆专线张力；</li>
 *   <li>中央大字号同屏双显 {@code Mbps} 与 {@code MB/s}（精确 ÷8 换算），配合平滑阻尼指针动画；</li>
 *   <li>底部实时绘制最近 60 个采样切片的下行/上行平滑曲线与半透明渐变填充区域，深浅色自适应。</li>
 * </ul>
 */
public final class SpeedTestGaugeView extends View {
    private static final float START_ANGLE = 150f;
    private static final float SWEEP_ANGLE = 240f;
    private static final float[] TICKS_MBPS = {0f, 5f, 20f, 50f, 100f, 250f, 500f, 1000f};
    private static final int MAX_SAMPLES = 60;

    private final boolean dark;
    private final int ink, muted, surface, accent;
    private final int downloadColor = Color.parseColor("#10B981");
    private final int uploadColor = Color.parseColor("#8B5CF6");

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bigTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint downLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint upLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF arcBounds = new RectF();
    private final Path wavePath = new Path();
    private final Path fillPath = new Path();

    private final List<Float> downHistory = new ArrayList<>();
    private final List<Float> upHistory = new ArrayList<>();

    private float targetMbps = 0f;
    private float displayMbps = 0f;
    private String stageLabel = "准备就绪";
    private boolean uploadPhase = false;
    private float peakMbps = 0f;

    public SpeedTestGaugeView(Context context, boolean dark, int ink, int muted, int surface, int accent) {
        super(context);
        this.dark = dark;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;

        float dp = getResources().getDisplayMetrics().density;
        float sp = getResources().getDisplayMetrics().scaledDensity;

        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        trackPaint.setStrokeWidth(14f * dp);
        trackPaint.setColor(dark ? Color.parseColor("#253652") : Color.parseColor("#E2EAF5"));

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setStrokeWidth(14f * dp);

        tickPaint.setTextSize(10f * sp);
        tickPaint.setColor(muted);
        tickPaint.setTextAlign(Paint.Align.CENTER);

        needlePaint.setStyle(Paint.Style.STROKE);
        needlePaint.setStrokeCap(Paint.Cap.ROUND);
        needlePaint.setStrokeWidth(3.5f * dp);
        needlePaint.setColor(ink);

        bigTextPaint.setColor(ink);
        bigTextPaint.setTextSize(34f * sp);
        bigTextPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        bigTextPaint.setTextAlign(Paint.Align.CENTER);

        subTextPaint.setColor(muted);
        subTextPaint.setTextSize(12.5f * sp);
        subTextPaint.setTextAlign(Paint.Align.CENTER);

        labelPaint.setColor(accent);
        labelPaint.setTextSize(12f * sp);
        labelPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        labelPaint.setTextAlign(Paint.Align.CENTER);

        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(Math.max(1f, dp * 0.7f));
        gridPaint.setColor(dark ? Color.parseColor("#263854") : Color.parseColor("#DCE5F2"));

        downLinePaint.setStyle(Paint.Style.STROKE);
        downLinePaint.setStrokeWidth(2.4f * dp);
        downLinePaint.setColor(downloadColor);

        upLinePaint.setStyle(Paint.Style.STROKE);
        upLinePaint.setStrokeWidth(2.4f * dp);
        upLinePaint.setColor(uploadColor);

        fillPaint.setStyle(Paint.Style.FILL);
    }

    /** 重置仪表盘与实时波形 */
    public void reset() {
        targetMbps = 0f;
        displayMbps = 0f;
        peakMbps = 0f;
        uploadPhase = false;
        stageLabel = "准备就绪";
        downHistory.clear();
        upHistory.clear();
        invalidate();
    }

    /** 更新阶段文案与瞬时速率样本（isUpload 为 true 时记入上行曲线，否则记入下行曲线） */
    public void updateLive(String stage, float mbps, boolean isUpload, boolean appendSample) {
        this.stageLabel = stage == null ? "" : stage;
        this.uploadPhase = isUpload;
        this.targetMbps = Math.max(0f, mbps);
        if (mbps > peakMbps) peakMbps = mbps;
        if (appendSample) {
            List<Float> list = isUpload ? upHistory : downHistory;
            list.add(Math.max(0f, mbps));
            while (list.size() > MAX_SAMPLES) {
                list.remove(0);
            }
        }
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        if (width <= 0) width = getResources().getDisplayMetrics().widthPixels;
        float dp = getResources().getDisplayMetrics().density;
        int desiredHeight = (int) (296f * dp);
        setMeasuredDimension(width, desiredHeight);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float dp = getResources().getDisplayMetrics().density;
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        // 指数阻尼平滑逼近目标速率
        if (Math.abs(displayMbps - targetMbps) > 0.05f) {
            displayMbps += (targetMbps - displayMbps) * 0.28f;
            postInvalidateOnAnimation();
        } else {
            displayMbps = targetMbps;
        }

        // === 1. 上半部 240° 速率仪表盘 ===
        float gaugeZoneH = 198f * dp;
        float cx = w / 2f;
        float radius = Math.min(w * 0.34f, gaugeZoneH * 0.48f);
        float cy = radius + 24f * dp;
        arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius);

        // 背景轨道弧
        canvas.drawArc(arcBounds, START_ANGLE, SWEEP_ANGLE, false, trackPaint);

        // 活跃进度渐变弧
        float progress = mapMbpsToFraction(displayMbps);
        int activeColor = uploadPhase ? uploadColor : downloadColor;
        arcPaint.setShader(new LinearGradient(
                cx - radius, cy, cx + radius, cy,
                accent, activeColor, Shader.TileMode.CLAMP));
        if (progress > 0.002f) {
            canvas.drawArc(arcBounds, START_ANGLE, SWEEP_ANGLE * progress, false, arcPaint);
        }

        // 刻度数值标签
        for (float tick : TICKS_MBPS) {
            float frac = mapMbpsToFraction(tick);
            double rad = Math.toRadians(START_ANGLE + SWEEP_ANGLE * frac);
            float tx = cx + (float) Math.cos(rad) * (radius - 23f * dp);
            float ty = cy + (float) Math.sin(rad) * (radius - 23f * dp) + 4f * dp;
            String label = tick >= 1000 ? "1G" : String.valueOf((int) tick);
            canvas.drawText(label, tx, ty, tickPaint);
        }

        // 指针指示线（沿外缘微短亮指针，避免遮挡中央大数字）
        double ptrRad = Math.toRadians(START_ANGLE + SWEEP_ANGLE * progress);
        float innerR = radius - 10f * dp;
        float outerR = radius + 10f * dp;
        needlePaint.setColor(activeColor);
        canvas.drawLine(
                cx + (float) Math.cos(ptrRad) * innerR,
                cy + (float) Math.sin(ptrRad) * innerR,
                cx + (float) Math.cos(ptrRad) * outerR,
                cy + (float) Math.sin(ptrRad) * outerR,
                needlePaint);

        // 中央核心数字（Mbps + MB/s 双单位）
        labelPaint.setColor(activeColor);
        canvas.drawText(stageLabel, cx, cy - 28f * dp, labelPaint);

        String mbpsText = displayMbps >= 100f
                ? String.format(Locale.ROOT, "%.0f", displayMbps)
                : String.format(Locale.ROOT, "%.1f", displayMbps);
        canvas.drawText(mbpsText, cx, cy + 12f * dp, bigTextPaint);

        float mbPerSec = displayMbps / 8f;
        String dualText = String.format(Locale.ROOT, "Mbps   ·   %.2f MB/s", mbPerSec);
        canvas.drawText(dualText, cx, cy + 34f * dp, subTextPaint);

        // === 2. 下半部实时动态双通道波形图 ===
        float chartLeft = 14f * dp;
        float chartRight = w - 14f * dp;
        float chartTop = gaugeZoneH + 10f * dp;
        float chartBottom = h - 18f * dp;
        float chartW = Math.max(1f, chartRight - chartLeft);
        float chartH = Math.max(1f, chartBottom - chartTop);

        // 浅网格背景线
        canvas.drawRect(chartLeft, chartTop, chartRight, chartBottom, gridPaint);
        canvas.drawLine(chartLeft, chartTop + chartH * 0.5f, chartRight, chartTop + chartH * 0.5f, gridPaint);

        float scaleMax = Math.max(10f, peakMbps * 1.15f);
        drawWaveSeries(canvas, downHistory, downloadColor, downLinePaint, chartLeft, chartTop, chartW, chartH, scaleMax);
        drawWaveSeries(canvas, upHistory, uploadColor, upLinePaint, chartLeft, chartTop, chartW, chartH, scaleMax);

        // 波形图角标（图例 + 峰值标尺）
        tickPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText("■ 下行   ■ 上行", chartLeft + 4f * dp, chartBottom + 13f * dp, tickPaint);
        tickPaint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(String.format(Locale.ROOT, "峰值 %.1f Mbps (%.2f MB/s)", peakMbps, peakMbps / 8f),
                chartRight, chartBottom + 13f * dp, tickPaint);
        tickPaint.setTextAlign(Paint.Align.CENTER);
    }

    private void drawWaveSeries(Canvas canvas, List<Float> samples, int color, Paint linePaint,
                                float left, float top, float width, float height, float maxVal) {
        int count = samples.size();
        if (count < 2) return;
        wavePath.reset();
        fillPath.reset();
        float stepX = width / Math.max(1, MAX_SAMPLES - 1);
        float startX = left + width - (count - 1) * stepX;

        for (int i = 0; i < count; i++) {
            float x = startX + i * stepX;
            float ratio = Math.min(1f, Math.max(0f, samples.get(i) / maxVal));
            float y = top + height - ratio * height;
            if (i == 0) {
                wavePath.moveTo(x, y);
                fillPath.moveTo(x, top + height);
                fillPath.lineTo(x, y);
            } else {
                wavePath.lineTo(x, y);
                fillPath.lineTo(x, y);
            }
        }
        float endX = startX + (count - 1) * stepX;
        fillPath.lineTo(endX, top + height);
        fillPath.close();

        fillPaint.setShader(new LinearGradient(
                0, top, 0, top + height,
                Color.argb(dark ? 78 : 54, Color.red(color), Color.green(color), Color.blue(color)),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        canvas.drawPath(fillPath, fillPaint);
        canvas.drawPath(wavePath, linePaint);
    }

    /** 将 0 ~ 1000 Mbps 非线性映射到 [0, 1] 表盘刻度，与 TICKS_MBPS 精确对齐 */
    private static float mapMbpsToFraction(float mbps) {
        if (mbps <= 0f) return 0f;
        int segs = TICKS_MBPS.length - 1;
        for (int i = 0; i < segs; i++) {
            if (mbps <= TICKS_MBPS[i + 1]) {
                float local = (mbps - TICKS_MBPS[i]) / (TICKS_MBPS[i + 1] - TICKS_MBPS[i]);
                return (i + local) / segs;
            }
        }
        return 1f;
    }
}
