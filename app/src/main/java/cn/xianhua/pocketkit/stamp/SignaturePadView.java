package cn.xianhua.pocketkit.stamp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Smooth quadratic-Bezier handwriting pad that exports crisp transparent-background signatures.
 */
public final class SignaturePadView extends View {

    private static final class Stroke {
        final Path path;
        final int color;
        final float width;
        Stroke(Path path, int color, float width) {
            this.path = path;
            this.color = color;
            this.width = width;
        }
    }

    private final List<Stroke> strokes = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Stroke current;
    private float lastX, lastY;
    private int inkColor = Color.parseColor("#111827");
    private float strokeWidthDp = 4.5f;
    private Runnable onChanged;

    public SignaturePadView(Context context) {
        super(context);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);

        guidePaint.setColor(Color.parseColor("#CBD5E1"));
        guidePaint.setStrokeWidth(dp(1f));
        guidePaint.setTextSize(dp(13f));
    }

    public void setOnChanged(Runnable onChanged) { this.onChanged = onChanged; }

    public void setInkColor(int color) { this.inkColor = color; }

    public void setStrokeWidthDp(float widthDp) {
        this.strokeWidthDp = Math.max(1.5f, Math.min(14f, widthDp));
    }

    public boolean isEmpty() { return strokes.isEmpty(); }

    public void undo() {
        if (strokes.isEmpty()) return;
        strokes.remove(strokes.size() - 1);
        invalidate();
        if (onChanged != null) onChanged.run();
    }

    public void clear() {
        strokes.clear();
        current = null;
        invalidate();
        if (onChanged != null) onChanged.run();
    }

    /** Renders strokes at crisp resolution onto a transparent canvas and auto-trims empty margins. */
    public Bitmap exportTrimmedBitmap() {
        if (strokes.isEmpty() || getWidth() <= 0 || getHeight() <= 0) return null;
        float scale = Math.min(2.2f, 1600f / Math.max(1f, Math.max(getWidth(), getHeight())));
        int bw = Math.max(1, Math.round(getWidth() * scale));
        int bh = Math.max(1, Math.round(getHeight() * scale));
        Bitmap full = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(full);
        canvas.scale(scale, scale);
        for (Stroke s : strokes) {
            paint.setColor(s.color);
            paint.setStrokeWidth(s.width);
            canvas.drawPath(s.path, paint);
        }
        int[] pixels = new int[bw * bh];
        full.getPixels(pixels, 0, bw, 0, 0, bw, bh);
        full.recycle();
        return StampLibrary.trimmedBitmap(pixels, bw, bh, true);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(Color.WHITE);
        float baseY = getHeight() * 0.72f;
        canvas.drawLine(dp(20f), baseY, getWidth() - dp(20f), baseY, guidePaint);
        if (strokes.isEmpty()) {
            canvas.drawText("在此处手写签名（导出时自动去白底并紧致裁边）", dp(22f), getHeight() * 0.45f, guidePaint);
        }
        for (Stroke s : strokes) {
            paint.setColor(s.color);
            paint.setStrokeWidth(s.width);
            canvas.drawPath(s.path, paint);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        getParent().requestDisallowInterceptTouchEvent(true);
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                Path path = new Path();
                path.moveTo(x, y);
                path.lineTo(x + 0.01f, y + 0.01f); // ensures single tap dots render cleanly
                current = new Stroke(path, inkColor, dp(strokeWidthDp));
                strokes.add(current);
                lastX = x;
                lastY = y;
                invalidate();
                if (onChanged != null) onChanged.run();
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (current != null) {
                    float midX = (lastX + x) * 0.5f;
                    float midY = (lastY + y) * 0.5f;
                    current.path.quadTo(lastX, lastY, midX, midY);
                    lastX = x;
                    lastY = y;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (current != null) {
                    current.path.lineTo(x, y);
                    current = null;
                    invalidate();
                }
                return true;
            default:
                return false;
        }
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    @SuppressWarnings("unused")
    private RectF strokeBounds() {
        RectF r = new RectF();
        for (Stroke s : strokes) {
            RectF sub = new RectF();
            s.path.computeBounds(sub, true);
            r.union(sub);
        }
        return r;
    }
}
