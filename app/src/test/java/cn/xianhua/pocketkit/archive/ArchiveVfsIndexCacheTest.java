package cn.xianhua.pocketkit.archive;

import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.manager.ArchiveVfs;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.model.FileHeader;
import org.junit.Test;

/**
 * Pure-JVM regression, invalidation, LRU memory-bound, concurrency, and before/after benchmark
 * harness for {@link ArchiveVfs}'s bounded LRU directory index cache.
 */
public final class ArchiveVfsIndexCacheTest {

    private static final int BENCH_DIRS = 20;
    private static final int BENCH_ENTRIES = 2000;

    private static int checks;
    private static final List<String> failures = new ArrayList<>();
    private static File workDir;

    @Test
    public void verifyBoundedLruDirectoryIndexCache() throws Exception {
        File work = Files.createTempDirectory("pocketkit-archive-vfs-cache-test").toFile();
        try {
            runChecks(work);
        } finally {
            deleteTree(work);
        }
    }

    public static void main(String[] args) throws Exception {
        File work = args.length > 0
                ? new File(args[0])
                : Files.createTempDirectory("pocketkit-archive-vfs-cache-test").toFile();
        runChecks(work);
    }

    private static void runChecks(File work) throws Exception {
        checks = 0;
        failures.clear();
        workDir = work;
        deleteTree(workDir);
        if (!workDir.mkdirs() && !workDir.isDirectory()) {
            throw new IOException("Cannot create test workDir: " + workDir);
        }

        try {
            testZipEquivalenceChildCountAndSingleScan();
            testZipMutationAndExternalInvalidation();
            testLruArchiveCapEviction();
            testTarGzMountProbeAndFiltering();
            testConcurrentMultiArchiveListings();
            runBeforeAfterBenchmarks();
        } finally {
            ArchiveVfs.setLibarchiveOpenerForTest(null);
            ArchiveVfs.clearPasswords();
        }

        if (!failures.isEmpty()) {
            throw new AssertionError("ArchiveVfsIndexCacheTest failed (" + failures.size() + " / " + checks + "): " + failures);
        }
        System.out.println("ArchiveVfsIndexCacheTest OK: " + checks + " checks");
    }

    // ==================== 1. Equivalence, childCount, fresh Node, single scan ====================

    private static void testZipEquivalenceChildCountAndSingleScan() throws Exception {
        ArchiveVfs.clearPasswords();
        ArchiveVfs.resetArchiveScanCountForTest();

        File zipFile = new File(workDir, "multi-level.zip");
        List<String> dirPrefixes = createMultiLevelZip(zipFile, BENCH_DIRS, BENCH_ENTRIES, true);

        ManagerStore.Node root = zipRootNode(zipFile, true);
        List<ManagerStore.Node> rootChildren = ArchiveVfs.listVirtualDirectory(root);
        check(ArchiveVfs.archiveScanCount() == 1,
                "Initial root listing should scan ZIP once, got " + ArchiveVfs.archiveScanCount());

        List<ManagerStore.Node> baselineRoot = baselineListZip(root);
        assertSameListing("root", baselineRoot, rootChildren, root);

        // Verify empty folder childCount == -1 and non-empty folder childCount > 0
        ManagerStore.Node emptyDir = findByName(rootChildren, "empty-dir");
        check(emptyDir != null && emptyDir.directory, "empty-dir should exist as directory");
        if (emptyDir != null) {
            check(emptyDir.childCount == -1,
                    "empty-dir childCount should be -1, got " + emptyDir.childCount);
            List<ManagerStore.Node> emptySub = ArchiveVfs.listVirtualDirectory(emptyDir);
            check(emptySub.isEmpty(), "empty-dir should have 0 children");
        }

        // Traverse every directory and compare against baseline uncached scan
        for (String prefix : dirPrefixes) {
            ManagerStore.Node dirNode = zipDirNode(zipFile, prefix, true);
            List<ManagerStore.Node> cached = ArchiveVfs.listVirtualDirectory(dirNode);
            List<ManagerStore.Node> expected = baselineListZip(dirNode);
            assertSameListing(prefix, expected, cached, dirNode);
        }
        check(ArchiveVfs.archiveScanCount() == 1,
                "Traversing all " + dirPrefixes.size() + " directories should still be 1 scan, got "
                        + ArchiveVfs.archiveScanCount());

        // Verify fresh Node instances & caller mutation isolation
        ManagerStore.Node callerA = zipRootNode(zipFile, true);
        ManagerStore.Node callerB = zipRootNode(zipFile, true);
        List<ManagerStore.Node> listA = ArchiveVfs.listVirtualDirectory(callerA);
        String originalName = listA.get(0).name;
        listA.get(0).name = "MUTATED_BY_CALLER";
        listA.get(0).parent = null;
        listA.clear();

        List<ManagerStore.Node> listB = ArchiveVfs.listVirtualDirectory(callerB);
        check(listB.size() == baselineRoot.size(), "Clearing caller list must not affect cached index");
        check(originalName.equals(listB.get(0).name), "Mutating caller Node.name must not affect cache");
        check(listB.get(0).parent == callerB, "Returned Node.parent must bind to callerB");
        check(ArchiveVfs.archiveScanCount() == 1, "Repeated root listings must stay at 1 scan");
    }

