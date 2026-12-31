package cn.xianhua.pocketkit.media;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;

/**
 * Pure-Java streaming 16-bit PCM mixer, channel adapter, and linear resampler.
 *
 * <p>Operates on fixed-size frame chunks so video audio replacement and BGM mixing never hold
 * entire decoded audio tracks in memory.
 */
public final class PcmMixer {

    public enum MixMode {
        MUTE,
        REPLACE,
        MIX_BGM
    }

    public static final class MixConfig {
        public final MixMode mode;
        public final float primaryGain;
        public final float secondaryGain;
        public final long bgmOffsetMs;
        public final boolean loopBgm;
        public final int targetSampleRate;
        public final int targetChannels;
        public final long targetDurationUs;

        public MixConfig(MixMode mode,
                         float primaryGain,
                         float secondaryGain,
                         long bgmOffsetMs,
                         boolean loopBgm,
                         int targetSampleRate,
                         int targetChannels,
                         long targetDurationUs) {
            this.mode = mode == null ? MixMode.MIX_BGM : mode;
            this.primaryGain = clampGain(primaryGain);
            this.secondaryGain = clampGain(secondaryGain);
            this.bgmOffsetMs = Math.max(0L, bgmOffsetMs);
            this.loopBgm = loopBgm;
            this.targetSampleRate = Math.max(8_000, targetSampleRate);
            this.targetChannels = Math.max(1, Math.min(2, targetChannels));
            this.targetDurationUs = Math.max(0L, targetDurationUs);
        }

        public long totalTargetFrames() {
            if (targetDurationUs <= 0L) {
                return -1L;
            }
            return (targetDurationUs * targetSampleRate) / 1_000_000L;
        }

        public long bgmOffsetFrames() {
            return (bgmOffsetMs * targetSampleRate) / 1_000L;
        }
    }

    /** Streaming source of interleaved 16-bit PCM frames at the mixer's target sample rate & channels. */
    public interface PcmFrameSource extends Closeable {
        /**
         * Reads up to {@code maxFrames} interleaved frames into {@code dst} (size >= maxFrames * channels).
         *
         * @return number of frames read, or -1 on EOF
         */
        int readFrames(short[] dst, int maxFrames, Cancel cancel) throws IOException;

        /** Rewinds the stream to the beginning for BGM looping. */
        void rewind() throws IOException;
    }

    /** Consumer receiving mixed interleaved 16-bit PCM frames in fixed-size chunks. */
    public interface PcmFrameSink {
        void onFrames(short[] pcm, int frameCount, int channels, long presentationTimeUs) throws IOException;
    }

    private PcmMixer() {
    }

    public static float clampGain(float gain) {
        if (Float.isNaN(gain) || Float.isInfinite(gain)) {
            return 1.0f;
        }
        return Math.max(0.0f, Math.min(4.0f, gain));
    }

