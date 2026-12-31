package cn.xianhua.pocketkit.packs;

import cn.xianhua.pocketkit.core.MiniJson;
import cn.xianhua.pocketkit.core.ToolException;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 可选扩展工具包本地存储管理（纯 Java 17，无 Android 依赖）。
 *
 * <p>目录结构：{@code <root>/<packId>/<version>/<packId>-<version>.pkpack}，
 * 索引文件：{@code <root>/installed-packs.json}。
 * 采用临时文件落盘、字节数与 SHA-256 校验、{@link FileChannel#force(boolean)} 刷盘、
 * {@link StandardCopyOption#ATOMIC_MOVE} 原子发布，失败时保证清理临时文件。
 */
public final class PackStore {
    public static final String DIR_NAME = "tool_packs";
    public static final String INDEX_FILE = "installed-packs.json";
    public static final long MAX_PACK_BYTES = 100L * 1024L * 1024L;

    public interface PackSource {
        InputStream open() throws IOException;
    }

    public interface ProgressListener {
        void onProgress(long bytesRead, long totalBytes);
    }

    public static final class InstalledPack {
        public final String packId;
        public final String toolId;
        public final String name;
        public final String category;
        public final String description;
        public final String version;
        public final String fileName;
        public final long bytes;
        public final String sha256;
        public final String module;
        public final long installedAtMs;

        public InstalledPack(String packId, String toolId, String name, String category,
                             String description, String version, String fileName, long bytes,
                             String sha256, String module, long installedAtMs) {
            this.packId = packId;
            this.toolId = toolId;
            this.name = name;
            this.category = category;
            this.description = description;
            this.version = version;
            this.fileName = fileName;
            this.bytes = bytes;
            this.sha256 = sha256;
            this.module = module == null ? "" : module;
            this.installedAtMs = installedAtMs;
        }
    }

    private final Path rootDir;
    private final Object indexLock = new Object();

    public PackStore(Path rootDir) {
        if (rootDir == null) {
            throw new IllegalArgumentException("rootDir must not be null");
        }
        this.rootDir = rootDir.toAbsolutePath().normalize();
    }

    public Path rootDir() {
        return rootDir;
    }

    public Path indexPath() {
        return rootDir.resolve(INDEX_FILE);
    }

    public Path packDir(String packId) throws IOException {
        validatePackId(packId);
        return resolveContained(rootDir, packId);
    }

    public Path versionDir(String packId, String version) throws IOException {
        validateVersion(version);
        return resolveContained(packDir(packId), version);
    }

    /**
     * 原子安装指定扩展包。流式写入临时文件并实时计算字节数与 SHA-256，校验通过后刷盘并原子发布。
     */
    public InstalledPack install(PackCatalog.PackSpec spec, PackSource source, ProgressListener listener) throws IOException {
        if (spec == null || source == null) {
            throw new IOException("扩展包参数或数据源为空");
        }
        validatePackId(spec.packId);
        validateVersion(spec.version);
        validateSha256(spec.sha256);
        if (spec.expectedBytes <= 0 || spec.expectedBytes > MAX_PACK_BYTES) {
            throw new IOException("扩展包声明大小超出允许范围");
        }

        Path pDir = packDir(spec.packId);
        Path vDir = versionDir(spec.packId, spec.version);
        Files.createDirectories(vDir);

        String fileName = spec.assetFileName();
        Path target = resolveContained(vDir, fileName);
        Path tmp = Files.createTempFile(vDir, spec.packId + "-", ".tmp");
        try {
            MessageDigest md = sha256();
            long bytes = 0L;
            try (InputStream in = source.open();
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                if (in == null) {
                    throw new IOException("无法打开扩展包数据流");
                }
                byte[] buffer = new byte[32768];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    bytes += count;
                    if (bytes > spec.expectedBytes || bytes > MAX_PACK_BYTES) {
                        throw new IOException("扩展包体积超过声明大小上限");
                    }
                    md.update(buffer, 0, count);
                    out.write(buffer, 0, count);
                    if (listener != null) {
                        listener.onProgress(bytes, spec.expectedBytes);
                    }
                }
                out.flush();
            }
            if (bytes != spec.expectedBytes) {
                throw new IOException("扩展包字节数校验失败（期望 " + spec.expectedBytes + " B，实际 " + bytes + " B）");
            }
            String actualSha = hex(md.digest());
            if (!actualSha.equalsIgnoreCase(spec.sha256)) {
                throw new IOException("扩展包 SHA-256 校验失败");
            }
            forceFile(tmp);

            InstalledPack record = new InstalledPack(
                    spec.packId,
                    spec.toolId,
                    spec.name,
                    spec.category,
                    spec.description,
                    spec.version,
                    fileName,
                    bytes,
                    actualSha,
                    spec.module,
                    System.currentTimeMillis());

            synchronized (indexLock) {
                atomicMove(tmp, target);
                cleanupOldVersions(pDir, spec.version);
                Map<String, InstalledPack> current = readIndexLocked();
                current.put(spec.packId, record);
                writeIndexAtomicLocked(current);
            }
            return record;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * 一键卸载扩展包：彻底删除 {@code <root>/<packId>/} 并原子更新 {@code installed-packs.json}。
     * 不触碰任何用户文件、置顶或偏好设置。
     */
    public boolean uninstall(String packId) throws IOException {
        validatePackId(packId);
        synchronized (indexLock) {
            Map<String, InstalledPack> current = readIndexLocked();
            boolean existed = current.remove(packId) != null;
            Path pDir = packDir(packId);
            boolean dirExisted = Files.exists(pDir, LinkOption.NOFOLLOW_LINKS);
            if (dirExisted) {
                deleteRecursively(pDir);
            }
            if (existed || Files.exists(indexPath(), LinkOption.NOFOLLOW_LINKS)) {
                writeIndexAtomicLocked(current);
            }
            return existed || dirExisted;
        }
    }

    public List<InstalledPack> listInstalled() {
        synchronized (indexLock) {
            Map<String, InstalledPack> map = readIndexLocked();
            List<InstalledPack> active = new ArrayList<>(map.size());
            for (InstalledPack pack : map.values()) {
                if (payloadExists(pack)) {
                    active.add(pack);
                }
            }
            return Collections.unmodifiableList(active);
        }
    }

    public InstalledPack getInstalled(String packId) {
        if (packId == null) return null;
        synchronized (indexLock) {
            InstalledPack pack = readIndexLocked().get(packId);
            return (pack != null && payloadExists(pack)) ? pack : null;
        }
    }

    public InstalledPack getInstalledByToolId(String toolId) {
        if (toolId == null) return null;
        for (InstalledPack pack : listInstalled()) {
            if (toolId.equals(pack.toolId)) {
                return pack;
            }
        }
        return null;
    }

    public boolean isToolInstalled(String toolId) {
        return getInstalledByToolId(toolId) != null;
    }

    /** 返回单个扩展包目录 {@code <root>/<packId>/} 的精确磁盘字节占用。 */
    public long packDiskBytes(String packId) {
        if (packId == null || !isValidPackId(packId)) return 0L;
        try {
            Path pDir = packDir(packId);
            return directoryBytes(pDir);
        } catch (IOException ignored) {
            return 0L;
        }
    }

    /** 返回所有扩展包目录的总磁盘字节占用（不含索引文件；全部卸载后为 0 B）。 */
    public long totalDiskBytes() {
        if (!Files.isDirectory(rootDir, LinkOption.NOFOLLOW_LINKS)) return 0L;
        long total = 0L;
        try (Stream<Path> children = Files.list(rootDir)) {
            List<Path> dirs = new ArrayList<>();
            children.forEach(dirs::add);
            for (Path child : dirs) {
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    total += directoryBytes(child);
                }
            }
        } catch (IOException ignored) {
            return 0L;
        }
        return total;
    }

    private boolean payloadExists(InstalledPack pack) {
        try {
            Path file = resolveContained(versionDir(pack.packId, pack.version), pack.fileName);
            return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ignored) {
            return false;
        }
    }

    private void cleanupOldVersions(Path packDir, String keepVersion) {
        if (!Files.isDirectory(packDir, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> children = Files.list(packDir)) {
            List<Path> entries = new ArrayList<>();
            children.forEach(entries::add);
            for (Path entry : entries) {
                Path name = entry.getFileName();
                if (name != null && !keepVersion.equals(name.toString())) {
                    deleteRecursively(entry);
                }
            }
        } catch (IOException ignored) {
            // Best-effort cleanup of superseded versions; current version is already published.
        }
    }

    private Map<String, InstalledPack> readIndexLocked() {
        Map<String, InstalledPack> result = new LinkedHashMap<>();
        Path idx = indexPath();
        if (!Files.isRegularFile(idx, LinkOption.NOFOLLOW_LINKS)) {
            return result;
        }
        try {
            String raw = new String(Files.readAllBytes(idx), StandardCharsets.UTF_8);
            if (raw.trim().isEmpty()) return result;
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(raw));
            Object packsObj = root.get("packs");
            if (!(packsObj instanceof List)) return result;
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) packsObj;
            for (Object item : list) {
                if (!(item instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> obj = (Map<String, Object>) item;
                String packId = str(obj.get("packId"));
                String toolId = str(obj.get("toolId"));
                String name = str(obj.get("name"));
                String category = str(obj.get("category"));
                String description = str(obj.get("description"));
                String version = str(obj.get("version"));
                String fileName = str(obj.get("fileName"));
                String sha256 = str(obj.get("sha256"));
                String module = str(obj.get("module"));
                long bytes = num(obj.get("bytes"));
                long installedAtMs = num(obj.get("installedAtMs"));
                if (!isValidPackId(packId) || !isValidVersion(version) || fileName.isEmpty()) continue;
                result.put(packId, new InstalledPack(
                        packId, toolId, name, category, description, version,
                        fileName, bytes, sha256, module, installedAtMs));
            }
        } catch (IOException | ToolException ignored) {
            return new LinkedHashMap<>();
        }
        return result;
    }

    private void writeIndexAtomicLocked(Map<String, InstalledPack> packs) throws IOException {
        Files.createDirectories(rootDir);
        String json = serializeIndex(packs);
        Path tmp = Files.createTempFile(rootDir, "installed-packs-", ".tmp");
        try {
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            forceFile(tmp);
            atomicMove(tmp, indexPath());
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String serializeIndex(Map<String, InstalledPack> packs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"schemaVersion\":1,\"packs\":[");
        boolean first = true;
        for (InstalledPack p : packs.values()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('{')
                    .append("\"packId\":").append(quote(p.packId)).append(',')
                    .append("\"toolId\":").append(quote(p.toolId)).append(',')
                    .append("\"name\":").append(quote(p.name)).append(',')
                    .append("\"category\":").append(quote(p.category)).append(',')
                    .append("\"description\":").append(quote(p.description)).append(',')
                    .append("\"version\":").append(quote(p.version)).append(',')
                    .append("\"fileName\":").append(quote(p.fileName)).append(',')
                    .append("\"bytes\":").append(p.bytes).append(',')
                    .append("\"sha256\":").append(quote(p.sha256)).append(',')
                    .append("\"module\":").append(quote(p.module)).append(',')
                    .append("\"installedAtMs\":").append(p.installedAtMs)
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String quote(String value) {
        String text = value == null ? "" : value;
        StringBuilder sb = new StringBuilder(text.length() + 2);
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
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
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String str(Object value) {
        return value instanceof String ? (String) value : "";
    }

    private static long num(Object value) {
        if (value instanceof BigDecimal) {
            try {
                return ((BigDecimal) value).longValueExact();
            } catch (ArithmeticException ignored) {
                return ((BigDecimal) value).longValue();
            }
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        return 0L;
    }

    private static long directoryBytes(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return 0L;
        if (Files.isRegularFile(dir, LinkOption.NOFOLLOW_LINKS)) return Files.size(dir);
        long[] sum = {0L};
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.forEach(path -> {
                try {
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        sum[0] += Files.size(path);
                    }
                } catch (IOException ignored) {
                    // Ignore transient unreadable entries.
                }
            });
        }
        return sum[0];
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> toDelete = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(toDelete::add);
        }
        for (Path entry : toDelete) {
            Files.deleteIfExists(entry);
        }
    }

    private static void forceFile(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            throw new IOException("文件系统不支持原子发布", e);
        }
    }

    private static Path resolveContained(Path base, String child) throws IOException {
        Path resolved = base.resolve(child).normalize();
        if (!resolved.startsWith(base)) {
            throw new IOException("非法路径片段：" + child);
        }
        return resolved;
    }

    private static boolean isValidPackId(String packId) {
        return packId != null && packId.matches("[a-zA-Z0-9_-]{1,48}");
    }

    private static void validatePackId(String packId) throws IOException {
        if (!isValidPackId(packId)) {
            throw new IOException("无效扩展包标识：" + packId);
        }
    }

    private static boolean isValidVersion(String version) {
        return version != null && version.matches("[0-9A-Za-z._-]{1,32}") && !version.contains("..");
    }

    private static void validateVersion(String version) throws IOException {
        if (!isValidVersion(version)) {
            throw new IOException("无效扩展包版本号：" + version);
        }
    }

    private static void validateSha256(String sha256) throws IOException {
        if (sha256 == null || !sha256.matches("[0-9a-fA-F]{64}")) {
            throw new IOException("无效扩展包 SHA-256 摘要");
        }
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return out.toString();
    }
}
