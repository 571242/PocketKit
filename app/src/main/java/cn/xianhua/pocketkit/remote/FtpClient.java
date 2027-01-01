package cn.xianhua.pocketkit.remote;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * FTP and FTPS (explicit TLS) with passive transfers.
 *
 * <p>Hand-written rather than pulling in commons-net: the subset needed here is connect, login,
 * {@code MLSD} listing with an {@code LIST} fallback, retrieve, store, delete, rename, mkdir. Active
 * mode is deliberately not implemented — it cannot work behind a phone's NAT.
 *
 * <p>{@code MLSD} is preferred because {@code LIST} output is server-specific; the fallback parses
 * the common Unix format and refuses to guess when a line does not match.
 */
public final class FtpClient implements RemoteClient {

    private static final int TIMEOUT_MS = 20_000;
    private static final int DRAIN_TIMEOUT_MS = 2_000;

    private final RemoteSession session;
    private final String serverHost;
    private final SSLSocketFactory sslSocketFactory;
    private final int timeoutMs;
    private final int drainTimeoutMs;
    private Socket control;
    private BufferedReader reader;
    private OutputStream writer;
    private volatile boolean closed;
    private volatile boolean poisoned;

    public FtpClient(RemoteSession session, String password) throws IOException {
        this(session, password, null, TIMEOUT_MS, DRAIN_TIMEOUT_MS);
    }

    public FtpClient(RemoteSession session, String password, SSLSocketFactory sslSocketFactory)
            throws IOException {
        this(session, password, sslSocketFactory, TIMEOUT_MS, DRAIN_TIMEOUT_MS);
    }

    FtpClient(RemoteSession session, String password, SSLSocketFactory sslSocketFactory,
            int timeoutMs, int drainTimeoutMs) throws IOException {
        this.session = session;
        this.serverHost = session == null || session.host == null ? "" : session.host.trim();
        this.sslSocketFactory = sslSocketFactory != null
                ? sslSocketFactory
                : (SSLSocketFactory) SSLSocketFactory.getDefault();
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : TIMEOUT_MS;
        this.drainTimeoutMs = drainTimeoutMs > 0 ? drainTimeoutMs : DRAIN_TIMEOUT_MS;
        connect(password == null ? "" : password);
    }

