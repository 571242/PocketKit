package cn.xianhua.pocketkit.stamp;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.util.List;

/**
 * Shared Android Canvas text watermark renderer used across:
 * 1) Live preview in {@link StampComposeView},
 * 2) Full-resolution image export, and
 * 3) Transparent Bitmap rendering for PDF embedding via {@code LosslessFactory.createFromImage}
 *    (supporting Chinese & English text without bundled TTF fonts).
 */
public final class WatermarkRenderer {

    private WatermarkRenderer() { }

    /** Draws the configured watermark onto {@code canvas} within {@code (0, 0, width, height)}. */
    public static void drawWatermark(Canvas canvas, float width, float height, PdfSecurityCore.WatermarkSpec spec) {
        if (canvas == null || spec == null || !spec.isActive() || width <= 0 || height <= 0) return;

        float fontSize = PdfSecurityCore.computeWatermarkFontSize(width, spec);
        int alpha = Math.max(12, Math.min(255, Math.round(spec.opacity * 255f)));

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(fontSize);
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        if (spec.whiteWithOutline) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, fontSize / 14f));
            paint.setColor(0xFF000000);
            paint.setAlpha(Math.min(255, alpha + 40));
            drawTextPass(canvas, width, height, spec, paint);

            paint.setStyle(Paint.Style.FILL);
        } else {
            paint.setStyle(Paint.Style.FILL);
        }
        paint.setColor(spec.colorArgb);
        paint.setAlpha(alpha);
        drawTextPass(canvas, width, height, spec, paint);
    }

    private static void drawTextPass(Canvas canvas, float width, float height,
                                     PdfSecurityCore.WatermarkSpec spec, Paint paint) {
        Paint.FontMetrics fm = paint.getFontMetrics();
        float textW = paint.measureText(spec.text);
        float textH = Math.max(1f, fm.descent - fm.ascent);

        if (spec.tiled) {
            List<PdfSecurityCore.TextAnchor> anchors = PdfSecurityCore.computeTiledAnchors(width, height, textW, textH);
            canvas.save();
            canvas.rotate(spec.angleDeg, width * 0.5f, height * 0.5f);
            for (PdfSecurityCore.TextAnchor a : anchors) {
                canvas.drawText(spec.text, a.x, a.y, paint);
            }
            canvas.restore();
            return;
        }

        PdfSecurityCore.TextAnchor anchor = PdfSecurityCore.computeSingleAnchor(
                width, height, textW, fm.ascent, fm.descent, spec.position);
        if (Math.abs(spec.angleDeg) > 0.1f && spec.position == PdfSecurityCore.POS_CENTER) {
            canvas.save();
            canvas.rotate(spec.angleDeg, width * 0.5f, height * 0.5f);
            canvas.drawText(spec.text, anchor.x, anchor.y, paint);
            canvas.restore();
        } else {
            canvas.drawText(spec.text, anchor.x, anchor.y, paint);
        }
    }

    /**
     * Renders the watermark onto a transparent ARGB_8888 Bitmap scaled to fit {@code maxDim}
     * while preserving the target PDF page's displayed aspect ratio.
     */
    public static Bitmap renderToTransparentBitmap(float pageDisplayW, float pageDisplayH,
                                                   int maxDim, PdfSecurityCore.WatermarkSpec spec) {
        float safeW = Math.max(1f, pageDisplayW);
        float safeH = Math.max(1f, pageDisplayH);
        float scale = maxDim / Math.max(safeW, safeH);
        int bw = Math.max(64, Math.round(safeW * scale));
        int bh = Math.max(64, Math.round(safeH * scale));
        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        drawWatermark(canvas, bw, bh, spec);
        return bmp;
    }
}
