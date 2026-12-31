package cn.xianhua.pocketkit.stamp;

import java.util.Arrays;
import org.junit.Test;

/**
 * Standalone JVM self-check and micro-benchmark for {@link StampBrushKernel}.
 *
 * <p>Verifies exact bit-for-bit parity against the naive per-pixel {@code dx * dx + dy * dy <= r^2}
 * loop across erase mode, restore mode, edge clipping, out-of-bounds stamps, and null-buffer
 * fallback, then benchmarks a 1400x1400 drag with {@code r = 154} across 11 steps.
 */
public final class StampBrushKernelTest {
    @Test
    public void verifyStampBrushKernel() {
        main(new String[0]);
    }

    public static void main(String[] args) {
        testEraseAndRestoreParity();
        testEdgeClippingParity();
        testOutOfBoundsStamps();
        testMixedInAndOutOfBoundsStamps();
        testNullPreviewBuffersStillUpdateMask();
        testEdgeRadiiParity();
        runBenchmark1400();
        System.out.println("StampBrushKernelTest PASS: parity, edge cases, and transfer-count gates");
    }

    private static void testEraseAndRestoreParity() {
        int w = 96;
        int h = 80;
        int[] xs = {24, 30, 36, 42, 48};
        int[] ys = {20, 25, 30, 35, 40};

        // Erase mode
        verifyDragParity("erase multi-step", w, h, xs, ys, 13, (byte) -1, 2);
        // Single-tap erase
        verifyDragParity("erase single-tap", w, h, new int[]{48}, new int[]{40}, 17, (byte) -1, 2);
        // Restore mode
        verifyDragParity("restore multi-step", w, h, xs, ys, 13, (byte) 1, 3);
        // Single-tap restore
        verifyDragParity("restore single-tap", w, h, new int[]{48}, new int[]{40}, 17, (byte) 1, 3);
    }

    private static void testEdgeClippingParity() {
        int w = 64;
        int h = 50;
        int[] xs = {0, w - 1, -5, w + 4, 32, 32};
        int[] ys = {0, h - 1, 10, h - 3, -6, h + 5};
        verifyDragParity("edge clipping erase", w, h, xs, ys, 12, (byte) -1, 2);
        verifyDragParity("edge clipping restore", w, h, xs, ys, 12, (byte) 1, 3);
    }

    private static void testOutOfBoundsStamps() {
        int w = 64;
        int h = 64;
        int[] xs = {-30, w + 25, 32, 32};
        int[] ys = {-30, h + 25, -20, h + 20};
        int radius = 10;

        int[] dirtyRect = new int[4];
        boolean hasDirty = StampBrushKernel.computeDirtyRect(xs, ys, xs.length, radius, w, h, dirtyRect);
        require(!hasDirty, "out-of-bounds stamps must produce an empty dirty rect");

        verifyDragParity("out-of-bounds erase", w, h, xs, ys, radius, (byte) -1, 0);
        verifyDragParity("out-of-bounds restore", w, h, xs, ys, radius, (byte) 1, 0);
    }

    private static void testMixedInAndOutOfBoundsStamps() {
        int w = 80;
        int h = 60;
        int[] xs = {-50, 10, 120};
        int[] ys = {-50, 15, 120};
        int radius = 8;

        int[] dirtyRect = new int[4];
        boolean hasDirty = StampBrushKernel.computeDirtyRect(xs, ys, xs.length, radius, w, h, dirtyRect);
        require(hasDirty, "mixed stamps must have non-empty dirty rect");
        require(dirtyRect[0] == 2 && dirtyRect[1] == 7 && dirtyRect[2] == 18 && dirtyRect[3] == 23,
                "dirty rect must only cover in-bounds stamp: got " + Arrays.toString(dirtyRect));

        verifyDragParity("mixed stamps erase", w, h, xs, ys, radius, (byte) -1, 2);
        verifyDragParity("mixed stamps restore", w, h, xs, ys, radius, (byte) 1, 3);
    }

