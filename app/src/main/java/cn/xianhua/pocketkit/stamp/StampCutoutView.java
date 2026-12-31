package cn.xianhua.pocketkit.stamp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Interactive cutout preview over a checkerboard transparency backdrop.
 * Supports pinch-zoom/pan, rectangle crop, color eyedropper, and erase/restore touch brushes.
 */
public final class StampCutoutView extends View {
    public static final int TOOL_PAN = 0;
    public static final int TOOL_PICK = 1;
    public static final int TOOL_ERASE = 2;
    public static final int TOOL_RESTORE = 3;
    public static final int TOOL_CROP = 4;

    public interface Listener {
        void onColorPicked(int rgb);
        void onOverrideStroke();
        void onCropChanged(RectF normRect);
    }

    private final Paint checkerPaint = new Paint();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint cropShadePaint = new Paint();
    private final Paint cropStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint brushRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF imageRect = new RectF();
    private final RectF cropNorm = new RectF(0f, 0f, 1f, 1f);

    private Bitmap original;
    private Bitmap result;
    private byte[] overrideMask;
    private final ArrayDeque<byte[]> undoStack = new ArrayDeque<>();
    private int srcW, srcH;
    private int tool = TOOL_PAN;
    private int brushRadiusPx = 18;
    private boolean showOriginal;
    private float viewScale = 1f, panX = 0f, panY = 0f;

    private float lastX, lastY;
    private float lastPinchDist, lastPinchMidX, lastPinchMidY;
    private boolean pinching;
    private boolean brushing;
    private boolean draggingCrop;
    private int cropCorner = -1; // 0=TL,1=TR,2=BL,3=BR,4=inside
    private float cursorX = -1f, cursorY = -1f;
    private Listener listener;

    private final int[] dirtyRect = new int[4];
    private int[] stampXs = new int[32];
    private int[] stampYs = new int[32];
    private int[] dirtyResultBuf;
    private int[] dirtyOrigBuf;

    public StampCutoutView(Context context) {
        super(context);
        Bitmap tile = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(tile);
        c.drawColor(Color.parseColor("#ECEFF3"));
        Paint darkTile = new Paint();
        darkTile.setColor(Color.parseColor("#CFD6DF"));
        c.drawRect(0, 0, 16, 16, darkTile);
        c.drawRect(16, 16, 32, 32, darkTile);
        checkerPaint.setShader(new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));

        cropShadePaint.setColor(Color.argb(115, 16, 27, 43));
        cropStrokePaint.setColor(Color.parseColor("#2264DC"));
        cropStrokePaint.setStyle(Paint.Style.STROKE);
        cropStrokePaint.setStrokeWidth(dp(2f));
        cropStrokePaint.setPathEffect(new DashPathEffect(new float[]{dp(6f), dp(4f)}, 0f));

        handlePaint.setColor(Color.WHITE);
        handlePaint.setStyle(Paint.Style.FILL);

