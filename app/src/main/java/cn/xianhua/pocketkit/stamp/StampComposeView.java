package cn.xianhua.pocketkit.stamp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Interactive composer placing one or more transparent stamps/signatures over an image or PDF page.
 * Single-finger drag moves, bottom-right handle scales+rotates, two fingers pinch-scale+rotate.
 */
public final class StampComposeView extends View {

    public static final class PlacedStamp {
        public final int pageIndex;
        public final Bitmap bitmap;
        public final String label;
        /** Center position normalized relative to displayed page rect [0..1]. */
        public float cxNorm;
        public float cyNorm;
        /** Width fraction relative to page width; height derives from aspect ratio. */
        public float wNorm;
        /** Clockwise rotation in degrees. */
        public float rotationDeg;
        /** Opacity [0.1..1.0]. */
        public float alpha = 0.96f;
        /** Multiply blending lets black printed lines show through red seal ink. */
        public boolean multiply = true;

        public PlacedStamp(int pageIndex, Bitmap bitmap, String label, float cxNorm, float cyNorm, float wNorm) {
            this.pageIndex = pageIndex;
            this.bitmap = bitmap;
            this.label = label;
            this.cxNorm = cxNorm;
            this.cyNorm = cyNorm;
            this.wNorm = wNorm;
        }

        public float heightNorm(float pageAspectWOverH) {
            float stampAspect = bitmap.getHeight() / (float) Math.max(1, bitmap.getWidth());
            return wNorm * stampAspect * pageAspectWOverH;
        }
    }

    public interface SelectionListener {
        void onSelectionChanged(PlacedStamp selected);
    }

    private final List<PlacedStamp> stamps = new ArrayList<>();
    private final Paint bgPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint stampPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final PorterDuffXfermode multiplyMode = new PorterDuffXfermode(PorterDuff.Mode.MULTIPLY);
    private final RectF pageRect = new RectF();
    private final Matrix drawMatrix = new Matrix();

    private Bitmap pageBitmap;
    private int currentPageIndex;
    private PlacedStamp selected;
    private SelectionListener listener;
    private PdfSecurityCore.WatermarkSpec watermarkSpec;
    private boolean watermarkVisibleOnPage = true;

    private boolean draggingMove;
    private boolean draggingHandle;
    private boolean twoFinger;
    private float startTouchX, startTouchY;
    private float startCx, startCy, startW, startRot, startDist, startAngle;
    private float pinchStartDist, pinchStartAngle, pinchStartW, pinchStartRot;

    public StampComposeView(Context context) {
        super(context);
        boxPaint.setColor(Color.parseColor("#2264DC"));
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setStrokeWidth(dp(1.8f));
        boxPaint.setPathEffect(new DashPathEffect(new float[]{dp(5f), dp(3f)}, 0f));

        handleFill.setColor(Color.parseColor("#2264DC"));
        handleStroke.setColor(Color.WHITE);
        handleStroke.setStyle(Paint.Style.STROKE);
        handleStroke.setStrokeWidth(dp(2f));
    }

    public void setSelectionListener(SelectionListener listener) { this.listener = listener; }

    public void setPage(int pageIndex, Bitmap bitmap) {
        this.currentPageIndex = pageIndex;
        this.pageBitmap = bitmap;
        if (selected != null && selected.pageIndex != pageIndex) {
            selected = null;
            notifySelection();
        }
        invalidate();
    }

    public List<PlacedStamp> allStamps() { return stamps; }

    public List<PlacedStamp> stampsForPage(int pageIndex) {
        List<PlacedStamp> out = new ArrayList<>();
        for (PlacedStamp s : stamps) {
            if (s.pageIndex == pageIndex) out.add(s);
        }
        return out;
    }

    public PlacedStamp getSelected() { return selected; }

    public void addStamp(Bitmap bmp, String label, float defaultWidthNorm) {
        if (bmp == null || bmp.isRecycled()) return;
        // Slight stagger if multiple stamps already exist on this page.
        int existing = stampsForPage(currentPageIndex).size();
        float offset = (existing % 4) * 0.035f;
        PlacedStamp ps = new PlacedStamp(
                currentPageIndex,
                bmp,
                label,
                Math.min(0.82f, 0.5f + offset),
                Math.min(0.82f, 0.55f + offset),
                Math.max(0.08f, Math.min(0.65f, defaultWidthNorm)));
        stamps.add(ps);
        selected = ps;
        notifySelection();
        invalidate();
    }

    public void duplicateSelected() {
        if (selected == null) return;
        PlacedStamp copy = new PlacedStamp(
                selected.pageIndex,
                selected.bitmap,
                selected.label,
                Math.min(0.9f, selected.cxNorm + 0.06f),
                Math.min(0.9f, selected.cyNorm + 0.06f),
                selected.wNorm);
        copy.rotationDeg = selected.rotationDeg;
        copy.alpha = selected.alpha;
        copy.multiply = selected.multiply;
        stamps.add(copy);
        selected = copy;
        notifySelection();
        invalidate();
    }