    private void connect(String password) throws IOException {
        if (serverHost.isEmpty()) throw new IOException("没有填写服务器地址");
        int port = session.port > 0 ? session.port : 21;
        try {
            control = new Socket();
            control.connect(new InetSocketAddress(serverHost, port), timeoutMs);
            control.setSoTimeout(timeoutMs);
            reader = new BufferedReader(new InputStreamReader(control.getInputStream(),
                    StandardCharsets.UTF_8));
            writer = control.getOutputStream();
            expect("220", "服务器没有正常应答");
            if (session.secure) {
                upgradeTls(serverHost);
            }
            String user = session.username == null || session.username.isEmpty() ? "anonymous" : session.username;
            Reply reply = command("USER " + user);
            if (reply.code == 331) {
                reply = command("PASS " + password);
            } else if (reply.code == 332) {
                throw new IOException("FTP 要求账号登录（ACCT），本客户端不支持");
            }
            if (reply.code >= 400) throw new IOException("FTP 登录失败：" + reply.text);
            // Binary mode is not optional: in ASCII mode the server rewrites line endings and every
            // non-text upload/download comes back corrupted, so a refusal is fatal rather than a
            // detail to ignore.
            Reply type = command("TYPE I");
            if (type.code >= 400) {
                throw new IOException("FTP 无法切换到二进制模式：" + type.text);
            }
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    private void upgradeTls(String host) throws IOException {
        try {
            Reply reply = command("AUTH TLS");
            if (reply.code >= 400) throw new IOException("服务器不支持 FTPS（" + reply.text + "）");
            SSLSocket tls = (SSLSocket) sslSocketFactory.createSocket(
                    control, host, control.getPort(), true);
            tls.setUseClientMode(true);
            // A bare SSLSocket validates the chain but not the host name, so a certificate issued
            // for another domain would be accepted. FTP has no URI to inherit this from, so it is
            // set explicitly, exactly as an HTTPS client would.
            javax.net.ssl.SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            control = tls;
            control.setSoTimeout(timeoutMs);
            reader = new BufferedReader(new InputStreamReader(control.getInputStream(),
                    StandardCharsets.UTF_8));
            writer = control.getOutputStream();
            // Both of these must succeed; if PROT P is refused and the session continues, the data
            // channel silently falls back to clear text while the UI still says FTPS.
            Reply pbsz = command("PBSZ 0");
            if (pbsz.code >= 400) throw new IOException("FTPS 的 PBSZ 被拒绝：" + pbsz.text);
            Reply prot = command("PROT P");
            if (prot.code >= 400) {
                throw new IOException("服务器拒绝加密数据通道（PROT P），已中止以免明文传输：" + prot.text);
            }
        } catch (IOException e) {
            throw new IOException("FTPS 握手失败：" + e.getMessage(), e);
        }
    }

    @Override public String label() { return session.secure ? "FTPS" : "FTP"; }

    @Override public String describe() {
        return label() + " " + session.endpoint() + "\n起始路径：" + session.rootPath()
                + (session.secure ? "" : "\n注意：未加密连接，密码以明文传输");
    }

    @Override public List<Entry> list(String path) throws IOException {
        String target = resolve(path);
        List<Entry> out;
        try {
            out = mlsd(target, path);
        } catch (MlsdUnsupportedException unsupported) {
            out = list(target, path);
        }
        out.sort((a, b) -> a.directory == b.directory
                ? a.name.compareToIgnoreCase(b.name)
                : (a.directory ? -1 : 1));
        return out;
    }

    private List<Entry> mlsd(String target, String logicalPath) throws IOException {
        List<Entry> out = new ArrayList<>();
        Socket data = passive();
        boolean preliminaryReceived = false;
        Throwable primary = null;
        try {
            Reply reply = command("MLSD " + target);
            if (isMlsdUnsupported(reply.code)) {
                throw new MlsdUnsupportedException(reply.text);
            }
            if (!isPreliminaryReply(reply.code)) {
                throw new IOException(reply.text);
            }
            preliminaryReceived = true;
            data = upgradeDataTls(data);
            try (BufferedReader in = new BufferedReader(new InputStreamReader(data.getInputStream(),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    Entry entry = parseMlsd(line, logicalPath);
                    if (entry != null) out.add(entry);
                }
            }
        } catch (IOException | RuntimeException e) {
            primary = e;
            throw e;
        } finally {
            closeQuietly(data);
            if (preliminaryReceived) {
                drainTransferComplete("列目录没有正常结束", primary);
            }
        }
        return out;
    }

    private Entry parseMlsd(String line, String logicalPath) {
        int space = line.indexOf(' ');
        if (space <= 0) return null;
        String facts = line.substring(0, space);
        String name = line.substring(space + 1).trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) return null;
        boolean directory = false;
        long size = -1;
        long modified = 0;
        for (String fact : facts.split(";")) {
            int eq = fact.indexOf('=');
            if (eq <= 0) continue;
            String key = fact.substring(0, eq).toLowerCase(Locale.ROOT);
            String value = fact.substring(eq + 1);
            if (key.equals("type")) directory = value.equalsIgnoreCase("dir") || value.equalsIgnoreCase("cdir")
                    || value.equalsIgnoreCase("pdir");
            else if (key.equals("size")) {
                try {
                    size = Long.parseLong(value);
                } catch (NumberFormatException ignored) {
                    // Keep unknown.
                }
            } else if (key.equals("modify")) {
                modified = parseModify(value);
            }
        }
        return new Entry(name, join(logicalPath, name), directory, size, modified);
    }

    private List<Entry> list(String target, String logicalPath) throws IOException {
        List<Entry> out = new ArrayList<>();
        Socket data = passive();
        boolean preliminaryReceived = false;
        Throwable primary = null;
        try {
            Reply reply = command("LIST " + target);
            if (!isPreliminaryReply(reply.code)) {
                throw new IOException(reply.text);
            }
            preliminaryReceived = true;
            data = upgradeDataTls(data);
            try (BufferedReader in = new BufferedReader(new InputStreamReader(data.getInputStream(),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    Entry entry = parseList(line, logicalPath);
                    if (entry != null) out.add(entry);
                }
            }
        } catch (IOException | RuntimeException e) {
            primary = e;
            throw e;
        } finally {
            closeQuietly(data);
            if (preliminaryReceived) {
                drainTransferComplete("列目录没有正常结束", primary);
            }
        }
        return out;
    }

    /** Parses the common Unix LIST format; anything else is skipped instead of guessed at. */
    private static Entry parseList(String line, String logicalPath) {
        String[] parts = line.split("\\s+", 9);
        if (parts.length < 9) return null;
        char type = parts[0].isEmpty() ? '?' : parts[0].charAt(0);
        if (type != '-' && type != 'd' && type != 'l') return null;
        if (type == 'l') return null; // A symlink would need its target resolved; skip it.
        long size = -1;
        try {
            size = Long.parseLong(parts[4]);
        } catch (NumberFormatException ignored) {
            // Keep unknown.
        }
        String name = parts[8];
        if (".".equals(name) || "..".equals(name)) return null;
        return new Entry(name, join(logicalPath, name), type == 'd', size, 0);
    }

    @Override public InputStream open(String path) throws IOException {
        Socket data = passive();
        boolean preliminaryReceived = false;
        try {
            Reply reply = command("RETR " + resolve(path));
            if (!isPreliminaryReply(reply.code)) {
                throw new IOException("FTP 下载失败：" + reply.text);
            }
            preliminaryReceived = true;
            data = upgradeDataTls(data);
            InputStream raw = data.getInputStream();
            final Socket transferSocket = data;
            return new FilterInputStream(raw) {
                private final AtomicBoolean streamClosed = new AtomicBoolean();
                private volatile boolean eof;

                @Override public int read() throws IOException {
                    int b = super.read();
                    if (b == -1) eof = true;
                    return b;
                }

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    int n = super.read(b, off, len);
                    if (n == -1) eof = true;
                    return n;
                }

                @Override public void close() throws IOException {
                    if (!streamClosed.compareAndSet(false, true)) return;
                    IOException primary = null;
                    try {
                        super.close();
                    } catch (IOException e) {
                        primary = e;
                    } finally {
                        closeQuietly(transferSocket);
                    }
                    try {
                        if (eof) {
                            drainTransferComplete("下载没有正常结束", primary);
                        } else {
                            drainEarlyDownloadClose("下载没有正常结束", primary);
                        }
                    } catch (IOException e) {
                        if (primary != null) {
                            primary.addSuppressed(e);
                        } else {
                            primary = e;
                        }
                    }
                    if (primary != null) throw primary;
                }
            };
        } catch (IOException | RuntimeException e) {
            closeQuietly(data);
            if (preliminaryReceived) {
                drainTransferComplete("下载没有正常结束", e);
            }
            throw e;
        }
    }

    @Override public void upload(String path, File source) throws IOException {
        if (source == null || !source.isFile()) {
            throw new IOException("无法读取本地文件");
        }
        try (InputStream in = new FileInputStream(source)) {
            Socket data = passive();
            boolean preliminaryReceived = false;
            Throwable primary = null;
            try {
                Reply reply = command("STOR " + resolve(path));
                if (!isPreliminaryReply(reply.code)) {
                    throw new IOException("FTP 上传失败：" + reply.text);
                }
                preliminaryReceived = true;
                data = upgradeDataTls(data);
                try (OutputStream raw = data.getOutputStream()) {
                    RemoteClients.copy(in, raw);
                    raw.flush();
                }
            } catch (IOException | RuntimeException e) {
                primary = e;
                throw e;
            } finally {
                closeQuietly(data);
                if (preliminaryReceived) {
                    // The server only reports completion after the data connection closes.
                    drainTransferComplete("上传没有正常结束", primary);
                }
            }
        }
    }

    @Override public void delete(String path, boolean directory) throws IOException {
        Reply reply = command((directory ? "RMD " : "DELE ") + resolve(path));
        if (reply.code >= 400) throw new IOException("FTP 删除失败：" + reply.text);
    }

    @Override public void mkdir(String path) throws IOException {
        Reply reply = command("MKD " + resolve(path));
        if (reply.code >= 400) throw new IOException("FTP 新建目录失败：" + reply.text);
    }

    @Override public void rename(String path, String newName) throws IOException {
        String destination = join(parentOf(path), newName);
        Reply reply = command("RNFR " + resolve(path));
        if (reply.code >= 400) throw new IOException("FTP 重命名失败：" + reply.text);
        reply = command("RNTO " + resolve(destination));
        if (reply.code >= 400) throw new IOException("FTP 重命名失败：" + reply.text);
    }

    boolean isPoisoned() {
        return poisoned;
    }

    @Override public boolean alive() {
        if (closed || poisoned || control == null || control.isClosed()) return false;
        try {
            return command("NOOP").code < 400;
        } catch (IOException e) {
            return false;
        }
    }

    @Override public void close() {
        boolean wasClosed = closed;
        Socket ctrl = control;
        if (ctrl != null) {
            try {
                if (!wasClosed && !poisoned && !ctrl.isClosed()) {
                    try {
                        command("QUIT");
                    } catch (IOException ignored) {
                        // Best effort.
                    }
                }
            } finally {
                closed = true;
                closeQuietly(ctrl);
                control = null;
                reader = null;
                writer = null;
            }
        } else {
            closed = true;
        }
    }

    /** Opens a plain passive TCP data connection: EPSV first, PASV as the fallback. */
    private Socket passive() throws IOException {
        Reply epsv = command("EPSV");
        if (epsv.code == 229) {
            return connectPassiveData(parseEpsvPort(epsv.text));
        }
        Reply pasv = command("PASV");
        if (pasv.code != 227) throw new IOException("FTP 被动模式失败：" + pasv.text);
        // Ignore the address the server advertises: behind NAT it is usually a private one
        // that is unroutable from here, and the control connection's peer is the only address
        // already proven to work.
        return connectPassiveData(parsePasvPort(pasv.text));
    }

    static int parseEpsvPort(String replyText) throws IOException {
        if (replyText == null) throw new IOException("FTP 被动模式返回无法解析");
        int open = replyText.indexOf('(');
        int close = replyText.lastIndexOf(')');
        if (open < 0 || close <= open) throw new IOException("FTP 被动模式返回无法解析");
        String inner = replyText.substring(open + 1, close);
        // RFC 2428 format is <d><d><d><port><d>, e.g. |||12345|
        if (inner.length() < 5) throw new IOException("FTP 被动模式端口无法解析");
        char delim = inner.charAt(0);
        if (inner.charAt(1) != delim || inner.charAt(2) != delim
                || inner.charAt(inner.length() - 1) != delim) {
            throw new IOException("FTP 被动模式端口无法解析");
        }
        String digits = inner.substring(3, inner.length() - 1);
        if (digits.isEmpty() || digits.length() > 5) {
            throw new IOException("FTP 被动模式端口无效");
        }
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') throw new IOException("FTP 被动模式端口无效");
        }
        try {
            return validatePort(Integer.parseInt(digits));
        } catch (NumberFormatException e) {
            throw new IOException("FTP 被动模式端口无法解析", e);
        }
    }

    static int parsePasvPort(String replyText) throws IOException {
        if (replyText == null) throw new IOException("FTP 被动模式返回无法解析");
        int open = replyText.indexOf('(');
        int close = replyText.lastIndexOf(')');
        if (open < 0 || close <= open) throw new IOException("FTP 被动模式返回无法解析");
        String[] parts = replyText.substring(open + 1, close).split(",");
        if (parts.length < 6) throw new IOException("FTP 被动模式返回无法解析");
        try {
            int hi = Integer.parseInt(parts[4].trim());
            int lo = Integer.parseInt(parts[5].trim());
            if (hi < 0 || hi > 255 || lo < 0 || lo > 255) {
                throw new IOException("FTP 被动模式端口无效");
            }
            return validatePort(hi * 256 + lo);
        } catch (NumberFormatException e) {
            throw new IOException("FTP 被动模式端口无法解析", e);
        }
    }

    static int validatePort(int port) throws IOException {
        if (port < 1 || port > 65535) {
            throw new IOException("FTP 被动模式端口无效：" + port);
        }
        return port;
    }

    private Socket connectPassiveData(int port) throws IOException {
        validatePort(port);
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(control.getInetAddress(), port), timeoutMs);
            plain.setSoTimeout(timeoutMs);
            return plain;
        } catch (IOException e) {
            closeQuietly(plain);
            throw new IOException("FTP 数据连接失败：" + e.getMessage(), e);
        }
    }

    private Socket upgradeDataTls(Socket plain) throws IOException {
        if (!session.secure) return plain;
        SSLSocket tls = null;
        try {
            // After PROT P the data channel is a separate TLS session. Leaving it in clear text
            // would encrypt only the commands while file contents travelled in the open.
            // RFC 4217 requires the TLS handshake to start after the server accepts the transfer
            // command with a 1xx reply, and certificate verification must match session.host.
            tls = (SSLSocket) sslSocketFactory.createSocket(
                    plain, serverHost, plain.getPort(), true);
            tls.setUseClientMode(true);
            javax.net.ssl.SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.setSoTimeout(timeoutMs);
            tls.startHandshake();
            return tls;
        } catch (IOException e) {
            closeQuietly(tls);
            closeQuietly(plain);
            throw new IOException("FTPS 数据连接握手失败：" + e.getMessage(), e);
        } catch (RuntimeException e) {
            closeQuietly(tls);
            closeQuietly(plain);
            throw e;
        }
    }

    private Reply command(String line) throws IOException {
        if (line == null || line.indexOf('\r') >= 0 || line.indexOf('\n') >= 0) {
            throw new IOException("FTP 命令包含非法换行符");
        }
        if (closed || poisoned || writer == null) throw new IOException("FTP 连接已关闭");
        try {
            writer.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            writer.flush();
        } catch (IOException e) {
            poisonControl();
            throw new IOException("FTP 发送命令失败：" + e.getMessage(), e);
        }
        return readReply();
    }

    private Reply readReply() throws IOException {
        if (closed || poisoned || reader == null) throw new IOException("FTP 连接已关闭");
        try {
            String line = reader.readLine();
            if (line == null) {
                throw new IOException("FTP 服务器关闭了连接");
            }
            if (line.length() < 3) {
                throw new IOException("FTP 应答格式异常：" + line);
            }
            int code;
            try {
                code = Integer.parseInt(line.substring(0, 3));
            } catch (NumberFormatException e) {
                throw new IOException("FTP 应答格式异常：" + line, e);
            }
            StringBuilder text = new StringBuilder(line);
            // Multi-line replies: "123-..." continues until "123 ".
            if (line.length() > 3 && line.charAt(3) == '-') {
                String terminator = line.substring(0, 3) + " ";
                while (true) {
                    String next = reader.readLine();
                    if (next == null) {
                        throw new IOException("FTP 服务器关闭了连接：多行应答未结束");
                    }
                    text.append('\n').append(next);
                    if (next.startsWith(terminator)) break;
                }
            }
            return new Reply(code, text.toString());
        } catch (IOException e) {
            poisonControl();
            throw e;
        }
    }

    private void expect(String code, String what) throws IOException {
        Reply reply = readReply();
        if (!String.valueOf(reply.code).equals(code)) {
            throw new IOException("FTP " + what + "：" + reply.text);
        }
    }

    private void expectTransferComplete(String what) throws IOException {
        Reply reply = readReply();
        if (reply.code != 226 && reply.code != 250) {
            throw new IOException("FTP " + what + "：" + reply.text);
        }
    }

    /**
     * Drains the server's post-1xx completion reply after a data transfer finishes or fails.
     *
     * <p>When {@code primary} is non-null, a bounded timeout is used to drain any pending reply so
     * the control channel stays synchronized; if draining fails, the control socket is poisoned and
     * closed so subsequent commands cannot read stale replies.
     */
    private void drainTransferComplete(String what, Throwable primary) throws IOException {
        if (primary == null) {
            expectTransferComplete(what);
            return;
        }
        Socket ctrl = control;
        int previousTimeout = timeoutMs;
        boolean timeoutAdjusted = false;
        try {
            if (ctrl != null && !ctrl.isClosed()) {
                previousTimeout = ctrl.getSoTimeout();
                ctrl.setSoTimeout(drainTimeoutMs);
                timeoutAdjusted = true;
            }
            readReply();
        } catch (IOException drainError) {
            poisonControl();
            if (drainError != primary) {
                primary.addSuppressed(drainError);
            }
        } finally {
            if (timeoutAdjusted && ctrl != null && !ctrl.isClosed() && !poisoned) {
                try {
                    ctrl.setSoTimeout(previousTimeout);
                } catch (IOException ignored) {
                    // Best effort.
                }
            }
        }
    }

    /**
     * Bounded completion drain for download streams closed before EOF.
     *
     * <p>Accepts RFC 959 {@code 426} alongside {@code 226}/{@code 250} so cancelled transfers keep
     * the control socket synchronized. If draining times out or fails, the control socket is
     * poisoned so the next operation reconnects cleanly without throwing a spurious close error.
     */
    private void drainEarlyDownloadClose(String what, Throwable primary) throws IOException {
        Socket ctrl = control;
        int previousTimeout = timeoutMs;
        boolean timeoutAdjusted = false;
        Reply reply;
        try {
            if (ctrl != null && !ctrl.isClosed()) {
                previousTimeout = ctrl.getSoTimeout();
                ctrl.setSoTimeout(drainTimeoutMs);
                timeoutAdjusted = true;
            }
            reply = readReply();
        } catch (IOException drainError) {
            poisonControl();
            if (primary != null && drainError != primary) {
                primary.addSuppressed(drainError);
            }
            return;
        } finally {
            if (timeoutAdjusted && ctrl != null && !ctrl.isClosed() && !poisoned) {
                try {
                    ctrl.setSoTimeout(previousTimeout);
                } catch (IOException ignored) {
                    // Best effort.
                }
            }
        }
        if (reply.code != 226 && reply.code != 250 && reply.code != 426) {
            IOException unexpected = new IOException("FTP " + what + "：" + reply.text);
            if (primary != null) {
                primary.addSuppressed(unexpected);
            } else {
                throw unexpected;
            }
        }
    }

    private void poisonControl() {
        poisoned = true;
        closed = true;
        Socket ctrl = control;
        control = null;
        reader = null;
        writer = null;
        closeQuietly(ctrl);
    }

    private static boolean isPreliminaryReply(int code) {
        return code >= 100 && code < 200;
    }

    private static boolean isMlsdUnsupported(int code) {
        return code == 500 || code == 501 || code == 502 || code == 504;
    }

    private static final class MlsdUnsupportedException extends IOException {
        MlsdUnsupportedException(String message) {
            super(message);
        }
    }

    private static final class Reply {
        final int code;
        final String text;

        Reply(int code, String text) {
            this.code = code;
            this.text = text;
        }
    }

    private String resolve(String path) {
        if (path == null || path.isEmpty()) return session.rootPath();
        return path;
    }

    private static long parseModify(String value) {
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyyMMddHHmmss", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            return format.parse(value).getTime();
        } catch (ParseException e) {
            return 0;
        }
    }

    private static String parentOf(String path) {
        if (path == null || path.isEmpty()) return "/";
        String out = path;
        while (out.length() > 1 && out.endsWith("/")) out = out.substring(0, out.length() - 1);
        int slash = out.lastIndexOf('/');
        return slash <= 0 ? "/" : out.substring(0, slash);
    }

    private static String join(String parent, String child) {
        String base = parent == null || parent.isEmpty() ? "/" : parent;
        if (!base.endsWith("/")) base = base + "/";
        return base + child;
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing useful to do.
        }
    }
}
