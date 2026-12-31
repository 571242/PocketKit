package cn.xianhua.pocketkit.voice;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM tests for {@link StreamingAudioPlayer} non-blocking stop ordering and concurrent
 * start/stop lifecycle safety.
 */
public final class StreamingAudioPlayerTest {

    private static PcmFrameSource endlessSource(int sampleRate, int channels, long totalFrames) {
        return new PcmFrameSource() {
            @Override public int sampleRate() { return sampleRate; }
            @Override public int channels() { return channels; }
            @Override public long totalFrames() { return totalFrames; }
            @Override public int readFrames(long startFrame, float[] interleavedDest, int maxFrames) {
                int toRead = (int) Math.min(maxFrames, Math.max(0L, totalFrames - startFrame));
                for (int i = 0; i < toRead * channels; i++) {
                    interleavedDest[i] = 0.25f;
                }
                return toRead;
            }
        };
    }

    @Test
    public void stopDoesNotDeadlockAgainstRunLoopReleaseTrack() throws Exception {
        CountDownLatch playing = new CountDownLatch(1);
        CountDownLatch blockWrite = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger released = new AtomicInteger();

        StreamingAudioPlayer player = new StreamingAudioPlayer((sr, ch) -> {
            created.incrementAndGet();
            return new StreamingAudioPlayer.TrackSink() {
                @Override public void play() { playing.countDown(); }
                @Override public void pause() { blockWrite.countDown(); }
                @Override public void flush() {}
                @Override public int write(short[] audioData, int offsetInShorts, int sizeInShorts) {
                    try {
                        blockWrite.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                    return -1;
                }
                @Override public void stop() {}
                @Override public void release() { released.incrementAndGet(); }
            };
        });

        player.start(endlessSource(24000, 2, 240000), 0L, null);
        assertTrue("playback thread should start promptly", playing.await(2, TimeUnit.SECONDS));

        long t0 = System.nanoTime();
        player.stop();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertFalse("player should be inactive after stop", player.isActive());
        assertEquals("exactly one sink created", 1, created.get());
        assertEquals("sink released exactly once", 1, released.get());
        assertTrue("stop() should not deadlock for 250ms; took " + elapsedMs + "ms", elapsedMs < 150);
    }

    @Test
    public void concurrentStartAndStopDoesNotLeakSinks() throws Exception {
        List<AtomicInteger> perSinkReleases = Collections.synchronizedList(new ArrayList<>());
        StreamingAudioPlayer player = new StreamingAudioPlayer((sr, ch) -> {
            AtomicInteger rel = new AtomicInteger();
            perSinkReleases.add(rel);
            return new StreamingAudioPlayer.TrackSink() {
                @Override public void play() {}
                @Override public void pause() {}
                @Override public void flush() {}
                @Override public int write(short[] audioData, int offsetInShorts, int sizeInShorts) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                    return sizeInShorts;
                }
                @Override public void stop() {}
                @Override public void release() { rel.incrementAndGet(); }
            };
        });

        PcmFrameSource src = endlessSource(16000, 1, 160000);
        for (int i = 0; i < 12; i++) {
            player.start(src, 0L, null);
            if ((i & 1) == 0) {
                player.stop();
            }
        }
        player.stop();

        // Give any racing worker thread a brief window to finish its finally block.
        Thread.sleep(40);
        assertFalse(player.isActive());
        for (int i = 0; i < perSinkReleases.size(); i++) {
            assertEquals("sink #" + i + " must be released exactly once", 1, perSinkReleases.get(i).get());
        }
    }
}
