package cn.xianhua.pocketkit.manager;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import cn.xianhua.pocketkit.ManagerStore;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 持久化 SQLite 压缩包虚拟目录索引缓存（存放在应用 {@code cacheDir/manager-archive-index/index.db}）。
 *
 * <p>设计目标：
 * <ul>
 *   <li>单次扫描整包后在单个事务内批量写入目录树与预计算的 {@code childCount}，后续目录切换与递归搜索仅按
 *       {@code (archive_id, parent_prefix)} 索引查询当前层级子节点，避免重复扫描与大堆内存占用；</li>
 *   <li>按 {@code (canonical_path, mtime, size, password_fingerprint)} 校验缓存有效性，文件变更或包内修改时自动失效；</li>
 *   <li>永不在 SQLite 中存储明文密码；默认关闭加密归档落盘缓存，避免密码保护的条目名称泄露到磁盘；</li>
 *   <li>有界磁盘配额（默认 32 MiB）与 LRU 淘汰 + VACUUM 回收；任意 SQLite 异常均优雅降级回直接扫描。</li>
 * </ul>
 */
public final class ArchiveIndexStore {

    public static final String CACHE_SUBDIR = "manager-archive-index";
    public static final String DB_FILE_NAME = "index.db";
    public static final int SCHEMA_VERSION = 1;
    public static final long DEFAULT_MAX_BYTES = 32L * 1024 * 1024; // 32 MiB
    public static final int DEFAULT_MAX_ARCHIVES = 256;
    private static final long DEFAULT_TOUCH_INTERVAL_MS = 1000L;

    public static final String SQL_CREATE_ARCHIVES =
            "CREATE TABLE IF NOT EXISTS archives ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "canonical_path TEXT NOT NULL UNIQUE, "
                    + "mtime INTEGER NOT NULL, "
                    + "size INTEGER NOT NULL, "
                    + "password_fingerprint TEXT NOT NULL, "
                    + "last_access_ms INTEGER NOT NULL, "
                    + "entry_count INTEGER NOT NULL"
                    + ")";

    public static final String SQL_CREATE_ENTRIES =
            "CREATE TABLE IF NOT EXISTS entries ("
                    + "archive_id INTEGER NOT NULL, "
                    + "parent_prefix TEXT NOT NULL, "
                    + "name TEXT NOT NULL, "
                    + "entry_path TEXT NOT NULL, "
                    + "raw_entry TEXT NOT NULL, "
                    + "is_dir INTEGER NOT NULL, "
                    + "size INTEGER NOT NULL, "
                    + "compressed_size INTEGER NOT NULL, "
                    + "modified INTEGER NOT NULL, "
                    + "encrypted INTEGER NOT NULL, "
                    + "child_count INTEGER NOT NULL, "
                    + "PRIMARY KEY (archive_id, parent_prefix, name), "
                    + "FOREIGN KEY (archive_id) REFERENCES archives(id) ON DELETE CASCADE"
                    + ")";

    public static final String SQL_CREATE_ENTRIES_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_entries_archive_parent "
                    + "ON entries (archive_id, parent_prefix)";

    public static final String SQL_CREATE_ARCHIVES_LRU_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_archives_lru "
                    + "ON archives (last_access_ms)";

    private static final byte[] PROCESS_SALT = generateProcessSalt();
    private static final Map<String, ArchiveIndexStore> INSTANCES = new ConcurrentHashMap<>();

    private final Backend backend;
    private final long maxBytes;
    private final int maxArchives;
    private final long touchIntervalMs;
    private final boolean cacheEncryptedArchives;

    /** 索引条目值对象（纯 Java，不持有 Android Context/Uri 引用）。 */
    public static final class IndexedEntry {
        public final String parentPrefix;
        public final String name;
        public final String entryPath;
        public final String rawEntry;
        public final boolean directory;
        public final long size;
        public final long compressedSize;
        public final long modified;
        public final boolean encrypted;
        public final int childCount;

        public IndexedEntry(
                String parentPrefix,
                String name,
                String entryPath,
                String rawEntry,
                boolean directory,
                long size,
                long compressedSize,
                long modified,
                boolean encrypted,
                int childCount) {
            this.parentPrefix = parentPrefix;
            this.name = name;
            this.entryPath = entryPath;
            this.rawEntry = rawEntry;
            this.directory = directory;
            this.size = size;
            this.compressedSize = compressedSize;
            this.modified = modified;
            this.encrypted = encrypted;
            this.childCount = childCount;
        }
    }

