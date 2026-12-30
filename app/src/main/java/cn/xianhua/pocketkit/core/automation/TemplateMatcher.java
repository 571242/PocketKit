package cn.xianhua.pocketkit.core.automation;

import android.graphics.Bitmap;
import android.graphics.Rect;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Brightness-tolerant normalized cross-correlation matcher; no native/OpenCV dependency. */
public final class TemplateMatcher {
    private static final int MAX_CANDIDATES = 8;

    private TemplateMatcher() { }

    public static Match find(Bitmap screen, Bitmap template, Rect region,
                             double threshold, long timeoutMs) {
        if (screen == null || template == null || screen.isRecycled() || template.isRecycled()) {
            throw new IllegalArgumentException("截图和模板必须是有效 Bitmap。");
        }
        if (Double.isNaN(threshold) || threshold < 0d || threshold > 1d) {
            throw new IllegalArgumentException("匹配阈值必须在 0 到 1 之间。");
        }
        if (timeoutMs <= 0) throw new IllegalArgumentException("匹配超时必须大于 0 毫秒。");
        Rect area = region == null ? new Rect(0, 0, screen.getWidth(), screen.getHeight()) : new Rect(region);
        if (!area.intersect(0, 0, screen.getWidth(), screen.getHeight()) || area.isEmpty()) {
            throw new IllegalArgumentException("ROI 不在截图范围内。");
        }
        int tw = template.getWidth(), th = template.getHeight();
        if (tw <= 0 || th <= 0 || tw > area.width() || th > area.height()) return Match.notFound();

        int areaWidth = area.width(), areaHeight = area.height();
        int[] areaPixels = new int[areaWidth * areaHeight];
        int[] templatePixels = new int[tw * th];
        screen.getPixels(areaPixels, 0, areaWidth, area.left, area.top, areaWidth, areaHeight);
        template.getPixels(templatePixels, 0, tw, 0, 0, tw, th);
        toGrayInPlace(areaPixels);
        toGrayInPlace(templatePixels);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        int scanStride = Math.max(1, Math.min(4, Math.max(2, Math.max(tw, th) / 64)));
        int sampleStride = Math.max(tw, th) < 24 ? 1 : 4;
        TemplateStats coarseStats = TemplateStats.of(templatePixels, tw, th, sampleStride);
        TemplateStats fineStats = sampleStride == 1 ? coarseStats : TemplateStats.of(templatePixels, tw, th, 1);
        int maxX = areaWidth - tw, maxY = areaHeight - th;
        List<Candidate> candidates = new ArrayList<>(MAX_CANDIDATES);
        int checks = 0;
        for (int y = 0; y <= maxY; y += scanStride) {
            for (int x = 0; x <= maxX; x += scanStride) {
                if ((checks++ & 1023) == 0) checkBudget(deadline);
                addCandidate(candidates, new Candidate(x, y,
                        score(areaPixels, areaWidth, templatePixels, tw, th, x, y, coarseStats)));
            }
        }
        int edgeX = maxX, edgeY = maxY;
        checkBudget(deadline);
        addCandidate(candidates, new Candidate(edgeX, edgeY,
                score(areaPixels, areaWidth, templatePixels, tw, th, edgeX, edgeY, coarseStats)));

        Candidate best = null;
        for (Candidate coarse : candidates) {
            int fromX = Math.max(0, coarse.x - scanStride + 1);
            int toX = Math.min(maxX, coarse.x + scanStride - 1);
            int fromY = Math.max(0, coarse.y - scanStride + 1);
            int toY = Math.min(maxY, coarse.y + scanStride - 1);
            for (int y = fromY; y <= toY; y++) {
                for (int x = fromX; x <= toX; x++) {
                    if ((checks++ & 1023) == 0) checkBudget(deadline);
                    double score = score(areaPixels, areaWidth, templatePixels, tw, th, x, y, fineStats);
                    if (best == null || score > best.score) best = new Candidate(x, y, score);
                }
            }
        }
        if (best == null || best.score < threshold) return new Match(false, 0, 0, 0, 0, "", best == null ? 0d : best.score);
        int left = area.left + best.x;
        int top = area.top + best.y;
        return new Match(true, left, top, left + tw, top + th, "", best.score);
    }

    public static Match find(Bitmap screen, Bitmap template, double threshold, long timeoutMs) {
        return find(screen, template, null, threshold, timeoutMs);
    }

