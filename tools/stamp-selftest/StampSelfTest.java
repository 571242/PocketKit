import cn.xianhua.pocketkit.stamp.PdfSecurityCore;
import cn.xianhua.pocketkit.stamp.StampCutout;
import cn.xianhua.pocketkit.stamp.StampPdfMath;

/** Standalone JVM self-test for StampCutout and StampPdfMath. */
public final class StampSelfTest {
    private static int checks;

    private static void ok(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    private static int argb(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static int alpha(int p) { return (p >>> 24) & 0xFF; }

    private static float[] mapPoint(float[] m, float u, float v) {
        return new float[]{m[0] * u + m[2] * v + m[4], m[1] * u + m[3] * v + m[5]};
    }

    private static float[] toDisplay(float ux, float uy, float bl, float bb, float bw, float bh, int rot) {
        float lx = ux - bl, ly = uy - bb;
        switch (rot) {
            case 90: return new float[]{ly / bh, lx / bw};
            case 180: return new float[]{1f - lx / bw, ly / bh};
            case 270: return new float[]{1f - ly / bh, 1f - lx / bw};
            default: return new float[]{lx / bw, 1f - ly / bh};
        }
    }

    private static void assertNear(float actual, float expected, float eps, String msg) {
        ok(Math.abs(actual - expected) <= eps, msg + " actual=" + actual + " expected=" + expected);
    }

    public static void main(String[] args) {
        testRedSealSeparatesFromBlackAndPaper();
        testDarkInkRemovesUnevenShadow();
        testColorInkPicksBlueIgnoresRed();
        testChromaBgEdgeOnlyKeepsInnerWhite();
        testLightInkOnDarkBg();
        testAutoTrimAndOverrideAndTint();
        testPdfMathAllRotationsAndCropOffset();
        testPdfSecurityCoreBasics();
        System.out.println("PASS StampSelfTest: " + checks + " checks");
    }

    private static void testPdfSecurityCoreBasics() {
        java.util.List<Integer> pages = PdfSecurityCore.parsePageRanges("1,3-4", 5);
        ok(pages.size() == 3 && pages.get(0) == 0 && pages.get(1) == 2 && pages.get(2) == 3, "page ranges");
        PdfSecurityCore.EncryptOptions enc = PdfSecurityCore.validateEncryptOptions("abc", "", true, false, false, 256);
        ok("abc".equals(enc.ownerPassword) && enc.keyLengthBits == 256, "encrypt defaults");
        PdfSecurityCore.StampMeta meta = new PdfSecurityCore.StampMeta(1, 1000L, java.util.Collections.singletonList("公章"), "测试水印", 1, 1, "deadbeef");
        PdfSecurityCore.StampMeta decoded = PdfSecurityCore.StampMeta.fromAsciiJson(meta.toAsciiJson());
        ok(decoded != null && "测试水印".equals(decoded.watermarkText) && decoded.stampLabels.size() == 1, "meta roundtrip");
    }

    private static void testRedSealSeparatesFromBlackAndPaper() {
        int w = 80, h = 80;
        int[] src = new int[w * h];
        for (int i = 0; i < src.length; i++) src[i] = argb(255, 245, 243, 238); // warm white paper
        // Black signature block
        for (int y = 20; y < 55; y++) for (int x = 10; x < 35; x++) src[y * w + x] = argb(255, 28, 28, 30);
        // Red seal block
        for (int y = 20; y < 60; y++) for (int x = 40; x < 70; x++) src[y * w + x] = argb(255, 210, 35, 32);

        StampCutout.Options opt = new StampCutout.Options();
        opt.mode = StampCutout.MODE_RED_SEAL;
        opt.threshold = 48;
        opt.feather = 25;
        int[] out = StampCutout.extract(src, w, h, opt, null);

        ok(alpha(out[5 * w + 5]) == 0, "paper should be transparent");
        ok(alpha(out[35 * w + 20]) == 0, "black ink should be removed in red seal mode");
        ok(alpha(out[40 * w + 55]) > 220, "red seal center should stay opaque");
    }

    private static void testDarkInkRemovesUnevenShadow() {
        int w = 100, h = 100;
        int[] src = new int[w * h];
        // Paper gradient simulating harsh lamp shadow (245 on left down to 110 on right).
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = 245 - (int) (135f * x / (w - 1));
                src[y * w + x] = argb(255, v, v, v);
            }
        }
        // Dark ink strokes in both bright and shadowed halves.
        for (int y = 30; y < 65; y++) for (int x = 18; x < 28; x++) src[y * w + x] = argb(255, 45, 45, 45);
        for (int y = 30; y < 65; y++) for (int x = 75; x < 85; x++) src[y * w + x] = argb(255, 35, 35, 35);

        StampCutout.Options opt = new StampCutout.Options();
        opt.mode = StampCutout.MODE_DARK_INK;
        opt.threshold = 50;
        opt.feather = 20;
        int[] out = StampCutout.extract(src, w, h, opt, null);

        ok(alpha(out[10 * w + 10]) == 0, "bright paper should be transparent");
        ok(alpha(out[10 * w + 92]) == 0, "shadowed paper should also be transparent");
        ok(alpha(out[45 * w + 23]) > 200, "stroke on bright side should stay opaque");
        ok(alpha(out[45 * w + 80]) > 200, "stroke on shadowed side should stay opaque");
    }

