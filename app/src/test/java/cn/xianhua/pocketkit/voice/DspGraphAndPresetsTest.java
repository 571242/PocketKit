package cn.xianhua.pocketkit.voice;

import org.junit.Test;

import static org.junit.Assert.*;

public class DspGraphAndPresetsTest {

    @Test
    public void allEightPresetsProduceFiniteNonClippingAudio() throws Exception {
        int rate = 24000;
        float[] input = sine(rate, 1.5, 220.0, 0.35f);
        DspVoiceProcessor dsp = new DspVoiceProcessor();
        assertEquals(8, VoiceProcessor.Preset.values().length);

        for (VoiceProcessor.Preset preset : VoiceProcessor.Preset.values()) {
            float[] out = dsp.process(input, rate, new VoiceProcessor.Params(preset, 0f, 1.0f), () -> false);
            assertEquals("Length mismatch for " + preset, input.length, out.length);
            float peak = 0f;
            for (float v : out) {
                assertTrue("Non-finite sample for " + preset, Float.isFinite(v));
                assertTrue("Clipped sample for " + preset + ": " + v, Math.abs(v) <= 1.0001f);
                peak = Math.max(peak, Math.abs(v));
            }
            assertTrue("Silent output for " + preset, peak > 0.02f);
        }
    }

    @Test
    public void paramsValidateExpandedPitchAndSpeedBounds() {
        new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, -12.0f, 0.25f);
        new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 12.0f, 4.0f);
        new VoiceProcessor.Params(VoiceProcessor.Preset.CHIPMUNK, 3.5f, 1.35f);

        assertThrows(IllegalArgumentException.class,
                () -> new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, -12.5f, 1.0f));
        assertThrows(IllegalArgumentException.class,
                () -> new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 12.5f, 1.0f));
        assertThrows(IllegalArgumentException.class,
                () -> new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 0.20f));
        assertThrows(IllegalArgumentException.class,
                () -> new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 4.10f));
    }

    @Test
    public void wsolaFractionalPitchAndExtremeSpeedBounds() throws Exception {
        int rate = 24000;
        float[] input = sine(rate, 2.0, 220.0, 0.3f);
        DspVoiceProcessor dsp = new DspVoiceProcessor();

        float[] halfOctaveUp = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 6.5f, 1.0f), () -> false);
        assertEquals(input.length, halfOctaveUp.length);
        assertTrue(zeroCrossingHz(halfOctaveUp, rate) > 290.0);

        float[] ultraFast = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 4.0f), () -> false);
        assertEquals(Math.round(input.length / 4.0), ultraFast.length);

        float[] ultraSlow = dsp.process(input, rate,
                new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 0.25f), () -> false);
        assertEquals(Math.round(input.length / 0.25), ultraSlow.length);
    }

    @Test
    public void fadeNodeLinearAndEqualPowerCurves() {
        float[] lin = new float[1000];
        float[] eqp = new float[1000];
        for (int i = 0; i < 1000; i++) { lin[i] = 1f; eqp[i] = 1f; }

        DspNodes.FadeNode linFade = new DspNodes.FadeNode(0.1f, 0.1f, DspNodes.FadeCurve.LINEAR);
        linFade.configure(1000, 1);
        linFade.process(lin, 1000, 0, 1000);

        DspNodes.FadeNode eqpFade = new DspNodes.FadeNode(0.1f, 0.1f, DspNodes.FadeCurve.EQUAL_POWER);
        eqpFade.configure(1000, 1);
        eqpFade.process(eqp, 1000, 0, 1000);

        assertEquals(0f, lin[0], 1e-4f);
        assertEquals(0.5f, lin[50], 0.02f);
        assertEquals(1f, lin[500], 1e-4f);
        assertEquals(0f, lin[999], 0.02f);

        // Equal-power midpoint sin(pi/4) ~= 0.7071 > 0.5
        assertEquals(0.7071f, eqp[50], 0.02f);
        assertEquals(1f, eqp[500], 1e-4f);
    }

    @Test
    public void gainAndSoftClipSanitizeAndBoundOutput() {
        float[] buf = { 0.5f, -0.5f, 5.0f, Float.NaN, Float.POSITIVE_INFINITY, 0.2f };
        DspNodes.DspChain chain = new DspNodes.DspChain()
                .add(new DspNodes.GainNode(24f))
                .add(new DspNodes.SoftClipNode());
        chain.configure(48000, 2);
        chain.process(buf, 3, 0, 3);
        for (float v : buf) {
            assertTrue(Float.isFinite(v));
            assertTrue(Math.abs(v) <= 1.0f);
        }
        assertEquals(0f, buf[3], 1e-6f);
        assertEquals(0f, buf[4], 1e-6f);
    }

    @Test
    public void cancellationAbortsImmediately() {
        int rate = 24000;
        float[] input = sine(rate, 1.0, 220.0, 0.3f);
        DspVoiceProcessor dsp = new DspVoiceProcessor();
        assertThrows(VoiceProcessor.CancelledException.class, () ->
                dsp.process(input, rate, new VoiceProcessor.Params(VoiceProcessor.Preset.ECHO_REVERB, 0f, 1.0f), () -> true));
    }

    private static float[] sine(int rate, double seconds, double hz, float amp) {
        int n = (int) Math.round(rate * seconds);
        float[] out = new float[n];
        for (int i = 0; i < n; i++) out[i] = (float) (amp * Math.sin(2.0 * Math.PI * hz * i / rate));
        return out;
    }

    private static double zeroCrossingHz(float[] x, int rate) {
        int n = 0;
        int start = rate / 4;
        int end = x.length - rate / 4;
        for (int i = start + 1; i < end; i++) {
            if (x[i - 1] <= 0 && x[i] > 0) n++;
        }
        return n / (double) (end - start) * rate;
    }
}