    // ==================== 2. Invalidation (in-place ZIP edits + external rewrite + passwords) ====================

    private static void testZipMutationAndExternalInvalidation() throws Exception {
        ArchiveVfs.clearPasswords();
        ArchiveVfs.resetArchiveScanCountForTest();

        File zipFile = new File(workDir, "mutable.zip");
        createSimpleZip(zipFile, new String[]{"dir1/alpha.txt", "dir1/beta.txt", "root.txt"});

        ManagerStore.Node root = zipRootNode(zipFile, true);
        ManagerStore.Node dir1 = zipDirNode(zipFile, "dir1/", true);

        List<ManagerStore.Node> initialDir1 = ArchiveVfs.listVirtualDirectory(dir1);
        check(initialDir1.size() == 2, "Initial dir1 should have 2 entries, got " + initialDir1.size());
        check(ArchiveVfs.archiveScanCount() == 1, "Initial scan count should be 1");

        // 2a. createInZip (file + folder)
        ArchiveVfs.createInZip(dir1, "gamma.txt", false);
        ArchiveVfs.createInZip(dir1, "sub-new", true);
        List<ManagerStore.Node> afterCreate = ArchiveVfs.listVirtualDirectory(dir1);
        check(findByName(afterCreate, "gamma.txt") != null, "createInZip file must appear after invalidation");
        check(findByName(afterCreate, "sub-new") != null && findByName(afterCreate, "sub-new").directory,
                "createInZip folder must appear after invalidation");
        check(ArchiveVfs.archiveScanCount() == 2, "createInZip should trigger rescan on next list");

        // 2b. renameInZip
        ManagerStore.Node gammaNode = findByName(afterCreate, "gamma.txt");
        ArchiveVfs.renameInZip(gammaNode, "gamma-renamed.txt");
        List<ManagerStore.Node> afterRename = ArchiveVfs.listVirtualDirectory(dir1);
        check(findByName(afterRename, "gamma.txt") == null, "Old name must disappear after renameInZip");
        check(findByName(afterRename, "gamma-renamed.txt") != null, "New name must appear after renameInZip");

        // 2c. updateEntryBytes
        ManagerStore.Node renamedNode = findByName(afterRename, "gamma-renamed.txt");
        byte[] updatedPayload = "updated-content-payload-1234567890".getBytes(StandardCharsets.UTF_8);
        ArchiveVfs.updateEntryBytes(zipFile, renamedNode.entry, updatedPayload);
        List<ManagerStore.Node> afterUpdate = ArchiveVfs.listVirtualDirectory(dir1);
        ManagerStore.Node updatedNode = findByName(afterUpdate, "gamma-renamed.txt");
        check(updatedNode != null && updatedNode.size == updatedPayload.length,
                "updateEntryBytes should reflect new uncompressed size " + updatedPayload.length
                        + ", got " + (updatedNode == null ? "null" : updatedNode.size));

        // 2d. deleteInZip
        ArchiveVfs.deleteInZip(zipFile, java.util.Collections.singletonList(updatedNode));
        List<ManagerStore.Node> afterDelete = ArchiveVfs.listVirtualDirectory(dir1);
        check(findByName(afterDelete, "gamma-renamed.txt") == null,
                "Deleted entry must disappear after deleteInZip");

        // 2e. External file rewrite changing length() and/or lastModified()
        long scansBeforeExternal = ArchiveVfs.archiveScanCount();
        long prevMtime = zipFile.lastModified();
        createSimpleZip(zipFile, new String[]{"external-only.txt", "nested/ext.txt"});
        // Ensure lastModified advances even on 1-second timestamp filesystems
        if (!zipFile.setLastModified(prevMtime + 5000L)) {
            // Length also changed, so key still differs
        }
        List<ManagerStore.Node> afterExternal = ArchiveVfs.listVirtualDirectory(root);
        check(findByName(afterExternal, "external-only.txt") != null,
                "External file rewrite must auto-invalidate stale cache");
        check(findByName(afterExternal, "root.txt") == null,
                "Old entries must not remain after external rewrite");
        check(ArchiveVfs.archiveScanCount() == scansBeforeExternal + 1,
                "External rewrite should cause exactly 1 rescan");

        // 2f. rememberPassword & clearPasswords invalidate cache
        long scansBeforePw = ArchiveVfs.archiveScanCount();
        ArchiveVfs.rememberPassword(zipFile, "secret".toCharArray());
        check(!ArchiveVfs.isArchiveCached(zipFile), "rememberPassword should invalidate cached archive");
        ArchiveVfs.listVirtualDirectory(root);
        check(ArchiveVfs.archiveScanCount() == scansBeforePw + 1, "Password change should trigger rescan");

        ArchiveVfs.clearPasswords();
        check(ArchiveVfs.cachedArchiveCount() == 0, "clearPasswords must clear entire index cache");
        check(ArchiveVfs.cachedEntryCount() == 0, "clearPasswords must reset cachedEntryCount to 0");
    }

