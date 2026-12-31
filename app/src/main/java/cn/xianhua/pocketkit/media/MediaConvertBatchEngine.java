package cn.xianhua.pocketkit.media;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGLSurface;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

import cn.xianhua.pocketkit.media.video.EglCore;
import cn.xianhua.pocketkit.media.video.SurfaceTextureRenderer;
import cn.xianhua.pocketkit.media.video.VideoTransformMath;

/**
 * Unified pure-Java 17 offline media engine built strictly on Android platform APIs
 * ({@link MediaExtractor}, {@link MediaCodec}, {@link MediaCodecList}, {@link MediaMuxer}, and
 * {@link PcmWavWriter}).
 *
 * <p>Provides:
 * <ul>
 *   <li>Container-safe audio extraction with automatic decode/transcode fallback.</li>
 *   <li>Backward-compatible M4A extraction for {@code VideoTool.remuxAudio()} / {@code LinkExtractActivity}.</li>
 *   <li>Video audio mute, audio track replacement, and two-track BGM mixing with lossless video remuxing.</li>
 *   <li>Offline format conversion for WAV, M4A (AAC), OGG/Opus (API 29+), MP4 (H.264/HEVC), and WebM (VP8/VP9).</li>
 *   <li>Grouped MediaStore folder output ({@code Music/PocketKit} or {@code Movies/PocketKit}) for batch runs.</li>
 * </ul>
 */
public final class MediaConvertBatchEngine {

    private static final int CODEC_TIMEOUT_US = 10_000;
    private static final int MAX_IDLE_ITERATIONS = 1_500;
    private static final int PCM_CHUNK_FRAMES = 2_048;
    private static final int DEFAULT_AUDIO_BITRATE = 128_000;

    private MediaConvertBatchEngine() {
    }

    public static final class EngineOutput {
        public final File file;
        public final String suggestedName;
        public final String mimeType;
        public final String summary;
        public final MediaRouting.RoutePlan plan;

        public EngineOutput(File file,
                            String suggestedName,
                            String mimeType,
                            String summary,
                            MediaRouting.RoutePlan plan) {
            this.file = file;
            this.suggestedName = suggestedName;
            this.mimeType = mimeType;
            this.summary = summary;
            this.plan = plan;
        }
    }

    public static final class ConversionOptions {
        public final MediaRouting.ConversionPreset preset;
        public final int audioBitrate;
        /** Requested sample rate in Hz, or 0 to keep source sample rate. */
        public final int sampleRate;
        /** Video resolution index matching {@link VideoTool#targetSize(int, int, int)}. */
        public final int resolutionIndex;
        /** Video bitrate index matching {@link VideoTool#targetBitrate(int, int, int)}. */
        public final int videoBitrateIndex;

        public ConversionOptions(MediaRouting.ConversionPreset preset,
                                 int audioBitrate,
                                 int sampleRate,
                                 int resolutionIndex,
                                 int videoBitrateIndex) {
            this.preset = preset == null ? MediaRouting.ConversionPreset.M4A_AAC : preset;
            this.audioBitrate = audioBitrate > 0 ? audioBitrate : DEFAULT_AUDIO_BITRATE;
            this.sampleRate = Math.max(0, sampleRate);
            this.resolutionIndex = resolutionIndex;
            this.videoBitrateIndex = videoBitrateIndex;
        }
    }

    /** Queries {@link MediaCodecList} for an available encoder supporting {@code mimeType}. */
    public static MediaRouting.CodecCapabilities androidCodecCapabilities() {
        return mimeType -> {
            if (mimeType == null || mimeType.isEmpty()) {
                return false;
            }
            try {
                MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
                for (MediaCodecInfo info : list.getCodecInfos()) {
                    if (!info.isEncoder()) {
                        continue;
                    }
                    for (String type : info.getSupportedTypes()) {
                        if (type.equalsIgnoreCase(mimeType)) {
                            return true;
                        }
                    }
                }
            } catch (Exception ignored) {
                return false;
            }
            return false;
        };
    }

    // ------------------------------------------------------------ Audio extraction

