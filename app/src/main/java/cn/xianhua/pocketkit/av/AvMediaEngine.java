package cn.xianhua.pocketkit.av;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.view.Surface;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.SampleFlags;
import cn.xianhua.pocketkit.media.VideoTool;
import cn.xianhua.pocketkit.voice.AndroidAudioIo;
import cn.xianhua.pocketkit.voice.PcmTrackStore;
import cn.xianhua.pocketkit.voice.VoiceProcessor;

/**
 * Offline Android platform media processing engine for {@code AvWorkbenchActivity}.
 * Uses {@link MediaExtractor}, {@link MediaMuxer}, {@link MediaCodec}, and
 * {@link MediaMetadataRetriever} with cooperative cancellation and zero third-party native SDKs.
 */
public final class AvMediaEngine {
    private AvMediaEngine() {
    }

    /** Mono float PCM buffer used by AvWorkbenchActivity and AvPreviewController. */
    public static final class AudioData {
        public final float[] samples;
        public final int sampleRate;

        public AudioData(float[] samples, int sampleRate) {
            this.samples = samples;
            this.sampleRate = sampleRate;
        }

        public double seconds() {
            return sampleRate <= 0 ? 0.0 : samples.length / (double) sampleRate;
        }
    }

    /** Decodes any Android-supported audio URI into mono float PCM via {@link AndroidAudioIo#decodeToStore}. */
    public static AudioData decodeAudio(Context context, Uri uri,
                                        VoiceProcessor.Cancellation cancel) throws Exception {
        try (PcmTrackStore store = AndroidAudioIo.decodeToStore(context, uri, context.getCacheDir(), null, cancel)) {
            long totalFrames = store.totalFrames();
            if (totalFrames > Integer.MAX_VALUE / 2) {
                throw new IOException("音频过长，超出单缓冲加载上限");
            }
            int frames = (int) totalFrames;
            int channels = store.channels();
            float[] mono = new float[frames];
            float[] chunk = new float[PcmTrackStore.CHUNK_FRAMES * channels];
            int offset = 0;
            while (offset < frames) {
                if (cancel != null) cancel.throwIfCancelled();
                int batch = Math.min(PcmTrackStore.CHUNK_FRAMES, frames - offset);
                int got = store.readFrames(offset, chunk, batch);
                if (got <= 0) break;
                if (channels == 1) {
                    System.arraycopy(chunk, 0, mono, offset, got);
                } else {
                    for (int i = 0; i < got; i++) {
                        mono[offset + i] = 0.5f * (chunk[i * 2] + chunk[i * 2 + 1]);
                    }
                }
                offset += got;
            }
            if (offset < frames) {
                mono = Arrays.copyOf(mono, offset);
            }
            return new AudioData(mono, store.sampleRate());
        }
    }