    // ==================== 3. LRU memory bound verification ====================

    private static void testLruArchiveCapEviction() throws Exception {
        ArchiveVfs.clearPasswords();
        ArchiveVfs.resetArchiveScanCountForTest();

        int totalArchives = ArchiveVfs.MAX_CACHED_ARCHIVES + 2; // 8 > 6
        File[] files = new File[totalArchives];
        for (int i = 0; i < totalArchives; i++) {
            files[i] = new File(workDir, "lru-" + i + ".zip");
            createSimpleZip(files[i], new String[]{"f" + i + "/a.txt", "f" + i + "/b.txt"});
        }

        // Fill up to cap (0..5)
        for (int i = 0; i < ArchiveVfs.MAX_CACHED_ARCHIVES; i++) {
            ArchiveVfs.listVirtualDirectory(zipRootNode(files[i], false));
        }
        check(ArchiveVfs.cachedArchiveCount() == ArchiveVfs.MAX_CACHED_ARCHIVES,
                "Cache should hold " + ArchiveVfs.MAX_CACHED_ARCHIVES + " archives, got "
                        + ArchiveVfs.cachedArchiveCount());

        // Touch archive 0 so it becomes MRU; archive 1 becomes the LRU victim
        long scansBeforeTouch = ArchiveVfs.archiveScanCount();
        ArchiveVfs.listVirtualDirectory(zipRootNode(files[0], false));
        check(ArchiveVfs.archiveScanCount() == scansBeforeTouch, "Touching cached archive 0 must be a hit");

        // Load archives 6 and 7 -> should evict archives 1 and 2, keeping archive 0 and 7
        ArchiveVfs.listVirtualDirectory(zipRootNode(files[6], false));
        ArchiveVfs.listVirtualDirectory(zipRootNode(files[7], false));

        check(ArchiveVfs.cachedArchiveCount() == ArchiveVfs.MAX_CACHED_ARCHIVES,
                "Cache must stay capped at " + ArchiveVfs.MAX_CACHED_ARCHIVES + ", got "
                        + ArchiveVfs.cachedArchiveCount());
        check(!ArchiveVfs.isArchiveCached(files[1]), "Oldest LRU archive (1) must be evicted");
        check(!ArchiveVfs.isArchiveCached(files[2]), "Second oldest LRU archive (2) must be evicted");
        check(ArchiveVfs.isArchiveCached(files[0]), "Recently accessed archive (0) must remain cached");
        check(ArchiveVfs.isArchiveCached(files[7]), "Newest archive (7) must remain cached");

        // Relisting evicted archive 1 must rescan it
        long scansBeforeRelist = ArchiveVfs.archiveScanCount();
        ArchiveVfs.listVirtualDirectory(zipRootNode(files[1], false));
        check(ArchiveVfs.archiveScanCount() == scansBeforeRelist + 1,
                "Relisting evicted archive must trigger a fresh scan");
    }

    // ==================== 4. Libarchive / .tar.gz mount probe + symlink/hardlink filtering ====================

