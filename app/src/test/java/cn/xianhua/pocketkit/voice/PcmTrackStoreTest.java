package cn.xianhua.pocketkit.voice;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class PcmTrackStoreTest {
    private File tempDir;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("pcm-store-test").toFile();
    }

    @After
    public void tearDown() {
        deleteRecursively(tempDir);
    }

    @Test
    public void stereoChunkedRoundTripPreservesLeftAndRightChannels() throws IOException {
        int rate = 48000;
        int totalFrames = PcmTrackStore.CHUNK_FRAMES * 3 + 777;
        try (PcmTrackStore store = PcmTrackStore.create(tempDir, rate, 2, 0L)) {
            float[] chunk = new float[1024 * 2];
            int written = 0;
            while (written < totalFrames) {
                int batch = Math.min(1024, totalFrames - written);
                for (int i = 0; i < batch; i++) {
                    int f = written + i;
                    chunk[i * 2] = (float) (0.5 * Math.sin(2.0 * Math.PI * 440.0 * f / rate));
                    chunk[i * 2 + 1] = (float) (-0.25 * Math.cos(2.0 * Math.PI * 880.0 * f / rate));
                }
                store.appendInterleavedFloats(chunk, batch);
                written += batch;
            }

            assertEquals(totalFrames, store.totalFrames());
            assertEquals(2, store.channels());
            assertEquals(rate, store.sampleRate());
            assertTrue(store.globalPeak() > 0.45f && store.globalPeak() <= 0.51f);

            // Random-access read from middle of track
            long seekPos = PcmTrackStore.CHUNK_FRAMES + 123;
            float[] readBack = new float[512 * 2];
            int got = store.readFrames(seekPos, readBack, 512);
            assertEquals(512, got);
            for (int i = 0; i < 512; i++) {
                long f = seekPos + i;
                float expectedL = (float) (0.5 * Math.sin(2.0 * Math.PI * 440.0 * f / rate));
                float expectedR = (float) (-0.25 * Math.cos(2.0 * Math.PI * 880.0 * f / rate));
                assertEquals(expectedL, readBack[i * 2], 1e-3f);
                assertEquals(expectedR, readBack[i * 2 + 1], 1e-3f);
            }

            // Waveform peak index is bounded and non-empty
            float[] bars = store.waveformPeaks().sampleForWidth(64);
            assertEquals(64, bars.length);
            assertTrue(bars[0] > 0.1f);
        }
    }

    @Test
    public void closeDeletesBackingTempFile() throws IOException {
        PcmTrackStore store = PcmTrackStore.create(tempDir, 24000, 1, 0L);
        File backing = store.backingFile();
        assertTrue(backing.exists());
        store.appendInterleavedShorts(new short[]{ 1000, -1000, 2000, -2000 }, 4);
        assertEquals(4, store.totalFrames());
        store.close();
        assertTrue(store.isClosed());
        assertFalse(backing.exists());
    }

    @Test
    public void waveformPeaksStaysBoundedAcrossManyBins() {
        WaveformPeaks peaks = new WaveformPeaks(48000);
        float[] block = new float[4096];
        for (int i = 0; i < block.length; i++) block[i] = 0.6f;
        // Simulate ~15 minutes of audio frames (43.2M frames) via repeated blocks
        for (int b = 0; b < 300; b++) {
            peaks.appendInterleaved(block, block.length, 1);
        }
        assertTrue(peaks.binCount() <= WaveformPeaks.MAX_BINS + 1);
        float[] sampled = peaks.sampleForWidth(128);
        assertEquals(128, sampled.length);
        assertEquals(0.6f, sampled[64], 1e-3f);
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursively(c);
        f.delete();
    }
}
