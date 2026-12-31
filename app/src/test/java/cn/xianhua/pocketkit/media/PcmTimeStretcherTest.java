package cn.xianhua.pocketkit.media;

import org.junit.Test;

import cn.xianhua.pocketkit.media.video.PcmTimeStretcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PcmTimeStretcherTest {

    @Test
    public void passthroughAt1xPreservesExactSamples() throws Exception {
        int frames = 4410;
        short[] pcm = sineWave(44100, 2, frames, 440.0);
        PcmTimeStretcher stretcher = new PcmTimeStretcher(44100, 2, 1.0f);
        stretcher.feed(pcm, 0, frames, new Cancel());
        stretcher.flush(new Cancel());

        assertEquals(frames, stretcher.availableOutputFrames());
        short[] out = new short[frames * 2];
        assertEquals(frames, stretcher.drain(out, 0, frames));
        assertEquals(pcm[100], out[100]);
    }

    @Test
    public void doubleSpeedHalvesDurationAndHalfSpeedDoublesDuration() throws Exception {
        int sampleRate = 44100;
        int frames = sampleRate; // 1.0 second
        short[] mono = sineWave(sampleRate, 1, frames, 440.0);

        PcmTimeStretcher fast = new PcmTimeStretcher(sampleRate, 1, 2.0f);
        fast.feed(mono, 0, frames, new Cancel());
        fast.flush(new Cancel());
        int fastFrames = fast.availableOutputFrames();
        // Expect ~0.5s (22050 frames) within 10% tolerance for edge windows
        assertTrue("2x frames=" + fastFrames, fastFrames > 19500 && fastFrames < 24500);

        short[] stereo = sineWave(sampleRate, 2, frames, 330.0);
        PcmTimeStretcher slow = new PcmTimeStretcher(sampleRate, 2, 0.5f);
        slow.feed(stereo, 0, frames, new Cancel());
        slow.flush(new Cancel());
        int slowFrames = slow.availableOutputFrames();
        // Expect ~2.0s (88200 frames) within 10% tolerance for edge windows
        assertTrue("0.5x frames=" + slowFrames, slowFrames > 80000 && slowFrames < 96000);
    }

    private static short[] sineWave(int sampleRate, int channels, int frames, double freqHz) {
        short[] pcm = new short[frames * channels];
        for (int f = 0; f < frames; f++) {
            short v = (short) Math.round(Math.sin(2.0 * Math.PI * freqHz * f / sampleRate) * 16000.0);
            for (int c = 0; c < channels; c++) {
                pcm[f * channels + c] = v;
            }
        }
        return pcm;
    }
}
