package cn.xianhua.pocketkit.media;

import java.util.Locale;

/**
 * Pure Java 17 geometry, physical-scale A4 layout math, auto-orientation, and watermark preset
 * helpers for tool A06 (ID Card A4 Copy).
 *
 * <p>Deliberately imports zero Android runtime or PDFBox classes so every calculation is
 * deterministically verified on the host JVM via JUnit 4.
 */
public final class IdCardA4LayoutCore {

    /** ISO 216 A4 portrait dimensions in millimeters. */
    public static final double A4_WIDTH_MM = 210.0;
    public static final double A4_HEIGHT_MM = 297.0;

    /** Standard millimeter/inch/point conversion constants. */
    public static final double MM_PER_INCH = 25.4;
    public static final double POINTS_PER_INCH = 72.0;

    /** A4 portrait dimensions in PDF points (matching {@code PDRectangle.A4}). */
    public static final double A4_WIDTH_PT = mmToPoints(A4_WIDTH_MM);
    public static final double A4_HEIGHT_PT = mmToPoints(A4_HEIGHT_MM);

    /** ISO/IEC 7810 ID-1 card dimensions (Chinese national ID, bank cards, social security cards). */
    public static final double ID1_WIDTH_MM = 85.6;
    public static final double ID1_HEIGHT_MM = 53.98;

    /** Chinese driver's license / vehicle license inner page dimensions in millimeters. */
    public static final double DRIVER_LICENSE_WIDTH_MM = 88.0;
    public static final double DRIVER_LICENSE_HEIGHT_MM = 60.0;

    /** Default vertical gap between front and back faces on the A4 sheet. */
    public static final double DEFAULT_GAP_MM = 20.0;

    /** Requested print DPI before memory-cap clamping. */
    public static final int DEFAULT_EXPORT_DPI = 300;

    /** Minimum page margin on each side in millimeters when clamping custom sizes. */
    public static final double MIN_MARGIN_MM = 10.0;
    public static final double MIN_CARD_MM = 20.0;
    public static final double MIN_GAP_MM = 4.0;
    public static final double MAX_GAP_MM = 60.0;

    /** Built-in anti-misuse watermark presets (last entry disables watermark unless custom text is set). */
    public static final String[] WATERMARK_PRESETS = {
            "仅供办理业务使用，他用无效",
            "仅供银行开户使用，再次复印无效",
            "仅供租房签约使用，他用无效",
            "仅供入职办理使用，复印无效",
            "不添加水印"
    };

    private IdCardA4LayoutCore() {
    }

    /** Supported physical card size presets. */
    public enum CardPreset {
        ID1("身份证 / 银行卡 (85.6×53.98 mm)", ID1_WIDTH_MM, ID1_HEIGHT_MM),
        DRIVER_LICENSE("驾驶证 / 行驶证 (88.0×60.0 mm)", DRIVER_LICENSE_WIDTH_MM, DRIVER_LICENSE_HEIGHT_MM),
        CUSTOM("自定义尺寸 (mm)", ID1_WIDTH_MM, ID1_HEIGHT_MM);

        public final String label;
        public final double widthMm;
        public final double heightMm;

        CardPreset(String label, double widthMm, double heightMm) {
            this.label = label;
            this.widthMm = widthMm;
            this.heightMm = heightMm;
        }
    }

    /** Immutable floating-point rectangle. */
    public static final class RectD {
        public final double x;
        public final double y;
        public final double width;
        public final double height;

        public RectD(double x, double y, double width, double height) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }

        public double right() {
            return x + width;
        }

