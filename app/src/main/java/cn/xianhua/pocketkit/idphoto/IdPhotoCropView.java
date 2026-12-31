package cn.xianhua.pocketkit.idphoto;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Interactive ID photo crop preview with aspect-locked viewport, single-finger drag,
 * two-finger pinch zoom, and translucent head-crown, eye-level, and shoulder guides.
 */
public final class IdPhotoCropView extends View {

    public interface Listener {
        void onCropChanged(IdPhotoLayoutMath.CropState state);
    }

    private final Paint bgPaint = new Paint();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaint = new Paint();
    private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guideSolidPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guideDashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guideTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint emptyTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF viewportRect = new RectF();
    private final RectF imageDrawRect = new RectF();
    private final RectF ovalRect = new RectF();
    private final Path shoulderPath = new Path();

    private Bitmap bitmap;
    private IdPhotoLayoutMath.Preset preset = IdPhotoLayoutMath.PRESETS.get(0);
    private IdPhotoLayoutMath.CropState cropState = IdPhotoLayoutMath.CropState.centered();
    private boolean showGuides = true;
    private Listener listener;

    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private float lastX;
    private float lastY;
    private boolean pinching;
    private float lastPinchDist;
    private float lastPinchMidX;
    private float lastPinchMidY;

    public IdPhotoCropView(Context context) {
        super(context);
        bgPaint.setColor(Color.parseColor("#182232"));
        maskPaint.setColor(Color.argb(150, 10, 16, 26));

        framePaint.setColor(Color.WHITE);
        framePaint.setStyle(Paint.Style.STROKE);
        framePaint.setStrokeWidth(dp(2f));

        guideSolidPaint.setColor(Color.argb(175, 255, 255, 255));
        guideSolidPaint.setStyle(Paint.Style.STROKE);
        guideSolidPaint.setStrokeWidth(dp(1.4f));

        guideDashPaint.setColor(Color.argb(165, 130, 210, 255));
        guideDashPaint.setStyle(Paint.Style.STROKE);
        guideDashPaint.setStrokeWidth(dp(1.2f));
        guideDashPaint.setPathEffect(new DashPathEffect(new float[]{dp(5f), dp(4f)}, 0f));

        guideTextPaint.setColor(Color.argb(200, 220, 240, 255));
        guideTextPaint.setTextSize(sp(10.5f));
        guideTextPaint.setShadowLayer(dp(2f), 0f, dp(1f), Color.argb(160, 0, 0, 0));

        emptyTextPaint.setColor(Color.parseColor("#A8B8D1"));
        emptyTextPaint.setTextSize(sp(14f));
        emptyTextPaint.setTextAlign(Paint.Align.CENTER);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setBitmap(Bitmap bmp, boolean resetCrop) {
        this.bitmap = bmp;
        if (resetCrop) {
            cropState = IdPhotoLayoutMath.CropState.centered();
        }
        clampCurrentState();
        invalidate();
    }

    public void setPreset(IdPhotoLayoutMath.Preset preset) {
        if (preset == null) return;
        this.preset = preset;
        clampCurrentState();
        invalidate();
        notifyListener();
    }

    public void setShowGuides(boolean showGuides) {
        this.showGuides = showGuides;
        invalidate();
    }

    public boolean isShowingGuides() {
        return showGuides;
    }

    public IdPhotoLayoutMath.CropState getCropState() {
        return cropState;
    }

    public void resetCrop() {
        cropState = IdPhotoLayoutMath.CropState.centered();
        clampCurrentState();
        invalidate();
        notifyListener();
    }

    private void clampCurrentState() {
        if (bitmap != null && !bitmap.isRecycled()) {
            cropState = IdPhotoLayoutMath.clampState(
                    bitmap.getWidth(), bitmap.getHeight(), preset.aspectRatio(), cropState);
        }
    }

    private void computeViewportRect() {
        float vw = getWidth();
        float vh = getHeight();
        if (vw <= 0f || vh <= 0f) {
            viewportRect.setEmpty();
            return;
        }
        float pad = dp(18f);
        float availW = Math.max(1f, vw - pad * 2f);
        float availH = Math.max(1f, vh - pad * 2f);
        float targetAspect = preset.aspectRatio();
        float w, h;
        if (availW / availH >= targetAspect) {
            h = availH;
            w = h * targetAspect;
        } else {
            w = availW;
            h = w / targetAspect;
        }
        float left = (vw - w) * 0.5f;
        float top = (vh - h) * 0.5f;
        viewportRect.set(left, top, left + w, top + h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawRect(0, 0, getWidth(), getHeight(), bgPaint);
        computeViewportRect();
        if (viewportRect.isEmpty()) return;

        if (bitmap == null || bitmap.isRecycled()) {
            canvas.drawRect(viewportRect, framePaint);
            if (showGuides) {
                drawGuides(canvas, viewportRect);
            }
            float cy = viewportRect.centerY() + emptyTextPaint.getTextSize() * 0.35f;
            canvas.drawText("点击「选择照片」导入人像", viewportRect.centerX(), cy, emptyTextPaint);
            return;
        }

        int srcW = bitmap.getWidth();
        int srcH = bitmap.getHeight();
        IdPhotoLayoutMath.CropRect crop = IdPhotoLayoutMath.computeCropRect(
                srcW, srcH, preset.aspectRatio(), cropState);
        float pxScale = viewportRect.width() / Math.max(1f, crop.width());
        float imgLeft = viewportRect.left - crop.left * pxScale;
        float imgTop = viewportRect.top - crop.top * pxScale;
        imageDrawRect.set(imgLeft, imgTop, imgLeft + srcW * pxScale, imgTop + srcH * pxScale);

        canvas.drawBitmap(bitmap, null, imageDrawRect, bitmapPaint);

        // Darken region outside the aspect-locked viewport
        float vw = getWidth();
        float vh = getHeight();
        canvas.drawRect(0, 0, vw, viewportRect.top, maskPaint);
        canvas.drawRect(0, viewportRect.bottom, vw, vh, maskPaint);
        canvas.drawRect(0, viewportRect.top, viewportRect.left, viewportRect.bottom, maskPaint);
        canvas.drawRect(viewportRect.right, viewportRect.top, vw, viewportRect.bottom, maskPaint);

        // Crisp viewport border
        canvas.drawRect(viewportRect, framePaint);

        if (showGuides) {
            drawGuides(canvas, viewportRect);
        }
    }

    private void drawGuides(Canvas canvas, RectF vp) {
        float w = vp.width();
        float h = vp.height();
        float cx = vp.centerX();

        // Center vertical symmetry axis
        canvas.drawLine(cx, vp.top, cx, vp.bottom, guideDashPaint);

        // Head-crown horizontal guide (~10% from top)
        float crownY = vp.top + h * 0.10f;
        canvas.drawLine(vp.left, crownY, vp.right, crownY, guideDashPaint);
        canvas.drawText("头顶线", vp.left + dp(6f), crownY - dp(3f), guideTextPaint);

        // Eye-level horizontal guide (~40% from top)
        float eyeY = vp.top + h * 0.40f;
        canvas.drawLine(vp.left, eyeY, vp.right, eyeY, guideDashPaint);
        canvas.drawText("双眼线", vp.left + dp(6f), eyeY - dp(3f), guideTextPaint);

        // Head oval guide (10%..65% height, ~52% width)
        float headW = w * 0.52f;
        float headTop = vp.top + h * 0.10f;
        float headBottom = vp.top + h * 0.65f;
        ovalRect.set(cx - headW * 0.5f, headTop, cx + headW * 0.5f, headBottom);
        canvas.drawOval(ovalRect, guideSolidPaint);

        // Shoulder silhouette curves from neck (~67%) down to bottom sides (~86%..100%)
        float neckHalfW = headW * 0.24f;
        float neckY = vp.top + h * 0.64f;
        float shoulderY = vp.top + h * 0.76f;
        shoulderPath.reset();
        // Left shoulder
        shoulderPath.moveTo(cx - neckHalfW, neckY);
        shoulderPath.quadTo(cx - neckHalfW * 1.2f, shoulderY, vp.left + w * 0.04f, vp.bottom);
        // Right shoulder
        shoulderPath.moveTo(cx + neckHalfW, neckY);
        shoulderPath.quadTo(cx + neckHalfW * 1.2f, shoulderY, vp.right - w * 0.04f, vp.bottom);
        canvas.drawPath(shoulderPath, guideSolidPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (bitmap == null || bitmap.isRecycled()) return false;
        computeViewportRect();
        if (viewportRect.isEmpty()) return false;

        if (getParent() != null) {
            getParent().requestDisallowInterceptTouchEvent(true);
        }

        int srcW = bitmap.getWidth();
        int srcH = bitmap.getHeight();
        float aspect = preset.aspectRatio();
        int action = event.getActionMasked();

        if (event.getPointerCount() >= 2) {
            float x0 = event.getX(0), y0 = event.getY(0);
            float x1 = event.getX(1), y1 = event.getY(1);
            float dist = (float) Math.hypot(x1 - x0, y1 - y0);
            float midX = (x0 + x1) * 0.5f;
            float midY = (y0 + y1) * 0.5f;

            if (!pinching) {
                pinching = true;
                lastPinchDist = Math.max(1f, dist);
                lastPinchMidX = midX;
                lastPinchMidY = midY;
            } else if (action == MotionEvent.ACTION_MOVE) {
                float factor = dist / Math.max(1f, lastPinchDist);
                float focusXNorm = (midX - viewportRect.centerX()) / Math.max(1f, viewportRect.width());
                float focusYNorm = (midY - viewportRect.centerY()) / Math.max(1f, viewportRect.height());
                cropState = IdPhotoLayoutMath.zoomAroundFocus(
                        srcW, srcH, aspect, cropState, factor, focusXNorm, focusYNorm);
                float dx = midX - lastPinchMidX;
                float dy = midY - lastPinchMidY;
                cropState = IdPhotoLayoutMath.panByViewportDelta(
                        srcW, srcH, aspect, cropState, dx, dy,
                        viewportRect.width(), viewportRect.height());
                lastPinchDist = Math.max(1f, dist);
                lastPinchMidX = midX;
                lastPinchMidY = midY;
                invalidate();
            }
            if (action == MotionEvent.ACTION_POINTER_UP && event.getPointerCount() == 2) {
                int remainingIdx = event.getActionIndex() == 0 ? 1 : 0;
                activePointerId = event.getPointerId(remainingIdx);
                lastX = event.getX(remainingIdx);
                lastY = event.getY(remainingIdx);
                pinching = false;
                notifyListener();
            }
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                pinching = false;
                activePointerId = event.getPointerId(0);
                lastX = event.getX(0);
                lastY = event.getY(0);
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (pinching) return true;
                int idx = event.findPointerIndex(activePointerId);
                if (idx < 0) return true;
                float x = event.getX(idx);
                float y = event.getY(idx);
                float dx = x - lastX;
                float dy = y - lastY;
                lastX = x;
                lastY = y;
                cropState = IdPhotoLayoutMath.panByViewportDelta(
                        srcW, srcH, aspect, cropState, dx, dy,
                        viewportRect.width(), viewportRect.height());
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                pinching = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                notifyListener();
                return true;
            default:
                return true;
        }
    }

    private void notifyListener() {
        if (listener != null) {
            listener.onCropChanged(cropState);
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private float sp(float v) {
        return v * getResources().getDisplayMetrics().scaledDensity;
    }
}
