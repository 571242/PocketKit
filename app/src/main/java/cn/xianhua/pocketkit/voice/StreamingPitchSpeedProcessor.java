package cn.xianhua.pocketkit.voice;

import java.io.IOException;
import java.util.Arrays;

/**
 * Pure-Java stereo-aware streaming WSOLA overlap-add time-stretcher paired with
 * windowed-sinc anti-aliased resampling.
 *
 * <p>Uses bounded sliding buffers (well under 1 MB even for extreme speed/pitch ratios)
 * so arbitrarily long stereo audio streams without loading whole files into RAM.
 */
public final class StreamingPitchSpeedProcessor {
    private static final int SINC_HALF_TAPS = 6; // 12-tap Hann-windowed sinc kernel
    private static final int CHUNK_FRAMES = 4096;

    @FunctionalInterface
    public interface FrameSink {
        void writeFrames(float[] interleaved, int frameCount) throws IOException;
    }

    private StreamingPitchSpeedProcessor() {}

    /**
     * Streams {@code source} with pitch shift ({@code pitchSemitones} in [-12, +12]) and
     * speed ({@code speed} in [0.25, 4.0]) into {@code sink}.
     *
     * @return total output frames written
     */
    public static long process(PcmFrameSource source, double pitchSemitones, double speed,
                               FrameSink sink, VoiceProcessor.ProgressListener progress,
                               VoiceProcessor.Cancellation cancel) throws Exception {
        long inTotalFrames = source.totalFrames();
        if (inTotalFrames <= 0) return 0L;
        int sampleRate = source.sampleRate();
        int channels = source.channels();
        double pitchFactor = Math.pow(2.0, pitchSemitones / 12.0);
        long expectedOutFrames = Math.max(1L, Math.round(inTotalFrames / speed));

        boolean identityPitch = Math.abs(pitchFactor - 1.0) < 1e-4;
        boolean identitySpeed = Math.abs(speed - 1.0) < 1e-4;

        if (identityPitch && identitySpeed) {
            return copyDirect(source, sink, progress, cancel);
        }

        // Resampling by pitchFactor shifts pitch by pitchFactor and scales duration by 1/pitchFactor.
        // Time-stretching by (pitchFactor / speed) restores/sets final duration to inTotalFrames / speed.
        double stretchFactor = pitchFactor / speed;
        boolean identityStretch = Math.abs(stretchFactor - 1.0) < 1e-4;

        if (identityStretch) {
            // Pure resampling (e.g. speed == pitchFactor): no WSOLA needed.
            return streamResample(source, expectedOutFrames, sink, progress, cancel);
        }

        // Create an on-the-fly resampled PcmFrameSource view (bounded chunk cache) if pitch != 0.
        long pitchedFrames = Math.max(1L, Math.round(inTotalFrames / pitchFactor));
        PcmFrameSource wsolaInput = identityPitch
                ? source
                : new WindowedSincResampledSource(source, pitchedFrames);

        return streamWsola(wsolaInput, expectedOutFrames, sampleRate, channels, sink, progress, cancel);
    }

    private static long copyDirect(PcmFrameSource source, FrameSink sink,
                                   VoiceProcessor.ProgressListener progress,
                                   VoiceProcessor.Cancellation cancel) throws Exception {
        int channels = source.channels();
        long total = source.totalFrames();
        float[] buf = new float[CHUNK_FRAMES * channels];
        long pos = 0;
        while (pos < total) {
            if (cancel != null) cancel.throwIfCancelled();
            int toRead = (int) Math.min(CHUNK_FRAMES, total - pos);
            int read = source.readFrames(pos, buf, toRead);
            if (read <= 0) break;
            sink.writeFrames(buf, read);
            pos += read;
            if (progress != null) progress.onProgress(pos, total);
        }
        return pos;
    }

    private static long streamResample(PcmFrameSource source, long targetFrames, FrameSink sink,
                                       VoiceProcessor.ProgressListener progress,
                                       VoiceProcessor.Cancellation cancel) throws Exception {
        WindowedSincResampledSource resampled = new WindowedSincResampledSource(source, targetFrames);
        return copyDirect(resampled, sink, progress, cancel);
    }

