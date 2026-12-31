package cn.xianhua.pocketkit.media;

import android.media.MediaCodec;
import android.media.MediaExtractor;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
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
}
