package cn.xianhua.pocketkit.voice;

import java.util.Arrays;

/**
 * Lightweight bounded-memory waveform peak index generated incrementally during decode,
 * record, or render. Regardless of audio duration, memory usage stays capped to
 * {@value #MAX_BINS} peak buckets (~16 KB).
 */
public final class WaveformPeaks {
    public static final int MAX_BINS = 2048;
    private static final int INITIAL_FRAMES_PER_BIN = 256;

    private final int sampleRate;
    private final float[] peaks = new float[MAX_BINS];
    private int binCount;
    private int framesPerBin = INITIAL_FRAMES_PER_BIN;
    private int currentBinFrames;
    private float currentBinPeak;
    private long totalFrames;
    private float globalPeak;

    public WaveformPeaks(int sampleRate) {
        if (sampleRate <= 0) throw new IllegalArgumentException("Invalid sampleRate: " + sampleRate);
        this.sampleRate = sampleRate;
    }

    public synchronized void appendInterleaved(float[] interleaved, int frames, int channels) {
        if (frames <= 0 || channels <= 0) return;
        int totalSamples = frames * channels;
        for (int s = 0; s < totalSamples; s += channels) {
            float framePeak = 0f;
            for (int c = 0; c < channels; c++) {
                float v = Math.abs(interleaved[s + c]);
                if (Float.isFinite(v) && v > framePeak) framePeak = v;
            }
            recordFramePeak(framePeak);
        }
    }

    public synchronized void appendInterleavedShorts(short[] interleaved, int frames, int channels) {
        if (frames <= 0 || channels <= 0) return;
        int totalSamples = frames * channels;
        for (int s = 0; s < totalSamples; s += channels) {
            float framePeak = 0f;
            for (int c = 0; c < channels; c++) {
                float v = Math.abs(interleaved[s + c] / 32768f);
                if (v > framePeak) framePeak = v;
            }
            recordFramePeak(framePeak);
        }
    }

    private void recordFramePeak(float framePeak) {
        if (framePeak > globalPeak) globalPeak = framePeak;
        if (framePeak > currentBinPeak) currentBinPeak = framePeak;
        currentBinFrames++;
        totalFrames++;
        if (currentBinFrames >= framesPerBin) {
            pushBin(currentBinPeak);
            currentBinPeak = 0f;
            currentBinFrames = 0;
        }
    }

    private void pushBin(float peak) {
        if (binCount >= MAX_BINS) {
            // Coalesce adjacent pairs to double framesPerBin while keeping bounded RAM.
            int half = MAX_BINS / 2;
            for (int i = 0; i < half; i++) {
                peaks[i] = Math.max(peaks[i * 2], peaks[i * 2 + 1]);
            }
            Arrays.fill(peaks, half, MAX_BINS, 0f);
            binCount = half;
            framesPerBin = Math.min(Integer.MAX_VALUE / 2, framesPerBin * 2);
        }
        peaks[binCount++] = peak;
    }

    public synchronized long totalFrames() {
        return totalFrames;
    }

    public synchronized int sampleRate() {
        return sampleRate;
    }

    public synchronized float globalPeak() {
        return globalPeak;
    }

    public synchronized int binCount() {
        return binCount + (currentBinFrames > 0 ? 1 : 0);
    }

    /**
     * Returns an array of {@code targetBins} normalized peak amplitudes in [0, 1]
     * suitable for fast UI rendering at any view width.
     */
    public synchronized float[] sampleForWidth(int targetBins) {
        if (targetBins <= 0) return new float[0];
        float[] result = new float[targetBins];
        int available = binCount();
        if (available == 0) return result;
        for (int i = 0; i < targetBins; i++) {
            int start = (int) ((long) i * available / targetBins);
            int end = Math.max(start + 1, (int) ((long) (i + 1) * available / targetBins));
            float max = 0f;
            for (int b = start; b < end && b < available; b++) {
                float p = b < binCount ? peaks[b] : currentBinPeak;
                if (p > max) max = p;
            }
            result[i] = Math.min(1f, max);
        }
        return result;
    }

    /**
     * Builds a waveform peak index by streaming through any {@link PcmFrameSource}
     * in fixed-size chunks.
     */
    public static WaveformPeaks buildFromSource(PcmFrameSource source, VoiceProcessor.Cancellation cancel) throws Exception {
        WaveformPeaks index = new WaveformPeaks(source.sampleRate());
        int channels = source.channels();
        int chunkFrames = 4096;
        float[] buf = new float[chunkFrames * channels];
        long pos = 0;
        long total = source.totalFrames();
        while (pos < total) {
            if (cancel != null) cancel.throwIfCancelled();
            int toRead = (int) Math.min(chunkFrames, total - pos);
            int read = source.readFrames(pos, buf, toRead);
            if (read <= 0) break;
            index.appendInterleaved(buf, read, channels);
            pos += read;
        }
        return index;
    }
}