    public static short clampPcm16(float value) {
        int rounded = Math.round(value);
        if (rounded > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (rounded < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) rounded;
    }

    /**
     * Mixes a single chunk of frames with saturation clamping.
     *
     * @param primary       primary PCM buffer (may be null if muted/absent)
     * @param primaryFrames valid frame count in {@code primary}
     * @param secondary     secondary/BGM PCM buffer (may be null)
     * @param secFrames     valid frame count in {@code secondary}
     * @param out           output buffer (length >= {@code outFrames * channels})
     * @param outFrames     frames to write into {@code out}
     * @param channels      channel count (1 or 2)
     * @param primaryGain   linear gain for primary track
     * @param secondaryGain linear gain for secondary track
     */
    public static void mixChunk(short[] primary,
                                int primaryFrames,
                                short[] secondary,
                                int secFrames,
                                short[] out,
                                int outFrames,
                                int channels,
                                float primaryGain,
                                float secondaryGain) {
        int pSamples = primary == null ? 0 : Math.min(primaryFrames, outFrames) * channels;
        int sSamples = secondary == null ? 0 : Math.min(secFrames, outFrames) * channels;
        int totalSamples = outFrames * channels;
        for (int i = 0; i < totalSamples; i++) {
            float sum = 0.0f;
            if (i < pSamples) {
                sum += primary[i] * primaryGain;
            }
            if (i < sSamples) {
                sum += secondary[i] * secondaryGain;
            }
            out[i] = clampPcm16(sum);
        }
    }

    /**
     * Streams primary and/or secondary PCM sources through gain, offset, loop, and duration trim
     * rules, emitting fixed-size chunks to {@code sink}.
     *
     * @return total number of frames emitted
     */
    public static long streamMix(PcmFrameSource primary,
                                 PcmFrameSource secondary,
                                 MixConfig config,
                                 int chunkFrames,
                                 Cancel cancel,
                                 PcmFrameSink sink) throws IOException {
        int framesPerChunk = Math.max(256, chunkFrames);
        int channels = config.targetChannels;
        long totalTargetFrames = config.totalTargetFrames();
        long offsetFrames = config.bgmOffsetFrames();

        short[] primaryBuf = new short[framesPerChunk * channels];
        short[] secondaryBuf = new short[framesPerChunk * channels];
        short[] mixedBuf = new short[framesPerChunk * channels];

        boolean usePrimary = config.mode == MixMode.MIX_BGM && primary != null && config.primaryGain > 0f;
        boolean useSecondary = (config.mode == MixMode.REPLACE || config.mode == MixMode.MIX_BGM)
                && secondary != null && config.secondaryGain > 0f;

        boolean primaryEof = !usePrimary;
        boolean secondaryEof = !useSecondary;
        boolean secondaryHadAnyData = false;
        long emittedFrames = 0L;

        while (true) {
            if (cancel != null) {
                cancel.check();
            }
            int toProduce = framesPerChunk;
            if (totalTargetFrames >= 0L) {
                long remaining = totalTargetFrames - emittedFrames;
                if (remaining <= 0L) {
                    break;
                }
                toProduce = (int) Math.min(framesPerChunk, remaining);
            }

            int pRead = 0;
            if (!primaryEof) {
                pRead = readFully(primary, primaryBuf, toProduce, channels, cancel);
                if (pRead <= 0) {
                    primaryEof = true;
                    pRead = 0;
                }
            }

            int sRead = 0;
            if (!secondaryEof) {
                long chunkStart = emittedFrames;
                long chunkEnd = emittedFrames + toProduce;
                if (chunkEnd <= offsetFrames) {
                    // Entire chunk is before BGM start offset -> silence for secondary.
                    sRead = 0;
                } else {
                    int silentPrefix = 0;
                    if (chunkStart < offsetFrames) {
                        silentPrefix = (int) (offsetFrames - chunkStart);
                        Arrays.fill(secondaryBuf, 0, silentPrefix * channels, (short) 0);
                    }
                    int needSec = toProduce - silentPrefix;
                    int filled = fillSecondary(
                            secondary,
                            secondaryBuf,
                            silentPrefix,
                            needSec,
                            channels,
                            config.loopBgm,
                            secondaryHadAnyData,
                            cancel);
                    if (filled > 0) {
                        secondaryHadAnyData = true;
                        sRead = silentPrefix + filled;
                    } else {
                        secondaryEof = true;
                        sRead = silentPrefix > 0 ? silentPrefix : 0;
                    }
                }
            }

            int outFrames;
            if (totalTargetFrames >= 0L) {
                outFrames = toProduce;
            } else {
                outFrames = Math.max(pRead, sRead);
                if (outFrames <= 0) {
                    if (primaryEof && secondaryEof) {
                        break;
                    }
                    // Still waiting for bgmOffsetFrames when duration is unknown and primary ended.
                    if (!secondaryEof && emittedFrames < offsetFrames) {
                        outFrames = (int) Math.min(toProduce, offsetFrames - emittedFrames);
                    } else {
                        break;
                    }
                }
            }

            mixChunk(
                    pRead > 0 ? primaryBuf : null,
                    pRead,
                    sRead > 0 ? secondaryBuf : null,
                    sRead,
                    mixedBuf,
                    outFrames,
                    channels,
                    usePrimary ? config.primaryGain : 0f,
                    useSecondary ? config.secondaryGain : 0f);

            long ptsUs = (emittedFrames * 1_000_000L) / config.targetSampleRate;
            sink.onFrames(mixedBuf, outFrames, channels, ptsUs);
            emittedFrames += outFrames;

            if (totalTargetFrames < 0L && primaryEof && secondaryEof) {
                break;
            }
        }
        return emittedFrames;
    }

    private static int readFully(PcmFrameSource source,
                                 short[] dst,
                                 int maxFrames,
                                 int channels,
                                 Cancel cancel) throws IOException {
        int filled = 0;
        short[] scratch = null;
        while (filled < maxFrames) {
            if (cancel != null) {
                cancel.check();
            }
            if (filled == 0) {
                int n = source.readFrames(dst, maxFrames, cancel);
                if (n < 0) {
                    return 0;
                }
                filled += n;
            } else {
                int rem = maxFrames - filled;
                if (scratch == null || scratch.length < rem * channels) {
                    scratch = new short[rem * channels];
                }
                int n = source.readFrames(scratch, rem, cancel);
                if (n < 0) {
                    break;
                }
                System.arraycopy(scratch, 0, dst, filled * channels, n * channels);
                filled += n;
            }
        }
        return filled;
    }

    private static int fillSecondary(PcmFrameSource source,
                                     short[] dst,
                                     int dstFrameOffset,
                                     int needFrames,
                                     int channels,
                                     boolean loop,
                                     boolean hadDataPreviously,
                                     Cancel cancel) throws IOException {
        int filled = 0;
        boolean hadData = hadDataPreviously;
        short[] tmp = new short[needFrames * channels];
        while (filled < needFrames) {
            if (cancel != null) {
                cancel.check();
            }
            int rem = needFrames - filled;
            int n = source.readFrames(tmp, rem, cancel);
            if (n > 0) {
                hadData = true;
                System.arraycopy(tmp, 0, dst, (dstFrameOffset + filled) * channels, n * channels);
                filled += n;
            } else {
                if (loop && hadData) {
                    source.rewind();
                    // Guard against an empty/broken source looping forever after rewind.
                    int retry = source.readFrames(tmp, rem, cancel);
                    if (retry <= 0) {
                        break;
                    }
                    System.arraycopy(tmp, 0, dst, (dstFrameOffset + filled) * channels, retry * channels);
                    filled += retry;
                } else {
                    break;
                }
            }
        }
        return filled;
    }

    /**
     * Converts interleaved PCM from {@code srcChannels}/{@code srcRate} into
     * {@code dstChannels}/{@code dstRate} using linear interpolation.
     */
    public static short[] resampleAndRemap(short[] src,
                                           int srcFrames,
                                           int srcChannels,
                                           int srcRate,
                                           int dstChannels,
                                           int dstRate) {
        if (srcFrames <= 0 || srcChannels <= 0 || dstChannels <= 0 || srcRate <= 0 || dstRate <= 0) {
            return new short[0];
        }
        if (srcChannels == dstChannels && srcRate == dstRate) {
            return Arrays.copyOf(src, srcFrames * srcChannels);
        }
        int dstFrames = srcRate == dstRate
                ? srcFrames
                : Math.max(1, (int) Math.round((double) srcFrames * dstRate / srcRate));
        short[] out = new short[dstFrames * dstChannels];
        double step = (double) srcRate / dstRate;

        for (int df = 0; df < dstFrames; df++) {
            double srcPos = df * step;
            int i0 = Math.min(srcFrames - 1, (int) Math.floor(srcPos));
            int i1 = Math.min(srcFrames - 1, i0 + 1);
            double frac = srcPos - i0;

            if (dstChannels == 1) {
                float s0 = monoSample(src, i0, srcChannels);
                float s1 = monoSample(src, i1, srcChannels);
                out[df] = clampPcm16((float) (s0 + (s1 - s0) * frac));
            } else {
                float l0 = channelSample(src, i0, srcChannels, 0);
                float l1 = channelSample(src, i1, srcChannels, 0);
                float r0 = channelSample(src, i0, srcChannels, srcChannels > 1 ? 1 : 0);
                float r1 = channelSample(src, i1, srcChannels, srcChannels > 1 ? 1 : 0);
                out[df * 2] = clampPcm16((float) (l0 + (l1 - l0) * frac));
                out[df * 2 + 1] = clampPcm16((float) (r0 + (r1 - r0) * frac));
            }
        }
        return out;
    }

    private static float monoSample(short[] src, int frame, int channels) {
        int base = frame * channels;
        if (channels == 1) {
            return src[base];
        }
        float sum = 0f;
        for (int c = 0; c < channels; c++) {
            sum += src[base + c];
        }
        return sum / channels;
    }

    private static float channelSample(short[] src, int frame, int channels, int ch) {
        return src[frame * channels + Math.min(ch, channels - 1)];
    }
}
