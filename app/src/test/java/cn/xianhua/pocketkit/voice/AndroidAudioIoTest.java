package cn.xianhua.pocketkit.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/** Pure-Java JUnit 4 tests for {@link AndroidAudioIo.ExportFormat} and {@link WavFormat} WAV serialization. */
public final class AndroidAudioIoTest {

    private static PcmFrameSource monoSource(float[] samples, int sampleRate) {
        return new PcmFrameSource() {
            @Override public int sampleRate() { return sampleRate; }
            @Override public int channels() { return 1; }
            @Override public long totalFrames() { return samples.length; }
            @Override public int readFrames(long startFrame, float[] out, int frameCount) {
                if (startFrame < 0 || startFrame >= samples.length || frameCount <= 0) return 0;
                int count = (int) Math.min(frameCount, samples.length - startFrame);
                System.arraycopy(samples, (int) startFrame, out, 0, count);
                return count;
            }
        };
    }

    @Test
    public void exportFormatMetadataMatchesContainerTypes() {
        assertEquals("audio/mp4", AndroidAudioIo.ExportFormat.M4A.mimeType);
        assertEquals(".m4a", AndroidAudioIo.ExportFormat.M4A.extension);
        assertEquals("audio/wav", AndroidAudioIo.ExportFormat.WAV.mimeType);
        assertEquals(".wav", AndroidAudioIo.ExportFormat.WAV.extension);
    }

    @Test
    public void writeStreamingEmitsValidRiffHeaderAndPcm16Samples() throws Exception {
        int sampleRate = 24000;
        float[] samples = new float[]{
                0f, 1f, -1f, 0.5f, -0.5f, 1.8f, -2.5f, Float.NaN, Float.POSITIVE_INFINITY
        };
        ByteArrayOutputStream baos = new ByteArrayOutputStream();

        long written = WavFormat.writeStreaming(baos, monoSource(samples, sampleRate), null, () -> false);

        byte[] wav = baos.toByteArray();
        int pcmBytes = samples.length * 2;
        assertEquals(WavFormat.HEADER_BYTES + pcmBytes, written);
        assertEquals(44 + pcmBytes, wav.length);

        ByteBuffer buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals("RIFF", new String(wav, 0, 4, StandardCharsets.US_ASCII));
        assertEquals(36 + pcmBytes, buf.getInt(4));
        assertEquals("WAVEfmt ", new String(wav, 8, 8, StandardCharsets.US_ASCII));
        assertEquals(16, buf.getInt(16)); // PCM fmt chunk size
        assertEquals((short) 1, buf.getShort(20)); // PCM format tag
        assertEquals((short) 1, buf.getShort(22)); // mono
        assertEquals(sampleRate, buf.getInt(24)); // sample rate
        assertEquals(sampleRate * 2, buf.getInt(28)); // byte rate
        assertEquals((short) 2, buf.getShort(32)); // block align
        assertEquals((short) 16, buf.getShort(34)); // bits per sample
        assertEquals("data", new String(wav, 36, 4, StandardCharsets.US_ASCII));
        assertEquals(pcmBytes, buf.getInt(40));

        // Verify 16-bit LE PCM samples including clamping on >1, <-1, and non-finite -> 0.
        assertEquals((short) 0, buf.getShort(44));
        assertEquals((short) 32767, buf.getShort(46));
        assertEquals((short) -32768, buf.getShort(48));
        assertEquals((short) Math.round(0.5f * 32767f), buf.getShort(50));
        assertEquals((short) Math.round(-0.5f * 32768f), buf.getShort(52));
        assertEquals((short) 32767, buf.getShort(54));
        assertEquals((short) -32768, buf.getShort(56));
        assertEquals((short) 0, buf.getShort(58));
        assertEquals((short) 0, buf.getShort(60));
    }

    @Test
    public void writeStreamingRespectsCancellationAndNullGuards() {
        PcmFrameSource source = monoSource(new float[]{0.1f, -0.1f}, 16000);
        try {
            WavFormat.writeStreaming(new ByteArrayOutputStream(), source, null, () -> true);
            fail("Expected CancelledException");
        } catch (VoiceProcessor.CancelledException expected) {
            // Expected.
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }

        try {
            WavFormat.writeStreaming(null, source, null, () -> false);
            fail("Expected IllegalArgumentException for null stream");
        } catch (IllegalArgumentException expected) {
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }

        try {
            WavFormat.writeStreaming(new ByteArrayOutputStream(), null, null, () -> false);
            fail("Expected IllegalArgumentException for null source");
        } catch (IllegalArgumentException expected) {
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }
    }
}
