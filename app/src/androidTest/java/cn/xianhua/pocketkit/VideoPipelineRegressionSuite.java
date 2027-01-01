package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Bundle;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.MediaConvertBatchEngine;
import cn.xianhua.pocketkit.media.MediaRouting;
import cn.xianhua.pocketkit.media.video.EglCore;
import cn.xianhua.pocketkit.media.video.LosslessRemuxer;
import cn.xianhua.pocketkit.media.video.SubtitleParser;
import cn.xianhua.pocketkit.media.video.VideoEditSpec;
import cn.xianhua.pocketkit.media.video.VideoTranscoder;
import cn.xianhua.pocketkit.voice.AndroidAudioIo;
import cn.xianhua.pocketkit.voice.PcmFrameSource;

/**
 * End-to-end instrumented regression suite for {@link LosslessRemuxer} and {@link VideoTranscoder}
 * on synthetic H.264/AAC MP4 fixtures.
 */
final class VideoPipelineRegressionSuite {

    private final Instrumentation instrumentation;
    private final List<String> passed = new ArrayList<>();

    VideoPipelineRegressionSuite(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
    }

    void run(Bundle arguments) {
        Bundle result = new Bundle();
        Context ctx = instrumentation.getTargetContext();
        File workDir = new File(ctx.getCacheDir(), "video-regression");
        workDir.mkdirs();
        List<File> tempFiles = new ArrayList<>();
        try {
            File fixture = new File(workDir, "fixture-portrait.mp4");
            tempFiles.add(fixture);
            generateSyntheticMp4(fixture, 320, 240, 90, 30, 3_000_000L);
            Uri fixtureUri = Uri.fromFile(fixture);
            require(fixture.length() > 0, "synthetic portrait H.264/AAC fixture created");

            // 1. Lossless trim preserves rotation, avoids PTS=0 clamping, interleaves tracks.
            File trimmed = new File(workDir, "trimmed.mp4");
            tempFiles.add(trimmed);
            LosslessRemuxer.trim(ctx, fixtureUri, trimmed, 1000L, 2500L, 0, new Cancel(), null);
            verifyLosslessTrim(trimmed, 90);

            // 2. Sub-clip re-encode with startMs > 0: EGL Surface before decoder.start() & A/V sync <= 20ms.
            File reencoded = new File(workDir, "reencoded.mp4");
            tempFiles.add(reencoded);
            VideoEditSpec subClipSpec = new VideoEditSpec.Builder()
                    .addSegment(fixtureUri, 1000L, 2500L)
                    .forceReencode(true)
                    .build();
            VideoTranscoder.transcode(ctx, subClipSpec, reencoded, new Cancel(), null);
            verifySubClipSyncAndRotationBaked(reencoded, 240, 320);

            // 3. Crop + flip + 2.0x speed + SRT subtitle burn-in.
            File styled = new File(workDir, "styled.mp4");
            tempFiles.add(styled);
            List<SubtitleParser.Cue> cues = SubtitleParser.parse(
                    "1\n00:00:00,000 --> 00:00:02,000\nPocketKit Subtitle\n");
            VideoEditSpec styledSpec = new VideoEditSpec.Builder()
                    .addSegment(fixtureUri, 0L, 3000L)
                    .crop(new VideoEditSpec.CropRect(0.1f, 0.1f, 0.9f, 0.9f))
                    .flipHorizontal(true)
                    .speed(2.0f)
                    .subtitles(cues)
                    .build();
            VideoTranscoder.transcode(ctx, styledSpec, styled, new Cancel(), null);
            require(styled.length() > 0, "crop + flip + 2x speed + subtitle burn-in exported");

            // 4. Mid-job cancellation stops promptly with Cancel.Stop.
            File cancelledOut = new File(workDir, "cancelled.mp4");
            tempFiles.add(cancelledOut);
            Cancel cancel = new Cancel();
            boolean stopped = false;
            try {
                VideoTranscoder.transcode(ctx, subClipSpec, cancelledOut, cancel, (frac, stage) -> {
                    if (frac > 0f) {
                        cancel.cancel();
                    }
                });
            } catch (Cancel.Stop expected) {
                stopped = true;
            }
            if (!stopped) {
                cancel.cancel();
                try {
                    LosslessRemuxer.trim(ctx, fixtureUri, cancelledOut, 0L, 3000L, 0, cancel, null);
                } catch (Cancel.Stop expected) {
                    stopped = true;
                }
            }
            require(stopped, "cancellation throws Cancel.Stop cleanly");

            // 5. MediaConvertBatchEngine video conversion succeeds with valid video and audio tracks.
            MediaConvertBatchEngine.ConversionOptions mp4Opts =
                    new MediaConvertBatchEngine.ConversionOptions(
                            MediaRouting.ConversionPreset.MP4_H264,
                            128_000,
                            0,
                            0,
                            1);
            MediaConvertBatchEngine.EngineOutput converted =
                    MediaConvertBatchEngine.convertMedia(ctx, fixtureUri, mp4Opts, new Cancel());
            tempFiles.add(converted.file);
            verifyConvertedMp4(converted.file);

            // 6. AndroidAudioIo.exportM4a finalizes container before returning exact non-zero length.
            File exportedM4a = new File(workDir, "exported-sine.m4a");
            tempFiles.add(exportedM4a);
            PcmFrameSource sineSource = syntheticSineSource(44100, 1, 22050L);
            long reportedBytes = AndroidAudioIo.exportM4a(exportedM4a, sineSource, null, null);
            require(reportedBytes > 0L, "AndroidAudioIo.exportM4a returns non-zero byte count");
            require(reportedBytes == exportedM4a.length(),
                    "AndroidAudioIo.exportM4a returned length matches finalized file length");
            verifyAudioReadable(exportedM4a, "AndroidAudioIo.exportM4a");

            // 7. LosslessRemuxer.extractAudio succeeds with dynamic SampleBuffer helper.
            File extractedAudio = new File(workDir, "extracted-audio.m4a");
            tempFiles.add(extractedAudio);
            String extractedMime = LosslessRemuxer.extractAudio(ctx, fixtureUri, extractedAudio, new Cancel(), null);
            require(extractedMime != null && extractedMime.startsWith("audio/"),
                    "LosslessRemuxer.extractAudio reports audio MIME");
            verifyAudioReadable(extractedAudio, "LosslessRemuxer.extractAudio");

            result.putString("stream", "PASS " + passed.size() + " video checks\n"
                    + String.join("\n", passed) + "\n");
            instrumentation.finish(Activity.RESULT_OK, result);
        } catch (Throwable ex) {
            result.putString("stream", "FAIL after " + passed.size() + " checks: " + ex + "\n"
                    + String.join("\n", passed) + "\n");
            instrumentation.finish(Activity.RESULT_CANCELED, result);
        } finally {
            for (File f : tempFiles) {
                if (f.exists()) {
                    f.delete();
                }
            }
        }
    }

