package cn.xianhua.pocketkit.voice;

import java.io.IOException;

/**
 * Pure-Java random-access streaming PCM frame source.
 * Samples are normalized to [-1, 1] and interleaved per frame (L, R for stereo).
 */
public interface PcmFrameSource {
    int sampleRate();

    int channels();

    long totalFrames();

    /**
     * Reads up to {@code frameCount} interleaved frames starting at {@code startFrame}
     * into {@code interleavedOut} (which must have length >= {@code frameCount * channels()}).
     *
     * @return number of frames actually read (0 when at or past EOF)
     */
    int readFrames(long startFrame, float[] interleavedOut, int frameCount) throws IOException;

    default double durationSeconds() {
        int rate = sampleRate();
        return rate <= 0 ? 0.0 : totalFrames() / (double) rate;
    }
}
