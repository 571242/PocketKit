package cn.xianhua.pocketkit.voice;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

/**
 * Android MediaExtractor / MediaCodec / MediaMuxer / SAF bridge.
 * Streams stereo or mono audio in fixed chunks into {@link PcmTrackStore} without duration caps,
 * never modifies input Uris, and exports both stereo/mono WAV and M4A (AAC-LC).
 */
public final class AndroidAudioIo {
    private static final int MAX_SAMPLE_RATE = 48000;
    private static final int MIN_SAMPLE_RATE = 8000;
    private static final int STREAM_CHUNK_FRAMES = 4096;

    private AndroidAudioIo() {}

    public enum ExportFormat {
        M4A("M4A (AAC)", "audio/mp4", ".m4a"),
        WAV("WAV (16-bit PCM)", "audio/wav", ".wav");

        public final String label;
        public final String mimeType;
        public final String extension;

        ExportFormat(String label, String mimeType, String extension) {
            this.label = label;
            this.mimeType = mimeType;
            this.extension = extension;
        }
    }

    /**
     * Decodes any Android-supported audio {@link Uri} in bounded chunks directly into a
     * disk-backed {@link PcmTrackStore}, preserving mono (1ch) or stereo (2ch) audio
     * (downmixing >2 channels to stereo) with no artificial duration cap.
     */
    public static PcmTrackStore decodeToStore(Context context, Uri uri, File cacheDir,
                                              VoiceProcessor.ProgressListener progress,
                                              VoiceProcessor.Cancellation cancel) throws Exception {
        if (uri == null) throw new IllegalArgumentException("请先选择音频文件");
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        PcmTrackStore store = null;
        boolean succeeded = false;
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    inputFormat = candidate;
                    break;
                }
            }
            if (inputFormat == null) throw new IllegalArgumentException("文件中没有可解码的音轨");
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            if (mime == null) throw new IllegalArgumentException("音轨格式不明");

            long estimatedDurationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION) : -1L;

            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(inputFormat, null, null, 0);
            decoder.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int sampleRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 0;
            int sourceChannels = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 0;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            if (inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                encoding = inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING);
            }

            float[] chunkFloats = null;
            boolean inputEnded = false;
            boolean outputEnded = false;
            int idle = 0;

            while (!outputEnded) {
                if (cancel != null) cancel.throwIfCancelled();
                boolean progressed = false;

                if (!inputEnded) {
                    int index = decoder.dequeueInputBuffer(10_000);
                    if (index >= 0) {
                        ByteBuffer buffer = decoder.getInputBuffer(index);
                        if (buffer == null) throw new IllegalStateException("解码器未提供输入缓冲区");
                        buffer.clear();
                        int size = extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            long timeUs = Math.max(0L, extractor.getSampleTime());
                            decoder.queueInputBuffer(index, 0, size, timeUs, 0);
                            extractor.advance();
                        }
                        progressed = true;
                    }
                }

                int outputIndex = decoder.dequeueOutputBuffer(info, 10_000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = decoder.getOutputFormat();
                    sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    sourceChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        encoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    validateDecodedFormat(sampleRate, sourceChannels, encoding);
                    if (store == null) {
                        int outCh = Math.min(2, sourceChannels);
                        store = PcmTrackStore.create(cacheDir, sampleRate, outCh);
                        chunkFloats = new float[STREAM_CHUNK_FRAMES * outCh];
                    }
                    progressed = true;
                } else if (outputIndex >= 0) {
                    if (info.size > 0) {
                        if (store == null) {
                            validateDecodedFormat(sampleRate, sourceChannels, encoding);
                            int outCh = Math.min(2, sourceChannels);
                            store = PcmTrackStore.create(cacheDir, sampleRate, outCh);
                            chunkFloats = new float[STREAM_CHUNK_FRAMES * outCh];
                        }
                        ByteBuffer buffer = decoder.getOutputBuffer(outputIndex);
                        if (buffer == null) throw new IllegalStateException("解码器未提供输出缓冲区");
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        ByteBuffer slice = buffer.slice().order(ByteOrder.LITTLE_ENDIAN);
                        appendDecodedBuffer(slice, sourceChannels, store.channels(), encoding, chunkFloats, store, cancel);

                        if (progress != null && estimatedDurationUs > 0) {
                            long estFrames = Math.max(store.totalFrames(),
                                    (estimatedDurationUs * sampleRate) / 1_000_000L);
                            progress.onProgress(store.totalFrames(), estFrames);
                        }
                    }
                    outputEnded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    decoder.releaseOutputBuffer(outputIndex, false);
                    progressed = true;
                }
                idle = progressed ? 0 : idle + 1;
                if (idle > 800) throw new IllegalStateException("音频解码器长时间无响应");
            }

            if (store == null || store.totalFrames() <= 0) {
                throw new IllegalArgumentException("解码后没有音频样本");
            }
            succeeded = true;
            return store;
        } finally {
            if (!succeeded && store != null) store.close();
            if (decoder != null) {
                try { decoder.stop(); } catch (RuntimeException ignored) {}
                decoder.release();
            }
            extractor.release();
        }
    }

    /** Exports a streaming {@link PcmFrameSource} as 16-bit PCM WAV to a SAF {@link Uri}. */
    public static long exportWav(ContentResolver resolver, Uri destination, PcmFrameSource source,
                                 VoiceProcessor.ProgressListener progress,
                                 VoiceProcessor.Cancellation cancel) throws Exception {
        if (destination == null) throw new IllegalArgumentException("没有选择保存位置");
        try (OutputStream raw = resolver.openOutputStream(destination, "w")) {
            if (raw == null) throw new IllegalStateException("无法打开保存位置");
            return WavFormat.writeStreaming(raw, source, progress, cancel);
        }
    }

    /** Exports a streaming {@link PcmFrameSource} as 16-bit PCM WAV to a local {@link File}. */
    public static long exportWav(File destination, PcmFrameSource source,
                                 VoiceProcessor.ProgressListener progress,
                                 VoiceProcessor.Cancellation cancel) throws Exception {
        if (destination == null) throw new IllegalArgumentException("缺少目标文件");
        try (OutputStream raw = new FileOutputStream(destination)) {
            return WavFormat.writeStreaming(raw, source, progress, cancel);
        }
    }

    /**
     * Exports a streaming {@link PcmFrameSource} as M4A (AAC-LC in MP4 container) to a SAF {@link Uri}.
     * Encodes to a temporary file in {@code cacheDir} first (since MediaMuxer requires random-access seek)
     * and streams to the SAF destination, always deleting the temporary file.
     */
    public static long exportM4a(ContentResolver resolver, Uri destination, File cacheDir,
                                 PcmFrameSource source,
                                 VoiceProcessor.ProgressListener progress,
                                 VoiceProcessor.Cancellation cancel) throws Exception {
        if (destination == null) throw new IllegalArgumentException("没有选择保存位置");
        File tempDir = new File(cacheDir, "voice-export-tmp");
        if (!tempDir.isDirectory() && !tempDir.mkdirs()) throw new IOException("无法创建导出缓存目录");
        VoiceStorage.ensureFreeSpace(tempDir, PcmTrackStore.DEFAULT_MIN_FREE_BYTES);
        File tempM4a = new File(tempDir, "export-" + UUID.randomUUID() + ".m4a");
        try {
            exportM4a(tempM4a, source, progress, cancel);
            if (cancel != null) cancel.throwIfCancelled();
            try (InputStream in = new BufferedInputStream(new FileInputStream(tempM4a), 32768);
                 OutputStream out = resolver.openOutputStream(destination, "w")) {
                if (out == null) throw new IllegalStateException("无法打开保存位置");
                BufferedOutputStream bos = new BufferedOutputStream(out, 32768);
                byte[] buf = new byte[32768];
                long copied = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.throwIfCancelled();
                    bos.write(buf, 0, n);
                    copied += n;
                }
                bos.flush();
                return copied;
            }
        } finally {
            tempM4a.delete();
        }
    }

    /**
     * Exports a streaming {@link PcmFrameSource} as M4A (AAC-LC) directly to a local {@link File}
     * using Android's {@link MediaCodec} and {@link MediaMuxer}.
     */
    public static long exportM4a(File destination, PcmFrameSource source,
                                 VoiceProcessor.ProgressListener progress,
                                 VoiceProcessor.Cancellation cancel) throws Exception {
        if (destination == null) throw new IllegalArgumentException("缺少目标文件");
        if (source == null || source.totalFrames() <= 0) throw new IllegalArgumentException("音频为空");

        WavFormat.AacConfig cfg = new WavFormat.AacConfig(source.sampleRate(), source.channels());
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        boolean muxerStopped = false;
        boolean muxerReleased = false;
        boolean succeeded = false;
        try {
            MediaFormat format = MediaFormat.createAudioFormat(WavFormat.AacConfig.MIME_AAC, cfg.sampleRate, cfg.channels);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrateBps);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, cfg.maxInputBytes);

            encoder = MediaCodec.createEncoderByType(WavFormat.AacConfig.MIME_AAC);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(destination.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int trackIndex = -1;

            long totalFrames = source.totalFrames();
            long framesFed = 0;
            float[] floatBuf = new float[STREAM_CHUNK_FRAMES * cfg.channels];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int idle = 0;

            while (!outputDone) {
                if (cancel != null) cancel.throwIfCancelled();
                boolean progressed = false;

                if (!inputDone) {
                    int inIdx = encoder.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                        if (inBuf == null) throw new IllegalStateException("AAC 编码器未提供输入缓冲区");
                        inBuf.clear();
                        int maxFramesForBuf = Math.min(STREAM_CHUNK_FRAMES, inBuf.capacity() / (cfg.channels * 2));
                        if (framesFed >= totalFrames) {
                            encoder.queueInputBuffer(inIdx, 0, 0, cfg.ptsUs(framesFed), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            int toRead = (int) Math.min(maxFramesForBuf, totalFrames - framesFed);
                            int read = source.readFrames(framesFed, floatBuf, toRead);
                            if (read <= 0) {
                                encoder.queueInputBuffer(inIdx, 0, 0, cfg.ptsUs(framesFed), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                inBuf.order(ByteOrder.LITTLE_ENDIAN);
                                int samples = read * cfg.channels;
                                for (int i = 0; i < samples; i++) {
                                    float v = floatBuf[i];
                                    if (!Float.isFinite(v)) v = 0f;
                                    v = Math.max(-1f, Math.min(1f, v));
                                    int s = Math.round(v * (v < 0f ? 32768f : 32767f));
                                    if (s < -32768) s = -32768;
                                    else if (s > 32767) s = 32767;
                                    inBuf.putShort((short) s);
                                }
                                long ptsUs = cfg.ptsUs(framesFed);
                                framesFed += read;
                                encoder.queueInputBuffer(inIdx, 0, samples * 2, ptsUs, 0);
                                if (progress != null) progress.onProgress(framesFed, totalFrames);
                            }
                        }
                        progressed = true;
                    }
                }

                int outIdx = encoder.dequeueOutputBuffer(info, 10_000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (muxerStarted) throw new IllegalStateException("AAC 输出格式重复变更");
                    trackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                    progressed = true;
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (!muxerStarted) throw new IllegalStateException("AAC 编码器未报告输出格式");
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        muxer.writeSampleData(trackIndex, outBuf, info);
                    }
                    outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(outIdx, false);
                    progressed = true;
                }
                idle = progressed ? 0 : idle + 1;
                if (idle > 800) throw new IllegalStateException("AAC 编码器长时间无响应");
            }
            if (!muxerStarted) {
                throw new IllegalStateException("AAC 编码器未产出有效输出");
            }
            muxerStopped = true;
            muxer.stop();
            muxerReleased = true;
            muxer.release();
            succeeded = true;
            return destination.length();
        } finally {
            if (encoder != null) {
                try { encoder.stop(); } catch (RuntimeException ignored) {}
                encoder.release();
            }
            if (muxer != null) {
                if (muxerStarted && !muxerStopped) {
                    try { muxer.stop(); } catch (RuntimeException ignored) {}
                }
                if (!muxerReleased) {
                    try { muxer.release(); } catch (RuntimeException ignored) {}
                }
            }
            if (!succeeded) destination.delete();
        }
    }

    public static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) return cursor.getString(column);
            }
        } catch (RuntimeException ignored) {}
        return "所选音频";
    }

    private static void validateDecodedFormat(int sampleRate, int channels, int encoding) {
        if (sampleRate < MIN_SAMPLE_RATE || sampleRate > MAX_SAMPLE_RATE) {
            throw new IllegalArgumentException("仅支持 8–48 kHz 音频，当前为 " + sampleRate + " Hz");
        }
        if (channels < 1 || channels > 8) {
            throw new IllegalArgumentException("不支持 " + channels + " 声道音频");
        }
        if (encoding != AudioFormat.ENCODING_PCM_16BIT
                && encoding != AudioFormat.ENCODING_PCM_FLOAT
                && encoding != AudioFormat.ENCODING_PCM_8BIT) {
            throw new IllegalArgumentException("设备解码器输出了不支持的 PCM 编码：" + encoding);
        }
    }

    private static void appendDecodedBuffer(ByteBuffer buffer, int srcChannels, int dstChannels,
                                            int encoding, float[] chunkFloats, PcmTrackStore store,
                                            VoiceProcessor.Cancellation cancel) throws Exception {
        int bytesPerSample = encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4
                : encoding == AudioFormat.ENCODING_PCM_16BIT ? 2 : 1;
        int totalFrames = buffer.remaining() / (bytesPerSample * srcChannels);
        int writtenFrames = 0;
        while (writtenFrames < totalFrames) {
            if (cancel != null) cancel.throwIfCancelled();
            int batch = Math.min(STREAM_CHUNK_FRAMES, totalFrames - writtenFrames);
            for (int f = 0; f < batch; f++) {
                if (dstChannels == 1) {
                    chunkFloats[f] = readSample(buffer, encoding);
                } else if (srcChannels == 2) {
                    chunkFloats[f * 2] = readSample(buffer, encoding);
                    chunkFloats[f * 2 + 1] = readSample(buffer, encoding);
                } else {
                    // Downmix >2 channels cleanly to stereo (even -> L, odd -> R)
                    float left = 0f, right = 0f;
                    int lc = 0, rc = 0;
                    for (int c = 0; c < srcChannels; c++) {
                        float v = readSample(buffer, encoding);
                        if ((c & 1) == 0) { left += v; lc++; } else { right += v; rc++; }
                    }
                    chunkFloats[f * 2] = lc > 0 ? left / lc : 0f;
                    chunkFloats[f * 2 + 1] = rc > 0 ? right / rc : left / Math.max(1, lc);
                }
            }
            store.appendInterleavedFloats(chunkFloats, batch);
            writtenFrames += batch;
        }
    }

    private static float readSample(ByteBuffer buffer, int encoding) {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) return buffer.getFloat();
        if (encoding == AudioFormat.ENCODING_PCM_8BIT) return ((buffer.get() & 0xff) - 128) / 128f;
        return buffer.getShort() / 32768f;
    }
}
