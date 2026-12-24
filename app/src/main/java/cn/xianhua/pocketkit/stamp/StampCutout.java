package cn.xianhua.pocketkit.stamp;

import java.util.ArrayDeque;

/**
 * Pure Java pixel algorithms for extracting transparent signatures, seals, and foreground cutouts.
 * Zero Android dependencies so every mode can be verified offline in a plain JVM self-test.
 */
public final class StampCutout {
    /** Extract red / crimson / vermilion seals even when overlapping dark ink or shadows. */
    public static final int MODE_RED_SEAL = 0;
    /** Extract dark handwriting / stamps on uneven paper using local adaptive background estimation. */
    public static final int MODE_DARK_INK = 1;
    /** Extract pixels close to a chosen color (default blue ink/seal, or user-picked foreground). */
    public static final int MODE_COLOR_INK = 2;
    /** Remove a solid background color (auto-sampled corners or user-picked), optionally flood-filled. */
    public static final int MODE_CHROMA_BG = 3;
    /** Extract light / white signatures or logos on a dark background. */
    public static final int MODE_LIGHT_INK = 4;

    public static final int TINT_ORIGINAL = 0;
    public static final int TINT_BLACK = 1;
    public static final int TINT_BLUE = 2;
    public static final int TINT_RED = 3;

    public static final class Options {
        /** One of {@code MODE_*}. */
        public int mode = MODE_RED_SEAL;
        /** Sensitivity threshold in [0..100]; higher captures more faintly colored/dark strokes. */
        public int threshold = 48;
        /** Soft edge feather width in [0..100]. */
        public int feather = 30;
        /** Target ink/foreground color (0xRRGGBB) for {@link #MODE_COLOR_INK} or background for {@link #MODE_CHROMA_BG}. */
        public int targetColor = 0x1E4FA8;
        /** Whether {@link #targetColor} was explicitly picked by the user. */
        public boolean hasTargetColor;
        /** Only remove background connected to image borders when {@link #MODE_CHROMA_BG} is active. */
        public boolean edgeConnectedOnly = true;
        /** Remove tiny isolated specks (alpha noise) after extraction. */
        public boolean denoise = true;
        /** Recolor mode: one of {@code TINT_*}. */
        public int tint = TINT_ORIGINAL;
    }

    public static final class Bounds {
        public final int left, top, right, bottom;
        public Bounds(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
        public int width() { return Math.max(0, right - left); }
        public int height() { return Math.max(0, bottom - top); }
        public boolean isEmpty() { return width() <= 0 || height() <= 0; }
    }

    private StampCutout() { }

    /**
     * Produces a new ARGB pixel array with transparent background.
     *
     * @param src      input ARGB pixels, length {@code width * height}
     * @param width    image width
     * @param height   image height
     * @param options  extraction parameters
     * @param override optional user paint mask: {@code 0}=auto, {@code 1}=force keep, {@code -1}=force erase
     */
    public static int[] extract(int[] src, int width, int height, Options options, byte[] override) {
        if (src == null || width <= 0 || height <= 0 || src.length < width * height) {
            throw new IllegalArgumentException("Invalid source pixel buffer");
        }
        Options opt = options == null ? new Options() : options;
        int n = width * height;
        int[] out = new int[n];
        int sens = clamp(opt.threshold, 0, 100);
        int soft = clamp(opt.feather, 0, 100);

        switch (opt.mode) {
            case MODE_RED_SEAL:
                extractRedSeal(src, out, n, sens, soft, opt.tint);
                break;
            case MODE_DARK_INK:
                extractDarkInk(src, out, width, height, sens, soft, opt.tint);
                break;
            case MODE_COLOR_INK:
                extractColorInk(src, out, n, sens, soft, opt.hasTargetColor ? opt.targetColor : 0x1D4ED8, opt.tint);
                break;
            case MODE_CHROMA_BG: {
                int bg = opt.hasTargetColor ? opt.targetColor : estimateBorderColor(src, width, height);
                extractChromaBg(src, out, width, height, bg, sens, soft, opt.edgeConnectedOnly, opt.tint);
                break;
            }
            case MODE_LIGHT_INK:
                extractLightInk(src, out, width, height, sens, soft, opt.tint);
                break;
            default:
                extractRedSeal(src, out, n, sens, soft, opt.tint);
                break;
        }

        if (opt.denoise) {
            removeTinySpecks(out, width, height);
        }
        if (override != null && override.length >= n) {
            applyOverride(src, out, n, override, opt.tint);
        }
        return out;
    }

