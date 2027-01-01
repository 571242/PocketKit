package cn.xianhua.pocketkit.media.video;

import android.media.AudioFormat;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM tests for {@link VideoTranscoder} B-frame reorder boundary logic and non-16-bit PCM
 * decoding helpers.
 */
public final class VideoTranscoderHelpersTest {

    @Test
    public void bFrameReorderMarginPreservesTrailingFramesAndStopsPromptly() {
        long segEndUs = 6_000_000L;
        long limitUs = VideoTranscoder.reorderLimitUs(segEndUs);
        assertEquals(segEndUs + VideoTranscoder.B_FRAME_REORDER_MARGIN_US, limitUs);

        // Reference P-frame slightly past segEndUs must NOT trigger immediate input EOS.
        assertFalse(VideoTranscoder.shouldStopVideoInput(6_100_000L, segEndUs));
        assertFalse(VideoTranscoder.shouldStopVideoInput(limitUs, segEndUs));

        // Packet past the reorder margin MUST stop input promptly without decoding the rest of the file.
        assertTrue(VideoTranscoder.shouldStopVideoInput(limitUs + 1L, segEndUs));
        assertTrue(VideoTranscoder.shouldStopVideoInput(-1L, segEndUs));

        // Output filtering still drops frames with rawPtsUs > segEndUs while allowing trailing B-frames <= segEndUs.
        assertTrue(VideoTranscoder.isFrameInSegment(false, 5_966_667L, 5_966_667L, segEndUs));
        assertTrue(VideoTranscoder.isFrameInSegment(false, segEndUs, segEndUs, segEndUs));
        assertFalse(VideoTranscoder.isFrameInSegment(false, 6_033_333L, 6_033_333L, segEndUs));
        assertFalse(VideoTranscoder.isFrameInSegment(true, 5_966_667L, 5_966_667L, segEndUs));

        // Output loop does not terminate on the first frame slightly > segEndUs, only on EOS or past margin.
        assertFalse(VideoTranscoder.shouldStopVideoOutput(false, 6_100_000L, segEndUs));
        assertTrue(VideoTranscoder.shouldStopVideoOutput(true, 5_900_000L, segEndUs));
        assertTrue(VideoTranscoder.shouldStopVideoOutput(false, limitUs + 1L, segEndUs));

        // Long.MAX_VALUE must not overflow.
        assertEquals(Long.MAX_VALUE, VideoTranscoder.reorderLimitUs(Long.MAX_VALUE));
        assertFalse(VideoTranscoder.shouldStopVideoInput(Long.MAX_VALUE - 10L, Long.MAX_VALUE));
    }

    @Test
    public void decodePcmFloatToShortsClampsAndHandlesNonFinite() {
        assertEquals(4, VideoTranscoder.bytesPerPcmSample(AudioFormat.ENCODING_PCM_FLOAT));
        float[] samples = { -1.5f, -1.0f, -0.5f, 0.0f, 0.5f, 1.0f, 1.5f, Float.NaN, Float.POSITIVE_INFINITY };
        ByteBuffer buf = ByteBuffer.allocate(8 + samples.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(8);
        for (float s : samples) {
            buf.putFloat(s);
        }

        short[] decoded = VideoTranscoder.decodePcmToShorts(buf, 8, samples.length, AudioFormat.ENCODING_PCM_FLOAT);
        assertArrayEquals(
                new short[]{ -32768, -32768, -16384, 0, 16384, 32767, 32767, 0, 0 },
                decoded);
    }

    @Test
    public void decodePcm8BitToShortsCentersUnsignedBytes() {
        assertEquals(1, VideoTranscoder.bytesPerPcmSample(AudioFormat.ENCODING_PCM_8BIT));
        ByteBuffer buf = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte) 0x55); // skipped prefix byte
        buf.put((byte) 0);    // -128 << 8 = -32768
        buf.put((byte) 128);  // 0
        buf.put((byte) 255);  // 127 << 8 = 32512
        buf.put((byte) 64);   // -64 << 8 = -16384
        buf.put((byte) 192);  // 64 << 8 = 16384

        short[] decoded = VideoTranscoder.decodePcmToShorts(buf, 1, 5, AudioFormat.ENCODING_PCM_8BIT);
        assertArrayEquals(new short[]{ -32768, 0, 32512, -16384, 16384 }, decoded);
    }

    @Test
    public void decodePcm16BitToShortsReadsLittleEndian() {
        assertEquals(2, VideoTranscoder.bytesPerPcmSample(AudioFormat.ENCODING_PCM_16BIT));
        short[] expected = { -32768, -1234, 0, 1234, 32767 };
        ByteBuffer buf = ByteBuffer.allocate(4 + expected.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        for (short s : expected) {
            buf.putShort(s);
        }

        short[] decoded = VideoTranscoder.decodePcmToShorts(buf, 4, expected.length, AudioFormat.ENCODING_PCM_16BIT);
        assertArrayEquals(expected, decoded);
    }
}