    private static void testColorInkPicksBlueIgnoresRed() {
        int w = 60, h = 60;
        int[] src = new int[w * h];
        for (int i = 0; i < src.length; i++) src[i] = argb(255, 252, 252, 252);
        for (int y = 15; y < 40; y++) for (int x = 10; x < 30; x++) src[y * w + x] = argb(255, 28, 78, 216);
        for (int y = 15; y < 40; y++) for (int x = 35; x < 50; x++) src[y * w + x] = argb(255, 200, 30, 30);

        StampCutout.Options opt = new StampCutout.Options();
        opt.mode = StampCutout.MODE_COLOR_INK;
        opt.hasTargetColor = true;
        opt.targetColor = 0x1D4ED8;
        opt.threshold = 45;
        int[] out = StampCutout.extract(src, w, h, opt, null);

        ok(alpha(out[25 * w + 20]) > 200, "blue ink should stay");
        ok(alpha(out[25 * w + 42]) == 0, "red block should be dropped");
        ok(alpha(out[5 * w + 5]) == 0, "white background should be dropped");
    }

    private static void testChromaBgEdgeOnlyKeepsInnerWhite() {
        int w = 80, h = 80;
        int[] src = new int[w * h];
        for (int i = 0; i < src.length; i++) src[i] = argb(255, 255, 255, 255);
        // Solid blue ring enclosing a white interior.
        for (int y = 15; y < 65; y++) {
            for (int x = 15; x < 65; x++) {
                boolean border = y < 25 || y >= 55 || x < 25 || x >= 55;
                if (border) src[y * w + x] = argb(255, 30, 90, 200);
            }
        }
        StampCutout.Options opt = new StampCutout.Options();
        opt.mode = StampCutout.MODE_CHROMA_BG;
        opt.edgeConnectedOnly = true;
        opt.threshold = 30;
        int[] out = StampCutout.extract(src, w, h, opt, null);

        ok(alpha(out[2 * w + 2]) == 0, "outer white border must be removed");
        ok(alpha(out[20 * w + 40]) > 220, "ring itself must stay");
        ok(alpha(out[40 * w + 40]) > 220, "inner enclosed white must be preserved when edgeConnectedOnly=true");

        opt.edgeConnectedOnly = false;
        int[] global = StampCutout.extract(src, w, h, opt, null);
        ok(alpha(global[40 * w + 40]) == 0, "inner white should be removed when edgeConnectedOnly=false");
    }