    /** 归档元数据键。 */
    public static final class ArchiveKey {
        public final String canonicalPath;
        public final long mtime;
        public final long size;
        public final String passwordFingerprint;

        public ArchiveKey(String canonicalPath, long mtime, long size, String passwordFingerprint) {
            this.canonicalPath = canonicalPath;
            this.mtime = mtime;
            this.size = size;
            this.passwordFingerprint = passwordFingerprint == null ? "" : passwordFingerprint;
        }
    }

    /**
     * 底层存储后端接口。生产环境由 {@link AndroidSqliteBackend} 实现；
     * 纯 JVM 测试可注入真实 sqlite3 或模拟故障后端以验证配额、失效与降级逻辑。
     */
    public interface Backend {
        /**
         * 查询指定归档在 {@code parentPrefix} 下的直接子节点。
         *
         * @return 命中返回子节点列表（空目录返回空列表）；未命中或校验失败返回 {@code null}。
         */
        List<IndexedEntry> queryChildren(ArchiveKey key, String parentPrefix, long nowMs, long touchIntervalMs)
                throws Exception;

        /**
         * 在单事务内替换写入整个归档索引并执行配额淘汰。
         */
        void replaceArchive(ArchiveKey key, List<IndexedEntry> entries, long nowMs, long maxBytes, int maxArchives)
                throws Exception;

        /** 按规范路径删除指定归档的索引行。 */
        void invalidatePath(String canonicalPath) throws Exception;

        /** 删除所有带非空密码指纹的归档索引。 */
        void invalidatePasswordProtected() throws Exception;

        /** 清空并移除底层数据库文件。 */
        void clearAll() throws Exception;

        /** 返回当前缓存占用的磁盘字节数（用于配额监控与测试）。 */
        long storageSizeBytes() throws Exception;

        /** 返回当前缓存的归档数量（用于测试）。 */
        int archiveCount() throws Exception;

        void close();
    }

    private ArchiveIndexStore(
            Backend backend,
            long maxBytes,
            int maxArchives,
            long touchIntervalMs,
            boolean cacheEncryptedArchives) {
        this.backend = backend;
        this.maxBytes = Math.max(4096L, maxBytes);
        this.maxArchives = Math.max(1, maxArchives);
        this.touchIntervalMs = Math.max(0L, touchIntervalMs);
        this.cacheEncryptedArchives = cacheEncryptedArchives;
    }

    /** 获取或创建与当前应用 {@code cacheDir} 绑定的持久化索引库实例（延迟打开 SQLite）。 */
    public static ArchiveIndexStore forContext(Context context) {
        if (context == null) return null;
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        File cacheDir = appCtx.getCacheDir();
        if (cacheDir == null) return null;
        File indexDir = new File(cacheDir, CACHE_SUBDIR);
        File dbFile = new File(indexDir, DB_FILE_NAME);
        String key = canonicalKey(dbFile);
        return INSTANCES.computeIfAbsent(key, k -> new ArchiveIndexStore(
                new AndroidSqliteBackend(appCtx, indexDir, dbFile),
                DEFAULT_MAX_BYTES,
                DEFAULT_MAX_ARCHIVES,
                DEFAULT_TOUCH_INTERVAL_MS,
                false));
    }

    /** 供测试或自定义配额使用的构造入口。 */
    public static ArchiveIndexStore createForTesting(
            Backend backend,
            long maxBytes,
            int maxArchives,
            long touchIntervalMs,
            boolean cacheEncryptedArchives) {
        return new ArchiveIndexStore(backend, maxBytes, maxArchives, touchIntervalMs, cacheEncryptedArchives);
    }

    public boolean isCacheEncryptedArchives() {
        return cacheEncryptedArchives;
    }

