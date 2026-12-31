package cn.xianhua.pocketkit.idphoto;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * Live 4R (6-inch, 102x152 mm, 1205x1795 px @ 300 DPI) print-sheet preview showing
 * tiled ID photo copies, symmetric margins, and optional dashed cut guides.
 */
public final class IdPhotoSheetView extends View {
    private final Paint backdropPaint = new Paint();
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paperPaint = new Paint();
    private final Paint paperStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint cutLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint placeholderPaint = new Paint();
    private final Paint emptyTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF paperRect = new RectF();
    private final RectF tileDrawRect = new RectF();
    private final Matrix tileMatrix = new Matrix();

    private Bitmap photoBitmap;
    private IdPhotoLayoutMath.PrintSheetLayout layout =
            IdPhotoLayoutMath.compute4RLayout(
                    IdPhotoLayoutMath.PRESETS.get(0),
                    IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX,
                    IdPhotoLayoutMath.DEFAULT_SHEET_GAP_PX);
    private boolean showCutLines = true;

    public IdPhotoSheetView(Context context) {
        super(context);
        backdropPaint.setColor(Color.parseColor("#182232"));
        shadowPaint.setColor(Color.argb(90, 0, 0, 0));
        paperPaint.setColor(Color.WHITE);

        paperStrokePaint.setColor(Color.parseColor("#CBD5E1"));
        paperStrokePaint.setStyle(Paint.Style.STROKE);
        paperStrokePaint.setStrokeWidth(dp(1f));

        cutLinePaint.setColor(Color.parseColor("#94A3B8"));
        cutLinePaint.setStyle(Paint.Style.STROKE);
        cutLinePaint.setStrokeWidth(dp(0.9f));
        cutLinePaint.setPathEffect(new DashPathEffect(new float[]{dp(4f), dp(3f)}, 0f));

        placeholderPaint.setColor(Color.parseColor("#E2E8F0"));

        emptyTextPaint.setColor(Color.parseColor("#64748B"));
        emptyTextPaint.setTextSize(sp(13f));
        emptyTextPaint.setTextAlign(Paint.Align.CENTER);
    }

    public void setPreview(Bitmap photoBitmap, IdPhotoLayoutMath.PrintSheetLayout layout, boolean showCutLines) {
        this.photoBitmap = photoBitmap;
        if (layout != null) {
            this.layout = layout;
        }
        this.showCutLines = showCutLines;
        invalidate();
    }

    public void setShowCutLines(boolean showCutLines) {
        this.showCutLines = showCutLines;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawRect(0, 0, getWidth(), getHeight(), backdropPaint);
        if (layout == null || getWidth() <= 0 || getHeight() <= 0) return;

        float pad = dp(16f);
        float availW = Math.max(1f, getWidth() - pad * 2f);
        float availH = Math.max(1f, getHeight() - pad * 2f);
        float sheetAspect = layout.sheetWidth / (float) Math.max(1, layout.sheetHeight);
        float pw, ph;
        if (availW / availH >= sheetAspect) {
            ph = availH;
            pw = ph * sheetAspect;
        } else {
            pw = availW;
            ph = pw / sheetAspect;
        }
        float left = (getWidth() - pw) * 0.5f;
        float top = (getHeight() - ph) * 0.5f;
        paperRect.set(left, top, left + pw, top + ph);

        // Soft paper shadow and white 4R sheet
        float sh = dp(3f);
        canvas.drawRect(paperRect.left + sh, paperRect.top + sh,
                paperRect.right + sh, paperRect.bottom + sh, shadowPaint);
        canvas.drawRect(paperRect, paperPaint);
        canvas.drawRect(paperRect, paperStrokePaint);

        float scale = pw / Math.max(1f, layout.sheetWidth);
        boolean hasPhoto = photoBitmap != null && !photoBitmap.isRecycled();

        for (IdPhotoLayoutMath.TileRect tile : layout.tiles) {
            tileDrawRect.set(
                    paperRect.left + tile.left * scale,
                    paperRect.top + tile.top * scale,
                    paperRect.left + tile.right * scale,
                    paperRect.top + tile.bottom * scale);
            if (hasPhoto) {
                drawTileBitmap(canvas, photoBitmap, tileDrawRect, layout.rotated);
            } else {
                canvas.drawRect(tileDrawRect, placeholderPaint);
            }
            if (showCutLines) {
                canvas.drawRect(tileDrawRect, cutLinePaint);
            }
        }

        if (!hasPhoto) {
            canvas.drawText("请先在「人像裁剪」中选择照片",
                    paperRect.centerX(), paperRect.centerY(), emptyTextPaint);
        }
    }

    private void drawTileBitmap(Canvas canvas, Bitmap bmp, RectF dst, boolean rotated) {
        if (!rotated) {
            canvas.drawBitmap(bmp, null, dst, bitmapPaint);
            return;
        }
        tileMatrix.reset();
        int bw = Math.max(1, bmp.getWidth());
        int bh = Math.max(1, bmp.getHeight());
        // Rotate 90 degrees clockwise around origin, then shift into dst rect
        tileMatrix.postRotate(90f);
        tileMatrix.postTranslate(bh, 0f);
        tileMatrix.postScale(dst.width() / bh, dst.height() / bw);
        tileMatrix.postTranslate(dst.left, dst.top);
        canvas.drawBitmap(bmp, tileMatrix, bitmapPaint);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private float sp(float v) {
        return v * getResources().getDisplayMetrics().scaledDensity;
    }
}
