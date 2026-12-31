package cn.xianhua.pocketkit.voice;

/**
 * Pure-Java streaming DSP processing node operating in-place on interleaved stereo/mono float frames.
 */
public interface DspNode {
    /** Configures sample rate and channel count (1 or 2) and resets internal filter/delay state. */
    void configure(int sampleRate, int channels);

    /**
     * Processes {@code frames} interleaved frames in {@code interleaved} starting at stream position
     * {@code startFrame} out of {@code totalFrames} (or -1 if totalFrames is unknown).
     */
    void process(float[] interleaved, int frames, long startFrame, long totalFrames);
}