    /**
     * Stereo-aware streaming WSOLA overlap-add.
     * Correlation is computed on mono-summed energy so L/R channels stay phase-locked.
     */
    private static long streamWsola(PcmFrameSource input, long targetFrames, int sampleRate, int channels,
                                    FrameSink sink, VoiceProcessor.ProgressListener progress,
                                    VoiceProcessor.Cancellation cancel) throws Exception {
        long inputFrames = input.totalFrames();
        int window = even(clamp((int) (sampleRate * 0.032f), 256, 1536));
        if (inputFrames < window * 2L || targetFrames < window) {
            return streamResample(input, targetFrames, sink, progress, cancel);
        }

        int overlap = window / 2;
        int synthesisHop = window - overlap;
        double analysisHop = synthesisHop * (inputFrames / (double) targetFrames);
        int search = Math.min(window / 3, Math.max(24, sampleRate / 125));

        // Sliding input window buffer: holds [bufStartFrame, bufStartFrame + bufValidFrames)
        int maxStep = (int) Math.ceil(analysisHop) + search + window + 256;
        int cacheCapFrames = Math.max(window * 4, Math.min(65536, maxStep * 2));
        float[] inBuf = new float[cacheCapFrames * channels];
        long bufStartFrame = 0;
        int bufValidFrames = 0;

        // Overlap-add output tail buffer (holds the trailing `overlap` frames of the previous grain)
        float[] prevTail = new float[overlap * channels];
        float[] outChunk = new float[CHUNK_FRAMES * channels];
        int outChunkFrames = 0;

        // Prime initial grain [0, window)
        bufValidFrames = fillWindow(input, inBuf, cacheCapFrames, channels, 0, window);
        if (bufValidFrames < window) {
            return streamResample(input, targetFrames, sink, progress, cancel);
        }

        // Emit first synthesisHop frames directly, keep trailing `overlap` frames in prevTail
        int firstEmit = (int) Math.min(synthesisHop, targetFrames);
        System.arraycopy(inBuf, 0, outChunk, 0, firstEmit * channels);
        outChunkFrames = firstEmit;
        System.arraycopy(inBuf, synthesisHop * channels, prevTail, 0, overlap * channels);

        long outPos = firstEmit;
        double expected = analysisHop;
        int grainCount = 0;

        while (outPos < targetFrames) {
            if ((grainCount++ & 7) == 0 && cancel != null) cancel.throwIfCancelled();

            long predicted = Math.round(expected);
            long minCand = Math.max(0L, predicted - search);
            long maxCand = Math.min(inputFrames - window, predicted + search);
            if (maxCand < minCand) {
                minCand = Math.max(0L, inputFrames - window);
                maxCand = minCand;
            }

            // Ensure [minCand, maxCand + window) is loaded in inBuf
            long neededEnd = maxCand + window;
            if (minCand < bufStartFrame || neededEnd > bufStartFrame + bufValidFrames) {
                bufStartFrame = minCand;
                int want = (int) Math.min(cacheCapFrames, inputFrames - bufStartFrame);
                bufValidFrames = fillWindow(input, inBuf, cacheCapFrames, channels, bufStartFrame, want);
                if (bufValidFrames < window) break;
                maxCand = Math.min(maxCand, bufStartFrame + bufValidFrames - window);
                if (maxCand < minCand) break;
            }

            int relMin = (int) (minCand - bufStartFrame);
            int relMax = (int) (maxCand - bufStartFrame);
            int bestRel = bestStereoOverlap(inBuf, prevTail, relMin, relMax, overlap, channels);
            long bestSource = bufStartFrame + bestRel;

            // Crossfade `overlap` frames between prevTail and inBuf[bestRel .. bestRel + overlap)
            int emitFrames = (int) Math.min(synthesisHop, targetFrames - outPos);
            if (outChunkFrames + emitFrames > CHUNK_FRAMES) {
                sink.writeFrames(outChunk, outChunkFrames);
                outChunkFrames = 0;
                if (progress != null) progress.onProgress(outPos, targetFrames);
            }

            int cross = Math.min(overlap, emitFrames);
            for (int i = 0; i < cross; i++) {
                // Raised-cosine (Hann) crossfade for smoother transitions
                float mix = 0.5f * (1f - (float) Math.cos(Math.PI * i / Math.max(1, overlap - 1)));
                float inv = 1f - mix;
                int dstBase = (outChunkFrames + i) * channels;
                int srcBase = (bestRel + i) * channels;
                int tailBase = i * channels;
                for (int c = 0; c < channels; c++) {
                    outChunk[dstBase + c] = prevTail[tailBase + c] * inv + inBuf[srcBase + c] * mix;
                }
            }
            if (emitFrames > cross) {
                System.arraycopy(inBuf, (bestRel + cross) * channels,
                        outChunk, (outChunkFrames + cross) * channels,
                        (emitFrames - cross) * channels);
            }
            outChunkFrames += emitFrames;
            outPos += emitFrames;

            // Save next trailing overlap from inBuf[bestRel + synthesisHop .. bestRel + window)
            System.arraycopy(inBuf, (bestRel + synthesisHop) * channels, prevTail, 0, overlap * channels);
            expected = bestSource + analysisHop;
        }

        if (outChunkFrames > 0) {
            sink.writeFrames(outChunk, outChunkFrames);
        }
        if (progress != null) progress.onProgress(outPos, targetFrames);
        return outPos;
    }

