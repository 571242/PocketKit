package cn.xianhua.pocketkit.packs;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Pure JVM unit tests for PackStore atomic staging, verification, storage accounting, and clean uninstall. */
public final class PackStoreTest {
    private Path tempRoot;
    private PackStore store;

    @Before
    public void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("pocketkit-packstore-test-");
        store = new PackStore(tempRoot.resolve(PackStore.DIR_NAME));
    }

    @After
    public void tearDown() throws Exception {
        if (tempRoot != null && Files.exists(tempRoot)) {
            List<Path> entries = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(tempRoot)) {
                walk.sorted(Comparator.reverseOrder()).forEach(entries::add);
            }
            for (Path p : entries) Files.deleteIfExists(p);
        }
    }

    @Test
    public void atomicInstallPersistsVersionedFileAndIndexWithExactAccounting() throws Exception {
        byte[] payload = "pocketkit-pack-010-v1-payload-bytes".getBytes(StandardCharsets.UTF_8);
        PackCatalog.PackSpec spec = specFor("pack-010", "010", "图片转链接", "1.0.0", payload);

        List<Long> progressMarks = new ArrayList<>();
        PackStore.InstalledPack installed = store.install(
                spec,
                () -> new ByteArrayInputStream(payload),
                (read, total) -> progressMarks.add(read));

        assertEquals("pack-010", installed.packId);
        assertEquals("010", installed.toolId);
        assertEquals("1.0.0", installed.version);
        assertEquals(payload.length, installed.bytes);
        assertEquals(sha256(payload), installed.sha256);
        assertFalse(progressMarks.isEmpty());
        assertEquals(Long.valueOf(payload.length), progressMarks.get(progressMarks.size() - 1));

        Path expectedFile = store.versionDir("pack-010", "1.0.0").resolve(spec.assetFileName());
        assertTrue("Versioned pack payload must exist", Files.isRegularFile(expectedFile));
        assertTrue("installed-packs.json must exist", Files.isRegularFile(store.indexPath()));
        assertEquals(payload.length, store.packDiskBytes("pack-010"));
        assertEquals(payload.length, store.totalDiskBytes());
        assertTrue(store.isToolInstalled("010"));
        assertEquals(1, store.listInstalled().size());
        assertNoTempFiles(store.rootDir());
    }

    @Test
    public void failedHashOrLengthVerificationCleansUpTempFilesAndLeavesIndexClean() throws Exception {
        byte[] valid = "expected-bytes-12345".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "tampered-bytes-12345".getBytes(StandardCharsets.UTF_8);
        byte[] truncated = "short".getBytes(StandardCharsets.UTF_8);
        byte[] oversized = "expected-bytes-12345-extra-overflow".getBytes(StandardCharsets.UTF_8);

        PackCatalog.PackSpec spec = specFor("pack-022", "022", "以图搜图", "1.0.0", valid);

        try {
            store.install(spec, () -> new ByteArrayInputStream(tampered), null);
            fail("Expected SHA-256 verification failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("SHA-256"));
        }
        assertNoTempFiles(store.rootDir());
        assertNull(store.getInstalled("pack-022"));
        assertEquals(0L, store.totalDiskBytes());

        try {
            store.install(spec, () -> new ByteArrayInputStream(truncated), null);
            fail("Expected byte-length mismatch failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("字节数"));
        }
        assertNoTempFiles(store.rootDir());

        try {
            store.install(spec, () -> new ByteArrayInputStream(oversized), null);
            fail("Expected oversize stream failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("上限"));
        }
        assertNoTempFiles(store.rootDir());
        assertTrue(store.listInstalled().isEmpty());
    }

    @Test
    public void rejectsPathTraversalInPackIdOrVersion() throws Exception {
        byte[] payload = "safe".getBytes(StandardCharsets.UTF_8);
        PackCatalog.PackSpec badId = new PackCatalog.PackSpec(
                "../escape", "010", "Bad", "图片处理", "desc", "1.0.0", payload.length, sha256(payload), "", "");
        try {
            store.install(badId, () -> new ByteArrayInputStream(payload), null);
            fail("Expected invalid packId rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("标识"));
        }

        PackCatalog.PackSpec badVer = new PackCatalog.PackSpec(
                "pack-010", "010", "Bad", "图片处理", "desc", "..", payload.length, sha256(payload), "", "");
        try {
            store.install(badVer, () -> new ByteArrayInputStream(payload), null);
            fail("Expected invalid version rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("版本"));
        }
    }

    @Test
    public void upgradeReplacesOldVersionAndUninstallReclaims100PercentOfBytes() throws Exception {
        byte[] v1 = new byte[4096];
        for (int i = 0; i < v1.length; i++) v1[i] = (byte) (i & 0xFF);
        byte[] v2 = new byte[6144];
        for (int i = 0; i < v2.length; i++) v2[i] = (byte) ((i * 7) & 0xFF);
        byte[] other = new byte[2048];
        for (int i = 0; i < other.length; i++) other[i] = (byte) ((i * 3) & 0xFF);

        PackCatalog.PackSpec specV1 = specFor("pack-095", "095", "每日60s看世界", "1.0.0", v1);
        PackCatalog.PackSpec specV2 = specFor("pack-095", "095", "每日60s看世界", "1.1.0", v2);
        PackCatalog.PackSpec specOther = specFor("pack-097", "097", "快递查询", "1.0.0", other);

        store.install(specV1, () -> new ByteArrayInputStream(v1), null);
        store.install(specOther, () -> new ByteArrayInputStream(other), null);
        assertEquals(v1.length + other.length, store.totalDiskBytes());

        // Upgrade pack-095 to 1.1.0: old 1.0.0 directory must be cleaned up.
        store.install(specV2, () -> new ByteArrayInputStream(v2), null);
        assertFalse("Old version directory should be removed on upgrade",
                Files.exists(store.versionDir("pack-095", "1.0.0")));
        assertEquals("1.1.0", store.getInstalled("pack-095").version);
        assertEquals(v2.length, store.packDiskBytes("pack-095"));
        assertEquals(v2.length + other.length, store.totalDiskBytes());

        // Uninstall pack-095: 100% of its bytes reclaimed, sibling pack untouched.
        assertTrue(store.uninstall("pack-095"));
        assertFalse(Files.exists(store.packDir("pack-095")));
        assertNull(store.getInstalled("pack-095"));
        assertFalse(store.isToolInstalled("095"));
        assertEquals(0L, store.packDiskBytes("pack-095"));
        assertNotNull(store.getInstalled("pack-097"));
        assertEquals(other.length, store.totalDiskBytes());

        // Uninstall remaining pack: total disk bytes reaches 0.
        assertTrue(store.uninstall("pack-097"));
        assertEquals(0L, store.totalDiskBytes());
        assertTrue(store.listInstalled().isEmpty());
        assertNoTempFiles(store.rootDir());
    }

    private static PackCatalog.PackSpec specFor(String packId, String toolId, String name, String version, byte[] data)
            throws Exception {
        return new PackCatalog.PackSpec(
                packId, toolId, name, "日常效率", "测试扩展包", version, data.length, sha256(data), "", "");
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static void assertNoTempFiles(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            long tmpCount = walk.filter(p -> p.getFileName().toString().endsWith(".tmp")).count();
            assertEquals("Expected zero leftover .tmp files", 0L, tmpCount);
        }
    }
}