    private static void testNullPreviewBuffersStillUpdateMask() {
        int w = 40;
        int h = 40;
        int[] xs = {20};
        int[] ys = {20};
        int radius = 9;

        byte[] naiveMask = new byte[w * h];
        SimulatedBitmap naiveOrig = makePatternBitmap(w, h, 0xFF102030);
        SimulatedBitmap naiveRes = makePatternBitmap(w, h, 0xFF405060);
        applyNaive(naiveMask, naiveRes, naiveOrig, xs, ys, radius, (byte) 1);

        byte[] kernelMask = new byte[w * h];
        int[] dirtyRect = new int[4];
        require(StampBrushKernel.computeDirtyRect(xs, ys, 1, radius, w, h, dirtyRect), "expected dirty rect");
        int dirtyW = dirtyRect[2] - dirtyRect[0] + 1;
        int dirtyH = dirtyRect[3] - dirtyRect[1] + 1;
        StampBrushKernel.applyStamps(
                kernelMask, w, h, null, null,
                dirtyRect[0], dirtyRect[1], dirtyW, dirtyH,
                xs, ys, 1, radius, (byte) 1);
        require(Arrays.equals(naiveMask, kernelMask), "null preview buffer must still update overrideMask exactly");

        byte[] kernelMaskNoOrig = new byte[w * h];
        int[] dummyRes = new int[dirtyW * dirtyH];
        Arrays.fill(dummyRes, 0xFFABCDEF);
        StampBrushKernel.applyStamps(
                kernelMaskNoOrig, w, h, dummyRes, null,
                dirtyRect[0], dirtyRect[1], dirtyW, dirtyH,
                xs, ys, 1, radius, (byte) 1);
        require(Arrays.equals(naiveMask, kernelMaskNoOrig), "null original buffer in restore mode must still update overrideMask");
        for (int p : dummyRes) {
            require(p == 0xFFABCDEF, "null original buffer in restore mode must not corrupt dirtyResult");
        }
    }

    private static void testEdgeRadiiParity() {
        int w = 40;
        int h = 40;
        verifyDragParity("radius=0 erase", w, h, new int[]{10, 0, w - 1}, new int[]{10, 0, h - 1}, 0, (byte) -1, 2);
        verifyDragParity("radius=1 restore", w, h, new int[]{15, 16}, new int[]{15, 16}, 1, (byte) 1, 3);
        verifyDragParity("radius=4 erase", w, h, new int[]{20}, new int[]{20}, 4, (byte) -1, 2);
        verifyDragParity("radius=154 restore", 360, 360, new int[]{180, 195}, new int[]{180, 190}, 154, (byte) 1, 3);
    }

    private static void verifyDragParity(
            String label,
            int w,
            int h,
            int[] xs,
            int[] ys,
            int radius,
            byte value,
            int expectedTransferCalls) {
        SimulatedBitmap orig = makePatternBitmap(w, h, 0xFF112233);
        SimulatedBitmap naiveRes = makePatternBitmap(w, h, 0xFFAA5511);
        SimulatedBitmap batchedRes = makePatternBitmap(w, h, 0xFFAA5511);
        byte[] naiveMask = new byte[w * h];
        byte[] batchedMask = new byte[w * h];

        applyNaive(naiveMask, naiveRes, orig, xs, ys, radius, value);

        orig.resetCounters();
        batchedRes.resetCounters();
        ScratchBuffers scratch = new ScratchBuffers();
        applyBatched(batchedMask, batchedRes, orig, xs, ys, xs.length, radius, value, scratch);

        int transferCalls = batchedRes.bulkCalls + orig.bulkCalls;
        require(transferCalls == expectedTransferCalls,
                label + ": expected " + expectedTransferCalls + " bitmap transfer calls, got " + transferCalls);
        require(Arrays.equals(naiveMask, batchedMask), label + ": overrideMask mismatch");
        require(Arrays.equals(naiveRes.pixels, batchedRes.pixels), label + ": result pixel mismatch");
    }