    private static int fillWindow(PcmFrameSource input, float[] buf, int capFrames, int channels,
                                  long startFrame, int wantFrames) throws IOException {
        int toRead = Math.min(capFrames, wantFrames);
        int filled = 0;
        float[] tmp = new float[Math.min(CHUNK_FRAMES, toRead) * channels];
        while (filled < toRead) {
            int batch = Math.min(tmp.length / channels, toRead - filled);
            int got = input.readFrames(startFrame + filled, tmp, batch);
            if (got <= 0) break;
            System.arraycopy(tmp, 0, buf, filled * channels, got * channels);
            filled += got;
        }
        return filled;
    }

    /**
     * Normalized cross-correlation on mono-summed signal so L/R stereo channels stay phase-locked.
     */
    private static int bestStereoOverlap(float[] inBuf, float[] prevTail,
                                         int minRel, int maxRel, int overlap, int channels) {
        int best = minRel;
        double bestScore = -Double.MAX_VALUE;
        int candidateStep = Math.max(1, (maxRel - minRel) / 64);
        int sampleStep = Math.max(1, overlap / 64);
        for (int cand = minRel; cand <= maxRel; cand += candidateStep) {
            double dot = 0.0;
            double a2 = 1e-12;
            double b2 = 1e-12;
            if (channels == 1) {
                for (int i = 0; i < overlap; i += sampleStep) {
                    float a = prevTail[i];
                    float b = inBuf[cand + i];
                    dot += a * b;
                    a2 += a * a;
                    b2 += b * b;
                }
            } else {
                for (int i = 0; i < overlap; i += sampleStep) {
                    int ti = i * 2;
                    int ci = (cand + i) * 2;
                    float a = 0.5f * (prevTail[ti] + prevTail[ti + 1]);
                    float b = 0.5f * (inBuf[ci] + inBuf[ci + 1]);
                    dot += a * b;
                    a2 += a * a;
                    b2 += b * b;
                }
            }
            double score = dot / Math.sqrt(a2 * b2);
            if (score > bestScore) {
                bestScore = score;
                best = cand;
            }
        }
        return best;
    }

    /**
     * Streaming Hann-windowed sinc anti-aliased resampler exposed as a random-access {@link PcmFrameSource}.
     * Automatically scales low-pass cutoff when downsampling (scale > 1) to suppress aliasing.
     */
    static final class WindowedSincResampledSource implements PcmFrameSource {
        private final PcmFrameSource source;
        private final long outputFrames;
        private final double scale;
        private final double cutoff;
        private final int channels;

        // Small sliding cache of source frames to avoid redundant disk reads
        private float[] cache;
        private long cacheStart = -1;
        private int cacheLen = 0;

