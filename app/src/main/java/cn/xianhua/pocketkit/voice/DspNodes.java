package cn.xianhua.pocketkit.voice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Modular pure-Java streaming DSP nodes: biquad EQ filters, dB gain, linear/equal-power fades,
 * soft clipping, stereo feedback reverb, LFO chorus, and metallic ring modulation.
 */
public final class DspNodes {
    public static final float MIN_GAIN_DB = -24f;
    public static final float MAX_GAIN_DB = 24f;

    private DspNodes() {}

    public enum FadeCurve {
        LINEAR("线性"),
        EQUAL_POWER("等功率");

        private final String label;
        FadeCurve(String label) { this.label = label; }
        public String label() { return label; }
    }

    /** Master post-processing DSP settings applied after preset effects. */
    public static final class MasterSettings {
        public final float gainDb;
        public final float fadeInSeconds;
        public final float fadeOutSeconds;
        public final FadeCurve fadeCurve;
        public final boolean normalizePeak;

        public MasterSettings(float gainDb, float fadeInSeconds, float fadeOutSeconds,
                              FadeCurve fadeCurve, boolean normalizePeak) {
            this.gainDb = clamp(Float.isFinite(gainDb) ? gainDb : 0f, MIN_GAIN_DB, MAX_GAIN_DB);
            this.fadeInSeconds = Math.max(0f, Float.isFinite(fadeInSeconds) ? fadeInSeconds : 0f);
            this.fadeOutSeconds = Math.max(0f, Float.isFinite(fadeOutSeconds) ? fadeOutSeconds : 0f);
            this.fadeCurve = fadeCurve == null ? FadeCurve.EQUAL_POWER : fadeCurve;
            this.normalizePeak = normalizePeak;
        }

        public static MasterSettings neutral() {
            return new MasterSettings(0f, 0f, 0f, FadeCurve.EQUAL_POWER, false);
        }
    }

    /** Composes an ordered chain of streaming {@link DspNode}s. */
    public static final class DspChain implements DspNode {
        private final List<DspNode> nodes = new ArrayList<>();

        public DspChain add(DspNode node) {
            if (node != null) nodes.add(node);
            return this;
        }

        public int size() { return nodes.size(); }

