package cn.xianhua.pocketkit;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 有界、平台无关的文件管理器底层纯算法与安全原语，同时供宿主机自测直接验证。
 */
public final class ManagerAlgorithms {
    private ManagerAlgorithms() {}

    /** 字节流传输或哈希计算进度回调，抛出 IOException（如 InterruptedIOException）可立即中止。 */
    public interface ProgressListener {
        void onProgress(long processedBytes) throws IOException;
    }

    /** 全量文件校验结果（单遍流式读取同时产出四种摘要）。 */
    public static final class FullHashes {
        public final long bytes;
        public final String crc32;
        public final String md5;
        public final String sha1;
        public final String sha256;

        public FullHashes(long bytes, String crc32, String md5, String sha1, String sha256) {
            this.bytes = bytes;
            this.crc32 = crc32;
            this.md5 = md5;
            this.sha1 = sha1;
            this.sha256 = sha256;
        }
    }

    // ==================== 原有核心安全与基础契约（保持 100% 兼容） ====================

    public static String safeName(String value) throws IOException {
        if (value == null || value.trim().isEmpty() || value.equals(".") || value.equals("..")
                || value.contains("/") || value.contains("\\") || value.indexOf(0) >= 0) {
            throw new IOException("名称不能为空，也不能含路径分隔符");
        }
        return value;
    }