    private static void testTarGzMountProbeAndFiltering() throws Exception {
        ArchiveVfs.clearPasswords();
        ArchiveVfs.resetArchiveScanCountForTest();
        ArchiveVfs.setLibarchiveOpenerForTest((file, pw) -> new TarGzArchiveReader(file));

        File tarGz = new File(workDir, "nested.tar.gz");
        List<String> dirPrefixes = createMultiLevelTarGz(tarGz, BENCH_DIRS, BENCH_ENTRIES, true);

        ManagerStore.Node root = tarRootNode(tarGz);
        // Simulate ManagerStore.archive() discarded probe scan
        ArchiveVfs.listVirtualDirectory(root);
        // Simulate immediate ManagerStore.list(mounted) in ManagerActivity.openArchiveIntoPane()
        List<ManagerStore.Node> rootChildren = ArchiveVfs.listVirtualDirectory(root);
        check(ArchiveVfs.archiveScanCount() == 1,
                "Mount probe + immediate root list on .tar.gz must perform 1 scan, got "
                        + ArchiveVfs.archiveScanCount());

        check(findByName(rootChildren, "evil-symlink") == null, "Symlinks must be filtered out");
        check(findByName(rootChildren, "evil-hardlink") == null, "Hardlinks must be filtered out");
        check(findByName(rootChildren, "escape.txt") == null, "Path traversal entries must be filtered out");

        // Verify all nested directories match baseline and perform zero additional scans
        for (String prefix : dirPrefixes) {
            ManagerStore.Node dirNode = tarDirNode(tarGz, prefix);
            List<ManagerStore.Node> cached = ArchiveVfs.listVirtualDirectory(dirNode);
            List<ManagerStore.Node> expected = baselineListTarGz(dirNode);
            assertSameListing("tar:" + prefix, expected, cached, dirNode);
        }
        check(ArchiveVfs.archiveScanCount() == 1,
                "Mount probe + root + all " + dirPrefixes.size() + " .tar.gz dirs must stay at 1 scan, got "
                        + ArchiveVfs.archiveScanCount());
    }

    // ==================== 5. Concurrent multi-archive listings ====================

