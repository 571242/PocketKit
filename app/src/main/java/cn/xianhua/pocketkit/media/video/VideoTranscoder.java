package cn.xianhua.pocketkit.media.video;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGLSurface;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.SampleFlags;
import cn.xianhua.pocketkit.media.VideoTool;

/**
 * Full platform {@link MediaCodec} + EGL 1.4 / OpenGL ES 2.0 + {@link MediaMuxer} video editing
 * pipeline supporting frame-accurate trim, split, merge, crop, rotate, flip, speed change with
 * synced WSOLA-stretched AAC audio, and SRT/VTT subtitle burn-in.
 */
public final class VideoTranscoder {

    private static final String VIDEO_MIME = "video/avc";
    private static final String AUDIO_MIME = "audio/mp4a-latm";
    private static final int AUDIO_BITRATE = 128_000;
    private static final int MAX_OUTPUT_FPS = 60;
    private static final long CODEC_TIMEOUT_US = 10_000L;
    static final long B_FRAME_REORDER_MARGIN_US = 500_000L;

    public static long reorderLimitUs(long segEndUs) {
        if (segEndUs >= Long.MAX_VALUE - B_FRAME_REORDER_MARGIN_US) {
            return Long.MAX_VALUE;
        }
        return segEndUs + B_FRAME_REORDER_MARGIN_US;
    }

    static boolean shouldStopVideoInput(long sampleTimeUs, long segEndUs) {
        return sampleTimeUs < 0L || sampleTimeUs > reorderLimitUs(segEndUs);
    }

    static boolean shouldStopVideoOutput(boolean eos, long rawPtsUs, long segEndUs) {
        return eos || rawPtsUs > reorderLimitUs(segEndUs);
    }

    static boolean isFrameInSegment(boolean eos, long rawPtsUs, long rebasedPtsUs, long segEndUs) {
        return !eos && rebasedPtsUs >= 0L && rawPtsUs <= segEndUs;
    }