    /**
     * Container-safe audio extraction: inspects the source audio track first, remuxes losslessly
     * when the codec and container are compatible, and automatically falls back to MediaCodec
     * decode + AAC/M4A or PCM/WAV transcoding otherwise.
     */
    public static EngineOutput extractAudio(Context context,
                                            Uri uri,
                                            MediaRouting.AudioExtractPreference preference,
                                            int audioBitrate,
                                            int targetSampleRate,
                                            Cancel cancel) throws Exception {
        Cancel token = cancel == null ? new Cancel() : cancel;
        token.check();
        MediaRouting.CodecCapabilities codecs = androidCodecCapabilities();
        TrackInfo audioTrack = inspectFirstTrack(context, uri, "audio/");
        if (audioTrack == null) {
            throw new IOException("这个文件没有音轨，无法提取音频。");
        }

        MediaRouting.RoutePlan plan = MediaRouting.planAudioExtraction(
                audioTrack.mime, preference, Build.VERSION.SDK_INT, codecs);
        File out = MediaIo.scratch(context, plan.extension());
        boolean keep = false;
        try {
            if (plan.isLosslessRemux()) {
                try {
                    remuxSingleTrack(context, uri, audioTrack.index, out, plan.container, token);
                } catch (Cancel.Stop stopped) {
                    throw stopped;
                } catch (Exception remuxFailure) {
                    // Device muxer rejected the track format -> fall back cleanly to transcoding.
                    deleteQuietly(out);
                    boolean canAac = codecs.hasEncoder(MediaRouting.MIME_AAC);
                    plan = canAac
                            ? new MediaRouting.RoutePlan(
                                    MediaRouting.RouteMode.TRANSCODE_AAC,
                                    MediaRouting.ContainerFormat.M4A,
                                    MediaRouting.MIME_AAC,
                                    null,
                                    true,
                                    "设备封装器不支持直接封装 " + audioTrack.mime + "，已自动解码转码为 AAC/M4A")
                            : new MediaRouting.RoutePlan(
                                    MediaRouting.RouteMode.TRANSCODE_WAV,
                                    MediaRouting.ContainerFormat.WAV,
                                    MediaRouting.MIME_PCM,
                                    null,
                                    true,
                                    "设备封装器不支持直接封装 " + audioTrack.mime + "，已自动解码导出为 16-bit PCM WAV");
                    out = MediaIo.scratch(context, plan.extension());
                    if (plan.mode == MediaRouting.RouteMode.TRANSCODE_AAC) {
                        transcodeAudioTrack(context, uri, out, plan.container, MediaRouting.MIME_AAC,
                                audioBitrate > 0 ? audioBitrate : DEFAULT_AUDIO_BITRATE,
                                targetSampleRate, token);
                    } else {
                        decodeAudioTrackToWav(context, uri, out, targetSampleRate, token);
                    }
                }
            } else if (plan.mode == MediaRouting.RouteMode.TRANSCODE_WAV) {
                decodeAudioTrackToWav(context, uri, out, targetSampleRate, token);
            } else {
                transcodeAudioTrack(context, uri, out, plan.container, MediaRouting.MIME_AAC,
                        audioBitrate > 0 ? audioBitrate : DEFAULT_AUDIO_BITRATE,
                        targetSampleRate, token);
            }

            String base = stripExtension(MediaIo.displayName(context, uri));
            String suggested = base + "-audio" + plan.extension();
            String modeLabel = plan.isLosslessRemux() ? "无损重封装" : "解码转码";
            String summary = "提取完成（" + modeLabel + "）：源音轨 " + audioTrack.mime
                    + " → " + plan.extension().substring(1).toUpperCase(Locale.US)
                    + "\n" + plan.note
                    + "\n文件大小 " + cn.xianhua.pocketkit.core.SizeFmt.bytes(out.length());
            keep = true;
            return new EngineOutput(out, suggested, plan.outputMime(), summary, plan);
        } finally {
            if (!keep) {
                deleteQuietly(out);
            }
        }
    }

    /**
     * Backward-compatible M4A extraction for {@code VideoTool.remuxAudio()} and
     * {@code LinkExtractActivity}. Always writes valid MP4/M4A audio into {@code out}
     * (losslessly remuxing AAC or transcoding non-AAC tracks to AAC).
     */
    public static String extractAudioToM4a(Context context, Uri uri, File out, Cancel cancel)
            throws Exception {
        Cancel token = cancel == null ? new Cancel() : cancel;
        token.check();
        TrackInfo audioTrack = inspectFirstTrack(context, uri, "audio/");
        if (audioTrack == null) {
            throw new IOException("这个视频没有音轨，无法提取音频。");
        }
        if (MediaRouting.isAac(audioTrack.mime)) {
            try {
                remuxSingleTrack(context, uri, audioTrack.index, out,
                        MediaRouting.ContainerFormat.M4A, token);
                return audioTrack.mime;
            } catch (Cancel.Stop stopped) {
                throw stopped;
            } catch (Exception ignored) {
                // Fall through to AAC transcode if device muxer refuses the raw AAC track.
            }
        }
        transcodeAudioTrack(context, uri, out, MediaRouting.ContainerFormat.M4A,
                MediaRouting.MIME_AAC, DEFAULT_AUDIO_BITRATE, 0, token);
        return MediaRouting.MIME_AAC;
    }

    // ------------------------------------------------------------ Audio mute / replace / BGM mix

