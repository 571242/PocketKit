package cn.xianhua.pocketkit.av;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure Java 17 math and geometry helpers for {@link MediaTimelineView} and audio PCM editing.
 * Zero Android runtime dependencies so every edge case can be verified on the host JVM.
 */
public final class AvTimelineMath {
    public static final long MIN_TRIM_GAP_MS = 200L;

    public enum Handle {
        NONE,
        PLAYHEAD,
        TRIM_START,
        TRIM_END,
        SPLIT_HANDLE
    }

    public static final class HitResult {
        public final Handle handle;
        public final int splitIndex;

        public HitResult(Handle handle, int splitIndex) {
            this.handle = handle;
            this.splitIndex = splitIndex;
        }
    }

    public static final class Segment {
        public final long startMs;
        public final long endMs;

        public Segment(long startMs, long endMs) {
            this.startMs = startMs;
            this.endMs = endMs;
        }

        public long durationMs() {
            return Math.max(0L, endMs - startMs);
        }
    }

    private AvTimelineMath() {
    }

    public static long clamp(long value, long min, long max) {
        if (max < min) return min;
        return Math.max(min, Math.min(max, value));
    }

    public static float timeToX(long timeMs, long durationMs, float trackLeft, float trackWidth) {
        if (durationMs <= 0L || trackWidth <= 0f) return trackLeft;
        double ratio = Math.max(0.0, Math.min(1.0, timeMs / (double) durationMs));
        return (float) (trackLeft + ratio * trackWidth);
    }

    public static long xToTime(float x, long durationMs, float trackLeft, float trackWidth) {
        if (durationMs <= 0L || trackWidth <= 0f) return 0L;
        double ratio = Math.max(0.0, Math.min(1.0, (x - trackLeft) / trackWidth));
        return Math.round(ratio * durationMs);
    }

    public static long clampTrimStart(long candidateMs, long trimEndMs, long durationMs) {
        if (durationMs <= 0L) return 0L;
        long effectiveGap = Math.min(MIN_TRIM_GAP_MS, durationMs);
        long maxStart = Math.max(0L, Math.min(trimEndMs, durationMs) - effectiveGap);
        return clamp(candidateMs, 0L, maxStart);
    }

    public static long clampTrimEnd(long candidateMs, long trimStartMs, long durationMs) {
        if (durationMs <= 0L) return 0L;
        long effectiveGap = Math.min(MIN_TRIM_GAP_MS, durationMs);
        long minEnd = Math.min(durationMs, Math.max(0L, trimStartMs) + effectiveGap);
        return clamp(candidateMs, minEnd, durationMs);
    }

    public static long clampSplitPoint(long candidateMs, long trimStartMs, long trimEndMs) {
        long span = trimEndMs - trimStartMs;
        if (span <= 2L) return trimStartMs;
        long margin = Math.min(100L, span / 4L);
        return clamp(candidateMs, trimStartMs + margin, trimEndMs - margin);
    }

    /**
     * Inserts a split point into a sorted list if it is strictly inside the trim range and
     * separated from existing split points by at least {@code minSpacingMs}.
     */
    public static List<Long> addSplitPoint(List<Long> existing, long candidateMs,
                                           long trimStartMs, long trimEndMs, long minSpacingMs) {
        List<Long> result = new ArrayList<>();
        if (existing != null) {
            for (Long p : existing) {
                if (p != null && p > trimStartMs && p < trimEndMs) {
                    result.add(p);
                }
            }
        }
        Collections.sort(result);
        long clamped = clampSplitPoint(candidateMs, trimStartMs, trimEndMs);
        if (clamped <= trimStartMs || clamped >= trimEndMs) return result;
        long spacing = Math.max(1L, minSpacingMs);
        for (long p : result) {
            if (Math.abs(p - clamped) < spacing) {
                return result;
            }
        }
        result.add(clamped);
        Collections.sort(result);
        return result;
    }