        WindowedSincResampledSource(PcmFrameSource source, long outputFrames) {
            this.source = source;
            this.outputFrames = Math.max(1L, outputFrames);
            this.channels = source.channels();
            long inLen = source.totalFrames();
            this.scale = inLen <= 1 ? 0.0 : (inLen - 1.0) / Math.max(1.0, this.outputFrames - 1.0);
            // Anti-aliasing cutoff: 1.0 when upsampling, 0.92 / scale when downsampling
            this.cutoff = scale > 1.0 ? Math.max(0.15, 0.92 / scale) : 1.0;
        }

        @Override public int sampleRate() { return source.sampleRate(); }
        @Override public int channels() { return channels; }
        @Override public long totalFrames() { return outputFrames; }

        @Override
        public int readFrames(long startFrame, float[] interleavedOut, int frameCount) throws IOException {
            if (frameCount <= 0 || startFrame < 0 || startFrame >= outputFrames) return 0;
            int toRead = (int) Math.min(frameCount, outputFrames - startFrame);
            long inTotal = source.totalFrames();
            if (inTotal <= 0) return 0;

            // Compute source range needed for [startFrame, startFrame + toRead)
            int halfTaps = (int) Math.ceil(SINC_HALF_TAPS / cutoff);
            halfTaps = Math.min(halfTaps, 32); // cap kernel width for speed
            long firstSrc = Math.max(0L, (long) Math.floor(startFrame * scale) - halfTaps);
            long lastSrc = Math.min(inTotal - 1L, (long) Math.ceil((startFrame + toRead - 1) * scale) + halfTaps);
            ensureCached(firstSrc, (int) (lastSrc - firstSrc + 1));

            for (int f = 0; f < toRead; f++) {
                double srcPos = (startFrame + f) * scale;
                long center = (long) Math.floor(srcPos);
                int outBase = f * channels;
                for (int c = 0; c < channels; c++) interleavedOut[outBase + c] = 0f;

                double weightSum = 0.0;
                for (int k = -halfTaps + 1; k <= halfTaps; k++) {
                    long idx = center + k;
                    if (idx < 0) idx = 0;
                    else if (idx >= inTotal) idx = inTotal - 1;
                    double dx = srcPos - (center + k);
                    double u = dx / halfTaps;
                    if (Math.abs(u) >= 1.0) continue;
                    double window = 0.5 * (1.0 + Math.cos(Math.PI * u));
                    double x = Math.PI * dx * cutoff;
                    double sinc = Math.abs(x) < 1e-7 ? 1.0 : Math.sin(x) / x;
                    double w = sinc * window;
                    weightSum += w;
                    int rel = (int) (idx - cacheStart);
                    if (rel >= 0 && rel < cacheLen) {
                        int srcBase = rel * channels;
                        for (int c = 0; c < channels; c++) {
                            interleavedOut[outBase + c] += (float) (cache[srcBase + c] * w);
                        }
                    }
                }
                if (weightSum > 1e-9) {
                    float inv = (float) (1.0 / weightSum);
                    for (int c = 0; c < channels; c++) interleavedOut[outBase + c] *= inv;
                }
            }
            return toRead;
        }

        private void ensureCached(long start, int len) throws IOException {
            if (cacheStart >= 0 && start >= cacheStart && start + len <= cacheStart + cacheLen) {
                return;
            }
            int alloc = Math.max(len, CHUNK_FRAMES + 128);
            if (cache == null || cache.length < alloc * channels) {
                cache = new float[alloc * channels];
            }
            long inTotal = source.totalFrames();
            int toLoad = (int) Math.min(alloc, inTotal - start);
            int loaded = 0;
            float[] tmp = new float[Math.min(CHUNK_FRAMES, Math.max(1, toLoad)) * channels];
            while (loaded < toLoad) {
                int batch = Math.min(tmp.length / channels, toLoad - loaded);
                int got = source.readFrames(start + loaded, tmp, batch);
                if (got <= 0) break;
                System.arraycopy(tmp, 0, cache, loaded * channels, got * channels);
                loaded += got;
            }
            cacheStart = start;
            cacheLen = loaded;
        }
    }

    private static int even(int value) { return value & ~1; }
    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
}