    private static void testConcurrentMultiArchiveListings() throws Exception {
        ArchiveVfs.clearPasswords();
        File zipA = new File(workDir, "conc-a.zip");
        File zipB = new File(workDir, "conc-b.zip");
        List<String> dirsA = createMultiLevelZip(zipA, 10, 400, false);
        List<String> dirsB = createMultiLevelZip(zipB, 10, 400, false);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final boolean useA = (t % 2 == 0);
                final File target = useA ? zipA : zipB;
                final List<String> dirs = useA ? dirsA : dirsB;
                tasks.add(() -> {
                    int total = 0;
                    for (int round = 0; round < 5; round++) {
                        for (String prefix : dirs) {
                            ManagerStore.Node dir = zipDirNode(target, prefix, false);
                            List<ManagerStore.Node> list = ArchiveVfs.listVirtualDirectory(dir);
                            for (ManagerStore.Node n : list) {
                                if (n.parent != dir) {
                                    throw new AssertionError("Parent mismatch under concurrency");
                                }
                            }
                            total += list.size();
                        }
                    }
                    return total;
                });
            }
            List<Future<Integer>> futures = pool.invokeAll(tasks);
            for (Future<Integer> f : futures) {
                check(f.get() > 0, "Concurrent worker listed entries cleanly");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== 6. Before-and-after benchmark ====================

    private static void runBeforeAfterBenchmarks() throws Exception {
        File zipFile = new File(workDir, "bench-2000.zip");
        List<String> zipDirs = createMultiLevelZip(zipFile, BENCH_DIRS, BENCH_ENTRIES, false);

        File tarGzFile = new File(workDir, "bench-2000.tar.gz");
        List<String> tarDirs = createMultiLevelTarGz(tarGzFile, BENCH_DIRS, BENCH_ENTRIES, false);
        ArchiveVfs.setLibarchiveOpenerForTest((file, pw) -> new TarGzArchiveReader(file));

        // Warmup JVM JIT once
        ArchiveVfs.clearPasswords();
        ArchiveVfs.listVirtualDirectory(zipRootNode(zipFile, false));
        ArchiveVfs.listVirtualDirectory(tarRootNode(tarGzFile));

        // --- ZIP Benchmark (root + 20 nested directories = 21 directory loads) ---
        int baselineZipScans = 0;
        int baselineZipItems = 0;
        long t0 = System.nanoTime();
        baselineZipItems += baselineListZip(zipRootNode(zipFile, false)).size();
        baselineZipScans++;
        for (String prefix : zipDirs) {
            baselineZipItems += baselineListZip(zipDirNode(zipFile, prefix, false)).size();
            baselineZipScans++;
        }
        long baselineZipMs = (System.nanoTime() - t0) / 1_000_000L;

        ArchiveVfs.clearPasswords();
        ArchiveVfs.resetArchiveScanCountForTest();
        int cachedZipItems = 0;
        long t1 = System.nanoTime();
        cachedZipItems += ArchiveVfs.listVirtualDirectory(zipRootNode(zipFile, false)).size();
        for (String prefix : zipDirs) {
            cachedZipItems += ArchiveVfs.listVirtualDirectory(zipDirNode(zipFile, prefix, false)).size();
        }
        long cachedZipMs = (System.nanoTime() - t1) / 1_000_000L;
        long cachedZipScans = ArchiveVfs.archiveScanCount();

        check(baselineZipItems == cachedZipItems,
                "ZIP benchmark item count mismatch: baseline=" + baselineZipItems + " cached=" + cachedZipItems);
        check(baselineZipScans == zipDirs.size() + 1 && cachedZipScans == 1,
                "ZIP scan count should drop from " + (zipDirs.size() + 1) + " to 1, got " + cachedZipScans);
        check(cachedZipMs < baselineZipMs,
                "ZIP cached traversal (" + cachedZipMs + " ms) should be faster than baseline ("
                        + baselineZipMs + " ms)");

        // --- .tar.gz Benchmark (mount probe + root + 20 nested directories = 22 directory loads) ---
        int baselineTarScans = 0;
        int baselineTarItems = 0;
        long t2 = System.nanoTime();
        // Mount probe (discarded)
        baselineListTarGz(tarRootNode(tarGzFile));
        baselineTarScans++;
        // Immediate root listing
        baselineTarItems += baselineListTarGz(tarRootNode(tarGzFile)).size();
        baselineTarScans++;
        for (String prefix : tarDirs) {
            baselineTarItems += baselineListTarGz(tarDirNode(tarGzFile, prefix)).size();
            baselineTarScans++;
        }
        long baselineTarMs = (System.nanoTime() - t2) / 1_000_000L;

        ArchiveVfs.clearPasswords();
        ArchiveVfs.resetArchiveScanCountForTest();
        int cachedTarItems = 0;
        long t3 = System.nanoTime();
        // Mount probe (populates cache)
        ArchiveVfs.listVirtualDirectory(tarRootNode(tarGzFile));
        // Immediate root listing (hits cache)
        cachedTarItems += ArchiveVfs.listVirtualDirectory(tarRootNode(tarGzFile)).size();
        for (String prefix : tarDirs) {
            cachedTarItems += ArchiveVfs.listVirtualDirectory(tarDirNode(tarGzFile, prefix)).size();
        }
        long cachedTarMs = (System.nanoTime() - t3) / 1_000_000L;
        long cachedTarScans = ArchiveVfs.archiveScanCount();

        check(baselineTarItems == cachedTarItems,
                ".tar.gz benchmark item count mismatch: baseline=" + baselineTarItems + " cached=" + cachedTarItems);
        check(baselineTarScans == tarDirs.size() + 2 && cachedTarScans == 1,
                ".tar.gz scan count should drop from " + (tarDirs.size() + 2) + " to 1, got " + cachedTarScans);
        check(cachedTarMs < baselineTarMs,
                ".tar.gz cached traversal (" + cachedTarMs + " ms) should be faster than baseline ("
                        + baselineTarMs + " ms)");

        System.out.println("=== Benchmark (20 dirs, 2,000 entries) ===");
        System.out.println("ZIP     before: scans=" + baselineZipScans + ", elapsed=" + baselineZipMs + " ms"
                + " | after: scans=" + cachedZipScans + ", elapsed=" + cachedZipMs + " ms");
        System.out.println("TAR.GZ  before: scans=" + baselineTarScans + ", elapsed=" + baselineTarMs + " ms"
                + " | after: scans=" + cachedTarScans + ", elapsed=" + cachedTarMs + " ms");
    }

    // ==================== Uncached baseline replicas (pre-change behavior) ====================

    private static List<ManagerStore.Node> baselineListZip(ManagerStore.Node dir) throws IOException {
        Map<String, ManagerStore.Node> children = new LinkedHashMap<>();
        Map<String, Set<String>> dirChildCounter = new HashMap<>();
        String prefix = dir.entry == null ? "" : dir.entry;
        try (ZipFile zip = ArchiveVfs.openZip(dir.archive)) {
            for (FileHeader header : zip.getFileHeaders()) {
                String rawName = header.getFileName();
                String norm = ArchiveVfs.normalizeEntryPath(rawName);
                if (norm == null) continue;
                if (!norm.startsWith(prefix) || norm.equals(prefix)) continue;
                String rest = norm.substring(prefix.length());
                int slash = rest.indexOf('/');
                String childName = slash < 0 ? rest : rest.substring(0, slash);
                if (childName.isEmpty()) continue;
                boolean folder = slash >= 0 || header.isDirectory();
                if (slash >= 0 && slash + 1 < rest.length()) {
                    String subRest = rest.substring(slash + 1);
                    int nextSlash = subRest.indexOf('/');
                    String grandChild = nextSlash < 0 ? subRest : subRest.substring(0, nextSlash);
                    if (!grandChild.isEmpty()) {
                        dirChildCounter.computeIfAbsent(childName, k -> new HashSet<>()).add(grandChild);
                    }
                }
                ManagerStore.Node existing = children.get(childName);
                if (existing == null) {
                    ManagerStore.Node n = new ManagerStore.Node();
                    n.archive = dir.archive;
                    n.archiveWritable = dir.archiveWritable;
                    n.archiveLibarchive = false;
                    n.parent = dir;
                    n.name = childName;
                    n.directory = folder;
                    n.entry = prefix + childName + (folder ? "/" : "");
                    n.rawArchiveEntry = folder ? n.entry : rawName;
                    n.size = folder ? -1 : header.getUncompressedSize();
                    n.compressedSize = folder ? -1 : header.getCompressedSize();
                    n.encrypted = header.isEncrypted();
                    n.mime = ManagerStore.mime(childName);
                    n.modified = header.getLastModifiedTimeEpoch();
                    children.put(childName, n);
                } else if (folder && !existing.directory) {
                    existing.directory = true;
                    existing.entry = prefix + childName + "/";
                    existing.size = -1;
                }
            }
        }
        for (Map.Entry<String, Set<String>> e : dirChildCounter.entrySet()) {
            ManagerStore.Node folderNode = children.get(e.getKey());
            if (folderNode != null && folderNode.directory) {
                folderNode.childCount = e.getValue().size();
            }
        }
        return new ArrayList<>(children.values());
    }

    private static List<ManagerStore.Node> baselineListTarGz(ManagerStore.Node dir) throws IOException {
        Map<String, ManagerStore.Node> children = new LinkedHashMap<>();
        Map<String, Set<String>> dirChildCounter = new HashMap<>();
        String prefix = dir.entry == null ? "" : dir.entry;
        ArchiveReader reader = new TarGzArchiveReader(dir.archive);
        try {
            ArchiveReader.Entry entry;
            while ((entry = reader.next()) != null) {
                String rawName = entry.pathname();
                String norm = ArchiveVfs.normalizeEntryPath(rawName);
                reader.skipEntryData();
                if (norm == null || entry.isSymlink() || entry.isHardlink()) continue;
                if (!norm.startsWith(prefix) || norm.equals(prefix)) continue;
                String rest = norm.substring(prefix.length());
                int slash = rest.indexOf('/');
                String childName = slash < 0 ? rest : rest.substring(0, slash);
                if (childName.isEmpty()) continue;
                boolean folder = slash >= 0 || entry.isDirectory();
                if (slash >= 0 && slash + 1 < rest.length()) {
                    String subRest = rest.substring(slash + 1);
                    int nextSlash = subRest.indexOf('/');
                    String grandChild = nextSlash < 0 ? subRest : subRest.substring(0, nextSlash);
                    if (!grandChild.isEmpty()) {
                        dirChildCounter.computeIfAbsent(childName, k -> new HashSet<>()).add(grandChild);
                    }
                }
                ManagerStore.Node existing = children.get(childName);
                if (existing == null) {
                    ManagerStore.Node n = new ManagerStore.Node();
                    n.archive = dir.archive;
                    n.archiveWritable = false;
                    n.archiveLibarchive = true;
                    n.parent = dir;
                    n.name = childName;
                    n.directory = folder;
                    n.entry = prefix + childName + (folder ? "/" : "");
                    n.rawArchiveEntry = folder ? n.entry : rawName;
                    n.size = folder ? -1 : entry.size();
                    n.encrypted = entry.isEncrypted();
                    n.mime = ManagerStore.mime(childName);
                    children.put(childName, n);
                } else if (folder && !existing.directory) {
                    existing.directory = true;
                    existing.entry = prefix + childName + "/";
                    existing.size = -1;
                }
            }
        } finally {
            reader.close();
        }
        for (Map.Entry<String, Set<String>> e : dirChildCounter.entrySet()) {
            ManagerStore.Node folderNode = children.get(e.getKey());
            if (folderNode != null && folderNode.directory) {
                folderNode.childCount = e.getValue().size();
            }
        }
        return new ArrayList<>(children.values());
    }

    // ==================== Fixture generators ====================

    private static List<String> buildDirectoryPrefixes(int dirCount) {
        List<String> prefixes = new ArrayList<>(dirCount);
        for (int i = 0; i < dirCount; i++) {
            int group = i / 4;
            int sub = i % 4;
            if (sub == 0) {
                prefixes.add("group-" + group + "/");
            } else {
                prefixes.add("group-" + group + "/sub-" + sub + "/");
            }
        }
        return prefixes;
    }

    private static List<String> createMultiLevelZip(
            File target, int dirCount, int entryCount, boolean includeEmptyDir) throws IOException {
        List<String> prefixes = buildDirectoryPrefixes(dirCount);
        byte[] payload = "PocketKit archive VFS directory index cache benchmark payload.\n"
                .getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(target)))) {
            if (includeEmptyDir) {
                zos.putNextEntry(new ZipEntry("empty-dir/"));
                zos.closeEntry();
            }
            for (int i = 0; i < entryCount; i++) {
                String prefix = prefixes.get(i % prefixes.size());
                String name = prefix + "item-" + String.format("%04d", i) + ".txt";
                zos.putNextEntry(new ZipEntry(name));
                zos.write(payload);
                zos.closeEntry();
            }
        }
        return prefixes;
    }

    private static void createSimpleZip(File target, String[] entryNames) throws IOException {
        byte[] payload = "sample-data".getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(target)))) {
            for (String name : entryNames) {
                zos.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) {
                    zos.write(payload);
                }
                zos.closeEntry();
            }
        }
    }

    private static List<String> createMultiLevelTarGz(
            File target, int dirCount, int entryCount, boolean includeSpecialEntries) throws IOException {
        List<String> prefixes = buildDirectoryPrefixes(dirCount);
        byte[] payload = new byte[512];
        Arrays.fill(payload, (byte) 'A');
        try (OutputStream out = new GZIPOutputStream(new BufferedOutputStream(new FileOutputStream(target)))) {
            if (includeSpecialEntries) {
                writeTarEntry(out, "evil-symlink", (byte) '2', new byte[0]);
                writeTarEntry(out, "evil-hardlink", (byte) '1', new byte[0]);
                writeTarEntry(out, "../escape.txt", (byte) '0', payload);
            }
            for (int i = 0; i < entryCount; i++) {
                String prefix = prefixes.get(i % prefixes.size());
                String name = prefix + "item-" + String.format("%04d", i) + ".txt";
                writeTarEntry(out, name, (byte) '0', payload);
            }
            // Two 512-byte zero blocks mark end-of-archive in POSIX tar
            out.write(new byte[1024]);
        }
        return prefixes;
    }

    private static void writeTarEntry(OutputStream out, String name, byte typeFlag, byte[] data) throws IOException {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
        writeOctal(header, 100, 8, typeFlag == '5' ? 0755 : 0644);
        writeOctal(header, 108, 8, 0);
        writeOctal(header, 116, 8, 0);
        writeOctal(header, 124, 12, data.length);
        writeOctal(header, 136, 12, 1700000000L);
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = typeFlag;
        byte[] magic = "ustar\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, header, 257, magic.length);
        header[263] = '0';
        header[264] = '0';
        long checksum = 0;
        for (byte b : header) checksum += (b & 0xFF);
        writeOctal(header, 148, 8, checksum);
        out.write(header);
        if (data.length > 0) {
            out.write(data);
            int pad = (512 - (data.length % 512)) % 512;
            if (pad > 0) out.write(new byte[pad]);
        }
    }

    private static void writeOctal(byte[] buf, int offset, int length, long value) {
        String oct = Long.toOctalString(value);
        int digits = length - 1;
        int start = offset + digits - oct.length();
        Arrays.fill(buf, offset, offset + digits, (byte) '0');
        for (int i = 0; i < oct.length(); i++) {
            buf[start + i] = (byte) oct.charAt(i);
        }
        buf[offset + digits] = 0;
    }

    /** Pure-Java streaming .tar.gz reader implementing ArchiveReader for JVM benchmarks and tests. */
    private static final class TarGzArchiveReader implements ArchiveReader {
        private final InputStream in;
        private final byte[] headerBuf = new byte[512];
        private long remainingEntryBytes;
        private long remainingPadBytes;

        TarGzArchiveReader(File file) throws IOException {
            this.in = new BufferedInputStream(new GZIPInputStream(new BufferedInputStream(new FileInputStream(file))));
        }

        @Override public String formatName() {
            return "POSIX tar (gzip)";
        }

        @Override public Entry next() throws IOException {
            skipEntryData();
            int read = readFully(in, headerBuf);
            if (read == 0) return null;
            if (read < 512) throw new EOFException("Truncated tar header");
            if (isAllZero(headerBuf)) return null;

            String name = readNullTerminated(headerBuf, 0, 100);
            long size = parseOctal(headerBuf, 124, 12);
            byte typeFlag = headerBuf[156];
            remainingEntryBytes = size;
            remainingPadBytes = (512 - (size % 512)) % 512;

            boolean isDir = (typeFlag == '5') || name.endsWith("/");
            boolean isSym = (typeFlag == '2');
            boolean isHard = (typeFlag == '1');
            return new Entry() {
                @Override public String pathname() { return name; }
                @Override public boolean isDirectory() { return isDir; }
                @Override public boolean isSymlink() { return isSym; }
                @Override public boolean isHardlink() { return isHard; }
                @Override public long size() { return size; }
                @Override public boolean isEncrypted() { return false; }
            };
        }

        @Override public int readData(ByteBuffer buffer) throws IOException {
            if (remainingEntryBytes <= 0) return 0;
            buffer.clear();
            int toRead = (int) Math.min(buffer.remaining(), remainingEntryBytes);
            byte[] tmp = new byte[toRead];
            int n = in.read(tmp, 0, toRead);
            if (n <= 0) return 0;
            remainingEntryBytes -= n;
            buffer.put(tmp, 0, n);
            return n;
        }

        @Override public void skipEntryData() throws IOException {
            long toSkip = remainingEntryBytes + remainingPadBytes;
            remainingEntryBytes = 0;
            remainingPadBytes = 0;
            byte[] discard = new byte[4096];
            while (toSkip > 0) {
                int step = in.read(discard, 0, (int) Math.min(discard.length, toSkip));
                if (step < 0) break;
                toSkip -= step;
            }
        }

        @Override public void close() {
            try {
                in.close();
            } catch (IOException ignored) {}
        }

        private static int readFully(InputStream in, byte[] buf) throws IOException {
            int total = 0;
            while (total < buf.length) {
                int n = in.read(buf, total, buf.length - total);
                if (n < 0) break;
                total += n;
            }
            return total;
        }

        private static boolean isAllZero(byte[] buf) {
            for (byte b : buf) {
                if (b != 0) return false;
            }
            return true;
        }

        private static String readNullTerminated(byte[] buf, int offset, int maxLen) {
            int end = offset;
            while (end < offset + maxLen && buf[end] != 0) end++;
            return new String(buf, offset, end - offset, StandardCharsets.UTF_8);
        }

        private static long parseOctal(byte[] buf, int offset, int len) {
            long val = 0;
            int end = offset + len;
            for (int i = offset; i < end; i++) {
                byte b = buf[i];
                if (b == 0 || b == ' ') {
                    if (val != 0) break;
                    continue;
                }
                val = (val << 3) + (b - '0');
            }
            return val;
        }
    }

    // ==================== Helpers ====================

    private static ManagerStore.Node zipRootNode(File zipFile, boolean writable) {
        return zipDirNode(zipFile, "", writable);
    }

    private static ManagerStore.Node zipDirNode(File zipFile, String entry, boolean writable) {
        ManagerStore.Node n = new ManagerStore.Node();
        n.archive = zipFile;
        n.archiveWritable = writable;
        n.archiveLibarchive = false;
        n.directory = true;
        n.entry = entry;
        n.name = entry.isEmpty() ? zipFile.getName() : entry;
        return n;
    }

    private static ManagerStore.Node tarRootNode(File tarFile) {
        return tarDirNode(tarFile, "");
    }

    private static ManagerStore.Node tarDirNode(File tarFile, String entry) {
        ManagerStore.Node n = new ManagerStore.Node();
        n.archive = tarFile;
        n.archiveWritable = false;
        n.archiveLibarchive = true;
        n.directory = true;
        n.entry = entry;
        n.name = entry.isEmpty() ? tarFile.getName() : entry;
        return n;
    }

    private static ManagerStore.Node findByName(List<ManagerStore.Node> nodes, String name) {
        for (ManagerStore.Node n : nodes) {
            if (name.equals(n.name)) return n;
        }
        return null;
    }

    private static void assertSameListing(
            String label,
            List<ManagerStore.Node> expected,
            List<ManagerStore.Node> actual,
            ManagerStore.Node expectedParent) {
        check(expected.size() == actual.size(),
                label + ": size mismatch expected=" + expected.size() + " actual=" + actual.size());
        int n = Math.min(expected.size(), actual.size());
        for (int i = 0; i < n; i++) {
            ManagerStore.Node e = expected.get(i);
            ManagerStore.Node a = actual.get(i);
            boolean eq = e.name.equals(a.name)
                    && e.directory == a.directory
                    && e.entry.equals(a.entry)
                    && java.util.Objects.equals(e.rawArchiveEntry, a.rawArchiveEntry)
                    && e.size == a.size
                    && e.compressedSize == a.compressedSize
                    && e.encrypted == a.encrypted
                    && java.util.Objects.equals(e.mime, a.mime)
                    && e.modified == a.modified
                    && e.childCount == a.childCount
                    && e.archiveLibarchive == a.archiveLibarchive
                    && e.archiveWritable == a.archiveWritable
                    && a.parent == expectedParent;
            check(eq, label + "[" + i + "] mismatch for " + e.name
                    + " (childCount expected=" + e.childCount + " actual=" + a.childCount + ")");
        }
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) {
            failures.add(message);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }
}