    /** Converts the active trim range and sorted split points into contiguous segments. */
    public static List<Segment> buildSegments(long trimStartMs, long trimEndMs, List<Long> splitPoints) {
        List<Segment> segments = new ArrayList<>();
        if (trimEndMs <= trimStartMs) return segments;
        List<Long> cuts = new ArrayList<>();
        if (splitPoints != null) {
            for (Long p : splitPoints) {
                if (p != null && p > trimStartMs && p < trimEndMs) {
                    cuts.add(p);
                }
            }
        }
        Collections.sort(cuts);
        long cursor = trimStartMs;
        for (long cut : cuts) {
            if (cut > cursor) {
                segments.add(new Segment(cursor, cut));
                cursor = cut;
            }
        }
        if (trimEndMs > cursor) {
            segments.add(new Segment(cursor, trimEndMs));
        }
        return segments;
    }

    /**
     * Resolves active timeline segments from trim bounds, total media duration, and split markers.
     * Falls back to {@code [0, durationMs]} when {@code trimEndMs <= 0}.
     */
    public static List<Segment> resolveActiveSegments(long trimStartMs, long trimEndMs,
                                                      long durationMs, List<Long> splitPoints) {
        long safeStart = Math.max(0L, trimStartMs);
        long safeEnd = trimEndMs > safeStart ? trimEndMs : Math.max(0L, durationMs);
        if (durationMs > 0L && safeEnd > durationMs) {
            safeEnd = durationMs;
        }
        if (safeEnd <= safeStart) {
            return Collections.emptyList();
        }
        return buildSegments(safeStart, safeEnd, splitPoints);
    }

    /**
     * Returns a copy of {@code segments} omitting {@code excludeIndex} for non-destructive section cutting.
     * If {@code excludeIndex} is out of bounds or {@code segments} has fewer than 2 items, returns a copy unchanged.
     */
    public static List<Segment> excludeSegment(List<Segment> segments, int excludeIndex) {
        if (segments == null || segments.isEmpty()) {
            return Collections.emptyList();
        }
        if (segments.size() < 2 || excludeIndex < 0 || excludeIndex >= segments.size()) {
            return new ArrayList<>(segments);
        }
        List<Segment> kept = new ArrayList<>(segments.size() - 1);
        for (int i = 0; i < segments.size(); i++) {
            if (i != excludeIndex) {
                kept.add(segments.get(i));
            }
        }
        return kept;
    }

    /** Converts a millisecond timeline timestamp into a clamped PCM frame index. */
    public static long msToFrame(long timeMs, int sampleRate, long totalFrames) {
        if (sampleRate <= 0 || totalFrames <= 0L || timeMs <= 0L) return 0L;
        long frame = Math.round(timeMs * (sampleRate / 1000.0));
        return clamp(frame, 0L, totalFrames);
    }

