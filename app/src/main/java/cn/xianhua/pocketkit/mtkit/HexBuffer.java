package cn.xianhua.pocketkit.mtkit;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 RandomAccessFile 按需随机读取 + 稀疏脏字节覆写表（TreeMap）的十六进制数据缓冲引擎。
 * 无论是几十字节的配置还是数百 MB 的镜像/安装包，都能以恒定极低内存毫秒级随机翻页，
 * 支持单字节编辑、多步撤销重做、流式字节/文本搜索以及原位补丁写回或另存导出。
 */
final class HexBuffer implements Closeable {
    private static final int MAX_UNDO = 200;
    private static final int SEARCH_CHUNK = 64 * 1024;
    private static final long MAX_STAGED_STREAM_BYTES = 64L * 1024 * 1024;
    private static final long MAX_BACKUP_BYTES = 16L * 1024 * 1024;

    private final MtSource source;
    private final File backingFile;
    private final boolean tempBacking;
    private final RandomAccessFile raf;
    private final long length;

    /** 稀疏修改表：仅保存被用户改动的偏移位置及新字节值 */
    private final TreeMap<Long, Byte> dirty = new TreeMap<>();
    private final Deque<PatchOp> undoStack = new ArrayDeque<>();
    private final Deque<PatchOp> redoStack = new ArrayDeque<>();

    private static final class PatchOp {
        final long offset;
        final byte oldValue;
        final byte newValue;
        final boolean wasDirty;

        PatchOp(long offset, byte oldValue, byte newValue, boolean wasDirty) {
            this.offset = offset;
            this.oldValue = oldValue;
            this.newValue = newValue;
            this.wasDirty = wasDirty;
        }
    }

    private HexBuffer(MtSource source, File backingFile, boolean tempBacking) throws IOException {
        this.source = source;
        this.backingFile = backingFile;
        this.tempBacking = tempBacking;
        this.raf = new RandomAccessFile(backingFile, "r");
        this.length = raf.length();
    }