    private static void runBenchmark1400() {
        final int w = 1400;
        final int h = 1400;
        final int radius = 154;
        final int steps = 11;
        int[] xs = new int[steps];
        int[] ys = new int[steps];
        for (int i = 0; i < steps; i++) {
            xs[i] = 350 + i * 24;
            ys[i] = 400 + i * 18;
        }

        SimulatedBitmap orig = makePatternBitmap(w, h, 0xFF204060);
        SimulatedBitmap naiveRes = makePatternBitmap(w, h, 0xFFD0C0B0);
        SimulatedBitmap batchedRes = makePatternBitmap(w, h, 0xFFD0C0B0);
        byte[] naiveMask = new byte[w * h];
        byte[] batchedMask = new byte[w * h];
        ScratchBuffers scratch = new ScratchBuffers();

        // Warmup + parity check at 1400x1400 r=154
        applyNaive(naiveMask, naiveRes, orig, xs, ys, radius, (byte) -1);
        orig.resetCounters();
        batchedRes.resetCounters();
        applyBatched(batchedMask, batchedRes, orig, xs, ys, steps, radius, (byte) -1, scratch);
        require(batchedRes.bulkCalls + orig.bulkCalls == 2,
                "1400x1400 erase drag must use exactly 2 bitmap transfer calls");
        require(Arrays.equals(naiveMask, batchedMask), "1400x1400 erase mask parity mismatch");
        require(Arrays.equals(naiveRes.pixels, batchedRes.pixels), "1400x1400 erase pixel parity mismatch");

        applyNaive(naiveMask, naiveRes, orig, xs, ys, radius, (byte) 1);
        orig.resetCounters();
        batchedRes.resetCounters();
        applyBatched(batchedMask, batchedRes, orig, xs, ys, steps, radius, (byte) 1, scratch);
        require(batchedRes.bulkCalls + orig.bulkCalls == 3,
                "1400x1400 restore drag must use exactly 3 bitmap transfer calls");
        require(Arrays.equals(naiveMask, batchedMask), "1400x1400 restore mask parity mismatch");
        require(Arrays.equals(naiveRes.pixels, batchedRes.pixels), "1400x1400 restore pixel parity mismatch");

        // Additional JVM warmup
        for (int i = 0; i < 4; i++) {
            applyNaive(naiveMask, naiveRes, orig, xs, ys, radius, (byte) -1);
            applyBatched(batchedMask, batchedRes, orig, xs, ys, steps, radius, (byte) -1, scratch);
            applyNaive(naiveMask, naiveRes, orig, xs, ys, radius, (byte) 1);
            applyBatched(batchedMask, batchedRes, orig, xs, ys, steps, radius, (byte) 1, scratch);
        }

        final int iters = 15;
        long naiveEraseNs = 0L;
        long batchedEraseNs = 0L;
        long naiveRestoreNs = 0L;
        long batchedRestoreNs = 0L;
        int naiveEraseCalls = 0;
        int naiveRestoreCalls = 0;
        int batchedEraseCalls = 0;
        int batchedRestoreCalls = 0;

        for (int i = 0; i < iters; i++) {
            orig.resetCounters();
            naiveRes.resetCounters();
            long t0 = System.nanoTime();
            applyNaive(naiveMask, naiveRes, orig, xs, ys, radius, (byte) -1);
            naiveEraseNs += System.nanoTime() - t0;
            naiveEraseCalls = naiveRes.pixelCalls + orig.pixelCalls;

            orig.resetCounters();
            batchedRes.resetCounters();
            t0 = System.nanoTime();
            applyBatched(batchedMask, batchedRes, orig, xs, ys, steps, radius, (byte) -1, scratch);
            batchedEraseNs += System.nanoTime() - t0;
            batchedEraseCalls = batchedRes.bulkCalls + orig.bulkCalls;

            orig.resetCounters();
            naiveRes.resetCounters();
            t0 = System.nanoTime();
            applyNaive(naiveMask, naiveRes, orig, xs, ys, radius, (byte) 1);
            naiveRestoreNs += System.nanoTime() - t0;
            naiveRestoreCalls = naiveRes.pixelCalls + orig.pixelCalls;

            orig.resetCounters();
            batchedRes.resetCounters();
            t0 = System.nanoTime();
            applyBatched(batchedMask, batchedRes, orig, xs, ys, steps, radius, (byte) 1, scratch);
            batchedRestoreNs += System.nanoTime() - t0;
            batchedRestoreCalls = batchedRes.bulkCalls + orig.bulkCalls;
        }

        require(batchedEraseCalls == 2, "erase transfer calls must stay at 2");
        require(batchedRestoreCalls == 3, "restore transfer calls must stay at 3");

        System.out.printf(
                "Benchmark (1400x1400, r=%d, %d steps, avg over %d runs):%n"
                        + "  Erase:   baseline=%.3f ms (%d per-pixel calls) -> batched=%.3f ms (%d bulk calls)%n"
                        + "  Restore: baseline=%.3f ms (%d per-pixel calls) -> batched=%.3f ms (%d bulk calls)%n",
                radius, steps, iters,
                naiveEraseNs / 1e6 / iters, naiveEraseCalls,
                batchedEraseNs / 1e6 / iters, batchedEraseCalls,
                naiveRestoreNs / 1e6 / iters, naiveRestoreCalls,
                batchedRestoreNs / 1e6 / iters, batchedRestoreCalls);
    }

