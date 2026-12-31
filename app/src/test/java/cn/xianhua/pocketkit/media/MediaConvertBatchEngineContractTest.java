package cn.xianhua.pocketkit.media;

import org.junit.Test;

import cn.xianhua.pocketkit.TestPaths;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Source-level regression contract tests for {@link MediaConvertBatchEngine} codec guards,
 * EGL downscaling lifecycle, and dynamic {@link SampleBuffer} adoption across remuxers.
 */
public class MediaConvertBatchEngineContractTest {

    private static final String BATCH_ENGINE_PATH =
            "app/src/main/java/cn/xianhua/pocketkit/media/MediaConvertBatchEngine.java";
    private static final String LOSSLESS_REMUXER_PATH =
            "app/src/main/java/cn/xianhua/pocketkit/media/video/LosslessRemuxer.java";

    @Test
    public void transcodeVideoFileNullChecksDecoderInputBufferBeforeSettingProgressed() throws Exception {
        String src = TestPaths.readRepoFile(BATCH_ENGINE_PATH);
        String method = extractSection(src,
                "private static void transcodeVideoFile(",
                "private static final class ExtractorPcmFrameSource");

        int getBuf = method.indexOf("ByteBuffer inBuf = decoder.getInputBuffer(inIndex);");
        int nullGuard = method.indexOf("if (inBuf != null)", getBuf);
        int readSample = method.indexOf("videoExtractor.readSampleData(inBuf, 0);", nullGuard);
        int progressed = method.indexOf("progressed = true;", readSample);
        int nextBlock = method.indexOf("if (!decoderOutputDone)", getBuf);

        assertTrue("decoder.getInputBuffer(inIndex) must be called", getBuf >= 0);
        assertTrue("if (inBuf != null) guard must follow getInputBuffer", nullGuard > getBuf);
        assertTrue("readSampleData must be inside null guard", readSample > nullGuard);
        assertTrue("progressed = true must be inside null guard", progressed > readSample && progressed < nextBlock);
    }

    @Test
    public void transcodeVideoFileRendersOnlyNonEmptyFramesAndUsesEglWhenScaling() throws Exception {
        String src = TestPaths.readRepoFile(BATCH_ENGINE_PATH);
        String method = extractSection(src,
                "private static void transcodeVideoFile(",
                "private static final class ExtractorPcmFrameSource");

        assertFalse("decoder.releaseOutputBuffer must not unconditionally render empty EOS frames",
                method.contains("decoder.releaseOutputBuffer(outIndex, true);"));
        assertTrue("render flag must check info.size != 0",
                method.contains("boolean render = info.size != 0;"));
        assertTrue("EGL scaling path must initialize EglCore and SurfaceTextureRenderer",
                method.contains("eglCore = new EglCore();")
                        && method.contains("renderer = new SurfaceTextureRenderer(outW, outH);")
                        && method.contains("decoder.configure(srcVideoFormat, renderer.getDecoderSurface(), null, 0);"));

        int finallyIdx = method.lastIndexOf("} finally {");
        String finallyBlock = method.substring(finallyIdx);
        int releaseDecoder = finallyBlock.indexOf("releaseCodecQuietly(decoder);");
        int releaseRenderer = finallyBlock.indexOf("renderer.release();");
        int releaseEglSurface = finallyBlock.indexOf("eglCore.releaseSurface(eglSurface);");
        int releaseEglCore = finallyBlock.indexOf("eglCore.release();");
        int releaseInputSurface = finallyBlock.indexOf("releaseSurfaceQuietly(encoderInputSurface);");
        int releaseEncoder = finallyBlock.indexOf("releaseCodecQuietly(encoder);");

        assertTrue("decoder must be released first", releaseDecoder >= 0);
        assertTrue("renderer must be released after decoder", releaseRenderer > releaseDecoder);
        assertTrue("eglSurface must be released after renderer", releaseEglSurface > releaseRenderer);
        assertTrue("eglCore must be released after eglSurface", releaseEglCore > releaseEglSurface);
        assertTrue("encoderInputSurface must be released after eglCore", releaseInputSurface > releaseEglCore);
        assertTrue("encoder must be released after encoderInputSurface", releaseEncoder > releaseInputSurface);
    }

    @Test
    public void remuxersUseDynamicSampleBufferInsteadOfFixedAllocations() throws Exception {
        String batchSrc = TestPaths.readRepoFile(BATCH_ENGINE_PATH);
        String remuxSrc = TestPaths.readRepoFile(LOSSLESS_REMUXER_PATH);

        assertFalse("MediaConvertBatchEngine must not allocate fixed 512 KB remux buffer",
                batchSrc.contains("ByteBuffer.allocate(512 * 1024)"));
        assertFalse("MediaConvertBatchEngine must not allocate fixed 1 MB remux buffer",
                batchSrc.contains("ByteBuffer.allocate(1024 * 1024)"));
        assertFalse("MediaConvertBatchEngine must not allocate fixed 256 KB audio copy buffer",
                batchSrc.contains("ByteBuffer.allocate(256 * 1024)"));
        assertTrue("MediaConvertBatchEngine must use SampleBuffer",
                batchSrc.contains("SampleBuffer.forVideo(") && batchSrc.contains("SampleBuffer.forAudio("));

        assertFalse("LosslessRemuxer must not allocate fixed 1 MB remux buffer",
                remuxSrc.contains("ByteBuffer.allocate(1024 * 1024)"));
        assertFalse("LosslessRemuxer must not allocate fixed 512 KB audio buffer",
                remuxSrc.contains("ByteBuffer.allocate(512 * 1024)"));
        assertTrue("LosslessRemuxer must use SampleBuffer",
                remuxSrc.contains("new SampleBuffer(") && remuxSrc.contains("SampleBuffer.forAudio("));
    }

    private static String extractSection(String src, String startMarker, String endMarker) {
        int start = src.indexOf(startMarker);
        int end = src.indexOf(endMarker, start);
        assertTrue("Could not find start marker: " + startMarker, start >= 0);
        assertTrue("Could not find end marker: " + endMarker, end > start);
        return src.substring(start, end);
    }
}
