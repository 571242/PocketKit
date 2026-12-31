package cn.xianhua.pocketkit.manager;

import android.os.ParcelFileDescriptor;
import cn.xianhua.pocketkit.ManagerAlgorithms;
import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.archive.ArchiveFormats;
import cn.xianhua.pocketkit.archive.ArchiveReader;
import cn.xianhua.pocketkit.archive.LibarchiveReader;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.io.outputstream.ZipOutputStream;
import net.lingala.zip4j.model.FileHeader;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.AesKeyStrength;
import net.lingala.zip4j.model.enums.AesVersion;
import net.lingala.zip4j.model.enums.CompressionLevel;
import net.lingala.zip4j.model.enums.CompressionMethod;
import net.lingala.zip4j.model.enums.EncryptionMethod;

/**
 * MT 风格压缩包免解压虚拟目录（VFS）与包内直操引擎。
 *
 * <p>核心能力：
 * <ul>
 *   <li>本地 {@code file://} ZIP/APK/JAR/7z/RAR/TAR 零拷贝直接挂载原文件，无需预先整包拷贝到缓存；</li>
 *   <li>基于 {@code zip4j} 支持加密 ZIP 会话密码记忆、免解压树状浏览、单文件流式读取、直接向 ZIP 指定子目录添加文件/目录、
 *       直接删除/重命名 ZIP 内条目或子目录、直接修改文本/二进制写回原 ZIP；</li>
 *   <li>基于 {@code LibarchiveReader} 支持 7z / RAR / TAR.GZ / TAR.XZ 等归档的虚拟目录只读浏览与按需提取。</li>
 * </ul>
 */
public final class ArchiveVfs {
    private ArchiveVfs() {}

    /** 加密压缩包需要用户输入密码或密码错误时抛出的专用异常。 */
    public static final class PasswordRequiredException extends IOException {
        public final File archiveFile;
        public final boolean wrongPassword;

        public PasswordRequiredException(File archiveFile, boolean wrongPassword) {
            super(wrongPassword ? "压缩包密码不正确，请重新输入" : "该压缩包已加密，请输入访问密码");
            this.archiveFile = archiveFile;
            this.wrongPassword = wrongPassword;
        }
    }

    /** 进度回调（用于打包、包内添加或批量提取）。 */
    public interface TaskProgress {
        void onStep(String currentItem, long doneBytes, long totalBytes) throws IOException;
        boolean isCancelled();
    }

    /** Libarchive 读取器工厂（默认走 Android ParcelFileDescriptor + JNI，测试可替换）。 */
    public interface LibarchiveOpener {
        ArchiveReader open(File archiveFile, byte[] passphrase) throws IOException;
    }

    private static final LibarchiveOpener DEFAULT_LIBARCHIVE_OPENER = (archiveFile, passphrase) -> {
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(archiveFile, ParcelFileDescriptor.MODE_READ_ONLY);
        return LibarchiveReader.open(pfd, null, passphrase);
    };

    private static volatile LibarchiveOpener libarchiveOpener = DEFAULT_LIBARCHIVE_OPENER;

    /** 目录索引 LRU 缓存上限：最多缓存 6 个归档，且总缓存条目数不超过 200,000。 */
    public static final int MAX_CACHED_ARCHIVES = 6;
    public static final int MAX_CACHED_ENTRIES = 200_000;

    private static final DirectoryIndexCache INDEX_CACHE =
            new DirectoryIndexCache(MAX_CACHED_ARCHIVES, MAX_CACHED_ENTRIES);
    private static final AtomicLong ARCHIVE_SCAN_COUNT = new AtomicLong();

    /** 仅供纯 JVM 回归测试与基准测试注入自定义 ArchiveReader；传 null 恢复默认 JNI 实现。 */
    public static void setLibarchiveOpenerForTest(LibarchiveOpener opener) {
        libarchiveOpener = opener == null ? DEFAULT_LIBARCHIVE_OPENER : opener;
    }

    public static void clearIndexCache() {
        INDEX_CACHE.clear();
        ArchiveIndexStore store = INDEX_STORE;
        if (store != null) {
            store.clearAll();
        }
    }

    public static void invalidateArchiveIndex(File archiveFile) {
        if (archiveFile == null) return;
        INDEX_CACHE.invalidatePath(canonicalKey(archiveFile));
        ArchiveIndexStore store = INDEX_STORE;
        if (store != null) {
            store.invalidate(archiveFile);
        }
    }

    public static void invalidateIndex(File archiveFile) {
        invalidateArchiveIndex(archiveFile);
    }

    public static int cachedArchiveCount() {
        return INDEX_CACHE.archiveCount();
    }

    public static int cachedEntryCount() {
        return INDEX_CACHE.entryCount();
    }

    public static boolean isArchiveCached(File archiveFile) {
        if (archiveFile == null) return false;
        return INDEX_CACHE.containsPath(canonicalKey(archiveFile));
    }

    public static long archiveScanCount() {
        return ARCHIVE_SCAN_COUNT.get();
    }

    public static void resetArchiveScanCountForTest() {
        ARCHIVE_SCAN_COUNT.set(0);
    }

    private static final class IndexKey {
        final String canonicalPath;
        final long lastModified;
        final long length;
        final boolean libarchive;
        final String passwordFingerprint;