    /**
     * Mutes video audio, replaces it with a secondary audio track, or mixes primary video audio
     * with a BGM track while remuxing the original video stream losslessly (no video re-encoding).
     */
    public static EngineOutput mixOrReplaceVideoAudio(Context context,
                                                      Uri videoUri,
                                                      Uri bgmUri,
                                                      PcmMixer.MixConfig config,
                                                      int audioBitrate,
                                                      Cancel cancel) throws Exception {
        Cancel token = cancel == null ? new Cancel() : cancel;
        token.check();
        TrackInfo videoTrack = inspectFirstTrack(context, videoUri, "video/");
        if (videoTrack == null) {
            throw new IOException("这个文件没有视频轨道。");
        }
        TrackInfo primaryAudio = inspectFirstTrack(context, videoUri, "audio/");
        if (config.mode != PcmMixer.MixMode.MUTE && bgmUri == null) {
            throw new IOException("请选择要替换或混音的背景音频文件。");
        }
        if (bgmUri != null && inspectFirstTrack(context, bgmUri, "audio/") == null) {
            throw new IOException("所选背景音频文件里没有音轨。");
        }

        File out = MediaIo.scratch(context, ".mp4");
        File mixedAudioScratch = null;
        boolean keep = false;
        try {
            if (config.mode == PcmMixer.MixMode.MUTE) {
                remuxVideoAndOptionalAudio(context, videoUri, videoTrack.index, null, out, token);
                String name = stripExtension(MediaIo.displayName(context, videoUri)) + "-muted.mp4";
                String summary = "已静音导出 MP4（视频流无损复制，未重编码）"
                        + (primaryAudio == null ? "\n原视频本身没有音轨。" : "\n已移除原音轨。")
                        + "\n文件大小 " + cn.xianhua.pocketkit.core.SizeFmt.bytes(out.length());
                keep = true;
                return new EngineOutput(out, name, "video/mp4", summary, null);
            }

            long videoDurationUs = resolveDurationUs(context, videoUri, videoTrack);
            int targetRate = config.targetSampleRate > 0 ? config.targetSampleRate : 44_100;
            int targetCh = config.targetChannels > 0 ? config.targetChannels : 2;
            PcmMixer.MixConfig effectiveConfig = new PcmMixer.MixConfig(
                    config.mode,
                    config.primaryGain,
                    config.secondaryGain,
                    config.bgmOffsetMs,
                    config.loopBgm,
                    targetRate,
                    targetCh,
                    videoDurationUs);

            mixedAudioScratch = MediaIo.scratch(context, ".m4a");
            ExtractorPcmFrameSource primarySrc = null;
            ExtractorPcmFrameSource secondarySrc = null;
            try {
                if (effectiveConfig.mode == PcmMixer.MixMode.MIX_BGM && primaryAudio != null) {
                    primarySrc = new ExtractorPcmFrameSource(context, videoUri, targetRate, targetCh);
                }
                secondarySrc = new ExtractorPcmFrameSource(context, bgmUri, targetRate, targetCh);
                try (AudioPcmEncoder encoder = new AudioPcmEncoder(
                        mixedAudioScratch,
                        MediaRouting.ContainerFormat.M4A,
                        MediaRouting.MIME_AAC,
                        targetRate,
                        targetCh,
                        audioBitrate > 0 ? audioBitrate : DEFAULT_AUDIO_BITRATE)) {
                    long emitted = PcmMixer.streamMix(
                            primarySrc,
                            secondarySrc,
                            effectiveConfig,
                            PCM_CHUNK_FRAMES,
                            token,
                            (pcm, frames, ch, ptsUs) -> encoder.encode(pcm, frames, ch, ptsUs, token));
                    if (emitted <= 0) {
                        throw new IOException("混音后未产生有效音频采样。");
                    }
                    encoder.finish(token);
                }
            } finally {
                closeQuietly(primarySrc);
                closeQuietly(secondarySrc);
            }

            remuxVideoAndOptionalAudio(context, videoUri, videoTrack.index,
                    Uri.fromFile(mixedAudioScratch), out, token);

            String suffix = config.mode == PcmMixer.MixMode.REPLACE ? "-replaced.mp4" : "-bgm-mix.mp4";
            String name = stripExtension(MediaIo.displayName(context, videoUri)) + suffix;
            String actionLabel = config.mode == PcmMixer.MixMode.REPLACE ? "音轨替换完成" : "BGM 混音完成";
            String summary = actionLabel + "（视频流无损复制，音频重编码为 AAC）"
                    + "\n主音轨增益 " + String.format(Locale.US, "%.2f", effectiveConfig.primaryGain)
                    + "，BGM 增益 " + String.format(Locale.US, "%.2f", effectiveConfig.secondaryGain)
                    + "，BGM 起始偏移 " + VideoTool.formatDuration(effectiveConfig.bgmOffsetMs)
                    + (effectiveConfig.loopBgm ? "，循环对齐视频时长" : "，按视频时长截断")
                    + "\n文件大小 " + cn.xianhua.pocketkit.core.SizeFmt.bytes(out.length());
            keep = true;
            return new EngineOutput(out, name, "video/mp4", summary, null);
        } finally {
            deleteQuietly(mixedAudioScratch);
            if (!keep) {
                deleteQuietly(out);
            }
        }
    }

    // ------------------------------------------------------------ Offline format conversion

    /**
     * Converts an audio or video file to the requested offline preset (WAV, M4A, OGG/Opus,
     * MP4 H.264/HEVC, or WebM VP8/VP9), probing {@link MediaCodecList} and falling back cleanly
     * with a clear message when an encoder or API 29+ container is unavailable.
     */
    public static EngineOutput convertMedia(Context context,
                                            Uri uri,
                                            ConversionOptions options,
                                            Cancel cancel) throws Exception {
        Cancel token = cancel == null ? new Cancel() : cancel;
        token.check();
        MediaRouting.CodecCapabilities codecs = androidCodecCapabilities();
        MediaRouting.RoutePlan plan = MediaRouting.planConversion(
                options.preset, Build.VERSION.SDK_INT, codecs);

        File out = MediaIo.scratch(context, plan.extension());
        boolean keep = false;
        try {
            if (plan.mode == MediaRouting.RouteMode.TRANSCODE_WAV) {
                decodeAudioTrackToWav(context, uri, out, options.sampleRate, token);
            } else if (plan.mode == MediaRouting.RouteMode.TRANSCODE_AAC
                    || plan.mode == MediaRouting.RouteMode.TRANSCODE_OPUS) {
                transcodeAudioTrack(context, uri, out, plan.container, plan.targetAudioMime,
                        options.audioBitrate, options.sampleRate, token);
            } else {
                transcodeVideoFile(context, uri, out, plan, options, token);
            }

            String base = stripExtension(MediaIo.displayName(context, uri));
            String suggested = base + "-converted" + plan.extension();
            String summary = "转换完成：" + plan.note
                    + (plan.fallbackApplied ? "\n（已自动应用设备兼容回退）" : "")
                    + "\n文件大小 " + cn.xianhua.pocketkit.core.SizeFmt.bytes(out.length());
            keep = true;
            return new EngineOutput(out, suggested, plan.outputMime(), summary, plan);
        } finally {
            if (!keep) {
                deleteQuietly(out);
            }
        }
    }

    // ------------------------------------------------------------ MediaStore grouped output

