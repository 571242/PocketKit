package cn.xianhua.pocketkit.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import org.junit.Test;

/** Pure-Java JUnit 4 tests for {@link SampleFlags}. */
public final class SampleFlagsTest {

    @Test
    public void zeroFlagsMapToZeroOnBothTargets() throws Exception {
        assertEquals(0, SampleFlags.convert(0, SampleFlags.Target.MUXER));
        assertEquals(0, SampleFlags.convert(0, SampleFlags.Target.DECODER_INPUT));
        assertEquals(0, SampleFlags.forMuxer(0));
        assertEquals(0, SampleFlags.forDecoderInput(0));
    }

    @Test
    public void syncFlagMapsToKeyFrameOnBothTargets() throws Exception {
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME,
                SampleFlags.forMuxer(MediaExtractor.SAMPLE_FLAG_SYNC));
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME,
                SampleFlags.forDecoderInput(MediaExtractor.SAMPLE_FLAG_SYNC));
    }

    @Test
    public void encryptedFlagIsRejectedOnBothTargets() {
        int[] cases = {
                MediaExtractor.SAMPLE_FLAG_ENCRYPTED,
                MediaExtractor.SAMPLE_FLAG_ENCRYPTED | MediaExtractor.SAMPLE_FLAG_SYNC,
                MediaExtractor.SAMPLE_FLAG_ENCRYPTED | MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME
        };
        for (int flags : cases) {
            try {
                SampleFlags.forMuxer(flags);
                fail("Expected Unsupported on MUXER for flags=" + flags);
            } catch (SampleFlags.Unsupported expected) {
                assertTrue(expected.getMessage().contains("DRM"));
            }
            try {
                SampleFlags.forDecoderInput(flags);
                fail("Expected Unsupported on DECODER_INPUT for flags=" + flags);
            } catch (SampleFlags.Unsupported expected) {
                assertTrue(expected.getMessage().contains("DRM"));
            }
        }
    }

    @Test
    public void partialFrameRejectedOnMuxerAndMappedOnDecoderInput() throws Exception {
        try {
            SampleFlags.forMuxer(MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
            fail("Expected Unsupported on MUXER for PARTIAL_FRAME");
        } catch (SampleFlags.Unsupported expected) {
            assertTrue(expected.getMessage().contains("分段采样"));
        }

        try {
            SampleFlags.forMuxer(
                    MediaExtractor.SAMPLE_FLAG_SYNC | MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
            fail("Expected Unsupported on MUXER for SYNC|PARTIAL_FRAME");
        } catch (SampleFlags.Unsupported expected) {
        }

        int decodedPartial = SampleFlags.forDecoderInput(MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
        assertEquals(MediaCodec.BUFFER_FLAG_PARTIAL_FRAME, decodedPartial);
        // Must NOT collide with MediaCodec.BUFFER_FLAG_END_OF_STREAM (value 4).
        assertEquals(0, decodedPartial & MediaCodec.BUFFER_FLAG_END_OF_STREAM);

        int decodedSyncPartial = SampleFlags.forDecoderInput(
                MediaExtractor.SAMPLE_FLAG_SYNC | MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME | MediaCodec.BUFFER_FLAG_PARTIAL_FRAME,
                decodedSyncPartial);
    }
}