        IndexKey(String canonicalPath, long lastModified, long length,
                 boolean libarchive, String passwordFingerprint) {
            this.canonicalPath = canonicalPath;
            this.lastModified = lastModified;
            this.length = length;
            this.libarchive = libarchive;
            this.passwordFingerprint = passwordFingerprint;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof IndexKey)) return false;
            IndexKey other = (IndexKey) o;
            return lastModified == other.lastModified
                    && length == other.length
                    && libarchive == other.libarchive
                    && canonicalPath.equals(other.canonicalPath)
                    && passwordFingerprint.equals(other.passwordFingerprint);
        }

        @Override
        public int hashCode() {
            int h = canonicalPath.hashCode();
            h = 31 * h + Long.hashCode(lastModified);
            h = 31 * h + Long.hashCode(length);
            h = 31 * h + (libarchive ? 1231 : 1237);
            h = 31 * h + passwordFingerprint.hashCode();
            return h;
        }
    }

    private static final class ChildMeta {
        final String name;
        final boolean directory;
        final String entry;
        final String rawArchiveEntry;
        final long size;
        final long compressedSize;
        final boolean encrypted;
        final String mime;
        final long modified;
        final int childCount;

        ChildMeta(String name, boolean directory, String entry, String rawArchiveEntry,
                  long size, long compressedSize, boolean encrypted, String mime,
                  long modified, int childCount) {
            this.name = name;
            this.directory = directory;
            this.entry = entry;
            this.rawArchiveEntry = rawArchiveEntry;
            this.size = size;
            this.compressedSize = compressedSize;
            this.encrypted = encrypted;
            this.mime = mime;
            this.modified = modified;
            this.childCount = childCount;
        }
    }

    private static final class ArchiveIndex {
        final Map<String, List<ChildMeta>> dirs;
        final int entryCount;
        final boolean libarchive;

        ArchiveIndex(Map<String, List<ChildMeta>> dirs, int entryCount, boolean libarchive) {
            this.dirs = dirs;
            this.entryCount = entryCount;
            this.libarchive = libarchive;
        }
    }

    private static final class MutableChild {
        final String name;
        boolean directory;
        String entry;
        String rawArchiveEntry;
        long size;
        long compressedSize;
        boolean encrypted;
        long modified;

        MutableChild(String name) {
            this.name = name;
        }
    }

    private static final class CacheLookup {
        final ArchiveIndex index;
        final long generation;

        CacheLookup(ArchiveIndex index, long generation) {
            this.index = index;
            this.generation = generation;
        }
    }

    private static final class DirectoryIndexCache {
        private final Object lock = new Object();
        private final int maxArchives;
        private final int maxEntries;
        private final LinkedHashMap<IndexKey, ArchiveIndex> lru = new LinkedHashMap<>(16, 0.75f, true);
        private int totalEntries;
        private long generation;

        DirectoryIndexCache(int maxArchives, int maxEntries) {
            this.maxArchives = maxArchives;
            this.maxEntries = maxEntries;
        }

        CacheLookup get(IndexKey key) {
            synchronized (lock) {
                return new CacheLookup(lru.get(key), generation);
            }
        }

        void putIfUnchanged(IndexKey key, ArchiveIndex index, long expectedGeneration) {
            synchronized (lock) {
                if (generation != expectedGeneration) {
                    return;
                }
                removePathLocked(key.canonicalPath);
                if (index.entryCount > maxEntries) {
                    return;
                }
                Iterator<Map.Entry<IndexKey, ArchiveIndex>> it = lru.entrySet().iterator();
                while (it.hasNext()
                        && (lru.size() >= maxArchives || totalEntries + index.entryCount > maxEntries)) {
                    Map.Entry<IndexKey, ArchiveIndex> eldest = it.next();
                    totalEntries -= eldest.getValue().entryCount;
                    it.remove();
                }
                lru.put(key, index);
                totalEntries += index.entryCount;
            }
        }

        void invalidatePath(String canonicalPath) {
            synchronized (lock) {
                generation++;
                removePathLocked(canonicalPath);
            }
        }

        void clear() {
            synchronized (lock) {
                generation++;
                lru.clear();
                totalEntries = 0;
            }
        }

        int archiveCount() {
            synchronized (lock) {
                return lru.size();
            }
        }

        int entryCount() {
            synchronized (lock) {
                return totalEntries;
            }
        }

        boolean containsPath(String canonicalPath) {
            synchronized (lock) {
                for (IndexKey k : lru.keySet()) {
                    if (k.canonicalPath.equals(canonicalPath)) return true;
                }
                return false;
            }
        }

        private void removePathLocked(String canonicalPath) {
            Iterator<Map.Entry<IndexKey, ArchiveIndex>> it = lru.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<IndexKey, ArchiveIndex> e = it.next();
                if (e.getKey().canonicalPath.equals(canonicalPath)) {
                    totalEntries -= e.getValue().entryCount;
                    it.remove();
                }
            }
        }
    }

    private static final Set<String> ZIP_BROWSE_EXTS = new HashSet<>(Arrays.asList(
            "zip", "zipx", "apk", "apks", "xapk", "jar", "aar", "war", "ear", "xpi", "epub", "cbz"
    ));

    private static final Set<String> LIBARCHIVE_BROWSE_EXTS = new HashSet<>(Arrays.asList(
            "7z", "rar", "tar", "tgz", "tbz", "tbz2", "txz", "tzst", "cab", "iso"
    ));

    /** 会话级压缩包密码表（按归档规范路径索引，退出管理器或清缓存时擦除）。 */
    private static final Map<String, char[]> PASSWORDS = new ConcurrentHashMap<>();

    /** 可选持久化 SQLite 目录索引库（由 {@link ManagerStore} 初始化；为 null 时回退内存 LRU 索引缓存）。 */
    private static volatile ArchiveIndexStore INDEX_STORE;

    public static void setIndexStore(ArchiveIndexStore store) {
        INDEX_STORE = store;
        INDEX_CACHE.clear();
    }

    public static ArchiveIndexStore getIndexStore() {
        return INDEX_STORE;
    }

    public static long fullScanCount() {
        return ARCHIVE_SCAN_COUNT.get();
    }

    public static void resetFullScanCount() {
        ARCHIVE_SCAN_COUNT.set(0L);
    }

    public static void rememberPassword(File archiveFile, char[] password) {
        if (archiveFile == null) return;
        String key = canonicalKey(archiveFile);
        if (password == null || password.length == 0) {
            char[] old = PASSWORDS.remove(key);
            if (old != null) Arrays.fill(old, '\0');
        } else {
            char[] old = PASSWORDS.put(key, Arrays.copyOf(password, password.length));
            if (old != null) Arrays.fill(old, '\0');
        }
        invalidateArchiveIndex(archiveFile);
    }

    public static char[] rememberedPassword(File archiveFile) {
        if (archiveFile == null) return null;
        char[] pw = PASSWORDS.get(canonicalKey(archiveFile));
        return pw == null ? null : Arrays.copyOf(pw, pw.length);
    }

    public static void clearPasswords() {
        for (char[] pw : PASSWORDS.values()) {
            if (pw != null) Arrays.fill(pw, '\0');
        }
        PASSWORDS.clear();
        INDEX_CACHE.clear();
        ArchiveIndexStore store = INDEX_STORE;
        if (store != null) {
            store.invalidatePasswordProtected();
        }
    }

    private static String passwordFingerprint(char[] pw) {
        if (pw == null || pw.length == 0) return "";
        ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(pw));
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        if (encoded.hasArray()) {
            Arrays.fill(encoded.array(), (byte) 0);
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static IndexKey buildIndexKey(File archiveFile, boolean libarchive) {
        String path = canonicalKey(archiveFile);
        char[] pw = rememberedPassword(archiveFile);
        String pwFingerprint;
        try {
            pwFingerprint = passwordFingerprint(pw);
        } finally {
            if (pw != null) Arrays.fill(pw, '\0');
        }
        return new IndexKey(path, archiveFile.lastModified(), archiveFile.length(), libarchive, pwFingerprint);
    }

    private static String canonicalKey(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            return f.getAbsolutePath();
        }
    }

    /** 判断文件名是否为双窗可直接点击进入虚拟目录的归档格式（不含 .apk，APK 默认先弹透视卡片再可一键进目录）。 */
    public static boolean isDirectBrowseArchive(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tar.bz2")
                || lower.endsWith(".tar.xz") || lower.endsWith(".tar.zst")) {
            return true;
        }
        String ext = ManagerAlgorithms.extensionOf(lower);
        if ("apk".equals(ext)) return false;
        return ZIP_BROWSE_EXTS.contains(ext) || LIBARCHIVE_BROWSE_EXTS.contains(ext);
    }

    /** 判断文件是否可作为压缩包挂载浏览（含 APK 与各类归档）。 */
    public static boolean canBrowseAsArchive(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tar.bz2")
                || lower.endsWith(".tar.xz") || lower.endsWith(".tar.zst")) {
            return true;
        }
        String ext = ManagerAlgorithms.extensionOf(lower);
        return ZIP_BROWSE_EXTS.contains(ext) || LIBARCHIVE_BROWSE_EXTS.contains(ext)
                || ArchiveFormats.looksLikeArchive(lower);
    }

    public static boolean isApk(String name) {
        return "apk".equals(ManagerAlgorithms.extensionOf(name));
    }

    /** 嗅探本地归档文件属于 ZIP 家族还是 Libarchive 家族。 */
    public static boolean isZipContainer(File file, String displayName) {
        byte[] head = new byte[8];
        int read = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (read < head.length) {
                int step = in.read(head, read, head.length - read);
                if (step < 0) break;
                read += step;
            }
        } catch (IOException ignored) {}
        byte[] exact = read == head.length ? head : Arrays.copyOf(head, Math.max(0, read));
        ArchiveFormats.Kind kind = ArchiveFormats.sniff(exact, displayName);
        if (kind == ArchiveFormats.Kind.ZIP) return true;
        if (kind == ArchiveFormats.Kind.LIBARCHIVE) return false;
        // 兜底：让 zip4j 检查是否存在合法 Central Directory
        try (ZipFile zf = new ZipFile(file)) {
            return zf.isValidZipFile();
        } catch (Exception e) {
            return false;
        }
    }

    /** 判断本地归档是否允许包内写入（非临时缓存、文件本身可写、非分卷 ZIP）。 */
    public static boolean canModifyZipInPlace(File localZipFile, boolean staged) {
        if (staged || localZipFile == null || !localZipFile.isFile() || !localZipFile.canWrite()) {
            return false;
        }
        File parent = localZipFile.getParentFile();
        if (parent != null && !parent.canWrite()) return false;
        try (ZipFile zf = openZip(localZipFile)) {
            return zf.isValidZipFile() && !zf.isSplitArchive();
        } catch (Exception e) {
            return false;
        }
    }

    /** 打开 zip4j 实例（自动注入已记忆密码与中文 GBK 文件名兼容探测）。 */
    public static ZipFile openZip(File file) throws IOException {
        char[] pw = rememberedPassword(file);
        ZipFile zip = pw != null ? new ZipFile(file, pw) : new ZipFile(file);
        try {
            // 若检测到非 UTF-8 编码标志的老式中文压缩包，切换 GBK 字符集防止乱码
            List<FileHeader> headers = zip.getFileHeaders();
            boolean hasNonUtf8 = false;
            for (int i = 0; i < Math.min(headers.size(), 32); i++) {
                if (!headers.get(i).isFileNameUTF8Encoded()) {
                    hasNonUtf8 = true;
                    break;
                }
            }
            if (hasNonUtf8) {
                zip.close();
                zip = pw != null ? new ZipFile(file, pw) : new ZipFile(file);
                try {
                    zip.setCharset(Charset.forName("GBK"));
                } catch (Exception ignored) {
                    zip.setCharset(StandardCharsets.UTF_8);
                }
            }
            return zip;
        } catch (ZipException e) {
            zip.close();
            if (isPasswordError(e)) {
                throw new PasswordRequiredException(file, pw != null && pw.length > 0);
            }
            throw new IOException("无法解析 ZIP 归档：" + e.getMessage(), e);
        }
    }

    private static boolean isPasswordError(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof ZipException) {
                ZipException.Type t = ((ZipException) cur).getType();
                if (t == ZipException.Type.WRONG_PASSWORD
                        || t == ZipException.Type.TASK_CANCELLED_EXCEPTION) {
                    return t == ZipException.Type.WRONG_PASSWORD;
                }
            }
            String msg = cur.getMessage();
            if (msg != null && (msg.toLowerCase(Locale.ROOT).contains("password")
                    || msg.contains("密码"))) {
                return true;
            }
        }
        return false;
    }

    /** 清理压缩包内部条目路径为标准相对路径（去前导斜杠、反斜杠转正斜杠，拒绝 .. 穿越）。 */
    public static String normalizeEntryPath(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String clean = raw.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.isEmpty() || clean.indexOf(0) >= 0) return null;
        String[] parts = clean.split("/");
        StringBuilder sb = new StringBuilder(clean.length());
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) return null;
            if (sb.length() > 0) sb.append('/');
            sb.append(part);
        }
        if (sb.length() == 0) return null;
        if (clean.endsWith("/")) sb.append('/');
        return sb.toString();
    }

    /** 列出虚拟目录当前层级的直接子节点（同时兼容 ZIP 家族与 Libarchive 家族，优先命中持久化 SQLite 索引，否则回退内存 LRU 索引缓存）。 */
    public static List<ManagerStore.Node> listVirtualDirectory(ManagerStore.Node dir) throws IOException {
        if (dir == null || dir.archive == null) {
            throw new IOException("无效的归档目录节点");
        }
        ArchiveIndexStore store = INDEX_STORE;
        if (store != null) {
            return listVirtualDirectory(dir, store);
        }
        return listVirtualDirectoryInMemoryCached(dir);
    }

    /** 列出虚拟目录当前层级的直接子节点（允许显式指定索引库；传 {@code null} 时强制直接扫描）。 */
    public static List<ManagerStore.Node> listVirtualDirectory(
            ManagerStore.Node dir, ArchiveIndexStore store) throws IOException {
        if (dir == null || dir.archive == null) {
            throw new IOException("无效的归档目录节点");
        }
        if (store != null) {
            List<ManagerStore.Node> cached = store.queryNodes(dir, rememberedPassword(dir.archive));
            if (cached != null) {
                return cached;
            }
        }
        if (dir.archiveLibarchive) {
            return listLibarchive(dir, store);
        }
        return listZip(dir, store);
    }

    private static List<ManagerStore.Node> listVirtualDirectoryInMemoryCached(ManagerStore.Node dir)
            throws IOException {
        File archiveFile = dir.archive;
        boolean libarchive = dir.archiveLibarchive;
        IndexKey key = buildIndexKey(archiveFile, libarchive);
        CacheLookup lookup = INDEX_CACHE.get(key);
        ArchiveIndex index = lookup.index;
        if (index == null) {
            // 归档扫描 I/O 在缓存锁外执行，避免慢速扫描阻塞其他归档的缓存命中
            index = libarchive ? buildLibarchiveIndex(archiveFile) : buildZipIndex(archiveFile);
            IndexKey afterKey = buildIndexKey(archiveFile, libarchive);
            if (key.equals(afterKey)) {
                INDEX_CACHE.putIfUnchanged(key, index, lookup.generation);
            }
        }
        return materializeNodes(dir, index);
    }

    private static List<ManagerStore.Node> listZip(ManagerStore.Node dir, ArchiveIndexStore store)
            throws IOException {
        ARCHIVE_SCAN_COUNT.incrementAndGet();
        if (store != null) {
            ArchiveIndexStore.IndexBuilder builder = new ArchiveIndexStore.IndexBuilder();
            int count = 0;
            try (ZipFile zip = openZip(dir.archive)) {
                List<FileHeader> headers = zip.getFileHeaders();
                for (FileHeader header : headers) {
                    if (++count > 150000) throw new IOException("压缩包条目超过 150000 条安全上限");
                    String rawName = header.getFileName();
                    String norm = normalizeEntryPath(rawName);
                    if (norm == null) continue;
                    builder.addEntry(
                            norm,
                            rawName,
                            header.isDirectory(),
                            header.getUncompressedSize(),
                            header.getCompressedSize(),
                            header.getLastModifiedTimeEpoch(),
                            header.isEncrypted());
                }
            } catch (PasswordRequiredException e) {
                throw e;
            } catch (ZipException e) {
                if (isPasswordError(e)) {
                    char[] pw = rememberedPassword(dir.archive);
                    throw new PasswordRequiredException(dir.archive, pw != null && pw.length > 0);
                }
                throw new IOException("读取压缩包目录失败：" + e.getMessage(), e);
            }
            // ZIP 句柄已关闭后再写入 SQLite，避免归档 I/O 期间持有数据库写锁
            store.putArchive(dir.archive, rememberedPassword(dir.archive),
                    builder.hasEncryptedEntries(), builder.buildAll());
            return builder.buildNodesFor(dir);
        }
        return listZipDirect(dir);
    }

    private static List<ManagerStore.Node> listZipDirect(ManagerStore.Node dir) throws IOException {
        Map<String, ManagerStore.Node> children = new LinkedHashMap<>();
        Map<String, Set<String>> dirChildCounter = new HashMap<>();
        String prefix = dir.entry == null ? "" : dir.entry;
        int count = 0;
        try (ZipFile zip = openZip(dir.archive)) {
            List<FileHeader> headers = zip.getFileHeaders();
            for (FileHeader header : headers) {
                if (++count > 150000) throw new IOException("压缩包条目超过 150000 条安全上限");
                String rawName = header.getFileName();
                String norm = normalizeEntryPath(rawName);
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
                    n.uri = dir.uri;
                    n.archive = dir.archive;
                    n.archiveStaged = dir.archiveStaged;
                    n.archiveWritable = dir.archiveWritable;
                    n.archiveLibarchive = false;
                    n.parent = dir;
                    n.name = childName;
                    n.directory = folder;
                    n.entry = prefix + childName + (folder ? "/" : "");
                    // 保留原始精确 header 名用于单文件精确读取
                    n.rawArchiveEntry = folder ? n.entry : rawName;
                    n.size = folder ? -1 : header.getUncompressedSize();
                    n.compressedSize = folder ? -1 : header.getCompressedSize();
                    n.encrypted = header.isEncrypted();
                    n.mime = ManagerStore.mime(childName);
                    n.modified = header.getLastModifiedTimeEpoch();
                    if (folder) n.childCount = 0;
                    children.put(childName, n);
                } else if (folder && !existing.directory) {
                    existing.directory = true;
                    existing.entry = prefix + childName + "/";
                    existing.rawArchiveEntry = existing.entry;
                    existing.size = -1;
                    existing.compressedSize = -1;
                    if (existing.childCount < 0) existing.childCount = 0;
                }
            }
        } catch (PasswordRequiredException e) {
            throw e;
        } catch (ZipException e) {
            if (isPasswordError(e)) {
                char[] pw = rememberedPassword(dir.archive);
                throw new PasswordRequiredException(dir.archive, pw != null && pw.length > 0);
            }
            throw new IOException("读取压缩包目录失败：" + e.getMessage(), e);
        }
        for (Map.Entry<String, Set<String>> e : dirChildCounter.entrySet()) {
            ManagerStore.Node folderNode = children.get(e.getKey());
            if (folderNode != null && folderNode.directory) {
                folderNode.childCount = e.getValue().size();
            }
        }
        return new ArrayList<>(children.values());
    }

    private static List<ManagerStore.Node> materializeNodes(ManagerStore.Node dir, ArchiveIndex index) {
        String prefix = dir.entry == null ? "" : dir.entry;
        List<ChildMeta> metas = index.dirs.get(prefix);
        if (metas == null || metas.isEmpty()) {
            return new ArrayList<>();
        }
        List<ManagerStore.Node> result = new ArrayList<>(metas.size());
        for (ChildMeta meta : metas) {
            ManagerStore.Node n = new ManagerStore.Node();
            n.uri = dir.uri;
            n.archive = dir.archive;
            n.archiveStaged = dir.archiveStaged;
            n.archiveWritable = !index.libarchive && dir.archiveWritable;
            n.archiveLibarchive = index.libarchive;
            n.parent = dir;
            n.name = meta.name;
            n.directory = meta.directory;
            n.entry = meta.entry;
            n.rawArchiveEntry = meta.rawArchiveEntry;
            n.size = meta.size;
            n.compressedSize = meta.compressedSize;
            n.encrypted = meta.encrypted;
            n.mime = meta.mime;
            n.modified = meta.modified;
            n.childCount = meta.childCount;
            result.add(n);
        }
        return result;
    }

    private static void addEntryToTree(
            Map<String, LinkedHashMap<String, MutableChild>> tree,
            String norm,
            String rawName,
            boolean entryIsDirectory,
            long uncompressedSize,
            long compressedSize,
            boolean encrypted,
            long modified) {
        boolean endsWithSlash = norm.endsWith("/");
        String stripped = endsWithSlash ? norm.substring(0, norm.length() - 1) : norm;
        if (stripped.isEmpty()) return;
        int segStart = 0;
        int len = stripped.length();
        while (segStart < len) {
            int slash = stripped.indexOf('/', segStart);
            boolean isLast = slash < 0;
            int segEnd = isLast ? len : slash;
            String childName = stripped.substring(segStart, segEnd);
            if (childName.isEmpty()) break;
            String prefix = segStart == 0 ? "" : stripped.substring(0, segStart);
            boolean folder = !isLast || endsWithSlash || entryIsDirectory;
            LinkedHashMap<String, MutableChild> children = tree.computeIfAbsent(prefix, k -> new LinkedHashMap<>());
            MutableChild existing = children.get(childName);
            if (existing == null) {
                MutableChild mc = new MutableChild(childName);
                mc.directory = folder;
                mc.entry = prefix + childName + (folder ? "/" : "");
                mc.rawArchiveEntry = folder ? mc.entry : rawName;
                mc.size = folder ? -1 : uncompressedSize;
                mc.compressedSize = folder ? -1 : compressedSize;
                mc.encrypted = encrypted;
                mc.modified = modified;
                children.put(childName, mc);
            } else if (folder && !existing.directory) {
                existing.directory = true;
                existing.entry = prefix + childName + "/";
                existing.rawArchiveEntry = existing.entry;
                existing.size = -1;
                existing.compressedSize = -1;
            }
            if (isLast) break;
            segStart = slash + 1;
        }
    }

    private static ArchiveIndex freezeIndex(
            Map<String, LinkedHashMap<String, MutableChild>> tree, boolean libarchive) {
        Map<String, List<ChildMeta>> frozen = new HashMap<>(Math.max(16, tree.size() * 2));
        int totalMeta = 0;
        for (Map.Entry<String, LinkedHashMap<String, MutableChild>> e : tree.entrySet()) {
            LinkedHashMap<String, MutableChild> children = e.getValue();
            List<ChildMeta> list = new ArrayList<>(children.size());
            for (MutableChild mc : children.values()) {
                int childCount = -1;
                if (mc.directory) {
                    LinkedHashMap<String, MutableChild> sub = tree.get(mc.entry);
                    if (sub != null && !sub.isEmpty()) {
                        childCount = sub.size();
                    }
                }
                list.add(new ChildMeta(
                        mc.name,
                        mc.directory,
                        mc.entry,
                        mc.rawArchiveEntry,
                        mc.size,
                        mc.compressedSize,
                        mc.encrypted,
                        ManagerStore.mime(mc.name),
                        mc.modified,
                        childCount));
            }
            totalMeta += list.size();
            frozen.put(e.getKey(), Collections.unmodifiableList(list));
        }
        return new ArchiveIndex(Collections.unmodifiableMap(frozen), totalMeta, libarchive);
    }

    private static ArchiveIndex buildZipIndex(File archiveFile) throws IOException {
        ARCHIVE_SCAN_COUNT.incrementAndGet();
        Map<String, LinkedHashMap<String, MutableChild>> tree = new HashMap<>();
        int count = 0;
        try (ZipFile zip = openZip(archiveFile)) {
            List<FileHeader> headers = zip.getFileHeaders();
            for (FileHeader header : headers) {
                if (++count > 150000) throw new IOException("压缩包条目超过 150000 条安全上限");
                String rawName = header.getFileName();
                String norm = normalizeEntryPath(rawName);
                if (norm == null) continue;
                addEntryToTree(
                        tree,
                        norm,
                        rawName,
                        header.isDirectory(),
                        header.getUncompressedSize(),
                        header.getCompressedSize(),
                        header.isEncrypted(),
                        header.getLastModifiedTimeEpoch());
            }
        } catch (PasswordRequiredException e) {
            throw e;
        } catch (ZipException e) {
            if (isPasswordError(e)) {
                char[] pw = rememberedPassword(archiveFile);
                throw new PasswordRequiredException(archiveFile, pw != null && pw.length > 0);
            }
            throw new IOException("读取压缩包目录失败：" + e.getMessage(), e);
        }
        return freezeIndex(tree, false);
    }

    private static List<ManagerStore.Node> listLibarchive(ManagerStore.Node dir, ArchiveIndexStore store)
            throws IOException {
        char[] pw = rememberedPassword(dir.archive);
        byte[] pwBytes = null;
        if (pw != null) {
            try {
                pwBytes = new String(pw).getBytes(StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(pw, '\0');
            }
        }
        ArchiveReader reader = libarchiveOpener.open(dir.archive, pwBytes);
        if (pwBytes != null) Arrays.fill(pwBytes, (byte) 0);
        return listArchiveStream(dir, reader, store);
    }

    /**
     * 消费 {@link ArchiveReader} 顺序流列出目录并可选写入索引（供 {@code listLibarchive} 与纯 JVM 归档测试共用）。
     */
    public static List<ManagerStore.Node> listArchiveStream(
            ManagerStore.Node dir, ArchiveReader reader, ArchiveIndexStore store) throws IOException {
        ARCHIVE_SCAN_COUNT.incrementAndGet();
        if (store != null) {
            ArchiveIndexStore.IndexBuilder builder = new ArchiveIndexStore.IndexBuilder();
            int count = 0;
            try {
                ArchiveReader.Entry entry;
                while ((entry = reader.next()) != null) {
                    if (++count > 150000) throw new IOException("归档条目超过 150000 条安全上限");
                    String rawName = entry.pathname();
                    String norm = normalizeEntryPath(rawName);
                    reader.skipEntryData();
                    if (norm == null || entry.isSymlink() || entry.isHardlink()) continue;
                    builder.addEntry(
                            norm,
                            rawName,
                            entry.isDirectory(),
                            entry.size(),
                            -1L,
                            0L,
                            entry.isEncrypted());
                }
            } finally {
                reader.close();
            }
            // 流关闭后再单事务落盘，避免压缩流 I/O 期间持有数据库写锁
            store.putArchive(dir.archive, rememberedPassword(dir.archive),
                    builder.hasEncryptedEntries(), builder.buildAll());
            return builder.buildNodesFor(dir);
        }

        Map<String, ManagerStore.Node> children = new LinkedHashMap<>();
        Map<String, Set<String>> dirChildCounter = new HashMap<>();
        String prefix = dir.entry == null ? "" : dir.entry;
        int count = 0;
        try {
            ArchiveReader.Entry entry;
            while ((entry = reader.next()) != null) {
                if (++count > 150000) throw new IOException("归档条目超过 150000 条安全上限");
                String rawName = entry.pathname();
                String norm = normalizeEntryPath(rawName);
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
                    n.uri = dir.uri;
                    n.archive = dir.archive;
                    n.archiveStaged = dir.archiveStaged;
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
                    if (folder) n.childCount = 0;
                    children.put(childName, n);
                } else if (folder && !existing.directory) {
                    existing.directory = true;
                    existing.entry = prefix + childName + "/";
                    existing.rawArchiveEntry = existing.entry;
                    existing.size = -1;
                    if (existing.childCount < 0) existing.childCount = 0;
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

    private static ArchiveIndex buildLibarchiveIndex(File archiveFile) throws IOException {
        ARCHIVE_SCAN_COUNT.incrementAndGet();
        Map<String, LinkedHashMap<String, MutableChild>> tree = new HashMap<>();
        char[] pw = rememberedPassword(archiveFile);
        byte[] pwBytes = null;
        if (pw != null) {
            try {
                pwBytes = new String(pw).getBytes(StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(pw, '\0');
            }
        }
        int count = 0;
        ArchiveReader reader = libarchiveOpener.open(archiveFile, pwBytes);
        if (pwBytes != null) Arrays.fill(pwBytes, (byte) 0);
        try {
            ArchiveReader.Entry entry;
            while ((entry = reader.next()) != null) {
                if (++count > 150000) throw new IOException("归档条目超过 150000 条安全上限");
                String rawName = entry.pathname();
                String norm = normalizeEntryPath(rawName);
                reader.skipEntryData();
                if (norm == null || entry.isSymlink() || entry.isHardlink()) continue;
                addEntryToTree(
                        tree,
                        norm,
                        rawName,
                        entry.isDirectory(),
                        entry.size(),
                        -1L,
                        entry.isEncrypted(),
                        0L);
            }
        } finally {
            reader.close();
        }
        return freezeIndex(tree, true);
    }

    /** 打开压缩包内单个文件条目的有界只读输入流（支持加密 ZIP 与 Libarchive）。 */
    public static InputStream openEntryInput(ManagerStore.Node node, long limit) throws IOException {
        if (node.archive == null || node.directory) {
            throw new IOException("目标不是可读取的压缩包文件条目");
        }
        String targetEntry = node.rawArchiveEntry != null ? node.rawArchiveEntry : node.entry;
        if (node.archiveLibarchive) {
            return openLibarchiveEntryInput(node.archive, targetEntry, node.entry, limit);
        }
        final ZipFile zip = openZip(node.archive);
        try {
            FileHeader header = zip.getFileHeader(targetEntry);
            if (header == null && node.entry != null && !node.entry.equals(targetEntry)) {
                header = zip.getFileHeader(node.entry);
            }
            if (header == null) {
                for (FileHeader candidate : zip.getFileHeaders()) {
                    String norm = normalizeEntryPath(candidate.getFileName());
                    if (norm != null && norm.equals(node.entry) && !candidate.isDirectory()) {
                        header = candidate;
                        break;
                    }
                }
            }
            if (header == null || header.isDirectory()) {
                zip.close();
                throw new IOException("压缩包内找不到该文件条目：" + node.name);
            }
            if (header.getUncompressedSize() > limit) {
                zip.close();
                throw new IOException("压缩条目超过读取大小上限");
            }
            char[] pw = rememberedPassword(node.archive);
            if (header.isEncrypted() && (pw == null || pw.length == 0)) {
                zip.close();
                throw new PasswordRequiredException(node.archive, false);
            }
            final InputStream rawIn = zip.getInputStream(header);
            return new FilterInputStream(rawIn) {
                long bytesRead = 0;

                @Override public int read() throws IOException {
                    try {
                        int b = super.read();
                        if (b >= 0 && ++bytesRead > limit) {
                            throw new IOException("解压数据超过读取上限");
                        }
                        return b;
                    } catch (ZipException ze) {
                        if (isPasswordError(ze)) throw new PasswordRequiredException(node.archive, true);
                        throw ze;
                    }
                }

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    try {
                        int n = super.read(b, off, len);
                        if (n > 0) {
                            bytesRead += n;
                            if (bytesRead > limit) throw new IOException("解压数据超过读取上限");
                        }
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已取消");
                        return n;
                    } catch (ZipException ze) {
                        if (isPasswordError(ze)) throw new PasswordRequiredException(node.archive, true);
                        throw ze;
                    }
                }

                @Override public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        zip.close();
                    }
                }
            };
        } catch (IOException e) {
            zip.close();
            if (isPasswordError(e) && !(e instanceof PasswordRequiredException)) {
                throw new PasswordRequiredException(node.archive, true);
            }
            throw e;
        } catch (Exception e) {
            zip.close();
            throw new IOException("打开压缩条目失败：" + e.getMessage(), e);
        }
    }

    private static InputStream openLibarchiveEntryInput(
            File archiveFile, String rawTarget, String normTarget, long limit) throws IOException {
        char[] pw = rememberedPassword(archiveFile);
        byte[] pwBytes = pw == null ? null : new String(pw).getBytes(StandardCharsets.UTF_8);
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(archiveFile, ParcelFileDescriptor.MODE_READ_ONLY);
        final LibarchiveReader reader = LibarchiveReader.open(pfd, null, pwBytes);
        boolean matched = false;
        try {
            ArchiveReader.Entry entry;
            while ((entry = reader.next()) != null) {
                String path = entry.pathname();
                String norm = normalizeEntryPath(path);
                if (!entry.isDirectory() && (Objects.equals(path, rawTarget) || Objects.equals(norm, normTarget))) {
                    if (entry.size() > limit) {
                        reader.close();
                        throw new IOException("归档条目超过读取大小上限");
                    }
                    matched = true;
                    break;
                }
                reader.skipEntryData();
            }
            if (!matched) {
                reader.close();
                throw new IOException("归档内未找到目标条目：" + normTarget);
            }
            return new InputStream() {
                private final ByteBuffer direct = ByteBuffer.allocateDirect(65536);
                private byte[] currentChunk = new byte[0];
                private int pos = 0, len = 0;
                private long total = 0;
                private boolean eof = false;

                private boolean refill() throws IOException {
                    if (eof) return false;
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已取消");
                    int n = reader.readData(direct);
                    if (n <= 0) {
                        eof = true;
                        return false;
                    }
                    total += n;
                    if (total > limit) throw new IOException("解压数据超过读取上限");
                    direct.flip();
                    if (currentChunk.length < n) currentChunk = new byte[n];
                    direct.get(currentChunk, 0, n);
                    pos = 0;
                    len = n;
                    return true;
                }

                @Override public int read() throws IOException {
                    if (pos >= len && !refill()) return -1;
                    return currentChunk[pos++] & 0xFF;
                }

                @Override public int read(byte[] b, int off, int maxLen) throws IOException {
                    if (maxLen == 0) return 0;
                    if (pos >= len && !refill()) return -1;
                    int copy = Math.min(maxLen, len - pos);
                    System.arraycopy(currentChunk, pos, b, off, copy);
                    pos += copy;
                    return copy;
                }

                @Override public void close() {
                    reader.close();
                }
            };
        } catch (Throwable t) {
            reader.close();
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("读取归档流失败：" + t.getMessage(), t);
        }
    }

    // ==================== ZIP 包内直操（增、删、重命名、新建目录、单文件写回、新建打包） ====================

    /** 在本地可写 ZIP 内直接删除选中的文件或整个子目录前缀。 */
    public static int deleteInZip(File zipFile, List<ManagerStore.Node> targets) throws IOException {
        ensureModifiable(zipFile);
        try (ZipFile zip = openZip(zipFile)) {
            List<FileHeader> headers = zip.getFileHeaders();
            List<String> toRemove = new ArrayList<>();
            for (FileHeader header : headers) {
                String raw = header.getFileName();
                String norm = normalizeEntryPath(raw);
                for (ManagerStore.Node t : targets) {
                    if (t.directory) {
                        String prefix = t.entry.endsWith("/") ? t.entry : t.entry + "/";
                        if ((norm != null && (norm.equals(prefix) || norm.startsWith(prefix)))
                                || raw.equals(prefix) || raw.startsWith(prefix)) {
                            toRemove.add(raw);
                            break;
                        }
                    } else {
                        if (raw.equals(t.rawArchiveEntry) || raw.equals(t.entry)
                                || (norm != null && norm.equals(t.entry))) {
                            toRemove.add(raw);
                            break;
                        }
                    }
                }
            }
            if (toRemove.isEmpty()) throw new IOException("未在压缩包中找到待删除条目");
            if (toRemove.size() >= headers.size()) {
                throw new IOException("不允许清空整个 ZIP 的全部条目（请直接删除该压缩包文件本身）");
            }
            zip.removeFiles(toRemove);
            return toRemove.size();
        } catch (ZipException e) {
            throw new IOException("从 ZIP 删除条目失败：" + e.getMessage(), e);
        } finally {
            invalidateArchiveIndex(zipFile);
        }
    }

    /** 在本地可写 ZIP 内直接重命名单个文件或整个子目录树。 */
    public static void renameInZip(ManagerStore.Node node, String newSimpleName) throws IOException {
        ManagerAlgorithms.safeName(newSimpleName);
        ensureModifiable(node.archive);
        String parentPrefix = node.parent != null && node.parent.entry != null ? node.parent.entry : "";
        String newEntry = parentPrefix + newSimpleName + (node.directory ? "/" : "");
        try (ZipFile zip = openZip(node.archive)) {
            for (FileHeader h : zip.getFileHeaders()) {
                String norm = normalizeEntryPath(h.getFileName());
                if (norm != null && (norm.equals(newEntry)
                        || (node.directory && norm.startsWith(newEntry))
                        || (!node.directory && norm.equals(newEntry + "/")))) {
                    throw new IOException("压缩包同级目录下已存在同名条目：" + newSimpleName);
                }
            }
            if (!node.directory) {
                String oldRaw = node.rawArchiveEntry != null ? node.rawArchiveEntry : node.entry;
                zip.renameFile(oldRaw, newEntry);
            } else {
                String oldPrefix = node.entry.endsWith("/") ? node.entry : node.entry + "/";
                Map<String, String> renameMap = new LinkedHashMap<>();
                for (FileHeader h : zip.getFileHeaders()) {
                    String raw = h.getFileName();
                    String norm = normalizeEntryPath(raw);
                    if (norm != null && norm.startsWith(oldPrefix)) {
                        String suffix = norm.substring(oldPrefix.length());
                        renameMap.put(raw, newEntry + suffix);
                    }
                }
                if (renameMap.isEmpty()) throw new IOException("未找到需要重命名的压缩包目录条目");
                zip.renameFiles(renameMap);
            }
        } catch (ZipException e) {
            throw new IOException("重命名 ZIP 条目失败：" + e.getMessage(), e);
        } finally {
            invalidateArchiveIndex(node.archive);
        }
    }

    /** 在本地可写 ZIP 当前虚拟目录下新建空文件夹或空文本文件。 */
    public static void createInZip(ManagerStore.Node zipDir, String name, boolean folder) throws IOException {
        ManagerAlgorithms.safeName(name);
        ensureModifiable(zipDir.archive);
        String prefix = zipDir.entry == null ? "" : zipDir.entry;
        String targetEntry = prefix + name + (folder ? "/" : "");
        try (ZipFile zip = openZip(zipDir.archive)) {
            if (zip.getFileHeader(targetEntry) != null) {
                throw new IOException("压缩包内已存在同名项目：" + name);
            }
            ZipParameters params = buildParameters(zipDir.archive, CompressionLevel.NORMAL);
            params.setFileNameInZip(targetEntry);
            params.setOverrideExistingFilesInZip(false);
            zip.addStream(new ByteArrayInputStream(new byte[0]), params);
        } catch (ZipException e) {
            throw new IOException("在 ZIP 内新建条目失败：" + e.getMessage(), e);
        } finally {
            invalidateArchiveIndex(zipDir.archive);
        }
    }

    /** 免解压原地覆写更新本地可写 ZIP 内指定文件的内容（供代码编辑器与 Hex 编辑器保存回调使用）。 */
    public static void updateEntryBytes(File zipFile, String entryPath, byte[] updatedBytes) throws IOException {
        ensureModifiable(zipFile);
        try (ZipFile zip = openZip(zipFile)) {
            ZipParameters params = buildParameters(zipFile, CompressionLevel.NORMAL);
            params.setFileNameInZip(entryPath);
            params.setOverrideExistingFilesInZip(true);
            zip.addStream(new ByteArrayInputStream(updatedBytes), params);
        } catch (ZipException e) {
            throw new IOException("写回 ZIP 条目失败：" + e.getMessage(), e);
        } finally {
            invalidateArchiveIndex(zipFile);
        }
    }

    /**
     * 将另一窗口选中的节点（支持本地文件/目录、SAF 文件/目录、甚至另一压缩包内的虚拟条目！）直接注入目标本地 ZIP 的指定子目录中。
     */
    public static int addNodesIntoZip(
            ManagerStore store,
            List<ManagerStore.Node> sources,
            ManagerStore.Node targetZipDir,
            boolean overwriteExisting,
            TaskProgress progress) throws Exception {
        ensureModifiable(targetZipDir.archive);
        String basePrefix = targetZipDir.entry == null ? "" : targetZipDir.entry;
        String targetZipCanonical = targetZipDir.archive.getCanonicalPath();
        // 防自包含死循环：禁止把目标 ZIP 文件自身塞进自己内部
        for (ManagerStore.Node src : sources) {
            if (src.archive == null && "file".equals(src.uri.getScheme())) {
                File f = new File(src.uri.getPath()).getCanonicalFile();
                if (f.getCanonicalPath().equals(targetZipCanonical)
                        || ManagerAlgorithms.withinRoot(f, targetZipDir.archive)) {
                    throw new IOException("不能将目标压缩包自身或其父目录添加到自身内部");
                }
            } else if (src.archive != null && src.archive.getCanonicalPath().equals(targetZipCanonical)) {
                throw new IOException("不支持同一压缩包内部自我复制");
            }
        }
        int[] addedCount = {0};
        long[] doneBytes = {0};
        try (ZipFile zip = openZip(targetZipDir.archive)) {
            Set<String> existingEntries = new HashSet<>();
            for (FileHeader fh : zip.getFileHeaders()) {
                String norm = normalizeEntryPath(fh.getFileName());
                if (norm != null) existingEntries.add(norm);
            }
            for (ManagerStore.Node src : sources) {
                if (progress != null && progress.isCancelled()) {
                    throw new InterruptedIOException("操作已取消");
                }
                addNodeRecursive(store, zip, targetZipDir.archive, src, basePrefix + src.name,
                        existingEntries, overwriteExisting, addedCount, doneBytes, progress, 0);
            }
        } catch (ZipException e) {
            throw new IOException("添加条目到 ZIP 失败：" + e.getMessage(), e);
        } finally {
            invalidateArchiveIndex(targetZipDir.archive);
        }
        return addedCount[0];
    }

    private static void addNodeRecursive(
            ManagerStore store,
            ZipFile zip,
            File archiveFile,
            ManagerStore.Node src,
            String entryPathInZip,
            Set<String> existingEntries,
            boolean overwriteExisting,
            int[] addedCount,
            long[] doneBytes,
            TaskProgress progress,
            int depth) throws Exception {
        if (depth > 128) throw new IOException("目录嵌套过深");
        if (progress != null && progress.isCancelled()) throw new InterruptedIOException("操作已取消");
        if (src.directory) {
            String dirEntry = entryPathInZip.endsWith("/") ? entryPathInZip : entryPathInZip + "/";
            List<ManagerStore.Node> children = store.list(src);
            if (children.isEmpty() && !existingEntries.contains(dirEntry)) {
                ZipParameters dirParams = buildParameters(archiveFile, CompressionLevel.NORMAL);
                dirParams.setFileNameInZip(dirEntry);
                zip.addStream(new ByteArrayInputStream(new byte[0]), dirParams);
                existingEntries.add(dirEntry);
                addedCount[0]++;
            }
            for (ManagerStore.Node child : children) {
                addNodeRecursive(store, zip, archiveFile, child, dirEntry + child.name,
                        existingEntries, overwriteExisting, addedCount, doneBytes, progress, depth + 1);
            }
            return;
        }
        String finalEntry = entryPathInZip;
        if (!overwriteExisting && existingEntries.contains(finalEntry)) {
            return; // 跳过同名条目
        }
        if (progress != null) progress.onStep(src.name, doneBytes[0], -1);
        ZipParameters params = buildParameters(archiveFile, CompressionLevel.NORMAL);
        params.setFileNameInZip(finalEntry);
        params.setOverrideExistingFilesInZip(true);
        try (InputStream rawIn = store.input(src)) {
            InputStream tracked = progress == null ? rawIn : new FilterInputStream(rawIn) {
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (progress.isCancelled()) throw new InterruptedIOException("操作已取消");
                    int n = super.read(b, off, len);
                    if (n > 0) {
                        doneBytes[0] += n;
                        progress.onStep(src.name, doneBytes[0], -1);
                    }
                    return n;
                }
            };
            zip.addStream(tracked, params);
        }
        existingEntries.add(finalEntry);
        addedCount[0]++;
    }

    /**
     * 在双窗中将选中的多个节点（文件与文件夹）打包为全新的 {@code .zip} 归档，输出到指定目录（本地或 SAF）。
     */
    public static ManagerStore.Node packToNewZip(
            ManagerStore store,
            List<ManagerStore.Node> sources,
            ManagerStore.Node targetDir,
            String zipFileName,
            int levelChoice, // 0=仅存储, 1=标准压缩, 2=极限压缩
            char[] password,
            TaskProgress progress) throws Exception {
        if (targetDir.archive != null || !targetDir.directory) {
            throw new IOException("请选择普通的本地或文档目录存放新压缩包");
        }
        String cleanName = zipFileName == null ? "" : zipFileName.trim();
        if (cleanName.isEmpty()) throw new IOException("压缩包名称不能为空");
        if (!cleanName.toLowerCase(Locale.ROOT).endsWith(".zip")) cleanName += ".zip";
        ManagerAlgorithms.safeName(cleanName);

        CompressionMethod method = levelChoice == 0 ? CompressionMethod.STORE : CompressionMethod.DEFLATE;
        CompressionLevel level = levelChoice == 2 ? CompressionLevel.MAXIMUM : CompressionLevel.NORMAL;
        boolean encrypt = password != null && password.length > 0;
        long[] doneBytes = {0};

        ManagerStore.Node created = store.create(targetDir, cleanName, false, "application/zip");
        boolean ok = false;
        try (OutputStream rawOut = store.output(created);
             ZipOutputStream zos = new ZipOutputStream(rawOut, encrypt ? password : null)) {
            for (ManagerStore.Node src : sources) {
                writeNodeToZipStream(store, zos, src, src.name, method, level, encrypt, doneBytes, progress, 0);
            }
            ok = true;
        } finally {
            if (!ok) {
                try {
                    store.delete(created);
                } catch (Exception ignored) {}
            }
        }
        if ("file".equals(created.uri.getScheme())) {
            File localZip = new File(created.uri.getPath());
            invalidateIndex(localZip);
            ManagerStore.Node refreshed = store.local(localZip);
            refreshed.parent = targetDir;
            if (encrypt) rememberPassword(localZip, password);
            return refreshed;
        }
        return created;
    }

    private static void writeNodeToZipStream(
            ManagerStore store,
            ZipOutputStream zos,
            ManagerStore.Node src,
            String relativePath,
            CompressionMethod method,
            CompressionLevel level,
            boolean encrypt,
            long[] doneBytes,
            TaskProgress progress,
            int depth) throws Exception {
        if (depth > 128) throw new IOException("目录嵌套过深");
        if (progress != null && progress.isCancelled()) throw new InterruptedIOException("操作已取消");
        if (src.directory) {
            String folderPath = relativePath.endsWith("/") ? relativePath : relativePath + "/";
            List<ManagerStore.Node> children = store.list(src);
            if (children.isEmpty()) {
                ZipParameters dirParams = new ZipParameters();
                dirParams.setFileNameInZip(folderPath);
                dirParams.setCompressionMethod(CompressionMethod.STORE);
                zos.putNextEntry(dirParams);
                zos.closeEntry();
                return;
            }
            for (ManagerStore.Node child : children) {
                writeNodeToZipStream(store, zos, child, folderPath + child.name,
                        method, level, encrypt, doneBytes, progress, depth + 1);
            }
            return;
        }
        if (progress != null) progress.onStep(src.name, doneBytes[0], -1);
        ZipParameters params = new ZipParameters();
        params.setFileNameInZip(relativePath);
        params.setCompressionMethod(method);
        params.setCompressionLevel(level);
        if (encrypt) {
            params.setEncryptFiles(true);
            params.setEncryptionMethod(EncryptionMethod.AES);
            params.setAesKeyStrength(AesKeyStrength.KEY_STRENGTH_256);
            params.setAesVersion(AesVersion.TWO);
        }
        // STORE 无压缩模式需要预先计算 CRC32 和未压缩大小
        if (method == CompressionMethod.STORE) {
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            long size = 0;
            byte[] buf = new byte[65536];
            try (InputStream in = store.input(src)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (progress != null && progress.isCancelled()) throw new InterruptedIOException("操作已取消");
                    if (n == 0) continue;
                    crc.update(buf, 0, n);
                    size += n;
                }
            }
            params.setEntryCRC(crc.getValue());
            params.setEntrySize(size);
        }
        zos.putNextEntry(params);
        byte[] buffer = new byte[65536];
        try (InputStream in = store.input(src)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (progress != null && progress.isCancelled()) throw new InterruptedIOException("操作已取消");
                if (n == 0) continue;
                zos.write(buffer, 0, n);
                doneBytes[0] += n;
                if (progress != null) progress.onStep(src.name, doneBytes[0], -1);
            }
        }
        zos.closeEntry();
    }

    private static ZipParameters buildParameters(File zipFile, CompressionLevel level) {
        ZipParameters params = new ZipParameters();
        params.setCompressionMethod(CompressionMethod.DEFLATE);
        params.setCompressionLevel(level);
        char[] pw = rememberedPassword(zipFile);
        if (pw != null && pw.length > 0) {
            params.setEncryptFiles(true);
            params.setEncryptionMethod(EncryptionMethod.AES);
            params.setAesKeyStrength(AesKeyStrength.KEY_STRENGTH_256);
            params.setAesVersion(AesVersion.TWO);
        }
        return params;
    }

    private static void ensureModifiable(File zipFile) throws IOException {
        if (zipFile == null || !zipFile.isFile()) throw new IOException("目标压缩包文件不存在");
        if (!zipFile.canWrite()) throw new IOException("该压缩包所在存储位置为只读，无法原地修改");
    }
}
