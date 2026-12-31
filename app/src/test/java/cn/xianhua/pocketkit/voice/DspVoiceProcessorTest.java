package cn.xianhua.pocketkit.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/** Pure-Java JUnit 4 tests for {@link DspVoiceProcessor} and {@link VoiceProcessor.Params}. */
public final class DspVoiceProcessorTest {

    private static float[] sineWave(int sampleRate, double seconds, double freqHz, float amplitude) {
        int count = (int) Math.round(sampleRate * seconds);
        float[] samples = new float[count];
        for (int i = 0; i < count; i++) {
            samples[i] = (float) (amplitude * Math.sin(2.0 * Math.PI * freqHz * i / sampleRate));
        }
        return samples;
    }

    private static double zeroCrossingFreq(float[] x, int rate) {
        int margin = rate / 4;
        int crossings = 0;
        for (int i = margin + 1; i < x.length - margin; i++) {
            if (x[i - 1] <= 0f && x[i] > 0f) {
                crossings++;
            }
        }
        return crossings / (double) (x.length - 2 * margin) * rate;
    }

    private static double rms(float[] x) {
        double sum = 0.0;
        for (float v : x) {
            sum += (double) v * v;
        }
        return Math.sqrt(sum / Math.max(1, x.length));
    }

    @Test
    public void outputSampleRatePreservesInputRate() {
        VoiceProcessor dsp = new DspVoiceProcessor();
        assertEquals(8000, dsp.outputSampleRate(8000));
        assertEquals(24000, dsp.outputSampleRate(24000));
        assertEquals(48000, dsp.outputSampleRate(48000));
    }

