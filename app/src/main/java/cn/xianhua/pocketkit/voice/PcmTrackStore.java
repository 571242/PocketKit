package cn.xianhua.pocketkit.voice;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.UUID;

/**
 * Disk-backed chunked stereo/mono 16-bit PCM store supporting arbitrary audio durations
 * with bounded Java heap usage. Tracks waveform peaks and global peak amplitude during writes.
 */
public final class PcmTrackStore implements PcmFrameSource, Closeable {
    public static final int CHUNK_FRAMES = 4096;
    public static final long DEFAULT_MIN_FREE_BYTES = 32L * 1024L * 1024L;

    private final File file;
    private final int sampleRate;
    private final int channels;
    private final long minFreeBytes;
    private final WaveformPeaks waveformPeaks;
    private final RandomAccessFile raf;
    private final byte[] ioBuffer;
    private long frameCount;
    private long bytesWrittenSinceSpaceCheck;
    private volatile boolean closed;

    private PcmTrackStore(File file, int sampleRate, int channels, long minFreeBytes) throws IOException {
        if (sampleRate < 8000 || sampleRate > 48000) {
            throw new IllegalArgumentException("仅支持 8–48 kHz 音频，当前为 " + sampleRate + " Hz");
        }
        if (channels != 1 && channels != 2) {
            throw new IllegalArgumentException("仅支持单声道或立体声 PCM，当前声道数：" + channels);
        }
        this.file = file;
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.minFreeBytes = Math.max(0L, minFreeBytes);
        this.waveformPeaks = new WaveformPeaks(sampleRate);
        this.ioBuffer = new byte[CHUNK_FRAMES * channels * 2];
        this.raf = new RandomAccessFile(file, "rw");
    }

    public static PcmTrackStore create(File cacheDir, int sampleRate, int channels) throws IOException {
        return create(cacheDir, sampleRate, channels, DEFAULT_MIN_FREE_BYTES);
    }

    public static PcmTrackStore create(File cacheDir, int sampleRate, int channels, long minFreeBytes) throws IOException {
        if (cacheDir == null) throw new IllegalArgumentException("缺少缓存目录");
        File pcmDir = new File(cacheDir, "voice-pcm");
        if (!pcmDir.isDirectory() && !pcmDir.mkdirs()) {
            throw new IOException("无法创建音频缓存目录");
        }
        VoiceStorage.ensureFreeSpace(pcmDir, minFreeBytes);
        File temp = new File(pcmDir, "track-" + UUID.randomUUID() + ".pcm");
        try {
            return new PcmTrackStore(temp, sampleRate, channels, minFreeBytes);
        } catch (IOException | RuntimeException e) {
            temp.delete();
            throw e;
        }
    }

    public synchronized void appendInterleavedFloats(float[] interleaved, int frameCountToWrite) throws IOException {
        ensureOpen();
        if (frameCountToWrite <= 0) return;
        int offsetFrames = 0;
        while (offsetFrames < frameCountToWrite) {
            int batch = Math.min(CHUNK_FRAMES, frameCountToWrite - offsetFrames);
            int byteCount = batch * channels * 2;
            checkStorageBeforeWrite(byteCount);
            int sampleBase = offsetFrames * channels;
            int outIdx = 0;
            for (int i = 0; i < batch * channels; i++) {
                float v = interleaved[sampleBase + i];
                if (!Float.isFinite(v)) v = 0f;
                v = Math.max(-1f, Math.min(1f, v));
                int s = Math.round(v * (v < 0f ? 32768f : 32767f));
                if (s < -32768) s = -32768;
                else if (s > 32767) s = 32767;
                ioBuffer[outIdx++] = (byte) (s & 0xff);
                ioBuffer[outIdx++] = (byte) ((s >>> 8) & 0xff);
            }
            raf.seek(frameCount * channels * 2L);
            raf.write(ioBuffer, 0, byteCount);
            frameCount += batch;
            if (offsetFrames == 0 && batch == frameCountToWrite) {
                waveformPeaks.appendInterleaved(interleaved, batch, channels);
            } else {
                float[] slice = new float[batch * channels];
                System.arraycopy(interleaved, sampleBase, slice, 0, slice.length);
                waveformPeaks.appendInterleaved(slice, batch, channels);
            }
            offsetFrames += batch;
        }
    }

