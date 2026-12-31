package cn.xianhua.pocketkit.media.video;

/**
 * Reports monotonic processing progress from {@code 0.0f} to {@code 1.0f}.
 */
public interface ProgressListener {

    ProgressListener NONE = (fraction, stage) -> { };

    /**
     * @param fraction normalized progress in {@code [0.0f, 1.0f]}
     * @param stage short human-readable description of the current stage
     */
    void onProgress(float fraction, String stage);
}
