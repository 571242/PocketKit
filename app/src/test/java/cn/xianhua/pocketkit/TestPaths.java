package cn.xianhua.pocketkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Shared path and UTF-8 reading helpers for pure-Java unit tests.
 * Resolves the repository root regardless of whether tests run from the repo root
 * or Gradle's :app module working directory.
 */
public final class TestPaths {
    private TestPaths() {}

    public static Path repoRoot() {
        Path cur = Paths.get("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && cur != null; i++) {
            if (Files.isDirectory(cur.resolve("app/src/main"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("Could not locate PocketKit repository root from " + Paths.get("").toAbsolutePath());
    }

    public static String readUtf8(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    public static String readRepoFile(String relativePath) throws IOException {
        return readUtf8(repoRoot().resolve(relativePath));
    }
}
