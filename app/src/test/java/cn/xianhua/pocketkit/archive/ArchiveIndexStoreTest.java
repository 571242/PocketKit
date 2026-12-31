package cn.xianhua.pocketkit.archive;

import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.manager.ArchiveIndexStore;
import cn.xianhua.pocketkit.manager.ArchiveVfs;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.AesKeyStrength;
import net.lingala.zip4j.model.enums.AesVersion;
import net.lingala.zip4j.model.enums.CompressionLevel;
import net.lingala.zip4j.model.enums.CompressionMethod;
import net.lingala.zip4j.model.enums.EncryptionMethod;
import org.junit.Test;

/**
 * 持久化 SQLite 归档目录索引（{@link ArchiveIndexStore} + {@link ArchiveVfs}）纯 JVM 回归测试与性能基准。
 *
 * <p>覆盖：
 * <ul>
 *   <li>索引构建、{@code parent_prefix} 查询、{@code childCount} 精确性、跨进程重启持久命中；</li>
 *   <li>非 ZIP 挂载探测（probe）复用索引、符号链接/硬链接过滤、150,000 条安全上限；</li>
 *   <li>SQLite 不可用/存储异常时的优雅降级；</li>
 *   <li>文件 {@code lastModified}/{@code length} 变更、全部 5 个 ZIP 包内原地修改接口、密码变更与清缓存失效；</li>
 *   <li>加密归档安全策略：默认禁用落盘时明文条目名与密码绝不写入磁盘数据库；</li>
 *   <li>有界磁盘配额与 LRU 淘汰 + {@code VACUUM} 空间回收；</li>
 *   <li>2,000 条目 ZIP 与 {@code .tar.gz} 在 20 层嵌套目录与递归搜索下的冷/热前后对比基准。</li>
 * </ul>
 */
public final class ArchiveIndexStoreTest {

    private static int checks;
    private static final List<String> failures = new ArrayList<>();
    private static File root;

    @Test
    public void verifyPersistentSqliteArchiveIndex() throws Exception {
        File work = Files.createTempDirectory("pocketkit-archive-index-test").toFile();
        try {
            runChecks(work);
        } finally {
            deleteTree(work);
        }
    }

    public static void main(String[] args) throws Exception {
        File work = args.length > 0
                ? new File(args[0])
                : Files.createTempDirectory("pocketkit-archive-index-test").toFile();
        runChecks(work);
    }

    private static void runChecks(File work) throws Exception {
        checks = 0;
        failures.clear();
        root = work;
        deleteTree(root);
        if (!root.mkdirs() && !root.isDirectory()) {
            throw new IOException("无法创建测试目录：" + root);
        }

        try {
            testIndexPopulationAndHierarchy();
            testNonZipProbeReuseAndLimits();
            testFallbackWhenStorageUnavailable();
            testInvalidationOnFileChangeAndMutations();
            testEncryptedSecurityAndPasswordInvalidation();
            testQuotaAndLruEviction();
            testBenchmarkZipAndTarGz();
        } finally {
            ArchiveVfs.clearPasswords();
            ArchiveVfs.setIndexStore(null);
        }

        if (!failures.isEmpty()) {
            throw new AssertionError("ArchiveIndexStoreTest failed (" + failures.size() + " / " + checks + "): " + failures);
        }
        System.out.println("ArchiveIndexStoreTest OK: " + checks + " checks");
    }

    // ==================== 1. 索引构建、parent_prefix 查询、childCount 与跨重启持久化 ====================

    private static void testIndexPopulationAndHierarchy() throws Exception {
        File zipFile = new File(root, "hierarchy.zip");
        try (ZipFile zf = new ZipFile(zipFile)) {
            addTextEntry(zf, "readme.txt", "hello");
            addTextEntry(zf, "a/b/c/leaf1.txt", "12345");
            addTextEntry(zf, "a/b/c/leaf2.txt", "6789012345");
            addDirEntry(zf, "empty/");
            addTextEntry(zf, "中文目录/文档.md", "# 标题");
        }

        File dbFile = new File(root, "db1/index.db");
        SqliteProcessBackend backend = new SqliteProcessBackend(dbFile);
        ArchiveIndexStore store = ArchiveIndexStore.createForTesting(
                backend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 0L, false);
        ArchiveVfs.setIndexStore(store);

        try {
            ArchiveVfs.resetFullScanCount();
            ManagerStore.Node rootNode = zipRootNode(zipFile);

            // 首次冷加载：扫描 1 次并填充 SQLite
            List<ManagerStore.Node> rootChildren = ArchiveVfs.listVirtualDirectory(rootNode);
            check(ArchiveVfs.fullScanCount() == 1, "首次打开 ZIP 应只扫描 1 次，实际 " + ArchiveVfs.fullScanCount());
            check(rootChildren.size() == 4, "根目录应有 4 项（readme.txt, a, empty, 中文目录），实际 " + rootChildren.size());

            Map<String, ManagerStore.Node> byName = indexByName(rootChildren);
            check(byName.containsKey("readme.txt") && !byName.get("readme.txt").directory
                    && byName.get("readme.txt").childCount == -1 && byName.get("readme.txt").size == 5,
                    "readme.txt 属性正确");
            check(byName.containsKey("a") && byName.get("a").directory && byName.get("a").childCount == 1,
                    "隐式父目录 a 的 childCount 应为 1，实际 " + (byName.get("a") == null ? "null" : byName.get("a").childCount));
            check(byName.containsKey("empty") && byName.get("empty").directory && byName.get("empty").childCount == 0,
                    "空目录 empty 的 childCount 应为 0，实际 " + (byName.get("empty") == null ? "null" : byName.get("empty").childCount));
            check(byName.containsKey("中文目录") && byName.get("中文目录").directory && byName.get("中文目录").childCount == 1,
                    "中文目录 childCount 应为 1");

            // 二次热查询与深层目录切换：应全部命中 SQLite，0 次新增扫描
            List<ManagerStore.Node> rootWarm = ArchiveVfs.listVirtualDirectory(rootNode);
            check(rootWarm.size() == 4, "热查根目录返回 4 项");
            List<ManagerStore.Node> aChildren = ArchiveVfs.listVirtualDirectory(byName.get("a"));
            check(aChildren.size() == 1 && "b".equals(aChildren.get(0).name) && aChildren.get(0).childCount == 1,
                    "a/ 子目录 b 的 childCount 应为 1");
            List<ManagerStore.Node> bChildren = ArchiveVfs.listVirtualDirectory(aChildren.get(0));
            check(bChildren.size() == 1 && "c".equals(bChildren.get(0).name) && bChildren.get(0).childCount == 2,
                    "a/b/ 子目录 c 的 childCount 应为 2");
            List<ManagerStore.Node> cChildren = ArchiveVfs.listVirtualDirectory(bChildren.get(0));
            check(cChildren.size() == 2, "a/b/c/ 应有 2 个叶子文件");
            List<ManagerStore.Node> emptyChildren = ArchiveVfs.listVirtualDirectory(byName.get("empty"));
            check(emptyChildren.isEmpty(), "empty/ 应为空目录且命中缓存");
            check(ArchiveVfs.fullScanCount() == 1, "深层目录导航应为 0 次新增全量扫描，实际总计 " + ArchiveVfs.fullScanCount());

            // 对比直接未缓存扫描结果一致性
            List<ManagerStore.Node> directC = ArchiveVfs.listVirtualDirectory(bChildren.get(0), null);
            check(sameNodeSet(cChildren, directC), "SQLite 命中结果与直接扫描完全一致");
        } finally {
            store.close();
        }

        // 模拟应用重启：新建 ArchiveIndexStore 打开同一个 index.db，扫描次数应为 0
        SqliteProcessBackend reopenedBackend = new SqliteProcessBackend(dbFile);
        ArchiveIndexStore reopened = ArchiveIndexStore.createForTesting(
                reopenedBackend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 0L, false);
        ArchiveVfs.setIndexStore(reopened);
        try {
            ArchiveVfs.resetFullScanCount();
            ManagerStore.Node rootNode = zipRootNode(zipFile);
            List<ManagerStore.Node> rootAfterRestart = ArchiveVfs.listVirtualDirectory(rootNode);
            check(rootAfterRestart.size() == 4, "重启后从持久化 SQLite 读取根目录返回 4 项");
            check(ArchiveVfs.fullScanCount() == 0, "重启后热打开应为 0 次全量扫描，实际 " + ArchiveVfs.fullScanCount());
        } finally {
            reopened.close();
        }
    }

