package cn.xianhua.pocketkit.media;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Dynamic {@link ByteBuffer} wrapper for {@link MediaExtractor#readSampleData(ByteBuffer, int)}.
 *
 * <p>Sizes initial capacity from {@link MediaFormat#KEY_MAX_INPUT_SIZE} with safe floors
 * ({@link #VIDEO_MIN_CAPACITY} for video, {@link #AUDIO_MIN_CAPACITY} for audio) and a hard
 * {@link #MAX_CAPACITY} cap to prevent {@link OutOfMemoryError} on malformed container metadata.
 * Grows on demand when reading oversized samples (such as 4K keyframes larger than 1 MB), either
 * preemptively via {@link MediaExtractor#getSampleSize()} on API 28+ or by doubling capacity on
 * {@link IllegalArgumentException}.
 */
public final class SampleBuffer {

    public static final int VIDEO_MIN_CAPACITY = 1024 * 1024;
    public static final int AUDIO_MIN_CAPACITY = 512 * 1024;
    public static final int MAX_CAPACITY = 16 * 1024 * 1024;

    /** Abstraction over {@link MediaExtractor} sample reads for pure-JVM unit testing. */
    public interface SampleReader {
        /** Returns the current sample size in bytes if known (API 28+), or {@code -1} if unknown. */
        long peekSampleSize();

        /** Reads the current sample into {@code dst} at offset 0, returning bytes read or {@code -1} on EOF. */
        int readSample(ByteBuffer dst);
    }

    private ByteBuffer buffer;
    private final int maxCapacity;

    public SampleBuffer(int initialCapacity) {
        this(initialCapacity, MAX_CAPACITY);
    }

    SampleBuffer(int initialCapacity, int maxCapacity) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be positive");
        }
        this.maxCapacity = maxCapacity;
        int clamped = Math.max(1, Math.min(maxCapacity, initialCapacity));
        this.buffer = ByteBuffer.allocate(clamped);
    }

    /** Creates a buffer sized for video (or mixed video+audio) remuxing with a 1 MB floor. */
    public static SampleBuffer forVideo(MediaFormat... formats) {
        return new SampleBuffer(initialCapacityForFormats(VIDEO_MIN_CAPACITY, formats));
    }

    /** Creates a buffer sized for audio remuxing with a 512 KB floor. */
    public static SampleBuffer forAudio(MediaFormat... formats) {
        return new SampleBuffer(initialCapacityForFormats(AUDIO_MIN_CAPACITY, formats));
    }

    /**
     * Computes a safe initial buffer capacity from a declared {@code KEY_MAX_INPUT_SIZE} value,
     * clamped between {@code minCapacity} and {@link #MAX_CAPACITY}.
     */
    public static int computeInitialCapacity(int declaredMaxInputSize, int minCapacity) {
        int floor = Math.max(1, Math.min(MAX_CAPACITY, minCapacity));
        if (declaredMaxInputSize <= 0) {
            return floor;
        }
        return Math.min(MAX_CAPACITY, Math.max(floor, declaredMaxInputSize));
    }

    /** Reads {@link MediaFormat#KEY_MAX_INPUT_SIZE} from {@code format} if present and valid. */
    public static int initialCapacityForFormat(MediaFormat format, int minCapacity) {
        int declared = -1;
        if (format != null) {
            try {
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    declared = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
                }
            } catch (RuntimeException ignored) {
                declared = -1;
            }
        }
        return computeInitialCapacity(declared, minCapacity);
    }

    /** Computes the maximum safe initial capacity across all provided {@link MediaFormat}s. */
    public static int initialCapacityForFormats(int minCapacity, MediaFormat... formats) {
        int cap = computeInitialCapacity(-1, minCapacity);
        if (formats != null) {
            for (MediaFormat format : formats) {
                if (format != null) {
                    cap = Math.max(cap, initialCapacityForFormat(format, minCapacity));
                }
            }
        }
        return cap;
    }

    /** Returns the current backing {@link ByteBuffer}; always call after {@link #readSample}. */
    public ByteBuffer buffer() {
        return buffer;
    }

    /** Returns the current buffer capacity in bytes. */
    public int capacity() {
        return buffer.capacity();
    }

    /** Ensures the buffer can hold at least {@code requiredBytes}, growing up to {@code maxCapacity}. */
    public void ensureCapacity(int requiredBytes) throws IOException {
        if (requiredBytes <= buffer.capacity()) {
            return;
        }
        if (requiredBytes > maxCapacity) {
            throw new IOException("单个媒体样本过大（" + requiredBytes + " 字节），超出 "
                    + (maxCapacity / (1024 * 1024)) + " MB 缓冲区上限");
        }
        long next = buffer.capacity();
        while (next < requiredBytes && next < maxCapacity) {
            next = Math.min((long) maxCapacity, next * 2L);
        }
        int target = (int) Math.min((long) maxCapacity, Math.max((long) requiredBytes, next));
        buffer = ByteBuffer.allocate(target);
    }

    /**
     * Reads the current sample from {@code extractor} into the internal buffer, growing on demand
     * up to {@link #MAX_CAPACITY}. Returns the number of bytes read or {@code -1} on EOF.
     */
    public int readSample(MediaExtractor extractor) throws IOException {
        return readSample(new SampleReader() {
            @Override
            public long peekSampleSize() {
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                        ? extractor.getSampleSize()
                        : -1L;
            }

            @Override
            public int readSample(ByteBuffer dst) {
                return extractor.readSampleData(dst, 0);
            }
        });
    }

    /** Pure-JVM testable sample reader loop with API 28+ size peek and doubling fallback. */
    public int readSample(SampleReader reader) throws IOException {
        long hintedSize = reader.peekSampleSize();
        if (hintedSize > maxCapacity) {
            throw new IOException("单个媒体样本过大（" + hintedSize + " 字节），超出 "
                    + (maxCapacity / (1024 * 1024)) + " MB 缓冲区上限");
        }
        if (hintedSize > buffer.capacity()) {
            ensureCapacity((int) hintedSize);
        }

        while (true) {
            buffer.clear();
            try {
                return reader.readSample(buffer);
            } catch (IllegalArgumentException tooSmall) {
                if (buffer.capacity() >= maxCapacity) {
                    throw new IOException("单个媒体样本过大，超出 "
                            + (maxCapacity / (1024 * 1024)) + " MB 缓冲区上限", tooSmall);
                }
                int grown = (int) Math.min((long) maxCapacity, (long) buffer.capacity() * 2L);
                ensureCapacity(grown);
            }
        }
    }
}
