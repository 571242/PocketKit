package cn.xianhua.pocketkit.idphoto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure Java 17 math for ID photo 300 DPI sizing, aspect-locked pan-and-zoom crop bounds,
 * and 4R (6-inch, 102x152 mm, 1205x1795 px) print-sheet tiling.
 * Zero Android dependencies so every invariant is verified on host JVM via JUnit 4.
 */
public final class IdPhotoLayoutMath {
    public static final int DPI = 300;
    public static final float MM_PER_INCH = 25.4f;

    /** Standard 4R / 6-inch photo paper at 300 DPI (102 x 152 mm = 1205 x 1795 px). */
    public static final float SHEET_4R_WIDTH_MM = 102f;
    public static final float SHEET_4R_HEIGHT_MM = 152f;
    public static final int SHEET_4R_WIDTH_PX = 1205;
    public static final int SHEET_4R_HEIGHT_PX = 1795;

    public static final int DEFAULT_SHEET_MARGIN_PX = 24;
    public static final int DEFAULT_SHEET_GAP_PX = 18;

    public static final float MIN_ZOOM = 1.0f;
    public static final float MAX_ZOOM = 6.0f;

    public static final class Preset {
        public final String id;
        public final String name;
        public final float widthMm;
        public final float heightMm;
        public final int widthPx;
        public final int heightPx;

        public Preset(String id, String name, float widthMm, float heightMm) {
            this.id = id;
            this.name = name;
            this.widthMm = widthMm;
            this.heightMm = heightMm;
            this.widthPx = mmToPx300Dpi(widthMm);
            this.heightPx = mmToPx300Dpi(heightMm);
        }

        public float aspectRatio() {
            return widthPx / (float) Math.max(1, heightPx);
        }

        public String displayLabel() {
            return String.format(java.util.Locale.ROOT, "%s (%.0f×%.0fmm · %d×%dpx)",
                    name, widthMm, heightMm, widthPx, heightPx);
        }
    }

    /** Resolution-independent crop state anchored on normalized source center [0..1]. */
    public static final class CropState {
        public final float zoom;
        public final float centerXNorm;
        public final float centerYNorm;

        public CropState(float zoom, float centerXNorm, float centerYNorm) {
            this.zoom = zoom;
            this.centerXNorm = centerXNorm;
            this.centerYNorm = centerYNorm;
        }

        public static CropState centered() {
            return new CropState(MIN_ZOOM, 0.5f, 0.5f);
        }
    }

    /** Exact crop rectangle in source image pixel coordinates. */
    public static final class CropRect {
        public final float left;
        public final float top;
        public final float right;
        public final float bottom;

        public CropRect(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public float width() { return Math.max(0f, right - left); }
        public float height() { return Math.max(0f, bottom - top); }
    }

    /** Exact tile placement on a print sheet in pixel coordinates. */
    public static final class TileRect {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public TileRect(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public int width() { return right - left; }
        public int height() { return bottom - top; }
    }

    /** Computed 4R print-sheet tiling grid. */
    public static final class PrintSheetLayout {
        public final int sheetWidth;
        public final int sheetHeight;
        public final int cols;
        public final int rows;
        public final boolean rotated;
        public final int tileWidth;
        public final int tileHeight;
        public final int gapPx;
        public final List<TileRect> tiles;

        public PrintSheetLayout(int sheetWidth, int sheetHeight, int cols, int rows,
                                boolean rotated, int tileWidth, int tileHeight, int gapPx,
                                List<TileRect> tiles) {
            this.sheetWidth = sheetWidth;
            this.sheetHeight = sheetHeight;
            this.cols = cols;
            this.rows = rows;
            this.rotated = rotated;
            this.tileWidth = tileWidth;
            this.tileHeight = tileHeight;
            this.gapPx = gapPx;
            this.tiles = Collections.unmodifiableList(tiles);
        }

        public int count() { return tiles.size(); }
    }

    public static final List<Preset> PRESETS;
    static {
        List<Preset> list = new ArrayList<>();
        list.add(new Preset("one_inch", "一寸", 25f, 35f));
        list.add(new Preset("small_one_inch", "小一寸", 22f, 32f));
        list.add(new Preset("large_one_inch", "大一寸", 33f, 48f));
        list.add(new Preset("two_inch", "二寸", 35f, 49f));
        list.add(new Preset("small_two_inch", "小二寸", 35f, 45f));
        list.add(new Preset("passport_cn", "护照 / 港澳通行证", 33f, 48f));
        list.add(new Preset("visa_us", "美国签证 (2×2英寸)", 51f, 51f));
        list.add(new Preset("visa_jp", "日本签证", 45f, 45f));
        list.add(new Preset("id_card", "身份证 / 社保卡", 26f, 32f));
        PRESETS = Collections.unmodifiableList(list);
    }