    // ==================== 2. 非 ZIP 挂载探测复用、符号链接过滤与 150,000 条目上限 ====================

    private static void testNonZipProbeReuseAndLimits() throws Exception {
        File tarGz = new File(root, "sample.tar.gz");
        List<TarSpec> specs = Arrays.asList(
                TarSpec.file("docs/guide.txt", "guide-data"),
                TarSpec.file("docs/sub/spec.md", "spec-data"),
                TarSpec.symlink("docs/link.txt", "guide.txt"),
                TarSpec.hardlink("docs/hard.txt", "guide.txt"),
                TarSpec.dir("empty_dir/"));
        writeTarGz(tarGz, specs);

        File dbFile = new File(root, "db2/index.db");
        SqliteProcessBackend backend = new SqliteProcessBackend(dbFile);
        ArchiveIndexStore store = ArchiveIndexStore.createForTesting(
                backend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 0L, false);
        ArchiveVfs.setIndexStore(store);

        try {
            ArchiveVfs.resetFullScanCount();
            ManagerStore.Node rootNode = libarchiveRootNode(tarGz);

            // 模拟 ManagerStore.archive() 的非 ZIP 挂载探测
            List<ManagerStore.Node> probeResult = listTarGzWithCache(rootNode, store);
            check(probeResult.size() == 2, "tar.gz 根目录应有 docs 与 empty_dir，实际 " + probeResult.size());
            check(ArchiveVfs.fullScanCount() == 1, "冷挂载探测应扫描 1 次");

            // 模拟 ManagerActivity.openArchiveIntoPane() 紧接着调用 store.list(mounted)
            List<ManagerStore.Node> immediateRoot = listTarGzWithCache(rootNode, store);
            check(immediateRoot.size() == 2, "挂载后立即列根目录应返回 2 项");
            check(ArchiveVfs.fullScanCount() == 1, "挂载探测创建的 SQLite 索引必须被立即复用（总扫描=1）");

            // 检查符号链接和硬链接已被过滤
            Map<String, ManagerStore.Node> rootMap = indexByName(immediateRoot);
            ManagerStore.Node docsNode = rootMap.get("docs");
            check(docsNode != null && docsNode.childCount == 2,
                    "docs 应只含 guide.txt 和 sub/（symlink/hardlink 已过滤），childCount="
                            + (docsNode == null ? "null" : docsNode.childCount));
            List<ManagerStore.Node> docsChildren = listTarGzWithCache(docsNode, store);
            Map<String, ManagerStore.Node> docsMap = indexByName(docsChildren);
            check(docsMap.containsKey("guide.txt") && docsMap.containsKey("sub")
                    && !docsMap.containsKey("link.txt") && !docsMap.containsKey("hard.txt"),
                    "symlink 和 hardlink 未进入索引");
            check(ArchiveVfs.fullScanCount() == 1, "子目录导航零扫描");

            // 验证 150,000 条安全上限仍被严格执行
            ArchiveReader oversizedReader = new ArchiveReader() {
                int i = 0;
                @Override public String formatName() { return "synthetic-tar"; }
                @Override public Entry next() {
                    if (i >= 150001) return null;
                    final int idx = i++;
                    return new Entry() {
                        @Override public String pathname() { return "d/f" + idx + ".txt"; }
                        @Override public boolean isDirectory() { return false; }
                        @Override public boolean isSymlink() { return false; }
                        @Override public boolean isHardlink() { return false; }
                        @Override public long size() { return 1; }
                        @Override public boolean isEncrypted() { return false; }
                    };
                }
                @Override public int readData(ByteBuffer buffer) { return 0; }
                @Override public void skipEntryData() {}
                @Override public void close() {}
            };
            boolean threwLimit = false;
            try {
                ArchiveVfs.listArchiveStream(rootNode, oversizedReader, store);
            } catch (IOException expected) {
                threwLimit = expected.getMessage() != null && expected.getMessage().contains("150000");
            }
            check(threwLimit, "超过 150000 条归档条目应抛出安全上限异常");
        } finally {
            store.close();
        }
    }

    // ==================== 3. SQLite 不可用时的优雅降级 ====================

    private static void testFallbackWhenStorageUnavailable() throws Exception {
        File zipFile = new File(root, "fallback.zip");
        try (ZipFile zf = new ZipFile(zipFile)) {
            addTextEntry(zf, "alpha.txt", "abc");
            addTextEntry(zf, "dir/beta.txt", "defg");
        }

        ArchiveIndexStore.Backend failingBackend = new ArchiveIndexStore.Backend() {
            @Override public List<ArchiveIndexStore.IndexedEntry> queryChildren(
                    ArchiveIndexStore.ArchiveKey key, String parentPrefix, long nowMs, long touchIntervalMs) {
                throw new RuntimeException("SQLITE_CANTOPEN: simulated storage unavailable");
            }
            @Override public void replaceArchive(
                    ArchiveIndexStore.ArchiveKey key, List<ArchiveIndexStore.IndexedEntry> entries,
                    long nowMs, long maxBytes, int maxArchives) {
                throw new RuntimeException("SQLITE_FULL: simulated disk full");
            }
            @Override public void invalidatePath(String canonicalPath) {
                throw new RuntimeException("SQLITE_READONLY");
            }
            @Override public void invalidatePasswordProtected() {
                throw new RuntimeException("SQLITE_READONLY");
            }
            @Override public void clearAll() {
                throw new RuntimeException("SQLITE_IOERR");
            }
            @Override public long storageSizeBytes() { return 0; }
            @Override public int archiveCount() { return 0; }
            @Override public void close() {}
        };

        ArchiveIndexStore failingStore = ArchiveIndexStore.createForTesting(
                failingBackend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 0L, false);
        ArchiveVfs.setIndexStore(failingStore);

        ManagerStore.Node rootNode = zipRootNode(zipFile);
        List<ManagerStore.Node> items = ArchiveVfs.listVirtualDirectory(rootNode);
        check(items.size() == 2, "SQLite 故障时应优雅降级为直接扫描并返回 2 项，实际 " + items.size());
        Map<String, ManagerStore.Node> map = indexByName(items);
        List<ManagerStore.Node> sub = ArchiveVfs.listVirtualDirectory(map.get("dir"));
        check(sub.size() == 1 && "beta.txt".equals(sub.get(0).name), "降级后子目录也能正常列出");
    }

    // ==================== 4. 文件变更、全部 5 个 ZIP 修改方法与清缓存失效 ====================