    public synchronized void appendInterleavedShorts(short[] interleaved, int frameCountToWrite) throws IOException {
        ensureOpen();
        if (frameCountToWrite <= 0) return;
        int offsetFrames = 0;
        while (offsetFrames < frameCountToWrite) {
            int batch = Math.min(CHUNK_FRAMES, frameCountToWrite - offsetFrames);
            int byteCount = batch * channels * 2;
            checkStorageBeforeWrite(byteCount);
            int sampleBase = offsetFrames * channels;
            int outIdx = 0;
            for (int i = 0; i < batch * channels; i++) {
                short s = interleaved[sampleBase + i];
                ioBuffer[outIdx++] = (byte) (s & 0xff);
                ioBuffer[outIdx++] = (byte) ((s >>> 8) & 0xff);
            }
            raf.seek(frameCount * channels * 2L);
            raf.write(ioBuffer, 0, byteCount);
            frameCount += batch;
            if (offsetFrames == 0 && batch == frameCountToWrite) {
                waveformPeaks.appendInterleavedShorts(interleaved, batch, channels);
            } else {
                short[] slice = new short[batch * channels];
                System.arraycopy(interleaved, sampleBase, slice, 0, slice.length);
                waveformPeaks.appendInterleavedShorts(slice, batch, channels);
            }
            offsetFrames += batch;
        }
    }

    @Override
    public synchronized int readFrames(long startFrame, float[] interleavedOut, int framesToRead) throws IOException {
        ensureOpen();
        if (framesToRead <= 0 || startFrame < 0 || startFrame >= frameCount) return 0;
        int totalToRead = (int) Math.min(framesToRead, frameCount - startFrame);
        int readSoFar = 0;
        raf.seek(startFrame * channels * 2L);
        while (readSoFar < totalToRead) {
            int batch = Math.min(CHUNK_FRAMES, totalToRead - readSoFar);
            int bytesNeeded = batch * channels * 2;
            int bytesRead = readFullyOrEof(ioBuffer, bytesNeeded);
            int framesGot = bytesRead / (channels * 2);
            if (framesGot <= 0) break;
            int outBase = readSoFar * channels;
            int inIdx = 0;
            for (int i = 0; i < framesGot * channels; i++) {
                int lo = ioBuffer[inIdx++] & 0xff;
                int hi = ioBuffer[inIdx++];
                short sample = (short) ((hi << 8) | lo);
                interleavedOut[outBase + i] = sample / 32768f;
            }
            readSoFar += framesGot;
            if (framesGot < batch) break;
        }
        return readSoFar;
    }

    /**
     * Reads up to {@code framesToRead} interleaved 16-bit PCM frames into {@code shortOut}.
     */
    public synchronized int readFramesShort(long startFrame, short[] shortOut, int framesToRead) throws IOException {
        ensureOpen();
        if (framesToRead <= 0 || startFrame < 0 || startFrame >= frameCount) return 0;
        int totalToRead = (int) Math.min(framesToRead, frameCount - startFrame);
        int readSoFar = 0;
        raf.seek(startFrame * channels * 2L);
        while (readSoFar < totalToRead) {
            int batch = Math.min(CHUNK_FRAMES, totalToRead - readSoFar);
            int bytesNeeded = batch * channels * 2;
            int bytesRead = readFullyOrEof(ioBuffer, bytesNeeded);
            int framesGot = bytesRead / (channels * 2);
            if (framesGot <= 0) break;
            int outBase = readSoFar * channels;
            int inIdx = 0;
            for (int i = 0; i < framesGot * channels; i++) {
                int lo = ioBuffer[inIdx++] & 0xff;
                int hi = ioBuffer[inIdx++];
                shortOut[outBase + i] = (short) ((hi << 8) | lo);
            }
            readSoFar += framesGot;
            if (framesGot < batch) break;
        }
        return readSoFar;
    }

    private int readFullyOrEof(byte[] buf, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int n = raf.read(buf, offset, length - offset);
            if (n < 0) break;
            offset += n;
        }
        return offset;
    }

    private void checkStorageBeforeWrite(int byteCount) throws IOException {
        bytesWrittenSinceSpaceCheck += byteCount;
        // Re-check disk space every ~1 MB written so long recordings/imports never fill storage.
        if (bytesWrittenSinceSpaceCheck >= 1024L * 1024L) {
            bytesWrittenSinceSpaceCheck = 0;
            VoiceStorage.ensureFreeSpace(file.getParentFile(), minFreeBytes);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) throw new IOException("PCM 音频存储已关闭");
    }

    @Override public int sampleRate() { return sampleRate; }
    @Override public int channels() { return channels; }
    @Override public synchronized long totalFrames() { return frameCount; }
    public WaveformPeaks waveformPeaks() { return waveformPeaks; }
    public float globalPeak() { return waveformPeaks.globalPeak(); }
    public File backingFile() { return file; }
    public boolean isClosed() { return closed; }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { raf.close(); } catch (IOException ignored) {}
        file.delete();
    }
}
