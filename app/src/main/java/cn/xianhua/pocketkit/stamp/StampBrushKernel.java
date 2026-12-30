package cn.xianhua.pocketkit.stamp;

import java.util.Arrays;

/**
 * Pure-Java circular brush span-fill kernel used by {@link StampCutoutView}.
 *
 * <p>Kept free of Android imports so JVM harnesses can verify pixel parity and benchmark
 * dirty-rect updates directly.
 */
final class StampBrushKernel {
    private StampBrushKernel() {}

    /**
     * Computes the clamped inclusive union bounding box {@code [x0, y0, x1, y1]} of all circular
     * stamps that overlap the image bounds {@code [0..srcW-1, 0..srcH-1]}.
     *
     * @return {@code true} if at least one stamp overlaps the image; {@code false} if empty.
     */
    static boolean computeDirtyRect(
            int[] centersX,
            int[] centersY,
            int count,
            int radius,
            int srcW,
            int srcH,
            int[] outRect) {
        if (centersX == null || centersY == null || outRect == null || outRect.length < 4
                || count <= 0 || radius < 0 || srcW <= 0 || srcH <= 0) {
            return false;
        }
        int minX = srcW;
        int minY = srcH;
        int maxX = -1;
        int maxY = -1;
        for (int i = 0; i < count; i++) {
            int cx = centersX[i];
            int cy = centersY[i];
            int sx0 = Math.max(0, cx - radius);
            int sx1 = Math.min(srcW - 1, cx + radius);
            if (sx0 > sx1) continue;
            int sy0 = Math.max(0, cy - radius);
            int sy1 = Math.min(srcH - 1, cy + radius);
            if (sy0 > sy1) continue;
            if (sx0 < minX) minX = sx0;
            if (sy0 < minY) minY = sy0;
            if (sx1 > maxX) maxX = sx1;
            if (sy1 > maxY) maxY = sy1;
        }
        if (maxX < minX || maxY < minY) {
            return false;
        }
        outRect[0] = minX;
        outRect[1] = minY;
        outRect[2] = maxX;
        outRect[3] = maxY;
        return true;
    }

    /**
     * Applies one or more circular stamps to {@code overrideMask} and optionally updates a
     * dirty-rectangle preview buffer in-place.
     *
     * <p>Each row span half-width is computed from {@code r^2 - dy^2} with integer boundary
     * checks so the filled pixels match {@code dx * dx + dy * dy <= r * r} exactly.
     *
     * @param overrideMask full-image override mask ({@code srcW * srcH}), updated for every covered pixel
     * @param srcW full image width
     * @param srcH full image height
     * @param dirtyResult optional ARGB pixel buffer for the dirty rectangle ({@code dirtyW * dirtyH});
     *                    when {@code null}, only {@code overrideMask} is updated
     * @param dirtyOrig optional ARGB pixel buffer of the original image for the dirty rectangle,
     *                  used when {@code value >= 0} (restore mode)
     * @param dirtyX0 left edge of the dirty rectangle in image coordinates
     * @param dirtyY0 top edge of the dirty rectangle in image coordinates
     * @param dirtyW width of the dirty rectangle
     * @param dirtyH height of the dirty rectangle
     * @param centersX stamp center X coordinates
     * @param centersY stamp center Y coordinates
     * @param count number of valid entries in {@code centersX}/{@code centersY}
     * @param radius brush radius in image pixels
     * @param value override value ({@code < 0} for erase, {@code >= 0} for restore)
     */
    static void applyStamps(
            byte[] overrideMask,
            int srcW,
            int srcH,
            int[] dirtyResult,
            int[] dirtyOrig,
            int dirtyX0,
            int dirtyY0,
            int dirtyW,
            int dirtyH,
            int[] centersX,
            int[] centersY,
            int count,
            int radius,
            byte value) {
        if (overrideMask == null || centersX == null || centersY == null
                || srcW <= 0 || srcH <= 0 || count <= 0 || radius < 0) {
            return;
        }
        final boolean erase = value < 0;
        final boolean updatePixels = dirtyResult != null && dirtyW > 0 && dirtyH > 0
                && (erase || dirtyOrig != null);
        final int dirtyX1 = dirtyX0 + dirtyW - 1;
        final int dirtyY1 = dirtyY0 + dirtyH - 1;
        final long r2 = (long) radius * radius;

        for (int i = 0; i < count; i++) {
            int cx = centersX[i];
            int cy = centersY[i];
            int y0 = Math.max(0, cy - radius);
            int y1 = Math.min(srcH - 1, cy + radius);
            if (y0 > y1) continue;

            for (int y = y0; y <= y1; y++) {
                long dy = y - cy;
                long rem = r2 - dy * dy;
                if (rem < 0L) continue;
                int halfW = (int) Math.sqrt(rem);
                while ((halfW + 1L) * (halfW + 1L) <= rem) {
                    halfW++;
                }
                while ((long) halfW * halfW > rem) {
                    halfW--;
                }

                int x0 = Math.max(0, cx - halfW);
                int x1 = Math.min(srcW - 1, cx + halfW);
                if (x0 > x1) continue;

                int rowOffset = y * srcW;
                Arrays.fill(overrideMask, rowOffset + x0, rowOffset + x1 + 1, value);

                if (updatePixels && y >= dirtyY0 && y <= dirtyY1) {
                    int px0 = Math.max(dirtyX0, x0);
                    int px1 = Math.min(dirtyX1, x1);
                    if (px0 <= px1) {
                        int bufOffset = (y - dirtyY0) * dirtyW + (px0 - dirtyX0);
                        int len = px1 - px0 + 1;
                        if (erase) {
                            Arrays.fill(dirtyResult, bufOffset, bufOffset + len, 0);
                        } else {
                            System.arraycopy(dirtyOrig, bufOffset, dirtyResult, bufOffset, len);
                        }
                    }
                }
            }
        }
    }
}
