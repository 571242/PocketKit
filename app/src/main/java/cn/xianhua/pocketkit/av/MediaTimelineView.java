package cn.xianhua.pocketkit.av;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import cn.xianhua.pocketkit.media.VideoTool;

/**
 * Interactive audio/video timeline view rendering:
 * <ul>
 *   <li>Video thumbnail strip (from {@code MediaMetadataRetriever})</li>
 *   <li>Normalized audio waveform bars</li>
 *   <li>Draggable start/end trim handles, split marker handles, and playhead cursor</li>
 * </ul>
 */
public final class MediaTimelineView extends View {
    public interface Listener {
        void onPlayheadChanged(long playheadMs, boolean fromUser);
        void onTrimChanged(long trimStartMs, long trimEndMs, boolean fromUser);
        void onSplitsChanged(List<Long> splitPointsMs);
    }

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint waveMutedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trimBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint splitPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playheadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private final Rect srcRect = new Rect();
    private final RectF dstRect = new RectF();
    private final List<Bitmap> thumbnails = new ArrayList<>();
    private final List<Long> splitPoints = new ArrayList<>();

    private float[] waveform = new float[0];
    private long durationMs = 0L;
    private long trimStartMs = 0L;
    private long trimEndMs = 0L;
    private long playheadMs = 0L;

    private AvTimelineMath.Handle activeHandle = AvTimelineMath.Handle.NONE;
    private int activeSplitIndex = -1;
    private Listener listener;

    private final float density;
    private final float trackPadH;
    private final float trackTop;
    private final float trackBottomPad;
    private final float handleWidth;
    private final float touchSlopPx;

