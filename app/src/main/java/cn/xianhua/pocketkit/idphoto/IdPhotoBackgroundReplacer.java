package cn.xianhua.pocketkit.idphoto;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Pure Java 17 offline solid-background replacement using border-connected flood-fill
 * with soft edge feathering, following PocketKit's offline pixel processing strategy.
 * Zero Android dependencies so it can be verified on host JVM via JUnit 4.
 */
public final class IdPhotoBackgroundReplacer {
    public static final int BG_ORIGINAL = 0;
    public static final int BG_WHITE = 1;
    public static final int BG_BLUE = 2;
    public static final int BG_RED = 3;

    public static final int COLOR_WHITE = 0xFFFFFFFF;
    public static final int COLOR_BLUE = 0xFF438EDB;
    public static final int COLOR_RED = 0xFFD92B2B;

    private IdPhotoBackgroundReplacer() { }

    public static int backgroundArgb(int bgMode) {
        switch (bgMode) {
            case BG_WHITE: return COLOR_WHITE;
            case BG_BLUE: return COLOR_BLUE;
            case BG_RED: return COLOR_RED;
            default: return 0;
        }
    }

    /**
     * Estimates the dominant portrait background color by sampling the top, left, and right
     * borders (skipping the bottom border where shoulders and collar sit).
     */
    public static int estimatePortraitBackgroundRgb(int[] src, int width, int height) {
        if (src == null || width <= 0 || height <= 0 || src.length < width * height) {
            return 0xFFFFFF;
        }
        int step = Math.max(1, (width + height) / 60);
        int maxSamples = (width / step + 2) + (height / step + 2) * 2;
        int[] rs = new int[maxSamples];
        int[] gs = new int[maxSamples];
        int[] bs = new int[maxSamples];
        int count = 0;

        // Top border
        for (int x = 0; x < width && count < maxSamples; x += step) {
            int p = src[x];
            rs[count] = (p >> 16) & 0xFF;
            gs[count] = (p >> 8) & 0xFF;
            bs[count] = p & 0xFF;
            count++;
        }
        // Upper 75% of left and right borders (avoids lower shoulder region)
        int sideLimit = Math.max(1, (height * 3) / 4);
        for (int y = step; y < sideLimit && count + 1 < maxSamples; y += step) {
            int left = src[y * width];
            rs[count] = (left >> 16) & 0xFF;
            gs[count] = (left >> 8) & 0xFF;
            bs[count] = left & 0xFF;
            count++;
            if (width > 1) {
                int right = src[y * width + width - 1];
                rs[count] = (right >> 16) & 0xFF;
                gs[count] = (right >> 8) & 0xFF;
                bs[count] = right & 0xFF;
                count++;
            }
        }
        if (count == 0) return 0xFFFFFF;
        Arrays.sort(rs, 0, count);
        Arrays.sort(gs, 0, count);
        Arrays.sort(bs, 0, count);
        int mid = count / 2;
        return (rs[mid] << 16) | (gs[mid] << 8) | bs[mid];
    }

    /**
     * Replaces border-connected background pixels with {@code replacementArgb} using
     * tolerance in [0..100]. Inner regions (e.g. eyes, teeth, shirt interior) are preserved
     * because flood-fill only traverses pixels connected to the image borders.
     */
    public static int[] replaceBackground(int[] src, int width, int height,
                                          int replacementArgb, int tolerance) {
        if (src == null || width <= 0 || height <= 0 || src.length < width * height) {
            throw new IllegalArgumentException("Invalid source pixel buffer");
        }
        int n = width * height;
        int[] out = new int[n];
        if ((replacementArgb >>> 24) == 0) {
            System.arraycopy(src, 0, out, 0, n);
            return out;
        }

        int sampledBg = estimatePortraitBackgroundRgb(src, width, height);
        int br = (sampledBg >> 16) & 0xFF;
        int bg = (sampledBg >> 8) & 0xFF;
        int bb = sampledBg & 0xFF;

        int tolClamped = clamp(tolerance, 0, 100);
        float tol = 12f + tolClamped * 1.45f;
        float featherBand = Math.max(8f, 10f + tolClamped * 0.25f);
        float inner = Math.max(0f, tol - featherBand * 0.35f);
        float outer = tol + featherBand * 0.65f;

        boolean[] visited = new boolean[n];
        ArrayDeque<Integer> queue = new ArrayDeque<>();

        // Seed from top border and left/right borders
        for (int x = 0; x < width; x++) {
            trySeed(src, visited, queue, x, br, bg, bb, tol);
        }
        for (int y = 1; y < height; y++) {
            trySeed(src, visited, queue, y * width, br, bg, bb, tol);
            if (width > 1) {
                trySeed(src, visited, queue, y * width + width - 1, br, bg, bb, tol);
            }
        }

        while (!queue.isEmpty()) {
            int idx = queue.removeFirst();
            int x = idx % width;
            int y = idx / width;
            if (x > 0) trySeed(src, visited, queue, idx - 1, br, bg, bb, tol);
            if (x + 1 < width) trySeed(src, visited, queue, idx + 1, br, bg, bb, tol);
            if (y > 0) trySeed(src, visited, queue, idx - width, br, bg, bb, tol);
            if (y + 1 < height) trySeed(src, visited, queue, idx + width, br, bg, bb, tol);
        }

        int rr = (replacementArgb >> 16) & 0xFF;
        int rg = (replacementArgb >> 8) & 0xFF;
        int rb = replacementArgb & 0xFF;
        int opaqueReplacement = 0xFF000000 | (rr << 16) | (rg << 8) | rb;

        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int i = row + x;
                if (visited[i]) {
                    out[i] = opaqueReplacement;
                    continue;
                }
                int p = src[i];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                boolean touchesBg = (x > 0 && visited[i - 1])
                        || (x + 1 < width && visited[i + 1])
                        || (y > 0 && visited[i - width])
                        || (y + 1 < height && visited[i + width]);
                if (touchesBg) {
                    float dist = weightedColorDistance(r, g, b, br, bg, bb);
                    float fgAlpha = smoothStep(inner, outer, dist);
                    int nr = Math.round(r * fgAlpha + rr * (1f - fgAlpha));
                    int ng = Math.round(g * fgAlpha + rg * (1f - fgAlpha));
                    int nb = Math.round(b * fgAlpha + rb * (1f - fgAlpha));
                    out[i] = 0xFF000000 | (clamp(nr, 0, 255) << 16) | (clamp(ng, 0, 255) << 8) | clamp(nb, 0, 255);
                } else {
                    out[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
        return out;
    }

    private static void trySeed(int[] src, boolean[] visited, ArrayDeque<Integer> queue,
                                int idx, int br, int bg, int bb, float tol) {
        if (visited[idx]) return;
        int p = src[idx];
        int sa = (p >>> 24) & 0xFF;
        if (sa < 16 || weightedColorDistance((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF, br, bg, bb) <= tol) {
            visited[idx] = true;
            queue.addLast(idx);
        }
    }

    /** Redmean weighted RGB distance — closer to human color perception than Euclidean RGB. */
    static float weightedColorDistance(int r1, int g1, int b1, int r2, int g2, int b2) {
        int rMean = (r1 + r2) >> 1;
        int dr = r1 - r2;
        int dg = g1 - g2;
        int db = b1 - b2;
        int wR = 2 + (rMean >> 8);
        int wG = 4;
        int wB = 2 + ((255 - rMean) >> 8);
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