    public void bringSelectedToFront() {
        if (selected == null) return;
        if (stamps.remove(selected)) {
            stamps.add(selected);
            invalidate();
        }
    }

    public void deleteSelected() {
        if (selected == null) return;
        stamps.remove(selected);
        selected = null;
        notifySelection();
        invalidate();
    }

    public void clearAllStamps() {
        stamps.clear();
        selected = null;
        notifySelection();
        invalidate();
    }

    public void invalidateOverlay() { invalidate(); }

    public void setWatermark(PdfSecurityCore.WatermarkSpec spec, boolean visibleOnCurrentPage) {
        this.watermarkSpec = spec;
        this.watermarkVisibleOnPage = visibleOnCurrentPage;
        invalidate();
    }

    private void notifySelection() {
        if (listener != null) listener.onSelectionChanged(selected);
    }

    private void computePageRect() {
        if (pageBitmap == null || pageBitmap.isRecycled()) {
            pageRect.setEmpty();
            return;
        }
        float vw = Math.max(1, getWidth());
        float vh = Math.max(1, getHeight());
        float pad = dp(10f);
        float fit = Math.min((vw - pad * 2) / Math.max(1, pageBitmap.getWidth()),
                (vh - pad * 2) / Math.max(1, pageBitmap.getHeight()));
        float dw = pageBitmap.getWidth() * fit;
        float dh = pageBitmap.getHeight() * fit;
        pageRect.set((vw - dw) * 0.5f, (vh - dh) * 0.5f, (vw + dw) * 0.5f, (vh + dh) * 0.5f);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(Color.parseColor("#DCE3EE"));
        if (pageBitmap == null || pageBitmap.isRecycled()) {
            Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
            hint.setColor(Color.parseColor("#61718A"));
            hint.setTextSize(dp(14f));
            hint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("请先在上方选择 PDF 文档或图片", getWidth() * 0.5f, getHeight() * 0.5f, hint);
            return;
        }
        computePageRect();

        // Subtle paper shadow behind the page.
        Paint shadow = new Paint();
        shadow.setColor(Color.argb(40, 15, 23, 42));
        canvas.drawRect(pageRect.left + dp(2f), pageRect.top + dp(3f), pageRect.right + dp(2f), pageRect.bottom + dp(3f), shadow);
        canvas.drawRect(pageRect, bgPaintWhite());

        int layer = canvas.saveLayer(pageRect, null);
        canvas.drawBitmap(pageBitmap, null, pageRect, bgPaint);

        for (PlacedStamp s : stamps) {
            if (s.pageIndex != currentPageIndex || s.bitmap.isRecycled()) continue;
            float[] dims = stampScreenGeometry(s);
            float cx = dims[0], cy = dims[1], w = dims[2], h = dims[3];
            drawMatrix.reset();
            drawMatrix.postScale(w / Math.max(1f, s.bitmap.getWidth()), h / Math.max(1f, s.bitmap.getHeight()));
            drawMatrix.postTranslate(-w * 0.5f, -h * 0.5f);
            drawMatrix.postRotate(s.rotationDeg);
            drawMatrix.postTranslate(cx, cy);
            stampPaint.setAlpha(Math.round(Math.max(0.05f, Math.min(1f, s.alpha)) * 255));
            stampPaint.setXfermode(s.multiply ? multiplyMode : null);
            canvas.drawBitmap(s.bitmap, drawMatrix, stampPaint);
        }
        stampPaint.setXfermode(null);
        stampPaint.setAlpha(255);

        if (watermarkSpec != null && watermarkSpec.isActive() && watermarkVisibleOnPage) {
            canvas.save();
            canvas.clipRect(pageRect);
            canvas.translate(pageRect.left, pageRect.top);
            WatermarkRenderer.drawWatermark(canvas, pageRect.width(), pageRect.height(), watermarkSpec);
            canvas.restore();
        }

        canvas.restoreToCount(layer);

        if (selected != null && selected.pageIndex == currentPageIndex) {
            float[] dims = stampScreenGeometry(selected);
            float cx = dims[0], cy = dims[1], w = dims[2], h = dims[3];
            canvas.save();
            canvas.translate(cx, cy);
            canvas.rotate(selected.rotationDeg);
            canvas.drawRect(-w * 0.5f, -h * 0.5f, w * 0.5f, h * 0.5f, boxPaint);
            float hr = dp(10f);
            canvas.drawCircle(w * 0.5f, h * 0.5f, hr, handleFill);
            canvas.drawCircle(w * 0.5f, h * 0.5f, hr, handleStroke);
            canvas.restore();
        }
    }

    private Paint bgPaintWhite() {
        Paint p = new Paint();
        p.setColor(Color.WHITE);
        return p;
    }

    private float[] stampScreenGeometry(PlacedStamp s) {
        float cx = pageRect.left + s.cxNorm * pageRect.width();
        float cy = pageRect.top + s.cyNorm * pageRect.height();
        float w = Math.max(dp(16f), s.wNorm * pageRect.width());
        float h = w * (s.bitmap.getHeight() / (float) Math.max(1, s.bitmap.getWidth()));
        return new float[]{cx, cy, w, h};
    }