    private IdPhotoLayoutMath() { }

    /** Converts millimeters to integer pixels at 300 DPI. */
    public static int mmToPx300Dpi(float mm) {
        if (mm <= 0f) throw new IllegalArgumentException("mm must be positive: " + mm);
        return Math.max(1, Math.round(mm / MM_PER_INCH * DPI));
    }

    /** Finds a preset by id, falling back to the first preset (一寸). */
    public static Preset findPreset(String id) {
        if (id != null) {
            for (Preset p : PRESETS) {
                if (p.id.equals(id)) return p;
            }
        }
        return PRESETS.get(0);
    }

    /**
     * Clamps zoom to [MIN_ZOOM, MAX_ZOOM] and clamps normalized center so the aspect-locked
     * crop window stays completely inside [0, srcW] x [0, srcH].
     */
    public static CropState clampState(int srcW, int srcH, float targetAspect, CropState state) {
        if (srcW <= 0 || srcH <= 0 || targetAspect <= 0f) {
            return CropState.centered();
        }
        CropState s = state == null ? CropState.centered() : state;
        float zoom = clamp(s.zoom, MIN_ZOOM, MAX_ZOOM);
        float[] baseDims = baseCropDimensions(srcW, srcH, targetAspect);
        float halfW = (baseDims[0] / zoom) * 0.5f / srcW;
        float halfH = (baseDims[1] / zoom) * 0.5f / srcH;

        float minCx = Math.min(0.5f, halfW);
        float maxCx = Math.max(0.5f, 1f - halfW);
        float minCy = Math.min(0.5f, halfH);
        float maxCy = Math.max(0.5f, 1f - halfH);

        float cx = clamp(s.centerXNorm, minCx, maxCx);
        float cy = clamp(s.centerYNorm, minCy, maxCy);
        return new CropState(zoom, cx, cy);
    }

    /**
     * Applies a screen-space drag (dxView, dyView) where dragging the photo right/down moves
     * the crop window left/up over the source image.
     */
    public static CropState panByViewportDelta(int srcW, int srcH, float targetAspect,
                                               CropState current,
                                               float dxView, float dyView,
                                               float viewportW, float viewportH) {
        if (srcW <= 0 || srcH <= 0 || viewportW <= 0f || viewportH <= 0f) {
            return clampState(srcW, srcH, targetAspect, current);
        }
        CropState clamped = clampState(srcW, srcH, targetAspect, current);
        CropRect rect = computeCropRect(srcW, srcH, targetAspect, clamped);
        float dCx = -(dxView / viewportW) * (rect.width() / srcW);
        float dCy = -(dyView / viewportH) * (rect.height() / srcH);
        return clampState(srcW, srcH, targetAspect,
                new CropState(clamped.zoom, clamped.centerXNorm + dCx, clamped.centerYNorm + dCy));
    }

    /**
     * Applies pinch zoom around a normalized viewport focus point (focusXNorm, focusYNorm)
     * in [-0.5, +0.5] relative to the viewport center, keeping the source point under the
     * fingers anchored.
     */
    public static CropState zoomAroundFocus(int srcW, int srcH, float targetAspect,
                                            CropState current, float scaleFactor,
                                            float focusXNorm, float focusYNorm) {
        if (srcW <= 0 || srcH <= 0 || scaleFactor <= 0f) {
            return clampState(srcW, srcH, targetAspect, current);
        }
        CropState before = clampState(srcW, srcH, targetAspect, current);
        float newZoom = clamp(before.zoom * scaleFactor, MIN_ZOOM, MAX_ZOOM);
        float[] baseDims = baseCropDimensions(srcW, srcH, targetAspect);

        float oldFracW = (baseDims[0] / before.zoom) / srcW;
        float oldFracH = (baseDims[1] / before.zoom) / srcH;
        float newFracW = (baseDims[0] / newZoom) / srcW;
        float newFracH = (baseDims[1] / newZoom) / srcH;

        float fx = clamp(focusXNorm, -0.5f, 0.5f);
        float fy = clamp(focusYNorm, -0.5f, 0.5f);

        float anchorX = before.centerXNorm + fx * oldFracW;
        float anchorY = before.centerYNorm + fy * oldFracH;

        float newCx = anchorX - fx * newFracW;
        float newCy = anchorY - fy * newFracH;
        return clampState(srcW, srcH, targetAspect, new CropState(newZoom, newCx, newCy));
    }