    public static Match match(Bitmap screen, Bitmap template, Rect region,
                              double threshold, long timeoutMs) {
        return find(screen, template, region, threshold, timeoutMs);
    }

    private static void toGrayInPlace(int[] pixels) {
        for (int i = 0; i < pixels.length; i++) {
            int color = pixels[i];
            pixels[i] = (ColorRed(color) * 299 + ColorGreen(color) * 587 + ColorBlue(color) * 114) / 1000;
        }
    }

    private static double score(int[] source, int sourceWidth, int[] template, int tw, int th,
                               int left, int top, TemplateStats stats) {
        int step = stats.step;
        if (stats.templateVar < 1e-9) {
            return flatScore(source, sourceWidth, template, tw, th, left, top, step, stats.count);
        }
        double sourceMean = 0d;
        for (int y = 0; y < th; y += step) {
            int sourceRow = (top + y) * sourceWidth + left;
            for (int x = 0; x < tw; x += step) {
                sourceMean += source[sourceRow + x];
            }
        }
        sourceMean /= stats.count;
        double covariance = 0d, sourceVar = 0d;
        double[] centered = stats.centered;
        int idx = 0;
        for (int y = 0; y < th; y += step) {
            int sourceRow = (top + y) * sourceWidth + left;
            for (int x = 0; x < tw; x += step) {
                double diff = source[sourceRow + x] - sourceMean;
                covariance += diff * centered[idx++];
                sourceVar += diff * diff;
            }
        }
        if (sourceVar < 1e-9) {
            return flatScore(source, sourceWidth, template, tw, th, left, top, step, stats.count);
        }
        return clamp01(covariance / Math.sqrt(sourceVar * stats.templateVar));
    }

    private static double flatScore(int[] source, int sourceWidth, int[] template, int tw, int th,
                                    int left, int top, int step, int count) {
        double absolute = 0d;
        for (int y = 0; y < th; y += step) {
            int sourceRow = (top + y) * sourceWidth + left;
            int templateRow = y * tw;
            for (int x = 0; x < tw; x += step) {
                absolute += Math.abs(source[sourceRow + x] - template[templateRow + x]);
            }
        }
        return clamp01(1d - absolute / (count * 255d));
    }

    private static void checkBudget(long deadline) {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("图片匹配已取消。");
        if (System.nanoTime() > deadline) throw new IllegalStateException("图片匹配超时。");
    }

    private static void addCandidate(List<Candidate> list, Candidate candidate) {
        int at = 0;
        while (at < list.size() && list.get(at).score >= candidate.score) at++;
        if (at < MAX_CANDIDATES) list.add(at, candidate);
        if (list.size() > MAX_CANDIDATES) list.remove(list.size() - 1);
    }

    private static double clamp01(double value) { return Math.max(0d, Math.min(1d, value)); }
    private static int ColorRed(int color) { return (color >>> 16) & 255; }
    private static int ColorGreen(int color) { return (color >>> 8) & 255; }
    private static int ColorBlue(int color) { return color & 255; }

    private static final class TemplateStats {
        final int step;
        final int count;
        final double templateVar;
        final double[] centered;

        private TemplateStats(int step, int count, double templateVar, double[] centered) {
            this.step = step;
            this.count = count;
            this.templateVar = templateVar;
            this.centered = centered;
        }

        static TemplateStats of(int[] template, int tw, int th, int step) {
            int sampleW = (tw + step - 1) / step;
            int sampleH = (th + step - 1) / step;
            int count = sampleW * sampleH;
            double templateMean = 0d;
            for (int y = 0; y < th; y += step) {
                int templateRow = y * tw;
                for (int x = 0; x < tw; x += step) {
                    templateMean += template[templateRow + x];
                }
            }
            templateMean /= count;
            double[] centered = new double[count];
            double templateVar = 0d;
            int idx = 0;
            for (int y = 0; y < th; y += step) {
                int templateRow = y * tw;
                for (int x = 0; x < tw; x += step) {
                    double diff = template[templateRow + x] - templateMean;
                    centered[idx++] = diff;
                    templateVar += diff * diff;
                }
            }
            return new TemplateStats(step, count, templateVar, centered);
        }
    }

    private static final class Candidate {
        final int x, y; final double score;
        Candidate(int x, int y, double score) { this.x = x; this.y = y; this.score = score; }
    }
}
