package cn.xianhua.pocketkit;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import cn.xianhua.pocketkit.manager.ArchiveIndexStore;
import cn.xianhua.pocketkit.manager.ArchiveVfs;
import java.io.*;
import java.nio.file.Files;
import java.util.*;

/**
 * 统一存储与节点模型：同时覆盖本地存储（含外置 SD/OTG 卷）、SAF 文档提供器（云盘/Termux）及免解压虚拟归档。
 */
public final class ManagerStore {
    private final Context context;
    private final ContentResolver resolver;
    private final ArchiveIndexStore archiveIndexStore;
    public static final long ARCHIVE_LIMIT = 1024L * 1024 * 1024; // 单次归档流安全上限提升至 1 GiB

    /** 同名文件冲突处理策略。 */
    public enum ConflictPolicy {
        /** 保留两者（自动加前缀/编号重命名，默认安全行为）。 */
        KEEP_BOTH,
        /** 覆盖目标已有同名文件（目录则合并）。 */
        OVERWRITE,
        /** 跳过已存在的同名项目。 */
        SKIP
    }

    /** 传输进度与取消监听接口。 */
    public interface TransferObserver {
        void onFileStart(String name, int currentIndex, int totalCount);
        void onBytesProgress(String name, long transferredBytes) throws IOException;
        boolean isCancelled();
    }

    public static final class Node {
        public Uri uri;
        public String name, mime;
        public boolean directory;
        public long size, modified, flags;
        public Node parent;
        public File archive;
        public String entry;
        // 增强属性（用于 MT 双窗高密度展示与压缩包直操）
        public String rawArchiveEntry;
        public boolean archiveStaged;
        public boolean archiveWritable;
        public boolean archiveLibarchive;
        public boolean encrypted;
        public long compressedSize = -1;
        public boolean symlink;
        public int mode = -1;
        public int childCount = -1;

        public String location() {
            return archive != null ? archive.getAbsolutePath() + "!/" + (entry == null ? "" : entry) : uri.toString();
        }

        /** 用于面包屑与路径栏的可读物理路径展示。 */
        public String displayPath() {
            if (archive != null) {
                String base = "file".equals(uri.getScheme()) ? uri.getPath() : archive.getName();
                String inner = (entry == null || entry.isEmpty()) ? "" : entry;
                return base + "!/" + inner;
            }
            if ("file".equals(uri.getScheme())) {
                return uri.getPath();
            }
            return uri.toString();
        }
    }

    public static final class Location {
        public final Node directory, target;
        public final List<Node> children;

        private Location(Node directory, List<Node> children, Node target) {
            this.directory = directory;
            this.children = children;
            this.target = target;
        }
    }

    /** 已挂载存储卷描述。 */
    public static final class StorageVolumeItem {
        public final String title;
        public final String subtitle;
        public final File rootDir;

        public StorageVolumeItem(String title, String subtitle, File rootDir) {
            this.title = title;
            this.subtitle = subtitle;
            this.rootDir = rootDir;
        }
    }

    public ManagerStore(Context context) {
        this.context = context;
        this.resolver = context.getContentResolver();
        this.archiveIndexStore = ArchiveIndexStore.forContext(context);
        if (this.archiveIndexStore != null) {
            ArchiveVfs.setIndexStore(this.archiveIndexStore);
        }
    }

    public ArchiveIndexStore archiveIndexStore() {
        return archiveIndexStore;
    }

    public Context context() {
        return context;
    }