    public MediaTimelineView(Context context, boolean dark) {
        super(context);
        this.density = context.getResources().getDisplayMetrics().density;
        this.trackPadH = 14f * density;
        this.trackTop = 22f * density;
        this.trackBottomPad = 20f * density;
        this.handleWidth = 10f * density;
        this.touchSlopPx = 22f * density;

        bgPaint.setColor(dark ? 0xFF152234 : 0xFFE9EFF8);
        wavePaint.setColor(dark ? 0xFF7CD6DF : 0xFF087F92);
        wavePaint.setStrokeCap(Paint.Cap.ROUND);
        waveMutedPaint.setColor(dark ? 0x557CD6DF : 0x55087F92);
        waveMutedPaint.setStrokeCap(Paint.Cap.ROUND);
        maskPaint.setColor(0x88000000);
        trimBorderPaint.setColor(dark ? 0xFF9BBCFF : 0xFF2264DC);
        trimBorderPaint.setStyle(Paint.Style.STROKE);
        trimBorderPaint.setStrokeWidth(2f * density);
        handlePaint.setColor(dark ? 0xFF9BBCFF : 0xFF2264DC);
        splitPaint.setColor(0xFFF59E0B);
        splitPaint.setStrokeWidth(2f * density);
        playheadPaint.setColor(0xFFEF4444);
        playheadPaint.setStrokeWidth(2.5f * density);
        textPaint.setColor(dark ? 0xFFE7EEFC : 0xFF172D4D);
        textPaint.setTextSize(11f * density);

        setContentDescription("媒体时间轴，可拖动裁剪、分割点与播放头");
        setFocusable(true);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setDuration(long durationMs) {
        this.durationMs = Math.max(0L, durationMs);
        this.trimStartMs = 0L;
        this.trimEndMs = this.durationMs;
        this.playheadMs = 0L;
        this.splitPoints.clear();
        invalidate();
    }

    public void setState(long durationMs, long trimStartMs, long trimEndMs, long playheadMs, List<Long> splits) {
        this.durationMs = Math.max(0L, durationMs);
        this.trimStartMs = AvTimelineMath.clamp(trimStartMs, 0L, this.durationMs);
        this.trimEndMs = trimEndMs <= 0L ? this.durationMs : AvTimelineMath.clampTrimEnd(trimEndMs, this.trimStartMs, this.durationMs);
        this.playheadMs = AvTimelineMath.clamp(playheadMs, 0L, this.durationMs);
        this.splitPoints.clear();
        if (splits != null) {
            for (Long p : splits) {
                if (p != null && p > this.trimStartMs && p < this.trimEndMs) {
                    this.splitPoints.add(p);
                }
            }
            Collections.sort(this.splitPoints);
        }
        invalidate();
    }

    public void setPlayhead(long playheadMs) {
        long clamped = AvTimelineMath.clamp(playheadMs, 0L, durationMs);
        if (clamped != this.playheadMs) {
            this.playheadMs = clamped;
            invalidate();
        }
    }

    public void setWaveform(float[] peaks) {
        this.waveform = peaks == null ? new float[0] : peaks;
        invalidate();
    }

    public void setThumbnails(List<Bitmap> next) {
        clearThumbnails();
        if (next != null) {
            thumbnails.addAll(next);
        }
        invalidate();
    }

    public void clearThumbnails() {
        for (Bitmap bmp : thumbnails) {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
        thumbnails.clear();
    }

    public void addSplitAtPlayhead() {
        if (durationMs <= AvTimelineMath.MIN_TRIM_GAP_MS) return;
        List<Long> updated = AvTimelineMath.addSplitPoint(splitPoints, playheadMs, trimStartMs, trimEndMs, 300L);
        if (updated.size() != splitPoints.size()) {
            splitPoints.clear();
            splitPoints.addAll(updated);
            invalidate();
            if (listener != null) listener.onSplitsChanged(new ArrayList<>(splitPoints));
        }
    }

    public void clearSplits() {
        if (!splitPoints.isEmpty()) {
            splitPoints.clear();
            invalidate();
            if (listener != null) listener.onSplitsChanged(Collections.emptyList());
        }
    }

    public void resetTrim() {
        trimStartMs = 0L;
        trimEndMs = durationMs;
        splitPoints.clear();
        invalidate();
        if (listener != null) {
            listener.onTrimChanged(trimStartMs, trimEndMs, true);
            listener.onSplitsChanged(Collections.emptyList());
        }
    }

    public long getDurationMs() { return durationMs; }
    public long getTrimStartMs() { return trimStartMs; }
    public long getTrimEndMs() { return trimEndMs; }
    public long getPlayheadMs() { return playheadMs; }
    public List<Long> getSplitPointsMs() { return new ArrayList<>(splitPoints); }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredH = Math.round(118f * density);
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = resolveSize(desiredH, heightMeasureSpec);
        setMeasuredDimension(w, h);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float trackLeft = trackPadH;
        float trackRight = Math.max(trackLeft + 1f, w - trackPadH);
        float trackWidth = trackRight - trackLeft;
        float trackBottom = Math.max(trackTop + 20f * density, h - trackBottomPad);
        float trackHeight = trackBottom - trackTop;

        // Track background
        dstRect.set(trackLeft, trackTop, trackRight, trackBottom);
        canvas.drawRoundRect(dstRect, 8f * density, 8f * density, bgPaint);

        // Video thumbnail strip
        if (!thumbnails.isEmpty()) {
            int count = thumbnails.size();
            float tileW = trackWidth / count;
            for (int i = 0; i < count; i++) {
                Bitmap bmp = thumbnails.get(i);
                if (bmp == null || bmp.isRecycled()) continue;
                srcRect.set(0, 0, bmp.getWidth(), bmp.getHeight());
                dstRect.set(trackLeft + i * tileW, trackTop, trackLeft + (i + 1) * tileW, trackBottom);
                canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint);
            }
        }

        // Audio waveform overlay
        if (waveform.length > 0) {
            float barStep = trackWidth / waveform.length;
            float stroke = Math.max(1.5f * density, barStep * 0.62f);
            wavePaint.setStrokeWidth(stroke);
            waveMutedPaint.setStrokeWidth(stroke);
            float centerY = trackTop + trackHeight * 0.5f;
            float maxHalfH = trackHeight * 0.42f;
            float startX = AvTimelineMath.timeToX(trimStartMs, durationMs, trackLeft, trackWidth);
            float endX = AvTimelineMath.timeToX(trimEndMs, durationMs, trackLeft, trackWidth);
            for (int i = 0; i < waveform.length; i++) {
                float x = trackLeft + (i + 0.5f) * barStep;
                float half = Math.max(2f * density, waveform[i] * maxHalfH);
                Paint p = (x >= startX && x <= endX) ? wavePaint : waveMutedPaint;
                canvas.drawLine(x, centerY - half, x, centerY + half, p);
            }
        } else if (thumbnails.isEmpty()) {
            String emptyText = durationMs > 0 ? "时间轴就绪（拖动裁剪与播放头）" : "导入视频、音频或录音后在此预览波形与缩略图";
            float tw = textPaint.measureText(emptyText);
            canvas.drawText(emptyText, trackLeft + Math.max(0f, (trackWidth - tw) / 2f),
                    trackTop + trackHeight * 0.55f, textPaint);
        }

        if (durationMs > 0L) {
            float startX = AvTimelineMath.timeToX(trimStartMs, durationMs, trackLeft, trackWidth);
            float endX = AvTimelineMath.timeToX(trimEndMs, durationMs, trackLeft, trackWidth);

            // Dimmed regions outside trim range
            if (startX > trackLeft) {
                canvas.drawRect(trackLeft, trackTop, startX, trackBottom, maskPaint);
            }
            if (endX < trackRight) {
                canvas.drawRect(endX, trackTop, trackRight, trackBottom, maskPaint);
            }

            // Active trim border & handles
            dstRect.set(startX, trackTop, endX, trackBottom);
            canvas.drawRect(dstRect, trimBorderPaint);
            dstRect.set(startX - handleWidth * 0.5f, trackTop - 2f * density,
                    startX + handleWidth * 0.5f, trackBottom + 2f * density);
            canvas.drawRoundRect(dstRect, 4f * density, 4f * density, handlePaint);
            dstRect.set(endX - handleWidth * 0.5f, trackTop - 2f * density,
                    endX + handleWidth * 0.5f, trackBottom + 2f * density);
            canvas.drawRoundRect(dstRect, 4f * density, 4f * density, handlePaint);

            // Split handles
            for (long split : splitPoints) {
                float sx = AvTimelineMath.timeToX(split, durationMs, trackLeft, trackWidth);
                canvas.drawLine(sx, trackTop, sx, trackBottom, splitPaint);
                canvas.drawCircle(sx, trackTop, 4.5f * density, splitPaint);
            }

            // Playhead cursor
            float playX = AvTimelineMath.timeToX(playheadMs, durationMs, trackLeft, trackWidth);
            canvas.drawLine(playX, trackTop - 6f * density, playX, trackBottom + 4f * density, playheadPaint);
            canvas.drawCircle(playX, trackTop - 6f * density, 5f * density, playheadPaint);

            // Time labels
            String topLabel = "播放 " + VideoTool.formatDuration(playheadMs) + " / " + VideoTool.formatDuration(durationMs);
            canvas.drawText(topLabel, trackLeft, 14f * density, textPaint);
            String bottomLabel = "区间 " + VideoTool.formatDuration(trimStartMs) + " – " + VideoTool.formatDuration(trimEndMs)
                    + (splitPoints.isEmpty() ? "" : " · 分割 " + splitPoints.size() + " 处（" + (splitPoints.size() + 1) + " 段）");
            canvas.drawText(bottomLabel, trackLeft, h - 4f * density, textPaint);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (durationMs <= 0L) return false;
        float trackLeft = trackPadH;
        float trackWidth = Math.max(1f, getWidth() - 2f * trackPadH);
        float x = event.getX();

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                AvTimelineMath.HitResult hit = AvTimelineMath.hitTest(
                        x, durationMs, trimStartMs, trimEndMs, playheadMs, splitPoints,
                        trackLeft, trackWidth, touchSlopPx);
                activeHandle = hit.handle;
                activeSplitIndex = hit.splitIndex;
                applyDrag(x, trackLeft, trackWidth);
                return true;
            case MotionEvent.ACTION_MOVE:
                applyDrag(x, trackLeft, trackWidth);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                activeHandle = AvTimelineMath.Handle.NONE;
                activeSplitIndex = -1;
                getParent().requestDisallowInterceptTouchEvent(false);
                performClick();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    @Override public boolean performClick() {
        return super.performClick();
    }

    private void applyDrag(float x, float trackLeft, float trackWidth) {
        long timeMs = AvTimelineMath.xToTime(x, durationMs, trackLeft, trackWidth);
        if (activeHandle == AvTimelineMath.Handle.TRIM_START) {
            long clamped = AvTimelineMath.clampTrimStart(timeMs, trimEndMs, durationMs);
            if (clamped != trimStartMs) {
                trimStartMs = clamped;
                pruneSplitsOutOfTrim();
                if (playheadMs < trimStartMs) playheadMs = trimStartMs;
                invalidate();
                if (listener != null) listener.onTrimChanged(trimStartMs, trimEndMs, true);
            }
        } else if (activeHandle == AvTimelineMath.Handle.TRIM_END) {
            long clamped = AvTimelineMath.clampTrimEnd(timeMs, trimStartMs, durationMs);
            if (clamped != trimEndMs) {
                trimEndMs = clamped;
                pruneSplitsOutOfTrim();
                if (playheadMs > trimEndMs) playheadMs = trimEndMs;
                invalidate();
                if (listener != null) listener.onTrimChanged(trimStartMs, trimEndMs, true);
            }
        } else if (activeHandle == AvTimelineMath.Handle.SPLIT_HANDLE
                && activeSplitIndex >= 0 && activeSplitIndex < splitPoints.size()) {
            long clamped = AvTimelineMath.clampSplitPoint(timeMs, trimStartMs, trimEndMs);
            splitPoints.set(activeSplitIndex, clamped);
            Collections.sort(splitPoints);
            activeSplitIndex = splitPoints.indexOf(clamped);
            invalidate();
            if (listener != null) listener.onSplitsChanged(new ArrayList<>(splitPoints));
        } else {
            long clamped = AvTimelineMath.clamp(timeMs, 0L, durationMs);
            if (clamped != playheadMs) {
                playheadMs = clamped;
                invalidate();
                if (listener != null) listener.onPlayheadChanged(playheadMs, true);
            }
        }
    }

    private void pruneSplitsOutOfTrim() {
        boolean removed = splitPoints.removeIf(p -> p <= trimStartMs || p >= trimEndMs);
        if (removed && listener != null) {
            listener.onSplitsChanged(new ArrayList<>(splitPoints));
        }
    }
}