    private static void testInvalidationOnFileChangeAndMutations() throws Exception {
        File zipFile = new File(root, "mutable.zip");
        try (ZipFile zf = new ZipFile(zipFile)) {
            addTextEntry(zf, "keep.txt", "keep");
            addTextEntry(zf, "edit.txt", "v1");
        }

        File dbFile = new File(root, "db4/index.db");
        SqliteProcessBackend backend = new SqliteProcessBackend(dbFile);
        ArchiveIndexStore store = ArchiveIndexStore.createForTesting(
                backend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 0L, false);
        ArchiveVfs.setIndexStore(store);

        try {
            ManagerStore.Node rootNode = zipRootNode(zipFile);
            ArchiveVfs.resetFullScanCount();
            List<ManagerStore.Node> initial = ArchiveVfs.listVirtualDirectory(rootNode);
            check(initial.size() == 2 && ArchiveVfs.fullScanCount() == 1, "初始缓存建立");

            // 4a. 修改 lastModified() 必须触发缓存失效并重扫
            long oldMtime = zipFile.lastModified();
            check(zipFile.setLastModified(oldMtime + 5000L), "成功更新文件 mtime");
            ArchiveVfs.listVirtualDirectory(rootNode);
            check(ArchiveVfs.fullScanCount() == 2, "lastModified 变更后应失效并重扫（scan=2），实际 " + ArchiveVfs.fullScanCount());

            // 4b. createInZip 必须失效缓存
            ArchiveVfs.createInZip(rootNode, "created.txt", false);
            List<ManagerStore.Node> afterCreate = ArchiveVfs.listVirtualDirectory(rootNode);
            check(indexByName(afterCreate).containsKey("created.txt"), "createInZip 后立即可见新文件");
            check(ArchiveVfs.fullScanCount() == 3, "createInZip 触发缓存失效重扫");

            // 4c. updateEntryBytes 必须失效缓存
            ArchiveVfs.updateEntryBytes(zipFile, "edit.txt", "version-2-longer-content".getBytes(StandardCharsets.UTF_8));
            List<ManagerStore.Node> afterUpdate = ArchiveVfs.listVirtualDirectory(rootNode);
            ManagerStore.Node updatedEdit = indexByName(afterUpdate).get("edit.txt");
            check(updatedEdit != null && updatedEdit.size == "version-2-longer-content".length(),
                    "updateEntryBytes 后索引反映最新文件大小");
            check(ArchiveVfs.fullScanCount() == 4, "updateEntryBytes 触发缓存失效重扫");

            // 4d. renameInZip 必须失效缓存
            ManagerStore.Node createdNode = indexByName(afterUpdate).get("created.txt");
            ArchiveVfs.renameInZip(createdNode, "renamed.txt");
            List<ManagerStore.Node> afterRename = ArchiveVfs.listVirtualDirectory(rootNode);
            Map<String, ManagerStore.Node> afterRenameMap = indexByName(afterRename);
            check(afterRenameMap.containsKey("renamed.txt") && !afterRenameMap.containsKey("created.txt"),
                    "renameInZip 后索引反映新名称");
            check(ArchiveVfs.fullScanCount() == 5, "renameInZip 触发缓存失效重扫");

            // 4e. deleteInZip 必须失效缓存
            ArchiveVfs.deleteInZip(zipFile, Collections.singletonList(afterRenameMap.get("renamed.txt")));
            List<ManagerStore.Node> afterDelete = ArchiveVfs.listVirtualDirectory(rootNode);
            check(!indexByName(afterDelete).containsKey("renamed.txt"), "deleteInZip 后索引移除已删除条目");
            check(ArchiveVfs.fullScanCount() == 6, "deleteInZip 触发缓存失效重扫");

            // 4f. addNodesIntoZip 必须失效缓存
            ArchiveVfs.addNodesIntoZip(null, Collections.emptyList(), rootNode, true, null);
            ArchiveVfs.listVirtualDirectory(rootNode);
            check(ArchiveVfs.fullScanCount() == 7, "addNodesIntoZip 触发缓存失效重扫");

            // 4g. clearAll（ManagerStore.clearCache() 调用）必须清空并删除索引库
            check(store.archiveCount() == 1, "清理前存在 1 个归档索引");
            store.clearAll();
            check(!dbFile.exists() && store.archiveCount() == 0, "clearAll 后索引库文件与记录全部移除");
        } finally {
            store.close();
        }
    }

    // ==================== 5. 加密归档安全验证（禁用落盘时不泄露明文条目名与密码） ====================

    private static void testEncryptedSecurityAndPasswordInvalidation() throws Exception {
        File encZip = new File(root, "secret.zip");
        char[] password = "S3cr3t!Password#2026".toCharArray();
        String secretEntryName = "top-secret-payroll-2026.txt";
        try (ZipFile zf = new ZipFile(encZip, password)) {
            ZipParameters params = new ZipParameters();
            params.setFileNameInZip("private/" + secretEntryName);
            params.setCompressionMethod(CompressionMethod.DEFLATE);
            params.setCompressionLevel(CompressionLevel.NORMAL);
            params.setEncryptFiles(true);
            params.setEncryptionMethod(EncryptionMethod.AES);
            params.setAesKeyStrength(AesKeyStrength.KEY_STRENGTH_256);
            params.setAesVersion(AesVersion.TWO);
            zf.addStream(new ByteArrayInputStream("confidential".getBytes(StandardCharsets.UTF_8)), params);
        }

        // 5a. 默认模式（cacheEncryptedArchives = false）：绝不将加密归档的条目名落盘到 SQLite
        File dbSecure = new File(root, "db5-secure/index.db");
        SqliteProcessBackend secureBackend = new SqliteProcessBackend(dbSecure);
        ArchiveIndexStore secureStore = ArchiveIndexStore.createForTesting(
                secureBackend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 0L, false);
        ArchiveVfs.setIndexStore(secureStore);
        try {
            ArchiveVfs.rememberPassword(encZip, password);
            ManagerStore.Node rootNode = zipRootNode(encZip);
            List<ManagerStore.Node> items = ArchiveVfs.listVirtualDirectory(rootNode);
            check(items.size() == 1 && "private".equals(items.get(0).name), "加密包仍可正常浏览");
            check(secureStore.archiveCount() == 0, "禁用加密落盘缓存时 SQLite 不保存加密归档行");

            // 扫描磁盘上的数据库文件字节，确认既无明文条目名也无明文密码
            byte[] rawDb = readAllDbBytes(dbSecure.getParentFile());
            String rawText = new String(rawDb, StandardCharsets.ISO_8859_1);
            check(!rawText.contains(secretEntryName) && !rawText.contains("private"),
                    "禁用加密缓存时磁盘 SQLite 文件不含任何明文加密条目名");
            check(!rawText.contains("S3cr3t!Password#2026"),
                    "磁盘 SQLite 文件绝不含明文密码");
        } finally {
            ArchiveVfs.clearPasswords();
            secureStore.close();
        }

        // 5b. 启用加密缓存模式：也绝不存储明文密码，且密码变更/清除会立即失效缓存
        File dbOptIn = new File(root, "db5-optin/index.db");
        SqliteProcessBackend optInBackend = new SqliteProcessBackend(dbOptIn);
        ArchiveIndexStore optInStore = ArchiveIndexStore.createForTesting(
                optInBackend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 0L, true);
        ArchiveVfs.setIndexStore(optInStore);
        try {
            ArchiveVfs.rememberPassword(encZip, password);
            ArchiveVfs.resetFullScanCount();
            ManagerStore.Node rootNode = zipRootNode(encZip);
            ArchiveVfs.listVirtualDirectory(rootNode);
            check(optInStore.archiveCount() == 1, "显式启用加密缓存时写入 1 条索引");

            byte[] rawDb = readAllDbBytes(dbOptIn.getParentFile());
            String rawText = new String(rawDb, StandardCharsets.ISO_8859_1);
            check(!rawText.contains("S3cr3t!Password#2026"), "即使启用加密缓存，磁盘也绝不存储明文密码");

            // 密码变更应立即失效旧索引
            ArchiveVfs.rememberPassword(encZip, "AnotherPassword".toCharArray());
            check(optInStore.archiveCount() == 0, "rememberPassword 变更密码后立即失效对应索引");

            // 重新缓存后调用 clearPasswords 应清除带密码指纹的索引
            ArchiveVfs.rememberPassword(encZip, password);
            ArchiveVfs.listVirtualDirectory(rootNode);
            check(optInStore.archiveCount() == 1, "重新缓存加密归档成功");
            ArchiveVfs.clearPasswords();
            check(optInStore.archiveCount() == 0, "clearPasswords 清除全部带密码指纹的缓存行");
        } finally {
            ArchiveVfs.clearPasswords();
            optInStore.close();
        }
    }