    /** Estimates the dominant background color by taking the median of border pixels. */
    public static int estimateBorderColor(int[] src, int width, int height) {
        int step = Math.max(1, (width + height) / 60);
        int maxSamples = ((width / step) + 2) * 2 + ((height / step) + 2) * 2;
        int[] rs = new int[maxSamples];
        int[] gs = new int[maxSamples];
        int[] bs = new int[maxSamples];
        int count = 0;
        for (int x = 0; x < width && count + 1 < maxSamples; x += step) {
            int top = src[x];
            rs[count] = (top >> 16) & 0xFF; gs[count] = (top >> 8) & 0xFF; bs[count] = top & 0xFF; count++;
            if (height > 1) {
                int bot = src[(height - 1) * width + x];
                rs[count] = (bot >> 16) & 0xFF; gs[count] = (bot >> 8) & 0xFF; bs[count] = bot & 0xFF; count++;
            }
        }
        for (int y = step; y < height - 1 && count + 1 < maxSamples; y += step) {
            int left = src[y * width];
            rs[count] = (left >> 16) & 0xFF; gs[count] = (left >> 8) & 0xFF; bs[count] = left & 0xFF; count++;
            if (width > 1) {
                int right = src[y * width + width - 1];
                rs[count] = (right >> 16) & 0xFF; gs[count] = (right >> 8) & 0xFF; bs[count] = right & 0xFF; count++;
            }
        }
        if (count == 0) return 0xFFFFFF;
        java.util.Arrays.sort(rs, 0, count);
        java.util.Arrays.sort(gs, 0, count);
        java.util.Arrays.sort(bs, 0, count);
        int mid = count / 2;
        return (rs[mid] << 16) | (gs[mid] << 8) | bs[mid];
    }

    /** Finds tight bounding box of non-transparent pixels with optional proportional margin. */
    public static Bounds alphaBounds(int[] pixels, int width, int height, int alphaMin, float marginFraction) {
        int minX = width, minY = height, maxX = -1, maxY = -1;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int a = (pixels[row + x] >>> 24) & 0xFF;
                if (a > alphaMin) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < minX || maxY < minY) return new Bounds(0, 0, 0, 0);
        int bw = maxX - minX + 1;
        int bh = maxY - minY + 1;
        int pad = Math.round(Math.max(bw, bh) * Math.max(0f, marginFraction));
        return new Bounds(
                Math.max(0, minX - pad),
                Math.max(0, minY - pad),
                Math.min(width, maxX + 1 + pad),
                Math.min(height, maxY + 1 + pad)
        );
    }

    public static int[] crop(int[] pixels, int width, int height, Bounds bounds) {
        if (bounds.isEmpty()) return new int[0];
        int cw = bounds.width();
        int ch = bounds.height();
        int[] out = new int[cw * ch];
        for (int y = 0; y < ch; y++) {
            System.arraycopy(pixels, (bounds.top + y) * width + bounds.left, out, y * cw, cw);
        }
        return out;
    }

    private static void extractRedSeal(int[] src, int[] out, int n, int sens, int soft, int tint) {
        // Higher sensitivity lowers the minimum redness needed to keep a pixel.
        float low = 10f + (100 - sens) * 0.72f;   // 82 down to 10
        float band = Math.max(6f, 8f + soft * 0.65f);
        float high = low + band;
        for (int i = 0; i < n; i++) {
            int p = src[i];
            int sa = (p >>> 24) & 0xFF;
            if (sa == 0) { out[i] = 0; continue; }
            int r = (p >> 16) & 0xFF;
            int g = (p >> 8) & 0xFF;
            int b = p & 0xFF;
            // Pure red dominance ignores gray/black strokes and white paper alike.
            int otherMax = Math.max(g, b);
            float redness = r - otherMax;
            // Mild bonus for crimson/magenta seals whose blue slightly trails green.
            if (r > g && r > b && g < b) {
                redness = r - (g * 0.8f + b * 0.2f);
            }
            // Reject dark-warm noise where red itself is nearly black.
            if (r < 42 || redness <= low) { out[i] = 0; continue; }
            // Suppress yellow/orange paper stains (high green close to red).
            float ratio = g / (float) Math.max(1, r);
            if (ratio > 0.82f && redness < 45f) { out[i] = 0; continue; }

            float t = smoothStep(low, high, redness);
            int a = Math.round(sa * t);
            if (a <= 2) { out[i] = 0; continue; }
            out[i] = composeColor(r, g, b, a, tint, true, t);
        }
    }