    public Node local(File file) throws IOException {
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) {
            throw new FileNotFoundException(file.toString());
        }
        Node n = new Node();
        n.uri = Uri.fromFile(file);
        n.name = file.getName();
        if (n.name.isEmpty()) n.name = file.toString();
        n.symlink = Files.isSymbolicLink(file.toPath());
        n.directory = file.isDirectory();
        n.size = n.directory ? -1 : file.length();
        n.modified = file.lastModified();
        n.mime = n.directory ? DocumentsContract.Document.MIME_TYPE_DIR : mime(n.name);
        n.mode = ManagerAlgorithms.readLocalMode(file);
        if (n.directory && !n.symlink) {
            String[] names = file.list();
            if (names != null) n.childCount = names.length;
        }
        return n;
    }

    /**
     * 构造带完整可回退祖先链的本地目录节点（最高回退到所属存储卷根或应用专属根，绝不越过安全边界合成 /data）。
     */
    public Node localWithAncestors(File targetDir) throws Exception {
        File canonical = targetDir.getCanonicalFile();
        Node current = local(canonical);
        File boundary = resolveBoundaryRoot(canonical);
        if (boundary == null) return current;
        Node cursor = current;
        for (File anc = canonical.getParentFile();
             anc != null && ManagerAlgorithms.withinRoot(boundary, anc);
             anc = anc.getParentFile()) {
            if (!anc.canRead()) break;
            Node parentNode = local(anc);
            cursor.parent = parentNode;
            cursor = parentNode;
        }
        return current;
    }

    private File resolveBoundaryRoot(File file) throws Exception {
        File vol = volumeOf(file);
        if (vol != null) {
            boolean hasSharedAccess = Build.VERSION.SDK_INT >= 30
                    ? Environment.isExternalStorageManager()
                    : context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (hasSharedAccess) return vol;
            File extFiles = context.getExternalFilesDir(null);
            if (extFiles != null && ManagerAlgorithms.withinRoot(extFiles.getCanonicalFile(), file)) {
                return extFiles.getCanonicalFile();
            }
            return vol;
        }
        File internalFiles = context.getFilesDir().getCanonicalFile();
        if (ManagerAlgorithms.withinRoot(internalFiles, file)) return internalFiles;
        File cacheRoot = context.getCacheDir().getCanonicalFile();
        if (ManagerAlgorithms.withinRoot(cacheRoot, file)) return cacheRoot;
        return null;
    }

    /** 列出本机所有可用本地存储卷与内置快速工作区。 */
    public List<StorageVolumeItem> listStorageVolumes() {
        List<StorageVolumeItem> items = new ArrayList<>();
        File primary = Environment.getExternalStorageDirectory();
        items.add(new StorageVolumeItem("内部共享存储", describeSpace(primary), primary));
        Set<String> seen = new HashSet<>();
        try {
            seen.add(primary.getCanonicalPath());
        } catch (IOException ignored) {
            seen.add(primary.getAbsolutePath());
        }
        for (File dir : context.getExternalFilesDirs(null)) {
            if (dir == null) continue;
            String path = dir.getAbsolutePath();
            int marker = path.indexOf("/Android/");
            if (marker <= 0) continue;
            File volRoot = new File(path.substring(0, marker));
            String key;
            try {
                key = volRoot.getCanonicalPath();
            } catch (IOException e) {
                key = volRoot.getAbsolutePath();
            }
            if (seen.add(key) && volRoot.exists()) {
                items.add(new StorageVolumeItem("外置存储卷 (" + volRoot.getName() + ")", describeSpace(volRoot), volRoot));
            }
        }
        File remoteStage = new File(context.getCacheDir(), "remote");
        if (!remoteStage.exists()) remoteStage.mkdirs();
        items.add(new StorageVolumeItem("远程连接中转站 (SFTP/SMB/WebDAV)", remoteStage.getAbsolutePath(), remoteStage));
        File extPrivate = context.getExternalFilesDir(null);
        if (extPrivate != null) {
            items.add(new StorageVolumeItem("拾用外部专属目录", extPrivate.getAbsolutePath(), extPrivate));
        }
        items.add(new StorageVolumeItem("拾用内部工作目录", context.getFilesDir().getAbsolutePath(), context.getFilesDir()));
        return items;
    }

    private static String describeSpace(File dir) {
        if (dir == null || !dir.exists()) return "未挂载";
        long total = dir.getTotalSpace();
        long free = dir.getUsableSpace();
        if (total <= 0) return dir.getAbsolutePath();
        return dir.getAbsolutePath() + " · 可用 " + ManagerAlgorithms.formatBytes(free)
                + " / 共 " + ManagerAlgorithms.formatBytes(total);
    }

    public Node resolve(Uri uri) throws Exception {
        if ("file".equals(uri.getScheme())) return localWithAncestors(new File(uri.getPath()));
        if (!"content".equals(uri.getScheme())) throw new IOException("只支持文件和系统文档 URI");
        if (DocumentsContract.isTreeUri(uri) && !DocumentsContract.isDocumentUri(context, uri)) {
            uri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
        }
        Node n = new Node();
        n.uri = uri;
        n.name = "未命名文件";
        n.size = -1;
        n.mime = resolver.getType(uri);
        try (Cursor c = resolver.query(uri, null, null, null, null)) {
            if (c == null || !c.moveToFirst()) {
                throw new IOException("文件不存在或授权已失效，请重新添加位置" + safDiagnostic(uri));
            }
            n.name = string(c, OpenableColumns.DISPLAY_NAME, n.name);
            n.size = number(c, OpenableColumns.SIZE, -1);
            n.modified = number(c, DocumentsContract.Document.COLUMN_LAST_MODIFIED, 0);
            n.flags = number(c, DocumentsContract.Document.COLUMN_FLAGS, 0);
            n.mime = string(c, DocumentsContract.Document.COLUMN_MIME_TYPE, n.mime);
        } catch (SecurityException e) {
            throw new SecurityException("系统拒绝读取文档，请重新通过‘添加云盘 / Termux / 文档目录’授权" + safDiagnostic(uri), e);
        }
        n.directory = DocumentsContract.Document.MIME_TYPE_DIR.equals(n.mime);
        return n;
    }

    public Location locateParent(Node target) throws Exception {
        File local = localFile(target.uri);
        if (local != null) {
            File root = volumeOf(local), parent = local.getParentFile();
            if (root == null || parent == null || !ManagerAlgorithms.withinRoot(root, parent)
                    || ManagerAlgorithms.androidPrivateDirectory(root, local)) {
                return null;
            }
            Node directory = local(parent), child = directory;
            for (File ancestor = parent.getParentFile();
                 ancestor != null && ManagerAlgorithms.withinRoot(root, ancestor);
                 ancestor = ancestor.getParentFile()) {
                if (!ancestor.canRead()) break;
                Node next = local(ancestor);
                child.parent=next;
                child = next;
            }
            return locateInDirectory(directory, target);
        }
        if (!"content".equals(target.uri.getScheme())
                || !DocumentsContract.isTreeUri(target.uri)
                || !DocumentsContract.isDocumentUri(context, target.uri)) {
            return null;
        }
        DocumentsContract.Path path;
        try {
            path = DocumentsContract.findDocumentPath(resolver, target.uri);
        } catch (FileNotFoundException | IllegalArgumentException | SecurityException e) {
            return null;
        }
        List<String> ids = path == null ? null : path.getPath();
        if (ids == null || ids.size() < 2) return null;
        Node parent = null;
        for (int i = 0; i < ids.size() - 1; i++) {
            Node next = resolve(DocumentsContract.buildDocumentUriUsingTree(target.uri, ids.get(i)));
            next.parent=parent;
            parent = next;
        }
        return locateInDirectory(parent, target);
    }

    /** 定位目标文件所在目录；若直接父目录无列表权限，则诚实向上回退至最近可读祖先目录。 */
    public Location locateNearestReadableParent(Node target) throws Exception {
        Location exact = locateParent(target);
        if (exact != null) return exact;
        File local = localFile(target.uri);
        if (local == null || local.getParentFile() == null) return null;
        File root = volumeOf(local);
        if (root == null) return null;
        for (File dir = local.getParentFile(); dir != null && ManagerAlgorithms.withinRoot(root, dir); dir = dir.getParentFile()) {
            if (!dir.canRead()) continue;
            Node candidate = localWithAncestors(dir);
            List<Node> children;
            try {
                children = list(candidate);
            } catch (Exception e) {
                continue;
            }
            return new Location(candidate, children, null);
        }
        return null;
    }

    public Location locateInDirectory(Node directory, Node target) throws Exception {
        List<Node> children = list(directory);
        for (Node child : children) {
            if (sameTarget(child, target)) return new Location(directory, children, child);
        }
        return null;
    }

    private boolean sameTarget(Node first, Node second) throws Exception {
        File a = localFile(first.uri), b = localFile(second.uri);
        if (a != null && b != null) return a.equals(b);
        if ("content".equals(first.uri.getScheme())
                && "content".equals(second.uri.getScheme())
                && Objects.equals(first.uri.getAuthority(), second.uri.getAuthority())
                && DocumentsContract.isDocumentUri(context, first.uri)
                && DocumentsContract.isDocumentUri(context, second.uri)) {
            return Objects.equals(DocumentsContract.getDocumentId(first.uri), DocumentsContract.getDocumentId(second.uri));
        }
        return first.uri.equals(second.uri);
    }

    private File localFile(Uri uri) throws Exception {
        if ("file".equals(uri.getScheme())) return new File(uri.getPath()).getCanonicalFile();
        if ("content".equals(uri.getScheme()) && "media".equals(uri.getAuthority())) {
            return mediaStoreFile(uri);
        }
        if (!"content".equals(uri.getScheme())
                || !"com.android.externalstorage.documents".equals(uri.getAuthority())
                || !DocumentsContract.isDocumentUri(context, uri)) {
            return null;
        }
        String[] split = ManagerAlgorithms.documentVolumeAndPath(DocumentsContract.getDocumentId(uri));
        if (split == null) return null;
        File volume = volumeRoot(split[0]);
        if (volume == null) return null;
        File root = volume.getCanonicalFile(), file = new File(root, split[1]).getCanonicalFile();
        if (!ManagerAlgorithms.withinRoot(root, file)) throw new SecurityException("系统文档路径超出所在存储卷");
        return file;
    }

    /** 将系统外部存储卷标识（如 "primary" 或 "1F2E-3A4B"）映射为真实挂载目录。 */
    private File volumeRoot(String volume) throws Exception {
        if ("primary".equalsIgnoreCase(volume)) return Environment.getExternalStorageDirectory();
        String uuid = volume.toUpperCase(Locale.ROOT);
        for (File dir : context.getExternalFilesDirs(null)) {
            if (dir == null) continue;
            String path = dir.getAbsolutePath();
            int marker = path.indexOf("/Android/");
            if (marker < 0) continue;
            String segment = path.substring(0, marker);
            int slash = segment.lastIndexOf('/');
            if (slash < 0) continue;
            if (segment.substring(slash + 1).equalsIgnoreCase(uuid)) return new File(segment);
        }
        return null;
    }

    /** 查找本地文件所属的外部存储卷根目录。 */
    private File volumeOf(File file) throws Exception {
        File primary = Environment.getExternalStorageDirectory().getCanonicalFile();
        if (ManagerAlgorithms.withinRoot(primary, file)) return primary;
        for (File dir : context.getExternalFilesDirs(null)) {
            if (dir == null) continue;
            String path = dir.getAbsolutePath();
            int marker = path.indexOf("/Android/");
            if (marker < 0) continue;
            File root = new File(path.substring(0, marker)).getCanonicalFile();
            if (ManagerAlgorithms.withinRoot(root, file)) return root;
        }
        return null;
    }

    /** 从 MediaStore URI 解析真实文件路径。 */
    private File mediaStoreFile(Uri uri) throws Exception {
        String[] projection = {MediaStore.MediaColumns.DATA};
        try (Cursor c = resolver.query(uri, projection, null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            String path = string(c, MediaStore.MediaColumns.DATA, null);
            if (path == null || path.isEmpty()) return null;
            File file = new File(path).getCanonicalFile();
            File root = Environment.getExternalStorageDirectory().getCanonicalFile();
            return ManagerAlgorithms.withinRoot(root, file) ? file : null;
        } catch (SecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    private static String string(Cursor c, String key, String fallback) {
        int i = c.getColumnIndex(key);
        return i < 0 || c.isNull(i) ? fallback : c.getString(i);
    }

    private static long number(Cursor c, String key, long fallback) {
        int i = c.getColumnIndex(key);
        return i < 0 || c.isNull(i) ? fallback : c.getLong(i);
    }

    private String safDiagnostic(Uri uri) {
        boolean persisted = false;
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            if (!permission.isReadPermission() || !Objects.equals(permission.getUri().getAuthority(), uri.getAuthority())) {
                continue;
            }
            if (permission.getUri().equals(uri)) {
                persisted = true;
                break;
            }
            try {
                if (DocumentsContract.isTreeUri(permission.getUri())
                        && DocumentsContract.isTreeUri(uri)
                        && Objects.equals(DocumentsContract.getTreeDocumentId(permission.getUri()),
                                DocumentsContract.getTreeDocumentId(uri))) {
                    persisted = true;
                    break;
                }
            } catch (IllegalArgumentException ignored) {}
        }
        return "\nURI：" + uri + "\n持久读取授权：" + (persisted ? "已持有" : "未找到或已撤销");
    }

    private String localAccessState() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager() ? "已授予" : "未授予";
        return context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED ? "已授予（传统权限）" : "未授予（传统权限）";
    }

    private String storageState(File directory) {
        try {
            return Environment.getExternalStorageState(directory);
        } catch (IllegalArgumentException e) {
            return Environment.getExternalStorageState();
        }
    }

    public static String mime(String name) {
        String ext = ManagerAlgorithms.extensionOf(name);
        if (ext.isEmpty()) return "application/octet-stream";
        switch (ext) {
            case "apk": return "application/vnd.android.package-archive";
            case "json": return "application/json";
            case "xml": return "application/xml";
            case "md":
            case "markdown": return "text/markdown";
            case "java":
            case "kt":
            case "py":
            case "js":
            case "ts":
            case "c":
            case "cpp":
            case "h":
            case "rs":
            case "go":
            case "sh":
            case "yaml":
            case "yml":
            case "ini":
            case "conf":
            case "properties":
            case "gradle":
            case "smali":
            case "log":
                return "text/plain";
            case "7z": return "application/x-7z-compressed";
            case "rar": return "application/vnd.rar";
        }
        try {
            MimeTypeMap map = MimeTypeMap.getSingleton();
            String type = map == null ? null : map.getMimeTypeFromExtension(ext);
            return type == null ? "application/octet-stream" : type;
        } catch (RuntimeException ignored) {
            return "application/octet-stream";
        }
    }

    public List<Node> list(Node dir) throws Exception {
        if (!dir.directory) throw new IOException("不是目录");
        if (dir.archive != null) {
            List<Node> archiveItems = ArchiveVfs.listVirtualDirectory(dir);
            sort(archiveItems);
            return archiveItems;
        }
        List<Node> result = new ArrayList<>();
        if ("file".equals(dir.uri.getScheme())) {
            File directory = new File(dir.uri.getPath());
            File[] files = directory.listFiles();
            if (files == null) {
                throw new IOException(ManagerAlgorithms.localListFailure(
                        directory, Environment.getExternalStorageDirectory(),
                        localAccessState(), storageState(directory)));
            }
            if (files.length > 50000) throw new IOException("目录条目过多，请使用更小目录");
            for (File f : files) {
                try {
                    Node n = local(f);
                    n.parent = dir;
                    result.add(n);
                } catch(FileNotFoundException ignored) {
                    /* 列目录与读取属性间隙已被删除的条目直接跳过。 */
                }
            }
        } else {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    dir.uri, DocumentsContract.getDocumentId(dir.uri));
            String[] projection = {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    DocumentsContract.Document.COLUMN_FLAGS
            };
            try (Cursor c = resolver.query(children, projection, null, null, null)) {
                if (c == null) throw new IOException("提供器未返回目录" + safDiagnostic(dir.uri));
                if (c.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING, false)) {
                    throw new IOException("云端目录正在加载，请稍后刷新" + safDiagnostic(dir.uri));
                }
                while (c.moveToNext()) {
                    Node n = new Node();
                    n.uri = DocumentsContract.buildDocumentUriUsingTree(dir.uri, c.getString(0));
                    n.name = c.getString(1);
                    n.mime = c.getString(2);
                    n.directory = DocumentsContract.Document.MIME_TYPE_DIR.equals(n.mime);
                    n.size = c.isNull(3) ? -1 : c.getLong(3);
                    n.modified = c.getLong(4);
                    n.flags = c.getLong(5);
                    n.parent = dir;
                    result.add(n);
                    if (result.size() > 50000) throw new IOException("目录条目过多");
                }
                String error = c.getExtras().getString(DocumentsContract.EXTRA_ERROR);
                if (error != null) throw new IOException(error + safDiagnostic(dir.uri));
            } catch (SecurityException e) {
                throw new SecurityException("系统文档目录授权已失效，请重新添加位置" + safDiagnostic(dir.uri), e);
            }
        }
        sort(result);
        return result;
    }

    private static void sort(List<Node> nodes) {
        nodes.sort(Comparator.comparing((Node n) -> !n.directory)
                .thenComparing((a, b) -> ManagerAlgorithms.compareNatural(a.name, b.name)));
    }

    public InputStream input(Node n) throws Exception {
        if (n.directory) throw new IOException("请选择文件");
        if (n.archive != null) {
            return ArchiveVfs.openEntryInput(n, ARCHIVE_LIMIT);
        }
        InputStream in = "file".equals(n.uri.getScheme())
                ? new FileInputStream(n.uri.getPath())
                : resolver.openInputStream(n.uri);
        if (in == null) throw new IOException("提供器不支持读取此文件（可能是虚拟文档）");
        return in;
    }

    public OutputStream output(Node n) throws Exception {
        if (n.archive != null) throw new IOException("压缩包虚拟节点请通过 ArchiveVfs 接口更新");
        OutputStream out = "file".equals(n.uri.getScheme())
                ? new FileOutputStream(n.uri.getPath())
                : resolver.openOutputStream(n.uri, "wt");
        if (out == null) throw new IOException("该来源不支持写入");
        return out;
    }

    public Node create(Node dir, String name, boolean folder, String type) throws Exception {
        ManagerAlgorithms.safeName(name);
        if (dir.archive != null) {
            if (!dir.archiveWritable || dir.archiveLibarchive) {
                throw new IOException("当前归档为只读格式，不支持包内新建");
            }
            ArchiveVfs.createInZip(dir, name, folder);
            Node created = new Node();
            created.archive = dir.archive;
            created.archiveStaged = dir.archiveStaged;
            created.archiveWritable = true;
            created.uri = dir.uri;
            created.parent = dir;
            created.name = name;
            created.directory = folder;
            created.entry = (dir.entry == null ? "" : dir.entry) + name + (folder ? "/" : "");
            created.rawArchiveEntry = created.entry;
            created.size = folder ? -1 : 0;
            created.mime = folder ? DocumentsContract.Document.MIME_TYPE_DIR : mime(name);
            return created;
        }
        Set<String> names = new HashSet<>();
        for (Node n : list(dir)) names.add(n.name);
        String candidate = name;
        for (int i = 1; names.contains(candidate); i++) candidate = i + "_" + name;
        return createExact(dir, candidate, folder, type);
    }

    /** 按精确名称创建文件或目录（不做自动改名）。 */
    public Node createExact(Node dir, String exactName, boolean folder, String type) throws Exception {
        ManagerAlgorithms.safeName(exactName);
        if (dir.archive != null) throw new IOException("不能直接写入只读压缩包");
        Node n;
        if ("file".equals(dir.uri.getScheme())) {
            File f = new File(dir.uri.getPath(), exactName);
            boolean ok = folder ? f.mkdir() : f.createNewFile();
            if (!ok) throw new IOException("无法创建：" + exactName);
            n = local(f);
        } else {
            Uri uri = DocumentsContract.createDocument(
                    resolver, dir.uri, folder ? DocumentsContract.Document.MIME_TYPE_DIR : type, exactName);
            if (uri == null) throw new IOException("提供器不支持创建文件");
            n = resolve(uri);
        }
        n.parent = dir;
        return n;
    }

    public void rename(Node n, String name) throws Exception {
        rename(n, name, true);
    }

    public void rename(Node n, String name, boolean checkSiblings) throws Exception {
        ManagerAlgorithms.safeName(name);
        if (n.archive != null) {
            if (!n.archiveWritable || n.archiveLibarchive) {
                throw new IOException("只读压缩包内条目不支持重命名");
            }
            ArchiveVfs.renameInZip(n, name);
            n.name = name;
            return;
        }
        if (checkSiblings && n.parent != null) {
            for (Node sibling : list(n.parent)) {
                if (sibling.name.equals(name)) throw new IOException("同名项目已存在：" + name);
            }
        }
        if ("file".equals(n.uri.getScheme())) {
            File old = new File(n.uri.getPath()), to = new File(old.getParentFile(), name);
            Files.move(old.toPath(), to.toPath());
            n.uri = Uri.fromFile(to);
            n.name = name;
        } else {
            Uri renamed = DocumentsContract.renameDocument(resolver, n.uri, name);
            if (renamed == null) throw new IOException("提供器不支持重命名");
            n.uri = renamed;
            n.name = name;
        }
    }

    public void delete(Node n) throws Exception {
        if (n.archive != null) {
            if (!n.archiveWritable || n.archiveLibarchive) {
                throw new IOException("只读压缩包内条目不支持删除");
            }
            ArchiveVfs.deleteInZip(n.archive, Collections.singletonList(n));
            return;
        }
        if ("file".equals(n.uri.getScheme())) {
            deleteLocal(new File(n.uri.getPath()), 0);
        } else if (!DocumentsContract.deleteDocument(resolver, n.uri)) {
            throw new IOException("提供器拒绝删除：" + n.name);
        }
    }

    private void deleteLocal(File f, int depth) throws IOException {
        if (depth > 128) throw new IOException("目录嵌套过深");
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
            File[] children = f.listFiles();
            if (children == null) throw new IOException("目录不可读：" + f.getName());
            for (File child : children) deleteLocal(child, depth + 1);
        }
        if (!f.delete()) throw new IOException("删除失败：" + f.getName());
    }

    private String identity(Node n) throws Exception {
        if (n.archive != null) return n.archive.getCanonicalPath() + "!" + (n.entry == null ? "" : n.entry);
        if ("file".equals(n.uri.getScheme())) return new File(n.uri.getPath()).getCanonicalPath();
        if (DocumentsContract.isDocumentUri(context, n.uri)) {
            String documentId = DocumentsContract.getDocumentId(n.uri);
            if ("com.android.externalstorage.documents".equals(n.uri.getAuthority()) && documentId.startsWith("primary:")) {
                return new File(Environment.getExternalStorageDirectory(), documentId.substring(8)).getCanonicalPath();
            }
            return n.uri.getAuthority() + ":" + documentId;
        }
        return n.uri.toString();
    }

    private boolean sharedAncestor(Node a, Node b) throws Exception {
        Set<String> ids = new HashSet<>();
        for (Node n = a; n != null; n = n.parent) ids.add(identity(n));
        for (Node n = b; n != null; n = n.parent) {
            if (ids.contains(identity(n))) return true;
        }
        return false;
    }

    public Node copy(Node source, Node target, boolean move) throws Exception {
        return copyWithPolicy(source, target, move, ConflictPolicy.KEEP_BOTH, null);
    }

    /**
     * 支持同名冲突处理策略与实时字节进度回调的安全复制 / 移动 / 提取实现。
     */
    public Node copyWithPolicy(
            Node source,
            Node target,
            boolean move,
            ConflictPolicy policy,
            TransferObserver observer) throws Exception {
        if (!target.directory || target.archive != null) throw new IOException("目标必须是可写目录");
        String id = identity(source);
        for (Node p = target; p != null; p = p.parent) {
            if (id.equals(identity(p))) throw new IOException("不能复制到自身或子目录");
        }
        String targetId = identity(target);
        if (source.archive == null && new File(id).isAbsolute() && new File(targetId).isAbsolute()) {
            if (targetId.equals(id) || targetId.startsWith(id + File.separator)) {
                throw new IOException("不能复制到自身目录（含本地与文档授权的同目录别名）");
            }
        }
        if (source.directory && source.archive == null
                && "content".equals(source.uri.getScheme())
                && source.uri.getAuthority().equals(target.uri.getAuthority())) {
            if (!sharedAncestor(source, target)) {
                if (Build.VERSION.SDK_INT < 29) {
                    throw new IOException("旧版安卓无法确认两个独立授权目录的关系，请在两窗口选择同一个授权根目录再浏览到目标");
                }
                try {
                    if (DocumentsContract.isChildDocument(resolver, source.uri, target.uri)) {
                        throw new IOException("不能复制到自身子目录");
                    }
                } catch (UnsupportedOperationException e) {
                    throw new IOException("该提供器不支持目录关系检查，请从同一个授权根目录进入两窗口", e);
                }
            }
        }
        if (move && source.archive != null) throw new IOException("压缩包内条目请使用提取（复制）或包内删除");
        if (move && source.parent != null && identity(source.parent).equals(identity(target))) {
            throw new IOException("源目录与目标目录相同，无需移动");
        }

        // 检查目标目录是否已存在同名项
        Map<String, Node> targetChildren = new HashMap<>();
        for (Node existing : list(target)) targetChildren.put(existing.name, existing);
        Node existingSame = targetChildren.get(source.name);
        if (existingSame != null && policy == ConflictPolicy.SKIP) {
            return existingSame;
        }

        // 同文件系统本地移动快速路径
        if (move && "file".equals(source.uri.getScheme()) && "file".equals(target.uri.getScheme())) {
            File from = new File(source.uri.getPath());
            File to = new File(target.uri.getPath(), source.name);
            if (to.exists()) {
                if (policy == ConflictPolicy.OVERWRITE && !source.directory && !to.isDirectory()) {
                    if (!to.delete()) throw new IOException("无法覆盖目标同名文件：" + to.getName());
                } else if (policy == ConflictPolicy.KEEP_BOTH) {
                    int suffix = 1;
                    while (to.exists()) to = new File(target.uri.getPath(), suffix++ + "_" + source.name);
                }
            }
            if (!to.exists()) {
                try {
                    Files.move(from.toPath(), to.toPath());
                    Node moved = local(to);
                    moved.parent = target;
                    return moved;
                } catch (java.nio.file.FileSystemException e) {
                    if (!from.exists() || to.exists()) throw e;
                }
            }
        }

        // SAF 原生原子移动
        if (move && source.parent != null
                && "content".equals(source.uri.getScheme())
                && source.uri.getAuthority().equals(target.uri.getAuthority())
                && (source.flags & DocumentsContract.Document.FLAG_SUPPORTS_MOVE) != 0) {
            if (existingSame != null) {
                if (policy == ConflictPolicy.OVERWRITE && !existingSame.directory && !source.directory) {
                    delete(existingSame);
                } else {
                    throw new IOException("目标存在同名项目，请先重命名或选覆盖策略");
                }
            }
            Uri uri = DocumentsContract.moveDocument(resolver, source.uri, source.parent.uri, target.uri);
            if (uri == null) throw new IOException("提供器未确认移动，请刷新两个窗口核实");
            Node moved = resolve(uri);
            moved.parent = target;
            return moved;
        }

        Map<String, String> snapshot = move && source.directory ? fingerprints(source) : null;
        Node created = copyTree(source, target, policy, observer, new HashSet<>(), new long[]{0, 0}, 0);
        if (move) {
            if (source.directory) {
                if (!snapshot.equals(fingerprints(created)) || !snapshot.equals(fingerprints(source))) {
                    throw new IOException("目录内容在移动期间发生变化，原目录和复制件均保留");
                }
            } else {
                String first, second;
                try (InputStream in = input(source)) {
                    first = ManagerAlgorithms.hashes(in);
                }
                try (InputStream in = input(created)) {
                    second = ManagerAlgorithms.hashes(in);
                }
                if (!first.equals(second)) throw new IOException("移动校验不一致，原文件与复制件均保留");
            }
            if (Thread.currentThread().isInterrupted() || (observer != null && observer.isCancelled())) {
                throw new InterruptedIOException("已取消，源文件保留");
            }
            delete(source);
        }
        return created;
    }

    private Map<String, String> fingerprints(Node root) throws Exception {
        Map<String, String> result = new TreeMap<>();
        fingerprints(root, "", result, new HashSet<>(), 0);
        return result;
    }

    private void fingerprints(Node node, String path, Map<String, String> result, Set<String> ancestors, int depth)
            throws Exception {
        if (depth > 128 || result.size() >= 50000) throw new IOException("目录过深或条目过多");
        String id = identity(node);
        if (!ancestors.add(id)) throw new IOException("循环目录");
        if (node.archive == null && "file".equals(node.uri.getScheme())
                && Files.isSymbolicLink(new File(node.uri.getPath()).toPath())) {
            throw new IOException("不跨来源移动符号链接，请选择实际文件");
        }
        if (node.directory) {
            result.put(path, "directory");
            for (Node child : list(node)) {
                fingerprints(child, path + "/" + ManagerAlgorithms.safeName(child.name), result, ancestors, depth + 1);
            }
        } else {
            try (InputStream in = input(node)) {
                result.put(path, ManagerAlgorithms.hashes(in));
            }
        }
        ancestors.remove(id);
    }

    private Node copyTree(
            Node source,
            Node target,
            ConflictPolicy policy,
            TransferObserver observer,
            Set<String> ancestors,
            long[] budget,
            int depth) throws Exception {
        if (Thread.currentThread().isInterrupted() || (observer != null && observer.isCancelled())) {
            throw new InterruptedIOException("操作已取消");
        }
        if (depth > 128 || ++budget[0] > 50000) throw new IOException("目录过深或条目过多");
        String id = identity(source);
        if (!ancestors.add(id)) throw new IOException("检测到循环目录");
        if (source.archive == null && "file".equals(source.uri.getScheme())
                && Files.isSymbolicLink(new File(source.uri.getPath()).toPath())) {
            throw new IOException("不递归复制符号链接，请选择实际文件");
        }

        Map<String, Node> existingMap = new HashMap<>();
        for (Node item : list(target)) existingMap.put(item.name, item);
        Node conflict = existingMap.get(source.name);

        Node dest;
        boolean newlyCreated = false;
        if (conflict != null) {
            if (policy == ConflictPolicy.SKIP) {
                ancestors.remove(id);
                return conflict;
            }
            if (policy == ConflictPolicy.OVERWRITE) {
                if (source.directory && conflict.directory) {
                    dest = conflict; // 合并进已有同名目录
                } else if (!source.directory && !conflict.directory) {
                    dest = conflict; // 直接覆写已有文件流
                } else {
                    dest = create(target, source.name, source.directory,
                            source.mime == null ? mime(source.name) : source.mime);
                    newlyCreated = true;
                }
            } else {
                dest = create(target, source.name, source.directory,
                        source.mime == null ? mime(source.name) : source.mime);
                newlyCreated = true;
            }
        } else {
            dest = createExact(target, source.name, source.directory,
                    source.mime == null ? mime(source.name) : source.mime);
            newlyCreated = true;
        }

        try {
            if (source.directory) {
                for (Node child : list(source)) {
                    copyTree(child, dest, policy, observer, ancestors, budget, depth + 1);
                }
            } else {
                try (InputStream in = input(source); OutputStream out = output(dest)) {
                    long limit = source.archive != null ? ARCHIVE_LIMIT - budget[1] : Long.MAX_VALUE;
                    final long baseDone = budget[1];
                    long count = ManagerAlgorithms.transferWithProgress(in, out, limit, bytes -> {
                        if (observer != null) {
                            if (observer.isCancelled()) throw new InterruptedIOException("操作已取消");
                            observer.onBytesProgress(source.name, baseDone + bytes);
                        }
                    });
                    budget[1] += count;
                    if (source.size >= 0 && source.size != count) {
                        throw new IOException("文件长度发生变化，未删除原文件");
                    }
                }
            }
        } catch (Exception e) {
            if (newlyCreated) {
                try {
                    delete(dest);
                } catch (Exception cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        } finally {
            ancestors.remove(id);
        }
        return dest;
    }

    public File stage(Node n, String subdir, long limit) throws Exception {
        File dir = new File(context.getCacheDir(), subdir);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建缓存目录");
        long used = 0;
        for (String cache : new String[]{"manager-archives", "manager-exports"}) {
            File[] files = new File(context.getCacheDir(), cache).listFiles();
            if (files != null) for (File f : files) used += f.length();
        }
        long available = 1024L * 1024 * 1024 - used;
        if (available <= 0) throw new IOException("管理器临时缓存已达 1 GiB，请从工具菜单清理缓存");
        limit = Math.min(limit, available);
        File file = File.createTempFile("file-", "-" + ManagerAlgorithms.safeName(n.name), dir);
        try (InputStream in = input(n); OutputStream out = new FileOutputStream(file)) {
            ManagerAlgorithms.transfer(in, out, limit);
        } catch (Exception e) {
            file.delete();
            throw e;
        }
        return file;
    }

    public void clearCache() throws Exception {
        ArchiveVfs.clearPasswords();
        if (archiveIndexStore != null) {
            archiveIndexStore.clearAll();
        } else {
            ArchiveVfs.clearIndexCache();
        }
        for (String name : new String[]{"manager-archives", "manager-exports", ArchiveIndexStore.CACHE_SUBDIR}) {
            File[] files = new File(context.getCacheDir(), name).listFiles();
            if (files != null) {
                for (File file : files) {
                    if (name.equals("manager-exports")) {
                        context.revokeUriPermission(
                                ManagerShareProvider.uri(context, file),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
                    if (!file.delete()) throw new IOException("部分缓存仍被占用，请稍后重试");
                }
            }
        }
    }

    /**
     * 将归档文件挂载为虚拟目录根节点：
     * <ul>
     *   <li>本地 {@code file://} 压缩包零拷贝直读原文件，并支持本地可写 ZIP 包内直操；</li>
     *   <li>SAF 流式压缩包或包中包（嵌套压缩包）自动按需落地到临时缓存再挂载。</li>
     * </ul>
     */
    public Node archive(Node file) throws Exception {
        boolean isLocalDirect = file.archive == null && "file".equals(file.uri.getScheme());
        File archiveFile = isLocalDirect
                ? new File(file.uri.getPath())
                : stage(file, "manager-archives", ARCHIVE_LIMIT);
        boolean staged = !isLocalDirect;
        try {
            boolean zipFamily = ArchiveVfs.isZipContainer(archiveFile, file.name);
            Node n = new Node();
            n.archive = archiveFile;
            n.archiveStaged = staged;
            n.archiveLibarchive = !zipFamily;
            n.archiveWritable = zipFamily && ArchiveVfs.canModifyZipInPlace(archiveFile, staged);
            n.entry = "";
            n.rawArchiveEntry = "";
            n.name = file.name;
            n.directory = true;
            n.uri = file.uri;
            // 若从列表点击进入，保留所在父目录以便按返回键或上级直接退回原文件夹！
            n.parent = file.parent;
            // 预先尝试探测有效性（若加密且需要密码会在此触发或首次 list 时触发）
            if (!zipFamily) {
                // 对 libarchive 格式试探打开一次确保是受支持归档
                ArchiveVfs.listVirtualDirectory(n);
            }
            return n;
        } catch (Exception e) {
            if (staged) archiveFile.delete();
            throw e;
        }
    }
}