    /** 计算进程内加盐不可逆密码指纹（空密码返回空串，绝不存储明文密码）。 */
    public static String passwordFingerprint(char[] password) {
        if (password == null || password.length == 0) return "";
        byte[] pwBytes = new String(password).getBytes(StandardCharsets.UTF_8);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(PROCESS_SALT);
            md.update((byte) 0x3A);
            md.update(pwBytes);
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(Arrays.hashCode(pwBytes) ^ Arrays.hashCode(PROCESS_SALT));
        } finally {
            Arrays.fill(pwBytes, (byte) 0);
        }
    }

    public static ArchiveKey keyFor(File archiveFile, char[] password) {
        if (archiveFile == null) return null;
        return new ArchiveKey(
                canonicalKey(archiveFile),
                archiveFile.lastModified(),
                archiveFile.length(),
                passwordFingerprint(password));
    }

    /**
     * 从索引中读取 {@code dir} 的直接子节点并组装为 {@link ManagerStore.Node} 列表。
     *
     * @return 缓存命中返回节点列表；未命中、禁用加密缓存或 SQLite 出错时返回 {@code null} 以触发直接扫描。
     */
    public List<ManagerStore.Node> queryNodes(ManagerStore.Node dir, char[] password) {
        if (dir == null || dir.archive == null) return null;
        if (!cacheEncryptedArchives && password != null && password.length > 0) {
            return null;
        }
        ArchiveKey key = keyFor(dir.archive, password);
        String prefix = dir.entry == null ? "" : dir.entry;
        try {
            List<IndexedEntry> rows = backend.queryChildren(key, prefix, System.currentTimeMillis(), touchIntervalMs);
            if (rows == null) return null;
            List<ManagerStore.Node> result = new ArrayList<>(rows.size());
            for (IndexedEntry row : rows) {
                result.add(toNode(dir, row));
            }
            return result;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 将单次全量扫描结果写入索引。若归档包含加密条目且默认禁用加密落盘缓存，则不写入并清理旧记录。
     */
    public void putArchive(File archiveFile, char[] password, boolean containsEncrypted, List<IndexedEntry> entries) {
        if (archiveFile == null || entries == null) return;
        boolean hasPassword = password != null && password.length > 0;
        if (!cacheEncryptedArchives && (containsEncrypted || hasPassword)) {
            invalidate(archiveFile);
            return;
        }
        ArchiveKey key = keyFor(archiveFile, password);
        try {
            backend.replaceArchive(key, entries, System.currentTimeMillis(), maxBytes, maxArchives);
        } catch (Throwable ignored) {
            // 降级容错：写入失败不影响当前目录展示
        }
    }

    /** 归档发生原地修改或密码变化后立即失效其缓存行。 */
    public void invalidate(File archiveFile) {
        if (archiveFile == null) return;
        try {
            backend.invalidatePath(canonicalKey(archiveFile));
        } catch (Throwable ignored) {
            // 容错忽略
        }
    }

    /** 清理全部带密码指纹的缓存行（退出或清除已记忆密码时调用）。 */
    public void invalidatePasswordProtected() {
        try {
            backend.invalidatePasswordProtected();
        } catch (Throwable ignored) {
            // 容错忽略
        }
    }

    /** 清空并删除索引数据库文件（在 {@link ManagerStore#clearCache()} 中调用）。 */
    public void clearAll() {
        try {
            backend.clearAll();
        } catch (Throwable ignored) {
            // 容错忽略
        }
    }

    public long storageSizeBytes() {
        try {
            return backend.storageSizeBytes();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public int archiveCount() {
        try {
            return backend.archiveCount();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public void close() {
        try {
            backend.close();
        } catch (Throwable ignored) {
            // 容错忽略
        }
    }

    public static ManagerStore.Node toNode(ManagerStore.Node parentDir, IndexedEntry row) {
        ManagerStore.Node n = new ManagerStore.Node();
        n.uri = parentDir.uri;
        n.archive = parentDir.archive;
        n.archiveStaged = parentDir.archiveStaged;
        n.archiveWritable = !parentDir.archiveLibarchive && parentDir.archiveWritable;
        n.archiveLibarchive = parentDir.archiveLibarchive;
        n.parent = parentDir;
        n.name = row.name;
        n.directory = row.directory;
        n.entry = row.entryPath;
        n.rawArchiveEntry = row.rawEntry;
        n.size = row.directory ? -1 : row.size;
        n.compressedSize = row.directory ? -1 : row.compressedSize;
        n.encrypted = row.encrypted;
        n.mime = ManagerStore.mime(row.name);
        n.modified = row.modified;
        n.childCount = row.directory ? row.childCount : -1;
        return n;
    }

    /**
     * 单次流式扫描期间构建完整归档目录树的轻量构建器：
     * 自动补全隐式父目录、处理文件升级为目录冲突并精确预计算每个目录的 {@code childCount}。
     */
    public static final class IndexBuilder {
        private static final class MutableEntry {
            final String parentPrefix;
            final String name;
            String entryPath;
            String rawEntry;
            boolean directory;
            long size;
            long compressedSize;
            long modified;
            boolean encrypted;

            MutableEntry(
                    String parentPrefix,
                    String name,
                    String entryPath,
                    String rawEntry,
                    boolean directory,
                    long size,
                    long compressedSize,
                    long modified,
                    boolean encrypted) {
                this.parentPrefix = parentPrefix;
                this.name = name;
                this.entryPath = entryPath;
                this.rawEntry = rawEntry;
                this.directory = directory;
                this.size = size;
                this.compressedSize = compressedSize;
                this.modified = modified;
                this.encrypted = encrypted;
            }
        }

        private final Map<String, Map<String, MutableEntry>> byParent = new HashMap<>();
        private boolean anyEncrypted;

        public void addEntry(
                String normalizedPath,
                String rawName,
                boolean explicitDirectory,
                long size,
                long compressedSize,
                long modified,
                boolean encrypted) {
            if (encrypted) anyEncrypted = true;
            if (normalizedPath == null || normalizedPath.isEmpty()) return;

            boolean endsWithSlash = normalizedPath.endsWith("/");
            boolean isDir = endsWithSlash || explicitDirectory;
            String trimmed = endsWithSlash
                    ? normalizedPath.substring(0, normalizedPath.length() - 1)
                    : normalizedPath;
            if (trimmed.isEmpty()) return;

            int start = 0;
            String parentPrefix = "";
            while (start < trimmed.length()) {
                int slash = trimmed.indexOf('/', start);
                boolean isLast = slash < 0;
                String segment = isLast ? trimmed.substring(start) : trimmed.substring(start, slash);
                if (!segment.isEmpty()) {
                    boolean segIsDir = !isLast || isDir;
                    String segEntryPath = parentPrefix + segment + (segIsDir ? "/" : "");
                    Map<String, MutableEntry> siblings =
                            byParent.computeIfAbsent(parentPrefix, k -> new LinkedHashMap<>());
                    MutableEntry existing = siblings.get(segment);
                    if (existing == null) {
                        siblings.put(segment, new MutableEntry(
                                parentPrefix,
                                segment,
                                segEntryPath,
                                segIsDir ? segEntryPath : rawName,
                                segIsDir,
                                segIsDir ? -1L : size,
                                segIsDir ? -1L : compressedSize,
                                isLast ? modified : 0L,
                                isLast && encrypted));
                    } else if (segIsDir && !existing.directory) {
                        existing.directory = true;
                        existing.entryPath = segEntryPath;
                        existing.rawEntry = segEntryPath;
                        existing.size = -1L;
                        existing.compressedSize = -1L;
                        if (isLast && modified != 0L) existing.modified = modified;
                        if (isLast && encrypted) existing.encrypted = true;
                    } else if (segIsDir && isLast) {
                        if (existing.modified == 0L && modified != 0L) existing.modified = modified;
                        if (encrypted) existing.encrypted = true;
                    }
                    parentPrefix = segEntryPath;
                }
                if (isLast) break;
                start = slash + 1;
            }
        }

        public boolean hasEncryptedEntries() {
            return anyEncrypted;
        }

        /** 生成包含精确 {@code childCount} 的扁平索引列表，供单事务写入 SQLite。 */
        public List<IndexedEntry> buildAll() {
            int total = 0;
            for (Map<String, MutableEntry> children : byParent.values()) {
                total += children.size();
            }
            if (total == 0) return Collections.emptyList();
            List<IndexedEntry> result = new ArrayList<>(total);
            for (Map<String, MutableEntry> children : byParent.values()) {
                for (MutableEntry m : children.values()) {
                    int childCount = -1;
                    if (m.directory) {
                        Map<String, MutableEntry> grand = byParent.get(m.entryPath);
                        childCount = grand == null ? 0 : grand.size();
                    }
                    result.add(new IndexedEntry(
                            m.parentPrefix,
                            m.name,
                            m.entryPath,
                            m.rawEntry,
                            m.directory,
                            m.size,
                            m.compressedSize,
                            m.modified,
                            m.encrypted,
                            childCount));
                }
            }
            return result;
        }

        /** 直接从当前构建结果提取指定目录的子节点列表（无需再额外查询 SQLite）。 */
        public List<ManagerStore.Node> buildNodesFor(ManagerStore.Node dir) {
            String prefix = dir.entry == null ? "" : dir.entry;
            Map<String, MutableEntry> children = byParent.get(prefix);
            if (children == null || children.isEmpty()) return new ArrayList<>();
            List<ManagerStore.Node> result = new ArrayList<>(children.size());
            for (MutableEntry m : children.values()) {
                int childCount = -1;
                if (m.directory) {
                    Map<String, MutableEntry> grand = byParent.get(m.entryPath);
                    childCount = grand == null ? 0 : grand.size();
                }
                IndexedEntry row = new IndexedEntry(
                        m.parentPrefix,
                        m.name,
                        m.entryPath,
                        m.rawEntry,
                        m.directory,
                        m.size,
                        m.compressedSize,
                        m.modified,
                        m.encrypted,
                        childCount);
                result.add(toNode(dir, row));
            }
            return result;
        }
    }

    /** 基于标准 Android SDK {@link SQLiteOpenHelper} 的持久化实现。 */
    static final class AndroidSqliteBackend implements Backend {
        private final Context context;
        private final File indexDir;
        private final File dbFile;
        private final Object writeLock = new Object();
        private volatile Helper helper;

        AndroidSqliteBackend(Context context, File indexDir, File dbFile) {
            this.context = context;
            this.indexDir = indexDir;
            this.dbFile = dbFile;
        }

        private Helper ensureHelper() throws IOException {
            Helper h = helper;
            if (h != null) return h;
            synchronized (writeLock) {
                h = helper;
                if (h != null) return h;
                if (!indexDir.exists() && !indexDir.mkdirs()) {
                    throw new IOException("无法创建压缩包索引缓存目录：" + indexDir);
                }
                h = new Helper(context, dbFile.getAbsolutePath());
                helper = h;
                return h;
            }
        }

        @Override
        public List<IndexedEntry> queryChildren(
                ArchiveKey key, String parentPrefix, long nowMs, long touchIntervalMs) throws Exception {
            Helper h = ensureHelper();
            SQLiteDatabase db = h.getReadableDatabase();
            long archiveId = -1L;
            long storedMtime = -1L;
            long storedSize = -1L;
            String storedFp = null;
            long storedLastAccess = 0L;

            try (Cursor c = db.query(
                    "archives",
                    new String[]{"id", "mtime", "size", "password_fingerprint", "last_access_ms"},
                    "canonical_path = ?",
                    new String[]{key.canonicalPath},
                    null, null, null, "1")) {
                if (!c.moveToFirst()) return null;
                archiveId = c.getLong(0);
                storedMtime = c.getLong(1);
                storedSize = c.getLong(2);
                storedFp = c.getString(3);
                storedLastAccess = c.getLong(4);
            }

            if (storedMtime != key.mtime
                    || storedSize != key.size
                    || !key.passwordFingerprint.equals(storedFp == null ? "" : storedFp)) {
                invalidatePath(key.canonicalPath);
                return null;
            }

            List<IndexedEntry> result = new ArrayList<>();
            try (Cursor c = db.query(
                    "entries",
                    new String[]{
                            "parent_prefix", "name", "entry_path", "raw_entry",
                            "is_dir", "size", "compressed_size", "modified", "encrypted", "child_count"
                    },
                    "archive_id = ? AND parent_prefix = ?",
                    new String[]{Long.toString(archiveId), parentPrefix},
                    null, null, null)) {
                while (c.moveToNext()) {
                    result.add(new IndexedEntry(
                            c.getString(0),
                            c.getString(1),
                            c.getString(2),
                            c.getString(3),
                            c.getInt(4) != 0,
                            c.getLong(5),
                            c.getLong(6),
                            c.getLong(7),
                            c.getInt(8) != 0,
                            c.getInt(9)));
                }
            }

            if (nowMs - storedLastAccess >= touchIntervalMs) {
                synchronized (writeLock) {
                    try {
                        SQLiteDatabase wdb = h.getWritableDatabase();
                        ContentValues cv = new ContentValues(1);
                        cv.put("last_access_ms", nowMs);
                        wdb.update("archives", cv, "id = ?", new String[]{Long.toString(archiveId)});
                    } catch (Throwable ignored) {
                        // 更新最近访问时间失败不影响本次命中结果
                    }
                }
            }
            return result;
        }

        @Override
        public void replaceArchive(
                ArchiveKey key, List<IndexedEntry> entries, long nowMs, long maxBytes, int maxArchives)
                throws Exception {
            synchronized (writeLock) {
                Helper h = ensureHelper();
                SQLiteDatabase db = h.getWritableDatabase();
                long newArchiveId = -1L;
                db.beginTransactionNonExclusive();
                try {
                    deleteByPathLocked(db, key.canonicalPath);

                    ContentValues cv = new ContentValues(6);
                    cv.put("canonical_path", key.canonicalPath);
                    cv.put("mtime", key.mtime);
                    cv.put("size", key.size);
                    cv.put("password_fingerprint", key.passwordFingerprint);
                    cv.put("last_access_ms", nowMs);
                    cv.put("entry_count", entries.size());
                    newArchiveId = db.insertOrThrow("archives", null, cv);

                    if (!entries.isEmpty()) {
                        SQLiteStatement stmt = db.compileStatement(
                                "INSERT OR REPLACE INTO entries ("
                                        + "archive_id, parent_prefix, name, entry_path, raw_entry, "
                                        + "is_dir, size, compressed_size, modified, encrypted, child_count"
                                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
                        try {
                            for (IndexedEntry e : entries) {
                                stmt.clearBindings();
                                stmt.bindLong(1, newArchiveId);
                                stmt.bindString(2, e.parentPrefix);
                                stmt.bindString(3, e.name);
                                stmt.bindString(4, e.entryPath);
                                stmt.bindString(5, e.rawEntry);
                                stmt.bindLong(6, e.directory ? 1L : 0L);
                                stmt.bindLong(7, e.size);
                                stmt.bindLong(8, e.compressedSize);
                                stmt.bindLong(9, e.modified);
                                stmt.bindLong(10, e.encrypted ? 1L : 0L);
                                stmt.bindLong(11, e.childCount);
                                stmt.executeInsert();
                            }
                        } finally {
                            stmt.close();
                        }
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }

                enforceQuotaLocked(db, newArchiveId, maxBytes, maxArchives);
            }
        }

        private void deleteByPathLocked(SQLiteDatabase db, String canonicalPath) {
            long existingId = -1L;
            try (Cursor c = db.query(
                    "archives", new String[]{"id"}, "canonical_path = ?",
                    new String[]{canonicalPath}, null, null, null, "1")) {
                if (c.moveToFirst()) existingId = c.getLong(0);
            }
            if (existingId >= 0L) {
                String idStr = Long.toString(existingId);
                db.delete("entries", "archive_id = ?", new String[]{idStr});
                db.delete("archives", "id = ?", new String[]{idStr});
            }
        }

        private void enforceQuotaLocked(SQLiteDatabase db, long keepArchiveId, long maxBytes, int maxArchives) {
            boolean deletedAny = false;
            while (true) {
                int count = queryArchiveCountLocked(db);
                long usedBytes = computeDbFilesSize();
                boolean overCount = count > maxArchives;
                boolean overBytes = usedBytes > maxBytes;
                if ((!overCount && !overBytes) || count <= 1) {
                    break;
                }
                long victimId = -1L;
                try (Cursor c = db.query(
                        "archives",
                        new String[]{"id"},
                        "id != ?",
                        new String[]{Long.toString(keepArchiveId)},
                        null, null,
                        "last_access_ms ASC, id ASC",
                        "1")) {
                    if (c.moveToFirst()) victimId = c.getLong(0);
                }
                if (victimId < 0L) break;
                db.beginTransactionNonExclusive();
                try {
                    String idStr = Long.toString(victimId);
                    db.delete("entries", "archive_id = ?", new String[]{idStr});
                    db.delete("archives", "id = ?", new String[]{idStr});
                    db.setTransactionSuccessful();
                    deletedAny = true;
                } finally {
                    db.endTransaction();
                }
            }

            if (deletedAny) {
                try {
                    if (computeDbFilesSize() > maxBytes || queryFreelistBytesLocked(db) > maxBytes / 4) {
                        db.execSQL("VACUUM");
                        try (Cursor ignored = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)) {
                            if (ignored != null) ignored.moveToFirst();
                        }
                    }
                } catch (Throwable ignored) {
                    // VACUUM 失败不影响数据一致性，后续写入会复用 freelist
                }
            }
        }

        private int queryArchiveCountLocked(SQLiteDatabase db) {
            try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM archives", null)) {
                return c.moveToFirst() ? c.getInt(0) : 0;
            }
        }

        private long queryFreelistBytesLocked(SQLiteDatabase db) {
            long freelist = 0L;
            long pageSize = 4096L;
            try (Cursor c = db.rawQuery("PRAGMA freelist_count", null)) {
                if (c.moveToFirst()) freelist = c.getLong(0);
            }
            try (Cursor c = db.rawQuery("PRAGMA page_size", null)) {
                if (c.moveToFirst()) pageSize = c.getLong(0);
            }
            return freelist * pageSize;
        }

        private long computeDbFilesSize() {
            long total = 0L;
            File[] files = indexDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile()) total += f.length();
                }
            }
            return total;
        }

        @Override
        public void invalidatePath(String canonicalPath) throws Exception {
            synchronized (writeLock) {
                if (helper == null && !dbFile.exists()) return;
                Helper h = ensureHelper();
                SQLiteDatabase db = h.getWritableDatabase();
                db.beginTransactionNonExclusive();
                try {
                    deleteByPathLocked(db, canonicalPath);
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            }
        }

        @Override
        public void invalidatePasswordProtected() throws Exception {
            synchronized (writeLock) {
                if (helper == null && !dbFile.exists()) return;
                Helper h = ensureHelper();
                SQLiteDatabase db = h.getWritableDatabase();
                db.beginTransactionNonExclusive();
                try {
                    db.execSQL("DELETE FROM entries WHERE archive_id IN "
                            + "(SELECT id FROM archives WHERE password_fingerprint != '')");
                    db.delete("archives", "password_fingerprint != ''", null);
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            }
        }

        @Override
        public void clearAll() throws Exception {
            synchronized (writeLock) {
                if (helper != null) {
                    try {
                        helper.close();
                    } catch (Throwable ignored) {}
                    helper = null;
                }
                File[] files = indexDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        f.delete();
                    }
                }
            }
        }

        @Override
        public long storageSizeBytes() {
            return computeDbFilesSize();
        }

        @Override
        public int archiveCount() throws Exception {
            if (helper == null && !dbFile.exists()) return 0;
            Helper h = ensureHelper();
            return queryArchiveCountLocked(h.getReadableDatabase());
        }

        @Override
        public void close() {
            synchronized (writeLock) {
                if (helper != null) {
                    helper.close();
                    helper = null;
                }
            }
        }

        private static final class Helper extends SQLiteOpenHelper {
            Helper(Context context, String dbPath) {
                super(context, dbPath, null, SCHEMA_VERSION);
            }

            @Override
            public void onConfigure(SQLiteDatabase db) {
                super.onConfigure(db);
                db.setForeignKeyConstraintsEnabled(true);
                db.enableWriteAheadLogging();
            }

            @Override
            public void onCreate(SQLiteDatabase db) {
                db.execSQL(SQL_CREATE_ARCHIVES);
                db.execSQL(SQL_CREATE_ENTRIES);
                db.execSQL(SQL_CREATE_ENTRIES_INDEX);
                db.execSQL(SQL_CREATE_ARCHIVES_LRU_INDEX);
            }

            @Override
            public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
                db.execSQL("DROP TABLE IF EXISTS entries");
                db.execSQL("DROP TABLE IF EXISTS archives");
                onCreate(db);
            }

            @Override
            public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
                onUpgrade(db, oldVersion, newVersion);
            }
        }
    }

    private static byte[] generateProcessSalt() {
        byte[] salt = new byte[32];
        new SecureRandom().nextBytes(salt);
        return salt;
    }

    static String canonicalKey(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            return f.getAbsolutePath();
        }
    }
}