    private static void applyNaive(
            byte[] overrideMask,
            SimulatedBitmap result,
            SimulatedBitmap original,
            int[] xs,
            int[] ys,
            int radius,
            byte value) {
        int srcW = result.width;
        int srcH = result.height;
        int r2 = radius * radius;
        for (int i = 0; i < xs.length; i++) {
            int cx = xs[i];
            int cy = ys[i];
            int y0 = Math.max(0, cy - radius);
            int y1 = Math.min(srcH - 1, cy + radius);
            int x0 = Math.max(0, cx - radius);
            int x1 = Math.min(srcW - 1, cx + radius);
            for (int y = y0; y <= y1; y++) {
                int dy = y - cy;
                int row = y * srcW;
                for (int x = x0; x <= x1; x++) {
                    int dx = x - cx;
                    if (dx * dx + dy * dy <= r2) {
                        overrideMask[row + x] = value;
                        result.setPixel(x, y, value < 0 ? 0 : original.getPixel(x, y));
                    }
                }
            }
        }
    }

    private static void applyBatched(
            byte[] overrideMask,
            SimulatedBitmap result,
            SimulatedBitmap original,
            int[] xs,
            int[] ys,
            int count,
            int radius,
            byte value,
            ScratchBuffers scratch) {
        int srcW = result.width;
        int srcH = result.height;
        if (!StampBrushKernel.computeDirtyRect(xs, ys, count, radius, srcW, srcH, scratch.dirtyRect)) {
            return;
        }
        int dirtyX0 = scratch.dirtyRect[0];
        int dirtyY0 = scratch.dirtyRect[1];
        int dirtyW = scratch.dirtyRect[2] - dirtyX0 + 1;
        int dirtyH = scratch.dirtyRect[3] - dirtyY0 + 1;
        int pixelCount = dirtyW * dirtyH;

        if (scratch.dirtyResultBuf == null || scratch.dirtyResultBuf.length < pixelCount) {
            scratch.dirtyResultBuf = new int[pixelCount];
        }
        result.getPixels(scratch.dirtyResultBuf, 0, dirtyW, dirtyX0, dirtyY0, dirtyW, dirtyH);
        int[] origBuf = null;
        if (value >= 0) {
            if (scratch.dirtyOrigBuf == null || scratch.dirtyOrigBuf.length < pixelCount) {
                scratch.dirtyOrigBuf = new int[pixelCount];
            }
            original.getPixels(scratch.dirtyOrigBuf, 0, dirtyW, dirtyX0, dirtyY0, dirtyW, dirtyH);
            origBuf = scratch.dirtyOrigBuf;
        }
        StampBrushKernel.applyStamps(
                overrideMask, srcW, srcH,
                scratch.dirtyResultBuf, origBuf,
                dirtyX0, dirtyY0, dirtyW, dirtyH,
                xs, ys, count, radius, value);
        result.setPixels(scratch.dirtyResultBuf, 0, dirtyW, dirtyX0, dirtyY0, dirtyW, dirtyH);
    }

    private static SimulatedBitmap makePatternBitmap(int w, int h, int seed) {
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                px[row + x] = 0xFF000000 | ((seed + x * 31 + y * 997) & 0x00FFFFFF);
            }
        }
        return new SimulatedBitmap(w, h, px);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class ScratchBuffers {
        final int[] dirtyRect = new int[4];
        int[] dirtyResultBuf;
        int[] dirtyOrigBuf;
    }

    private static final class SimulatedBitmap {
        final int width;
        final int height;
        final int[] pixels;
        int pixelCalls;
        int bulkCalls;

        SimulatedBitmap(int width, int height, int[] pixels) {
            this.width = width;
            this.height = height;
            this.pixels = pixels;
        }

        void resetCounters() {
            pixelCalls = 0;
            bulkCalls = 0;
        }

        int getPixel(int x, int y) {
            pixelCalls++;
            return pixels[y * width + x];
        }

        void setPixel(int x, int y, int color) {
            pixelCalls++;
            pixels[y * width + x] = color;
        }

        void getPixels(int[] dst, int offset, int stride, int x, int y, int w, int h) {
            bulkCalls++;
            for (int row = 0; row < h; row++) {
                System.arraycopy(pixels, (y + row) * width + x, dst, offset + row * stride, w);
            }
        }

        void setPixels(int[] src, int offset, int stride, int x, int y, int w, int h) {
            bulkCalls++;
            for (int row = 0; row < h; row++) {
                System.arraycopy(src, offset + row * stride, pixels, (y + row) * width + x, w);
            }
        }
    }
}
