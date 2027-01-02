package cn.xianhua.pocketkit.av;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.SampleBuffer;
import cn.xianhua.pocketkit.media.SampleFlags;
import cn.xianhua.pocketkit.media.video.LosslessRemuxer;
import cn.xianhua.pocketkit.media.video.VideoEditSpec;
import cn.xianhua.pocketkit.media.video.VideoTranscoder;
import cn.xianhua.pocketkit.voice.AndroidAudioIo;
import cn.xianhua.pocketkit.voice.PcmFrameSource;
import cn.xianhua.pocketkit.voice.PcmTrackStore;
import cn.xianhua.pocketkit.voice.VoiceProcessor;

/**
 * Offline Android platform media processing engine for {@code AvWorkbenchActivity}.
 * Delegates streaming audio I/O, WAV/M4A export, lossless video remux, and H.264 video transcoding
 * to the hardened {@link AndroidAudioIo}, {@link LosslessRemuxer}, and {@link VideoTranscoder}
 * pipelines on {@code master}.
 */
public final class AvMediaEngine {
    private static final long OPEN_END_MS = Long.MAX_VALUE / 2000L;

    private AvMediaEngine() {
    }

    /** Mono float PCM buffer used for short in-memory operations and compatibility adapters. */
    public static final class AudioData {
        public final float[] samples;
        public final int sampleRate;

        public AudioData(float[] samples, int sampleRate) {
            this.samples = samples == null ? new float[0] : samples;
            this.sampleRate = sampleRate;
        }

        public double seconds() {
            return sampleRate <= 0 ? 0.0 : samples.length / (double) sampleRate;
        }
    }

    /** Pure-Java {@link PcmFrameSource} adapter over an in-memory mono {@link AudioData} buffer. */
    public static PcmFrameSource asFrameSource(AudioData audio) {
        if (audio == null) {
            throw new IllegalArgumentException("音频数据为空");
        }
        return new FloatArrayFrameSource(audio.samples, audio.sampleRate);
    }

    /**
     * Pure-Java non-copying {@link PcmFrameSource} view sliced to {@code [startMs, endMs]}.
     * If {@code endMs <= 0} or {@code endMs >= OPEN_END_MS}, the slice extends to the end of {@code source}.
     */
    public static PcmFrameSource sliceFrameSource(PcmFrameSource source, long startMs, long endMs) {
        if (source == null) {
            throw new IllegalArgumentException("音频源为空");
        }
        long total = source.totalFrames();
        int rate = source.sampleRate();
        if (total <= 0L || rate <= 0) {
            return new SlicedFrameSource(source, 0L, 0L);
        }
        long startFrame = AvTimelineMath.clamp(Math.round(Math.max(0L, startMs) * (rate / 1000.0)), 0L, total);
        long endFrame = (endMs <= 0L || endMs >= OPEN_END_MS)
                ? total
                : AvTimelineMath.clamp(Math.round(endMs * (rate / 1000.0)), startFrame, total);
        return new SlicedFrameSource(source, startFrame, Math.max(0L, endFrame - startFrame));
    }

    /** Copies any {@link PcmFrameSource} into a new disk-backed {@link PcmTrackStore} in bounded chunks. */
    public static PcmTrackStore copyToTrackStore(PcmFrameSource source, File cacheDir,
                                                 VoiceProcessor.Cancellation cancel) throws Exception {
        if (source == null || source.totalFrames() <= 0L) {
            throw new IOException("所选音频区间为空");
        }
        PcmTrackStore out = PcmTrackStore.create(cacheDir, source.sampleRate(), source.channels());
        boolean succeeded = false;
        try {
            int channels = source.channels();
            float[] buf = new float[PcmTrackStore.CHUNK_FRAMES * channels];
            long total = source.totalFrames();
            long pos = 0L;
            while (pos < total) {
                if (cancel != null) cancel.throwIfCancelled();
                int batch = (int) Math.min(PcmTrackStore.CHUNK_FRAMES, total - pos);
                int got = source.readFrames(pos, buf, batch);
                if (got <= 0) break;
                out.appendInterleavedFloats(buf, got);
                pos += got;
            }
            if (out.totalFrames() <= 0L) {
                throw new IOException("所选音频区间为空");
            }
            succeeded = true;
            return out;
        } finally {
            if (!succeeded) out.close();
        }
    }