    /**
     * Hit-tests draggable handles on the timeline. Priority: trim handles, then split handles,
     * then playhead (since tapping anywhere else also seeks the playhead).
     */
    public static HitResult hitTest(float touchX, long durationMs, long trimStartMs, long trimEndMs,
                                    long playheadMs, List<Long> splitPoints,
                                    float trackLeft, float trackWidth, float touchSlopPx) {
        if (durationMs <= 0L || trackWidth <= 0f) {
            return new HitResult(Handle.NONE, -1);
        }
        float startX = timeToX(trimStartMs, durationMs, trackLeft, trackWidth);
        float endX = timeToX(trimEndMs, durationMs, trackLeft, trackWidth);
        float distStart = Math.abs(touchX - startX);
        float distEnd = Math.abs(touchX - endX);
        if (distStart <= touchSlopPx && distStart <= distEnd) {
            return new HitResult(Handle.TRIM_START, -1);
        }
        if (distEnd <= touchSlopPx) {
            return new HitResult(Handle.TRIM_END, -1);
        }
        if (splitPoints != null) {
            int bestIdx = -1;
            float bestDist = Float.MAX_VALUE;
            for (int i = 0; i < splitPoints.size(); i++) {
                float sx = timeToX(splitPoints.get(i), durationMs, trackLeft, trackWidth);
                float d = Math.abs(touchX - sx);
                if (d <= touchSlopPx && d < bestDist) {
                    bestDist = d;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                return new HitResult(Handle.SPLIT_HANDLE, bestIdx);
            }
        }
        float playX = timeToX(playheadMs, durationMs, trackLeft, trackWidth);
        if (Math.abs(touchX - playX) <= touchSlopPx) {
            return new HitResult(Handle.PLAYHEAD, -1);
        }
        return new HitResult(Handle.PLAYHEAD, -1);
    }

    /** Downsamples mono PCM float samples into {@code barCount} normalized [0..1] peak amplitudes. */
    public static float[] computeWaveformPeaks(float[] samples, int barCount) {
        if (barCount <= 0) return new float[0];
        float[] peaks = new float[barCount];
        if (samples == null || samples.length == 0) return peaks;
        double step = samples.length / (double) barCount;
        float globalMax = 0f;
        for (int i = 0; i < barCount; i++) {
            int from = (int) Math.floor(i * step);
            int to = Math.max(from + 1, Math.min(samples.length, (int) Math.ceil((i + 1) * step)));
            float peak = 0f;
            for (int j = from; j < to; j++) {
                float abs = Math.abs(samples[j]);
                if (Float.isFinite(abs) && abs > peak) {
                    peak = abs;
                }
            }
            peaks[i] = peak;
            if (peak > globalMax) globalMax = peak;
        }
        if (globalMax > 1e-6f) {
            for (int i = 0; i < barCount; i++) {
                peaks[i] = Math.min(1f, peaks[i] / globalMax);
            }
        }
        return peaks;
    }

    /** Peak-normalizes mono PCM samples to {@code targetPeak} (e.g., 0.891f for -1 dBFS). */
    public static float[] normalizePcm(float[] samples, float targetPeak) {
        if (samples == null || samples.length == 0) return new float[0];
        float clampedTarget = Math.max(0.05f, Math.min(0.99f, targetPeak));
        float peak = 0f;
        for (float s : samples) {
            float abs = Math.abs(s);
            if (Float.isFinite(abs) && abs > peak) peak = abs;
        }
        float[] out = new float[samples.length];
        if (peak < 1e-6f) {
            System.arraycopy(samples, 0, out, 0, samples.length);
            return out;
        }
        float gain = clampedTarget / peak;
        for (int i = 0; i < samples.length; i++) {
            float v = samples[i] * gain;
            out[i] = Math.max(-1f, Math.min(1f, v));
        }
        return out;
    }

    /** Slices mono PCM samples by millisecond range [startMs, endMs]. */
    public static float[] slicePcm(float[] samples, int sampleRate, long startMs, long endMs) {
        if (samples == null || samples.length == 0 || sampleRate <= 0) return new float[0];
        int from = (int) clamp(Math.round(startMs * (sampleRate / 1000.0)), 0, samples.length);
        int to = (int) clamp(Math.round(endMs * (sampleRate / 1000.0)), from, samples.length);
        if (to <= from) return new float[0];
        float[] sliced = new float[to - from];
        System.arraycopy(samples, from, sliced, 0, sliced.length);
        return sliced;
    }

    /** Maps a playback cursor proportionally when switching between A (original) and B (processed) buffers. */
    public static int mapCursorProportionally(int currentSample, int currentLength, int targetLength) {
        if (currentLength <= 0 || targetLength <= 0) return 0;
        double ratio = Math.max(0.0, Math.min(1.0, currentSample / (double) currentLength));
        return (int) clamp(Math.round(ratio * targetLength), 0, Math.max(0, targetLength - 1));
    }
}
