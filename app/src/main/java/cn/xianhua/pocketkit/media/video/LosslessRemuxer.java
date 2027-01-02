package cn.xianhua.pocketkit.media.video;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;

import java.io.File;
import java.io.IOException;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.SampleBuffer;
import cn.xianhua.pocketkit.media.SampleFlags;

/**
 * Fast lossless {@link MediaExtractor} to {@link MediaMuxer} remuxer for keyframe-aligned trim,
 * container rotation-hint updates, and audio track extraction.
 *
 * <p>Reads directly from SAF {@link Uri} via {@link MediaExtractor#setDataSource(Context, Uri, java.util.Map)}
 * without staging into cache, preserves {@link MediaFormat#KEY_ROTATION}, rebases all tracks
 * against the actual first video sync timestamp (never clamping pre-roll frames to zero),
 * interleaves video and audio packets chronologically, and checks {@link Cancel} on every sample.
 */
public final class LosslessRemuxer {

    private LosslessRemuxer() {
    }

    /**
     * Losslessly trims {@code uri} from {@code startMs} to {@code endMs}, preserving container
     * rotation metadata plus optional {@code additionalRotationDegrees}.
     */
    public static void trim(
            Context context,
            Uri uri,
            File outFile,
            long startMs,
            long endMs,
            int additionalRotationDegrees,
            Cancel cancel,
            ProgressListener progress) throws Exception {
        Cancel c = cancel == null ? new Cancel() : cancel;
        ProgressListener listener = progress == null ? ProgressListener.NONE : progress;
        c.check();

        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        try {
            extractor.setDataSource(context, uri, null);
            int trackCount = extractor.getTrackCount();
            int[] targetTrack = new int[trackCount];
            int videoTrack = -1;
            int sourceRotation = 0;
            long mediaDurationUs = 0L;
            int initialBufferCapacity = SampleBuffer.VIDEO_MIN_CAPACITY;

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            for (int i = 0; i < trackCount; i++) {
                c.check();
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null || (!mime.startsWith("video/") && !mime.startsWith("audio/"))) {
                    targetTrack[i] = -1;
                    continue;
                }
                try {
                    targetTrack[i] = muxer.addTrack(format);
                } catch (Exception e) {
                    targetTrack[i] = -1;
                    continue;
                }
                initialBufferCapacity = Math.max(
                        initialBufferCapacity,
                        SampleBuffer.initialCapacityForFormat(format, SampleBuffer.VIDEO_MIN_CAPACITY));
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    mediaDurationUs = Math.max(mediaDurationUs, format.getLong(MediaFormat.KEY_DURATION));
                }
                if (videoTrack < 0 && mime.startsWith("video/")) {
                    videoTrack = i;
                    if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                        sourceRotation = format.getInteger(MediaFormat.KEY_ROTATION);
                    }
                }
            }
            if (videoTrack < 0) {
                throw new IOException("这个文件里没有视频轨道。若要提取音频，请用「视频提取音频」。");
            }

            int effectiveRotation = VideoEditSpec.normalizeRotation(sourceRotation + additionalRotationDegrees);
            if (effectiveRotation != 0) {
                muxer.setOrientationHint(effectiveRotation);
            }

            long startUs = Math.max(0L, startMs) * 1000L;
            long endUs = endMs >= Long.MAX_VALUE / 2000L ? Long.MAX_VALUE : endMs * 1000L;

            // Locate the actual first video sync timestamp so both video and audio rebase cleanly
            // without clamping pre-roll samples to PTS=0.
            extractor.selectTrack(videoTrack);
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            long baseUs = extractor.getSampleTime();
            if (baseUs < 0L) {
                throw new IOException("所选时间段内没有可复制的画面，请检查起止时间");
            }
            extractor.unselectTrack(videoTrack);

            // Select all included tracks simultaneously so MediaExtractor yields samples interleaved
            // in chronological PTS order.
            for (int i = 0; i < trackCount; i++) {
                if (targetTrack[i] >= 0) {
                    extractor.selectTrack(i);
                }
            }
            extractor.seekTo(baseUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            long spanUs = (endUs == Long.MAX_VALUE && mediaDurationUs > baseUs)
                    ? (mediaDurationUs - baseUs)
                    : (endUs != Long.MAX_VALUE && endUs > baseUs ? (endUs - baseUs) : 1L);
            TimelineRebaser rebaser = new TimelineRebaser(1.0f);
            rebaser.beginSegment(baseUs);
            TimelineRebaser.ProgressTracker tracker = new TimelineRebaser.ProgressTracker(spanUs);

            muxer.start();
            muxerStarted = true;

            SampleBuffer sampleBuffer = new SampleBuffer(initialBufferCapacity);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long writtenBytes = 0L;
            long writtenSamples = 0L;

            long videoStopUs = VideoTranscoder.reorderLimitUs(endUs);

            while (true) {
                c.check();
                int srcTrack = extractor.getSampleTrackIndex();
                if (srcTrack < 0) {
                    break;
                }
                long sampleTimeUs = extractor.getSampleTime();
                if (sampleTimeUs < 0L) {
                    break;
                }
                long trackStopUs = (srcTrack == videoTrack) ? videoStopUs : endUs;
                if (sampleTimeUs > trackStopUs) {
                    // Unselect tracks that have passed their stop boundary; stop once no active tracks remain.
                    extractor.unselectTrack(srcTrack);
                    targetTrack[srcTrack] = -1;
                    boolean anyLeft = false;
                    for (int t : targetTrack) {
                        if (t >= 0) {
                            anyLeft = true;
                            break;
                        }
                    }
                    if (!anyLeft) {
                        break;
                    }
                    continue;
                }
                if (sampleTimeUs > endUs) {
                    // Within the B-frame reorder margin: skip writing out-of-range frames without
                    // unselecting the video track so trailing B-frames <= endUs are preserved.
                    extractor.advance();
                    continue;
                }

                int dstTrack = targetTrack[srcTrack];
                if (dstTrack < 0) {
                    extractor.advance();
                    continue;
                }

                // Drop pre-roll audio/video samples earlier than baseUs instead of clamping to 0.
                long rebasedPtsUs = rebaser.rebaseSample(sampleTimeUs);
                if (rebasedPtsUs < 0L) {
                    extractor.advance();
                    continue;
                }

                int sampleSize = sampleBuffer.readSample(extractor);
                if (sampleSize < 0) {
                    break;
                }
                info.offset = 0;
                info.size = sampleSize;
                info.presentationTimeUs = rebasedPtsUs;
                info.flags = SampleFlags.forMuxer(extractor.getSampleFlags());
                muxer.writeSampleData(dstTrack, sampleBuffer.buffer(), info);
                writtenBytes += sampleSize;
                writtenSamples++;

                if ((writtenSamples & 0x1F) == 0) {
                    listener.onProgress(tracker.update(rebasedPtsUs), "无损封装中");
                }
                extractor.advance();
            }

            if (writtenBytes == 0L) {
                throw new IOException("所选时间段内没有可复制的画面，请检查起止时间");
            }
            muxer.stop();
            muxerStarted = false;
            listener.onProgress(1.0f, "无损封装完成");
        } finally {
            extractor.release();
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Exception ignored) {
                        // Best effort stop before release on error/cancel.
                    }
                }
                try {
                    muxer.release();
                } catch (Exception ignored) {
                    // Best effort release.
                }
            }
        }
    }

    /**
     * Losslessly extracts the first audio track into {@code outFile} using the appropriate
     * {@link MediaMuxer} container format for the track MIME type.
     *
     * @return the extracted audio track MIME type (e.g. {@code audio/mp4a-latm})
     */
    public static String extractAudio(
            Context context,
            Uri uri,
            File outFile,
            Cancel cancel,
            ProgressListener progress) throws Exception {
        return extractAudio(context, uri, outFile, 0L, Long.MAX_VALUE, cancel, progress);
    }

    /**
     * Losslessly extracts the first audio track within {@code [startMs, endMs]} into {@code outFile}
     * using {@link ContainerFormat#muxerFormatForAudio} and {@link SampleBuffer#forAudio}.
     *
     * <p>If {@code endMs <= 0} or {@code endMs >= Long.MAX_VALUE / 2000L}, extraction runs to EOF.
     *
     * @return the extracted audio track MIME type (e.g. {@code audio/mp4a-latm}, {@code audio/opus})
     */
    public static String extractAudio(
            Context context,
            Uri uri,
            File outFile,
            long startMs,
            long endMs,
            Cancel cancel,
            ProgressListener progress) throws Exception {
        Cancel c = cancel == null ? new Cancel() : cancel;
        ProgressListener listener = progress == null ? ProgressListener.NONE : progress;
        c.check();

        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        try {
            extractor.setDataSource(context, uri, null);
            int audioTrack = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                c.check();
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    audioFormat = format;
                    break;
                }
            }
            if (audioTrack < 0 || audioFormat == null) {
                throw new IOException("这个视频没有音轨，无法提取音频。");
            }
            String trackMime = audioFormat.getString(MediaFormat.KEY_MIME);
            int muxerFormat = ContainerFormat.muxerFormatForAudio(trackMime, Build.VERSION.SDK_INT);
            muxer = new MediaMuxer(outFile.getAbsolutePath(), muxerFormat);
            int dstTrack = muxer.addTrack(audioFormat);
            extractor.selectTrack(audioTrack);

            long openEndMs = Long.MAX_VALUE / 2000L;
            long safeStartMs = Math.max(0L, startMs);
            long startUs = safeStartMs >= openEndMs ? Long.MAX_VALUE : safeStartMs * 1000L;
            long endUs = (endMs <= 0L || endMs >= openEndMs) ? Long.MAX_VALUE : endMs * 1000L;
            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            }

            long durationUs = audioFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? audioFormat.getLong(MediaFormat.KEY_DURATION) : 1L;
            long spanUs = (endUs != Long.MAX_VALUE && endUs > startUs)
                    ? (endUs - startUs)
                    : Math.max(1L, durationUs - startUs);
            TimelineRebaser.ProgressTracker tracker = new TimelineRebaser.ProgressTracker(spanUs);

            muxer.start();
            muxerStarted = true;

            SampleBuffer sampleBuffer = SampleBuffer.forAudio(audioFormat);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long written = 0L;
            long count = 0L;
            long baseUs = -1L;

            while (true) {
                c.check();
                long sampleTimeUs = extractor.getSampleTime();
                if (sampleTimeUs < 0L || sampleTimeUs > endUs) {
                    break;
                }
                int size = sampleBuffer.readSample(extractor);
                if (size < 0) {
                    break;
                }
                if (baseUs < 0L) {
                    baseUs = sampleTimeUs;
                }
                long ptsUs = Math.max(0L, sampleTimeUs - baseUs);
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = ptsUs;
                info.flags = SampleFlags.forMuxer(extractor.getSampleFlags());
                muxer.writeSampleData(dstTrack, sampleBuffer.buffer(), info);
                written += size;
                count++;
                if ((count & 0x1F) == 0) {
                    listener.onProgress(tracker.update(ptsUs), "提取音轨中");
                }
                extractor.advance();
            }
            if (written == 0L) {
                throw new IOException(startUs > 0L || endUs != Long.MAX_VALUE
                        ? "所选时间段内没有可提取的音频数据"
                        : "这个视频的音轨没有可复制的数据");
            }
            muxer.stop();
            muxerStarted = false;
            listener.onProgress(1.0f, "提取完成");
            return trackMime;
        } finally {
            extractor.release();
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Exception ignored) {
                        // Best effort stop on error/cancel.
                    }
                }
                try {
                    muxer.release();
                } catch (Exception ignored) {
                    // Best effort release.
                }
            }
        }
    }
}