    /**
     * Concatenates multiple {@link PcmFrameSource} segments into a single disk-backed
     * {@link PcmTrackStore} using bounded chunk memory.
     */
    public static PcmTrackStore concatFrameSources(List<PcmFrameSource> sources, File cacheDir,
                                                   VoiceProcessor.Cancellation cancel) throws Exception {
        if (sources == null || sources.isEmpty()) {
            throw new IOException("没有可拼接的音频分段");
        }
        int sampleRate = 0;
        int channels = 1;
        for (PcmFrameSource s : sources) {
            if (s != null && s.totalFrames() > 0L && s.sampleRate() > 0) {
                sampleRate = s.sampleRate();
                channels = Math.max(1, s.channels());
                break;
            }
        }
        if (sampleRate <= 0) {
            throw new IOException("所选音频分段为空");
        }
        PcmTrackStore out = PcmTrackStore.create(cacheDir, sampleRate, channels);
        boolean succeeded = false;
        try {
            float[] buf = new float[PcmTrackStore.CHUNK_FRAMES * channels];
            for (PcmFrameSource src : sources) {
                if (src == null || src.totalFrames() <= 0L) continue;
                int srcCh = Math.max(1, src.channels());
                float[] readBuf = (srcCh == channels) ? buf : new float[PcmTrackStore.CHUNK_FRAMES * srcCh];
                long total = src.totalFrames();
                long pos = 0L;
                while (pos < total) {
                    if (cancel != null) cancel.throwIfCancelled();
                    int batch = (int) Math.min(PcmTrackStore.CHUNK_FRAMES, total - pos);
                    int got = src.readFrames(pos, readBuf, batch);
                    if (got <= 0) break;
                    if (srcCh == channels) {
                        out.appendInterleavedFloats(readBuf, got);
                    } else if (srcCh == 1 && channels == 2) {
                        for (int i = 0; i < got; i++) {
                            buf[i * 2] = readBuf[i];
                            buf[i * 2 + 1] = readBuf[i];
                        }
                        out.appendInterleavedFloats(buf, got);
                    } else {
                        for (int i = 0; i < got; i++) {
                            buf[i] = 0.5f * (readBuf[i * 2] + readBuf[i * 2 + 1]);
                        }
                        out.appendInterleavedFloats(buf, got);
                    }
                    pos += got;
                }
            }
            if (out.totalFrames() <= 0L) {
                throw new IOException("所选音频分段为空");
            }
            succeeded = true;
            return out;
        } finally {
            if (!succeeded) out.close();
        }
    }

    /** Decodes any Android-supported audio URI into a disk-backed {@link PcmTrackStore} with no duration cap. */
    public static PcmTrackStore decodeAudioToStore(Context context, Uri uri, File cacheDir,
                                                   VoiceProcessor.Cancellation cancel) throws Exception {
        return AndroidAudioIo.decodeToStore(context, uri, cacheDir, null, cancel);
    }

    /** Decodes an audio URI into mono float PCM via {@link AndroidAudioIo#decodeToStore}. */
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

