package cn.xianhua.pocketkit.media;

import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * JVM unit tests for {@link SampleBuffer} initial sizing, dynamic growth past 1 MB,
 * fallback doubling on {@link IllegalArgumentException}, and 16 MB upper-cap enforcement.
 */
public class SampleBufferTest {

    @Test
    public void initialCapacityUsesKeyMaxInputSizeWhenAboveFloor() {
        int declared = 2 * 1024 * 1024;
        assertEquals(declared,
                SampleBuffer.computeInitialCapacity(declared, SampleBuffer.VIDEO_MIN_CAPACITY));
        assertEquals(768 * 1024,
                SampleBuffer.computeInitialCapacity(768 * 1024, SampleBuffer.AUDIO_MIN_CAPACITY));
    }

    @Test
    public void initialCapacityFallsBackToFloorWhenMissingZeroOrNegative() {
        assertEquals(SampleBuffer.VIDEO_MIN_CAPACITY,
                SampleBuffer.computeInitialCapacity(-1, SampleBuffer.VIDEO_MIN_CAPACITY));
        assertEquals(SampleBuffer.VIDEO_MIN_CAPACITY,
                SampleBuffer.computeInitialCapacity(0, SampleBuffer.VIDEO_MIN_CAPACITY));
        assertEquals(SampleBuffer.AUDIO_MIN_CAPACITY,
                SampleBuffer.computeInitialCapacity(-4096, SampleBuffer.AUDIO_MIN_CAPACITY));
        assertEquals(SampleBuffer.VIDEO_MIN_CAPACITY,
                SampleBuffer.computeInitialCapacity(64 * 1024, SampleBuffer.VIDEO_MIN_CAPACITY));
    }

    @Test
    public void initialCapacityClampsOversizedMetadataToCap() {
        int huge = 64 * 1024 * 1024;
        assertEquals(SampleBuffer.MAX_CAPACITY,
                SampleBuffer.computeInitialCapacity(huge, SampleBuffer.VIDEO_MIN_CAPACITY));
        assertEquals(SampleBuffer.MAX_CAPACITY,
                SampleBuffer.computeInitialCapacity(Integer.MAX_VALUE, SampleBuffer.AUDIO_MIN_CAPACITY));
    }

    @Test
    public void growsDynamicallyPastOneMegabyteUsingPeekSampleSize() throws Exception {
        SampleBuffer sampleBuffer = new SampleBuffer(SampleBuffer.VIDEO_MIN_CAPACITY);
        assertEquals(SampleBuffer.VIDEO_MIN_CAPACITY, sampleBuffer.capacity());

        final int keyframeBytes = 2 * 1024 * 1024 + 12345;
        int read = sampleBuffer.readSample(new SampleBuffer.SampleReader() {
            @Override
            public long peekSampleSize() {
                return keyframeBytes;
            }

            @Override
            public int readSample(ByteBuffer dst) {
                assertTrue("buffer must be pre-grown to fit peeked size",
                        dst.capacity() >= keyframeBytes);
                dst.put((byte) 0x5A);
                return keyframeBytes;
            }
        });

        assertEquals(keyframeBytes, read);
        assertTrue(sampleBuffer.capacity() >= keyframeBytes);
        assertTrue(sampleBuffer.capacity() <= SampleBuffer.MAX_CAPACITY);
        assertEquals((byte) 0x5A, sampleBuffer.buffer().get(0));
    }

    @Test
    public void growsDynamicallyPastOneMegabyteByDoublingOnIllegalArgumentException() throws Exception {
        SampleBuffer sampleBuffer = new SampleBuffer(SampleBuffer.VIDEO_MIN_CAPACITY);
        final int keyframeBytes = 3 * 1024 * 1024;
        final AtomicInteger attempts = new AtomicInteger(0);

        int read = sampleBuffer.readSample(new SampleBuffer.SampleReader() {
            @Override
            public long peekSampleSize() {
                return -1L; // Simulates API < 28 or unknown sample size
            }

            @Override
            public int readSample(ByteBuffer dst) {
                attempts.incrementAndGet();
                if (dst.capacity() < keyframeBytes) {
                    throw new IllegalArgumentException("Buffer too small: " + dst.capacity());
                }
                return keyframeBytes;
            }
        });

        assertEquals(keyframeBytes, read);
        assertEquals(4 * 1024 * 1024, sampleBuffer.capacity());
        assertEquals(3, attempts.get()); // 1 MB -> 2 MB -> 4 MB
    }

    @Test
    public void rejectsSampleExceedingCapFromPeekSampleSize() {
        SampleBuffer sampleBuffer = new SampleBuffer(SampleBuffer.VIDEO_MIN_CAPACITY);
        try {
            sampleBuffer.readSample(new SampleBuffer.SampleReader() {
                @Override
                public long peekSampleSize() {
                    return SampleBuffer.MAX_CAPACITY + 1L;
                }

                @Override
                public int readSample(ByteBuffer dst) {
                    fail("readSample should not be invoked when peeked size exceeds cap");
                    return -1;
                }
            });
            fail("Expected IOException when peeked sample size exceeds 16 MB cap");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("16 MB"));
        }
    }

    @Test
    public void rejectsSampleExceedingCapAfterDoublingFallback() {
        SampleBuffer sampleBuffer = new SampleBuffer(4 * 1024 * 1024, SampleBuffer.MAX_CAPACITY);
        try {
            sampleBuffer.readSample(new SampleBuffer.SampleReader() {
                @Override
                public long peekSampleSize() {
                    return -1L;
                }

                @Override
                public int readSample(ByteBuffer dst) {
                    throw new IllegalArgumentException("Sample larger than 16 MB");
                }
            });
            fail("Expected IOException when sample still exceeds 16 MB cap");
        } catch (IOException expected) {
            assertEquals(SampleBuffer.MAX_CAPACITY, sampleBuffer.capacity());
            assertTrue(expected.getMessage().contains("16 MB"));
        }
    }

    @Test
    public void returnsNegativeOneOnEofWithoutGrowing() throws Exception {
        SampleBuffer sampleBuffer = new SampleBuffer(SampleBuffer.AUDIO_MIN_CAPACITY);
        int read = sampleBuffer.readSample(new SampleBuffer.SampleReader() {
            @Override
            public long peekSampleSize() {
                return -1L;
            }

            @Override
            public int readSample(ByteBuffer dst) {
                return -1;
            }
        });
        assertEquals(-1, read);
        assertEquals(SampleBuffer.AUDIO_MIN_CAPACITY, sampleBuffer.capacity());
    }
}
