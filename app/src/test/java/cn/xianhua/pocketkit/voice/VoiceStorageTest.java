package cn.xianhua.pocketkit.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

/** Pure-Java JUnit 4 tests for {@link VoiceStorage#purgeLegacyModels(File)}. */
public final class VoiceStorageTest {

    @Test
    public void purgeLegacyModelsReclaimsBytesAndPreservesUserRecordings() throws Exception {
        Path privateDir = Files.createTempDirectory("pocketkit-voice-test");
        try {
            Path leftover = privateDir.resolve("voice-ai");
            Path nested = leftover.resolve("checkpoints");
            Files.createDirectories(nested);
            Files.write(leftover.resolve("tone_color.onnx"), new byte[4096]);
            Files.write(nested.resolve("meta.bin"), new byte[512]);

            Path keep = privateDir.resolve("PocketKit-voice.wav");
            Files.write(keep, new byte[32]);

            assertEquals(4608L, VoiceStorage.purgeLegacyModels(privateDir.toFile()));
            assertFalse("leftover AI models directory should be deleted", Files.exists(leftover));
            assertTrue("user recording must remain untouched", Files.exists(keep));

            // Idempotent when already purged.
            assertEquals(0L, VoiceStorage.purgeLegacyModels(privateDir.toFile()));
            // Tolerates missing base directory.
            assertEquals(0L, VoiceStorage.purgeLegacyModels(privateDir.resolve("missing").toFile()));

            // Symlinks inside voice-ai must be skipped without touching targets.
            Path link = leftover.resolve("recording-link");
            try {
                Files.createDirectories(leftover);
                Files.createSymbolicLink(link, keep.toAbsolutePath());
                assertEquals(0L, VoiceStorage.purgeLegacyModels(privateDir.toFile()));
                assertTrue("linked recording must remain untouched", Files.exists(keep));
            } catch (IOException | UnsupportedOperationException ignored) {
                // Platform symlink privilege unavailable; skip symlink fixture.
            } finally {
                Files.deleteIfExists(link);
                Files.deleteIfExists(leftover);
            }
        } finally {
            File[] remain = privateDir.toFile().listFiles();
            if (remain != null) {
                for (File file : remain) {
                    file.delete();
                }
            }
            privateDir.toFile().delete();
        }
    }
}
