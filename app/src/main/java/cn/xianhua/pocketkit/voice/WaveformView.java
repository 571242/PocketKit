package cn.xianhua.pocketkit.voice;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * Programmatic scrubbable waveform view displaying a {@link WaveformPeaks} index,
 * playhead cursor, and optional trim start/end highlight.
 */
public final class WaveformView extends View {
    public interface OnSeekListener {
        void onSeekFraction(float fraction, boolean finished);
    }

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activeBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trimShadePaint = new Paint();
    private final Paint playheadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerLinePaint = new Paint();

    private WaveformPeaks peaks;
    private float[] cachedBars = new float[0];
    private int cachedWidth;
    private float playheadFraction;
    private float trimStartFraction;
    private float trimEndFraction = 1f;
    private OnSeekListener seekListener;

    public WaveformView(Context context, int accentColor, int mutedColor) {
        super(context);
        barPaint.setColor((mutedColor & 0x00FFFFFF) | 0x88000000);
        barPaint.setStrokeCap(Paint.Cap.ROUND);
        activeBarPaint.setColor(accentColor);
        activeBarPaint.setStrokeCap(Paint.Cap.ROUND);
        trimShadePaint.setColor(0x28000000);
        playheadPaint.setColor(0xFFE53935);
        playheadPaint.setStrokeWidth(Math.max(3f, context.getResources().getDisplayMetrics().density * 2f));
        centerLinePaint.setColor((mutedColor & 0x00FFFFFF) | 0x44000000);
        centerLinePaint.setStrokeWidth(1f);
        setContentDescription("音频波形，可左右拖动定位播放进度");
    }

    public void setPeaks(WaveformPeaks peaks) {
        this.peaks = peaks;
        this.cachedWidth = 0;
        invalidate();
    }

    public void setPlayheadFraction(float fraction) {
        this.playheadFraction = clamp01(fraction);
        invalidate();
    }

    public void setTrimRange(float startFraction, float endFraction) {
        this.trimStartFraction = clamp01(startFraction);
        this.trimEndFraction = Math.max(this.trimStartFraction, clamp01(endFraction));
        invalidate();
    }

    public void setOnSeekListener(OnSeekListener listener) {
        this.seekListener = listener;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float midY = h * 0.5f;
        canvas.drawLine(0, midY, w, midY, centerLinePaint);

        if (peaks != null && peaks.totalFrames() > 0) {
            int barSpacing = Math.max(4, Math.round(getResources().getDisplayMetrics().density * 3f));
            int binCount = Math.max(16, w / barSpacing);
            if (cachedWidth != w || cachedBars.length != binCount) {
                cachedBars = peaks.sampleForWidth(binCount);
                cachedWidth = w;
            }
            float step = w / (float) cachedBars.length;
            float stroke = Math.max(2f, step * 0.62f);
            barPaint.setStrokeWidth(stroke);
            activeBarPaint.setStrokeWidth(stroke);

            float maxHalf = (h * 0.44f);
            for (int i = 0; i < cachedBars.length; i++) {
                float x = (i + 0.5f) * step;
                float frac = i / (float) Math.max(1, cachedBars.length - 1);
                float amp = Math.max(0.04f, cachedBars[i]) * maxHalf;
                Paint p = frac <= playheadFraction ? activeBarPaint : barPaint;
                canvas.drawLine(x, midY - amp, x, midY + amp, p);
            }
        }

        if (trimStartFraction > 0.001f) {
            canvas.drawRect(0, 0, w * trimStartFraction, h, trimShadePaint);
        }
        if (trimEndFraction < 0.999f) {
            canvas.drawRect(w * trimEndFraction, 0, w, h, trimShadePaint);
        }

        float playX = clamp01(playheadFraction) * w;
        canvas.drawLine(playX, 0, playX, h, playheadPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int w = getWidth();
        if (w <= 0) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE: {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                float frac = clamp01(event.getX() / w);
                playheadFraction = frac;
                invalidate();
                if (seekListener != null) seekListener.onSeekFraction(frac, false);
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                float frac = clamp01(event.getX() / w);
                playheadFraction = frac;
                invalidate();
                if (seekListener != null) seekListener.onSeekFraction(frac, true);
                performClick();
                return true;
            }
            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, Float.isFinite(v) ? v : 0f));
    }
}
