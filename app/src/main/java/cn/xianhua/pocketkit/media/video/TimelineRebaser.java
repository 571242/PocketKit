package cn.xianhua.pocketkit.media.video;

/**
 * Pure-Java timestamp rebasing, speed scaling, multi-segment offset accumulation, and monotonic
 * progress computation shared by both the lossless remuxer and the MediaCodec transcoder.
 */
public final class TimelineRebaser {

    private final float speed;
    private long segmentBaseUs = -1L;
    private long segmentOutputOffsetUs = 0L;
    private long segmentMaxOutPtsUs = 0L;

    public TimelineRebaser(float speed) {
        if (Float.isNaN(speed) || speed <= 0f) {
            throw new IllegalArgumentException("speed must be > 0, got " + speed);
        }
        this.speed = speed;
    }

    /**
     * Begins a new segment with a shared base timestamp for both video and audio streams.
     *
     * @param baseUs the actual first sync timestamp (lossless) or exact {@code startUs} (transcode)
     */
    public void beginSegment(long baseUs) {
        this.segmentBaseUs = baseUs;
        this.segmentMaxOutPtsUs = segmentOutputOffsetUs;
    }

    public boolean hasSegmentBase() {
        return segmentBaseUs >= 0L;
    }

    public long getSegmentBaseUs() {
        return segmentBaseUs;
    }

    public long getSegmentOutputOffsetUs() {
        return segmentOutputOffsetUs;
    }

    /**
     * Rebases {@code rawSampleUs} against the active segment's shared base timestamp and speed.
     *
     * @return rebased output PTS in microseconds, or {@code -1} if {@code rawSampleUs < baseUs}
     *         (caller should drop pre-roll sample instead of clamping to zero)
     */
    public long rebaseSample(long rawSampleUs) {
        if (segmentBaseUs < 0L) {
            throw new IllegalStateException("beginSegment() must be called before rebaseSample()");
        }
        if (rawSampleUs < segmentBaseUs) {
            return -1L;
        }
        long deltaUs = rawSampleUs - segmentBaseUs;
        long scaledUs = Math.abs(speed - 1.0f) < 1e-4f
                ? deltaUs
                : Math.round(deltaUs / (double) speed);
        long outPtsUs = segmentOutputOffsetUs + scaledUs;
        if (outPtsUs > segmentMaxOutPtsUs) {
            segmentMaxOutPtsUs = outPtsUs;
        }
        return outPtsUs;
    }

    /**
     * Finishes the current segment and advances the timeline offset for the next segment, adding
     * {@code tailFrameDurationUs} (e.g., one frame duration) so segments abut seamlessly without
     * overlapping timestamps.
     */
    public void endSegment(long tailFrameDurationUs) {
        long safeTail = Math.max(1L, tailFrameDurationUs);
        segmentOutputOffsetUs = segmentMaxOutPtsUs + safeTail;
        segmentBaseUs = -1L;
    }

    /** Tracks strictly non-decreasing per-track timestamps. */
    public static final class MonotonicClock {
        private long lastPtsUs = Long.MIN_VALUE;

        public long next(long candidatePtsUs) {
            long pts = Math.max(0L, candidatePtsUs);
            if (lastPtsUs != Long.MIN_VALUE && pts <= lastPtsUs) {
                pts = lastPtsUs + 1L;
            }
            lastPtsUs = pts;
            return pts;
        }

        public long last() {
            return lastPtsUs;
        }
    }

    /** Tracks monotonic normalized progress in {@code [0.0f, 1.0f]}. */
    public static final class ProgressTracker {
        private final long totalDurationUs;
        private float lastFraction = 0f;

        public ProgressTracker(long totalDurationUs) {
            this.totalDurationUs = Math.max(1L, totalDurationUs);
        }

        public float update(long currentOutputPtsUs) {
            if (currentOutputPtsUs <= 0L) {
                return lastFraction;
            }
            float raw = (float) Math.min(1.0, currentOutputPtsUs / (double) totalDurationUs);
            if (raw > lastFraction) {
                lastFraction = raw;
            }
            return lastFraction;
        }

        public float current() {
            return lastFraction;
        }
    }
}