    @Test
    public void originalIdentityPreservesLengthAndPitch() throws Exception {
        int rate = 24000;
        float[] input = sineWave(rate, 2.0, 220.0, 0.25f);
        VoiceProcessor dsp = new DspVoiceProcessor();

        float[] out = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1f), () -> false);

        assertEquals(input.length, out.length);
        assertEquals(220.0, zeroCrossingFreq(out, rate), 2.0);
        for (int i = 0; i < input.length; i++) {
            assertEquals(input[i], out[i], 1e-6f);
        }
    }

    @Test
    public void pitchShiftPreservesDurationAndChangesFrequency() throws Exception {
        int rate = 24000;
        float[] input = sineWave(rate, 2.0, 220.0, 0.25f);
        VoiceProcessor dsp = new DspVoiceProcessor();

        float[] up = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 7f, 1f), () -> false);
        assertEquals(input.length, up.length);
        assertTrue("Expected higher pitch, got " + zeroCrossingFreq(up, rate),
                zeroCrossingFreq(up, rate) > 280.0);

        float[] down = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, -5f, 1f), () -> false);
        assertEquals(input.length, down.length);
        assertTrue("Expected lower pitch, got " + zeroCrossingFreq(down, rate),
                zeroCrossingFreq(down, rate) < 180.0);
    }

    @Test
    public void wsolaSpeedChangesDurationWhilePreservingPitch() throws Exception {
        int rate = 24000;
        float[] input = sineWave(rate, 2.0, 220.0, 0.25f);
        VoiceProcessor dsp = new DspVoiceProcessor();

        float[] fast = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1.25f), () -> false);
        assertEquals(Math.round(input.length / 1.25f), fast.length);
        assertEquals(220.0, zeroCrossingFreq(fast, rate), 12.0);

        float[] slow = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 0.8f), () -> false);
        assertEquals(Math.round(input.length / 0.8f), slow.length);
        assertEquals(220.0, zeroCrossingFreq(slow, rate), 12.0);
    }

    @Test
    public void allPresetsProduceFiniteBoundedSamples() throws Exception {
        int rate = 24000;
        float[] input = sineWave(rate, 1.0, 220.0, 0.25f);
        VoiceProcessor dsp = new DspVoiceProcessor();

        for (VoiceProcessor.Preset preset : VoiceProcessor.Preset.values()) {
            float[] out = dsp.process(input, rate,
                    new VoiceProcessor.Params(preset, 0f, 1f), () -> false);
            assertEquals(input.length, out.length);
            for (float value : out) {
                assertTrue("Sample must be finite for " + preset, Float.isFinite(value));
                assertTrue("Sample must be in [-1, 1] for " + preset, Math.abs(value) <= 1.0001f);
            }
        }
    }

    @Test
    public void filtersDifferentiateClearDeepAndRobotPresets() throws Exception {
        int rate = 24000;
        // High-frequency tone (4 kHz) is emphasized by CLEAR high-pass and attenuated by DEEP low-pass.
        float[] highTone = sineWave(rate, 0.5, 4000.0, 0.25f);
        VoiceProcessor dsp = new DspVoiceProcessor();

        float[] clearOut = dsp.process(highTone, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.CLEAR, 0f, 1f), () -> false);
        float[] deepOut = dsp.process(highTone, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.DEEP, 0f, 1f), () -> false);
        assertTrue("CLEAR should retain more high-frequency energy than DEEP",
                rms(clearOut) > rms(deepOut));

        // ROBOT applies 72 Hz amplitude modulation to a steady signal.
        float[] dc = new float[rate / 2];
        java.util.Arrays.fill(dc, 0.5f);
        float[] robotOut = dsp.process(dc, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ROBOT, 0f, 1f), () -> false);
        float min = Float.MAX_VALUE;
        float max = -Float.MAX_VALUE;
        for (float v : robotOut) {
            if (v < min) min = v;
            if (v > max) max = v;
        }
        assertTrue("ROBOT modulation should swing amplitude", (max - min) > 0.5f);
    }

    @Test
    public void sanitizeAndNormalizeClampsNonFiniteAndLimitsPeakTo098() throws Exception {
        int rate = 16000;
        float[] hot = new float[rate / 4];
        for (int i = 0; i < hot.length; i++) {
            hot[i] = (float) (2.5 * Math.sin(2.0 * Math.PI * 300.0 * i / rate));
        }
        hot[10] = Float.NaN;
        hot[11] = Float.POSITIVE_INFINITY;
        hot[12] = Float.NEGATIVE_INFINITY;

        VoiceProcessor dsp = new DspVoiceProcessor();
        float[] out = dsp.process(hot, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1f), () -> false);

        assertEquals(0f, out[10], 1e-6f);
        assertEquals(0f, out[11], 1e-6f);
        assertEquals(0f, out[12], 1e-6f);

        float peak = 0f;
        for (float v : out) {
            assertTrue(Float.isFinite(v));
            peak = Math.max(peak, Math.abs(v));
        }
        assertEquals(0.98f, peak, 1e-4f);
    }

    @Test
    public void resampleAndTimeStretchHandleShortAndSingleSampleInputs() throws Exception {
        float[] single = new float[]{0.42f};
        float[] stretchedSingle = DspVoiceProcessor.resample(single, 8, () -> false);
        assertEquals(8, stretchedSingle.length);
        for (float v : stretchedSingle) {
            assertEquals(0.42f, v, 1e-6f);
        }

        // Shorter than 2 * window falls back cleanly to linear resampling without crashing.
        float[] tiny = new float[64];
        for (int i = 0; i < tiny.length; i++) tiny[i] = i / 64f;
        float[] tinyOut = DspVoiceProcessor.timeStretch(tiny, 96, 16000, () -> false);
        assertEquals(96, tinyOut.length);
        assertEquals(0f, tinyOut[0], 1e-5f);
        assertEquals(63 / 64f, tinyOut[95], 1e-5f);
    }

    @Test
    public void cancellationAbortsProcessing() {
        int rate = 24000;
        float[] input = sineWave(rate, 1.0, 220.0, 0.25f);
        VoiceProcessor dsp = new DspVoiceProcessor();
        try {
            dsp.process(input, rate,
                    new VoiceProcessor.Params(VoiceProcessor.Preset.CLEAR, 0f, 1f), () -> true);
            fail("Expected CancelledException");
        } catch (VoiceProcessor.CancelledException expected) {
            // Expected.
        } catch (Exception other) {
            fail("Unexpected exception type: " + other);
        }
    }

    @Test
    public void paramsAndProcessValidateBounds() {
        try {
            new VoiceProcessor.Params(null, 0f, 1f);
            fail("Expected IllegalArgumentException for null preset");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 9f, 1f);
            fail("Expected IllegalArgumentException for pitch > 8");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, Float.NaN, 1f);
            fail("Expected IllegalArgumentException for NaN pitch");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 0.5f);
            fail("Expected IllegalArgumentException for speed < 0.75");
        } catch (IllegalArgumentException expected) {
        }

        VoiceProcessor dsp = new DspVoiceProcessor();
        VoiceProcessor.Params ok = new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1f);
        try {
            dsp.process(new float[0], 24000, ok, () -> false);
            fail("Expected IllegalArgumentException for empty audio");
        } catch (IllegalArgumentException expected) {
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }
        try {
            dsp.process(new float[]{0.1f}, 4000, ok, () -> false);
            fail("Expected IllegalArgumentException for sampleRate < 8000");
        } catch (IllegalArgumentException expected) {
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }
        try {
            dsp.process(new float[]{0.1f}, 96000, ok, () -> false);
            fail("Expected IllegalArgumentException for sampleRate > 48000");
        } catch (IllegalArgumentException expected) {
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }
    }

    @Test
    public void fadeGainAndPeakNormalizeMath() {
        // Verify linear fade-in/fade-out envelope, dB-to-linear gain, and target peak normalization.
        int n = 100;
        float[] samples = new float[n];
        java.util.Arrays.fill(samples, 0.5f);

        int fadeLen = 10;
        for (int i = 0; i < fadeLen; i++) {
            float env = i / (float) fadeLen;
            samples[i] *= env;
            samples[n - 1 - i] *= env;
        }
        assertEquals(0f, samples[0], 1e-6f);
        assertEquals(0.25f, samples[5], 1e-6f);
        assertEquals(0.5f, samples[50], 1e-6f);
        assertEquals(0f, samples[n - 1], 1e-6f);

        // +6 dB is approximately 2x linear gain; normalize back to 0.98 peak.
        float gainDb = 6.0206f;
        float linearGain = (float) Math.pow(10.0, gainDb / 20.0);
        assertEquals(2.0f, linearGain, 1e-3f);

        float peak = 0f;
        for (int i = 0; i < n; i++) {
            samples[i] *= linearGain;
            peak = Math.max(peak, Math.abs(samples[i]));
        }
        assertEquals(1.0f, peak, 1e-3f);
        float normScale = peak > 0.98f ? 0.98f / peak : 1f;
        float newPeak = 0f;
        for (int i = 0; i < n; i++) {
            samples[i] *= normScale;
            newPeak = Math.max(newPeak, Math.abs(samples[i]));
        }
        assertEquals(0.98f, newPeak, 1e-5f);
    }
}
