package cn.xianhua.pocketkit.vault;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Custom {@link Canvas} view displaying a smooth circular TOTP countdown ring
 * and centered remaining-seconds readout.
 */
public final class TotpCountdownRingView extends View {

    private static final int DEFAULT_NORMAL_COLOR = 0xFF2264DC;
    private static final int DEFAULT_WARNING_COLOR = 0xFFD93025;
    private static final int DEFAULT_TRACK_COLOR = 0x2861718A;
    private static final int DEFAULT_TEXT_COLOR = 0xFF172D4D;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBounds = new RectF();

    private int normalColor = DEFAULT_NORMAL_COLOR;
    private int warningColor = DEFAULT_WARNING_COLOR;
    private int trackColor = DEFAULT_TRACK_COLOR;
    private int textColor = DEFAULT_TEXT_COLOR;

    private float fraction = 1.0f;
    private int remainingSeconds = TotpEngine.DEFAULT_PERIOD_SECONDS;

    public TotpCountdownRingView(Context context) {
        super(context);
        float density = context.getResources().getDisplayMetrics().density;
        float strokePx = Math.max(2f, 3.2f * density);

        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(strokePx);
        trackPaint.setColor(trackColor);

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(strokePx);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setColor(normalColor);

        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(12f * density);
        textPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        textPaint.setColor(textColor);
    }

    public void setPalette(int normalColor, int warningColor, int trackColor, int textColor) {
        this.normalColor = normalColor;
        this.warningColor = warningColor;
        this.trackColor = trackColor;
        this.textColor = textColor;
        trackPaint.setColor(trackColor);
        invalidate();
    }

    public void updateProgress(float remainingFraction, int remainingSeconds) {
        float clamped = Math.max(0f, Math.min(1f, remainingFraction));
        int sec = Math.max(0, remainingSeconds);
        if (Math.abs(clamped - this.fraction) < 0.002f && sec == this.remainingSeconds) {
            return;
        }
        this.fraction = clamped;
        this.remainingSeconds = sec;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth() - getPaddingLeft() - getPaddingRight();
        int height = getHeight() - getPaddingTop() - getPaddingBottom();
        float size = Math.min(width, height);
        if (size <= 0f) {
            return;
        }

        float stroke = arcPaint.getStrokeWidth();
        float inset = stroke / 2f + 1f;
        float cx = getPaddingLeft() + width / 2f;
        float cy = getPaddingTop() + height / 2f;
        float radius = (size / 2f) - inset;
        if (radius <= 0f) {
            return;
        }

        arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius);
        canvas.drawOval(arcBounds, trackPaint);

        boolean urgent = remainingSeconds <= 5;
        int activeColor = urgent ? warningColor : normalColor;
        arcPaint.setColor(activeColor);
        float sweepAngle = 360f * fraction;
        canvas.drawArc(arcBounds, -90f, sweepAngle, false, arcPaint);

        textPaint.setColor(urgent ? warningColor : textColor);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float textY = cy - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(Integer.toString(remainingSeconds), cx, textY, textPaint);
    }
}