    private static void extractDarkInk(int[] src, int[] out, int width, int height, int sens, int soft, int tint) {
        int n = width * height;
        int[] lum = new int[n];
        for (int i = 0; i < n; i++) {
            int p = src[i];
            lum[i] = (((p >> 16) & 0xFF) * 77 + ((p >> 8) & 0xFF) * 150 + (p & 0xFF) * 29) >> 8;
        }
        int radius = clamp(Math.min(width, height) / 14, 10, 42);
        long[] integral = buildIntegral(lum, width, height);
        // Higher sensitivity detects fainter ink closer to local paper brightness.
        float low = 8f + (100 - sens) * 0.52f;   // 60 down to 8
        float band = Math.max(6f, 10f + soft * 0.70f);
        float high = low + band;
        for (int y = 0; y < height; y++) {
            int y0 = Math.max(0, y - radius);
            int y1 = Math.min(height - 1, y + radius);
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int i = row + x;
                int p = src[i];
                int sa = (p >>> 24) & 0xFF;
                if (sa == 0) { out[i] = 0; continue; }
                int x0 = Math.max(0, x - radius);
                int x1 = Math.min(width - 1, x + radius);
                float localBg = boxMean(integral, width, x0, y0, x1, y1);
                float diff = localBg - lum[i];
                // Also accept clearly dark ink even on wide solid-dark fills where localBg is low.
                if (lum[i] < 65 && diff < low) diff = Math.max(diff, 95f - lum[i]);
                if (diff <= low) { out[i] = 0; continue; }
                float t = smoothStep(low, high, diff);
                int a = Math.round(sa * t);
                if (a <= 2) { out[i] = 0; continue; }
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                out[i] = composeColor(r, g, b, a, tint, false, t);
            }
        }
    }

    private static void extractLightInk(int[] src, int[] out, int width, int height, int sens, int soft, int tint) {
        int n = width * height;
        int[] lum = new int[n];
        for (int i = 0; i < n; i++) {
            int p = src[i];
            lum[i] = (((p >> 16) & 0xFF) * 77 + ((p >> 8) & 0xFF) * 150 + (p & 0xFF) * 29) >> 8;
        }
        int radius = clamp(Math.min(width, height) / 14, 10, 42);
        long[] integral = buildIntegral(lum, width, height);
        float low = 8f + (100 - sens) * 0.52f;
        float band = Math.max(6f, 10f + soft * 0.70f);
        float high = low + band;
        for (int y = 0; y < height; y++) {
            int y0 = Math.max(0, y - radius);
            int y1 = Math.min(height - 1, y + radius);
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int i = row + x;
                int p = src[i];
                int sa = (p >>> 24) & 0xFF;
                if (sa == 0) { out[i] = 0; continue; }
                int x0 = Math.max(0, x - radius);
                int x1 = Math.min(width - 1, x + radius);
                float localBg = boxMean(integral, width, x0, y0, x1, y1);
                float diff = lum[i] - localBg;
                if (lum[i] > 200 && diff < low) diff = Math.max(diff, lum[i] - 155f);
                if (diff <= low) { out[i] = 0; continue; }
                float t = smoothStep(low, high, diff);
                int a = Math.round(sa * t);
                if (a <= 2) { out[i] = 0; continue; }
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                out[i] = composeColor(r, g, b, a, tint, false, t);
            }
        }
    }

    private static void extractColorInk(int[] src, int[] out, int n, int sens, int soft, int targetRgb, int tint) {
        int tr = (targetRgb >> 16) & 0xFF;
        int tg = (targetRgb >> 8) & 0xFF;
        int tb = targetRgb & 0xFF;
        // Tolerance grows with sensitivity: strict (32) up to broad (185).
        float tol = 32f + sens * 1.53f;
        float band = Math.max(8f, 10f + soft * 0.90f);
        float inner = Math.max(0f, tol - band * 0.5f);
        float outer = tol + band * 0.5f;
        for (int i = 0; i < n; i++) {
            int p = src[i];
            int sa = (p >>> 24) & 0xFF;
            if (sa == 0) { out[i] = 0; continue; }
            int r = (p >> 16) & 0xFF;
            int g = (p >> 8) & 0xFF;
            int b = p & 0xFF;
            float dist = weightedColorDistance(r, g, b, tr, tg, tb);
            if (dist >= outer) { out[i] = 0; continue; }
            float t = 1f - smoothStep(inner, outer, dist);
            int a = Math.round(sa * t);
            if (a <= 2) { out[i] = 0; continue; }
            out[i] = composeColor(r, g, b, a, tint, false, t);
        }
    }

    private static void extractChromaBg(int[] src, int[] out, int width, int height, int bgRgb,
                                        int sens, int soft, boolean edgeOnly, int tint) {
        int n = width * height;
        int br = (bgRgb >> 16) & 0xFF;
        int bg = (bgRgb >> 8) & 0xFF;
        int bb = bgRgb & 0xFF;
        float tol = 14f + sens * 1.65f;
        float band = Math.max(6f, 8f + soft * 0.75f);
        float inner = Math.max(0f, tol - band * 0.35f);
        float outer = tol + band * 0.65f;

        if (!edgeOnly) {
            for (int i = 0; i < n; i++) {
                int p = src[i];
                int sa = (p >>> 24) & 0xFF;
                if (sa == 0) { out[i] = 0; continue; }
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                float dist = weightedColorDistance(r, g, b, br, bg, bb);
                if (dist <= inner) { out[i] = 0; continue; }
                float t = smoothStep(inner, outer, dist);
                int a = Math.round(sa * t);
                if (a <= 2) { out[i] = 0; continue; }
                out[i] = composeColor(r, g, b, a, tint, false, t);
            }
            return;
        }

        // Flood-fill only background regions connected to the image border so inner highlights stay intact.
        boolean[] bgVisited = new boolean[n];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int x = 0; x < width; x++) {
            trySeed(src, bgVisited, queue, x, br, bg, bb, tol);
            if (height > 1) trySeed(src, bgVisited, queue, (height - 1) * width + x, br, bg, bb, tol);
        }
        for (int y = 1; y < height - 1; y++) {
            trySeed(src, bgVisited, queue, y * width, br, bg, bb, tol);
            if (width > 1) trySeed(src, bgVisited, queue, y * width + width - 1, br, bg, bb, tol);
        }
        while (!queue.isEmpty()) {
            int idx = queue.removeFirst();
            int x = idx % width;
            int y = idx / width;
            if (x > 0) trySeed(src, bgVisited, queue, idx - 1, br, bg, bb, tol);
            if (x + 1 < width) trySeed(src, bgVisited, queue, idx + 1, br, bg, bb, tol);
            if (y > 0) trySeed(src, bgVisited, queue, idx - width, br, bg, bb, tol);
            if (y + 1 < height) trySeed(src, bgVisited, queue, idx + width, br, bg, bb, tol);
        }

        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int i = row + x;
                int p = src[i];
                int sa = (p >>> 24) & 0xFF;
                if (sa == 0 || bgVisited[i]) { out[i] = 0; continue; }
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                boolean touchesBg = (x > 0 && bgVisited[i - 1])
                        || (x + 1 < width && bgVisited[i + 1])
                        || (y > 0 && bgVisited[i - width])
                        || (y + 1 < height && bgVisited[i + width]);
                if (touchesBg && band > 0f) {
                    float dist = weightedColorDistance(r, g, b, br, bg, bb);
                    float t = smoothStep(inner, outer, dist);
                    int a = Math.round(sa * Math.max(0.15f, t));
                    out[i] = composeColor(r, g, b, a, tint, false, t);
                } else {
                    out[i] = composeColor(r, g, b, sa, tint, false, 1f);
                }
            }
        }
    }

    private static void trySeed(int[] src, boolean[] visited, ArrayDeque<Integer> queue,
                                int idx, int br, int bg, int bb, float tol) {
        if (visited[idx]) return;
        int p = src[idx];
        int sa = (p >>> 24) & 0xFF;
        if (sa == 0 || weightedColorDistance((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF, br, bg, bb) <= tol) {
            visited[idx] = true;
            queue.addLast(idx);
        }
    }

    private static void removeTinySpecks(int[] out, int width, int height) {
        int n = width * height;
        if (n < 16) return;
        byte[] state = new byte[n];
        int[] stack = new int[Math.min(n, 4096)];
        int minArea = clamp(n / 12000, 2, 18);
        for (int i = 0; i < n; i++) {
            if (state[i] != 0 || ((out[i] >>> 24) & 0xFF) <= 18) continue;
            // Flood component up to minArea + 1; if larger, mark kept immediately without huge allocations.
            int[] collected = new int[minArea + 1];
            int count = 0;
            int sp = 0;
            state[i] = 1;
            stack[sp++] = i;
            boolean big = false;
            while (sp > 0) {
                int idx = stack[--sp];
                if (count <= minArea) collected[count++] = idx;
                if (count > minArea) { big = true; break; }
                int x = idx % width;
                int y = idx / width;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = y + dy;
                    if (ny < 0 || ny >= height) continue;
                    int nr = ny * width;
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = x + dx;
                        if (nx < 0 || nx >= width) continue;
                        int ni = nr + nx;
                        if (state[ni] != 0 || ((out[ni] >>> 24) & 0xFF) <= 18) continue;
                        state[ni] = 1;
                        if (sp == stack.length) { big = true; break; }
                        stack[sp++] = ni;
                    }
                    if (big) break;
                }
                if (big) break;
            }
            if (!big && count <= minArea) {
                for (int k = 0; k < count; k++) out[collected[k]] = 0;
            }
        }
    }

    private static void applyOverride(int[] src, int[] out, int n, byte[] override, int tint) {
        for (int i = 0; i < n; i++) {
            byte m = override[i];
            if (m < 0) {
                out[i] = 0;
            } else if (m > 0) {
                int p = src[i];
                int sa = (p >>> 24) & 0xFF;
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                out[i] = composeColor(r, g, b, sa == 0 ? 255 : sa, tint, false, 1f);
            }
        }
    }

    private static int composeColor(int r, int g, int b, int a, int tint, boolean boostRed, float strength) {
        if (tint == TINT_BLACK) return (a << 24) | 0x111827;
        if (tint == TINT_BLUE) return (a << 24) | 0x1D4ED8;
        if (tint == TINT_RED) return (a << 24) | 0xC62828;
        if (boostRed) {
            // Pull desaturated pinkish paper halo cleanly toward pure seal ink.
            int nr = clamp(Math.round(r * 1.05f), 0, 255);
            int ng = clamp(Math.round(g * (1f - 0.35f * (1f - strength))), 0, 255);
            int nb = clamp(Math.round(b * (1f - 0.35f * (1f - strength))), 0, 255);
            return (a << 24) | (nr << 16) | (ng << 8) | nb;
        }
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static long[] buildIntegral(int[] lum, int width, int height) {
        int stride = width + 1;
        long[] integral = new long[stride * (height + 1)];
        for (int y = 0; y < height; y++) {
            long rowSum = 0;
            int srcRow = y * width;
            int dstRow = (y + 1) * stride;
            int prevRow = y * stride;
            for (int x = 0; x < width; x++) {
                rowSum += lum[srcRow + x];
                integral[dstRow + x + 1] = integral[prevRow + x + 1] + rowSum;
            }
        }
        return integral;
    }

    private static float boxMean(long[] integral, int width, int x0, int y0, int x1, int y1) {
        int stride = width + 1;
        long sum = integral[(y1 + 1) * stride + (x1 + 1)]
                - integral[y0 * stride + (x1 + 1)]
                - integral[(y1 + 1) * stride + x0]
                + integral[y0 * stride + x0];
        int area = (x1 - x0 + 1) * (y1 - y0 + 1);
        return sum / (float) Math.max(1, area);
    }

    /** Redmean weighted RGB distance — more faithful to human perception than raw Euclidean. */
    private static float weightedColorDistance(int r1, int g1, int b1, int r2, int g2, int b2) {
        int rMean = (r1 + r2) >> 1;
        int dr = r1 - r2;
        int dg = g1 - g2;
        int db = b1 - b2;
        int wR = 2 + (rMean >> 8);
        int wG = 4;
        int wB = 2 + ((255 - rMean) >> 8);
        // Normalized to roughly [0..441] so threshold scales feel intuitive.
        return (float) Math.sqrt((wR * dr * dr + wG * dg * dg + wB * db * db) * 0.33333334f);
    }

    private static float smoothStep(float edge0, float edge1, float x) {
        if (edge1 <= edge0) return x >= edge1 ? 1f : 0f;
        float t = (x - edge0) / (edge1 - edge0);
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        return t * t * (3f - 2f * t);
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
