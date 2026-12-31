package cn.xianhua.pocketkit.media;

import org.junit.Test;

import cn.xianhua.pocketkit.TestPaths;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Source-level lifecycle contract tests for MediaCodec Surface setup and EGL teardown order.
 */
public class VideoCodecLifecycleContractTest {

    private static final String BATCH_ENGINE_PATH =
            "app/src/main/java/cn/xianhua/pocketkit/media/MediaConvertBatchEngine.java";
    private static final String VIDEO_TRANSCODER_PATH =
            "app/src/main/java/cn/xianhua/pocketkit/media/video/VideoTranscoder.java";

    @Test
    public void batchEngineConfiguresDecoderWithEncoderInputSurfaceWithoutSetOutputSurface() throws Exception {
        String src = TestPaths.readRepoFile(BATCH_ENGINE_PATH);
        String method = extractMethod(src, "private static void transcodeVideoFile(", "private static final class ExtractorPcmFrameSource");

        assertFalse("transcodeVideoFile must not call setOutputSurface after configuring with null",
                method.contains("setOutputSurface("));

        int surfaceDecl = method.indexOf("Surface encoderInputSurface = null;");
        int tryStart = method.indexOf("try {");
        assertTrue("encoderInputSurface must be declared before try block",
                surfaceDecl >= 0 && surfaceDecl < tryStart);

        int encoderCreateSurface = method.indexOf("encoderInputSurface = encoder.createInputSurface();");
        int encoderStart = method.indexOf("encoder.start();");
        int decoderConfigure = method.indexOf("decoder.configure(srcVideoFormat, encoderInputSurface, null, 0);");
        int decoderStart = method.indexOf("decoder.start();");

        assertTrue("encoder.createInputSurface() must be called", encoderCreateSurface >= 0);
        assertTrue("encoder.start() must be called after createInputSurface()", encoderStart > encoderCreateSurface);
        assertTrue("decoder.configure must receive encoderInputSurface directly after encoder.start()",
                decoderConfigure > encoderStart);
        assertTrue("decoder.start() must follow decoder.configure(...)", decoderStart > decoderConfigure);
    }

    @Test
    public void batchEngineGuardsMuxerAddTrackInsideMuxerStartedCheck() throws Exception {
        String src = TestPaths.readRepoFile(BATCH_ENGINE_PATH);
        String method = extractMethod(src, "private static void transcodeVideoFile(", "private static final class ExtractorPcmFrameSource");

        int formatChanged = method.indexOf("encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED");
        assertTrue("INFO_OUTPUT_FORMAT_CHANGED branch must exist", formatChanged >= 0);

        String formatBranch = method.substring(formatChanged, method.indexOf("} else if (encIndex >= 0)", formatChanged));
        int guardIdx = formatBranch.indexOf("if (!muxerStarted)");
        int addTrackIdx = formatBranch.indexOf("dstVideoTrack = muxer.addTrack(encoder.getOutputFormat());");
        int muxerStartIdx = formatBranch.indexOf("muxer.start();");

        assertTrue("if (!muxerStarted) guard must exist", guardIdx >= 0);
        assertTrue("muxer.addTrack must be inside if (!muxerStarted)", addTrackIdx > guardIdx);
        assertTrue("muxer.start() must follow muxer.addTrack()", muxerStartIdx > addTrackIdx);
    }

    @Test
    public void batchEngineReleasesEncoderInputSurfaceBeforeEncoder() throws Exception {
        String src = TestPaths.readRepoFile(BATCH_ENGINE_PATH);
        String method = extractMethod(src, "private static void transcodeVideoFile(", "private static final class ExtractorPcmFrameSource");

        int finallyIdx = method.lastIndexOf("} finally {");
        assertTrue("transcodeVideoFile must have a finally block", finallyIdx >= 0);
        String finallyBlock = method.substring(finallyIdx);

        int releaseDecoder = finallyBlock.indexOf("releaseCodecQuietly(decoder);");
        int releaseSurface = finallyBlock.indexOf("releaseSurfaceQuietly(encoderInputSurface);");
        int releaseEncoder = finallyBlock.indexOf("releaseCodecQuietly(encoder);");

        assertTrue("decoder must be released in finally", releaseDecoder >= 0);
        assertTrue("encoderInputSurface must be released after decoder", releaseSurface > releaseDecoder);
        assertTrue("encoder must be released after encoderInputSurface", releaseEncoder > releaseSurface);
    }

    @Test
    public void videoTranscoderTearsDownRendererAndEglBeforeStoppingVideoEncoder() throws Exception {
        String src = TestPaths.readRepoFile(VIDEO_TRANSCODER_PATH);
        String method = extractMethod(src, "public static TranscodeResult transcode(", "private static List<SegmentProbe> probeSegments(");

        int finallyIdx = method.lastIndexOf("} finally {");
        assertTrue("VideoTranscoder.transcode must have a finally block", finallyIdx >= 0);
        String finallyBlock = method.substring(finallyIdx);

        int rendererRelease = finallyBlock.indexOf("renderer.release();");
        int eglSurfaceRelease = finallyBlock.indexOf("eglCore.releaseSurface(eglSurface);");
        int eglCoreRelease = finallyBlock.indexOf("eglCore.release();");
        int inputSurfaceRelease = finallyBlock.indexOf("encoderInputSurface.release();");
        int videoEncoderStop = finallyBlock.indexOf("videoEncoder.stop();");
        int videoEncoderRelease = finallyBlock.indexOf("videoEncoder.release();");

        assertTrue("renderer.release() must be called in finally", rendererRelease >= 0);
        assertTrue("eglCore.releaseSurface(eglSurface) must run after renderer.release()",
                eglSurfaceRelease > rendererRelease);
        assertTrue("eglCore.release() must run after eglCore.releaseSurface(eglSurface)",
                eglCoreRelease > eglSurfaceRelease);
        assertTrue("encoderInputSurface.release() must run after eglCore.release()",
                inputSurfaceRelease > eglCoreRelease);
        assertTrue("videoEncoder.stop() must run after encoderInputSurface.release()",
                videoEncoderStop > inputSurfaceRelease);
        assertTrue("videoEncoder.release() must run after videoEncoder.stop()",
                videoEncoderRelease > videoEncoderStop);
    }

    private static String extractMethod(String src, String startMarker, String endMarker) {
        int start = src.indexOf(startMarker);
        int end = src.indexOf(endMarker, start);
        assertTrue("Could not find start marker: " + startMarker, start >= 0);
        assertTrue("Could not find end marker: " + endMarker, end > start);
        return src.substring(start, end);
    }
}