        @Override
        public void configure(int sampleRate, int channels) {
            for (DspNode node : nodes) node.configure(sampleRate, channels);
        }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            for (DspNode node : nodes) node.process(interleaved, frames, startFrame, totalFrames);
        }
    }

    /** Decibel volume gain node (-24 dB to +24 dB). */
    public static final class GainNode implements DspNode {
        private final float linearGain;
        private int channels = 1;

        public GainNode(float gainDb) {
            float clamped = clamp(Float.isFinite(gainDb) ? gainDb : 0f, MIN_GAIN_DB, MAX_GAIN_DB);
            this.linearGain = (float) Math.pow(10.0, clamped / 20.0);
        }

        public static GainNode fromLinear(float linearGain) {
            return new GainNode(linearGain <= 0f ? MIN_GAIN_DB : (float) (20.0 * Math.log10(linearGain)));
        }

        public float linearGain() { return linearGain; }

        @Override public void configure(int sampleRate, int channels) { this.channels = Math.max(1, channels); }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            if (Math.abs(linearGain - 1f) < 1e-6f) return;
            int limit = Math.min(interleaved.length, frames * channels);
            for (int i = 0; i < limit; i++) {
                interleaved[i] *= linearGain;
            }
        }
    }

    /** Exact linear multiplier node (used for peak normalization without dB clamping). */
    public static final class LinearScaleNode implements DspNode {
        private final float scale;
        private int channels = 1;

        public LinearScaleNode(float scale) {
            this.scale = Float.isFinite(scale) && scale >= 0f ? scale : 1f;
        }

        @Override public void configure(int sampleRate, int channels) { this.channels = Math.max(1, channels); }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            if (Math.abs(scale - 1f) < 1e-6f) return;
            int limit = Math.min(interleaved.length, frames * channels);
            for (int i = 0; i < limit; i++) interleaved[i] *= scale;
        }
    }

    /** Linear and equal-power fade-in and fade-out node. */
    public static final class FadeNode implements DspNode {
        private final float fadeInSeconds;
        private final float fadeOutSeconds;
        private final FadeCurve curve;
        private int sampleRate = 48000;
        private int channels = 1;

        public FadeNode(float fadeInSeconds, float fadeOutSeconds, FadeCurve curve) {
            this.fadeInSeconds = Math.max(0f, Float.isFinite(fadeInSeconds) ? fadeInSeconds : 0f);
            this.fadeOutSeconds = Math.max(0f, Float.isFinite(fadeOutSeconds) ? fadeOutSeconds : 0f);
            this.curve = curve == null ? FadeCurve.EQUAL_POWER : curve;
        }

        @Override
        public void configure(int sampleRate, int channels) {
            this.sampleRate = Math.max(1, sampleRate);
            this.channels = Math.max(1, channels);
        }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            if (fadeInSeconds <= 0f && fadeOutSeconds <= 0f) return;
            long fadeInFrames = Math.round(fadeInSeconds * sampleRate);
            long fadeOutFrames = Math.round(fadeOutSeconds * sampleRate);
            if (totalFrames > 0) {
                fadeInFrames = Math.min(fadeInFrames, totalFrames);
                fadeOutFrames = Math.min(fadeOutFrames, totalFrames);
            }
            for (int f = 0; f < frames; f++) {
                long pos = startFrame + f;
                float gain = 1f;
                if (fadeInFrames > 0 && pos < fadeInFrames) {
                    float t = pos / (float) fadeInFrames;
                    gain *= curveGain(t, curve);
                }
                if (fadeOutFrames > 0 && totalFrames > 0 && pos >= totalFrames - fadeOutFrames) {
                    long rem = totalFrames - 1 - pos;
                    float t = Math.max(0f, rem / (float) fadeOutFrames);
                    gain *= curveGain(t, curve);
                }
                if (gain < 1f) {
                    int base = f * channels;
                    for (int c = 0; c < channels; c++) interleaved[base + c] *= gain;
                }
            }
        }

        public static float curveGain(float t, FadeCurve curve) {
            float clamped = clamp(t, 0f, 1f);
            if (curve == FadeCurve.EQUAL_POWER) {
                return (float) Math.sin(clamped * (Math.PI * 0.5));
            }
            return clamped;
        }
    }

    /** Safe soft-clipping and NaN/Inf sanitization node ensuring finite output within [-1, 1]. */
    public static final class SoftClipNode implements DspNode {
        private static final float THRESHOLD = 0.90f;
        private static final float HEADROOM = 1.0f - THRESHOLD;
        private int channels = 1;

        @Override public void configure(int sampleRate, int channels) { this.channels = Math.max(1, channels); }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            int limit = Math.min(interleaved.length, frames * channels);
            for (int i = 0; i < limit; i++) {
                float x = interleaved[i];
                if (!Float.isFinite(x)) {
                    interleaved[i] = 0f;
                } else {
                    float abs = Math.abs(x);
                    if (abs > THRESHOLD) {
                        float excess = (abs - THRESHOLD) / HEADROOM;
                        float shaped = THRESHOLD + HEADROOM * (float) Math.tanh(excess);
                        interleaved[i] = Math.copySign(Math.min(1f, shaped), x);
                    }
                }
            }
        }
    }

    /** RBJ Audio EQ Cookbook stereo/mono biquad IIR filter. */
    public static final class BiquadNode implements DspNode {
        public enum Type { LOWPASS, HIGHPASS, BANDPASS, PEAKING, LOWSHELF, HIGHSHELF }

        private final Type type;
        private final float freqHz;
        private final float q;
        private final float gainDb;
        private int channels = 1;
        private double b0, b1, b2, a1, a2;
        private double[] z1 = new double[2];
        private double[] z2 = new double[2];

        public BiquadNode(Type type, float freqHz, float q, float gainDb) {
            this.type = type;
            this.freqHz = freqHz;
            this.q = Math.max(0.1f, q);
            this.gainDb = gainDb;
        }

        @Override
        public void configure(int sampleRate, int channels) {
            this.channels = Math.max(1, channels);
            if (z1.length < this.channels) {
                z1 = new double[this.channels];
                z2 = new double[this.channels];
            } else {
                Arrays.fill(z1, 0.0);
                Arrays.fill(z2, 0.0);
            }
            double nyquist = sampleRate * 0.48;
            double f = Math.max(20.0, Math.min(nyquist, freqHz));
            double w0 = 2.0 * Math.PI * f / sampleRate;
            double cosW0 = Math.cos(w0);
            double sinW0 = Math.sin(w0);
            double alpha = sinW0 / (2.0 * q);
            double A = Math.pow(10.0, gainDb / 40.0);

            double nb0, nb1, nb2, na0, na1, na2;
            switch (type) {
                case LOWPASS:
                    nb0 = (1.0 - cosW0) * 0.5;
                    nb1 = 1.0 - cosW0;
                    nb2 = (1.0 - cosW0) * 0.5;
                    na0 = 1.0 + alpha;
                    na1 = -2.0 * cosW0;
                    na2 = 1.0 - alpha;
                    break;
                case HIGHPASS:
                    nb0 = (1.0 + cosW0) * 0.5;
                    nb1 = -(1.0 + cosW0);
                    nb2 = (1.0 + cosW0) * 0.5;
                    na0 = 1.0 + alpha;
                    na1 = -2.0 * cosW0;
                    na2 = 1.0 - alpha;
                    break;
                case BANDPASS:
                    nb0 = alpha;
                    nb1 = 0.0;
                    nb2 = -alpha;
                    na0 = 1.0 + alpha;
                    na1 = -2.0 * cosW0;
                    na2 = 1.0 - alpha;
                    break;
                case PEAKING:
                    nb0 = 1.0 + alpha * A;
                    nb1 = -2.0 * cosW0;
                    nb2 = 1.0 - alpha * A;
                    na0 = 1.0 + alpha / A;
                    na1 = -2.0 * cosW0;
                    na2 = 1.0 - alpha / A;
                    break;
                case LOWSHELF: {
                    double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;
                    nb0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha);
                    nb1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0);
                    nb2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha);
                    na0 = (A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha;
                    na1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0);
                    na2 = (A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha;
                    break;
                }
                case HIGHSHELF: {
                    double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;
                    nb0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha);
                    nb1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0);
                    nb2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha);
                    na0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha;
                    na1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0);
                    na2 = (A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha;
                    break;
                }
                default:
                    nb0 = 1; nb1 = 0; nb2 = 0; na0 = 1; na1 = 0; na2 = 0;
            }
            this.b0 = nb0 / na0;
            this.b1 = nb1 / na0;
            this.b2 = nb2 / na0;
            this.a1 = na1 / na0;
            this.a2 = na2 / na0;
        }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            for (int f = 0; f < frames; f++) {
                int base = f * channels;
                for (int c = 0; c < channels; c++) {
                    double x = interleaved[base + c];
                    double y = b0 * x + z1[c];
                    z1[c] = b1 * x - a1 * y + z2[c];
                    z2[c] = b2 * x - a2 * y;
                    interleaved[base + c] = (float) y;
                }
            }
        }
    }

    /** Stereo/mono ring modulator with short metallic comb delay for Robot preset. */
    public static final class RingModNode implements DspNode {
        private final double carrierHz;
        private final float wetMix;
        private int sampleRate = 48000;
        private int channels = 1;
        private double phase;
        private float[][] combBuf;
        private int combPos;
        private int combLen;

        public RingModNode(double carrierHz, float wetMix) {
            this.carrierHz = carrierHz;
            this.wetMix = clamp(wetMix, 0f, 1f);
        }

        @Override
        public void configure(int sampleRate, int channels) {
            this.sampleRate = Math.max(8000, sampleRate);
            this.channels = Math.max(1, channels);
            this.phase = 0.0;
            this.combLen = Math.max(16, (int) Math.round(this.sampleRate * 0.011)); // ~11 ms metallic resonance
            this.combBuf = new float[this.channels][combLen];
            this.combPos = 0;
        }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            double step = 2.0 * Math.PI * carrierHz / sampleRate;
            for (int f = 0; f < frames; f++) {
                float mod = (float) Math.sin(phase);
                phase += step;
                if (phase >= Math.PI * 2.0) phase -= Math.PI * 2.0;
                int base = f * channels;
                for (int c = 0; c < channels; c++) {
                    float dry = interleaved[base + c];
                    float delayed = combBuf[c][combPos];
                    float ring = dry * (0.20f + 0.80f * mod);
                    float metallic = ring + 0.35f * delayed;
                    combBuf[c][combPos] = ring + 0.32f * delayed;
                    interleaved[base + c] = dry * (1f - wetMix) + metallic * wetMix;
                }
                combPos = (combPos + 1) % combLen;
            }
        }
    }

    /** Multi-tap stereo feedback delay & Schroeder reverb node for Echo/Reverb preset. */
    public static final class DelayReverbNode implements DspNode {
        private static final float[] COMB_MS = { 29.7f, 37.1f, 41.1f, 43.7f };
        private static final float ECHO_MS = 185f;
        private final float wetMix;
        private final float feedback;
        private int channels = 1;
        private float[][][] combs;
        private int[][] combIdx;
        private float[][] echoBuf;
        private int[] echoIdx;
        private float[] dampState;

        public DelayReverbNode(float wetMix, float feedback) {
            this.wetMix = clamp(wetMix, 0f, 0.9f);
            this.feedback = clamp(feedback, 0f, 0.75f);
        }

        @Override
        public void configure(int sampleRate, int channels) {
            this.channels = Math.max(1, channels);
            this.combs = new float[this.channels][COMB_MS.length][];
            this.combIdx = new int[this.channels][COMB_MS.length];
            this.echoBuf = new float[this.channels][];
            this.echoIdx = new int[this.channels];
            this.dampState = new float[this.channels];
            for (int c = 0; c < this.channels; c++) {
                int stereoOffset = c * 23; // decorrelate L/R for natural stereo width
                for (int k = 0; k < COMB_MS.length; k++) {
                    int len = Math.max(32, Math.round(sampleRate * COMB_MS[k] / 1000f) + stereoOffset);
                    combs[c][k] = new float[len];
                }
                int echoLen = Math.max(64, Math.round(sampleRate * ECHO_MS / 1000f) + c * 79);
                echoBuf[c] = new float[echoLen];
            }
        }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            for (int f = 0; f < frames; f++) {
                int base = f * channels;
                for (int c = 0; c < channels; c++) {
                    float dry = interleaved[base + c];
                    float combSum = 0f;
                    for (int k = 0; k < COMB_MS.length; k++) {
                        float[] line = combs[c][k];
                        int idx = combIdx[c][k];
                        float delayed = line[idx];
                        combSum += delayed;
                        // Simple one-pole high-frequency damping in feedback loop
                        dampState[c] = dampState[c] * 0.25f + delayed * 0.75f;
                        line[idx] = dry + dampState[c] * feedback;
                        combIdx[c][k] = (idx + 1) % line.length;
                    }
                    combSum *= 0.25f;

                    float[] eLine = echoBuf[c];
                    int eIdx = echoIdx[c];
                    float echoOut = eLine[eIdx];
                    eLine[eIdx] = dry + echoOut * (feedback * 0.55f);
                    echoIdx[c] = (eIdx + 1) % eLine.length;

                    float wet = 0.65f * combSum + 0.35f * echoOut;
                    interleaved[base + c] = dry * (1f - wetMix * 0.45f) + wet * wetMix;
                }
            }
        }
    }

    /** Quadrature LFO-modulated fractional delay stereo chorus node. */
    public static final class ChorusNode implements DspNode {
        private final float lfoRateHz;
        private final float baseDelayMs;
        private final float depthMs;
        private final float wetMix;
        private int sampleRate = 48000;
        private int channels = 1;
        private float[][] delayBuf;
        private int writePos;
        private int bufLen;
        private double lfoPhase;

        public ChorusNode(float lfoRateHz, float baseDelayMs, float depthMs, float wetMix) {
            this.lfoRateHz = lfoRateHz;
            this.baseDelayMs = baseDelayMs;
            this.depthMs = depthMs;
            this.wetMix = clamp(wetMix, 0f, 0.85f);
        }

        @Override
        public void configure(int sampleRate, int channels) {
            this.sampleRate = Math.max(8000, sampleRate);
            this.channels = Math.max(1, channels);
            this.bufLen = Math.max(128, (int) Math.ceil(this.sampleRate * (baseDelayMs + depthMs + 5f) / 1000f));
            this.delayBuf = new float[this.channels][bufLen];
            this.writePos = 0;
            this.lfoPhase = 0.0;
        }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            double lfoStep = 2.0 * Math.PI * lfoRateHz / sampleRate;
            double baseSamples = sampleRate * baseDelayMs / 1000.0;
            double depthSamples = sampleRate * depthMs / 1000.0;
            for (int f = 0; f < frames; f++) {
                int base = f * channels;
                for (int c = 0; c < channels; c++) {
                    float dry = interleaved[base + c];
                    float[] buf = delayBuf[c];
                    buf[writePos] = dry;

                    // Quadrature LFO phase offset between L and R creates wide stereo chorus
                    double phaseOffset = c * (Math.PI * 0.5);
                    double delay = baseSamples + depthSamples * Math.sin(lfoPhase + phaseOffset);
                    double readIdx = writePos - delay;
                    while (readIdx < 0) readIdx += bufLen;
                    int i0 = ((int) readIdx) % bufLen;
                    int i1 = (i0 + 1) % bufLen;
                    float frac = (float) (readIdx - Math.floor(readIdx));
                    float wet = buf[i0] + (buf[i1] - buf[i0]) * frac;

                    interleaved[base + c] = dry * (1f - wetMix * 0.35f) + wet * wetMix;
                }
                writePos = (writePos + 1) % bufLen;
                lfoPhase += lfoStep;
                if (lfoPhase >= Math.PI * 2.0) lfoPhase -= Math.PI * 2.0;
            }
        }
    }

    /** Gentle waveshaping saturation for Radio/Telephone preset. */
    public static final class DriveNode implements DspNode {
        private final float drive;
        private int channels = 1;

        public DriveNode(float drive) {
            this.drive = Math.max(1f, drive);
        }

        @Override public void configure(int sampleRate, int channels) { this.channels = Math.max(1, channels); }

        @Override
        public void process(float[] interleaved, int frames, long startFrame, long totalFrames) {
            float norm = 1f / (float) Math.tanh(drive);
            int limit = Math.min(interleaved.length, frames * channels);
            for (int i = 0; i < limit; i++) {
                interleaved[i] = (float) Math.tanh(interleaved[i] * drive) * norm;
            }
        }
    }

    static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