    private static void testLightInkOnDarkBg() {
        int w = 60, h = 60;
        int[] src = new int[w * h];
        for (int i = 0; i < src.length; i++) src[i] = argb(255, 20, 25, 35);
        for (int y = 20; y < 40; y++) for (int x = 15; x < 45; x++) src[y * w + x] = argb(255, 240, 245, 250);

        StampCutout.Options opt = new StampCutout.Options();
        opt.mode = StampCutout.MODE_LIGHT_INK;
        opt.threshold = 45;
        int[] out = StampCutout.extract(src, w, h, opt, null);

        ok(alpha(out[5 * w + 5]) == 0, "dark bg must be transparent");
        ok(alpha(out[30 * w + 30]) > 220, "white signature stroke must stay");
    }

    private static void testAutoTrimAndOverrideAndTint() {
        int w = 100, h = 100;
        int[] src = new int[w * h];
        for (int i = 0; i < src.length; i++) src[i] = argb(255, 255, 255, 255);
        for (int y = 40; y < 60; y++) for (int x = 40; x < 60; x++) src[y * w + x] = argb(255, 20, 20, 20);
        byte[] override = new byte[w * h];
        // Force erase top half of the ink square.
        for (int y = 40; y < 50; y++) for (int x = 40; x < 60; x++) override[y * w + x] = -1;

        StampCutout.Options opt = new StampCutout.Options();
        opt.mode = StampCutout.MODE_DARK_INK;
        opt.tint = StampCutout.TINT_RED;
        int[] out = StampCutout.extract(src, w, h, opt, override);

        ok(alpha(out[45 * w + 50]) == 0, "erase override must force transparent");
        ok((out[55 * w + 50] & 0x00FFFFFF) == 0xC62828, "tint red must apply #C62828");

        StampCutout.Bounds b = StampCutout.alphaBounds(out, w, h, 8, 0.0f);
        ok(b.left == 40 && b.right == 60 && b.top == 50 && b.bottom == 60, "auto trim bounds mismatch");
        int[] cropped = StampCutout.crop(out, w, h, b);
        ok(cropped.length == 200, "cropped buffer length mismatch");
    }

    private static void testPdfMathAllRotationsAndCropOffset() {
        int[] rotations = {0, 90, 180, 270};
        float bl = 18f, bb = 36f, bw = 595f, bh = 842f;
        float cxN = 0.72f, cyN = 0.80f, wN = 0.20f, hN = 0.10f;
        for (int rot : rotations) {
            StampPdfMath.PdfPlacement p = StampPdfMath.toPdfUserSpace(bl, bb, bw, bh, rot, cxN, cyN, wN, hN, 0f);
            float[] m = StampPdfMath.unitImageMatrix(p);

            float[] center = toDisplay(mapPoint(m, 0.5f, 0.5f)[0], mapPoint(m, 0.5f, 0.5f)[1], bl, bb, bw, bh, rot);
            assertNear(center[0], cxN, 0.002f, "rot " + rot + " centerX");
            assertNear(center[1], cyN, 0.002f, "rot " + rot + " centerY");

            // Image top-left (0, 1) must land at display (cx - w/2, cy - h/2).
            float[] tlUser = mapPoint(m, 0f, 1f);
            float[] tlDisp = toDisplay(tlUser[0], tlUser[1], bl, bb, bw, bh, rot);
            assertNear(tlDisp[0], cxN - wN * 0.5f, 0.002f, "rot " + rot + " topLeftX");
            assertNear(tlDisp[1], cyN - hN * 0.5f, 0.002f, "rot " + rot + " topLeftY");

            // Image bottom-right (1, 0) must land at display (cx + w/2, cy + h/2).
            float[] brUser = mapPoint(m, 1f, 0f);
            float[] brDisp = toDisplay(brUser[0], brUser[1], bl, bb, bw, bh, rot);
            assertNear(brDisp[0], cxN + wN * 0.5f, 0.002f, "rot " + rot + " bottomRightX");
            assertNear(brDisp[1], cyN + hN * 0.5f, 0.002f, "rot " + rot + " bottomRightY");
        }
    }
}
