package cn.xianhua.pocketkit.media.video;

import android.net.Uri;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable specification for a video edit job (trim, split, merge, crop, rotate, flip, speed,
 * compression, and subtitle burn-in).
 */
public final class VideoEditSpec {

    public static final float MIN_SPEED = 0.25f;
    public static final float MAX_SPEED = 4.0f;

    public static final class ClipSegment {
        public final Uri uri;
        public final long startMs;
        public final long endMs;

        public ClipSegment(Uri uri, long startMs, long endMs) {
            if (startMs < 0) {
                throw new IllegalArgumentException("startMs must be >= 0");
            }
            if (endMs <= startMs) {
                throw new IllegalArgumentException("endMs must be > startMs");
            }
            this.uri = uri;
            this.startMs = startMs;
            this.endMs = endMs;
        }

        public long startUs() {
            return startMs * 1000L;
        }

        public long endUs() {
            return endMs >= Long.MAX_VALUE / 2000L ? Long.MAX_VALUE : endMs * 1000L;
        }
    }

    public static final class CropRect {
        public static final CropRect FULL = new CropRect(0f, 0f, 1f, 1f);

        public final float left;
        public final float top;
        public final float right;
        public final float bottom;

        public CropRect(float left, float top, float right, float bottom) {
            if (left < 0f || top < 0f || right > 1f || bottom > 1f
                    || right <= left || bottom <= top) {
                throw new IllegalArgumentException("Invalid normalized crop rect: ["
                        + left + ", " + top + ", " + right + ", " + bottom + "]");
            }
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public float width() {
            return right - left;
        }

        public float height() {
            return bottom - top;
        }

        public boolean isFullFrame() {
            return Math.abs(left) < 1e-5f
                    && Math.abs(top) < 1e-5f
                    && Math.abs(right - 1f) < 1e-5f
                    && Math.abs(bottom - 1f) < 1e-5f;
        }

        /** Computes a centered crop rect matching {@code targetAspect} (width / height) on a frame. */
        public static CropRect centerAspect(int frameWidth, int frameHeight, float targetAspect) {
            if (frameWidth <= 0 || frameHeight <= 0 || targetAspect <= 0f) {
                return FULL;
            }
            float srcAspect = frameWidth / (float) frameHeight;
            if (Math.abs(srcAspect - targetAspect) < 1e-4f) {
                return FULL;
            }
            if (srcAspect > targetAspect) {
                float fracW = targetAspect / srcAspect;
                float margin = (1f - fracW) * 0.5f;
                return new CropRect(margin, 0f, 1f - margin, 1f);
            } else {
                float fracH = srcAspect / targetAspect;
                float margin = (1f - fracH) * 0.5f;
                return new CropRect(0f, margin, 1f, 1f - margin);
            }
        }
    }

    public final List<ClipSegment> segments;
    public final CropRect crop;
    public final int rotationDegrees;
    public final boolean flipHorizontal;
    public final boolean flipVertical;
    public final int resolutionIndex;
    public final int bitrateIndex;
    public final float speed;
    public final List<SubtitleParser.Cue> subtitles;
    public final boolean forceReencode;

    private VideoEditSpec(Builder b) {
        if (b.segments.isEmpty()) {
            throw new IllegalArgumentException("At least one clip segment is required");
        }
        this.segments = Collections.unmodifiableList(new ArrayList<>(b.segments));
        this.crop = b.crop == null ? CropRect.FULL : b.crop;
        this.rotationDegrees = normalizeRotation(b.rotationDegrees);
        this.flipHorizontal = b.flipHorizontal;
        this.flipVertical = b.flipVertical;
        this.resolutionIndex = b.resolutionIndex;
        this.bitrateIndex = b.bitrateIndex;
        if (Float.isNaN(b.speed) || b.speed < MIN_SPEED || b.speed > MAX_SPEED) {
            throw new IllegalArgumentException("speed must be within [" + MIN_SPEED + ", " + MAX_SPEED + "]");
        }
        this.speed = b.speed;
        this.subtitles = b.subtitles == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(b.subtitles));
        this.forceReencode = b.forceReencode;
    }

    public static int normalizeRotation(int degrees) {
        int r = ((degrees % 360) + 360) % 360;
        if (r != 0 && r != 90 && r != 180 && r != 270) {
            throw new IllegalArgumentException("Rotation must be 0, 90, 180, or 270 degrees, got " + degrees);
        }
        return r;
    }

    /**
     * Returns {@code true} when this job can be satisfied by the fast lossless remux path
     * (single-segment keyframe trim and/or container rotation-hint update without re-encoding).
     */
    public boolean canUseLosslessFastPath() {
        return !forceReencode
                && segments.size() == 1
                && crop.isFullFrame()
                && !flipHorizontal
                && !flipVertical
                && resolutionIndex == 0
                && bitrateIndex == 0
                && Math.abs(speed - 1.0f) < 1e-4f
                && subtitles.isEmpty();
    }

    public static final class Builder {
        private final List<ClipSegment> segments = new ArrayList<>();
        private CropRect crop = CropRect.FULL;
        private int rotationDegrees = 0;
        private boolean flipHorizontal = false;
        private boolean flipVertical = false;
        private int resolutionIndex = 0;
        private int bitrateIndex = 0;
        private float speed = 1.0f;
        private List<SubtitleParser.Cue> subtitles = Collections.emptyList();
        private boolean forceReencode = false;

        public Builder addSegment(Uri uri, long startMs, long endMs) {
            segments.add(new ClipSegment(uri, startMs, endMs));
            return this;
        }

        public Builder addSegment(ClipSegment segment) {
            segments.add(segment);
            return this;
        }

        public Builder crop(CropRect crop) {
            this.crop = crop == null ? CropRect.FULL : crop;
            return this;
        }

        public Builder rotationDegrees(int degrees) {
            this.rotationDegrees = degrees;
            return this;
        }

        public Builder flipHorizontal(boolean flip) {
            this.flipHorizontal = flip;
            return this;
        }

        public Builder flipVertical(boolean flip) {
            this.flipVertical = flip;
            return this;
        }

        public Builder resolutionIndex(int index) {
            this.resolutionIndex = index;
            return this;
        }

        public Builder bitrateIndex(int index) {
            this.bitrateIndex = index;
            return this;
        }

        public Builder speed(float speed) {
            this.speed = speed;
            return this;
        }

        public Builder subtitles(List<SubtitleParser.Cue> subtitles) {
            this.subtitles = subtitles == null ? Collections.emptyList() : subtitles;
            return this;
        }

        public Builder forceReencode(boolean force) {
            this.forceReencode = force;
            return this;
        }

        public VideoEditSpec build() {
            return new VideoEditSpec(this);
        }
    }
}
