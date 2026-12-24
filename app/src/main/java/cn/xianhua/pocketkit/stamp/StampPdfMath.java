package cn.xianhua.pocketkit.stamp;

/**
 * Pure Java geometry helper mapping displayed normalized stamp placements into PDF user space.
 * Handles PDF page CropBox origin offsets and 0/90/180/270 degree page rotation accurately.
 */
public final class StampPdfMath {

    /**
     * Normalized display placement matching what the user sees on screen:
     * origin is top-left of the upright rendered page, coordinates in [0..1].
     */
    public static final class PdfPlacement {
        /** Center of the stamp in PDF user space (points). */
        public final float centerX, centerY;
        /** Width and height of the stamp in PDF user space (points). */
        public final float width, height;
        /** Counter-clockwise rotation angle around stamp center in PDF user space (degrees). */
        public final float ccwDegrees;

        public PdfPlacement(float centerX, float centerY, float width, float height, float ccwDegrees) {
            this.centerX = centerX;
            this.centerY = centerY;
            this.width = width;
            this.height = height;
            this.ccwDegrees = ccwDegrees;
        }
    }

    private StampPdfMath() { }

    /**
     * Maps a displayed placement onto a PDF page's unrotated user coordinate box.
     *
     * @param boxLeft     CropBox (or MediaBox) lower-left X
     * @param boxBottom   CropBox (or MediaBox) lower-left Y
     * @param boxWidth    CropBox width (unrotated)
     * @param boxHeight   CropBox height (unrotated)
     * @param pageRotDeg  PDF page {@code /Rotate} clockwise degrees (0, 90, 180, 270)
     * @param cxNorm      stamp center X normalized on upright rendered page [0..1]
     * @param cyNorm      stamp center Y normalized on upright rendered page [0..1]
     * @param wNorm       stamp width normalized relative to upright rendered page width
     * @param hNorm       stamp height normalized relative to upright rendered page height
     * @param cwStampDeg  stamp clockwise rotation angle on screen (Android Canvas degrees)
     */
    public static PdfPlacement toPdfUserSpace(float boxLeft, float boxBottom,
                                              float boxWidth, float boxHeight,
                                              int pageRotDeg,
                                              float cxNorm, float cyNorm,
                                              float wNorm, float hNorm,
                                              float cwStampDeg) {
        int rot = ((pageRotDeg % 360) + 360) % 360;
        if (rot != 90 && rot != 180 && rot != 270) rot = 0;

        float displayW = (rot == 90 || rot == 270) ? boxHeight : boxWidth;
        float displayH = (rot == 90 || rot == 270) ? boxWidth : boxHeight;
        float stampW = Math.max(0.5f, wNorm * displayW);
        float stampH = Math.max(0.5f, hNorm * displayH);

        float cx;
        float cy;
        float ccwDeg;
        switch (rot) {
            case 90:
                // Viewer rotates page 90° CW: user (0, 0) lands at top-left (display 0, 0),
                // +userX points down (+displayY), +userY points right (+displayX).
                cx = boxLeft + cyNorm * boxWidth;
                cy = boxBottom + cxNorm * boxHeight;
                ccwDeg = -cwStampDeg + 90f;
                break;
            case 180:
                // Viewer rotates page 180°: user (0, 0) lands at top-right.
                cx = boxLeft + (1f - cxNorm) * boxWidth;
                cy = boxBottom + cyNorm * boxHeight;
                ccwDeg = -cwStampDeg + 180f;
                break;
            case 270:
                // Viewer rotates page 270° CW (90° CCW): user (0, 0) lands at bottom-right.
                cx = boxLeft + (1f - cyNorm) * boxWidth;
                cy = boxBottom + (1f - cxNorm) * boxHeight;
                ccwDeg = -cwStampDeg - 90f;
                break;
            default:
                // Standard upright PDF: user (0, 0) is bottom-left, +userY points up.
                cx = boxLeft + cxNorm * boxWidth;
                cy = boxBottom + (1f - cyNorm) * boxHeight;
                ccwDeg = -cwStampDeg;
                break;
        }
        return new PdfPlacement(cx, cy, stampW, stampH, normalizeDegrees(ccwDeg));
    }

    /** Computes a clean 6-value affine matrix [a, b, c, d, e, f] drawing unit square [0..1]x[0..1] centered at (cx,cy). */
    public static float[] unitImageMatrix(PdfPlacement p) {
        double rad = Math.toRadians(p.ccwDegrees);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);
        float a = cos * p.width;
        float b = sin * p.width;
        float c = -sin * p.height;
        float d = cos * p.height;
        float e = p.centerX - 0.5f * a - 0.5f * c;
        float f = p.centerY - 0.5f * b - 0.5f * d;
        return new float[]{a, b, c, d, e, f};
    }

    private static float normalizeDegrees(float deg) {
        float r = deg % 360f;
        if (r > 180f) r -= 360f;
        if (r <= -180f) r += 360f;
        return r;
    }
}
