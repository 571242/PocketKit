package cn.xianhua.pocketkit.media.video;

import cn.xianhua.pocketkit.media.Cancel;

/**
 * Pure-Java streaming WSOLA (Waveform Similarity Overlap-Add) time-stretcher for 16-bit signed
 * interleaved PCM audio (mono or stereo).
 *
 * <p>Preserves pitch while scaling duration by {@code 1.0 / speed}, keeping re-encoded AAC audio
 * synchronized with speed-adjusted video frames.
 */
public final class PcmTimeStretcher {

    private final int channels;
    private final float speed;
    private final int windowFrames;
    private final int synthesisHop;
    private final int searchRadius;
    private final float[] hannWindow;

    private short[] inBuf;
    private int inFrames = 0;

    private float[] overlapBuf;
    private int overlapFrames = 0;

    private short[] outBuf;
    private int outFrames = 0;

    private double analysisCursor = 0.0;

    public PcmTimeStretcher(int sampleRate, int channels, float speed) {
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be > 0");
        }
        if (channels != 1 && channels != 2) {
            throw new IllegalArgumentException("Only mono (1) and stereo (2) PCM are supported, got " + channels);
        }
        if (Float.isNaN(speed) || speed < VideoEditSpec.MIN_SPEED || speed > VideoEditSpec.MAX_SPEED) {
            throw new IllegalArgumentException("Unsupported speed: " + speed);
        }
        this.channels = channels;
        this.speed = speed;
        // 30 ms analysis window with 50% overlap (15 ms synthesis hop), 5 ms WSOLA search radius.
        int win = Math.max(64, (sampleRate * 30) / 1000);
        if ((win & 1) != 0) {
            win++;
        }
        this.windowFrames = win;
        this.synthesisHop = win / 2;
        this.searchRadius = Math.max(16, (sampleRate * 5) / 1000);
        this.hannWindow = new float[windowFrames];
        for (int i = 0; i < windowFrames; i++) {
            // Periodic Hann window: overlapping two halves sums to exactly 1.0.
            hannWindow[i] = (float) (0.5 * (1.0 - Math.cos((2.0 * Math.PI * i) / windowFrames)));
        }
        this.inBuf = new short[windowFrames * 8 * channels];
        this.overlapBuf = new float[windowFrames * channels];
        this.outBuf = new short[windowFrames * 8 * channels];
    }

    public int getChannels() {
        return channels;
    }

    /** Feeds {@code frameCount} interleaved PCM frames and processes ready WSOLA windows. */
    public void feed(short[] samples, int offsetShorts, int frameCount, Cancel cancel) throws Cancel.Stop {
        if (cancel != null) {
            cancel.check();
        }
        if (frameCount <= 0) {
            return;
        }
        if (Math.abs(speed - 1.0f) < 1e-4f) {
            ensureOutCapacity(outFrames + frameCount);
            System.arraycopy(samples, offsetShorts, outBuf, outFrames * channels, frameCount * channels);
            outFrames += frameCount;
            return;
        }
        ensureInCapacity(inFrames + frameCount);
        System.arraycopy(samples, offsetShorts, inBuf, inFrames * channels, frameCount * channels);
        inFrames += frameCount;
        processAvailable(cancel);
    }

    /** Flushes remaining buffered audio at end of stream. */
    public void flush(Cancel cancel) throws Cancel.Stop {
        if (cancel != null) {
            cancel.check();
        }
        if (Math.abs(speed - 1.0f) < 1e-4f) {
            return;
        }
        processAvailable(cancel);
        if (overlapFrames > 0) {
            ensureOutCapacity(outFrames + overlapFrames);
            for (int f = 0; f < overlapFrames; f++) {
                for (int c = 0; c < channels; c++) {
                    outBuf[(outFrames + f) * channels + c] = clampShort(overlapBuf[f * channels + c]);
                }
            }
            outFrames += overlapFrames;
            overlapFrames = 0;
        }
        inFrames = 0;
        analysisCursor = 0.0;
    }

    public int availableOutputFrames() {
        return outFrames;
    }

    /** Drains up to {@code maxFrames} output frames into {@code dst}. Returns frames drained. */
    public int drain(short[] dst, int dstOffsetShorts, int maxFrames) {
        int count = Math.min(maxFrames, outFrames);
        if (count <= 0) {
            return 0;
        }
        System.arraycopy(outBuf, 0, dst, dstOffsetShorts, count * channels);
        int remaining = outFrames - count;
        if (remaining > 0) {
            System.arraycopy(outBuf, count * channels, outBuf, 0, remaining * channels);
        }
        outFrames = remaining;
        return count;
    }

    private void processAvailable(Cancel cancel) throws Cancel.Stop {
        double analysisHop = synthesisHop * (double) speed;
        while (true) {
            if (cancel != null) {
                cancel.check();
            }
            int nominalPos = (int) Math.round(analysisCursor);
            int maxNeeded = nominalPos + searchRadius + windowFrames;
            if (maxNeeded > inFrames) {
                break;
            }

            int bestPos = nominalPos;
            if (overlapFrames > 0) {
                bestPos = findBestOffset(nominalPos);
            }

            if (overlapFrames == 0) {
                // Seed overlap buffer with the first window's second half, emit first half directly.
                ensureOutCapacity(outFrames + synthesisHop);
                for (int f = 0; f < synthesisHop; f++) {
                    for (int c = 0; c < channels; c++) {
                        outBuf[(outFrames + f) * channels + c] = inBuf[(bestPos + f) * channels + c];
                    }
                }
                outFrames += synthesisHop;
                for (int f = 0; f < synthesisHop; f++) {
                    float w = hannWindow[synthesisHop + f];
                    for (int c = 0; c < channels; c++) {
                        overlapBuf[f * channels + c] = inBuf[(bestPos + synthesisHop + f) * channels + c] * w;
                    }
                }
                overlapFrames = synthesisHop;
            } else {
                ensureOutCapacity(outFrames + synthesisHop);
                for (int f = 0; f < synthesisHop; f++) {
                    float wIn = hannWindow[f];
                    for (int c = 0; c < channels; c++) {
                        float mixed = overlapBuf[f * channels + c]
                                + inBuf[(bestPos + f) * channels + c] * wIn;
                        outBuf[(outFrames + f) * channels + c] = clampShort(mixed);
                    }
                }
                outFrames += synthesisHop;

                for (int f = 0; f < synthesisHop; f++) {
                    float wOut = hannWindow[synthesisHop + f];
                    for (int c = 0; c < channels; c++) {
                        overlapBuf[f * channels + c] = inBuf[(bestPos + synthesisHop + f) * channels + c] * wOut;
                    }
                }
                overlapFrames = synthesisHop;
            }

            analysisCursor += analysisHop;

            // Compact consumed prefix of input buffer to keep memory bounded.
            int safeDiscard = Math.max(0, (int) Math.floor(analysisCursor) - searchRadius - windowFrames);
            if (safeDiscard > windowFrames * 2) {
                int remaining = inFrames - safeDiscard;
                System.arraycopy(inBuf, safeDiscard * channels, inBuf, 0, remaining * channels);
                inFrames = remaining;
                analysisCursor -= safeDiscard;
            }
        }
    }

    private int findBestOffset(int nominalPos) {
        int minPos = Math.max(0, nominalPos - searchRadius);
        int maxPos = Math.min(inFrames - windowFrames, nominalPos + searchRadius);
        if (minPos >= maxPos) {
            return Math.max(0, Math.min(inFrames - windowFrames, nominalPos));
        }
        int bestPos = nominalPos;
        double bestScore = Double.NEGATIVE_INFINITY;
        // Stride by 2 frames for fast cross-correlation without losing phase lock.
        for (int pos = minPos; pos <= maxPos; pos += 2) {
            double dot = 0.0;
            double energy = 1e-6;
            for (int f = 0; f < synthesisHop; f += 2) {
                float ref = overlapBuf[f * channels];
                float cand = inBuf[(pos + f) * channels];
                dot += ref * cand;
                energy += cand * cand;
            }
            double score = dot / Math.sqrt(energy);
            if (score > bestScore) {
                bestScore = score;
                bestPos = pos;
            }
        }
        return bestPos;
    }

    private void ensureInCapacity(int requiredFrames) {
        int needed = requiredFrames * channels;
        if (needed <= inBuf.length) {
            return;
        }
        int next = Math.max(needed, inBuf.length * 2);
        short[] grown = new short[next];
        System.arraycopy(inBuf, 0, grown, 0, inFrames * channels);
        inBuf = grown;
    }

    private void ensureOutCapacity(int requiredFrames) {
        int needed = requiredFrames * channels;
        if (needed <= outBuf.length) {
            return;
        }
        int next = Math.max(needed, outBuf.length * 2);
        short[] grown = new short[next];
        System.arraycopy(outBuf, 0, grown, 0, outFrames * channels);
        outBuf = grown;
    }

    private static short clampShort(float v) {
        if (v >= Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (v <= Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) Math.round(v);
    }
}
