package cn.xianhua.pocketkit.manager;

import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.mtkit.MtSource;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 将文件管理器节点 {@link ManagerStore.Node} 适配为 {@link MtSource} 数据源。
 *
 * <p>支持三种模式：
 * <ul>
 *   <li>本地普通文件：提供 {@link #asLocalFile()} 零拷贝随机读写快路径与同目录 {@code .bak} 备份；</li>
 *   <li>SAF 授权文件：通过 {@link ManagerStore#input} / {@link ManagerStore#output} 流式读写；</li>
 *   <li>本地可写 {@code .zip} 内条目：编辑保存时自动通过 {@link ArchiveVfs#updateEntryBytes} 免解压写回原压缩包。</li>
 * </ul>
 */
public final class NodeMtSource implements MtSource {
    private final ManagerStore store;
    private final ManagerStore.Node node;

    public NodeMtSource(ManagerStore store, ManagerStore.Node node) {
        this.store = store;
        this.node = node;
    }

    @Override
    public String name() {
        return node.name == null ? "未命名文件" : node.name;
    }

    @Override
    public String displayPath() {
        return node.displayPath();
    }

    @Override
    public long size() {
        return node.size;
    }

    @Override
    public boolean writable() {
        if (node.directory) return false;
        if (node.archive != null) {
            return node.archiveWritable
                    && !node.archiveLibarchive
                    && node.entry != null
                    && !node.entry.isEmpty()
                    && !node.entry.endsWith("/");
        }
        if ("file".equals(node.uri.getScheme())) {
            File f = new File(node.uri.getPath());
            return f.isFile() && f.canWrite();
        }
        // SAF 文档检查可写标志
        return (node.flags & android.provider.DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0;
    }

    @Override
    public InputStream openRead() throws Exception {
        return store.input(node);
    }

    @Override
    public OutputStream openWrite() throws Exception {
        if (!writable()) {
            throw new IOException("当前来源为只读模式，请使用另存为导出到对侧窗口");
        }
        if (node.archive != null) {
            final String targetEntry = (node.rawArchiveEntry != null && !node.rawArchiveEntry.isEmpty())
                    ? node.rawArchiveEntry
                    : node.entry;
            return new ByteArrayOutputStream(Math.max(1024, (int) Math.min(node.size, 256 * 1024))) {
                private boolean committed = false;

                @Override
                public void close() throws IOException {
                    super.close();
                    if (!committed) {
                        committed = true;
                        ArchiveVfs.updateEntryBytes(node.archive, targetEntry, toByteArray());
                    }
                }
            };
        }
        return store.output(node);
    }

    @Override
    public File asLocalFile() {
        if (node.archive == null && "file".equals(node.uri.getScheme())) {
            File f = new File(node.uri.getPath());
            if (f.isFile() && f.canRead()) return f;
        }
        return null;
    }

    @Override
    public boolean supportsBackup() {
        File local = asLocalFile();
        return local != null && local.getParentFile() != null && local.getParentFile().canWrite();
    }

    @Override
    public void writeBackup(byte[] originalBytes) throws Exception {
        File local = asLocalFile();
        if (local == null || local.getParentFile() == null) {
            throw new IOException("当前来源不支持在同目录写入 .bak 备份");
        }
        File bak = new File(local.getParentFile(), local.getName() + ".bak");
        try (FileOutputStream out = new FileOutputStream(bak)) {
            out.write(originalBytes == null ? new byte[0] : originalBytes);
        }
    }
}
