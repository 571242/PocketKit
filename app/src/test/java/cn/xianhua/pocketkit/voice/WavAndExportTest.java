package cn.xianhua.pocketkit.voice;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class WavAndExportTest {
    private File tempDir;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("wav-export-test").toFile();
    }

    @After
    public void tearDown() {
        deleteRecursively(tempDir);
    }

    @Test
    public void stereoWavHeaderAndStreamingFraming() throws Exception {
        try (PcmTrackStore store = PcmTrackStore.create(tempDir, 44100, 2, 0L)) {
            float[] frames = new float[1000 * 2];
            for (int i = 0; i < 1000; i++) {
                frames[i * 2] = 0.5f;
                frames[i * 2 + 1] = -0.5f;
            }
            store.appendInterleavedFloats(frames, 1000);

            AtomicInteger progressCalls = new AtomicInteger();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long written = WavFormat.writeStreaming(out, store, (done, tot) -> progressCalls.incrementAndGet(), () -> false);

            byte[] bytes = out.toByteArray();
            assertEquals(WavFormat.HEADER_BYTES + 1000L * 2 * 2, written);
            assertEquals(written, bytes.length);
            assertTrue(progressCalls.get() >= 1);

            assertEquals("RIFF", new String(bytes, 0, 4, StandardCharsets.US_ASCII));
            assertEquals("WAVEfmt ", new String(bytes, 8, 8, StandardCharsets.US_ASCII));
            assertEquals(2, (bytes[22] & 0xff) | ((bytes[23] & 0xff) << 8)); // stereo
            int sampleRate = (bytes[24] & 0xff) | ((bytes[25] & 0xff) << 8)
                    | ((bytes[26] & 0xff) << 16) | ((bytes[27] & 0xff) << 24);
            assertEquals(44100, sampleRate);
            assertEquals("data", new String(bytes, 36, 4, StandardCharsets.US_ASCII));
        }
    }

    @Test
    public void wavExportHonorsCancellation() throws Exception {
        try (PcmTrackStore store = PcmTrackStore.create(tempDir, 24000, 1, 0L)) {
            store.appendInterleavedFloats(new float[1024], 1024);
            assertThrows(VoiceProcessor.CancelledException.class, () ->
                    WavFormat.writeStreaming(new ByteArrayOutputStream(), store, null, () -> true));
        }
    }

    @Test
    public void aacConfigComputesBitratePtsAndFrameCounts() {
        WavFormat.AacConfig stereo = new WavFormat.AacConfig(48000, 2);
        assertEquals(192_000, stereo.bitrateBps);
        assertEquals(1_000_000L, stereo.ptsUs(48000));
        assertEquals(47L, stereo.estimatedAacFrames(48000));

        WavFormat.AacConfig mono = new WavFormat.AacConfig(24000, 1);
        assertEquals(128_000, mono.bitrateBps);
        assertEquals(500_000L, mono.ptsUs(12000));
    }

    @Test
    public void cleanupExportsRemovesExpiredVoiceFilesOnly() throws IOException {
        File exports = new File(tempDir, "manager-exports");
        assertTrue(exports.mkdirs());
        File expired1 = new File(exports, "voice-old-1.wav");
        File expired2 = new File(exports, "voice-old-2.m4a");
        File keep = new File(exports, "voice-keep.m4a");
        File nonVoice = new File(exports, "other.wav");
        Files.write(expired1.toPath(), new byte[10]);
        Files.write(expired2.toPath(), new byte[10]);
        Files.write(keep.toPath(), new byte[10]);
        Files.write(nonVoice.toPath(), new byte[10]);

        long oldTime = System.currentTimeMillis() - 7_200_000L;
        assertTrue(expired1.setLastModified(oldTime));
        assertTrue(expired2.setLastModified(oldTime));
        assertTrue(nonVoice.setLastModified(oldTime));

        int deleted = VoiceStorage.cleanupExports(exports, 60_000L, keep);
        assertEquals(2, deleted);
        assertFalse(expired1.exists());
        assertFalse(expired2.exists());
        assertTrue(keep.exists());
        assertTrue(nonVoice.exists());
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursively(c);
        f.delete();
    }
}