    // ==================== 6. 配额上限与 LRU 淘汰 + VACUUM 验证 ====================

    private static void testQuotaAndLruEviction() throws Exception {
        // 6a. 按归档数量上限验证 LRU 顺序淘汰（保留最近访问的 0 号，淘汰最久未用的 1、2 号）
        File dbCountFile = new File(root, "db6-lru/index.db");
        SqliteProcessBackend countBackend = new SqliteProcessBackend(dbCountFile);
        int maxArchives = 3;
        ArchiveIndexStore lruStore = ArchiveIndexStore.createForTesting(
                countBackend, 4L * 1024 * 1024, maxArchives, 0L, false);
        ArchiveVfs.setIndexStore(lruStore);

        File[] zips = new File[5];
        for (int i = 0; i < 5; i++) {
            zips[i] = new File(root, "quota-" + i + ".zip");
            try (ZipFile zf = new ZipFile(zips[i])) {
                for (int j = 0; j < 80; j++) {
                    addTextEntry(zf, "folder_" + (j % 4) + "/item_" + j + "_padding_name.txt", "x");
                }
            }
        }

        try {
            for (int i = 0; i < 3; i++) {
                ArchiveVfs.listVirtualDirectory(zipRootNode(zips[i]));
                Thread.sleep(15L);
            }
            check(lruStore.archiveCount() == 3, "写入 3 个归档后计数为 3，实际 " + lruStore.archiveCount());

            // 访问 0 号使其成为最近使用（1 号变为最久未用）
            ArchiveVfs.listVirtualDirectory(zipRootNode(zips[0]));
            Thread.sleep(15L);

            // 写入 3 号与 4 号，触发 LRU 淘汰（1 号和 2 号应被淘汰，0 号保留）
            ArchiveVfs.listVirtualDirectory(zipRootNode(zips[3]));
            Thread.sleep(15L);
            ArchiveVfs.listVirtualDirectory(zipRootNode(zips[4]));

            int remaining = lruStore.archiveCount();
            check(remaining <= maxArchives, "配额淘汰后归档数 <= " + maxArchives + "，实际 " + remaining);

            ArchiveVfs.resetFullScanCount();
            ArchiveVfs.listVirtualDirectory(zipRootNode(zips[0]));
            check(ArchiveVfs.fullScanCount() == 0, "最近访问的 0 号归档应留在缓存中（LRU 保留）");
            ArchiveVfs.listVirtualDirectory(zipRootNode(zips[1]));
            check(ArchiveVfs.fullScanCount() == 1, "最久未用的 1 号归档已被淘汰，重新打开需扫描");
        } finally {
            lruStore.close();
        }

        // 6b. 按磁盘字节配额上限验证自动淘汰与 VACUUM 空间回收
        File dbBytesFile = new File(root, "db6-bytes/index.db");
        SqliteProcessBackend bytesBackend = new SqliteProcessBackend(dbBytesFile);
        long maxBytes = 128L * 1024; // 128 KiB
        ArchiveIndexStore bytesStore = ArchiveIndexStore.createForTesting(
                bytesBackend, maxBytes, 100, 0L, false);
        ArchiveVfs.setIndexStore(bytesStore);
        try {
            for (int i = 0; i < 5; i++) {
                ArchiveVfs.listVirtualDirectory(zipRootNode(zips[i]));
                Thread.sleep(10L);
            }
            long dbSize = bytesStore.storageSizeBytes();
            int countAfterBytesEvict = bytesStore.archiveCount();
            check(countAfterBytesEvict < 5, "超出字节配额后应触发 LRU 淘汰，剩余 " + countAfterBytesEvict);
            check(dbSize <= maxBytes, "VACUUM 回收后数据库大小 <= " + maxBytes + " B，实际 " + dbSize + " B");
        } finally {
            bytesStore.close();
        }
    }

    // ==================== 7. 2,000 条目 ZIP & .tar.gz 前后性能与堆内存基准 ====================