    private float[] handleScreenPos(PlacedStamp s) {
        float[] dims = stampScreenGeometry(s);
        double rad = Math.toRadians(s.rotationDeg);
        float hw = dims[2] * 0.5f;
        float hh = dims[3] * 0.5f;
        float hx = dims[0] + (float) (hw * Math.cos(rad) - hh * Math.sin(rad));
        float hy = dims[1] + (float) (hw * Math.sin(rad) + hh * Math.cos(rad));
        return new float[]{hx, hy};
    }

    private boolean hitStamp(PlacedStamp s, float sx, float sy) {
        float[] dims = stampScreenGeometry(s);
        float dx = sx - dims[0];
        float dy = sy - dims[1];
        double rad = Math.toRadians(-s.rotationDeg);
        float lx = (float) (dx * Math.cos(rad) - dy * Math.sin(rad));
        float ly = (float) (dx * Math.sin(rad) + dy * Math.cos(rad));
        float pad = dp(10f);
        return Math.abs(lx) <= dims[2] * 0.5f + pad && Math.abs(ly) <= dims[3] * 0.5f + pad;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (pageBitmap == null || pageBitmap.isRecycled()) return false;
        getParent().requestDisallowInterceptTouchEvent(true);
        computePageRect();

        int action = event.getActionMasked();
        if (event.getPointerCount() >= 2 && selected != null && selected.pageIndex == currentPageIndex) {
            float dx = event.getX(1) - event.getX(0);
            float dy = event.getY(1) - event.getY(0);
            float dist = Math.max(1f, (float) Math.hypot(dx, dy));
            float angle = (float) Math.toDegrees(Math.atan2(dy, dx));
            if (!twoFinger) {
                twoFinger = true;
                draggingMove = false;
                draggingHandle = false;
                pinchStartDist = dist;
                pinchStartAngle = angle;
                pinchStartW = selected.wNorm;
                pinchStartRot = selected.rotationDeg;
            } else {
                selected.wNorm = clampF(pinchStartW * (dist / pinchStartDist), 0.05f, 0.95f);
                selected.rotationDeg = normalizeDeg(pinchStartRot + (angle - pinchStartAngle));
                notifySelection();
                invalidate();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            twoFinger = false;
            return true;
        }

        float x = event.getX();
        float y = event.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            twoFinger = false;
            draggingHandle = false;
            draggingMove = false;
            if (selected != null && selected.pageIndex == currentPageIndex) {
                float[] hp = handleScreenPos(selected);
                if (Math.hypot(x - hp[0], y - hp[1]) <= dp(26f)) {
                    float[] dims = stampScreenGeometry(selected);
                    draggingHandle = true;
                    startDist = Math.max(1f, (float) Math.hypot(x - dims[0], y - dims[1]));
                    startAngle = (float) Math.toDegrees(Math.atan2(y - dims[1], x - dims[0]));
                    startW = selected.wNorm;
                    startRot = selected.rotationDeg;
                    return true;
                }
            }
            // Topmost hit wins.
            PlacedStamp hit = null;
            for (int i = stamps.size() - 1; i >= 0; i--) {
                PlacedStamp s = stamps.get(i);
                if (s.pageIndex == currentPageIndex && hitStamp(s, x, y)) {
                    hit = s;
                    break;
                }
            }
            if (hit != selected) {
                selected = hit;
                notifySelection();
            }
            if (hit != null) {
                draggingMove = true;
                startTouchX = x;
                startTouchY = y;
                startCx = hit.cxNorm;
                startCy = hit.cyNorm;
            }
            invalidate();
            return true;
        }

        if (action == MotionEvent.ACTION_MOVE && !twoFinger && selected != null) {
            if (draggingHandle) {
                float[] dims = stampScreenGeometry(selected);
                float dist = Math.max(1f, (float) Math.hypot(x - dims[0], y - dims[1]));
                float angle = (float) Math.toDegrees(Math.atan2(y - dims[1], x - dims[0]));
                selected.wNorm = clampF(startW * (dist / startDist), 0.05f, 0.95f);
                selected.rotationDeg = normalizeDeg(startRot + (angle - startAngle));
                notifySelection();
                invalidate();
                return true;
            }
            if (draggingMove) {
                selected.cxNorm = clampF(startCx + (x - startTouchX) / Math.max(1f, pageRect.width()), 0.02f, 0.98f);
                selected.cyNorm = clampF(startCy + (y - startTouchY) / Math.max(1f, pageRect.height()), 0.02f, 0.98f);
                invalidate();
                return true;
            }
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            draggingHandle = false;
            draggingMove = false;
            twoFinger = false;
            return true;
        }
        return true;
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    private static float clampF(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float normalizeDeg(float d) {
        float r = d % 360f;
        if (r > 180f) r -= 360f;
        if (r <= -180f) r += 360f;
        return r;
    }
}
