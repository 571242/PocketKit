package cn.xianhua.pocketkit.mtkit;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * {@link MtSource} 常用数据源静态工厂与受控流读取工具。
 */
public final class MtSources {
    private MtSources() {}

    /** ZIP 条目免解压保存回写回调 */
    public interface ZipEntrySaver {
        void saveEntry(String entryPath, byte[] newBytes) throws Exception;
    }

    /** 封装本地真实文件数据源，支持原子覆写与同目录 .bak 备份 */
    public static MtSource fromFile(File file) {
        Objects.requireNonNull(file, "file 不能为空");
        return new MtSource() {
            @Override public String name() {
                String n = file.getName();
                return n.isEmpty() ? file.getPath() : n;
            }

            @Override public String displayPath() {
                return file.getAbsolutePath();
            }

            @Override public long size() {
                return file.isFile() ? file.length() : -1L;
            }

            @Override public boolean writable() {
                if (file.exists()) {
                    return file.isFile() && file.canWrite();
                }
                File parent = file.getParentFile();
                return parent != null && parent.canWrite();
            }

            @Override public InputStream openRead() throws Exception {
                return new FileInputStream(file);
            }

            @Override public OutputStream openWrite() throws Exception {
                if (!writable()) {
                    throw new IOException("该本地文件没有写入权限：" + file.getAbsolutePath());
                }
                File parent = file.getParentFile();
                if (parent != null && parent.canWrite()) {
                    File staging = new File(parent, "." + file.getName() + ".mtkit.tmp");
                    return new OutputStream() {
                        private final FileOutputStream out = new FileOutputStream(staging);
                        private boolean closed = false;

                        @Override public void write(int b) throws IOException {
                            out.write(b);
                        }

                        @Override public void write(byte[] b, int off, int len) throws IOException {
                            out.write(b, off, len);
                        }

                        @Override public void flush() throws IOException {
                            out.flush();
                        }

                        @Override public void close() throws IOException {
                            if (closed) return;
                            closed = true;
                            try {
                                out.getFD().sync();
                            } catch (IOException ignored) {
                            }
                            out.close();
                            try {
                                Files.move(staging.toPath(), file.toPath(),
                                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                            } catch (IOException fallback) {
                                try {
                                    Files.move(staging.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                                } catch (IOException secondFailure) {
                                    // 若底层文件系统禁止重命名覆盖，回退直接写入后删除临时件
                                    try (InputStream in = new FileInputStream(staging);
                                         OutputStream direct = new FileOutputStream(file, false)) {
                                        copyBounded(in, direct, Long.MAX_VALUE);
                                    } finally {
                                        //noinspection ResultOfMethodCallIgnored
                                        staging.delete();
                                    }
                                }
                            }
                        }
                    };
                }
                return new FileOutputStream(file, false);
            }

            @Override public File asLocalFile() {
                return file;
            }

            @Override public boolean supportsBackup() {
                File parent = file.getParentFile();
                return parent != null && parent.canWrite();
            }

            @Override public void writeBackup(byte[] originalBytes) throws Exception {
                File parent = file.getParentFile();
                if (parent == null || !parent.canWrite()) {
                    throw new IOException("所在目录不可写，无法创建 .bak 备份文件");
                }
                File bak = new File(parent, file.getName() + ".bak");
                try (FileOutputStream out = new FileOutputStream(bak, false)) {
                    out.write(originalBytes);
                    out.flush();
                }
            }
        };
    }

    /** 封装 Android SAF / ContentProvider URI 数据源 */
    public static MtSource fromUri(Context context, Uri uri, String preferredName, boolean writable) {
        Objects.requireNonNull(context, "context 不能为空");
        Objects.requireNonNull(uri, "uri 不能为空");
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
            return fromFile(new File(uri.getPath()));
        }
        final ContentResolver resolver = context.getApplicationContext().getContentResolver();
        String resolvedName = preferredName;
        long resolvedSize = -1L;
        try (Cursor c = resolver.query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                if (resolvedName == null || resolvedName.trim().isEmpty()) {
                    int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) {
                        resolvedName = c.getString(nameIdx);
                    }
                }
                int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    resolvedSize = c.getLong(sizeIdx);
                }
            }
        } catch (Exception ignored) {
        }
        if (resolvedName == null || resolvedName.trim().isEmpty()) {
            String seg = uri.getLastPathSegment();
            resolvedName = (seg == null || seg.isEmpty()) ? "未命名文档" : seg;
        }
        final String finalName = resolvedName;
        final long initialSize = resolvedSize;
        return new MtSource() {
            private volatile long currentSize = initialSize;

            @Override public String name() {
                return finalName;
            }

            @Override public String displayPath() {
                return uri.toString();
            }

            @Override public long size() {
                return currentSize;
            }

            @Override public boolean writable() {
                return writable;
            }

            @Override public InputStream openRead() throws Exception {
                InputStream in = resolver.openInputStream(uri);
                if (in == null) {
                    throw new IOException("内容提供器未返回可读数据流：" + uri);
                }
                return in;
            }

            @Override public OutputStream openWrite() throws Exception {
                if (!writable) {
                    throw new IOException("此文档来源当前为只读模式");
                }
                OutputStream raw;
                try {
                    raw = resolver.openOutputStream(uri, "wt");
                } catch (FileNotFoundException | IllegalArgumentException fallbackMode) {
                    raw = resolver.openOutputStream(uri, "rwt");
                }
                if (raw == null) {
                    throw new IOException("内容提供器拒绝打开写入流：" + uri);
                }
                final OutputStream delegate = raw;
                return new OutputStream() {
                    private long written = 0;

                    @Override public void write(int b) throws IOException {
                        delegate.write(b);
                        written++;
                    }

                    @Override public void write(byte[] b, int off, int len) throws IOException {
                        delegate.write(b, off, len);
                        written += len;
                    }

                    @Override public void flush() throws IOException {
                        delegate.flush();
                    }

                    @Override public void close() throws IOException {
                        delegate.close();
                        currentSize = written;
                    }
                };
            }
        };
    }

    /**
     * 封装 ZIP / APK / JAR 内部条目数据源。
     * 若传入非空 {@code saver}，编辑器或十六进制修改保存时会自动回调宿主将更新字节写回压缩包！
     */
    public static MtSource fromZipEntry(File zipFile, String entryPath, ZipEntrySaver saver) {
        Objects.requireNonNull(zipFile, "zipFile 不能为空");
        Objects.requireNonNull(entryPath, "entryPath 不能为空");
        String normalized = entryPath.startsWith("/") ? entryPath.substring(1) : entryPath;
        int slash = normalized.lastIndexOf('/');
        final String shortName = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        long detectedSize = -1L;
        try (ZipFile zf = new ZipFile(zipFile)) {
            ZipEntry entry = zf.getEntry(normalized);
            if (entry != null) {
                detectedSize = entry.getSize();
            }
        } catch (IOException ignored) {
        }
        final long initialSize = detectedSize;
        return new MtSource() {
            private volatile long currentSize = initialSize;

            @Override public String name() {
                return shortName.isEmpty() ? normalized : shortName;
            }

            @Override public String displayPath() {
                return zipFile.getName() + "!/" + normalized;
            }

            @Override public long size() {
                return currentSize;
            }

            @Override public boolean writable() {
                return saver != null;
            }

            @Override public InputStream openRead() throws Exception {
                final ZipFile zf = new ZipFile(zipFile);
                ZipEntry entry = zf.getEntry(normalized);
                if (entry == null || entry.isDirectory()) {
                    zf.close();
                    throw new FileNotFoundException("压缩包内未找到文件条目：" + normalized);
                }
                try {
                    InputStream raw = zf.getInputStream(entry);
                    return new FilterInputStream(raw) {
                        @Override public void close() throws IOException {
                            try {
                                super.close();
                            } finally {
                                zf.close();
                            }
                        }
                    };
                } catch (Exception ex) {
                    zf.close();
                    throw ex;
                }
            }

            @Override public OutputStream openWrite() throws Exception {
                if (saver == null) {
                    throw new IOException("当前压缩包条目为只读预览，请使用导出功能");
                }
                return new ByteArrayOutputStream() {
                    private boolean committed = false;

                    @Override public void close() throws IOException {
                        if (committed) return;
                        committed = true;
                        super.close();
                        byte[] bytes = toByteArray();
                        try {
                            saver.saveEntry(normalized, bytes);
                            currentSize = bytes.length;
                        } catch (IOException io) {
                            throw io;
                        } catch (Exception ex) {
                            throw new IOException("写回压缩包失败：" + ex.getMessage(), ex);
                        }
                    }
                };
            }
        };
    }

    /** 封装纯内存只读字节数组数据源（例如反编译后的 Manifest XML 或内存文本片段） */
    public static MtSource fromBytes(String name, String displayPath, byte[] bytes) {
        final byte[] safeBytes = bytes == null ? new byte[0] : bytes;
        final String safeName = (name == null || name.isEmpty()) ? "内存数据" : name;
        final String safePath = (displayPath == null || displayPath.isEmpty()) ? safeName : displayPath;
        return new MtSource() {
            @Override public String name() {
                return safeName;
            }

            @Override public String displayPath() {
                return safePath;
            }

            @Override public long size() {
                return safeBytes.length;
            }

            @Override public boolean writable() {
                return false;
            }

            @Override public InputStream openRead() {
                return new ByteArrayInputStream(safeBytes);
            }
        };
    }

    /** 带上限保护与线程中断检查的流读取方法 */
    public static byte[] readBounded(MtSource source, int maxBytes) throws Exception {
        try (InputStream in = source.openRead()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    source.size() > 0 && source.size() <= maxBytes ? (int) source.size() : 16384);
            copyBounded(in, out, maxBytes);
            return out.toByteArray();
        }
    }

    /** 读取文件头部前 N 个字节（用于魔数嗅探，不足 N 字节则按实际返回） */
    public static byte[] peekHeader(MtSource source, int maxHeaderBytes) throws Exception {
        try (InputStream in = source.openRead()) {
            byte[] buf = new byte[maxHeaderBytes];
            int total = 0;
            while (total < maxHeaderBytes) {
                int n = in.read(buf, total, maxHeaderBytes - total);
                if (n < 0) break;
                total += n;
            }
            if (total == maxHeaderBytes) return buf;
            byte[] trimmed = new byte[total];
            System.arraycopy(buf, 0, trimmed, 0, total);
            return trimmed;
        }
    }

    /** 带字节上限与中断响应的流拷贝辅助方法 */
    public static long copyBounded(InputStream in, OutputStream out, long maxBytes) throws IOException {
        byte[] buf = new byte[32768];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("读取操作已取消");
            }
            total += n;
            if (total > maxBytes) {
                throw new IOException("文件体积超过当前模式安全上限（" + MtTheme.formatSize(maxBytes) + "）");
            }
            out.write(buf, 0, n);
        }
        return total;
    }
}
