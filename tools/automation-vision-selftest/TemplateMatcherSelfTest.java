import android.graphics.Bitmap;
import android.graphics.Rect;
import cn.xianhua.pocketkit.core.automation.Match;
import cn.xianhua.pocketkit.core.automation.TemplateMatcher;

public final class TemplateMatcherSelfTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static Bitmap screen(int w, int h) {
        Bitmap b = new Bitmap(w, h);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = (x * 3 + y * 5) & 255;
                b.setPixel(x, y, 0xff000000 | (v << 16) | (v << 8) | v);
            }
        }
        return b;
    }

    private static Bitmap solid(int w, int h, int gray) {
        Bitmap b = new Bitmap(w, h);
        int c = 0xff000000 | (gray << 16) | (gray << 8) | gray;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                b.setPixel(x, y, c);
            }
        }
        return b;
    }

    private static Bitmap template() {
        Bitmap b = new Bitmap(19, 13);
        for (int y = 0; y < 13; y++) {
            for (int x = 0; x < 19; x++) {
                int v = (x * 17 + y * 29 + x * y * 3) & 255;
                b.setPixel(x, y, 0xff000000 | (v << 16) | (v << 8) | v);
            }
        }
        return b;
    }

    private static void put(Bitmap s, Bitmap t, int ox, int oy, int add) {
        for (int y = 0; y < t.getHeight(); y++) {
            for (int x = 0; x < t.getWidth(); x++) {
                int v = Math.min(255, (t.getPixel(x, y) & 255) + add);
                s.setPixel(ox + x, oy + y, 0xff000000 | (v << 16) | (v << 8) | v);
            }
        }
    }

    private static int toGray(int color) {
        int r = (color >>> 16) & 255;
        int g = (color >>> 8) & 255;
        int b = color & 255;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    private static double referenceScore(Bitmap screen, Bitmap template, int left, int top) {
        int tw = template.getWidth(), th = template.getHeight();
        double sourceMean = 0d, templateMean = 0d;
        long count = 0;
        for (int y = 0; y < th; y++) {
            for (int x = 0; x < tw; x++) {
                sourceMean += toGray(screen.getPixel(left + x, top + y));
                templateMean += toGray(template.getPixel(x, y));
                count++;
            }
        }
        sourceMean /= count;
        templateMean /= count;
        double covariance = 0d, sourceVar = 0d, templateVar = 0d, absolute = 0d;
        for (int y = 0; y < th; y++) {
            for (int x = 0; x < tw; x++) {
                double a = toGray(screen.getPixel(left + x, top + y));
                double b = toGray(template.getPixel(x, y));
                covariance += (a - sourceMean) * (b - templateMean);
                sourceVar += (a - sourceMean) * (a - sourceMean);
                templateVar += (b - templateMean) * (b - templateMean);
                absolute += Math.abs(a - b);
            }
        }
        if (sourceVar < 1e-9 || templateVar < 1e-9) {
            return Math.max(0d, Math.min(1d, 1d - absolute / (count * 255d)));
        }
        return Math.max(0d, Math.min(1d, covariance / Math.sqrt(sourceVar * templateVar)));
    }

    public static void main(String[] args) {
        Bitmap s = screen(240, 160), t = template();
        put(s, t, 137, 91, 18);
        Match found = TemplateMatcher.find(s, t, new Rect(100, 60, 210, 140), .92, 3000);
        check(found.found, "brightness match");
        check(found.left == 137 && found.top == 91 && found.right == 156 && found.bottom == 104,
                "ROI absolute coordinates");
        check(found.score > .99, "NCC score");

        // Exact NCC parity against unoptimized reference formula (sampleStride == 1)
        double expectedSmall = referenceScore(s, t, 137, 91);
        check(Math.abs(found.score - expectedSmall) <= 1e-12,
                "small template NCC parity: got=" + found.score + " expected=" + expectedSmall);

        // Partial-match NCC parity with non-1.0 score and larger template (sampleStride == 4)
        Bitmap noisyScreen = screen(180, 140);
        Bitmap medTemplate = new Bitmap(32, 28);
        for (int y = 0; y < 28; y++) {
            for (int x = 0; x < 32; x++) {
                int r = (x * 11 + y * 19) & 255;
                int g = (x * 7 + y * 23 + 31) & 255;
                int b = (x * 13 + y * 5 + 73) & 255;
                medTemplate.setPixel(x, y, 0xff000000 | (r << 16) | (g << 8) | b);
                int noise = ((x + y) % 5 == 0) ? 25 : 0;
                int sr = Math.min(255, r + noise);
                int sg = Math.min(255, g + (noise / 2));
                int sb = Math.max(0, b - noise);
                noisyScreen.setPixel(53 + x, 41 + y, 0xff000000 | (sr << 16) | (sg << 8) | sb);
            }
        }
        Match medMatch = TemplateMatcher.find(noisyScreen, medTemplate, new Rect(30, 20, 130, 110), .50, 3000);
        double expectedMed = referenceScore(noisyScreen, medTemplate, 53, 41);
        check(medMatch.found && medMatch.left == 53 && medMatch.top == 41, "medium template ROI match");
        check(medMatch.score < 0.9999 && Math.abs(medMatch.score - expectedMed) <= 1e-12,
                "medium template NCC parity: got=" + medMatch.score + " expected=" + expectedMed);

        // Partially out-of-bounds ROI clipping preserves absolute coordinates
        Match clipped = TemplateMatcher.find(s, t, new Rect(120, 80, 500, 500), .92, 3000);
        check(clipped.found && clipped.left == 137 && clipped.top == 91, "clipped ROI coordinates");

        Match miss = TemplateMatcher.find(s, template(), new Rect(0, 0, 50, 50), .95, 3000);
        check(!miss.found, "not found");

        Match edge = TemplateMatcher.find(s, t, new Rect(137, 91, 156, 104), .9, 3000);
        check(edge.found && edge.left == 137 && edge.top == 91, "ROI edge");

        // Flat-template fallback (templateVar < 1e-9)
        Bitmap flatSrc = solid(80, 60, 100);
        Bitmap flatTpl = solid(16, 12, 120);
        double expectedFlatTpl = referenceScore(flatSrc, flatTpl, 20, 15);
        Match flatTplMatch = TemplateMatcher.find(flatSrc, flatTpl, new Rect(20, 15, 36, 27), 0.5, 3000);
        check(flatTplMatch.found && flatTplMatch.left == 20 && flatTplMatch.top == 15, "flat template match");
        check(Math.abs(flatTplMatch.score - expectedFlatTpl) <= 1e-12,
                "flat template fallback parity: got=" + flatTplMatch.score + " expected=" + expectedFlatTpl);

        // Flat-source fallback (sourceVar < 1e-9 with textured template)
        double expectedFlatSrc = referenceScore(flatSrc, t, 10, 10);
        Match flatSrcMatch = TemplateMatcher.find(flatSrc, t, new Rect(10, 10, 29, 23), 0.1, 3000);
        check(flatSrcMatch.found && flatSrcMatch.left == 10 && flatSrcMatch.top == 10, "flat source match");
        check(Math.abs(flatSrcMatch.score - expectedFlatSrc) <= 1e-12,
                "flat source fallback parity: got=" + flatSrcMatch.score + " expected=" + expectedFlatSrc);

        // Validation errors
        try {
            TemplateMatcher.find(s, t, null, 1.1, 100);
            throw new AssertionError("threshold accepted");
        } catch (IllegalArgumentException expected) {
            checks++;
        }
        try {
            TemplateMatcher.find(s, t, new Rect(300, 300, 350, 350), .9, 100);
            throw new AssertionError("out-of-bounds ROI accepted");
        } catch (IllegalArgumentException expected) {
            checks++;
        }

        // Benchmark: 1080x2400 full-screen vs small-ROI
        Bitmap full = screen(1080, 2400);
        Bitmap large = new Bitmap(64, 48);
        for (int y = 0; y < 48; y++) {
            for (int x = 0; x < 64; x++) {
                int v = (x * 31 + y * 17 + x * y) & 255;
                large.setPixel(x, y, 0xff000000 | (v << 16) | (v << 8) | v);
                full.setPixel(701 + x, 1103 + y, 0xff000000 | (v << 16) | (v << 8) | v);
            }
        }

        // Timeout handling (1ms budget on full-screen search)
        try {
            TemplateMatcher.find(full, large, null, .98, 1);
            throw new AssertionError("timeout not enforced");
        } catch (IllegalStateException expected) {
            checks++;
        }

        // Interruption handling
        Thread.currentThread().interrupt();
        try {
            TemplateMatcher.find(s, t, new Rect(100, 60, 210, 140), .92, 3000);
            throw new AssertionError("interruption not enforced");
        } catch (IllegalStateException expected) {
            checks++;
        } finally {
            Thread.interrupted();
        }

        // Small-ROI accuracy + benchmark (200x160 ROI inside 1080x2400 screen, 50 iterations)
        Rect smallRoi = new Rect(640, 1050, 840, 1210);
        Match smallRoiMatch = TemplateMatcher.find(full, large, smallRoi, .98, 30000);
        check(smallRoiMatch.found && smallRoiMatch.left == 701 && smallRoiMatch.top == 1103
                && smallRoiMatch.right == 765 && smallRoiMatch.bottom == 1151, "small-ROI 1080x2400 accuracy");
        long roiStart = System.nanoTime();
        for (int i = 0; i < 50; i++) {
            Match m = TemplateMatcher.find(full, large, smallRoi, .98, 30000);
            if (!m.found || m.left != 701 || m.top != 1103) throw new AssertionError("small-ROI loop mismatch");
        }
        long smallRoiTotalMs = (System.nanoTime() - roiStart) / 1_000_000L;

        long started = System.nanoTime();
        Match perf = TemplateMatcher.find(full, large, null, .98, 30000);
        long elapsed = (System.nanoTime() - started) / 1_000_000L;
        check(perf.found && perf.left == 701 && perf.top == 1103, "full-screen定位");

        System.out.println("TemplateMatcherSelfTest PASS checks=" + checks
                + " fullScreen1080x2400_ms=" + elapsed
                + " smallRoi200x160_50x_ms=" + smallRoiTotalMs
                + " score=" + perf.score + "; no device/MLKit claim");
    }
}