    /** Computes the exact source pixel crop rectangle for the given state. */
    public static CropRect computeCropRect(int srcW, int srcH, float targetAspect, CropState state) {
        if (srcW <= 0 || srcH <= 0 || targetAspect <= 0f) {
            return new CropRect(0f, 0f, Math.max(0, srcW), Math.max(0, srcH));
        }
        CropState clamped = clampState(srcW, srcH, targetAspect, state);
        float[] baseDims = baseCropDimensions(srcW, srcH, targetAspect);
        float cropW = baseDims[0] / clamped.zoom;
        float cropH = baseDims[1] / clamped.zoom;

        float cx = clamped.centerXNorm * srcW;
        float cy = clamped.centerYNorm * srcH;

        float left = clamp(cx - cropW * 0.5f, 0f, Math.max(0f, srcW - cropW));
        float top = clamp(cy - cropH * 0.5f, 0f, Math.max(0f, srcH - cropH));
        float right = Math.min(srcW, left + cropW);
        float bottom = Math.min(srcH, top + cropH);
        return new CropRect(left, top, right, bottom);
    }

    /**
     * Computes optimal 4R (1205x1795 px @ 300 DPI) print-sheet layout for the given preset.
     * Evaluates both upright and 90-degree-rotated tiles and picks the orientation that yields
     * the most copies (preferring upright on ties), centered symmetrically on the sheet.
     */
    public static PrintSheetLayout compute4RLayout(Preset preset, int marginPx, int gapPx) {
        if (preset == null) throw new IllegalArgumentException("preset must not be null");
        int margin = Math.max(0, marginPx);
        int gap = Math.max(0, gapPx);
        int sheetW = SHEET_4R_WIDTH_PX;
        int sheetH = SHEET_4R_HEIGHT_PX;

        int availW = sheetW - 2 * margin;
        int availH = sheetH - 2 * margin;

        int upCols = fitCount(availW, preset.widthPx, gap);
        int upRows = fitCount(availH, preset.heightPx, gap);
        int upTotal = upCols * upRows;

        int rotCols = fitCount(availW, preset.heightPx, gap);
        int rotRows = fitCount(availH, preset.widthPx, gap);
        int rotTotal = rotCols * rotRows;

        boolean rotated = rotTotal > upTotal;
        int cols = rotated ? rotCols : upCols;
        int rows = rotated ? rotRows : upRows;
        int tileW = rotated ? preset.heightPx : preset.widthPx;
        int tileH = rotated ? preset.widthPx : preset.heightPx;

        List<TileRect> tiles = new ArrayList<>(cols * rows);
        if (cols > 0 && rows > 0) {
            int gridW = cols * tileW + (cols - 1) * gap;
            int gridH = rows * tileH + (rows - 1) * gap;
            int startX = (sheetW - gridW) / 2;
            int startY = (sheetH - gridH) / 2;
            for (int r = 0; r < rows; r++) {
                int y = startY + r * (tileH + gap);
                for (int c = 0; c < cols; c++) {
                    int x = startX + c * (tileW + gap);
                    tiles.add(new TileRect(x, y, x + tileW, y + tileH));
                }
            }
        }
        return new PrintSheetLayout(sheetW, sheetH, cols, rows, rotated, tileW, tileH, gap, tiles);
    }

    private static float[] baseCropDimensions(int srcW, int srcH, float targetAspect) {
        float srcAspect = srcW / (float) srcH;
        if (srcAspect >= targetAspect) {
            float h = srcH;
            float w = Math.min(srcW, h * targetAspect);
            return new float[]{w, h};
        } else {
            float w = srcW;
            float h = Math.min(srcH, w / targetAspect);
            return new float[]{w, h};
        }
    }

    private static int fitCount(int available, int tile, int gap) {
        if (available < tile || tile <= 0) return 0;
        return (available + gap) / (tile + gap);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