    /** Reads display dimensions [width, height] (accounting for container rotation), or null if unavailable. */
    public static int[] probeDisplayDimensions(Context context, Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            String wStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (wStr == null || hStr == null) return null;
            int w = Integer.parseInt(wStr);
            int h = Integer.parseInt(hStr);
            int rot = rStr == null ? 0 : VideoEditSpec.normalizeRotation(Integer.parseInt(rStr));
            return (rot == 90 || rot == 270) ? new int[]{h, w} : new int[]{w, h};
        } catch (Exception ignored) {
            return null;
        } finally {
            try { retriever.release(); } catch (Exception ignored) { }
        }
    }

    /** Pure-Java helper resolving a crop preset index against video display dimensions and user rotation. */
    public static VideoEditSpec.CropRect resolveCropPreset(int[] dims, int userRotation, int presetIndex) {
        if (presetIndex <= 0 || dims == null || dims.length < 2 || dims[0] <= 0 || dims[1] <= 0) {
            return VideoEditSpec.CropRect.FULL;
        }
        float aspect;
        switch (presetIndex) {
            case 1: aspect = 16f / 9f; break;
            case 2: aspect = 9f / 16f; break;
            case 3: aspect = 1f; break;
            case 4: aspect = 4f / 3f; break;
            default: return VideoEditSpec.CropRect.FULL;
        }
        int rot = VideoEditSpec.normalizeRotation(userRotation);
        int w = (rot == 90 || rot == 270) ? dims[1] : dims[0];
        int h = (rot == 90 || rot == 270) ? dims[0] : dims[1];
        return VideoEditSpec.CropRect.centerAspect(w, h, aspect);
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

    /** Streams a {@link PcmFrameSource} into a 16-bit PCM WAV file via {@link AndroidAudioIo#exportWav}. */
    public static void writePcmToWav(File outFile, PcmFrameSource source,
                                     VoiceProcessor.Cancellation cancel) throws Exception {
        AndroidAudioIo.exportWav(outFile, source, null, cancel);
    }

    /** Writes mono PCM float samples into a standard 16-bit PCM WAV file via {@link AndroidAudioIo#exportWav}. */
    public static void writePcmToWav(File outFile, AudioData audio,
                                     VoiceProcessor.Cancellation cancel) throws Exception {
        writePcmToWav(outFile, asFrameSource(audio), cancel);
    }

    /**
     * Streams a {@link PcmFrameSource} into an AAC-LC M4A file via {@link AndroidAudioIo#exportM4a},
     * inheriting the PR #96 muxer stop/release lifecycle guards and NaN/Inf clamping.
     */
    public static void encodePcmToM4a(File outFile, PcmFrameSource source,
                                      VoiceProcessor.Cancellation cancel) throws Exception {
        AndroidAudioIo.exportM4a(outFile, source, null, cancel);
    }

    /** Encodes mono PCM float samples into an AAC/M4A file via {@link AndroidAudioIo#exportM4a}. */
    public static void encodePcmToM4a(File outFile, AudioData audio,
                                      VoiceProcessor.Cancellation cancel) throws Exception {
        encodePcmToM4a(outFile, asFrameSource(audio), cancel);
    }

    /**
     * Extracts the audio track from a video/audio source into {@code outFile}.
     * Delegates both full-span and trimmed extraction to {@link LosslessRemuxer#extractAudio}
     * so container format selection and dynamic {@link SampleBuffer} sizing are shared.
     */
    public static String extractAudio(Context context, Uri uri, long startMs, long endMs,
                                      long totalDurationMs, File outFile, Cancel cancel) throws Exception {
        boolean fullSpan = startMs <= 0L && (totalDurationMs <= 0L || endMs <= 0L || endMs >= totalDurationMs - 100L);
        if (fullSpan) {
            return LosslessRemuxer.extractAudio(context, uri, outFile, cancel, null);
        }
        return LosslessRemuxer.extractAudio(context, uri, outFile, startMs, endMs, cancel, null);
    }

    /**
     * Lossless video trim (copies video and optionally audio tracks without re-encoding).
     * Delegates standard audio+video trim to {@link LosslessRemuxer#trim}.
     */
    public static void trimVideo(Context context, Uri uri, long startMs, long endMs,
                                 boolean includeAudio, File outFile, Cancel cancel) throws Exception {
        long safeStartMs = Math.max(0L, startMs);
        long safeEndMs = (endMs <= safeStartMs || endMs >= OPEN_END_MS) ? OPEN_END_MS : endMs;
        if (includeAudio) {
            LosslessRemuxer.trim(context, uri, outFile, safeStartMs, safeEndMs, 0, cancel, null);
            return;
        }
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        try {
            extractor.setDataSource(context, uri, null);
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int videoTrack = -1;
            int outVideoTrack = -1;
            MediaFormat videoFmt = null;
            int rotation = 0;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    videoFmt = fmt;
                    outVideoTrack = muxer.addTrack(fmt);
                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = fmt.getInteger(MediaFormat.KEY_ROTATION);
                    }
                    break;
                }
            }
            if (videoTrack < 0 || outVideoTrack < 0 || videoFmt == null) {
                throw new IOException("该文件没有视频轨道。");
            }
            if (rotation != 0) muxer.setOrientationHint(rotation);

            long startUs = safeStartMs * 1000L;
            long endUs = safeEndMs >= OPEN_END_MS ? Long.MAX_VALUE : safeEndMs * 1000L;
            extractor.selectTrack(videoTrack);
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            long baseUs = extractor.getSampleTime();
            if (baseUs < 0L) throw new IOException("所选时间段内没有可复制的视频数据");

            muxer.start();
            muxerStarted = true;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            SampleBuffer sampleBuffer = SampleBuffer.forVideo(videoFmt);
            long videoStopUs = VideoTranscoder.reorderLimitUs(endUs);
            long written = 0;
            while (true) {
                if (cancel != null) cancel.check();
                long pts = extractor.getSampleTime();
                if (pts < 0L || pts > videoStopUs) break;
                if (pts > endUs || pts < baseUs) {
                    extractor.advance();
                    continue;
                }
                int size = sampleBuffer.readSample(extractor);
                if (size < 0) break;
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = pts - baseUs;
                info.flags = SampleFlags.forMuxer(extractor.getSampleFlags());
                muxer.writeSampleData(outVideoTrack, sampleBuffer.buffer(), info);
                written += size;
                extractor.advance();
            }
            if (written == 0) throw new IOException("所选时间段内没有可复制的视频数据");
            muxer.stop();
            muxerStarted = false;
        } finally {
            extractor.release();
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop(); } catch (Exception ignored) { }
                }
                try { muxer.release(); } catch (Exception ignored) { }
            }
        }
    }

    /** Pure-Java sample stream abstraction for interleaving remuxed video and replacement audio. */
    public interface SampleStream {
        /** Returns the current sample timestamp in microseconds, or {@code -1} on EOF. */
        long sampleTimeUs();

        /**
         * Reads and writes the current sample with the given rebased presentation timestamp.
         *
         * @return {@code true} if a sample was written, or {@code false} on EOF.
         */
        boolean writeSample(long rebasedPtsUs) throws Exception;

        /** Advances the stream to the next sample. */
        void advance();
    }

    /**
     * Pure-Java chronological merge helper for {@link #replaceVideoAudio}.
     *
     * <p>Drains video B-frames up to {@link VideoTranscoder#reorderLimitUs(long)} while skipping
     * out-of-range frames ({@code pts > endUs} or {@code pts < baseVideoUs}), interleaves video
     * and audio samples in ascending rebased PTS order, continues writing remaining video if audio
     * ends early, and caps trailing audio at {@code maxVideoPts + lastVideoFrameDurationUs}
     * (falling back to {@code fallbackFrameDurationUs} or {@code maxVideoPts} for single-frame
     * video without frame-rate metadata).
     *
     * @return the number of video samples written
     */
    public static long interleaveReplacedAudio(
            SampleStream video,
            SampleStream audio,
            long baseVideoUs,
            long endUs,
            long fallbackFrameDurationUs,
            Cancel cancel) throws Exception {
        long videoStopUs = VideoTranscoder.reorderLimitUs(endUs);
        long videoPts = advanceToValidVideo(video, baseVideoUs, endUs, videoStopUs, cancel);
        long baseAudioUs = -1L;
        long audioPts = -1L;
        long firstAudioRaw = audio.sampleTimeUs();
        if (firstAudioRaw >= 0L) {
            baseAudioUs = firstAudioRaw;
            audioPts = 0L;
        }

        long videoSamplesWritten = 0L;
        long maxVideoPts = -1L;
        long prevMaxVideoPts = -1L;

        while (videoPts >= 0L || audioPts >= 0L) {
            if (cancel != null) cancel.check();
            if (videoPts >= 0L && (audioPts < 0L || videoPts <= audioPts)) {
                if (!video.writeSample(videoPts)) {
                    videoPts = -1L;
                    continue;
                }
                videoSamplesWritten++;
                if (videoPts > maxVideoPts) {
                    if (maxVideoPts >= 0L) {
                        prevMaxVideoPts = maxVideoPts;
                    }
                    maxVideoPts = videoPts;
                } else if (videoPts < maxVideoPts && videoPts > prevMaxVideoPts) {
                    prevMaxVideoPts = videoPts;
                }
                video.advance();
                videoPts = advanceToValidVideo(video, baseVideoUs, endUs, videoStopUs, cancel);
            } else if (audioPts >= 0L) {
                if (videoPts < 0L) {
                    if (videoSamplesWritten == 0L) {
                        break;
                    }
                    long lastFrameDurationUs = prevMaxVideoPts >= 0L
                            ? (maxVideoPts - prevMaxVideoPts)
                            : Math.max(0L, fallbackFrameDurationUs);
                    long audioCapUs = (lastFrameDurationUs > 0L
                            && maxVideoPts <= Long.MAX_VALUE - lastFrameDurationUs)
                            ? maxVideoPts + lastFrameDurationUs
                            : maxVideoPts;
                    if (audioPts > audioCapUs) {
                        break;
                    }
                }
                if (!audio.writeSample(audioPts)) {
                    audioPts = -1L;
                    continue;
                }
                audio.advance();
                long nextAudioRaw = audio.sampleTimeUs();
                if (nextAudioRaw < 0L) {
                    audioPts = -1L;
                } else {
                    audioPts = Math.max(0L, nextAudioRaw - baseAudioUs);
                }
            }
        }
        return videoSamplesWritten;
    }

    private static long advanceToValidVideo(
            SampleStream video,
            long baseVideoUs,
            long endUs,
            long videoStopUs,
            Cancel cancel) throws Exception {
        while (true) {
            if (cancel != null) cancel.check();
            long pts = video.sampleTimeUs();
            if (pts < 0L || pts > videoStopUs) {
                return -1L;
            }
            if (pts > endUs || pts < baseVideoUs) {
                video.advance();
                continue;
            }
            return pts - baseVideoUs;
        }
    }

    private static long extractFrameDurationUs(MediaFormat videoFmt) {
        if (videoFmt == null || !videoFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            return 0L;
        }
        try {
            int fps = videoFmt.getInteger(MediaFormat.KEY_FRAME_RATE);
            return fps > 0 ? 1_000_000L / fps : 0L;
        } catch (RuntimeException ignored) {
            try {
                float fps = videoFmt.getFloat(MediaFormat.KEY_FRAME_RATE);
                return fps > 0f ? Math.round(1_000_000.0 / fps) : 0L;
            } catch (RuntimeException ignoredAgain) {
                return 0L;
            }
        }
    }

    /** Replaces the audio track of a video with another audio source (lossless video copy + muxed audio). */
    public static void replaceVideoAudio(Context context, Uri videoUri, Uri audioUri,
                                         long startMs, long endMs, File outFile, Cancel cancel) throws Exception {
        MediaExtractor videoEx = new MediaExtractor();
        MediaExtractor audioEx = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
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
            if (videoTrack < 0 || videoFmt == null) throw new IOException("源文件中没有视频轨道。");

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
            if (audioTrack < 0 || audioFmt == null) throw new IOException("替换音频文件中没有可用音轨。");

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            final MediaMuxer activeMuxer = muxer;
            final int outVideo = activeMuxer.addTrack(videoFmt);
            final int outAudio;
            try {
                outAudio = activeMuxer.addTrack(audioFmt);
            } catch (Exception unsupportedFormat) {
                throw new IOException("MP4 容器不支持直接封装该音频格式（"
                        + audioFmt.getString(MediaFormat.KEY_MIME) + "），请先在「转换」标签转为 M4A 后再替换。", unsupportedFormat);
            }
            if (rotation != 0) activeMuxer.setOrientationHint(rotation);

            long startUs = Math.max(0L, startMs) * 1000L;
            long endUs = endMs <= 0L || endMs >= OPEN_END_MS ? Long.MAX_VALUE : endMs * 1000L;

            videoEx.selectTrack(videoTrack);
            videoEx.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            long baseVideoUs = videoEx.getSampleTime();
            if (baseVideoUs < 0L) throw new IOException("所选时间段内没有可复制的视频数据");

            audioEx.selectTrack(audioTrack);
            audioEx.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            activeMuxer.start();
            muxerStarted = true;

            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            final SampleBuffer sampleBuffer = SampleBuffer.forVideo(videoFmt, audioFmt);
            long fallbackFrameDurationUs = extractFrameDurationUs(videoFmt);

            SampleStream videoStream = new SampleStream() {
                @Override
                public long sampleTimeUs() {
                    return videoEx.getSampleTime();
                }

                @Override
                public boolean writeSample(long rebasedPtsUs) throws Exception {
                    int size = sampleBuffer.readSample(videoEx);
                    if (size < 0) return false;
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = rebasedPtsUs;
                    info.flags = SampleFlags.forMuxer(videoEx.getSampleFlags());
                    activeMuxer.writeSampleData(outVideo, sampleBuffer.buffer(), info);
                    return true;
                }

                @Override
                public void advance() {
                    videoEx.advance();
                }
            };

            SampleStream audioStream = new SampleStream() {
                @Override
                public long sampleTimeUs() {
                    return audioEx.getSampleTime();
                }

                @Override
                public boolean writeSample(long rebasedPtsUs) throws Exception {
                    int size = sampleBuffer.readSample(audioEx);
                    if (size < 0) return false;
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = rebasedPtsUs;
                    info.flags = SampleFlags.forMuxer(audioEx.getSampleFlags());
                    activeMuxer.writeSampleData(outAudio, sampleBuffer.buffer(), info);
                    return true;
                }

                @Override
                public void advance() {
                    audioEx.advance();
                }
            };

            long videoWritten = interleaveReplacedAudio(
                    videoStream, audioStream, baseVideoUs, endUs, fallbackFrameDurationUs, cancel);
            if (videoWritten == 0L) {
                throw new IOException("所选时间段内没有可复制的视频数据");
            }
            activeMuxer.stop();
            muxerStarted = false;
        } finally {
            videoEx.release();
            audioEx.release();
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop(); } catch (Exception ignored) { }
                }
                try { muxer.release(); } catch (Exception ignored) { }
            }
        }
    }

    /**
     * Re-encodes video span into H.264/MP4 via {@link VideoTranscoder#transcode},
     * inheriting the PR #96 B-frame reorder margin, multi-format PCM decoding, and EGL scaling fixes.
     */
    public static String compressVideo(Context context, Uri uri, int resolutionIndex, int bitrateIndex,
                                       long startMs, long endMs, File outFile, Cancel cancel) throws Exception {
        long safeStartMs = Math.max(0L, startMs);
        long safeEndMs = (endMs <= safeStartMs || endMs >= OPEN_END_MS) ? OPEN_END_MS : endMs;
        List<AvTimelineMath.Segment> single = java.util.Collections.singletonList(
                new AvTimelineMath.Segment(safeStartMs, safeEndMs));
        return compressVideoSegments(context, uri, single, resolutionIndex, bitrateIndex, outFile, cancel);
    }

    /** Re-encodes one or more timeline segments into H.264/MP4 via {@link VideoTranscoder#transcode}. */
    public static String compressVideoSegments(Context context, Uri uri, List<AvTimelineMath.Segment> segments,
                                               int resolutionIndex, int bitrateIndex,
                                               File outFile, Cancel cancel) throws Exception {
        VideoEditSpec.Builder builder = new VideoEditSpec.Builder();
        if (segments == null || segments.isEmpty()) {
            builder.addSegment(uri, 0L, OPEN_END_MS);
        } else {
            for (AvTimelineMath.Segment seg : segments) {
                long s = Math.max(0L, seg.startMs);
                long e = (seg.endMs <= s || seg.endMs >= OPEN_END_MS) ? OPEN_END_MS : seg.endMs;
                builder.addSegment(uri, s, e);
            }
        }
        VideoEditSpec spec = builder
                .resolutionIndex(resolutionIndex)
                .bitrateIndex(bitrateIndex)
                .forceReencode(true)
                .build();
        VideoTranscoder.TranscodeResult res = VideoTranscoder.transcode(context, spec, outFile, cancel, null);
        return res.srcWidth + "×" + res.srcHeight + " → " + res.outWidth + "×" + res.outHeight
                + "（" + Math.max(1, Math.round(res.videoBitrate / 1_000_000f)) + " Mbps）";
    }

    /**
     * Executes any {@link VideoEditSpec}, automatically using {@link LosslessRemuxer#trim} when
     * {@link VideoEditSpec#canUseLosslessFastPath()} holds and {@link VideoTranscoder#transcode} otherwise.
     */
    public static String processVideoSpec(Context context, VideoEditSpec spec, File outFile, Cancel cancel) throws Exception {
        if (spec.canUseLosslessFastPath()) {
            VideoEditSpec.ClipSegment seg = spec.segments.get(0);
            LosslessRemuxer.trim(context, seg.uri, outFile, seg.startMs, seg.endMs, spec.rotationDegrees, cancel, null);
            return "无损快通道处理完成";
        }
        VideoTranscoder.TranscodeResult res = VideoTranscoder.transcode(context, spec, outFile, cancel, null);
        return res.srcWidth + "×" + res.srcHeight + " → " + res.outWidth + "×" + res.outHeight
                + "（" + Math.max(1, Math.round(res.videoBitrate / 1_000_000f)) + " Mbps，"
                + spec.segments.size() + " 段）";
    }

    private static final class FloatArrayFrameSource implements PcmFrameSource {
        private final float[] samples;
        private final int sampleRate;

        FloatArrayFrameSource(float[] samples, int sampleRate) {
            this.samples = samples;
            this.sampleRate = sampleRate;
        }

        @Override public int sampleRate() { return sampleRate; }
        @Override public int channels() { return 1; }
        @Override public long totalFrames() { return samples.length; }

        @Override
        public int readFrames(long startFrame, float[] interleavedOut, int frameCount) {
            if (frameCount <= 0 || startFrame < 0 || startFrame >= samples.length) return 0;
            int toCopy = (int) Math.min(frameCount, samples.length - startFrame);
            System.arraycopy(samples, (int) startFrame, interleavedOut, 0, toCopy);
            return toCopy;
        }
    }

    private static final class SlicedFrameSource implements PcmFrameSource {
        private final PcmFrameSource delegate;
        private final long offsetFrames;
        private final long lengthFrames;

        SlicedFrameSource(PcmFrameSource delegate, long offsetFrames, long lengthFrames) {
            this.delegate = delegate;
            this.offsetFrames = Math.max(0L, offsetFrames);
            this.lengthFrames = Math.max(0L, lengthFrames);
        }

        @Override public int sampleRate() { return delegate.sampleRate(); }
        @Override public int channels() { return delegate.channels(); }
        @Override public long totalFrames() { return lengthFrames; }

        @Override
        public int readFrames(long startFrame, float[] interleavedOut, int frameCount) throws IOException {
            if (frameCount <= 0 || startFrame < 0 || startFrame >= lengthFrames) return 0;
            int toRead = (int) Math.min(frameCount, lengthFrames - startFrame);
            return delegate.readFrames(offsetFrames + startFrame, interleavedOut, toRead);
        }
    }
}