        brushRingPaint.setColor(Color.parseColor("#2264DC"));
        brushRingPaint.setStyle(Paint.Style.STROKE);
        brushRingPaint.setStrokeWidth(dp(1.5f));
    }

    public void setListener(Listener listener) { this.listener = listener; }

    public void setImages(Bitmap orig, Bitmap res, boolean resetView) {
        this.original = orig;
        this.result = res;
        if (orig != null) {
            boolean sizeChanged = orig.getWidth() != srcW || orig.getHeight() != srcH;
            srcW = orig.getWidth();
            srcH = orig.getHeight();
            if (sizeChanged || overrideMask == null) {
                overrideMask = new byte[srcW * srcH];
                undoStack.clear();
            }
            if (resetView) {
                viewScale = 1f;
                panX = 0f;
                panY = 0f;
                cropNorm.set(0f, 0f, 1f, 1f);
            }
        } else {
            srcW = srcH = 0;
            overrideMask = null;
            undoStack.clear();
            dirtyResultBuf = null;
            dirtyOrigBuf = null;
        }
        invalidate();
    }

    public void setResult(Bitmap res) {
        this.result = res;
        invalidate();
    }

    public void setTool(int tool) {
        this.tool = tool;
        invalidate();
    }

    public int getTool() { return tool; }

    public void setShowOriginal(boolean showOriginal) {
        this.showOriginal = showOriginal;
        invalidate();
    }

    public void setBrushFraction(float fraction) {
        int minDim = Math.max(1, Math.min(srcW, srcH));
        brushRadiusPx = Math.max(4, Math.round(minDim * Math.max(0.01f, Math.min(0.12f, fraction))));
        invalidate();
    }

    public byte[] getOverrideMask() { return overrideMask; }

    public RectF getCropNorm() { return new RectF(cropNorm); }

    public void resetView() {
        viewScale = 1f;
        panX = 0f;
        panY = 0f;
        invalidate();
    }

    public void resetCrop() {
        cropNorm.set(0f, 0f, 1f, 1f);
        invalidate();
    }

    public boolean canUndoBrush() { return !undoStack.isEmpty(); }

    public boolean undoBrush() {
        if (undoStack.isEmpty()) return false;
        overrideMask = undoStack.removeLast();
        invalidate();
        if (listener != null) listener.onOverrideStroke();
        return true;
    }

    public void clearOverrides() {
        if (overrideMask == null) return;
        pushUndo();
        Arrays.fill(overrideMask, (byte) 0);
        invalidate();
        if (listener != null) listener.onOverrideStroke();
    }

    private void pushUndo() {
        if (overrideMask == null) return;
        if (undoStack.size() >= 10) undoStack.removeFirst();
        undoStack.addLast(overrideMask.clone());
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawRect(0, 0, getWidth(), getHeight(), checkerPaint);
        Bitmap display = showOriginal ? original : (result != null ? result : original);
        if (display == null || display.isRecycled()) return;

        computeImageRect(display.getWidth(), display.getHeight());
        canvas.drawBitmap(display, null, imageRect, bitmapPaint);

        if (tool == TOOL_CROP) {
            RectF cr = cropScreenRect();
            canvas.drawRect(imageRect.left, imageRect.top, imageRect.right, cr.top, cropShadePaint);
            canvas.drawRect(imageRect.left, cr.bottom, imageRect.right, imageRect.bottom, cropShadePaint);
            canvas.drawRect(imageRect.left, cr.top, cr.left, cr.bottom, cropShadePaint);
            canvas.drawRect(cr.right, cr.top, imageRect.right, cr.bottom, cropShadePaint);
            canvas.drawRect(cr, cropStrokePaint);
            float r = dp(8f);
            float[] hx = {cr.left, cr.right, cr.left, cr.right};
            float[] hy = {cr.top, cr.top, cr.bottom, cr.bottom};
            for (int i = 0; i < 4; i++) {
                canvas.drawCircle(hx[i], hy[i], r, handlePaint);
                canvas.drawCircle(hx[i], hy[i], r, brushRingPaint);
            }
        } else if ((tool == TOOL_ERASE || tool == TOOL_RESTORE) && cursorX >= 0 && cursorY >= 0 && srcW > 0) {
            float radiusScreen = brushRadiusPx * (imageRect.width() / Math.max(1f, srcW));
            brushRingPaint.setColor(tool == TOOL_ERASE ? Color.parseColor("#DC2626") : Color.parseColor("#16A34A"));
            canvas.drawCircle(cursorX, cursorY, Math.max(dp(6f), radiusScreen), brushRingPaint);
            brushRingPaint.setColor(Color.parseColor("#2264DC"));
        }
    }

    private void computeImageRect(int bw, int bh) {
        float vw = Math.max(1, getWidth());
        float vh = Math.max(1, getHeight());
        float pad = dp(10f);
        float fit = Math.min((vw - pad * 2) / Math.max(1, bw), (vh - pad * 2) / Math.max(1, bh));
        float dw = bw * fit * viewScale;
        float dh = bh * fit * viewScale;
        float cx = vw * 0.5f + panX;
        float cy = vh * 0.5f + panY;
        imageRect.set(cx - dw * 0.5f, cy - dh * 0.5f, cx + dw * 0.5f, cy + dh * 0.5f);
    }

    private RectF cropScreenRect() {
        return new RectF(
                imageRect.left + cropNorm.left * imageRect.width(),
                imageRect.top + cropNorm.top * imageRect.height(),
                imageRect.left + cropNorm.right * imageRect.width(),
                imageRect.top + cropNorm.bottom * imageRect.height()
        );
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (original == null || original.isRecycled()) return false;
        getParent().requestDisallowInterceptTouchEvent(true);
        computeImageRect(original.getWidth(), original.getHeight());

        int action = event.getActionMasked();
        if (event.getPointerCount() >= 2) {
            float dx = event.getX(1) - event.getX(0);
            float dy = event.getY(1) - event.getY(0);
            float dist = (float) Math.hypot(dx, dy);
            float midX = (event.getX(0) + event.getX(1)) * 0.5f;
            float midY = (event.getY(0) + event.getY(1)) * 0.5f;
            if (!pinching) {
                pinching = true;
                brushing = false;
                draggingCrop = false;
                lastPinchDist = Math.max(1f, dist);
                lastPinchMidX = midX;
                lastPinchMidY = midY;
            } else {
                float factor = dist / Math.max(1f, lastPinchDist);
                viewScale = Math.max(0.75f, Math.min(8f, viewScale * factor));
                panX += midX - lastPinchMidX;
                panY += midY - lastPinchMidY;
                lastPinchDist = Math.max(1f, dist);
                lastPinchMidX = midX;
                lastPinchMidY = midY;
                invalidate();
            }
            return true;
        }

        if (action == MotionEvent.ACTION_POINTER_UP) {
            pinching = false;
            return true;
        }

        float x = event.getX();
        float y = event.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            pinching = false;
            lastX = x;
            lastY = y;
            if (tool == TOOL_PICK) {
                pickColorAt(x, y);
                return true;
            }
            if (tool == TOOL_CROP) {
                cropCorner = hitCropHandle(x, y);
                draggingCrop = cropCorner >= 0;
                return true;
            }
            if ((tool == TOOL_ERASE || tool == TOOL_RESTORE) && overrideMask != null) {
                pushUndo();
                brushing = true;
                cursorX = x;
                cursorY = y;
                paintOverride(x, y, tool == TOOL_ERASE ? (byte) -1 : (byte) 1);
                return true;
            }
            return true;
        }

        if (action == MotionEvent.ACTION_MOVE && !pinching) {
            float dx = x - lastX;
            float dy = y - lastY;
            if (tool == TOOL_CROP && draggingCrop) {
                updateCrop(dx, dy);
                lastX = x;
                lastY = y;
                invalidate();
                return true;
            }
            if (brushing) {
                cursorX = x;
                cursorY = y;
                paintSegment(lastX, lastY, x, y, tool == TOOL_ERASE ? (byte) -1 : (byte) 1);
                lastX = x;
                lastY = y;
                return true;
            }
            if (tool == TOOL_PAN) {
                panX += dx;
                panY += dy;
                lastX = x;
                lastY = y;
                invalidate();
                return true;
            }
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (brushing && listener != null) listener.onOverrideStroke();
            if (draggingCrop && listener != null) listener.onCropChanged(new RectF(cropNorm));
            brushing = false;
            draggingCrop = false;
            pinching = false;
            cursorX = -1f;
            cursorY = -1f;
            invalidate();
            return true;
        }
        return true;
    }

    private void pickColorAt(float sx, float sy) {
        if (!imageRect.contains(sx, sy) || original == null) return;
        int ix = Math.max(0, Math.min(srcW - 1, Math.round((sx - imageRect.left) / imageRect.width() * (srcW - 1))));
        int iy = Math.max(0, Math.min(srcH - 1, Math.round((sy - imageRect.top) / imageRect.height() * (srcH - 1))));
        int rgb = original.getPixel(ix, iy) & 0x00FFFFFF;
        if (listener != null) listener.onColorPicked(rgb);
    }

    private int hitCropHandle(float sx, float sy) {
        RectF cr = cropScreenRect();
        float hit = dp(24f);
        float[] hx = {cr.left, cr.right, cr.left, cr.right};
        float[] hy = {cr.top, cr.top, cr.bottom, cr.bottom};
        for (int i = 0; i < 4; i++) {
            if (Math.hypot(sx - hx[i], sy - hy[i]) <= hit) return i;
        }
        return cr.contains(sx, sy) ? 4 : -1;
    }

    private void updateCrop(float dxScreen, float dyScreen) {
        float dx = dxScreen / Math.max(1f, imageRect.width());
        float dy = dyScreen / Math.max(1f, imageRect.height());
        float minSize = 0.08f;
        switch (cropCorner) {
            case 0:
                cropNorm.left = clampF(cropNorm.left + dx, 0f, cropNorm.right - minSize);
                cropNorm.top = clampF(cropNorm.top + dy, 0f, cropNorm.bottom - minSize);
                break;
            case 1:
                cropNorm.right = clampF(cropNorm.right + dx, cropNorm.left + minSize, 1f);
                cropNorm.top = clampF(cropNorm.top + dy, 0f, cropNorm.bottom - minSize);
                break;
            case 2:
                cropNorm.left = clampF(cropNorm.left + dx, 0f, cropNorm.right - minSize);
                cropNorm.bottom = clampF(cropNorm.bottom + dy, cropNorm.top + minSize, 1f);
                break;
            case 3:
                cropNorm.right = clampF(cropNorm.right + dx, cropNorm.left + minSize, 1f);
                cropNorm.bottom = clampF(cropNorm.bottom + dy, cropNorm.top + minSize, 1f);
                break;
            case 4: {
                float w = cropNorm.width();
                float h = cropNorm.height();
                float nl = clampF(cropNorm.left + dx, 0f, 1f - w);
                float nt = clampF(cropNorm.top + dy, 0f, 1f - h);
                cropNorm.set(nl, nt, nl + w, nt + h);
                break;
            }
            default:
                break;
        }
    }

    private void paintSegment(float x0, float y0, float x1, float y1, byte value) {
        if (overrideMask == null || srcW <= 0 || srcH <= 0) {
            invalidate();
            return;
        }
        float dist = (float) Math.hypot(x1 - x0, y1 - y0);
        int steps = Math.max(1, (int) Math.ceil(dist / Math.max(2f, dp(4f))));
        ensureStampCapacity(steps + 1);
        float rectW = Math.max(1f, imageRect.width());
        float rectH = Math.max(1f, imageRect.height());
        int count = 0;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float sx = x0 + (x1 - x0) * t;
            float sy = y0 + (y1 - y0) * t;
            int cx = Math.round((sx - imageRect.left) / rectW * srcW);
            int cy = Math.round((sy - imageRect.top) / rectH * srcH);
            if (count == 0 || stampXs[count - 1] != cx || stampYs[count - 1] != cy) {
                stampXs[count] = cx;
                stampYs[count] = cy;
                count++;
            }
        }
        applyBrushStamps(count, value);
    }

    private void paintOverride(float sx, float sy, byte value) {
        if (overrideMask == null || srcW <= 0 || srcH <= 0) return;
        float rectW = Math.max(1f, imageRect.width());
        float rectH = Math.max(1f, imageRect.height());
        ensureStampCapacity(1);
        stampXs[0] = Math.round((sx - imageRect.left) / rectW * srcW);
        stampYs[0] = Math.round((sy - imageRect.top) / rectH * srcH);
        applyBrushStamps(1, value);
    }

    private void ensureStampCapacity(int needed) {
        if (stampXs.length < needed) {
            int nextCap = Math.max(needed, stampXs.length * 2);
            stampXs = new int[nextCap];
            stampYs = new int[nextCap];
        }
    }

    private void applyBrushStamps(int count, byte value) {
        if (!StampBrushKernel.computeDirtyRect(
                stampXs, stampYs, count, brushRadiusPx, srcW, srcH, dirtyRect)) {
            invalidate();
            return;
        }
        int dirtyX0 = dirtyRect[0];
        int dirtyY0 = dirtyRect[1];
        int dirtyW = dirtyRect[2] - dirtyX0 + 1;
        int dirtyH = dirtyRect[3] - dirtyY0 + 1;
        int pixelCount = dirtyW * dirtyH;

        boolean erase = value < 0;
        boolean canUpdateResult = result != null && result.isMutable() && !result.isRecycled()
                && result.getWidth() == srcW && result.getHeight() == srcH;
        boolean canReadOriginal = !erase && original != null && !original.isRecycled()
                && original.getWidth() == srcW && original.getHeight() == srcH;

        if (canUpdateResult && (erase || canReadOriginal)) {
            if (dirtyResultBuf == null || dirtyResultBuf.length < pixelCount) {
                dirtyResultBuf = new int[pixelCount];
            }
            // Instant visual feedback on the preview bitmap before full recompute on finger up.
            result.getPixels(dirtyResultBuf, 0, dirtyW, dirtyX0, dirtyY0, dirtyW, dirtyH);
            int[] origBuf = null;
            if (!erase) {
                if (dirtyOrigBuf == null || dirtyOrigBuf.length < pixelCount) {
                    dirtyOrigBuf = new int[pixelCount];
                }
                original.getPixels(dirtyOrigBuf, 0, dirtyW, dirtyX0, dirtyY0, dirtyW, dirtyH);
                origBuf = dirtyOrigBuf;
            }
            StampBrushKernel.applyStamps(
                    overrideMask, srcW, srcH,
                    dirtyResultBuf, origBuf,
                    dirtyX0, dirtyY0, dirtyW, dirtyH,
                    stampXs, stampYs, count, brushRadiusPx, value);
            result.setPixels(dirtyResultBuf, 0, dirtyW, dirtyX0, dirtyY0, dirtyW, dirtyH);
        } else {
            StampBrushKernel.applyStamps(
                    overrideMask, srcW, srcH,
                    null, null,
                    dirtyX0, dirtyY0, dirtyW, dirtyH,
                    stampXs, stampYs, count, brushRadiusPx, value);
        }
        invalidate();
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    private static float clampF(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
