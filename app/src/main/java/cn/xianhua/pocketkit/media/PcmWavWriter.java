package cn.xianhua.pocketkit.media;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * Streaming 16-bit PCM WAV writer backed by {@link RandomAccessFile}.
 *
 * <p>Writes decoded PCM chunks directly to disk using a fixed-size byte buffer so long audio
 * tracks never accumulate uncompressed samples in RAM. The 44-byte RIFF/WAVE header is finalized
 * on {@link #close()}.
 */
public final class PcmWavWriter implements Closeable {

    private static final long MAX_PCM_BYTES = 0xFFFFFFD0L;
    private static final int HEADER_SIZE = 44;

    private final RandomAccessFile raf;
    private final int sampleRate;
    private final int channels;
    private final byte[] ioBuffer = new byte[16 * 1024];
    private long dataBytes;
    private boolean closed;

    public PcmWavWriter(File outFile, int sampleRate, int channels) throws IOException {
        if (outFile == null) {
            throw new IllegalArgumentException("输出文件不能为空");
        }
        if (sampleRate < 8_000 || sampleRate > 192_000) {
            throw new IllegalArgumentException("不支持的采样率：" + sampleRate + " Hz");
        }
        if (channels < 1 || channels > 8) {
            throw new IllegalArgumentException("不支持的声道数：" + channels);
        }
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.raf = new RandomAccessFile(outFile, "rw");
        this.raf.setLength(0);
        // Reserve 44-byte header space; patched with final sizes in close().
        this.raf.write(new byte[HEADER_SIZE]);
    }

    /** Writes interleaved 16-bit little-endian PCM samples. */
    public void writeSamples(short[] samples, int offset, int length, Cancel cancel) throws IOException {
        if (closed) {
            throw new IOException("WAV 写入器已关闭");
        }
        if (length <= 0) {
            return;
        }
        long additional = (long) length * 2L;
        if (dataBytes + additional > MAX_PCM_BYTES) {
            throw new IOException("音频数据超过 WAV 4 GiB 上限");
        }
        int pos = offset;
        int end = offset + length;
        while (pos < end) {
            if (cancel != null) {
                cancel.check();
            }
            int chunkSamples = Math.min(end - pos, ioBuffer.length / 2);
            int bi = 0;
            for (int i = 0; i < chunkSamples; i++) {
                short s = samples[pos + i];
                ioBuffer[bi++] = (byte) (s & 0xFF);
                ioBuffer[bi++] = (byte) ((s >>> 8) & 0xFF);
            }
            raf.write(ioBuffer, 0, bi);
            dataBytes += bi;
            pos += chunkSamples;
        }
    }

    /** Writes already-interleaved 16-bit little-endian PCM bytes. */
    public void writePcmBytes(byte[] bytes, int offset, int length, Cancel cancel) throws IOException {
        if (closed) {
            throw new IOException("WAV 写入器已关闭");
        }
        if (length <= 0) {
            return;
        }
        if (cancel != null) {
            cancel.check();
        }
        if (dataBytes + length > MAX_PCM_BYTES) {
            throw new IOException("音频数据超过 WAV 4 GiB 上限");
        }
        raf.write(bytes, offset, length);
        dataBytes += length;
    }

    public long getDataBytes() {
        return dataBytes;
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            byte[] header = buildHeader(sampleRate, channels, dataBytes);
            raf.seek(0);
            raf.write(header);
        } finally {
            raf.close();
        }
    }

    public static byte[] buildHeader(int sampleRate, int channels, long dataBytes) {
        byte[] h = new byte[HEADER_SIZE];
        long riffSize = 36L + dataBytes;
        long byteRate = (long) sampleRate * channels * 2L;
        int blockAlign = channels * 2;

        // "RIFF"
        h[0] = 'R'; h[1] = 'I'; h[2] = 'F'; h[3] = 'F';
        putLe32(h, 4, riffSize);
        // "WAVEfmt "
        h[8] = 'W'; h[9] = 'A'; h[10] = 'V'; h[11] = 'E';
        h[12] = 'f'; h[13] = 'm'; h[14] = 't'; h[15] = ' ';
        putLe32(h, 16, 16); // PCM fmt chunk size
        putLe16(h, 20, 1);  // AudioFormat = 1 (PCM)
        putLe16(h, 22, channels);
        putLe32(h, 24, sampleRate);
        putLe32(h, 28, byteRate);
        putLe16(h, 32, blockAlign);
        putLe16(h, 34, 16); // BitsPerSample
        // "data"
        h[36] = 'd'; h[37] = 'a'; h[38] = 't'; h[39] = 'a';
        putLe32(h, 40, dataBytes);
        return h;
    }

    private static void putLe16(byte[] dst, int offset, int value) {
        dst[offset] = (byte) (value & 0xFF);
        dst[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    private static void putLe32(byte[] dst, int offset, long value) {
        dst[offset] = (byte) (value & 0xFF);
        dst[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        dst[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        dst[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }
}