    /** 打开来源为随机可访问缓冲：本地文件零拷贝直读，非本地流按需落盘到应用临时目录 */
    static HexBuffer open(Context context, MtSource source) throws Exception {
        File local = source.asLocalFile();
        if (local != null && local.isFile() && local.canRead()) {
            return new HexBuffer(source, local, false);
        }
        File dir = new File(context.getCacheDir(), "mtkit-hex");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建十六进制临时缓存目录");
        }
        File temp = File.createTempFile("hex-", ".bin", dir);
        long copied = 0;
        try (InputStream in = source.openRead();
             FileOutputStream out = new FileOutputStream(temp)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                copied += n;
                if (copied > MAX_STAGED_STREAM_BYTES) {
                    throw new IOException("流式来源超过 64 MB 临时缓存上限，请先提取到本地存储再编辑");
                }
                out.write(buf, 0, n);
            }
        } catch (Exception ex) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            throw ex;
        }
        return new HexBuffer(source, temp, true);
    }

    long length() {
        return length;
    }

    boolean writable() {
        return source.writable();
    }

    boolean isDirty() {
        return !dirty.isEmpty();
    }

    int dirtyCount() {
        return dirty.size();
    }

    boolean isByteDirty(long offset) {
        return dirty.containsKey(offset);
    }

    boolean canUndo() {
        return !undoStack.isEmpty();
    }

    boolean canRedo() {
        return !redoStack.isEmpty();
    }

    /** 按需读取指定偏移区间的合成字节（原始字节叠加稀疏脏字节） */
    synchronized byte[] readSlice(long offset, int count) throws IOException {
        if (length <= 0 || offset < 0 || offset >= length || count <= 0) {
            return new byte[0];
        }
        int actual = (int) Math.min(count, length - offset);
        byte[] data = new byte[actual];
        raf.seek(offset);
        int readTotal = 0;
        while (readTotal < actual) {
            int n = raf.read(data, readTotal, actual - readTotal);
            if (n < 0) break;
            readTotal += n;
        }
        if (readTotal < actual) {
            byte[] shrink = new byte[readTotal];
            System.arraycopy(data, 0, shrink, 0, readTotal);
            data = shrink;
        }
        if (!dirty.isEmpty() && data.length > 0) {
            Map<Long, Byte> sub = dirty.subMap(offset, true, offset + data.length - 1, true);
            for (Map.Entry<Long, Byte> entry : sub.entrySet()) {
                int idx = (int) (entry.getKey() - offset);
                if (idx >= 0 && idx < data.length) {
                    data[idx] = entry.getValue();
                }
            }
        }
        return data;
    }

    /** 读取单字节（含脏覆写） */
    synchronized int readByte(long offset) throws IOException {
        if (offset < 0 || offset >= length) return -1;
        Byte d = dirty.get(offset);
        if (d != null) return d & 0xFF;
        raf.seek(offset);
        return raf.read();
    }

    /** 原始未修改字节值 */
    private byte readOriginalByte(long offset) throws IOException {
        raf.seek(offset);
        int b = raf.read();
        return (byte) (b < 0 ? 0 : b);
    }

    /** 修改指定偏移处的单字节并压入撤销栈 */
    synchronized void setByte(long offset, byte value) throws IOException {
        if (offset < 0 || offset >= length) return;
        boolean wasDirty = dirty.containsKey(offset);
        byte oldVal = wasDirty ? dirty.get(offset) : readOriginalByte(offset);
        if (oldVal == value) return;

        byte origVal = readOriginalByte(offset);
        if (value == origVal) {
            dirty.remove(offset);
        } else {
            dirty.put(offset, value);
        }
        undoStack.push(new PatchOp(offset, oldVal, value, wasDirty));
        while (undoStack.size() > MAX_UNDO) {
            undoStack.removeLast();
        }
        redoStack.clear();
    }

    /** 撤销最近一步字节修改，返回被恢复的偏移（无操作返回 -1） */
    synchronized long undo() {
        if (undoStack.isEmpty()) return -1L;
        PatchOp op = undoStack.pop();
        if (op.wasDirty) {
            dirty.put(op.offset, op.oldValue);
        } else {
            dirty.remove(op.offset);
        }
        redoStack.push(op);
        return op.offset;
    }

    /** 重做最近一步字节修改，返回被重做的偏移（无操作返回 -1） */
    synchronized long redo() throws IOException {
        if (redoStack.isEmpty()) return -1L;
        PatchOp op = redoStack.pop();
        byte origVal = readOriginalByte(op.offset);
        if (op.newValue == origVal) {
            dirty.remove(op.offset);
        } else {
            dirty.put(op.offset, op.newValue);
        }
        undoStack.push(op);
        return op.offset;
    }

    /** 将全部稀疏脏补丁安全写回底层来源（支持本地大文件原位补丁写回与 .bak 备份） */
    synchronized long save(boolean createBackup) throws Exception {
        if (!source.writable()) {
            throw new IOException("当前来源为只读模式，请使用另存为导出");
        }
        if (dirty.isEmpty()) {
            return length;
        }
        File local = source.asLocalFile();
        if (local != null && local.isFile() && local.canWrite()) {
            if (createBackup) {
                File bak = new File(local.getParentFile(), local.getName() + ".bak");
                copyFile(local, bak);
            }
            try (RandomAccessFile rw = new RandomAccessFile(local, "rw")) {
                for (Map.Entry<Long, Byte> entry : dirty.entrySet()) {
                    rw.seek(entry.getKey());
                    rw.writeByte(entry.getValue() & 0xFF);
                }
                rw.getFD().sync();
            }
            dirty.clear();
            undoStack.clear();
            redoStack.clear();
            return local.length();
        }

        // 流式可写来源（如 ZIP 内条目或 SAF 文件）：整包合成流回写
        if (createBackup && source.supportsBackup() && length <= MAX_BACKUP_BYTES) {
            source.writeBackup(readAllOriginalBytes());
        }
        try (OutputStream out = source.openWrite()) {
            streamPatchedTo(out);
        }
        // 同步更新本地临时镜像，保证后续继续翻页读取一致
        if (tempBacking && backingFile.canWrite()) {
            try (RandomAccessFile rw = new RandomAccessFile(backingFile, "rw")) {
                for (Map.Entry<Long, Byte> entry : dirty.entrySet()) {
                    rw.seek(entry.getKey());
                    rw.writeByte(entry.getValue() & 0xFF);
                }
            }
        }
        dirty.clear();
        undoStack.clear();
        redoStack.clear();
        return length;
    }

    /** 将合成后的全部字节导出到内存数组（受限于安全导出上限，用于 SaveAsHandler 另存到对侧窗口） */
    synchronized byte[] exportPatchedBytes(long maxLimit) throws IOException {
        if (length > maxLimit) {
            throw new IOException("文件体积超过另存导出上限（" + MtTheme.formatSize(maxLimit) + "）");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(256, length));
        streamPatchedTo(out);
        return out.toByteArray();
    }

    private void streamPatchedTo(OutputStream out) throws IOException {
        long pos = 0;
        while (pos < length) {
            int chunk = (int) Math.min(32 * 1024, length - pos);
            byte[] slice = readSlice(pos, chunk);
            out.write(slice);
            pos += slice.length;
            if (slice.length == 0) break;
        }
    }

    private byte[] readAllOriginalBytes() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(256, length));
        raf.seek(0);
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = raf.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new java.io.FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    /**
     * 后台流式搜索指定字节模式（从 startOffset 向后查找，支持随时取消）。
     * 未命中返回 -1L。
     */
    long searchForward(byte[] pattern, long startOffset, AtomicBoolean cancelled) throws IOException {
        if (pattern == null || pattern.length == 0 || length < pattern.length) {
            return -1L;
        }
        long pos = Math.max(0L, startOffset);
        int patLen = pattern.length;
        int overlap = Math.max(0, patLen - 1);
        while (pos < length) {
            if (cancelled != null && cancelled.get()) return -1L;
            int toRead = (int) Math.min(SEARCH_CHUNK + overlap, length - pos);
            if (toRead < patLen) return -1L;
            byte[] chunk = readSlice(pos, toRead);
            int hit = indexOfBytes(chunk, pattern);
            if (hit >= 0) {
                return pos + hit;
            }
            if (pos + toRead >= length) break;
            pos += SEARCH_CHUNK;
        }
        return -1L;
    }

    private static int indexOfBytes(byte[] haystack, byte[] needle) {
        int limit = haystack.length - needle.length;
        byte first = needle[0];
        for (int i = 0; i <= limit; i++) {
            if (haystack[i] != first) continue;
            boolean ok = true;
            for (int j = 1; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    ok = false;
                    break;
                }
            }
            if (ok) return i;
        }
        return -1;
    }

    /** 将用户输入的十六进制序列（支持空格/冒号/0x前缀）解析为字节数组 */
    static byte[] parseHexQuery(String raw) {
        if (raw == null) return null;
        String cleaned = raw.replace("0x", "")
                .replace("0X", "")
                .replaceAll("[\\s,:-]+", "");
        if (cleaned.isEmpty() || (cleaned.length() & 1) != 0) {
            return null;
        }
        byte[] result = new byte[cleaned.length() / 2];
        for (int i = 0; i < result.length; i++) {
            int hi = Character.digit(cleaned.charAt(i * 2), 16);
            int lo = Character.digit(cleaned.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            result[i] = (byte) ((hi << 4) | lo);
        }
        return result;
    }

    /** 将用户输入字符串按指定编码转为字节序列供搜索 */
    static byte[] parseTextQuery(String text, Charset charset) {
        if (text == null || text.isEmpty()) return null;
        return text.getBytes(charset == null ? StandardCharsets.UTF_8 : charset);
    }

    /** 解码指定偏移处的小端/大端多类型数值，供底部数据检查器展示 */
    String inspectAt(long offset) {
        if (offset < 0 || offset >= length) return "未选中字节";
        try {
            byte[] b = readSlice(offset, 8);
            if (b.length == 0) return "偏移越界";
            int u8 = b[0] & 0xFF;
            int s8 = b[0];
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(java.util.Locale.ROOT,
                    "偏移 0x%08X (%d) | Hex %02X | Dec %d (u8:%d) | Bin %s",
                    offset, offset, u8, s8, u8,
                    String.format("%8s", Integer.toBinaryString(u8)).replace(' ', '0')));
            if (b.length >= 2) {
                int u16Le = (b[0] & 0xFF) | ((b[1] & 0xFF) << 8);
                int u16Be = ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
                sb.append(String.format(java.util.Locale.ROOT,
                        "\nInt16 LE:%d (u:%d) · BE:%d (u:%d)", (short) u16Le, u16Le, (short) u16Be, u16Be));
            }
            if (b.length >= 4) {
                int i32Le = (b[0] & 0xFF) | ((b[1] & 0xFF) << 8)
                        | ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 24);
                int i32Be = ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16)
                        | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
                float fLe = Float.intBitsToFloat(i32Le);
                sb.append(String.format(java.util.Locale.ROOT,
                        "\nInt32 LE:%d · BE:%d | Float(LE):%.4g", i32Le, i32Be, fLe));
            }
            // 预览 UTF-8 可打印片段
            String utf8 = new String(b, StandardCharsets.UTF_8)
                    .replace('\r', ' ').replace('\n', ' ').replace('\0', '.');
            sb.append("\nUTF-8 片段: ").append(utf8);
            return sb.toString();
        } catch (IOException ex) {
            return "读取失败：" + ex.getMessage();
        }
    }

    /** 列出所有已修改偏移列表（调试/保存摘要用） */
    synchronized List<Long> dirtyOffsets() {
        return new ArrayList<>(dirty.keySet());
    }

    @Override
    public synchronized void close() {
        try {
            raf.close();
        } catch (IOException ignored) {
        }
        if (tempBacking && backingFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            backingFile.delete();
        }
    }
}