    static int bytesPerPcmSample(int pcmEncoding) {
        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            return 4;
        }
        if (pcmEncoding == AudioFormat.ENCODING_PCM_8BIT) {
            return 1;
        }
        return 2;
    }

    static short[] decodePcmToShorts(ByteBuffer buf, int offset, int sampleCount, int pcmEncoding) {
        ByteBuffer slice = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        slice.position(offset);
        short[] out = new short[sampleCount];
        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            for (int i = 0; i < sampleCount; i++) {
                float v = slice.getFloat();
                if (!Float.isFinite(v)) {
                    v = 0f;
                } else if (v > 1f) {
                    v = 1f;
                } else if (v < -1f) {
                    v = -1f;
                }
                int s = Math.round(v * (v < 0f ? 32768f : 32767f));
                if (s < -32768) {
                    s = -32768;
                } else if (s > 32767) {
                    s = 32767;
                }
                out[i] = (short) s;
            }
        } else if (pcmEncoding == AudioFormat.ENCODING_PCM_8BIT) {
            for (int i = 0; i < sampleCount; i++) {
                int unsigned = slice.get() & 0xFF;
                out[i] = (short) ((unsigned - 128) << 8);
            }
        } else {
            slice.asShortBuffer().get(out);
        }
        return out;
    }

    public static final class TranscodeResult {
        public final int srcWidth;
        public final int srcHeight;
        public final int outWidth;
        public final int outHeight;
        public final int videoBitrate;
        public final boolean hasAudio;
        public final long outputDurationUs;

        TranscodeResult(int srcWidth, int srcHeight, int outWidth, int outHeight,
                        int videoBitrate, boolean hasAudio, long outputDurationUs) {
            this.srcWidth = srcWidth;
            this.srcHeight = srcHeight;
            this.outWidth = outWidth;
            this.outHeight = outHeight;
            this.videoBitrate = videoBitrate;
            this.hasAudio = hasAudio;
            this.outputDurationUs = outputDurationUs;
        }
    }

    private static final class SegmentProbe {
        final VideoEditSpec.ClipSegment segment;
        final int videoTrack;
        final int audioTrack;
        final int width;
        final int height;
        final int rotation;
        final int frameRate;
        final long durationUs;
        final int audioSampleRate;
        final int audioChannels;

        SegmentProbe(VideoEditSpec.ClipSegment segment, int videoTrack, int audioTrack,
                     int width, int height, int rotation, int frameRate, long durationUs,
                     int audioSampleRate, int audioChannels) {
            this.segment = segment;
            this.videoTrack = videoTrack;
            this.audioTrack = audioTrack;
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.frameRate = frameRate;
            this.durationUs = durationUs;
            this.audioSampleRate = audioSampleRate;
            this.audioChannels = audioChannels;
        }

        long effectiveEndUs() {
            long reqEnd = segment.endUs();
            if (reqEnd == Long.MAX_VALUE && durationUs > 0L) {
                return durationUs;
            }
            if (durationUs > 0L && reqEnd > durationUs) {
                return durationUs;
            }
            return reqEnd;
        }
    }

    private static final class PendingPacket {
        final boolean isVideo;
        final ByteBuffer data;
        final MediaCodec.BufferInfo info;

        PendingPacket(boolean isVideo, ByteBuffer src, MediaCodec.BufferInfo srcInfo) {
            this.isVideo = isVideo;
            this.data = ByteBuffer.allocate(srcInfo.size);
            ByteBuffer dup = src.duplicate();
            dup.position(srcInfo.offset);
            dup.limit(srcInfo.offset + srcInfo.size);
            this.data.put(dup);
            this.data.flip();
            this.info = new MediaCodec.BufferInfo();
            this.info.set(0, srcInfo.size, srcInfo.presentationTimeUs, srcInfo.flags);
        }
    }

    private VideoTranscoder() {
    }

    public static TranscodeResult transcode(
            Context context,
            VideoEditSpec spec,
            File outFile,
            Cancel cancel,
            ProgressListener progress) throws Exception {
        Cancel c = cancel == null ? new Cancel() : cancel;
        ProgressListener listener = progress == null ? ProgressListener.NONE : progress;
        c.check();

        List<SegmentProbe> probes = probeSegments(context, spec, c);
        SegmentProbe first = probes.get(0);

        int firstTotalRot = VideoEditSpec.normalizeRotation(first.rotation + spec.rotationDegrees);
        int[] outSize = VideoTransformMath.computeOutputDimensions(
                first.width, first.height, firstTotalRot, spec.crop, spec.resolutionIndex);
        int outW = outSize[0];
        int outH = outSize[1];
        int targetFps = Math.min(MAX_OUTPUT_FPS, Math.max(15, first.frameRate));
        int bitrate = VideoTool.targetBitrate(outW, outH, spec.bitrateIndex);

        boolean hasAnyAudio = false;
        int targetSampleRate = 44100;
        int targetChannels = 2;
        long estimatedOutputDurationUs = 0L;
        for (SegmentProbe p : probes) {
            if (!hasAnyAudio && p.audioTrack >= 0) {
                hasAnyAudio = true;
                targetSampleRate = p.audioSampleRate > 0 ? p.audioSampleRate : 44100;
                targetChannels = (p.audioChannels == 1 || p.audioChannels == 2) ? p.audioChannels : 2;
            }
            long segStartUs = p.segment.startUs();
            long segEndUs = p.effectiveEndUs();
            if (segEndUs > segStartUs && segEndUs < Long.MAX_VALUE) {
                estimatedOutputDurationUs += Math.round((segEndUs - segStartUs) / (double) spec.speed);
            }
        }
        TimelineRebaser.ProgressTracker progressTracker =
                new TimelineRebaser.ProgressTracker(Math.max(1L, estimatedOutputDurationUs));

        MediaCodec videoEncoder = null;
        Surface encoderInputSurface = null;
        EglCore eglCore = null;
        EGLSurface eglSurface = null;
        SurfaceTextureRenderer renderer = null;
        MediaCodec audioEncoder = null;
        MediaMuxer muxer = null;
        MuxerCoordinator mux = null;
        boolean muxerStopped = false;

        try {
            // 1. Configure and start H.264 encoder with Surface input.
            MediaFormat videoEncFmt = MediaFormat.createVideoFormat(VIDEO_MIME, outW, outH);
            videoEncFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            videoEncFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            videoEncFmt.setInteger(MediaFormat.KEY_FRAME_RATE, targetFps);
            videoEncFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            videoEncoder = MediaCodec.createEncoderByType(VIDEO_MIME);
            videoEncoder.configure(videoEncFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderInputSurface = videoEncoder.createInputSurface();
            videoEncoder.start();

            // 2. Initialize EGL 1.4 context on encoder input surface and OpenGL ES 2.0 renderer.
            eglCore = new EglCore();
            eglSurface = eglCore.createWindowSurface(encoderInputSurface);
            eglCore.makeCurrent(eglSurface);
            renderer = new SurfaceTextureRenderer(outW, outH);

            // 3. Configure and start AAC audio encoder if any input segment has audio.
            if (hasAnyAudio) {
                MediaFormat audioEncFmt = MediaFormat.createAudioFormat(
                        AUDIO_MIME, targetSampleRate, targetChannels);
                audioEncFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                audioEncFmt.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE);
                audioEncFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);
                audioEncoder = MediaCodec.createEncoderByType(AUDIO_MIME);
                audioEncoder.configure(audioEncFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                audioEncoder.start();
            }

            // 4. Create MediaMuxer. Rotation is baked into rendered pixels, so orientation hint = 0.
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            muxer.setOrientationHint(0);

            mux = new MuxerCoordinator(muxer, hasAnyAudio, progressTracker, listener);
            TimelineRebaser videoRebaser = new TimelineRebaser(spec.speed);
            TimelineRebaser.MonotonicClock videoClock = new TimelineRebaser.MonotonicClock();
            long minFrameIntervalUs = Math.max(1L, 1_000_000L / MAX_OUTPUT_FPS);
            long[] totalAudioFramesEncoded = {0L};
            long lastVideoRenderedPtsUs = -1L;

            for (int segIdx = 0; segIdx < probes.size(); segIdx++) {
                c.check();
                SegmentProbe probe = probes.get(segIdx);
                long segStartUs = probe.segment.startUs();
                long segEndUs = probe.effectiveEndUs();
                long segOffsetUs = videoRebaser.getSegmentOutputOffsetUs();

                int segTotalRot = VideoEditSpec.normalizeRotation(probe.rotation + spec.rotationDegrees);
                float[] userTexMatrix = VideoTransformMath.buildTextureTransformMatrix(
                        spec.crop, segTotalRot, spec.flipHorizontal, spec.flipVertical);
                int uprightW = (segTotalRot == 90 || segTotalRot == 270) ? probe.height : probe.width;
                int uprightH = (segTotalRot == 90 || segTotalRot == 270) ? probe.width : probe.height;
                float contentAspect = (uprightW * spec.crop.width()) / (float) (uprightH * spec.crop.height());
                float outputAspect = outW / (float) outH;
                float[] mvpMatrix = VideoTransformMath.buildAspectScaleMvp(contentAspect, outputAspect);

                videoRebaser.beginSegment(segStartUs);

                // Run video and audio segment pipelines in lockstep so packets are interleaved
                // chronologically into MediaMuxer without large in-memory buffers.
                SegmentVideoPump videoPump = new SegmentVideoPump(
                        context, probe, segStartUs, segEndUs, spec,
                        renderer, eglCore, eglSurface, videoEncoder,
                        mvpMatrix, userTexMatrix, videoRebaser, videoClock,
                        minFrameIntervalUs, lastVideoRenderedPtsUs);

                SegmentAudioPump audioPump = hasAnyAudio
                        ? new SegmentAudioPump(context, probe, segStartUs, segEndUs,
                        spec.speed, targetSampleRate, targetChannels, audioEncoder,
                        totalAudioFramesEncoded)
                        : null;

                try {
                    videoPump.open();
                    if (audioPump != null) {
                        audioPump.open();
                    }

                    while (!videoPump.isDone() || (audioPump != null && !audioPump.isDone())) {
                        c.check();
                        boolean stepAudio = audioPump != null && !audioPump.isDone()
                                && (videoPump.isDone()
                                || audioPump.currentPtsUs() <= videoPump.currentPtsUs());
                        if (stepAudio) {
                            audioPump.step(c, mux);
                        } else if (!videoPump.isDone()) {
                            videoPump.step(c, mux);
                        }
                        drainVideoEncoder(videoEncoder, mux, false, c);
                        if (audioEncoder != null) {
                            drainAudioEncoder(audioEncoder, mux, false, c);
                        }
                    }

                    lastVideoRenderedPtsUs = videoPump.lastRenderedPtsUs;
                    long frameDurUs = Math.max(1L, Math.round((1_000_000.0 / Math.max(1, probe.frameRate)) / spec.speed));
                    videoRebaser.endSegment(frameDurUs);

                    // Keep audio frame count aligned with the exact video segment boundary for multi-clip sync.
                    if (audioEncoder != null && audioPump != null) {
                        long targetFramesAfterSeg = Math.round(
                                videoRebaser.getSegmentOutputOffsetUs() * (double) targetSampleRate / 1_000_000.0);
                        long missingFrames = targetFramesAfterSeg - totalAudioFramesEncoded[0];
                        if (missingFrames > 0L) {
                            feedSilenceToAudioEncoder(audioEncoder, targetSampleRate, targetChannels,
                                    missingFrames, totalAudioFramesEncoded, mux, c);
                        }
                    }
                } finally {
                    videoPump.close();
                    if (audioPump != null) {
                        audioPump.close();
                    }
                }
            }

            // Signal EOS on both encoders and drain remaining packets.
            videoEncoder.signalEndOfInputStream();
            if (audioEncoder != null) {
                signalAudioEncoderEos(audioEncoder, totalAudioFramesEncoded[0], targetSampleRate, c, mux);
            }

            boolean videoEos = false;
            boolean audioEos = (audioEncoder == null);
            while (!videoEos || !audioEos) {
                c.check();
                if (!videoEos) {
                    videoEos = drainVideoEncoder(videoEncoder, mux, true, c);
                }
                if (!audioEos) {
                    audioEos = drainAudioEncoder(audioEncoder, mux, true, c);
                }
            }

            if (!mux.isStarted()) {
                throw new IOException("编码器没有输出有效音视频格式，无法写入文件");
            }
            muxer.stop();
            muxerStopped = true;
            listener.onProgress(1.0f, "导出完成");

            long finalDurUs = Math.max(0L, videoRebaser.getSegmentOutputOffsetUs());
            return new TranscodeResult(first.width, first.height, outW, outH, bitrate, hasAnyAudio, finalDurUs);
        } finally {
            if (renderer != null) {
                try {
                    renderer.release();
                } catch (Exception ignored) {
                }
            }
            if (eglCore != null && eglSurface != null) {
                try {
                    eglCore.releaseSurface(eglSurface);
                } catch (Exception ignored) {
                }
            }
            if (eglCore != null) {
                try {
                    eglCore.release();
                } catch (Exception ignored) {
                }
            }
            if (encoderInputSurface != null) {
                try {
                    encoderInputSurface.release();
                } catch (Exception ignored) {
                }
            }
            if (videoEncoder != null) {
                try {
                    videoEncoder.stop();
                } catch (Exception ignored) {
                }
                try {
                    videoEncoder.release();
                } catch (Exception ignored) {
                }
            }
            if (audioEncoder != null) {
                try {
                    audioEncoder.stop();
                } catch (Exception ignored) {
                }
                try {
                    audioEncoder.release();
                } catch (Exception ignored) {
                }
            }
            if (muxer != null) {
                if (mux != null && mux.isStarted() && !muxerStopped) {
                    try {
                        muxer.stop();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    muxer.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static List<SegmentProbe> probeSegments(Context ctx, VideoEditSpec spec, Cancel cancel) throws IOException {
        List<SegmentProbe> probes = new ArrayList<>(spec.segments.size());
        for (VideoEditSpec.ClipSegment seg : spec.segments) {
            cancel.check();
            MediaExtractor ex = new MediaExtractor();
            try {
                ex.setDataSource(ctx, seg.uri, null);
                int vTrack = -1;
                int aTrack = -1;
                MediaFormat vFmt = null;
                MediaFormat aFmt = null;
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat f = ex.getTrackFormat(i);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    if (mime == null) {
                        continue;
                    }
                    if (vTrack < 0 && mime.startsWith("video/")) {
                        vTrack = i;
                        vFmt = f;
                    } else if (aTrack < 0 && mime.startsWith("audio/")) {
                        aTrack = i;
                        aFmt = f;
                    }
                }
                if (vTrack < 0 || vFmt == null) {
                    throw new IOException("所选视频缺少视频轨道，无法处理。");
                }
                int w = vFmt.getInteger(MediaFormat.KEY_WIDTH);
                int h = vFmt.getInteger(MediaFormat.KEY_HEIGHT);
                int rot = vFmt.containsKey(MediaFormat.KEY_ROTATION)
                        ? vFmt.getInteger(MediaFormat.KEY_ROTATION) : 0;
                int fps = extractFrameRate(vFmt);
                long durUs = vFmt.containsKey(MediaFormat.KEY_DURATION)
                        ? vFmt.getLong(MediaFormat.KEY_DURATION) : -1L;
                int sr = (aFmt != null && aFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        ? aFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
                int ch = (aFmt != null && aFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        ? aFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
                probes.add(new SegmentProbe(seg, vTrack, aTrack, w, h, rot, fps, durUs, sr, ch));
            } finally {
                ex.release();
            }
        }
        return probes;
    }

    private static int extractFrameRate(MediaFormat format) {
        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            try {
                int fps = format.getInteger(MediaFormat.KEY_FRAME_RATE);
                if (fps >= 1 && fps <= 120) {
                    return fps;
                }
            } catch (Exception ignored) {
                try {
                    float fps = format.getFloat(MediaFormat.KEY_FRAME_RATE);
                    if (fps >= 1f && fps <= 120f) {
                        return Math.round(fps);
                    }
                } catch (Exception ignored2) {
                }
            }
        }
        return 30;
    }

    private static boolean drainVideoEncoder(
            MediaCodec encoder, MuxerCoordinator mux, boolean waitForEos, Cancel cancel) throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            cancel.check();
            int idx = encoder.dequeueOutputBuffer(info, waitForEos ? CODEC_TIMEOUT_US : 0L);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false;
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                mux.setVideoFormat(encoder.getOutputFormat());
            } else if (idx >= 0) {
                ByteBuffer buf = encoder.getOutputBuffer(idx);
                if (buf != null && info.size > 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    mux.writePacket(true, buf, info);
                }
                encoder.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return true;
                }
            }
        }
    }

    private static boolean drainAudioEncoder(
            MediaCodec encoder, MuxerCoordinator mux, boolean waitForEos, Cancel cancel) throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            cancel.check();
            int idx = encoder.dequeueOutputBuffer(info, waitForEos ? CODEC_TIMEOUT_US : 0L);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false;
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                mux.setAudioFormat(encoder.getOutputFormat());
            } else if (idx >= 0) {
                ByteBuffer buf = encoder.getOutputBuffer(idx);
                if (buf != null && info.size > 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    mux.writePacket(false, buf, info);
                }
                encoder.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return true;
                }
            }
        }
    }

    private static void signalAudioEncoderEos(
            MediaCodec audioEncoder, long totalFrames, int sampleRate,
            Cancel cancel, MuxerCoordinator mux) throws IOException {
        while (true) {
            cancel.check();
            int inIdx = audioEncoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
            if (inIdx >= 0) {
                long ptsUs = Math.round(totalFrames * 1_000_000.0 / sampleRate);
                audioEncoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                return;
            }
            drainAudioEncoder(audioEncoder, mux, false, cancel);
        }
    }

    private static void feedSilenceToAudioEncoder(
            MediaCodec audioEncoder, int sampleRate, int channels,
            long frameCount, long[] totalFramesEncoded, MuxerCoordinator mux, Cancel cancel) throws IOException {
        long remaining = frameCount;
        int chunkFrames = 1024;
        byte[] zeros = new byte[chunkFrames * channels * 2];
        while (remaining > 0L) {
            cancel.check();
            int inIdx = audioEncoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
            if (inIdx < 0) {
                drainAudioEncoder(audioEncoder, mux, false, cancel);
                continue;
            }
            ByteBuffer inBuf = audioEncoder.getInputBuffer(inIdx);
            if (inBuf == null) {
                continue;
            }
            int maxFrames = Math.min((int) Math.min(remaining, chunkFrames), inBuf.capacity() / (channels * 2));
            int bytes = maxFrames * channels * 2;
            inBuf.clear();
            inBuf.put(zeros, 0, bytes);
            long ptsUs = Math.round(totalFramesEncoded[0] * 1_000_000.0 / sampleRate);
            audioEncoder.queueInputBuffer(inIdx, 0, bytes, ptsUs, 0);
            totalFramesEncoded[0] += maxFrames;
            remaining -= maxFrames;
            drainAudioEncoder(audioEncoder, mux, false, cancel);
        }
    }

    /** Coordinates lazy track registration, packet buffering before muxer start, and progress. */
    private static final class MuxerCoordinator {
        private final MediaMuxer muxer;
        private final boolean expectAudio;
        private final TimelineRebaser.ProgressTracker progressTracker;
        private final ProgressListener listener;
        private final List<PendingPacket> pending = new ArrayList<>();
        private int videoTrack = -1;
        private int audioTrack = -1;
        private boolean started = false;
        private long packetsWritten = 0L;

        MuxerCoordinator(MediaMuxer muxer, boolean expectAudio,
                         TimelineRebaser.ProgressTracker progressTracker,
                         ProgressListener listener) {
            this.muxer = muxer;
            this.expectAudio = expectAudio;
            this.progressTracker = progressTracker;
            this.listener = listener;
        }

        void setVideoFormat(MediaFormat format) {
            if (videoTrack < 0) {
                videoTrack = muxer.addTrack(format);
                maybeStart();
            }
        }

        void setAudioFormat(MediaFormat format) {
            if (audioTrack < 0) {
                audioTrack = muxer.addTrack(format);
                maybeStart();
            }
        }

        boolean isStarted() {
            return started;
        }

        void writePacket(boolean isVideo, ByteBuffer data, MediaCodec.BufferInfo info) {
            if (!started) {
                pending.add(new PendingPacket(isVideo, data, info));
                return;
            }
            writeDirect(isVideo, data, info);
        }

        private void maybeStart() {
            if (started) {
                return;
            }
            if (videoTrack >= 0 && (!expectAudio || audioTrack >= 0)) {
                muxer.start();
                started = true;
                pending.sort(Comparator.comparingLong(p -> p.info.presentationTimeUs));
                for (PendingPacket p : pending) {
                    writeDirect(p.isVideo, p.data, p.info);
                }
                pending.clear();
            }
        }

        private void writeDirect(boolean isVideo, ByteBuffer data, MediaCodec.BufferInfo info) {
            int track = isVideo ? videoTrack : audioTrack;
            if (track < 0) {
                return;
            }
            data.position(info.offset);
            data.limit(info.offset + info.size);
            muxer.writeSampleData(track, data, info);
            packetsWritten++;
            if (isVideo && (packetsWritten & 0x07) == 0) {
                listener.onProgress(progressTracker.update(info.presentationTimeUs), "编码封装中");
            }
        }
    }

    /** Pumps one segment of video frames through MediaExtractor -> MediaCodec decoder -> EGL/GL -> encoder. */
    private static final class SegmentVideoPump {
        private final Context context;
        private final SegmentProbe probe;
        private final long segStartUs;
        private final long segEndUs;
        private final VideoEditSpec spec;
        private final SurfaceTextureRenderer renderer;
        private final EglCore eglCore;
        private final EGLSurface eglSurface;
        private final MediaCodec videoEncoder;
        private final float[] mvpMatrix;
        private final float[] userTexMatrix;
        private final TimelineRebaser rebaser;
        private final TimelineRebaser.MonotonicClock clock;
        private final long minFrameIntervalUs;

        private MediaExtractor extractor;
        private MediaCodec decoder;
        private boolean inputDone = false;
        private boolean done = false;
        private long lastRenderedPtsUs;
        private long currentOutPtsUs;

        SegmentVideoPump(Context context, SegmentProbe probe, long segStartUs, long segEndUs,
                         VideoEditSpec spec, SurfaceTextureRenderer renderer,
                         EglCore eglCore, EGLSurface eglSurface, MediaCodec videoEncoder,
                         float[] mvpMatrix, float[] userTexMatrix,
                         TimelineRebaser rebaser, TimelineRebaser.MonotonicClock clock,
                         long minFrameIntervalUs, long lastRenderedPtsUs) {
            this.context = context;
            this.probe = probe;
            this.segStartUs = segStartUs;
            this.segEndUs = segEndUs;
            this.spec = spec;
            this.renderer = renderer;
            this.eglCore = eglCore;
            this.eglSurface = eglSurface;
            this.videoEncoder = videoEncoder;
            this.mvpMatrix = mvpMatrix;
            this.userTexMatrix = userTexMatrix;
            this.rebaser = rebaser;
            this.clock = clock;
            this.minFrameIntervalUs = minFrameIntervalUs;
            this.lastRenderedPtsUs = lastRenderedPtsUs;
            this.currentOutPtsUs = rebaser.getSegmentOutputOffsetUs();
        }

        void open() throws IOException {
            extractor = new MediaExtractor();
            extractor.setDataSource(context, probe.segment.uri, null);
            MediaFormat vFmt = extractor.getTrackFormat(probe.videoTrack);
            // Tell decoder to ignore rotation metadata; we apply rotation explicitly in OpenGL ES.
            vFmt.setInteger(MediaFormat.KEY_ROTATION, 0);
            String mime = vFmt.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            // Requirement 1: ALWAYS configure decoder with EGL-backed Surface BEFORE start().
            decoder.configure(vFmt, renderer.getDecoderSurface(), null, 0);
            decoder.start();

            extractor.selectTrack(probe.videoTrack);
            extractor.seekTo(segStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        }

        boolean isDone() {
            return done;
        }

        long currentPtsUs() {
            return currentOutPtsUs;
        }

        void step(Cancel cancel, MuxerCoordinator mux) throws Exception {
            cancel.check();
            if (!inputDone) {
                int inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                    int sampleSize = extractor.readSampleData(inBuf, 0);
                    long sampleTime = extractor.getSampleTime();
                    if (sampleSize < 0 || shouldStopVideoInput(sampleTime, segEndUs)) {
                        decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTime,
                                SampleFlags.forDecoderInput(extractor.getSampleFlags()));
                        extractor.advance();
                    }
                }
            }

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int outIdx = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US);
            if (outIdx >= 0) {
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                long rawPtsUs = info.presentationTimeUs;
                long rebasedPtsUs = rebaser.rebaseSample(rawPtsUs);
                boolean inSpan = isFrameInSegment(eos, rawPtsUs, rebasedPtsUs, segEndUs);
                boolean dropForSpeed = inSpan && spec.speed > 1.0f
                        && lastRenderedPtsUs >= 0L
                        && (rebasedPtsUs - lastRenderedPtsUs) < minFrameIntervalUs;

                if (inSpan && !dropForSpeed) {
                    long monotonicPtsUs = clock.next(rebasedPtsUs);
                    decoder.releaseOutputBuffer(outIdx, true);
                    renderer.awaitNewImage(cancel);
                    if (!spec.subtitles.isEmpty()) {
                        renderer.updateSubtitle(SubtitleParser.activeTextAt(spec.subtitles, monotonicPtsUs));
                    }
                    renderer.drawFrame(mvpMatrix, userTexMatrix);
                    eglCore.setPresentationTime(eglSurface, monotonicPtsUs * 1000L);
                    eglCore.swapBuffers(eglSurface);
                    lastRenderedPtsUs = monotonicPtsUs;
                    currentOutPtsUs = monotonicPtsUs;
                } else {
                    decoder.releaseOutputBuffer(outIdx, false);
                }

                if (shouldStopVideoOutput(eos, rawPtsUs, segEndUs)) {
                    done = true;
                }
            }
        }

        void close() {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception ignored) {
                }
                decoder.release();
                decoder = null;
            }
            if (extractor != null) {
                extractor.release();
                extractor = null;
            }
        }
    }

    /** Pumps one segment of audio through MediaExtractor -> decoder -> PCM stretch -> AAC encoder. */
    private static final class SegmentAudioPump {
        private final Context context;
        private final SegmentProbe probe;
        private final long segStartUs;
        private final long segEndUs;
        private final float speed;
        private final int targetSampleRate;
        private final int targetChannels;
        private final MediaCodec audioEncoder;
        private final long[] totalFramesEncoded;
        private final PcmTimeStretcher stretcher;

        private MediaExtractor extractor;
        private MediaCodec decoder;
        private int srcSampleRate;
        private int srcChannels;
        private int srcPcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
        private boolean inputDone = false;
        private boolean decoderDone = false;
        private boolean flushed = false;
        private boolean done = false;
        private short[] drainBuf = new short[4096];

        SegmentAudioPump(Context context, SegmentProbe probe, long segStartUs, long segEndUs,
                         float speed, int targetSampleRate, int targetChannels,
                         MediaCodec audioEncoder, long[] totalFramesEncoded) {
            this.context = context;
            this.probe = probe;
            this.segStartUs = segStartUs;
            this.segEndUs = segEndUs;
            this.speed = speed;
            this.targetSampleRate = targetSampleRate;
            this.targetChannels = targetChannels;
            this.audioEncoder = audioEncoder;
            this.totalFramesEncoded = totalFramesEncoded;
            this.stretcher = new PcmTimeStretcher(targetSampleRate, targetChannels, speed);
            this.srcSampleRate = probe.audioSampleRate > 0 ? probe.audioSampleRate : targetSampleRate;
            this.srcChannels = probe.audioChannels > 0 ? probe.audioChannels : targetChannels;
        }

        void open() throws IOException {
            if (probe.audioTrack < 0) {
                // Segment has no audio track; silence will be padded at segment end.
                done = true;
                return;
            }
            extractor = new MediaExtractor();
            extractor.setDataSource(context, probe.segment.uri, null);
            MediaFormat aFmt = extractor.getTrackFormat(probe.audioTrack);
            if (aFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                srcPcmEncoding = aFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
            }
            String mime = aFmt.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(aFmt, null, null, 0);
            decoder.start();

            extractor.selectTrack(probe.audioTrack);
            extractor.seekTo(segStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        }

        boolean isDone() {
            return done;
        }

        long currentPtsUs() {
            return Math.round(totalFramesEncoded[0] * 1_000_000.0 / targetSampleRate);
        }

        void step(Cancel cancel, MuxerCoordinator mux) throws Exception {
            cancel.check();
            if (done) {
                return;
            }
            if (!inputDone) {
                int inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                    int size = extractor.readSampleData(inBuf, 0);
                    long time = extractor.getSampleTime();
                    if (size < 0 || time < 0L || time > segEndUs) {
                        decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, size, time,
                                SampleFlags.forDecoderInput(extractor.getSampleFlags()));
                        extractor.advance();
                    }
                }
            }

            if (!decoderDone) {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                int outIdx = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = decoder.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        srcPcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        feedDecodedPcm(outBuf, info, cancel);
                    }
                    decoder.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decoderDone = true;
                    }
                }
            }

            if (decoderDone && !flushed) {
                stretcher.flush(cancel);
                flushed = true;
            }

            drainStretchedToEncoder(cancel, mux);

            if (decoderDone && flushed && stretcher.availableOutputFrames() == 0) {
                done = true;
            }
        }

        private void feedDecodedPcm(ByteBuffer buf, MediaCodec.BufferInfo info, Cancel cancel) throws Cancel.Stop {
            int bytesPerSample = bytesPerPcmSample(srcPcmEncoding);
            int bytesPerFrame = Math.max(1, srcChannels) * bytesPerSample;
            int totalFrames = info.size / bytesPerFrame;
            if (totalFrames <= 0) {
                return;
            }
            long bufStartUs = info.presentationTimeUs;
            long bufDurUs = Math.round(totalFrames * 1_000_000.0 / srcSampleRate);
            long bufEndUs = bufStartUs + bufDurUs;

            // Drop pre-roll PCM before segStartUs and trailing PCM past segEndUs.
            if (bufEndUs <= segStartUs || bufStartUs >= segEndUs) {
                return;
            }
            int skipHead = 0;
            if (bufStartUs < segStartUs) {
                skipHead = (int) Math.min(totalFrames,
                        Math.round((segStartUs - bufStartUs) * (double) srcSampleRate / 1_000_000.0));
            }
            int keepEnd = totalFrames;
            if (bufEndUs > segEndUs) {
                keepEnd = (int) Math.max(skipHead,
                        Math.round((segEndUs - bufStartUs) * (double) srcSampleRate / 1_000_000.0));
            }
            int keepFrames = Math.min(totalFrames - skipHead, keepEnd - skipHead);
            if (keepFrames <= 0) {
                return;
            }

            short[] srcPcm = decodePcmToShorts(buf, info.offset + skipHead * bytesPerFrame,
                    keepFrames * srcChannels, srcPcmEncoding);

            short[] adapted = adaptChannelsAndRate(srcPcm, keepFrames, srcChannels, srcSampleRate,
                    targetChannels, targetSampleRate);
            int adaptedFrames = adapted.length / targetChannels;
            stretcher.feed(adapted, 0, adaptedFrames, cancel);
        }

        private void drainStretchedToEncoder(Cancel cancel, MuxerCoordinator mux) throws IOException {
            while (stretcher.availableOutputFrames() > 0) {
                cancel.check();
                int inIdx = audioEncoder.dequeueInputBuffer(0L);
                if (inIdx < 0) {
                    drainAudioEncoder(audioEncoder, mux, false, cancel);
                    return;
                }
                ByteBuffer inBuf = audioEncoder.getInputBuffer(inIdx);
                if (inBuf == null) {
                    return;
                }
                int maxFrames = Math.min(stretcher.availableOutputFrames(), inBuf.capacity() / (targetChannels * 2));
                if (maxFrames <= 0) {
                    return;
                }
                if (drainBuf.length < maxFrames * targetChannels) {
                    drainBuf = new short[maxFrames * targetChannels];
                }
                int drained = stretcher.drain(drainBuf, 0, maxFrames);
                inBuf.clear();
                inBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(drainBuf, 0, drained * targetChannels);
                int bytes = drained * targetChannels * 2;
                long ptsUs = Math.round(totalFramesEncoded[0] * 1_000_000.0 / targetSampleRate);
                audioEncoder.queueInputBuffer(inIdx, 0, bytes, ptsUs, 0);
                totalFramesEncoded[0] += drained;
            }
        }

        void close() {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception ignored) {
                }
                decoder.release();
                decoder = null;
            }
            if (extractor != null) {
                extractor.release();
                extractor = null;
            }
        }

        private static short[] adaptChannelsAndRate(
                short[] src, int frames, int srcCh, int srcRate, int dstCh, int dstRate) {
            short[] chAdapted;
            if (srcCh == dstCh) {
                chAdapted = src;
            } else {
                chAdapted = new short[frames * dstCh];
                for (int f = 0; f < frames; f++) {
                    if (dstCh == 1) {
                        int sum = 0;
                        for (int c = 0; c < srcCh; c++) {
                            sum += src[f * srcCh + c];
                        }
                        chAdapted[f] = (short) (sum / Math.max(1, srcCh));
                    } else {
                        short left = src[f * srcCh];
                        short right = srcCh > 1 ? src[f * srcCh + 1] : left;
                        chAdapted[f * 2] = left;
                        chAdapted[f * 2 + 1] = right;
                    }
                }
            }
            if (srcRate == dstRate || frames <= 1) {
                return chAdapted;
            }
            int dstFrames = Math.max(1, (int) Math.round(frames * (double) dstRate / srcRate));
            short[] resampled = new short[dstFrames * dstCh];
            double ratio = (frames - 1) / (double) Math.max(1, dstFrames - 1);
            for (int i = 0; i < dstFrames; i++) {
                double pos = i * ratio;
                int i0 = (int) Math.floor(pos);
                int i1 = Math.min(frames - 1, i0 + 1);
                double frac = pos - i0;
                for (int c = 0; c < dstCh; c++) {
                    double v = chAdapted[i0 * dstCh + c] * (1.0 - frac) + chAdapted[i1 * dstCh + c] * frac;
                    resampled[i * dstCh + c] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(v)));
                }
            }
            return resampled;
        }
    }
}
