package cn.xianhua.pocketkit.media;

import android.media.MediaCodec;
import android.media.MediaExtractor;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SampleFlagsTest {

    @Test
    public void mapsSyncAndZeroFlagsForBothTargets() throws Exception {
        assertEquals(0, SampleFlags.forMuxer(0));
        assertEquals(0, SampleFlags.forDecoderInput(0));
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME,
                SampleFlags.forMuxer(MediaExtractor.SAMPLE_FLAG_SYNC));
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME,
                SampleFlags.forDecoderInput(MediaExtractor.SAMPLE_FLAG_SYNC));
    }

    @Test
    public void partialFrameAllowedForDecoderButRefusedForMuxer() throws Exception {
        int decoderFlags = SampleFlags.forDecoderInput(
                MediaExtractor.SAMPLE_FLAG_SYNC | MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME | MediaCodec.BUFFER_FLAG_PARTIAL_FRAME, decoderFlags);

        try {
            SampleFlags.forMuxer(MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
            fail("Expected SampleFlags.Unsupported for partial frame sent to muxer");
        } catch (SampleFlags.Unsupported expected) {
            // Expected
        }
    }

    @Test
    public void encryptedSamplesAreRefusedForBothTargets() {
        try {
            SampleFlags.forMuxer(MediaExtractor.SAMPLE_FLAG_ENCRYPTED);
            fail("Expected SampleFlags.Unsupported for encrypted sample in muxer");
        } catch (SampleFlags.Unsupported expected) {
            // Expected
        }
        try {
            SampleFlags.forDecoderInput(MediaExtractor.SAMPLE_FLAG_ENCRYPTED);
            fail("Expected SampleFlags.Unsupported for encrypted sample in decoder");
        } catch (SampleFlags.Unsupported expected) {
            // Expected
        }
    }

    @Test
    public void zeroFlagsMapToZeroViaConvertOnBothTargets() throws Exception {
        assertEquals(0, SampleFlags.convert(0, SampleFlags.Target.MUXER));
        assertEquals(0, SampleFlags.convert(0, SampleFlags.Target.DECODER_INPUT));
    }

    @Test
    public void encryptedFlagCombinationsAreRejectedWithDrmMessageOnBothTargets() {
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
    public void partialFrameMuxerMessageAndDecoderCollisionSafety() throws Exception {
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
            // Expected
        }

        int decodedPartial = SampleFlags.forDecoderInput(MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
        assertEquals(MediaCodec.BUFFER_FLAG_PARTIAL_FRAME, decodedPartial);
        // Must NOT collide with MediaCodec.BUFFER_FLAG_END_OF_STREAM (value 4).
        assertEquals(0, decodedPartial & MediaCodec.BUFFER_FLAG_END_OF_STREAM);
    }
}