    private static void testBenchmarkZipAndTarGz() throws Exception {
        final int folders = 20;
        final int filesPerFolder = 100; // 20 * 100 = 2,000 entries

        File benchZip = new File(root, "bench-2000.zip");
        try (ZipFile zf = new ZipFile(benchZip)) {
            StringBuilder prefix = new StringBuilder();
            for (int d = 0; d < folders; d++) {
                prefix.append(String.format("d%02d/", d));
                for (int f = 0; f < filesPerFolder; f++) {
                    addTextEntry(zf, prefix + "f" + f + ".txt", "data-" + d + "-" + f);
                }
            }
        }

        File benchTarGz = new File(root, "bench-2000.tar.gz");
        List<TarSpec> tarSpecs = new ArrayList<>(folders * filesPerFolder);
        StringBuilder tarPrefix = new StringBuilder();
        for (int d = 0; d < folders; d++) {
            tarPrefix.append(String.format("d%02d/", d));
            for (int f = 0; f < filesPerFolder; f++) {
                tarSpecs.add(TarSpec.file(tarPrefix + "f" + f + ".txt", "data-" + d + "-" + f));
            }
        }
        writeTarGz(benchTarGz, tarSpecs);

        File dbFile = new File(root, "db7-bench/index.db");
        SqliteProcessBackend sqliteBackend = new SqliteProcessBackend(dbFile);
        ArchiveIndexStore sqliteStore = ArchiveIndexStore.createForTesting(
                sqliteBackend, ArchiveIndexStore.DEFAULT_MAX_BYTES, ArchiveIndexStore.DEFAULT_MAX_ARCHIVES, 1000L, false);

        try {
            // --- ZIP 基准 ---
            ArchiveVfs.setIndexStore(null);
            ArchiveVfs.resetFullScanCount();
            long zipUncachedHeapBefore = usedHeapBytes();
            long t0 = System.nanoTime();
            int zipUncachedCount = traverseNestedAndSearchZip(zipRootNode(benchZip), null);
            long zipUncachedMs = (System.nanoTime() - t0) / 1_000_000L;
            long zipUncachedHeapDelta = Math.max(0L, usedHeapBytes() - zipUncachedHeapBefore);
            long zipUncachedScans = ArchiveVfs.fullScanCount();

            ArchiveVfs.setIndexStore(sqliteStore);
            ArchiveVfs.resetFullScanCount();
            long zipColdHeapBefore = usedHeapBytes();
            long t1 = System.nanoTime();
            int zipColdCount = traverseNestedAndSearchZip(zipRootNode(benchZip), sqliteStore);
            long zipColdMs = (System.nanoTime() - t1) / 1_000_000L;
            long zipColdHeapDelta = Math.max(0L, usedHeapBytes() - zipColdHeapBefore);
            long zipColdScans = ArchiveVfs.fullScanCount();

            ArchiveVfs.resetFullScanCount();
            long zipWarmHeapBefore = usedHeapBytes();
            long t2 = System.nanoTime();
            int zipWarmCount = traverseNestedAndSearchZip(zipRootNode(benchZip), sqliteStore);
            long zipWarmMs = (System.nanoTime() - t2) / 1_000_000L;
            long zipWarmHeapDelta = Math.max(0L, usedHeapBytes() - zipWarmHeapBefore);
            long zipWarmScans = ArchiveVfs.fullScanCount();

            check(zipUncachedCount == 2000 && zipColdCount == 2000 && zipWarmCount == 2000,
                    "ZIP 递归搜索命中数一致（2000）：uncached=" + zipUncachedCount
                            + " cold=" + zipColdCount + " warm=" + zipWarmCount);
            check(zipUncachedScans == folders + 1,
                    "未缓存 ZIP 递归遍历 20 层应扫描 21 次，实际 " + zipUncachedScans);
            check(zipColdScans == 1, "SQLite 索引 ZIP 冷挂载+遍历 20 层应只扫描 1 次，实际 " + zipColdScans);
            check(zipWarmScans == 0, "SQLite 索引 ZIP 热打开+遍历 20 层应扫描 0 次，实际 " + zipWarmScans);

            // --- .tar.gz 基准（含非 ZIP 挂载 probe） ---
            ArchiveVfs.resetFullScanCount();
            long tarUncachedHeapBefore = usedHeapBytes();
            long t3 = System.nanoTime();
            // 未缓存非 ZIP：先 probe 一次，再遍历 20 层（共 D + 2 = 22 次全流解压扫描）
            listTarGzWithCache(libarchiveRootNode(benchTarGz), null);
            int tarUncachedCount = traverseNestedAndSearchTarGz(libarchiveRootNode(benchTarGz), null);
            long tarUncachedMs = (System.nanoTime() - t3) / 1_000_000L;
            long tarUncachedHeapDelta = Math.max(0L, usedHeapBytes() - tarUncachedHeapBefore);
            long tarUncachedScans = ArchiveVfs.fullScanCount();

            ArchiveVfs.resetFullScanCount();
            long tarColdHeapBefore = usedHeapBytes();
            long t4 = System.nanoTime();
            listTarGzWithCache(libarchiveRootNode(benchTarGz), sqliteStore); // mount probe
            int tarColdCount = traverseNestedAndSearchTarGz(libarchiveRootNode(benchTarGz), sqliteStore);
            long tarColdMs = (System.nanoTime() - t4) / 1_000_000L;
            long tarColdHeapDelta = Math.max(0L, usedHeapBytes() - tarColdHeapBefore);
            long tarColdScans = ArchiveVfs.fullScanCount();

            ArchiveVfs.resetFullScanCount();
            long tarWarmHeapBefore = usedHeapBytes();
            long t5 = System.nanoTime();
            listTarGzWithCache(libarchiveRootNode(benchTarGz), sqliteStore); // warm mount probe
            int tarWarmCount = traverseNestedAndSearchTarGz(libarchiveRootNode(benchTarGz), sqliteStore);
            long tarWarmMs = (System.nanoTime() - t5) / 1_000_000L;
            long tarWarmHeapDelta = Math.max(0L, usedHeapBytes() - tarWarmHeapBefore);
            long tarWarmScans = ArchiveVfs.fullScanCount();

            check(tarUncachedCount == 2000 && tarColdCount == 2000 && tarWarmCount == 2000,
                    "tar.gz 递归搜索命中数一致（2000）：uncached=" + tarUncachedCount
                            + " cold=" + tarColdCount + " warm=" + tarWarmCount);
            check(tarUncachedScans == folders + 2,
                    "未缓存 tar.gz（含 probe）应扫描 22 次，实际 " + tarUncachedScans);
            check(tarColdScans == 1, "SQLite 索引 tar.gz 冷挂载+遍历 20 层应只扫描 1 次，实际 " + tarColdScans);
            check(tarWarmScans == 0, "SQLite 索引 tar.gz 热打开+遍历 20 层应扫描 0 次，实际 " + tarWarmScans);

            System.out.println("=== Benchmark Summary (2,000 entries, 20 nested folders) ===");
            System.out.printf("ZIP    | uncached: scans=%2d, time=%4dms, heapDelta=%6d KiB%n",
                    zipUncachedScans, zipUncachedMs, zipUncachedHeapDelta / 1024);
            System.out.printf("ZIP    | cold-db : scans=%2d, time=%4dms, heapDelta=%6d KiB%n",
                    zipColdScans, zipColdMs, zipColdHeapDelta / 1024);
            System.out.printf("ZIP    | warm-db : scans=%2d, time=%4dms, heapDelta=%6d KiB%n",
                    zipWarmScans, zipWarmMs, zipWarmHeapDelta / 1024);
            System.out.printf("TAR.GZ | uncached: scans=%2d, time=%4dms, heapDelta=%6d KiB%n",
                    tarUncachedScans, tarUncachedMs, tarUncachedHeapDelta / 1024);
            System.out.printf("TAR.GZ | cold-db : scans=%2d, time=%4dms, heapDelta=%6d KiB%n",
                    tarColdScans, tarColdMs, tarColdHeapDelta / 1024);
            System.out.printf("TAR.GZ | warm-db : scans=%2d, time=%4dms, heapDelta=%6d KiB%n",
                    tarWarmScans, tarWarmMs, tarWarmHeapDelta / 1024);
        } finally {
            sqliteStore.close();
        }
    }

    private static int traverseNestedAndSearchZip(ManagerStore.Node dir, ArchiveIndexStore store) throws IOException {
        List<ManagerStore.Node> children = ArchiveVfs.listVirtualDirectory(dir, store);
        int files = 0;
        for (ManagerStore.Node c : children) {
            if (c.directory) {
                files += traverseNestedAndSearchZip(c, store);
            } else {
                files++;
            }
        }
        return files;
    }

    private static int traverseNestedAndSearchTarGz(ManagerStore.Node dir, ArchiveIndexStore store) throws IOException {
        List<ManagerStore.Node> children = listTarGzWithCache(dir, store);
        int files = 0;
        for (ManagerStore.Node c : children) {
            if (c.directory) {
                files += traverseNestedAndSearchTarGz(c, store);
            } else {
                files++;
            }
        }
        return files;
    }

    private static List<ManagerStore.Node> listTarGzWithCache(ManagerStore.Node dir, ArchiveIndexStore store)
            throws IOException {
        if (store != null) {
            List<ManagerStore.Node> cached = store.queryNodes(dir, ArchiveVfs.rememberedPassword(dir.archive));
            if (cached != null) return cached;
        }
        return ArchiveVfs.listArchiveStream(dir, new TarGzArchiveReader(dir.archive), store);
    }

    // ==================== 辅助工具 ====================

    private static ManagerStore.Node zipRootNode(File zipFile) {
        ManagerStore.Node n = new ManagerStore.Node();
        n.archive = zipFile;
        n.archiveWritable = true;
        n.archiveLibarchive = false;
        n.directory = true;
        n.entry = "";
        n.rawArchiveEntry = "";
        n.name = zipFile.getName();
        return n;
    }

    private static ManagerStore.Node libarchiveRootNode(File arcFile) {
        ManagerStore.Node n = new ManagerStore.Node();
        n.archive = arcFile;
        n.archiveWritable = false;
        n.archiveLibarchive = true;
        n.directory = true;
        n.entry = "";
        n.rawArchiveEntry = "";
        n.name = arcFile.getName();
        return n;
    }