    public static boolean safeZipPath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.contains("\\")
                || path.contains("//") || path.indexOf(0) >= 0 || path.contains(":")) {
            return false;
        }
        for (String part : path.split("/")) {
            if (part.equals("..") || part.equals(".")) return false;
        }
        return true;
    }

    public static boolean withinRoot(File root, File path) throws IOException {
        String base = root.getCanonicalPath(), candidate = path.getCanonicalPath();
        return candidate.equals(base) || candidate.startsWith(base + File.separator);
    }

    public static boolean androidPrivateDirectory(File sharedRoot, File path) throws IOException {
        if (!withinRoot(sharedRoot, path)) return false;
        String base = sharedRoot.getCanonicalPath(), candidate = path.getCanonicalPath();
        String relative = candidate.substring(base.length()).replace(File.separatorChar, '/');
        if (relative.startsWith("/")) relative = relative.substring(1);
        return relative.equals("Android/data") || relative.startsWith("Android/data/")
                || relative.equals("Android/obb") || relative.startsWith("Android/obb/");
    }

    public static boolean sameStorageSource(String scheme, String authority, String nextScheme, String nextAuthority) {
        return Objects.equals(scheme, nextScheme)
                && (!"content".equals(scheme) || Objects.equals(authority, nextAuthority));
    }

    public static String primaryDocumentRelativePath(String documentId) throws IOException {
        if (documentId == null || !documentId.startsWith("primary:")) return null;
        String path = documentId.substring("primary:".length());
        if (path.startsWith("/") || path.contains("\\") || path.indexOf(0) >= 0) {
            throw new IOException("系统文档路径不安全");
        }
        if (!path.isEmpty()) {
            for (String part : path.split("/", -1)) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                    throw new IOException("系统文档路径不安全");
                }
            }
        }
        return path;
    }

    /**
     * 将形如 {@code volume:relative/path} 的系统文档 ID 拆分为卷标识与相对路径，支持外置 SD 卡与 U 盘卷定位。
     */
    public static String[] documentVolumeAndPath(String documentId) throws IOException {
        if (documentId == null) return null;
        int colon = documentId.indexOf(':');
        if (colon <= 0) return null;
        String volume = documentId.substring(0, colon), path = documentId.substring(colon + 1);
        if (volume.contains("/") || volume.contains("\\") || volume.indexOf(0) >= 0) {
            throw new IOException("系统文档路径不安全");
        }
        if (path.startsWith("/") || path.contains("\\") || path.indexOf(0) >= 0) {
            throw new IOException("系统文档路径不安全");
        }
        if (!path.isEmpty()) {
            for (String part : path.split("/", -1)) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                    throw new IOException("系统文档路径不安全");
                }
            }
        }
        return new String[]{volume, path};
    }

    public static String localListFailure(File directory, File sharedRoot, String accessState, String storageState)
            throws IOException {
        String reason;
        if (!directory.exists()) reason = "目录已不存在";
        else if (!directory.isDirectory()) reason = "目标不是目录";
        else if (androidPrivateDirectory(sharedRoot, directory)) {
            reason = "Android 限制访问其他应用的 Android/data 或 Android/obb；所有文件访问也不会开放该目录";
        } else if (!directory.canRead()) reason = "系统拒绝读取该本地目录";
        else reason = "系统未返回目录条目；存储可能未挂载、正忙或被系统策略限制";
        return reason + "\n路径：" + directory.getAbsolutePath()
                + "\n所有文件访问：" + accessState + "\n存储状态：" + storageState;
    }

    public static String errorCategory(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof InterruptedIOException) return "操作已取消";
            if (current instanceof SecurityException) return "权限拒绝";
            if (current instanceof FileNotFoundException) return "路径不存在";
        }
        return error instanceof IOException ? "存储或来源错误" : "操作错误";
    }

    public static long transfer(InputStream in, OutputStream out, long limit) throws IOException {
        return transferWithProgress(in, out, limit, null);
    }

    public static long transferWithProgress(InputStream in, OutputStream out, long limit, ProgressListener listener)
            throws IOException {
        byte[] buffer = new byte[65536];
        long count = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已取消");
            if (n == 0) continue;
            count += n;
            if (count > limit) throw new IOException("超过本次操作的大小上限，未删除源文件");
            out.write(buffer, 0, n);
            if (listener != null) listener.onProgress(count);
        }
        return count;
    }

    public static InputStream zipInput(File file, String name, long limit) throws IOException {
        ZipFile zip = new ZipFile(file);
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory()) {
            zip.close();
            throw new IOException("压缩包条目不存在或为目录");
        }
        if (entry.getSize() > limit) {
            zip.close();
            throw new IOException("压缩条目超过读取大小上限");
        }
        try {
            return new FilterInputStream(zip.getInputStream(entry)) {
                final CRC32 crc = new CRC32();
                long bytes;

                private void check(int count) throws IOException {
                    if (count < 0) {
                        if ((entry.getSize() >= 0 && bytes != entry.getSize())
                                || (entry.getCrc() >= 0 && crc.getValue() != entry.getCrc())) {
                            throw new IOException("压缩条目损坏：长度或 CRC 不匹配");
                        }
                        return;
                    }
                    bytes += count;
                    if (bytes > limit) throw new IOException("解压数据超过读取上限");
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                }

                @Override public int read() throws IOException {
                    int b = in.read();
                    if (b >= 0) crc.update(b);
                    check(b < 0 ? -1 : 1);
                    return b;
                }

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    int n = in.read(b, off, len);
                    if (n > 0) crc.update(b, off, n);
                    check(n);
                    return n;
                }

                @Override public long skip(long n) throws IOException {
                    byte[] buffer = new byte[8192];
                    long total = 0;
                    while (total < n) {
                        int size = read(buffer, 0, (int) Math.min(buffer.length, n - total));
                        if (size < 0) break;
                        total += size;
                    }
                    return total;
                }

                @Override public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        zip.close();
                    }
                }
            };
        } catch (Exception e) {
            zip.close();
            throw e;
        }
    }

    public static String hashes(InputStream in) throws Exception {
        FullHashes full = computeFullHashes(in, null);
        return "字节数：" + full.bytes
                + "\nCRC32: " + full.crc32
                + "\nMD5: " + full.md5
                + "\nSHA-1: " + full.sha1
                + "\nSHA-256: " + full.sha256;
    }

    /** 单遍读取同时计算 CRC32、MD5、SHA-1、SHA-256。 */
    public static FullHashes computeFullHashes(InputStream in, ProgressListener listener) throws Exception {
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        CRC32 crc32 = new CRC32();
        byte[] buffer = new byte[65536];
        int n;
        long bytes = 0;
        while ((n = in.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已取消");
            if (n == 0) continue;
            bytes += n;
            crc32.update(buffer, 0, n);
            md5.update(buffer, 0, n);
            sha1.update(buffer, 0, n);
            sha256.update(buffer, 0, n);
            if (listener != null) listener.onProgress(bytes);
        }
        String crcHex = String.format(Locale.ROOT, "%08x", crc32.getValue());
        return new FullHashes(bytes, crcHex, hex(md5.digest()), hex(sha1.digest()), hex(sha256.digest()));
    }

    /** 比对用户粘贴的目标校验码，返回匹配的算法名称（如 "SHA-256"），不匹配返回 null。 */
    public static String matchExpectedHash(FullHashes hashes, String expectedRaw) {
        if (hashes == null || expectedRaw == null) return null;
        String cleaned = expectedRaw.replaceAll("[\\s:\\-]", "").toLowerCase(Locale.ROOT);
        if (cleaned.startsWith("0x") && cleaned.length() == 10) cleaned = cleaned.substring(2);
        if (cleaned.isEmpty()) return null;
        if (cleaned.equals(hashes.crc32)) return "CRC32";
        if (cleaned.equals(hashes.md5)) return "MD5";
        if (cleaned.equals(hashes.sha1)) return "SHA-1";
        if (cleaned.equals(hashes.sha256)) return "SHA-256";
        return null;
    }

    private static String hex(byte[] data) {
        StringBuilder s = new StringBuilder(data.length * 2);
        for (byte b : data) s.append(String.format(Locale.ROOT, "%02x", b & 255));
        return s.toString();
    }

    public static String hexPage(InputStream in, long offset) throws IOException {
        if (offset < 0) throw new IOException("偏移不能为负数");
        long left = offset;
        while (left > 0) {
            long n = in.skip(left);
            if (n == 0) {
                if (in.read() == -1) return "已到文件末尾";
                n = 1;
            }
            left -= n;
        }
        byte[] page = new byte[4096];
        int size = 0, n;
        while (size < page.length && (n = in.read(page, size, page.length - size)) != -1) size += n;
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < size; i += 16) {
            s.append(String.format(Locale.ROOT, "%08X  ", offset + i));
            StringBuilder ascii = new StringBuilder();
            for (int j = 0; j < 16; j++) {
                if (i + j < size) {
                    int b = page[i + j] & 255;
                    s.append(String.format(Locale.ROOT, "%02X ", b));
                    ascii.append(b >= 32 && b < 127 ? (char) b : '.');
                } else {
                    s.append("   ");
                }
            }
            s.append(" ").append(ascii).append('\n');
        }
        return size == 0 ? "已到文件末尾" : s.toString();
    }

    public static String utf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        transfer(in, out, 262144);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("不是有效 UTF-8 文本，请用十六进制查看", e);
        }
    }

    public static String diff(String before, String after) throws IOException {
        String[] a = before.split("\n", -1), b = after.split("\n", -1);
        if (a.length > 1600 || b.length > 1600) {
            throw new IOException("逐行对比最多支持每份 1600 行；请先拆分大文件");
        }
        int[][] lcs = new int[a.length + 1][b.length + 1];
        for (int i = a.length - 1; i >= 0; i--) {
            for (int j = b.length - 1; j >= 0; j--) {
                lcs[i][j] = a[i].equals(b[j]) ? 1 + lcs[i + 1][j + 1] : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        StringBuilder out = new StringBuilder("− 原文件 / + 新文件（UTF-8，保留换行差异）\n");
        int i = 0, j = 0;
        while (i < a.length || j < b.length) {
            if (i < a.length && j < b.length && a[i].equals(b[j])) {
                out.append("  ").append(a[i++]);
                j++;
            } else if (j < b.length && (i == a.length || lcs[i][j + 1] > lcs[i + 1][j])) {
                out.append("+ ").append(b[j++]);
            } else {
                out.append("− ").append(a[i++]);
            }
            out.append('\n');
        }
        return out.toString();
    }

    // ==================== 新增：高级匹配、自然排序与权限换算工具 ====================

    /**
     * 编译通配符（支持 {@code *}、{@code ?} 及分号分隔多组规则如 {@code *.apk;*.zip}）或正则表达式。
     */
    public static Pattern compileNamePattern(String expression, boolean regexMode, boolean caseSensitive)
            throws IOException {
        if (expression == null || expression.trim().isEmpty()) {
            throw new IOException("匹配表达式不能为空");
        }
        int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        if (regexMode) {
            try {
                return Pattern.compile(expression, flags);
            } catch (PatternSyntaxException e) {
                throw new IOException("正则表达式语法有误：" + e.getDescription(), e);
            }
        }
        String[] parts = expression.split(";");
        StringBuilder regex = new StringBuilder();
        for (String raw : parts) {
            String token = raw.trim();
            if (token.isEmpty()) continue;
            if (regex.length() > 0) regex.append('|');
            regex.append("(?:");
            for (int i = 0; i < token.length(); i++) {
                char c = token.charAt(i);
                if (c == '*') regex.append(".*");
                else if (c == '?') regex.append('.');
                else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) regex.append('\\').append(c);
                else regex.append(c);
            }
            regex.append(')');
        }
        if (regex.length() == 0) throw new IOException("匹配表达式不能为空");
        return Pattern.compile("^(" + regex + ")$", flags);
    }

    /** 将 9 位权限掩码（0..0777）格式化为标准 rwxr-xr-x 字符串。 */
    public static String modeToRwx(int mode) {
        int m = mode & 0777;
        char[] out = new char[9];
        char[] symbols = {'r', 'w', 'x'};
        for (int i = 0; i < 9; i++) {
            int bit = 1 << (8 - i);
            out[i] = (m & bit) != 0 ? symbols[i % 3] : '-';
        }
        return new String(out);
    }

    /** 将 9 位权限掩码格式化为 4 位八进制字符串（如 0755、0644）。 */
    public static String modeToOctal(int mode) {
        int m = mode & 0777;
        return String.format(Locale.ROOT, "0%d%d%d", (m >> 6) & 7, (m >> 3) & 7, m & 7);
    }

    /** 解析用户输入的八进制权限字符串（如 "755" 或 "0644"）。 */
    public static int parseOctalMode(String text) throws IOException {
        if (text == null) throw new IOException("请输入八进制权限，如 0755 或 0644");
        String s = text.trim();
        if (s.length() == 4 && s.startsWith("0")) s = s.substring(1);
        if (s.length() != 3) throw new IOException("八进制权限应为 3 位或 0 开头的 4 位数字（000~777）");
        int result = 0;
        for (int i = 0; i < 3; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '7') throw new IOException("非法八进制数字：" + c + "（每位只能是 0~7）");
            result = (result << 3) | (c - '0');
        }
        return result;
    }

    /** POSIX 权限集合转 9 位整数掩码。 */
    public static int posixToMode(Set<PosixFilePermission> perms) {
        if (perms == null) return 0;
        int m = 0;
        if (perms.contains(PosixFilePermission.OWNER_READ)) m |= 0400;
        if (perms.contains(PosixFilePermission.OWNER_WRITE)) m |= 0200;
        if (perms.contains(PosixFilePermission.OWNER_EXECUTE)) m |= 0100;
        if (perms.contains(PosixFilePermission.GROUP_READ)) m |= 0040;
        if (perms.contains(PosixFilePermission.GROUP_WRITE)) m |= 0020;
        if (perms.contains(PosixFilePermission.GROUP_EXECUTE)) m |= 0010;
        if (perms.contains(PosixFilePermission.OTHERS_READ)) m |= 0004;
        if (perms.contains(PosixFilePermission.OTHERS_WRITE)) m |= 0002;
        if (perms.contains(PosixFilePermission.OTHERS_EXECUTE)) m |= 0001;
        return m;
    }

    /** 9 位整数掩码转 POSIX 权限集合。 */
    public static Set<PosixFilePermission> modeToPosix(int mode) {
        Set<PosixFilePermission> set = EnumSet.noneOf(PosixFilePermission.class);
        if ((mode & 0400) != 0) set.add(PosixFilePermission.OWNER_READ);
        if ((mode & 0200) != 0) set.add(PosixFilePermission.OWNER_WRITE);
        if ((mode & 0100) != 0) set.add(PosixFilePermission.OWNER_EXECUTE);
        if ((mode & 0040) != 0) set.add(PosixFilePermission.GROUP_READ);
        if ((mode & 0020) != 0) set.add(PosixFilePermission.GROUP_WRITE);
        if ((mode & 0010) != 0) set.add(PosixFilePermission.GROUP_EXECUTE);
        if ((mode & 0004) != 0) set.add(PosixFilePermission.OTHERS_READ);
        if ((mode & 0002) != 0) set.add(PosixFilePermission.OTHERS_WRITE);
        if ((mode & 0001) != 0) set.add(PosixFilePermission.OTHERS_EXECUTE);
        return set;
    }

    /** 读取本地文件的 9 位权限掩码（优先读真实 POSIX 属性，不支持时回退 File 读写执行状态）。 */
    public static int readLocalMode(File file) {
        if (file == null || !file.exists()) return 0;
        try {
            return posixToMode(Files.getPosixFilePermissions(file.toPath()));
        } catch (Exception ignored) {
            int m = 0;
            if (file.canRead()) m |= 0444;
            if (file.canWrite()) m |= 0200;
            if (file.canExecute() || file.isDirectory()) m |= 0111;
            return m;
        }
    }

    /** 尝试将 9 位权限掩码应用到本地文件（先尝试完整 POSIX，回退 Java File API）。 */
    public static boolean applyLocalMode(File file, int mode) {
        if (file == null || !file.exists()) return false;
        try {
            Files.setPosixFilePermissions(file.toPath(), modeToPosix(mode));
            return true;
        } catch (Exception ignored) {
            boolean ok = true;
            ok &= file.setReadable((mode & 0400) != 0, (mode & 0044) == 0);
            ok &= file.setWritable((mode & 0200) != 0, (mode & 0022) == 0);
            ok &= file.setExecutable((mode & 0100) != 0, (mode & 0011) == 0);
            return ok;
        }
    }

    /** 自然数字感知比较（例如 chapter2 排在 chapter10 前，忽略大小写）。 */
    public static int compareNatural(String a, String b) {
        if (a == null || b == null) return a == null ? (b == null ? 0 : -1) : 1;
        int ia = 0, ib = 0, na = a.length(), nb = b.length();
        while (ia < na && ib < nb) {
            char ca = a.charAt(ia), cb = b.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int za = ia;
                while (za < na && a.charAt(za) == '0') za++;
                int zb = ib;
                while (zb < nb && b.charAt(zb) == '0') zb++;
                int ea = za;
                while (ea < na && Character.isDigit(a.charAt(ea))) ea++;
                int eb = zb;
                while (eb < nb && Character.isDigit(b.charAt(eb))) eb++;
                int lenDiff = (ea - za) - (eb - zb);
                if (lenDiff != 0) return lenDiff;
                for (int k = 0; k < ea - za; k++) {
                    int digitDiff = a.charAt(za + k) - b.charAt(zb + k);
                    if (digitDiff != 0) return digitDiff;
                }
                int zeroDiff = (za - ia) - (zb - ib);
                if (zeroDiff != 0) return -zeroDiff;
                ia = ea;
                ib = eb;
            } else {
                char ua = Character.toLowerCase(Character.toUpperCase(ca));
                char ub = Character.toLowerCase(Character.toUpperCase(cb));
                if (ua != ub) return ua - ub;
                ia++;
                ib++;
            }
        }
        return (na - ia) - (nb - ib);
    }

    /** 提取小写扩展名（不含点），无扩展名返回空字符串。 */
    public static String extensionOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot <= 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 人类可读的字节格式化（纯 Java，不依赖 Android Context）。 */
    public static String formatBytes(long bytes) {
        if (bytes < 0) return "未知大小";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.2f MB", mb);
        double gb = mb / 1024.0;
        return String.format(Locale.ROOT, "%.2f GB", gb);
    }

    /** 标准中文习惯时间格式化。 */
    public static String formatTime(long millis, boolean includeSeconds) {
        if (millis <= 0) return "未知时间";
        SimpleDateFormat fmt = new SimpleDateFormat(
                includeSeconds ? "yyyy-MM-dd HH:mm:ss" : "yyyy-MM-dd HH:mm", Locale.ROOT);
        return fmt.format(new Date(millis));
    }
}
