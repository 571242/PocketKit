package cn.xianhua.pocketkit.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/** Pure-Java JUnit 4 tests for {@link AndroidAudioIo} WAV serialization and {@link AndroidAudioIo.AudioData}. */
public final class AndroidAudioIoTest {

    @Test
    public void audioDataValidatesSamplesAndComputesSeconds() {
        AndroidAudioIo.AudioData data = new AndroidAudioIo.AudioData(new float[16000], 16000);
        assertEquals(1.0, data.seconds(), 1e-9);

        try {
            new AndroidAudioIo.AudioData(null, 16000);
            fail("Expected IllegalArgumentException for null samples");
        } catch (IllegalArgumentException expected) {
        }
        try {
            new AndroidAudioIo.AudioData(new float[0], 16000);
            fail("Expected IllegalArgumentException for empty samples");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void writeWavEmitsValidRiffHeaderAndPcm16Samples() throws Exception {
        int sampleRate = 24000;
        float[] samples = new float[]{0f, 1f, -1f, 0.5f, -0.5f, 1.8f, -2.5f};
        AndroidAudioIo.AudioData audio = new AndroidAudioIo.AudioData(samples, sampleRate);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();

        AndroidAudioIo.writeWav(baos, audio, () -> false);

        byte[] wav = baos.toByteArray();
        int pcmBytes = samples.length * 2;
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

        // Verify 16-bit LE PCM samples including clamping on >1 and <-1.
        assertEquals((short) 0, buf.getShort(44));
        assertEquals((short) 32767, buf.getShort(46));
        assertEquals((short) -32768, buf.getShort(48));
        assertEquals((short) Math.round(0.5f * 32767f), buf.getShort(50));
        assertEquals((short) Math.round(-0.5f * 32768f), buf.getShort(52));
        assertEquals((short) 32767, buf.getShort(54));
        assertEquals((short) -32768, buf.getShort(56));
    }

    @Test
    public void writeWavRespectsCancellationAndNullGuards() {
        AndroidAudioIo.AudioData audio = new AndroidAudioIo.AudioData(new float[]{0.1f, -0.1f}, 16000);
        try {
            AndroidAudioIo.writeWav(new ByteArrayOutputStream(), audio, () -> true);
            fail("Expected CancelledException");
        } catch (VoiceProcessor.CancelledException expected) {
            // Expected.
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }

        try {
            AndroidAudioIo.writeWav((java.io.OutputStream) null, audio, () -> false);
            fail("Expected IllegalStateException for null stream");
        } catch (IllegalStateException expected) {
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }

        try {
            AndroidAudioIo.writeWav(new ByteArrayOutputStream(), null, () -> false);
            fail("Expected IllegalArgumentException for null audio");
        } catch (IllegalArgumentException expected) {
        } catch (Exception other) {
            fail("Unexpected exception: " + other);
        }
    }
}