    public static long probeDurationMs(Context context, Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            String value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return value == null ? 0L : Math.max(0L, Long.parseLong(value));
        } catch (Exception ignored) {
            return 0L;
        } finally {
            try { retriever.release(); } catch (Exception ignored) { }
        }
    }

    public static boolean hasVideoTrack(Context context, Uri uri) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) return true;
            }
            return false;
        } catch (Exception ignored) {
            return false;
        } finally {
            try { extractor.release(); } catch (Exception ignored) { }
        }
    }

    /** Extracts a strip of small video thumbnails for {@link MediaTimelineView}. */
    public static List<Bitmap> extractThumbnails(Context context, Uri uri, int count, Cancel cancel) {
        List<Bitmap> result = new ArrayList<>();
        if (count <= 0) return result;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            String durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durationMs = durStr == null ? 0L : Math.max(0L, Long.parseLong(durStr));
            if (durationMs <= 0L) return result;
            for (int i = 0; i < count; i++) {
                if (cancel != null && cancel.isCancelled()) break;
                long timeUs = Math.round(((i + 0.5) / count) * durationMs * 1000.0);
                Bitmap frame;
                if (Build.VERSION.SDK_INT >= 27) {
                    frame = retriever.getScaledFrameAtTime(timeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 120, 80);
                } else {
                    Bitmap raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    if (raw != null) {
                        frame = Bitmap.createScaledBitmap(raw, 120, 80, true);
                        if (frame != raw) raw.recycle();
                    } else {
                        frame = null;
                    }
                }
                if (frame != null) result.add(frame);
            }
        } catch (Exception ignored) {
            // Best-effort thumbnail strip; timeline remains usable without thumbnails.
        } finally {
            try { retriever.release(); } catch (Exception ignored) { }
        }
        return result;
    }

    /** Writes mono PCM float samples into a standard 16-bit PCM WAV file. */
    public static void writePcmToWav(File outFile, AudioData audio,
                                     VoiceProcessor.Cancellation cancel) throws Exception {
        long pcmBytes = audio.samples.length * 2L;
        if (pcmBytes > 0xfffffff0L) throw new IOException("音频过大，无法写入 WAV");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(outFile)))) {
            out.write("RIFF".getBytes(StandardCharsets.US_ASCII));
            writeLe32(out, 36 + pcmBytes);
            out.write("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
            writeLe32(out, 16);
            writeLe16(out, 1);
            writeLe16(out, 1);
            writeLe32(out, audio.sampleRate);
            writeLe32(out, audio.sampleRate * 2L);
            writeLe16(out, 2);
            writeLe16(out, 16);
            out.write("data".getBytes(StandardCharsets.US_ASCII));
            writeLe32(out, pcmBytes);
            for (int i = 0; i < audio.samples.length; i++) {
                if ((i & 8191) == 0 && cancel != null) cancel.throwIfCancelled();
                float v = Math.max(-1f, Math.min(1f, audio.samples[i]));
                int s = Math.round(v * (v < 0 ? 32768f : 32767f));
                writeLe16(out, s);
            }
            out.flush();
        }
    }

    /** Encodes mono PCM float samples into an AAC/M4A file using Android platform MediaCodec + MediaMuxer. */
    public static void encodePcmToM4a(File outFile, AudioData audio,
                                      VoiceProcessor.Cancellation cancel) throws Exception {
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        try {
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, audio.sampleRate, 1);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int trackIndex = -1;
            boolean muxerStarted = false;
            boolean inputDone = false;
            boolean outputDone = false;
            int sampleOffset = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!outputDone) {
                if (cancel != null) cancel.throwIfCancelled();
                if (!inputDone) {
                    int inIdx = encoder.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                        if (inBuf == null) throw new IOException("AAC 编码器输入缓冲为空");
                        inBuf.clear();
                        inBuf.order(ByteOrder.LITTLE_ENDIAN);
                        if (sampleOffset >= audio.samples.length) {
                            encoder.queueInputBuffer(inIdx, 0, 0,
                                    Math.round(sampleOffset * 1_000_000.0 / audio.sampleRate),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            int maxSamples = Math.min(inBuf.remaining() / 2, audio.samples.length - sampleOffset);
                            long ptsUs = Math.round(sampleOffset * 1_000_000.0 / audio.sampleRate);
                            for (int i = 0; i < maxSamples; i++) {
                                float v = Math.max(-1f, Math.min(1f, audio.samples[sampleOffset + i]));
                                short s = (short) Math.round(v * (v < 0 ? 32768f : 32767f));
                                inBuf.putShort(s);
                            }
                            sampleOffset += maxSamples;
                            encoder.queueInputBuffer(inIdx, 0, maxSamples * 2, ptsUs, 0);
                        }
                    }
                }
                int outIdx = encoder.dequeueOutputBuffer(info, 10_000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0 && muxerStarted
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        muxer.writeSampleData(trackIndex, outBuf, info);
                    }
                    encoder.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }
            if (!muxerStarted) throw new IOException("AAC 编码器未输出音频轨");
            muxer.stop();
        } finally {
            if (encoder != null) {
                try { encoder.stop(); } catch (Exception ignored) { }
                encoder.release();
            }
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) { }
            }
        }
    }

    /**
     * Extracts the audio track from a video/audio source into {@code outFile}.
     * Delegates to {@link VideoTool#remuxAudio(Context, Uri, File)} when copying the full span.
     */
    public static String extractAudio(Context context, Uri uri, long startMs, long endMs,
                                      long totalDurationMs, File outFile, Cancel cancel) throws Exception {
        boolean fullSpan = startMs <= 0L && (totalDurationMs <= 0L || endMs >= totalDurationMs - 100L);
        if (fullSpan) {
            return VideoTool.remuxAudio(context, uri, outFile);
        }
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(context, uri, null);
            int audioTrack = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    audioFormat = fmt;
                    break;
                }
            }
            if (audioTrack < 0) throw new IOException("该文件没有音轨，无法提取音频。");
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int dst = muxer.addTrack(audioFormat);
            extractor.selectTrack(audioTrack);
            long startUs = Math.max(0L, startMs) * 1000L;
            long endUs = endMs <= 0L || endMs >= Long.MAX_VALUE / 2000L ? Long.MAX_VALUE : endMs * 1000L;
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            muxer.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer buffer = ByteBuffer.allocate(512 * 1024);
            long written = 0;
            while (true) {
                if (cancel != null) cancel.check();
                long pts = extractor.getSampleTime();
                if (pts < 0 || pts > endUs) break;
                int size = extractor.readSampleData(buffer, 0);
                if (size < 0) break;
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = Math.max(0L, pts - startUs);
                info.flags = SampleFlags.forMuxer(extractor.getSampleFlags());
                muxer.writeSampleData(dst, buffer, info);
                written += size;
                extractor.advance();
            }
            muxer.stop();
            if (written == 0) throw new IOException("所选时间段内没有可提取的音频数据");
            return audioFormat.getString(MediaFormat.KEY_MIME);
        } finally {
            extractor.release();
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) { }
            }
        }
    }

    /** Lossless video trim (copies video and audio tracks without re-encoding). */
    public static void trimVideo(Context context, Uri uri, long startMs, long endMs,
                                 boolean includeAudio, File outFile, Cancel cancel) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(context, uri, null);
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int trackCount = extractor.getTrackCount();
            int[] dstTracks = new int[trackCount];
            boolean hasVideo = false;
            int rotation = 0;
            for (int i = 0; i < trackCount; i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime == null) { dstTracks[i] = -1; continue; }
                if (!includeAudio && mime.startsWith("audio/")) { dstTracks[i] = -1; continue; }
                if (mime.startsWith("video/")) {
                    hasVideo = true;
                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = fmt.getInteger(MediaFormat.KEY_ROTATION);
                    }
                }
                try {
                    dstTracks[i] = muxer.addTrack(fmt);
                } catch (Exception ignored) {
                    dstTracks[i] = -1;
                }
            }
            if (!hasVideo) throw new IOException("该文件没有视频轨道。");
            if (rotation != 0) muxer.setOrientationHint(rotation);
            muxer.start();

            long startUs = Math.max(0L, startMs) * 1000L;
            long endUs = endMs <= 0L || endMs >= Long.MAX_VALUE / 2000L ? Long.MAX_VALUE : endMs * 1000L;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            long written = 0;

            for (int i = 0; i < trackCount; i++) {
                if (dstTracks[i] < 0) continue;
                extractor.selectTrack(i);
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                while (true) {
                    if (cancel != null) cancel.check();
                    long pts = extractor.getSampleTime();
                    if (pts < 0 || pts > endUs) break;
                    int size = extractor.readSampleData(buffer, 0);
                    if (size < 0) break;
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = Math.max(0L, pts - startUs);
                    info.flags = SampleFlags.forMuxer(extractor.getSampleFlags());
                    muxer.writeSampleData(dstTracks[i], buffer, info);
                    written += size;
                    extractor.advance();
                }
                extractor.unselectTrack(i);
            }
            muxer.stop();
            if (written == 0) throw new IOException("所选时间段内没有可复制的视频数据");
        } finally {
            extractor.release();
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) { }
            }
        }
    }

    /** Replaces the audio track of a video with another audio source (lossless video copy + muxed audio). */
    public static void replaceVideoAudio(Context context, Uri videoUri, Uri audioUri,
                                         long startMs, long endMs, File outFile, Cancel cancel) throws Exception {
        MediaExtractor videoEx = new MediaExtractor();
        MediaExtractor audioEx = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            videoEx.setDataSource(context, videoUri, null);
            int videoTrack = -1;
            MediaFormat videoFmt = null;
            int rotation = 0;
            for (int i = 0; i < videoEx.getTrackCount(); i++) {
                MediaFormat fmt = videoEx.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    videoFmt = fmt;
                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) rotation = fmt.getInteger(MediaFormat.KEY_ROTATION);
                    break;
                }
            }
            if (videoTrack < 0) throw new IOException("源文件中没有视频轨道。");

            audioEx.setDataSource(context, audioUri, null);
            int audioTrack = -1;
            MediaFormat audioFmt = null;
            for (int i = 0; i < audioEx.getTrackCount(); i++) {
                MediaFormat fmt = audioEx.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    audioFmt = fmt;
                    break;
                }
            }
            if (audioTrack < 0) throw new IOException("替换音频文件中没有可用音轨。");

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outVideo = muxer.addTrack(videoFmt);
            int outAudio;
            try {
                outAudio = muxer.addTrack(audioFmt);
            } catch (Exception unsupportedFormat) {
                throw new IOException("MP4 容器不支持直接封装该音频格式（"
                        + audioFmt.getString(MediaFormat.KEY_MIME) + "），请先在「转换」标签转为 M4A 后再替换。", unsupportedFormat);
            }
            if (rotation != 0) muxer.setOrientationHint(rotation);
            muxer.start();

            long startUs = Math.max(0L, startMs) * 1000L;
            long endUs = endMs <= 0L || endMs >= Long.MAX_VALUE / 2000L ? Long.MAX_VALUE : endMs * 1000L;
            long spanUs = endUs == Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0L, endUs - startUs);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);

            videoEx.selectTrack(videoTrack);
            videoEx.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            long maxVideoPts = 0L;
            while (true) {
                if (cancel != null) cancel.check();
                long pts = videoEx.getSampleTime();
                if (pts < 0 || pts > endUs) break;
                int size = videoEx.readSampleData(buffer, 0);
                if (size < 0) break;
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = Math.max(0L, pts - startUs);
                maxVideoPts = Math.max(maxVideoPts, info.presentationTimeUs);
                info.flags = SampleFlags.forMuxer(videoEx.getSampleFlags());
                muxer.writeSampleData(outVideo, buffer, info);
                videoEx.advance();
            }

            long audioLimitUs = spanUs == Long.MAX_VALUE ? (maxVideoPts > 0L ? maxVideoPts : Long.MAX_VALUE) : spanUs;
            audioEx.selectTrack(audioTrack);
            audioEx.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            while (true) {
                if (cancel != null) cancel.check();
                long pts = audioEx.getSampleTime();
                if (pts < 0 || pts > audioLimitUs) break;
                int size = audioEx.readSampleData(buffer, 0);
                if (size < 0) break;
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = Math.max(0L, pts);
                info.flags = SampleFlags.forMuxer(audioEx.getSampleFlags());
                muxer.writeSampleData(outAudio, buffer, info);
                audioEx.advance();
            }
            muxer.stop();
        } finally {
            videoEx.release();
            audioEx.release();
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) { }
            }
        }
    }

    /** Re-encodes video span into H.264/MP4 (copies audio track losslessly). */
    public static String compressVideo(Context context, Uri uri, int resolutionIndex, int bitrateIndex,
                                       long startMs, long endMs, File outFile, Cancel cancel) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        Surface inputSurface = null;
        try {
            extractor.setDataSource(context, uri, null);
            int videoTrack = -1;
            MediaFormat videoFormat = null;
            int audioTrack = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (videoTrack < 0 && mime.startsWith("video/")) {
                    videoTrack = i;
                    videoFormat = fmt;
                } else if (audioTrack < 0 && mime.startsWith("audio/")) {
                    audioTrack = i;
                    audioFormat = fmt;
                }
            }
            if (videoTrack < 0) throw new IOException("该文件没有视频轨道。");

            int srcW = videoFormat.getInteger(MediaFormat.KEY_WIDTH);
            int srcH = videoFormat.getInteger(MediaFormat.KEY_HEIGHT);
            int rotation = videoFormat.containsKey(MediaFormat.KEY_ROTATION)
                    ? videoFormat.getInteger(MediaFormat.KEY_ROTATION) : 0;
            int[] size = VideoTool.targetSize(srcW, srcH, resolutionIndex);
            int outW = size[0];
            int outH = size[1];
            int bitrate = VideoTool.targetBitrate(outW, outH, bitrateIndex);
            int fps = 30;
            if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                try {
                    int reported = videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE);
                    if (reported >= 1 && reported <= 120) fps = reported;
                } catch (Exception ignored) { }
            }

            decoder = MediaCodec.createDecoderByType(videoFormat.getString(MediaFormat.KEY_MIME));
            decoder.configure(videoFormat, null, null, 0);
            decoder.start();

            MediaFormat encodeFormat = MediaFormat.createVideoFormat("video/avc", outW, outH);
            encodeFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            encodeFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            encodeFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            encodeFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType("video/avc");
            encoder.configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = encoder.createInputSurface();
            encoder.start();
            decoder.setOutputSurface(inputSurface);

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outVideoTrack = -1;
            int outAudioTrack = audioTrack >= 0 ? muxer.addTrack(audioFormat) : -1;
            if (rotation != 0) muxer.setOrientationHint(rotation);
            boolean muxerStarted = false;

            long startUs = Math.max(0L, startMs) * 1000L;
            long endUs = endMs <= 0L || endMs >= Long.MAX_VALUE / 2000L ? Long.MAX_VALUE : endMs * 1000L;
            extractor.selectTrack(videoTrack);
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            boolean inputDone = false;
            boolean outputDone = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!outputDone) {
                if (cancel != null) cancel.check();
                if (!inputDone) {
                    int inIdx = decoder.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer buf = decoder.getInputBuffer(inIdx);
                        int sampleSize = extractor.readSampleData(buf, 0);
                        long pts = extractor.getSampleTime();
                        if (sampleSize < 0 || pts > endUs) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, Math.max(0L, pts - startUs),
                                    SampleFlags.forDecoderInput(extractor.getSampleFlags()));
                            extractor.advance();
                        }
                    }
                }
                int decOut = decoder.dequeueOutputBuffer(info, 10_000);
                if (decOut >= 0) {
                    decoder.releaseOutputBuffer(decOut, true);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoder.signalEndOfInputStream();
                    }
                }
                int encOut = encoder.dequeueOutputBuffer(info, 10_000);
                if (encOut == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outVideoTrack = muxer.addTrack(encoder.getOutputFormat());
                    if (!muxerStarted) {
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (encOut >= 0) {
                    ByteBuffer encoded = encoder.getOutputBuffer(encOut);
                    if (encoded != null && info.size > 0 && muxerStarted
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        encoded.position(info.offset);
                        encoded.limit(info.offset + info.size);
                        muxer.writeSampleData(outVideoTrack, encoded, info);
                    }
                    encoder.releaseOutputBuffer(encOut, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }
            if (!muxerStarted) throw new IOException("编码器未输出视频格式");

            if (outAudioTrack >= 0) {
                extractor.unselectTrack(videoTrack);
                extractor.selectTrack(audioTrack);
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
                ByteBuffer audioBuf = ByteBuffer.allocate(256 * 1024);
                while (true) {
                    if (cancel != null) cancel.check();
                    int n = extractor.readSampleData(audioBuf, 0);
                    long pts = extractor.getSampleTime();
                    if (n < 0 || pts > endUs) break;
                    audioInfo.offset = 0;
                    audioInfo.size = n;
                    audioInfo.presentationTimeUs = Math.max(0L, pts - startUs);
                    audioInfo.flags = SampleFlags.forMuxer(extractor.getSampleFlags());
                    muxer.writeSampleData(outAudioTrack, audioBuf, audioInfo);
                    extractor.advance();
                }
            }
            muxer.stop();
            return srcW + "×" + srcH + " → " + outW + "×" + outH + "（" + (bitrate / 1_000_000) + " Mbps）";
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) { }
                decoder.release();
            }
            if (encoder != null) {
                try { encoder.stop(); } catch (Exception ignored) { }
                encoder.release();
            }
            if (inputSurface != null) {
                try { inputSurface.release(); } catch (Exception ignored) { }
            }
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) { }
            }
            extractor.release();
        }
    }

    private static void writeLe16(DataOutputStream out, int value) throws IOException {
        out.writeByte(value & 0xff);
        out.writeByte((value >>> 8) & 0xff);
    }

    private static void writeLe32(DataOutputStream out, long value) throws IOException {
        out.writeByte((int) (value & 0xff));
        out.writeByte((int) ((value >>> 8) & 0xff));
        out.writeByte((int) ((value >>> 16) & 0xff));
        out.writeByte((int) ((value >>> 24) & 0xff));
    }
}