        public double bottom() {
            return y + height;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "(%.2f, %.2f, %.2f×%.2f)", x, y, width, height);
        }
    }

    /** Immutable integer pixel rectangle for Android Bitmap Canvas drawing. */
    public static final class RectI {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public RectI(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public int width() {
            return Math.max(0, right - left);
        }

        public int height() {
            return Math.max(0, bottom - top);
        }
    }

    /** Computed A4 layout containing both top-down mm boxes and bottom-up PDF point boxes. */
    public static final class PageLayout {
        public final double pageWidthMm;
        public final double pageHeightMm;
        public final double cardWidthMm;
        public final double cardHeightMm;
        public final double gapMm;
        /** Top-down millimeter coordinates (origin at top-left of A4 sheet). */
        public final RectD frontMm;
        public final RectD backMm;
        /** Bottom-up PDF point coordinates (origin at bottom-left of {@code PDRectangle.A4}). */
        public final RectD frontPt;
        public final RectD backPt;

        public PageLayout(double pageWidthMm, double pageHeightMm,
                          double cardWidthMm, double cardHeightMm, double gapMm,
                          RectD frontMm, RectD backMm, RectD frontPt, RectD backPt) {
            this.pageWidthMm = pageWidthMm;
            this.pageHeightMm = pageHeightMm;
            this.cardWidthMm = cardWidthMm;
            this.cardHeightMm = cardHeightMm;
            this.gapMm = gapMm;
            this.frontMm = frontMm;
            this.backMm = backMm;
            this.frontPt = frontPt;
            this.backPt = backPt;
        }
    }

    /** Converts millimeters to PDF points (72 pt = 1 inch = 25.4 mm). */
    public static double mmToPoints(double mm) {
        return mm * POINTS_PER_INCH / MM_PER_INCH;
    }

    /** Converts millimeters to pixels at the given DPI. */
    public static double mmToPixels(double mm, double dpi) {
        return mm * dpi / MM_PER_INCH;
    }

    /**
     * Computes A4 portrait pixel dimensions for raster export (JPEG/PNG) at {@code requestedDpi},
     * uniformly clamping the canvas so {@code width * height <= maxPixels} while preserving the
     * exact A4 aspect ratio ({@code 210:297}).
     */
    public static int[] computeCanvasSize(int requestedDpi, long maxPixels) {
        int dpi = Math.max(72, Math.min(600, requestedDpi));
        int w = Math.max(1, (int) Math.round(mmToPixels(A4_WIDTH_MM, dpi)));
        int h = Math.max(1, (int) Math.round(mmToPixels(A4_HEIGHT_MM, dpi)));
        if (maxPixels > 0 && (long) w * h > maxPixels) {
            double scale = Math.sqrt(maxPixels / (double) ((long) w * h));
            w = Math.max(1, (int) Math.floor(w * scale));
            h = Math.max(1, (int) Math.floor(h * scale));
            while ((long) w * h > maxPixels && w > 1 && h > 1) {
                h--;
            }
        }
        return new int[]{w, h};
    }

    /** Returns the effective DPI of an A4 raster canvas width. */
    public static int effectiveDpi(int canvasWidthPx) {
        if (canvasWidthPx <= 0) {
            return 0;
        }
        return (int) Math.round(canvasWidthPx * MM_PER_INCH / A4_WIDTH_MM);
    }

    /**
     * Computes a safe, horizontally and vertically centered dual-face A4 layout.
     *
     * <p>Custom dimensions are safely clamped so both faces always fit inside A4 with at least
     * {@link #MIN_MARGIN_MM} margin on every side.
     */
    public static PageLayout computeLayout(double rawCardWidthMm, double rawCardHeightMm, double rawGapMm) {
        double maxCardW = A4_WIDTH_MM - 2.0 * MIN_MARGIN_MM;
        double maxPairH = A4_HEIGHT_MM - 2.0 * MIN_MARGIN_MM;

        double cardW = clamp(sanitizePositive(rawCardWidthMm, ID1_WIDTH_MM), MIN_CARD_MM, maxCardW);
        double gap = clamp(sanitizePositive(rawGapMm, DEFAULT_GAP_MM), MIN_GAP_MM, MAX_GAP_MM);
        double maxCardH = (maxPairH - MIN_GAP_MM) / 2.0;
        double cardH = clamp(sanitizePositive(rawCardHeightMm, ID1_HEIGHT_MM), MIN_CARD_MM, maxCardH);

        // If 2 * cardH + gap exceeds available vertical space, tighten the gap first, then scale cardH.
        if (2.0 * cardH + gap > maxPairH) {
            gap = Math.max(MIN_GAP_MM, maxPairH - 2.0 * cardH);
            if (2.0 * cardH + gap > maxPairH) {
                cardH = Math.max(MIN_CARD_MM, (maxPairH - gap) / 2.0);
            }
        }

        double leftMm = (A4_WIDTH_MM - cardW) / 2.0;
        double totalBlockH = 2.0 * cardH + gap;
        double topMarginMm = (A4_HEIGHT_MM - totalBlockH) / 2.0;

        RectD frontMm = new RectD(leftMm, topMarginMm, cardW, cardH);
        RectD backMm = new RectD(leftMm, topMarginMm + cardH + gap, cardW, cardH);

        // PDF coordinate space has origin at bottom-left, so front (top of page) has the larger y.
        double xPt = mmToPoints(leftMm);
        double wPt = mmToPoints(cardW);
        double hPt = mmToPoints(cardH);
        double frontYPt = A4_HEIGHT_PT - mmToPoints(frontMm.bottom());
        double backYPt = A4_HEIGHT_PT - mmToPoints(backMm.bottom());

        RectD frontPt = new RectD(xPt, frontYPt, wPt, hPt);
        RectD backPt = new RectD(xPt, backYPt, wPt, hPt);

        return new PageLayout(A4_WIDTH_MM, A4_HEIGHT_MM, cardW, cardH, gap, frontMm, backMm, frontPt, backPt);
    }

    /** Convenience overload using a preset and default vertical gap. */
    public static PageLayout computeLayout(CardPreset preset) {
        CardPreset safe = preset == null ? CardPreset.ID1 : preset;
        return computeLayout(safe.widthMm, safe.heightMm, DEFAULT_GAP_MM);
    }

    /**
     * Parses custom card dimensions in millimeters from strings like {@code "85.6x53.98"},
     * {@code "88×60"}, or {@code "85.6, 53.98"}. Returns {@code null} when malformed or non-positive.
     */
    public static double[] parseCustomSizeMm(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String normalized = trimmed.replace('×', 'x').replace('X', 'x')
                .replace('*', 'x').replace('，', ',');
        String[] parts = normalized.split("[x,\\s]+");
        if (parts.length != 2) {
            return null;
        }
        try {
            double w = Double.parseDouble(parts[0].trim());
            double h = Double.parseDouble(parts[1].trim());
            if (!Double.isFinite(w) || !Double.isFinite(h) || w <= 0 || h <= 0) {
                return null;
            }
            return new double[]{w, h};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * Returns true when a card photo should be rotated 90 degrees so its long edge aligns with the
     * target card slot orientation (for example, rotating a portrait photo to landscape for ID-1).
     */
    public static boolean shouldRotateToLandscape(int srcWidth, int srcHeight,
                                                  double targetCardWidthMm, double targetCardHeightMm) {
        if (srcWidth <= 0 || srcHeight <= 0 || targetCardWidthMm <= 0 || targetCardHeightMm <= 0) {
            return false;
        }
        boolean targetLandscape = targetCardWidthMm >= targetCardHeightMm;
        boolean srcPortrait = srcHeight > srcWidth;
        return targetLandscape && srcPortrait;
    }

    /** Returns {@code [width, height]} after applying {@link #shouldRotateToLandscape}. */
    public static int[] orientedDimensions(int srcWidth, int srcHeight,
                                           double targetCardWidthMm, double targetCardHeightMm) {
        if (shouldRotateToLandscape(srcWidth, srcHeight, targetCardWidthMm, targetCardHeightMm)) {
            return new int[]{srcHeight, srcWidth};
        }
        return new int[]{srcWidth, srcHeight};
    }

    /**
     * Fits a source image of size {@code srcWidth × srcHeight} inside {@code slot} while
     * preserving aspect ratio and centering within {@code slot}.
     *
     * <p>When the source aspect ratio matches the slot (e.g. rectified ID-1 card), the returned
     * rectangle fills the entire physical slot. When edge detection was skipped or missed on a
     * full-frame 4:3 photo, this avoids stretching the photo while staying within physical bounds.
     */
    public static RectD fitInside(RectD slot, int srcWidth, int srcHeight) {
        if (slot == null) {
            throw new IllegalArgumentException("slot must not be null");
        }
        if (srcWidth <= 0 || srcHeight <= 0 || slot.width <= 0 || slot.height <= 0) {
            return slot;
        }
        double scale = Math.min(slot.width / srcWidth, slot.height / srcHeight);
        double drawW = srcWidth * scale;
        double drawH = srcHeight * scale;
        double drawX = slot.x + (slot.width - drawW) / 2.0;
        double drawY = slot.y + (slot.height - drawH) / 2.0;
        return new RectD(drawX, drawY, drawW, drawH);
    }

    /**
     * Maps a top-down millimeter rectangle onto an A4 pixel canvas, clamping safely to
     * {@code [0, canvasWidth] × [0, canvasHeight]}.
     */
    public static RectI computePixelPlacement(RectD boxMm, int canvasWidth, int canvasHeight) {
        if (boxMm == null || canvasWidth <= 0 || canvasHeight <= 0) {
            return new RectI(0, 0, 0, 0);
        }
        double scaleX = canvasWidth / A4_WIDTH_MM;
        double scaleY = canvasHeight / A4_HEIGHT_MM;
        int left = clampInt((int) Math.round(boxMm.x * scaleX), 0, canvasWidth);
        int top = clampInt((int) Math.round(boxMm.y * scaleY), 0, canvasHeight);
        int right = clampInt((int) Math.round(boxMm.right() * scaleX), left, canvasWidth);
        int bottom = clampInt((int) Math.round(boxMm.bottom() * scaleY), top, canvasHeight);
        return new RectI(left, top, right, bottom);
    }

    /**
     * Resolves the effective watermark text: non-empty custom text takes precedence; otherwise
     * returns the selected built-in preset (or empty string for "不添加水印").
     */
    public static String resolveWatermarkText(int presetIndex, String customText) {
        if (customText != null && !customText.trim().isEmpty()) {
            return customText.trim();
        }
        if (presetIndex < 0 || presetIndex >= WATERMARK_PRESETS.length - 1) {
            return "";
        }
        return WATERMARK_PRESETS[presetIndex];
    }

    private static double sanitizePositive(double value, double fallback) {
        return (Double.isFinite(value) && value > 0) ? value : fallback;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