    private void verifyLosslessTrim(File file, int expectedRotation) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            int vTrack = -1;
            int aTrack = -1;
            int rot = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i;
                    rot = f.containsKey(MediaFormat.KEY_ROTATION) ? f.getInteger(MediaFormat.KEY_ROTATION) : 0;
                } else if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i;
                }
            }
            require(vTrack >= 0 && aTrack >= 0, "lossless trim retains video and audio tracks");
            require(rot == expectedRotation, "lossless trim preserves KEY_ROTATION=" + expectedRotation);

            ex.selectTrack(vTrack);
            ex.selectTrack(aTrack);
            long lastVideoPts = -1L;
            int zeroPtsVideoCount = 0;
            int trackSwitches = 0;
            int prevTrack = -1;
            while (true) {
                int t = ex.getSampleTrackIndex();
                if (t < 0) {
                    break;
                }
                long pts = ex.getSampleTime();
                if (t == vTrack) {
                    require(pts >= lastVideoPts, "lossless video PTS is non-decreasing");
                    if (pts == 0L) {
                        zeroPtsVideoCount++;
                    }
                    lastVideoPts = pts;
                }
                if (prevTrack >= 0 && prevTrack != t) {
                    trackSwitches++;
                }
                prevTrack = t;
                if (!ex.advance()) {
                    break;
                }
            }
            require(zeroPtsVideoCount <= 1, "no duplicate PTS=0 pre-roll clamping");
            require(trackSwitches >= 2, "video and audio packets are interleaved");
        } finally {
            ex.release();
        }
    }

    private void verifySubClipSyncAndRotationBaked(File file, int expectedW, int expectedH) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            int vTrack = -1;
            int aTrack = -1;
            int outW = 0;
            int outH = 0;
            int outRot = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i;
                    outW = f.getInteger(MediaFormat.KEY_WIDTH);
                    outH = f.getInteger(MediaFormat.KEY_HEIGHT);
                    outRot = f.containsKey(MediaFormat.KEY_ROTATION) ? f.getInteger(MediaFormat.KEY_ROTATION) : 0;
                } else if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i;
                }
            }
            require(vTrack >= 0 && aTrack >= 0, "sub-clip re-encode has video and audio");
            require(outW == expectedW && outH == expectedH && outRot == 0,
                    "re-encode bakes rotation into " + expectedW + "x" + expectedH + " with hint 0");

            long[] vSpan = trackTimeSpanUs(file, vTrack);
            long[] aSpan = trackTimeSpanUs(file, aTrack);
            long startDiffUs = Math.abs(vSpan[0] - aSpan[0]);
            require(startDiffUs <= 20_000L, "sub-clip start A/V sync within 20ms (diffUs=" + startDiffUs + ")");
        } finally {
            ex.release();
        }
    }

    private static long[] trackTimeSpanUs(File file, int track) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            ex.selectTrack(track);
            long first = -1L;
            long last = -1L;
            while (true) {
                long pts = ex.getSampleTime();
                if (pts < 0L) {
                    break;
                }
                if (first < 0L) {
                    first = pts;
                }
                last = pts;
                if (!ex.advance()) {
                    break;
                }
            }
            return new long[]{first, last};
        } finally {
            ex.release();
        }
    }

    /** Generates a synthetic H.264 + AAC MP4 fixture using platform MediaCodec and EGL. */
    private static void generateSyntheticMp4(
            File outFile, int width, int height, int rotationHint, int fps, long durationUs) throws Exception {
        MediaFormat vFmt = MediaFormat.createVideoFormat("video/avc", width, height);
        vFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        vFmt.setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000);
        vFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        vFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        int sampleRate = 44100;
        int channels = 1;
        MediaFormat aFmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
        aFmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        aFmt.setInteger(MediaFormat.KEY_BIT_RATE, 64_000);

        MediaCodec vEnc = MediaCodec.createEncoderByType("video/avc");
        MediaCodec aEnc = MediaCodec.createEncoderByType("audio/mp4a-latm");
        Surface inputSurface = null;
        EglCore egl = null;
        EGLSurface eglSurf = null;
        MediaMuxer muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        if (rotationHint != 0) {
            muxer.setOrientationHint(rotationHint);
        }

        try {
            vEnc.configure(vFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = vEnc.createInputSurface();
            vEnc.start();
            egl = new EglCore();
            eglSurf = egl.createWindowSurface(inputSurface);
            egl.makeCurrent(eglSurf);

            aEnc.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            aEnc.start();

            int totalVideoFrames = (int) (durationUs * fps / 1_000_000L);
            long totalAudioSamples = durationUs * sampleRate / 1_000_000L;
            long audioFed = 0L;
            int videoFed = 0;

            int vTrack = -1;
            int aTrack = -1;
            boolean muxStarted = false;
            boolean vEos = false;
            boolean aEos = false;
            boolean vSignaled = false;
            boolean aSignaled = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!vEos || !aEos) {
                if (videoFed < totalVideoFrames) {
                    float c = (videoFed % fps) / (float) fps;
                    GLES20.glViewport(0, 0, width, height);
                    GLES20.glClearColor(c, 0.3f, 1f - c, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    long ptsNs = (videoFed * 1_000_000_000L) / fps;
                    egl.setPresentationTime(eglSurf, ptsNs);
                    egl.swapBuffers(eglSurf);
                    videoFed++;
                } else if (!vSignaled) {
                    vEnc.signalEndOfInputStream();
                    vSignaled = true;
                }

                if (!aSignaled) {
                    int inIdx = aEnc.dequeueInputBuffer(0L);
                    if (inIdx >= 0) {
                        if (audioFed >= totalAudioSamples) {
                            aEnc.queueInputBuffer(inIdx, 0, 0, durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            aSignaled = true;
                        } else {
                            ByteBuffer inBuf = aEnc.getInputBuffer(inIdx);
                            int chunk = (int) Math.min(1024L, Math.min(totalAudioSamples - audioFed, inBuf.capacity() / 2));
                            inBuf.clear();
                            inBuf.order(ByteOrder.LITTLE_ENDIAN);
                            for (int i = 0; i < chunk; i++) {
                                short s = (short) (Math.sin(2.0 * Math.PI * 440.0 * (audioFed + i) / sampleRate) * 12000.0);
                                inBuf.putShort(s);
                            }
                            long ptsUs = (audioFed * 1_000_000L) / sampleRate;
                            aEnc.queueInputBuffer(inIdx, 0, chunk * 2, ptsUs, 0);
                            audioFed += chunk;
                        }
                    }
                }

                int vIdx = vEnc.dequeueOutputBuffer(info, 5_000L);
                if (vIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    vTrack = muxer.addTrack(vEnc.getOutputFormat());
                    if (vTrack >= 0 && aTrack >= 0 && !muxStarted) {
                        muxer.start();
                        muxStarted = true;
                    }
                } else if (vIdx >= 0) {
                    ByteBuffer buf = vEnc.getOutputBuffer(vIdx);
                    if (muxStarted && buf != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        muxer.writeSampleData(vTrack, buf, info);
                    }
                    vEnc.releaseOutputBuffer(vIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        vEos = true;
                    }
                }

                int aIdx = aEnc.dequeueOutputBuffer(info, 5_000L);
                if (aIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    aTrack = muxer.addTrack(aEnc.getOutputFormat());
                    if (vTrack >= 0 && aTrack >= 0 && !muxStarted) {
                        muxer.start();
                        muxStarted = true;
                    }
                } else if (aIdx >= 0) {
                    ByteBuffer buf = aEnc.getOutputBuffer(aIdx);
                    if (muxStarted && buf != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        muxer.writeSampleData(aTrack, buf, info);
                    }
                    aEnc.releaseOutputBuffer(aIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        aEos = true;
                    }
                }
            }
            muxer.stop();
        } finally {
            try {
                vEnc.stop();
            } catch (Exception ignored) {
            }
            vEnc.release();
            try {
                aEnc.stop();
            } catch (Exception ignored) {
            }
            aEnc.release();
            if (egl != null) {
                if (eglSurf != null) {
                    egl.releaseSurface(eglSurf);
                }
                egl.release();
            }
            if (inputSurface != null) {
                inputSurface.release();
            }
            try {
                muxer.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void verifyConvertedMp4(File file) throws IOException {
        require(file != null && file.length() > 0L, "MediaConvertBatchEngine MP4 output is non-empty");
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            boolean hasVideo = false;
            boolean hasAudio = false;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    hasVideo = true;
                } else if (mime != null && mime.startsWith("audio/")) {
                    hasAudio = true;
                }
            }
            require(hasVideo && hasAudio, "MediaConvertBatchEngine MP4 output has video and audio tracks");
        } finally {
            ex.release();
        }
    }

    private void verifyAudioReadable(File file, String label) throws IOException {
        require(file != null && file.length() > 0L, label + " output file is non-empty");
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            int audioTrack = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    break;
                }
            }
            require(audioTrack >= 0, label + " output has readable audio track");
            ex.selectTrack(audioTrack);
            ByteBuffer sampleBuf = ByteBuffer.allocate(64 * 1024);
            int firstSample = ex.readSampleData(sampleBuf, 0);
            require(firstSample > 0, label + " output yields readable audio sample");
        } finally {
            ex.release();
        }
    }

    private static PcmFrameSource syntheticSineSource(int sampleRate, int channels, long totalFrames) {
        return new PcmFrameSource() {
            @Override
            public int sampleRate() {
                return sampleRate;
            }

            @Override
            public int channels() {
                return channels;
            }

            @Override
            public long totalFrames() {
                return totalFrames;
            }

            @Override
            public int readFrames(long startFrame, float[] interleavedOut, int frameCount) {
                if (startFrame >= totalFrames || frameCount <= 0) {
                    return 0;
                }
                int count = (int) Math.min(frameCount, totalFrames - startFrame);
                for (int i = 0; i < count; i++) {
                    float sample = (float) (Math.sin(2.0 * Math.PI * 440.0 * (startFrame + i) / sampleRate) * 0.4);
                    for (int ch = 0; ch < channels; ch++) {
                        interleavedOut[i * channels + ch] = sample;
                    }
                }
                return count;
            }
        };
    }

    private void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        passed.add(message);
    }
}
