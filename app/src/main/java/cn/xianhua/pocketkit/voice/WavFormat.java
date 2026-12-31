package cn.xianhua.pocketkit.voice;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Pure-Java streaming stereo/mono 16-bit PCM WAV writer and AAC/M4A framing configuration helper.
 */
public final class WavFormat {
    public static final int HEADER_BYTES = 44;
    private static final int CHUNK_FRAMES = 4096;

    private WavFormat() {}

    /** Builds a 44-byte canonical PCM WAV header for 16-bit little-endian mono or stereo audio. */
    public static byte[] buildHeader(int sampleRate, int channels, long totalFrames) {
        if (sampleRate < 8000 || sampleRate > 48000) throw new IllegalArgumentException("无效采样率：" + sampleRate);
        if (channels != 1 && channels != 2) throw new IllegalArgumentException("无效声道数：" + channels);
        if (totalFrames < 0) throw new IllegalArgumentException("无效帧数：" + totalFrames);
        long pcmBytes = totalFrames * channels * 2L;
        if (pcmBytes > 0xfffffff0L) throw new IllegalArgumentException("音频过大，超出 WAV 4GB 限制");

        byte[] header = new byte[HEADER_BYTES];
        putAscii(header, 0, "RIFF");
        putLe32(header, 4, 36L + pcmBytes);
        putAscii(header, 8, "WAVEfmt ");
        putLe32(header, 16, 16L); // PCM chunk size
        putLe16(header, 20, 1);   // PCM format
        putLe16(header, 22, channels);
        putLe32(header, 24, sampleRate);
        putLe32(header, 28, sampleRate * (long) channels * 2L); // byteRate
        putLe16(header, 32, channels * 2); // blockAlign
        putLe16(header, 34, 16); // bitsPerSample
        putAscii(header, 36, "data");
        putLe32(header, 40, pcmBytes);
        return header;
    }

    /**
     * Streams a {@link PcmFrameSource} into {@code rawOut} as a 16-bit PCM WAV file
     * using fixed-size chunk buffers and reporting frame progress.
     */
    public static long writeStreaming(OutputStream rawOut, PcmFrameSource source,
                                      VoiceProcessor.ProgressListener progress,
                                      VoiceProcessor.Cancellation cancel) throws Exception {
        if (rawOut == null) throw new IllegalArgumentException("缺少输出流");
        if (source == null || source.totalFrames() <= 0) throw new IllegalArgumentException("音频为空");
        int sampleRate = source.sampleRate();
        int channels = source.channels();
        long totalFrames = source.totalFrames();

        BufferedOutputStream out = new BufferedOutputStream(rawOut, 32768);
        byte[] header = buildHeader(sampleRate, channels, totalFrames);
        out.write(header);

        float[] floats = new float[CHUNK_FRAMES * channels];
        byte[] bytes = new byte[CHUNK_FRAMES * channels * 2];
        long pos = 0;
        while (pos < totalFrames) {
            if (cancel != null) cancel.throwIfCancelled();
            int toRead = (int) Math.min(CHUNK_FRAMES, totalFrames - pos);
            int read = source.readFrames(pos, floats, toRead);
            if (read <= 0) break;
            int samples = read * channels;
            int bIdx = 0;
            for (int i = 0; i < samples; i++) {
                float v = floats[i];
                if (!Float.isFinite(v)) v = 0f;
                v = Math.max(-1f, Math.min(1f, v));
                int s = Math.round(v * (v < 0f ? 32768f : 32767f));
                if (s < -32768) s = -32768;
                else if (s > 32767) s = 32767;
                bytes[bIdx++] = (byte) (s & 0xff);
                bytes[bIdx++] = (byte) ((s >>> 8) & 0xff);
            }
            out.write(bytes, 0, bIdx);
            pos += read;
            if (progress != null) progress.onProgress(pos, totalFrames);
        }
        out.flush();
        return HEADER_BYTES + pos * channels * 2L;
    }

    /** Pure-Java AAC-LC framing configuration used by MediaCodec M4A export and host tests. */
    public static final class AacConfig {
        public static final String MIME_AAC = "audio/mp4a-latm";
        public static final int AAC_FRAME_SAMPLES = 1024;

        public final int sampleRate;
        public final int channels;
        public final int bitrateBps;
        public final int maxInputBytes;

        public AacConfig(int sampleRate, int channels) {
            if (sampleRate < 8000 || sampleRate > 48000) throw new IllegalArgumentException("无效采样率：" + sampleRate);
            if (channels != 1 && channels != 2) throw new IllegalArgumentException("无效声道数：" + channels);
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bitrateBps = channels == 2 ? 192_000 : 128_000;
            this.maxInputBytes = AAC_FRAME_SAMPLES * channels * 2 * 4;
        }

        /** Computes presentation timestamp in microseconds for a given PCM frame offset. */
        public long ptsUs(long frameOffset) {
            return (frameOffset * 1_000_000L) / sampleRate;
        }

        /** Estimates total AAC frames required for {@code totalPcmFrames}. */
        public long estimatedAacFrames(long totalPcmFrames) {
            if (totalPcmFrames <= 0) return 0;
            return (totalPcmFrames + AAC_FRAME_SAMPLES - 1) / AAC_FRAME_SAMPLES;
        }
    }

    private static void putAscii(byte[] dst, int offset, String value) {
        byte[] ascii = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ascii, 0, dst, offset, ascii.length);
    }

    private static void putLe16(byte[] dst, int offset, int value) {
        dst[offset] = (byte) (value & 0xff);
        dst[offset + 1] = (byte) ((value >>> 8) & 0xff);
    }

    private static void putLe32(byte[] dst, int offset, long value) {
        dst[offset] = (byte) (value & 0xff);
        dst[offset + 1] = (byte) ((value >>> 8) & 0xff);
        dst[offset + 2] = (byte) ((value >>> 16) & 0xff);
        dst[offset + 3] = (byte) ((value >>> 24) & 0xff);
    }
}
