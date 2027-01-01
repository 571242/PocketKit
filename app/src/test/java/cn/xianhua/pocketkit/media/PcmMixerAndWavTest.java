package cn.xianhua.pocketkit.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class PcmMixerAndWavTest {

    private static final class ArrayPcmSource implements PcmMixer.PcmFrameSource {
        private final short[] samples;
        private final int channels;
        private int framePos;

        ArrayPcmSource(short[] samples, int channels) {
            this.samples = samples;
            this.channels = channels;
        }

        @Override
        public int readFrames(short[] dst, int maxFrames, Cancel cancel) throws IOException {
            if (cancel != null) {
                cancel.check();
            }
            int totalFrames = samples.length / channels;
            if (framePos >= totalFrames) {
                return -1;
            }
            int count = Math.min(maxFrames, totalFrames - framePos);
            System.arraycopy(samples, framePos * channels, dst, 0, count * channels);
            framePos += count;
            return count;
        }

        @Override
        public void rewind() {
            framePos = 0;
        }

        @Override
        public void close() {
        }
    }

    @Test
    public void mixChunkAppliesGainAndClampsSaturation() {
        short[] primary = {10_000, -10_000, 30_000, -30_000};
        short[] secondary = {4_000, -4_000, 20_000, -20_000};
        short[] out = new short[4];

        PcmMixer.mixChunk(primary, 4, secondary, 4, out, 4, 1, 1.0f, 0.5f);
        assertEquals(12_000, out[0]);
        assertEquals(-12_000, out[1]);
        assertEquals(Short.MAX_VALUE, out[2]); // 30000 + 10000 clamped
        assertEquals(Short.MIN_VALUE, out[3]); // -30000 - 10000 clamped
    }

    @Test
    public void streamMixSupportsOffsetLoopAndDurationTrim() throws IOException {
        // 8000 Hz mono, target duration 1.0 s = 8000 frames.
        // Primary: constant 1000 for 8000 frames.
        // Secondary (BGM): 4-frame repeating pattern [100, 200, 300, 400], offset 250 ms (= 2000 frames), loop = true.
        short[] primary = new short[8000];
        for (int i = 0; i < primary.length; i++) {
            primary[i] = 1000;
        }
        short[] bgm = {100, 200, 300, 400};

        PcmMixer.MixConfig config = new PcmMixer.MixConfig(
                PcmMixer.MixMode.MIX_BGM,
                1.0f,
                0.5f,
                250L,
                true,
                8_000,
                1,
                1_000_000L);

        List<Short> collected = new ArrayList<>(8000);
        long emitted = PcmMixer.streamMix(
                new ArrayPcmSource(primary, 1),
                new ArrayPcmSource(bgm, 1),
                config,
                512,
                new Cancel(),
                (pcm, frames, ch, ptsUs) -> {
                    for (int i = 0; i < frames * ch; i++) {
                        collected.add(pcm[i]);
                    }
                });

        assertEquals(8000L, emitted);
        assertEquals(8000, collected.size());
        // Before 2000 frames (250 ms offset): primary only = 1000.
        assertEquals(1000, collected.get(0).shortValue());
        assertEquals(1000, collected.get(1999).shortValue());
        // At 2000..2003: primary (1000) + 0.5 * [100, 200, 300, 400].
        assertEquals(1050, collected.get(2000).shortValue());
        assertEquals(1100, collected.get(2001).shortValue());
        assertEquals(1150, collected.get(2002).shortValue());
        assertEquals(1200, collected.get(2003).shortValue());
        // Looped at 2004..2007:
        assertEquals(1050, collected.get(2004).shortValue());
        assertEquals(1200, collected.get(7999).shortValue());
    }

    @Test
    public void streamMixWithoutLoopPadsSilenceAfterBgmEnds() throws IOException {
        short[] bgm = {2000, 2000, 2000, 2000};
        PcmMixer.MixConfig config = new PcmMixer.MixConfig(
                PcmMixer.MixMode.REPLACE,
                0f,
                1.0f,
                0L,
                false,
                8_000,
                1,
                100_000L); // 800 frames

        List<Short> collected = new ArrayList<>(800);
        long emitted = PcmMixer.streamMix(
                null,
                new ArrayPcmSource(bgm, 1),
                config,
                256,
                new Cancel(),
                (pcm, frames, ch, ptsUs) -> {
                    for (int i = 0; i < frames * ch; i++) {
                        collected.add(pcm[i]);
                    }
                });

        assertEquals(800L, emitted);
        assertEquals(2000, collected.get(0).shortValue());
        assertEquals(2000, collected.get(3).shortValue());
        assertEquals(0, collected.get(4).shortValue());
        assertEquals(0, collected.get(799).shortValue());
    }

    @Test
    public void streamMixHonorsCancellation() {
        short[] bgm = new short[4096];
        Cancel cancel = new Cancel();
        cancel.cancel();
        PcmMixer.MixConfig config = new PcmMixer.MixConfig(
                PcmMixer.MixMode.REPLACE, 0f, 1.0f, 0L, true, 8_000, 1, 1_000_000L);
        try {
            PcmMixer.streamMix(null, new ArrayPcmSource(bgm, 1), config, 256, cancel,
                    (pcm, frames, ch, ptsUs) -> {});
            fail("Expected Cancel.Stop");
        } catch (Cancel.Stop expected) {
            // Expected.
        } catch (IOException unexpected) {
            fail("Expected Cancel.Stop, got " + unexpected);
        }
    }

    @Test
    public void resampleAndRemapConvertsChannelsAndRate() {
        short[] mono = {1000, 2000, 3000, 4000};
        short[] stereo = PcmMixer.resampleAndRemap(mono, 4, 1, 8_000, 2, 8_000);
        assertEquals(8, stereo.length);
        assertEquals(1000, stereo[0]);
        assertEquals(1000, stereo[1]);
        assertEquals(4000, stereo[6]);
        assertEquals(4000, stereo[7]);

        short[] downmixed = PcmMixer.resampleAndRemap(
                new short[]{1000, 3000, -2000, 2000}, 2, 2, 8_000, 1, 8_000);
        assertEquals(2, downmixed.length);
        assertEquals(2000, downmixed[0]);
        assertEquals(0, downmixed[1]);

        short[] upsampled = PcmMixer.resampleAndRemap(mono, 4, 1, 8_000, 1, 16_000);
        assertEquals(8, upsampled.length);
        assertEquals(1000, upsampled[0]);
        assertTrue(upsampled[1] >= 1400 && upsampled[1] <= 1600);
    }

    @Test
    public void pcmWavWriterProducesValidRiffWaveHeaderAndSamples() throws IOException {
        File tmp = File.createTempFile("pk-wav-test-", ".wav");
        try {
            short[] pcm = {0, 1000, -1000, 32767, -32768, 500}; // 3 stereo frames
            try (PcmWavWriter writer = new PcmWavWriter(tmp, 44_100, 2)) {
                writer.writeSamples(pcm, 0, pcm.length, new Cancel());
                assertEquals(12L, writer.getDataBytes());
            }

            assertEquals(44 + 12, tmp.length());
            byte[] all = new byte[(int) tmp.length()];
            try (FileInputStream in = new FileInputStream(tmp)) {
                int read = in.read(all);
                assertEquals(all.length, read);
            }

            assertEquals("RIFF", new String(all, 0, 4, StandardCharsets.US_ASCII));
            assertEquals("WAVEfmt ", new String(all, 8, 8, StandardCharsets.US_ASCII));
            assertEquals("data", new String(all, 36, 4, StandardCharsets.US_ASCII));

            ByteBuffer bb = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(36 + 12, bb.getInt(4));
            assertEquals(16, bb.getInt(16));
            assertEquals(1, bb.getShort(20)); // PCM
            assertEquals(2, bb.getShort(22)); // stereo
            assertEquals(44_100, bb.getInt(24)); // sample rate
            assertEquals(44_100 * 4, bb.getInt(28)); // byte rate
            assertEquals(4, bb.getShort(32)); // block align
            assertEquals(16, bb.getShort(34)); // bits per sample
            assertEquals(12, bb.getInt(40)); // data size
            assertEquals(1000, bb.getShort(46));
            assertEquals(-1000, bb.getShort(48));
            assertEquals(32767, bb.getShort(50));
            assertEquals(-32768, bb.getShort(52));
        } finally {
            tmp.delete();
        }
    }
}