    private static void addTextEntry(ZipFile zf, String path, String content) throws IOException {
        ZipParameters params = new ZipParameters();
        params.setFileNameInZip(path);
        params.setCompressionMethod(CompressionMethod.DEFLATE);
        params.setCompressionLevel(CompressionLevel.FASTEST);
        zf.addStream(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), params);
    }

    private static void addDirEntry(ZipFile zf, String dirPath) throws IOException {
        ZipParameters params = new ZipParameters();
        params.setFileNameInZip(dirPath.endsWith("/") ? dirPath : dirPath + "/");
        params.setCompressionMethod(CompressionMethod.STORE);
        zf.addStream(new ByteArrayInputStream(new byte[0]), params);
    }

    private static Map<String, ManagerStore.Node> indexByName(List<ManagerStore.Node> nodes) {
        Map<String, ManagerStore.Node> map = new LinkedHashMap<>();
        for (ManagerStore.Node n : nodes) map.put(n.name, n);
        return map;
    }

    private static boolean sameNodeSet(List<ManagerStore.Node> a, List<ManagerStore.Node> b) {
        if (a.size() != b.size()) return false;
        Map<String, ManagerStore.Node> ma = indexByName(a);
        for (ManagerStore.Node nb : b) {
            ManagerStore.Node na = ma.get(nb.name);
            if (na == null) return false;
            if (na.directory != nb.directory || na.size != nb.size || na.childCount != nb.childCount
                    || !String.valueOf(na.entry).equals(String.valueOf(nb.entry))
                    || !String.valueOf(na.rawArchiveEntry).equals(String.valueOf(nb.rawArchiveEntry))) {
                return false;
            }
        }
        return true;
    }

    private static long usedHeapBytes() {
        System.gc();
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private static byte[] readAllDbBytes(File dir) throws IOException {
        if (dir == null || !dir.isDirectory()) return new byte[0];
        File[] files = dir.listFiles();
        if (files == null) return new byte[0];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (File f : files) {
            if (f.isFile()) out.write(Files.readAllBytes(f.toPath()));
        }
        return out.toByteArray();
    }

    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) failures.add(label);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    // ==================== 纯 Java TAR.GZ 读写器（用于测试与基准） ====================

    private static final class TarSpec {
        final String path;
        final byte typeFlag; // '0' file, '5' dir, '2' symlink, '1' hardlink
        final byte[] data;
        final String linkTarget;

        TarSpec(String path, byte typeFlag, byte[] data, String linkTarget) {
            this.path = path;
            this.typeFlag = typeFlag;
            this.data = data;
            this.linkTarget = linkTarget;
        }

        static TarSpec file(String path, String content) {
            return new TarSpec(path, (byte) '0', content.getBytes(StandardCharsets.UTF_8), "");
        }

        static TarSpec dir(String path) {
            return new TarSpec(path, (byte) '5', new byte[0], "");
        }

        static TarSpec symlink(String path, String target) {
            return new TarSpec(path, (byte) '2', new byte[0], target);
        }

        static TarSpec hardlink(String path, String target) {
            return new TarSpec(path, (byte) '1', new byte[0], target);
        }
    }

    private static void writeTarGz(File outFile, List<TarSpec> specs) throws IOException {
        try (OutputStream fos = new BufferedOutputStream(new FileOutputStream(outFile));
             GZIPOutputStream gzos = new GZIPOutputStream(fos)) {
            byte[] pad = new byte[512];
            for (TarSpec spec : specs) {
                byte[] header = new byte[512];
                byte[] nameBytes = spec.path.getBytes(StandardCharsets.UTF_8);
                if (nameBytes.length > 100) {
                    // Split into ustar prefix (155) + name (100)
                    int split = spec.path.lastIndexOf('/');
                    String pfx = split > 0 ? spec.path.substring(0, split) : "";
                    String nm = split > 0 ? spec.path.substring(split + 1) : spec.path;
                    byte[] nmB = nm.getBytes(StandardCharsets.UTF_8);
                    byte[] pfB = pfx.getBytes(StandardCharsets.UTF_8);
                    System.arraycopy(nmB, 0, header, 0, Math.min(nmB.length, 100));
                    System.arraycopy(pfB, 0, header, 345, Math.min(pfB.length, 155));
                } else {
                    System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
                }
                writeOctal(header, 100, 8, spec.typeFlag == '5' ? 0755 : 0644);
                writeOctal(header, 108, 8, 0);
                writeOctal(header, 116, 8, 0);
                writeOctal(header, 124, 12, spec.data.length);
                writeOctal(header, 136, 12, 1700000000L);
                Arrays.fill(header, 148, 156, (byte) ' ');
                header[156] = spec.typeFlag;
                if (!spec.linkTarget.isEmpty()) {
                    byte[] lb = spec.linkTarget.getBytes(StandardCharsets.UTF_8);
                    System.arraycopy(lb, 0, header, 157, Math.min(lb.length, 100));
                }
                System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
                header[263] = '0';
                header[264] = '0';
                long sum = 0;
                for (byte b : header) sum += (b & 0xFF);
                writeOctal(header, 148, 7, sum);
                header[155] = ' ';
                gzos.write(header);
                if (spec.data.length > 0) {
                    gzos.write(spec.data);
                    int rem = spec.data.length % 512;
                    if (rem != 0) gzos.write(pad, 0, 512 - rem);
                }
            }
            gzos.write(pad);
            gzos.write(pad);
        }
    }

    private static void writeOctal(byte[] buf, int off, int len, long value) {
        String s = Long.toOctalString(value);
        int start = off + len - 1 - s.length();
        Arrays.fill(buf, off, off + len - 1, (byte) '0');
        for (int i = 0; i < s.length(); i++) {
            buf[start + i] = (byte) s.charAt(i);
        }
        buf[off + len - 1] = 0;
    }

    private static final class TarGzArchiveReader implements ArchiveReader {
        private final InputStream in;
        private long pendingSkip;

        TarGzArchiveReader(File file) throws IOException {
            this.in = new BufferedInputStream(new GZIPInputStream(new FileInputStream(file)));
        }

        @Override public String formatName() { return "POSIX tar (gzip)"; }

        @Override public Entry next() throws IOException {
            byte[] header = new byte[512];
            int read = readFully(in, header);
            if (read < 512) return null;
            boolean allZero = true;
            for (byte b : header) {
                if (b != 0) { allZero = false; break; }
            }
            if (allZero) return null;
            String name = readNullTerminated(header, 0, 100);
            String prefix = readNullTerminated(header, 345, 155);
            String fullPath = prefix.isEmpty() ? name : (prefix + "/" + name);
            long size = parseOctal(header, 124, 12);
            byte typeFlag = header[156];
            long padded = ((size + 511L) / 512L) * 512L;
            pendingSkip = padded;
            return new Entry() {
                @Override public String pathname() { return fullPath; }
                @Override public boolean isDirectory() { return typeFlag == '5'; }
                @Override public boolean isSymlink() { return typeFlag == '2'; }
                @Override public boolean isHardlink() { return typeFlag == '1'; }
                @Override public long size() { return size; }
                @Override public boolean isEncrypted() { return false; }
            };
        }

        @Override public int readData(ByteBuffer buffer) { return 0; }

        @Override public void skipEntryData() throws IOException {
            long rem = pendingSkip;
            pendingSkip = 0;
            while (rem > 0) {
                long skipped = in.skip(rem);
                if (skipped <= 0) {
                    if (in.read() < 0) break;
                    rem--;
                } else {
                    rem -= skipped;
                }
            }
        }

        @Override public void close() {
            try { in.close(); } catch (IOException ignored) {}
        }

        private static int readFully(InputStream in, byte[] buf) throws IOException {
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return off;
        }

        private static String readNullTerminated(byte[] buf, int off, int maxLen) {
            int end = off;
            while (end < off + maxLen && buf[end] != 0) end++;
            return new String(buf, off, end - off, StandardCharsets.UTF_8);
        }

        private static long parseOctal(byte[] buf, int off, int len) {
            String s = new String(buf, off, len, StandardCharsets.US_ASCII).trim();
            int nul = s.indexOf('\0');
            if (nul >= 0) s = s.substring(0, nul).trim();
            if (s.isEmpty()) return 0L;
            return Long.parseLong(s, 8);
        }
    }

    // ==================== 真实 SQLite 磁盘后端（通过 python3 sqlite3 执行完全一致的 DDL 与 SQL） ====================

    private static final class SqliteProcessBackend implements ArchiveIndexStore.Backend {
        private static final String PY_WORKER =
                "import sys, os, json, sqlite3\n"
                + "db_path = sys.argv[1]\n"
                + "os.makedirs(os.path.dirname(db_path), exist_ok=True)\n"
                + "conn = sqlite3.connect(db_path, isolation_level=None)\n"
                + "conn.execute('PRAGMA foreign_keys = ON')\n"
                + "conn.execute('PRAGMA journal_mode = WAL')\n"
                + "conn.execute(sys.argv[2])\n"
                + "conn.execute(sys.argv[3])\n"
                + "conn.execute(sys.argv[4])\n"
                + "conn.execute(sys.argv[5])\n"
                + "def db_size():\n"
                + "    d = os.path.dirname(db_path)\n"
                + "    return sum(os.path.getsize(os.path.join(d, f)) for f in os.listdir(d) if os.path.isfile(os.path.join(d, f)))\n"
                + "def delete_path(path):\n"
                + "    r = conn.execute('SELECT id FROM archives WHERE canonical_path = ?', (path,)).fetchone()\n"
                + "    if r:\n"
                + "        conn.execute('DELETE FROM entries WHERE archive_id = ?', (r[0],))\n"
                + "        conn.execute('DELETE FROM archives WHERE id = ?', (r[0],))\n"
                + "for line in sys.stdin:\n"
                + "    req = json.loads(line)\n"
                + "    op = req['op']\n"
                + "    if op == 'query':\n"
                + "        r = conn.execute('SELECT id, mtime, size, password_fingerprint, last_access_ms FROM archives WHERE canonical_path = ?', (req['path'],)).fetchone()\n"
                + "        if not r:\n"
                + "            print(json.dumps({'hit': False}), flush=True); continue\n"
                + "        if r[1] != req['mtime'] or r[2] != req['size'] or r[3] != req['fp']:\n"
                + "            conn.execute('BEGIN')\n"
                + "            delete_path(req['path'])\n"
                + "            conn.execute('COMMIT')\n"
                + "            print(json.dumps({'hit': False}), flush=True); continue\n"
                + "        rows = conn.execute('SELECT parent_prefix, name, entry_path, raw_entry, is_dir, size, compressed_size, modified, encrypted, child_count FROM entries WHERE archive_id = ? AND parent_prefix = ?', (r[0], req['prefix'])).fetchall()\n"
                + "        if req['now'] - r[4] >= req['touch']:\n"
                + "            conn.execute('UPDATE archives SET last_access_ms = ? WHERE id = ?', (req['now'], r[0]))\n"
                + "        print(json.dumps({'hit': True, 'rows': rows}), flush=True)\n"
                + "    elif op == 'replace':\n"
                + "        conn.execute('BEGIN')\n"
                + "        delete_path(req['path'])\n"
                + "        cur = conn.execute('INSERT INTO archives(canonical_path, mtime, size, password_fingerprint, last_access_ms, entry_count) VALUES (?,?,?,?,?,?)', (req['path'], req['mtime'], req['size'], req['fp'], req['now'], len(req['entries'])))\n"
                + "        aid = cur.lastrowid\n"
                + "        if req['entries']:\n"
                + "            conn.executemany('INSERT OR REPLACE INTO entries(archive_id, parent_prefix, name, entry_path, raw_entry, is_dir, size, compressed_size, modified, encrypted, child_count) VALUES (?,?,?,?,?,?,?,?,?,?,?)', [(aid, *e) for e in req['entries']])\n"
                + "        conn.execute('COMMIT')\n"
                + "        deleted = False\n"
                + "        while True:\n"
                + "            cnt = conn.execute('SELECT COUNT(*) FROM archives').fetchone()[0]\n"
                + "            if (cnt <= req['maxArchives'] and db_size() <= req['maxBytes']) or cnt <= 1:\n"
                + "                break\n"
                + "            v = conn.execute('SELECT id FROM archives WHERE id != ? ORDER BY last_access_ms ASC, id ASC LIMIT 1', (aid,)).fetchone()\n"
                + "            if not v: break\n"
                + "            conn.execute('BEGIN')\n"
                + "            conn.execute('DELETE FROM entries WHERE archive_id = ?', (v[0],))\n"
                + "            conn.execute('DELETE FROM archives WHERE id = ?', (v[0],))\n"
                + "            conn.execute('COMMIT')\n"
                + "            deleted = True\n"
                + "        if deleted:\n"
                + "            conn.execute('VACUUM')\n"
                + "            conn.execute('PRAGMA wal_checkpoint(TRUNCATE)')\n"
                + "        print(json.dumps({'ok': True}), flush=True)\n"
                + "    elif op == 'invalidate':\n"
                + "        conn.execute('BEGIN')\n"
                + "        delete_path(req['path'])\n"
                + "        conn.execute('COMMIT')\n"
                + "        print(json.dumps({'ok': True}), flush=True)\n"
                + "    elif op == 'invalidate_pw':\n"
                + "        conn.execute('BEGIN')\n"
                + "        conn.execute(\"DELETE FROM entries WHERE archive_id IN (SELECT id FROM archives WHERE password_fingerprint != '')\")\n"
                + "        conn.execute(\"DELETE FROM archives WHERE password_fingerprint != ''\")\n"
                + "        conn.execute('COMMIT')\n"
                + "        print(json.dumps({'ok': True}), flush=True)\n"
                + "    elif op == 'count':\n"
                + "        cnt = conn.execute('SELECT COUNT(*) FROM archives').fetchone()[0]\n"
                + "        print(json.dumps({'count': cnt}), flush=True)\n"
                + "    elif op == 'quit':\n"
                + "        conn.close()\n"
                + "        print(json.dumps({'ok': True}), flush=True)\n"
                + "        break\n";

        private final File dbFile;
        private Process proc;
        private BufferedWriter out;
        private BufferedReader in;

        SqliteProcessBackend(File dbFile) {
            this.dbFile = dbFile;
        }

        private static volatile String resolvedPythonExecutable;

        private static String resolvePythonExecutable() throws IOException {
            String cached = resolvedPythonExecutable;
            if (cached != null) return cached;
            String osName = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
            String[] candidates = osName.contains("win")
                    ? new String[]{"python", "python3"}
                    : new String[]{"python3", "python"};
            for (String candidate : candidates) {
                try {
                    Process p = new ProcessBuilder(candidate, "-c", "import sqlite3; print('ok')")
                            .redirectErrorStream(true)
                            .start();
                    boolean finished = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                    if (finished && p.exitValue() == 0) {
                        resolvedPythonExecutable = candidate;
                        return candidate;
                    }
                    p.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
            throw new IOException("Could not locate a working python3/python executable with sqlite3");
        }

        private synchronized void ensureStarted() throws IOException {
            if (proc != null && proc.isAlive()) return;
            ProcessBuilder pb = new ProcessBuilder(
                    resolvePythonExecutable(), "-c", PY_WORKER,
                    dbFile.getAbsolutePath(),
                    ArchiveIndexStore.SQL_CREATE_ARCHIVES,
                    ArchiveIndexStore.SQL_CREATE_ENTRIES,
                    ArchiveIndexStore.SQL_CREATE_ENTRIES_INDEX,
                    ArchiveIndexStore.SQL_CREATE_ARCHIVES_LRU_INDEX);
            pb.environment().put("PYTHONUTF8", "1");
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            pb.redirectErrorStream(true);
            proc = pb.start();
            out = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
            in = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
        }

        private synchronized String rpc(String jsonLine) throws IOException {
            ensureStarted();
            out.write(jsonLine);
            out.write('\n');
            out.flush();
            String resp = in.readLine();
            if (resp == null) throw new IOException("SQLite worker exited unexpectedly");
            return resp;
        }

        @Override
        public List<ArchiveIndexStore.IndexedEntry> queryChildren(
                ArchiveIndexStore.ArchiveKey key, String parentPrefix, long nowMs, long touchIntervalMs)
                throws Exception {
            String req = "{\"op\":\"query\",\"path\":" + jstr(key.canonicalPath)
                    + ",\"mtime\":" + key.mtime + ",\"size\":" + key.size
                    + ",\"fp\":" + jstr(key.passwordFingerprint)
                    + ",\"prefix\":" + jstr(parentPrefix)
                    + ",\"now\":" + nowMs + ",\"touch\":" + touchIntervalMs + "}";
            String resp = rpc(req);
            if (resp.contains("\"hit\": false") || resp.contains("\"hit\":false")) return null;
            return parseRows(resp);
        }

        @Override
        public void replaceArchive(
                ArchiveIndexStore.ArchiveKey key, List<ArchiveIndexStore.IndexedEntry> entries,
                long nowMs, long maxBytes, int maxArchives) throws Exception {
            StringBuilder sb = new StringBuilder(entries.size() * 96 + 256);
            sb.append("{\"op\":\"replace\",\"path\":").append(jstr(key.canonicalPath))
                    .append(",\"mtime\":").append(key.mtime)
                    .append(",\"size\":").append(key.size)
                    .append(",\"fp\":").append(jstr(key.passwordFingerprint))
                    .append(",\"now\":").append(nowMs)
                    .append(",\"maxBytes\":").append(maxBytes)
                    .append(",\"maxArchives\":").append(maxArchives)
                    .append(",\"entries\":[");
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) sb.append(',');
                ArchiveIndexStore.IndexedEntry e = entries.get(i);
                sb.append('[').append(jstr(e.parentPrefix)).append(',')
                        .append(jstr(e.name)).append(',')
                        .append(jstr(e.entryPath)).append(',')
                        .append(jstr(e.rawEntry)).append(',')
                        .append(e.directory ? 1 : 0).append(',')
                        .append(e.size).append(',')
                        .append(e.compressedSize).append(',')
                        .append(e.modified).append(',')
                        .append(e.encrypted ? 1 : 0).append(',')
                        .append(e.childCount).append(']');
            }
            sb.append("]}");
            rpc(sb.toString());
        }

        @Override
        public void invalidatePath(String canonicalPath) throws Exception {
            if (proc == null && !dbFile.exists()) return;
            rpc("{\"op\":\"invalidate\",\"path\":" + jstr(canonicalPath) + "}");
        }

        @Override
        public void invalidatePasswordProtected() throws Exception {
            if (proc == null && !dbFile.exists()) return;
            rpc("{\"op\":\"invalidate_pw\"}");
        }

        @Override
        public synchronized void clearAll() {
            close();
            File dir = dbFile.getParentFile();
            if (dir != null && dir.isDirectory()) {
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) f.delete();
                }
            }
        }

        @Override
        public long storageSizeBytes() {
            File dir = dbFile.getParentFile();
            if (dir == null || !dir.isDirectory()) return 0L;
            long total = 0L;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile()) total += f.length();
                }
            }
            return total;
        }

        @Override
        public int archiveCount() throws Exception {
            if (proc == null && !dbFile.exists()) return 0;
            String resp = rpc("{\"op\":\"count\"}");
            int idx = resp.indexOf("\"count\":");
            if (idx < 0) return 0;
            String tail = resp.substring(idx + 8).replaceAll("[^0-9]", "");
            return tail.isEmpty() ? 0 : Integer.parseInt(tail);
        }

        @Override
        public synchronized void close() {
            if (proc != null) {
                try {
                    if (proc.isAlive()) {
                        out.write("{\"op\":\"quit\"}\n");
                        out.flush();
                        in.readLine();
                    }
                } catch (Exception ignored) {
                } finally {
                    proc.destroyForcibly();
                    try {
                        proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    proc = null;
                    out = null;
                    in = null;
                }
            }
        }

        private static String jstr(String s) {
            if (s == null) return "\"\"";
            StringBuilder sb = new StringBuilder(s.length() + 2);
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
            sb.append('"');
            return sb.toString();
        }

        private static List<ArchiveIndexStore.IndexedEntry> parseRows(String json) {
            int start = json.indexOf("\"rows\":");
            if (start < 0) return Collections.emptyList();
            int pos = json.indexOf('[', start);
            if (pos < 0) return Collections.emptyList();
            pos++; // enter outer array
            List<ArchiveIndexStore.IndexedEntry> out = new ArrayList<>();
            int len = json.length();
            while (pos < len) {
                while (pos < len && (json.charAt(pos) == ' ' || json.charAt(pos) == ',')) pos++;
                if (pos >= len || json.charAt(pos) == ']') break;
                if (json.charAt(pos) != '[') break;
                pos++; // enter row array
                Object[] cols = new Object[10];
                for (int c = 0; c < 10; c++) {
                    while (pos < len && (json.charAt(pos) == ' ' || json.charAt(pos) == ',')) pos++;
                    if (json.charAt(pos) == '"') {
                        int[] nextPos = new int[1];
                        cols[c] = parseJsonString(json, pos, nextPos);
                        pos = nextPos[0];
                    } else {
                        int numStart = pos;
                        while (pos < len && json.charAt(pos) != ',' && json.charAt(pos) != ']') pos++;
                        cols[c] = Long.parseLong(json.substring(numStart, pos).trim());
                    }
                }
                while (pos < len && json.charAt(pos) != ']') pos++;
                if (pos < len) pos++; // exit row array
                out.add(new ArchiveIndexStore.IndexedEntry(
                        (String) cols[0],
                        (String) cols[1],
                        (String) cols[2],
                        (String) cols[3],
                        ((Long) cols[4]) != 0L,
                        (Long) cols[5],
                        (Long) cols[6],
                        (Long) cols[7],
                        ((Long) cols[8]) != 0L,
                        ((Long) cols[9]).intValue()));
            }
            return out;
        }

        private static String parseJsonString(String s, int startQuote, int[] outNextPos) {
            StringBuilder sb = new StringBuilder();
            int i = startQuote + 1;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') {
                    outNextPos[0] = i;
                    return sb.toString();
                }
                if (c == '\\' && i < s.length()) {
                    char esc = s.charAt(i++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                            break;
                        default: sb.append(esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            outNextPos[0] = i;
            return sb.toString();
        }
    }
}