    /**
     * Publishes a batch output file into a grouped MediaStore folder ({@code Music/PocketKit} for
     * audio or {@code Movies/PocketKit} for video on API 29+, with legacy app-external folder
     * fallback on API 26-28). Returns a human-readable destination description.
     */
    public static String publishToMediaStoreFolder(Context context,
                                                   File prepared,
                                                   String displayName,
                                                   String mimeType,
                                                   boolean isVideo,
                                                   Cancel cancel) throws IOException {
        Cancel token = cancel == null ? new Cancel() : cancel;
        token.check();
        String safeName = sanitizeFileName(displayName);
        String folderName = (isVideo ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_MUSIC)
                + "/PocketKit";

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            Uri collection = isVideo
                    ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, folderName);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri itemUri = resolver.insert(collection, values);
            if (itemUri == null) {
                throw new IOException("无法在媒体库中创建输出文件：" + folderName + "/" + safeName);
            }
            boolean committed = false;
            try (InputStream in = new FileInputStream(prepared);
                 OutputStream out = resolver.openOutputStream(itemUri, "w")) {
                if (out == null) {
                    throw new IOException("无法写入媒体库输出文件：" + safeName);
                }
                MediaIo.copy(in, out, token, MediaIo.MAX_BYTES * 4L, null);
                out.flush();
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(itemUri, done, null, null);
                committed = true;
                return folderName + "/" + safeName;
            } finally {
                if (!committed) {
                    try {
                        resolver.delete(itemUri, null, null);
                    } catch (Exception ignored) {
                        // Best-effort cleanup of pending row.
                    }
                }
            }
        }

        // API 26-28 fallback without requiring WRITE_EXTERNAL_STORAGE manifest permission.
        File baseDir = context.getExternalFilesDir(
                isVideo ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_MUSIC);
        if (baseDir == null) {
            baseDir = context.getFilesDir();
        }
        File targetDir = new File(baseDir, "PocketKit");
        if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
            throw new IOException("无法创建输出目录：" + targetDir.getAbsolutePath());
        }
        File dst = uniqueFile(targetDir, safeName);
        boolean ok = false;
        try (InputStream in = new FileInputStream(prepared);
             OutputStream out = new FileOutputStream(dst)) {
            MediaIo.copy(in, out, token, MediaIo.MAX_BYTES * 4L, null);
            out.flush();
            ok = true;
            return dst.getAbsolutePath();
        } finally {
            if (!ok) {
                deleteQuietly(dst);
            }
        }
    }

    // ------------------------------------------------------------ Core pipelines

    private static void remuxSingleTrack(Context context,
                                         Uri uri,
                                         int trackIndex,
                                         File out,
                                         MediaRouting.ContainerFormat container,
                                         Cancel cancel) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat format = extractor.getTrackFormat(trackIndex);
            muxer = createMuxer(out, container);
            int dstTrack = muxer.addTrack(format);
            extractor.selectTrack(trackIndex);
            muxer.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            String trackMime = format.getString(MediaFormat.KEY_MIME);
            SampleBuffer sampleBuffer = (trackMime != null && trackMime.startsWith("video/"))
                    ? SampleBuffer.forVideo(format)
                    : SampleBuffer.forAudio(format);
            long written = 0L;
            while (true) {
                cancel.check();
                int size = sampleBuffer.readSample(extractor);
                if (size < 0) {
                    break;
                }
                long pts = extractor.getSampleTime();
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = Math.max(0L, pts);
                info.flags = SampleFlags.forMuxer(extractor.getSampleFlags());
                muxer.writeSampleData(dstTrack, sampleBuffer.buffer(), info);
                written += size;
                extractor.advance();
            }
            muxer.stop();
            if (written == 0L) {
                throw new IOException("这个文件的音轨没有可复制的数据。");
            }
        } finally {
            extractor.release();
            releaseMuxerQuietly(muxer);
        }
    }

    private static void remuxVideoAndOptionalAudio(Context context,
                                                   Uri videoUri,
                                                   int videoTrackIndex,
                                                   Uri audioUri,
                                                   File out,
                                                   Cancel cancel) throws Exception {
        MediaExtractor videoExtractor = new MediaExtractor();
        MediaExtractor audioExtractor = audioUri != null ? new MediaExtractor() : null;
        MediaMuxer muxer = null;
        try {
            videoExtractor.setDataSource(context, videoUri, null);
            MediaFormat videoFormat = videoExtractor.getTrackFormat(videoTrackIndex);
            muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION));
            }
            int dstVideo = muxer.addTrack(videoFormat);

            int srcAudio = -1;
            int dstAudio = -1;
            MediaFormat audioFormat = null;
            if (audioExtractor != null) {
                audioExtractor.setDataSource(context, audioUri, null);
                for (int i = 0; i < audioExtractor.getTrackCount(); i++) {
                    MediaFormat f = audioExtractor.getTrackFormat(i);
                    String m = f.getString(MediaFormat.KEY_MIME);
                    if (m != null && m.startsWith("audio/")) {
                        srcAudio = i;
                        audioFormat = f;
                        dstAudio = muxer.addTrack(f);
                        break;
                    }
                }
            }

            muxer.start();
            SampleBuffer sampleBuffer = SampleBuffer.forVideo(videoFormat, audioFormat);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            videoExtractor.selectTrack(videoTrackIndex);
            long videoWritten = 0L;
            while (true) {
                cancel.check();
                int size = sampleBuffer.readSample(videoExtractor);
                if (size < 0) {
                    break;
                }
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = Math.max(0L, videoExtractor.getSampleTime());
                info.flags = SampleFlags.forMuxer(videoExtractor.getSampleFlags());
                muxer.writeSampleData(dstVideo, sampleBuffer.buffer(), info);
                videoWritten += size;
                videoExtractor.advance();
            }
            if (videoWritten == 0L) {
                throw new IOException("视频轨没有可复制的画面数据。");
            }

            if (audioExtractor != null && srcAudio >= 0 && dstAudio >= 0) {
                audioExtractor.selectTrack(srcAudio);
                while (true) {
                    cancel.check();
                    int size = sampleBuffer.readSample(audioExtractor);
                    if (size < 0) {
                        break;
                    }
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = Math.max(0L, audioExtractor.getSampleTime());
                    info.flags = SampleFlags.forMuxer(audioExtractor.getSampleFlags());
                    muxer.writeSampleData(dstAudio, sampleBuffer.buffer(), info);
                    audioExtractor.advance();
                }
            }
            muxer.stop();
        } finally {
            videoExtractor.release();
            if (audioExtractor != null) {
                audioExtractor.release();
            }
            releaseMuxerQuietly(muxer);
        }
    }

    private static void decodeAudioTrackToWav(Context context,
                                              Uri uri,
                                              File out,
                                              int requestedSampleRate,
                                              Cancel cancel) throws Exception {
        TrackInfo track = inspectFirstTrack(context, uri, "audio/");
        if (track == null) {
            throw new IOException("这个文件没有音轨。");
        }
        int targetRate = requestedSampleRate > 0 ? requestedSampleRate : track.sampleRate;
        int targetChannels = Math.max(1, Math.min(2, track.channels));
        try (ExtractorPcmFrameSource source = new ExtractorPcmFrameSource(
                context, uri, targetRate, targetChannels);
             PcmWavWriter wav = new PcmWavWriter(out, targetRate, targetChannels)) {
            short[] chunk = new short[PCM_CHUNK_FRAMES * targetChannels];
            long totalFrames = 0L;
            while (true) {
                cancel.check();
                int read = source.readFrames(chunk, PCM_CHUNK_FRAMES, cancel);
                if (read < 0) {
                    break;
                }
                if (read > 0) {
                    wav.writeSamples(chunk, 0, read * targetChannels, cancel);
                    totalFrames += read;
                }
            }
            if (totalFrames == 0L) {
                throw new IOException("解码后没有产生音频采样。");
            }
        }
    }

    private static void transcodeAudioTrack(Context context,
                                            Uri uri,
                                            File out,
                                            MediaRouting.ContainerFormat container,
                                            String targetAudioMime,
                                            int bitrate,
                                            int requestedSampleRate,
                                            Cancel cancel) throws Exception {
        TrackInfo track = inspectFirstTrack(context, uri, "audio/");
        if (track == null) {
            throw new IOException("这个文件没有音轨。");
        }
        int targetRate = requestedSampleRate > 0 ? requestedSampleRate : track.sampleRate;
        if (MediaRouting.MIME_OPUS.equals(targetAudioMime)) {
            targetRate = MediaRouting.normalizeOpusSampleRate(targetRate);
        }
        int targetChannels = Math.max(1, Math.min(2, track.channels));
        int safeBitrate = bitrate > 0 ? bitrate : DEFAULT_AUDIO_BITRATE;

        try (ExtractorPcmFrameSource source = new ExtractorPcmFrameSource(
                context, uri, targetRate, targetChannels);
             AudioPcmEncoder encoder = new AudioPcmEncoder(
                     out, container, targetAudioMime, targetRate, targetChannels, safeBitrate)) {
            short[] chunk = new short[PCM_CHUNK_FRAMES * targetChannels];
            long emittedFrames = 0L;
            while (true) {
                cancel.check();
                int read = source.readFrames(chunk, PCM_CHUNK_FRAMES, cancel);
                if (read < 0) {
                    break;
                }
                if (read > 0) {
                    long ptsUs = (emittedFrames * 1_000_000L) / targetRate;
                    encoder.encode(chunk, read, targetChannels, ptsUs, cancel);
                    emittedFrames += read;
                }
            }
            if (emittedFrames == 0L) {
                throw new IOException("解码后没有产生音频采样。");
            }
            encoder.finish(cancel);
        }
    }

    private static void transcodeVideoFile(Context context,
                                           Uri uri,
                                           File out,
                                           MediaRouting.RoutePlan plan,
                                           ConversionOptions options,
                                           Cancel cancel) throws Exception {
        TrackInfo videoInfo = inspectFirstTrack(context, uri, "video/");
        if (videoInfo == null) {
            throw new IOException("这个文件没有视频轨道，无法导出视频格式。");
        }
        TrackInfo audioInfo = inspectFirstTrack(context, uri, "audio/");

        File preparedAudio = null;
        MediaExtractor videoExtractor = new MediaExtractor();
        MediaExtractor audioExtractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        Surface encoderInputSurface = null;
        EglCore eglCore = null;
        EGLSurface eglSurface = null;
        SurfaceTextureRenderer renderer = null;
        MediaMuxer muxer = null;

        try {
            // Stage 1: prepare audio track in a compatible format before starting the final muxer.
            int preparedAudioTrack = -1;
            MediaFormat preparedAudioFormat = null;
            if (audioInfo != null && plan.targetAudioMime != null) {
                boolean canCopyAudio = options.sampleRate == 0
                        && isAudioCompatibleWithContainer(audioInfo.mime, plan.container);
                if (canCopyAudio) {
                    audioExtractor = new MediaExtractor();
                    audioExtractor.setDataSource(context, uri, null);
                    preparedAudioTrack = audioInfo.index;
                    preparedAudioFormat = audioExtractor.getTrackFormat(preparedAudioTrack);
                } else {
                    MediaRouting.ContainerFormat audioContainer =
                            plan.container == MediaRouting.ContainerFormat.WEBM_VIDEO
                                    ? MediaRouting.ContainerFormat.WEBM_AUDIO
                                    : MediaRouting.ContainerFormat.M4A;
                    preparedAudio = MediaIo.scratch(context, audioContainer.extension);
                    transcodeAudioTrack(context, uri, preparedAudio, audioContainer,
                            plan.targetAudioMime, options.audioBitrate, options.sampleRate, cancel);
                    audioExtractor = new MediaExtractor();
                    audioExtractor.setDataSource(preparedAudio.getAbsolutePath());
                    for (int i = 0; i < audioExtractor.getTrackCount(); i++) {
                        MediaFormat f = audioExtractor.getTrackFormat(i);
                        String m = f.getString(MediaFormat.KEY_MIME);
                        if (m != null && m.startsWith("audio/")) {
                            preparedAudioTrack = i;
                            preparedAudioFormat = f;
                            break;
                        }
                    }
                }
            }

            // Stage 2: decode -> Surface -> encode target video codec -> mux with prepared audio.
            videoExtractor.setDataSource(context, uri, null);
            MediaFormat srcVideoFormat = videoExtractor.getTrackFormat(videoInfo.index);
            int srcW = srcVideoFormat.getInteger(MediaFormat.KEY_WIDTH);
            int srcH = srcVideoFormat.getInteger(MediaFormat.KEY_HEIGHT);
            int rotation = srcVideoFormat.containsKey(MediaFormat.KEY_ROTATION)
                    ? srcVideoFormat.getInteger(MediaFormat.KEY_ROTATION) : 0;
            int[] size = VideoTool.targetSize(srcW, srcH, options.resolutionIndex);
            int outW = size[0];
            int outH = size[1];
            int bitrate = VideoTool.targetBitrate(outW, outH, options.videoBitrateIndex);
            int fps = VideoTool.frameRate(srcVideoFormat);

            MediaFormat encFormat = MediaFormat.createVideoFormat(plan.targetVideoMime, outW, outH);
            encFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            encFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            encFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            encFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType(plan.targetVideoMime);
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderInputSurface = encoder.createInputSurface();
            encoder.start();

            boolean needsScaling = outW != srcW || outH != srcH;
            float[] identityMvp = needsScaling ? VideoTransformMath.identity() : null;
            float[] identityTex = needsScaling ? VideoTransformMath.identity() : null;
            decoder = MediaCodec.createDecoderByType(videoInfo.mime);
            if (needsScaling) {
                eglCore = new EglCore();
                eglSurface = eglCore.createWindowSurface(encoderInputSurface);
                eglCore.makeCurrent(eglSurface);
                renderer = new SurfaceTextureRenderer(outW, outH);
                decoder.configure(srcVideoFormat, renderer.getDecoderSurface(), null, 0);
            } else {
                decoder.configure(srcVideoFormat, encoderInputSurface, null, 0);
            }
            decoder.start();

            muxer = createMuxer(out, plan.container);
            if (rotation != 0) {
                muxer.setOrientationHint(rotation);
            }
            int dstAudioTrack = preparedAudioFormat != null ? muxer.addTrack(preparedAudioFormat) : -1;
            int dstVideoTrack = -1;
            boolean muxerStarted = false;

            videoExtractor.selectTrack(videoInfo.index);
            boolean inputDone = false;
            boolean decoderOutputDone = false;
            boolean outputDone = false;
            int idle = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!outputDone) {
                cancel.check();
                boolean progressed = false;
                if (!inputDone) {
                    int inIndex = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            int sampleSize = videoExtractor.readSampleData(inBuf, 0);
                            long sampleTime = videoExtractor.getSampleTime();
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                decoder.queueInputBuffer(inIndex, 0, sampleSize, Math.max(0L, sampleTime),
                                        SampleFlags.forDecoderInput(videoExtractor.getSampleFlags()));
                                videoExtractor.advance();
                            }
                            progressed = true;
                        }
                    }
                }

                if (!decoderOutputDone) {
                    int outIndex = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US);
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        progressed = true;
                    } else if (outIndex >= 0) {
                        boolean render = info.size != 0;
                        decoder.releaseOutputBuffer(outIndex, render);
                        if (render && renderer != null) {
                            renderer.awaitNewImage(cancel);
                            renderer.drawFrame(identityMvp, identityTex);
                            eglCore.setPresentationTime(eglSurface, Math.max(0L, info.presentationTimeUs) * 1000L);
                            eglCore.swapBuffers(eglSurface);
                        }
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderOutputDone = true;
                            encoder.signalEndOfInputStream();
                        }
                        progressed = true;
                    }
                }

                int encIndex = encoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US);
                if (encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        dstVideoTrack = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
                    progressed = true;
                } else if (encIndex >= 0) {
                    ByteBuffer encoded = encoder.getOutputBuffer(encIndex);
                    if (encoded != null && info.size > 0 && muxerStarted
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        encoded.position(info.offset);
                        encoded.limit(info.offset + info.size);
                        muxer.writeSampleData(dstVideoTrack, encoded, info);
                    }
                    encoder.releaseOutputBuffer(encIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                    progressed = true;
                }
                idle = progressed ? 0 : idle + 1;
                if (idle > MAX_IDLE_ITERATIONS) {
                    throw new IOException("视频编码器长时间无响应，请尝试降低分辨率或更换格式。");
                }
            }

            if (!muxerStarted) {
                throw new IOException("视频编码器未输出有效格式，无法写入文件。");
            }

            if (audioExtractor != null && preparedAudioTrack >= 0 && dstAudioTrack >= 0) {
                audioExtractor.selectTrack(preparedAudioTrack);
                SampleBuffer audioBuf = SampleBuffer.forAudio(preparedAudioFormat);
                MediaCodec.BufferInfo audioBufInfo = new MediaCodec.BufferInfo();
                while (true) {
                    cancel.check();
                    int sizeRead = audioBuf.readSample(audioExtractor);
                    if (sizeRead < 0) {
                        break;
                    }
                    audioBufInfo.offset = 0;
                    audioBufInfo.size = sizeRead;
                    audioBufInfo.presentationTimeUs = Math.max(0L, audioExtractor.getSampleTime());
                    audioBufInfo.flags = SampleFlags.forMuxer(audioExtractor.getSampleFlags());
                    muxer.writeSampleData(dstAudioTrack, audioBuf.buffer(), audioBufInfo);
                    audioExtractor.advance();
                }
            }

            muxer.stop();
            if (out.length() == 0L) {
                throw new IOException("转码后未生成有效数据。");
            }
        } finally {
            releaseCodecQuietly(decoder);
            if (renderer != null) {
                try {
                    renderer.release();
                } catch (Exception ignored) {
                    // Best-effort cleanup.
                }
            }
            if (eglCore != null && eglSurface != null) {
                try {
                    eglCore.releaseSurface(eglSurface);
                } catch (Exception ignored) {
                    // Best-effort cleanup.
                }
            }
            if (eglCore != null) {
                try {
                    eglCore.release();
                } catch (Exception ignored) {
                    // Best-effort cleanup.
                }
            }
            releaseSurfaceQuietly(encoderInputSurface);
            releaseCodecQuietly(encoder);
            releaseMuxerQuietly(muxer);
            videoExtractor.release();
            if (audioExtractor != null) {
                audioExtractor.release();
            }
            deleteQuietly(preparedAudio);
        }
    }

    // ------------------------------------------------------------ Streaming PCM decoder & encoder

    /**
     * Streams decoded 16-bit PCM frames from a SAF URI or file through {@link MediaExtractor} and
     * {@link MediaCodec}, resampling and channel-mapping in fixed-size chunks on the fly.
     */
    private static final class ExtractorPcmFrameSource implements PcmMixer.PcmFrameSource {
        private final Context context;
        private final Uri uri;
        private final int targetRate;
        private final int targetChannels;

        private MediaExtractor extractor;
        private MediaCodec decoder;
        private int audioTrack = -1;
        private int srcRate = 44_100;
        private int srcChannels = 2;
        private int pcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
        private boolean inputDone;
        private boolean outputDone;
        private short[] pending = new short[0];
        private int pendingOffset;
        private int pendingLen;

        ExtractorPcmFrameSource(Context context, Uri uri, int targetRate, int targetChannels)
                throws Exception {
            this.context = context;
            this.uri = uri;
            this.targetRate = targetRate;
            this.targetChannels = targetChannels;
            open();
        }

        private void open() throws Exception {
            close();
            extractor = new MediaExtractor();
            extractor.setDataSource(context, uri, null);
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    format = f;
                    break;
                }
            }
            if (format == null) {
                throw new IOException("文件中没有可解码的音轨。");
            }
            srcRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44_100;
            srcChannels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING);
            } else {
                pcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
            }
            extractor.selectTrack(audioTrack);
            String mime = format.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(format, null, null, 0);
            decoder.start();
            inputDone = false;
            outputDone = false;
            pendingOffset = 0;
            pendingLen = 0;
        }

        @Override
        public int readFrames(short[] dst, int maxFrames, Cancel cancel) throws IOException {
            int maxSamples = maxFrames * targetChannels;
            int copied = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int idle = 0;

            while (copied < maxSamples) {
                if (cancel != null) {
                    cancel.check();
                }
                if (pendingLen > 0) {
                    int take = Math.min(maxSamples - copied, pendingLen);
                    System.arraycopy(pending, pendingOffset, dst, copied, take);
                    pendingOffset += take;
                    pendingLen -= take;
                    copied += take;
                    continue;
                }
                if (outputDone) {
                    break;
                }

                boolean progressed = false;
                if (!inputDone) {
                    int inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int size = extractor.readSampleData(inBuf, 0);
                            if (size < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long pts = Math.max(0L, extractor.getSampleTime());
                                decoder.queueInputBuffer(inIdx, 0, size, pts, 0);
                                extractor.advance();
                            }
                        }
                        progressed = true;
                    }
                }

                int outIdx = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = decoder.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    progressed = true;
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
                        if (outBuf != null) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            short[] decoded = extractPcm16(outBuf.slice().order(ByteOrder.LITTLE_ENDIAN),
                                    pcmEncoding);
                            int srcFrames = srcChannels > 0 ? decoded.length / srcChannels : 0;
                            if (srcFrames > 0) {
                                short[] converted = PcmMixer.resampleAndRemap(
                                        decoded, srcFrames, srcChannels, srcRate,
                                        targetChannels, targetRate);
                                pending = converted;
                                pendingOffset = 0;
                                pendingLen = converted.length;
                            }
                        }
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                    decoder.releaseOutputBuffer(outIdx, false);
                    progressed = true;
                }

                idle = progressed ? 0 : idle + 1;
                if (idle > MAX_IDLE_ITERATIONS) {
                    throw new IOException("音频解码器长时间无响应。");
                }
            }

            if (copied == 0 && outputDone) {
                return -1;
            }
            return copied / targetChannels;
        }

        @Override
        public void rewind() throws IOException {
            try {
                open();
            } catch (IOException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IOException("无法循环读取背景音频：" + ex.getMessage(), ex);
            }
        }

        @Override
        public void close() {
            releaseCodecQuietly(decoder);
            decoder = null;
            if (extractor != null) {
                extractor.release();
                extractor = null;
            }
        }

        private static short[] extractPcm16(ByteBuffer buf, int encoding) {
            if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
                int count = buf.remaining() / 4;
                short[] out = new short[count];
                for (int i = 0; i < count; i++) {
                    float f = Math.max(-1f, Math.min(1f, buf.getFloat()));
                    out[i] = PcmMixer.clampPcm16(f * 32767f);
                }
                return out;
            }
            if (encoding == AudioFormat.ENCODING_PCM_8BIT) {
                int count = buf.remaining();
                short[] out = new short[count];
                for (int i = 0; i < count; i++) {
                    int v = (buf.get() & 0xFF) - 128;
                    out[i] = (short) (v << 8);
                }
                return out;
            }
            int count = buf.remaining() / 2;
            short[] out = new short[count];
            for (int i = 0; i < count; i++) {
                out[i] = buf.getShort();
            }
            return out;
        }
    }

    /** Streaming 16-bit PCM -> AAC or Opus encoder backed by {@link MediaCodec} + {@link MediaMuxer}. */
    private static final class AudioPcmEncoder implements Closeable {
        private final MediaCodec encoder;
        private final MediaMuxer muxer;
        private final int sampleRate;
        private int trackIndex = -1;
        private boolean muxerStarted;
        private boolean finished;
        private long lastPtsUs;

        AudioPcmEncoder(File outFile,
                        MediaRouting.ContainerFormat container,
                        String mimeType,
                        int sampleRate,
                        int channels,
                        int bitrate) throws IOException {
            this.sampleRate = sampleRate;
            MediaFormat fmt = MediaFormat.createAudioFormat(mimeType, sampleRate, channels);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_CHUNK_FRAMES * channels * 4);
            if (MediaRouting.MIME_AAC.equals(mimeType)) {
                fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            }
            this.encoder = MediaCodec.createEncoderByType(mimeType);
            this.encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            this.encoder.start();
            this.muxer = createMuxer(outFile, container);
        }

        void encode(short[] pcm, int frames, int channels, long ptsUs, Cancel cancel)
                throws IOException {
            int totalBytes = frames * channels * 2;
            byte[] raw = new byte[totalBytes];
            int bi = 0;
            int totalSamples = frames * channels;
            for (int i = 0; i < totalSamples; i++) {
                short s = pcm[i];
                raw[bi++] = (byte) (s & 0xFF);
                raw[bi++] = (byte) ((s >>> 8) & 0xFF);
            }

            int offset = 0;
            long currentPts = ptsUs;
            int idle = 0;
            while (offset < totalBytes) {
                if (cancel != null) {
                    cancel.check();
                }
                boolean progressed = false;
                int inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        int toWrite = Math.min(inBuf.remaining(), totalBytes - offset);
                        // Align to frame boundary (channels * 2 bytes).
                        int frameBytes = channels * 2;
                        toWrite = (toWrite / frameBytes) * frameBytes;
                        if (toWrite <= 0) {
                            toWrite = Math.min(inBuf.remaining(), totalBytes - offset);
                        }
                        inBuf.put(raw, offset, toWrite);
                        encoder.queueInputBuffer(inIdx, 0, toWrite, currentPts, 0);
                        int pushedFrames = toWrite / frameBytes;
                        currentPts += (pushedFrames * 1_000_000L) / sampleRate;
                        lastPtsUs = currentPts;
                        offset += toWrite;
                    }
                    progressed = true;
                }
                if (drain(false, cancel)) {
                    progressed = true;
                }
                idle = progressed ? 0 : idle + 1;
                if (idle > MAX_IDLE_ITERATIONS) {
                    throw new IOException("音频编码器长时间无响应。");
                }
            }
        }

        void finish(Cancel cancel) throws IOException {
            if (finished) {
                return;
            }
            finished = true;
            int idle = 0;
            while (true) {
                if (cancel != null) {
                    cancel.check();
                }
                int inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
                if (inIdx >= 0) {
                    encoder.queueInputBuffer(inIdx, 0, 0, lastPtsUs,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    break;
                }
                drain(false, cancel);
                if (++idle > MAX_IDLE_ITERATIONS) {
                    throw new IOException("音频编码器结束信号超时。");
                }
            }
            drain(true, cancel);
            if (!muxerStarted) {
                throw new IOException("音频编码器未输出有效格式。");
            }
            muxer.stop();
        }

        private boolean drain(boolean waitForEos, Cancel cancel) throws IOException {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean any = false;
            int idle = 0;
            while (true) {
                if (cancel != null) {
                    cancel.check();
                }
                int outIdx = encoder.dequeueOutputBuffer(info, waitForEos ? CODEC_TIMEOUT_US : 0);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!waitForEos) {
                        return any;
                    }
                    if (++idle > MAX_IDLE_ITERATIONS) {
                        throw new IOException("音频编码器输出刷新超时。");
                    }
                    continue;
                }
                any = true;
                idle = 0;
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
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
                        return true;
                    }
                }
            }
        }

        @Override
        public void close() {
            releaseCodecQuietly(encoder);
            releaseMuxerQuietly(muxer);
        }
    }

    // ------------------------------------------------------------ Helpers

    private static final class TrackInfo {
        final int index;
        final String mime;
        final int sampleRate;
        final int channels;
        final long durationUs;

        TrackInfo(int index, String mime, int sampleRate, int channels, long durationUs) {
            this.index = index;
            this.mime = mime;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.durationUs = durationUs;
        }
    }

    private static TrackInfo inspectFirstTrack(Context context, Uri uri, String mimePrefix)
            throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)) {
                    int sr = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44_100;
                    int ch = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                            ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
                    long dur = format.containsKey(MediaFormat.KEY_DURATION)
                            ? format.getLong(MediaFormat.KEY_DURATION) : -1L;
                    return new TrackInfo(i, mime, sr, ch, dur);
                }
            }
            return null;
        } finally {
            extractor.release();
        }
    }

    private static long resolveDurationUs(Context context, Uri uri, TrackInfo track) {
        if (track != null && track.durationUs > 0L) {
            return track.durationUs;
        }
        long ms = VideoTool.duration(context, uri);
        if (ms > 0L) {
            return ms * 1_000L;
        }
        return -1L;
    }

    private static MediaMuxer createMuxer(File out, MediaRouting.ContainerFormat container)
            throws IOException {
        int format;
        switch (container) {
            case WEBM_AUDIO:
            case WEBM_VIDEO:
                format = MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM;
                break;
            case OGG:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    format = MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG;
                } else {
                    throw new IOException("当前系统低于 Android 10（API 29），不支持 OGG 封装。");
                }
                break;
            case MP4:
            case M4A:
            default:
                format = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
                break;
        }
        return new MediaMuxer(out.getAbsolutePath(), format);
    }

    private static boolean isAudioCompatibleWithContainer(String audioMime,
                                                          MediaRouting.ContainerFormat container) {
        if (container == MediaRouting.ContainerFormat.MP4
                || container == MediaRouting.ContainerFormat.M4A) {
            return MediaRouting.isAac(audioMime);
        }
        if (container == MediaRouting.ContainerFormat.WEBM_VIDEO
                || container == MediaRouting.ContainerFormat.WEBM_AUDIO) {
            return MediaRouting.isOpus(audioMime) || MediaRouting.isVorbis(audioMime);
        }
        if (container == MediaRouting.ContainerFormat.OGG) {
            return MediaRouting.isOpus(audioMime);
        }
        return false;
    }

    private static String stripExtension(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "media";
        }
        String trimmed = sanitizeFileName(name);
        int dot = trimmed.lastIndexOf('.');
        return dot > 0 ? trimmed.substring(0, dot) : trimmed;
    }

    private static String sanitizeFileName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "output";
        }
        String cleaned = name.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_").trim();
        return cleaned.isEmpty() ? "output" : cleaned;
    }

    private static File uniqueFile(File dir, String name) {
        File candidate = new File(dir, name);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 10_000; i++) {
            File next = new File(dir, stem + " (" + i + ")" + ext);
            if (!next.exists()) {
                return next;
            }
        }
        return new File(dir, stem + "-" + System.currentTimeMillis() + ext);
    }

    private static void releaseCodecQuietly(MediaCodec codec) {
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
                // Already stopped or never started.
            }
            try {
                codec.release();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static void releaseSurfaceQuietly(Surface surface) {
        if (surface != null) {
            try {
                surface.release();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static void releaseMuxerQuietly(MediaMuxer muxer) {
        if (muxer != null) {
            try {
                muxer.release();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            file.delete();
        }
    }
}
