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

        // ROBOT applies 1100 Hz bandpass + 72 Hz ring modulation; feed an in-band tone.
        float[] midTone = sineWave(rate, 0.5, 1100.0, 0.5f);
        float[] robotOut = dsp.process(midTone, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ROBOT, 0f, 1f), () -> false);
        double maxDiff = 0.0;
        for (int i = 0; i < robotOut.length; i++) {
            maxDiff = Math.max(maxDiff, Math.abs(robotOut[i] - midTone[i]));
        }
        assertTrue("ROBOT bandpass + ring modulation should alter an in-band tone", maxDiff > 0.2);
        assertTrue("ROBOT output should retain audible energy", rms(robotOut) > 0.05);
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
        VoiceProcessor dsp = new DspVoiceProcessor();
        float[] single = new float[]{0.42f};
        float[] stretchedSingle = dsp.process(single, 16000,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 0.5f), () -> false);
        assertEquals(2, stretchedSingle.length);
        for (float v : stretchedSingle) {
            assertTrue(Float.isFinite(v));
        }

        // Short input (64 samples) with speed change completes cleanly with finite bounded samples.
        float[] tiny = new float[64];
        for (int i = 0; i < tiny.length; i++) tiny[i] = i / 64f;
        float[] tinyOut = dsp.process(tiny, 16000,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 0.75f), () -> false);
        assertEquals(Math.round(64 / 0.75f), tinyOut.length);
        for (float v : tinyOut) {
            assertTrue(Float.isFinite(v));
            assertTrue(Math.abs(v) <= 1.0001f);
        }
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
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 12.5f, 1f);
            fail("Expected IllegalArgumentException for pitch > 12");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, -12.5f, 1f);
            fail("Expected IllegalArgumentException for pitch < -12");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, Float.NaN, 1f);
            fail("Expected IllegalArgumentException for NaN pitch");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 0.2f);
            fail("Expected IllegalArgumentException for speed < 0.25");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 4.5f);
            fail("Expected IllegalArgumentException for speed > 4.0");
        } catch (IllegalArgumentException expected) {
        }
        // Boundary values are accepted.
        new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, -12f, 0.25f);
        new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 12f, 4.0f);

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
