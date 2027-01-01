package cn.xianhua.pocketkit.remote;

import com.hierynomus.protocol.transport.TransportException;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * Shared pure-Java safety and session-recovery decorator for all {@link RemoteClient} protocols.
 *
 * <p>Enforces:
 * <ul>
 *   <li>Cross-protocol rejection of CR/LF control characters in paths and entry names.</li>
 *   <li>Pre-delete emptiness checks for protocols whose native {@code DELETE} is recursive
 *       (WebDAV per RFC 4918).</li>
 *   <li>Centralized sibling temp-file staging for protocols that overwrite targets directly on
 *       upload (SFTP, SMB, FTP), while keeping WebDAV on direct OkHttp {@code PUT}.</li>
 *   <li>Single-retry session recovery for idempotent read calls ({@link #list} and {@link #open})
 *       without ever auto-retrying mutating operations.</li>
 * </ul>
 */
public final class SafeRemoteClient implements RemoteClient {

    @FunctionalInterface
    interface Reconnector {
        RemoteClient reconnect() throws IOException;
    }

    private final RemoteSession.Protocol protocol;
    private final Reconnector reconnector;
    private final Runnable onClose;
    private final Object lock = new Object();
    private volatile RemoteClient delegate;
    private volatile boolean closed;

    static SafeRemoteClient wrap(RemoteSession session, String password, RemoteClient initial) {
        RemoteSession snapshot = session.copy();
        final char[] secret = (password == null ? "" : password).toCharArray();
        final Object secretLock = new Object();
        final boolean[] wiped = new boolean[1];
        Reconnector reconnector = () -> {
            String pwd;
            synchronized (secretLock) {
                if (wiped[0]) {
                    throw new IOException("连接已关闭");
                }
                pwd = new String(secret);
            }
            return RemoteClients.openRaw(snapshot, pwd);
        };
        Runnable wipeSecret = () -> {
            synchronized (secretLock) {
                wiped[0] = true;
                Arrays.fill(secret, '\0');
            }
        };
        return new SafeRemoteClient(snapshot.protocol, initial, reconnector, wipeSecret);
    }

    SafeRemoteClient(RemoteSession.Protocol protocol, RemoteClient initial, Reconnector reconnector) {
        this(protocol, initial, reconnector, null);
    }

    private SafeRemoteClient(RemoteSession.Protocol protocol, RemoteClient initial,
            Reconnector reconnector, Runnable onClose) {
        if (protocol == null) throw new IllegalArgumentException("protocol == null");
        if (initial == null) throw new IllegalArgumentException("initial == null");
        this.protocol = protocol;
        this.delegate = initial;
        this.reconnector = reconnector;
        this.onClose = onClose;
    }

    @Override public String label() {
        RemoteClient current = delegate;
        return current != null ? current.label() : protocol.label;
    }

    @Override public String describe() {
        RemoteClient current = delegate;
        return current != null ? current.describe() : protocol.label;
    }

    @Override public List<Entry> list(String path) throws IOException {
        rejectControlChars(path, "路径");
        return executeRead(client -> client.list(path));
    }

    @Override public InputStream open(String path) throws IOException {
        rejectControlChars(path, "路径");
        return executeRead(client -> client.open(path));
    }

    @Override public void upload(String path, File source) throws IOException {
        rejectControlChars(path, "路径");
        if (source == null || !source.isFile() || !source.canRead()) {
            throw new IOException("无法读取本地文件");
        }
        RemoteClient current = requireOpenClient();
        if (protocol == RemoteSession.Protocol.WEBDAV) {
            // WebDAV uses direct OkHttp PUT without .part / temp files.
            current.upload(path, source);
            return;
        }
        stagedUpload(current, path, source);
    }

    @Override public void delete(String path, boolean directory) throws IOException {
        rejectControlChars(path, "路径");
        RemoteClient current = requireOpenClient();
        if (directory && protocol == RemoteSession.Protocol.WEBDAV) {
            List<Entry> children = current.list(path);
            if (!children.isEmpty()) {
                throw new IOException("目录不为空，请先删除目录内的文件");
            }
        }
        current.delete(path, directory);
    }

    @Override public void rename(String path, String newName) throws IOException {
        rejectControlChars(path, "路径");
        rejectControlChars(newName, "名称");
        if (newName == null || newName.trim().isEmpty()) {
            throw new IOException("新名称不能为空");
        }
        requireOpenClient().rename(path, newName);
    }

    @Override public void mkdir(String path) throws IOException {
        rejectControlChars(path, "路径");
        requireOpenClient().mkdir(path);
    }

    @Override public boolean alive() {
        if (closed) return false;
        RemoteClient current = delegate;
        if (current != null && current.alive()) {
            return true;
        }
        if (reconnector == null) {
            return false;
        }
        try {
            RemoteClient recovered = reconnectOnce(current);
            return !closed && recovered != null && recovered.alive();
        } catch (IOException e) {
            return false;
        }
    }

    @Override public void close() throws IOException {
        closed = true;
        if (onClose != null) {
            onClose.run();
        }
        RemoteClient toClose;
        synchronized (lock) {
            toClose = delegate;
            delegate = null;
        }
        if (toClose != null) {
            toClose.close();
        }
    }

    @FunctionalInterface
    private interface ReadAction<T> {
        T run(RemoteClient client) throws IOException;
    }

    private <T> T executeRead(ReadAction<T> action) throws IOException {
        if (closed) throw new IOException("连接已关闭");
        RemoteClient current = delegate;
        boolean reconnectedBeforeCall = false;
        if (current == null || !current.alive()) {
            if (reconnector == null) {
                if (current == null) throw new IOException("连接已断开");
            } else {
                current = reconnectOnce(current);
                reconnectedBeforeCall = true;
            }
        }
        try {
            return action.run(current);
        } catch (SftpHostKeys.Rejected e) {
            throw e;
        } catch (IOException e) {
            if (reconnectedBeforeCall || reconnector == null || closed
                    || !isRecoverableTransportError(e, current)) {
                throw e;
            }
            RemoteClient recovered = reconnectOnce(current);
            return action.run(recovered);
        }
    }

    private RemoteClient reconnectOnce(RemoteClient stale) throws IOException {
        if (closed) throw new IOException("连接已关闭");
        closeQuietly(stale);
        synchronized (lock) {
            if (delegate == stale) {
                delegate = null;
            }
        }
        RemoteClient next = reconnector.reconnect();
        if (next == null) {
            throw new IOException("重新连接失败");
        }
        synchronized (lock) {
            if (closed) {
                closeQuietly(next);
                throw new IOException("连接已关闭");
            }
            RemoteClient previous = delegate;
            delegate = next;
            if (previous != null && previous != stale && previous != next) {
                closeQuietly(previous);
            }
            return next;
        }
    }

    private RemoteClient requireOpenClient() throws IOException {
        if (closed) throw new IOException("连接已关闭");
        RemoteClient current = delegate;
        if (current == null || (current instanceof FtpClient && ((FtpClient) current).isPoisoned())) {
            if (reconnector != null) {
                return reconnectOnce(current);
            }
            if (current == null) throw new IOException("连接已断开");
        }
        return current;
    }

    private void stagedUpload(RemoteClient client, String targetPath, File source)
            throws IOException {
        char sep = protocol == RemoteSession.Protocol.SMB ? '\\' : '/';
        String normalized = normalizePath(targetPath, sep);
        String targetName = fileNameOf(normalized, sep);
        if (targetName.isEmpty()) {
            throw new IOException("上传目标文件名无效");
        }
        String parent = parentOf(normalized, sep);
        String token = UUID.randomUUID().toString().replace("-", "");
        String tempName = ".pocketkit-tmp-" + token;
        String tempPath = join(parent, tempName, sep);

        try {
            client.upload(tempPath, source);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(client, tempPath, e);
            throw e;
        }

        try {
            client.rename(tempPath, targetName);
            return;
        } catch (IOException initialRenameError) {
            // Target may already exist on protocols whose rename refuses overwrite (SMB, SFTP v3,
            // strict FTP). Attempt a safe backup-and-swap before giving up and cleaning tempPath.
            String backupName = ".pocketkit-bak-" + token;
            String backupPath = join(parent, backupName, sep);
            boolean movedExistingToBackup = false;
            try {
                client.rename(normalized, backupName);
                movedExistingToBackup = true;
            } catch (IOException backupError) {
                if (backupError != initialRenameError) {
                    initialRenameError.addSuppressed(backupError);
                }
                deleteQuietly(client, tempPath, initialRenameError);
                throw initialRenameError;
            }

            try {
                client.rename(tempPath, targetName);
            } catch (IOException promoteError) {
                if (movedExistingToBackup) {
                    try {
                        client.rename(backupPath, targetName);
                    } catch (IOException restoreError) {
                        if (restoreError != promoteError) {
                            promoteError.addSuppressed(restoreError);
                        }
                    }
                }
                deleteQuietly(client, tempPath, promoteError);
                throw promoteError;
            }

            try {
                client.delete(backupPath, false);
            } catch (IOException ignored) {
                // New file is already committed at targetPath; ignore best-effort backup cleanup.
            }
        }
    }

    static boolean isRecoverableTransportError(IOException error, RemoteClient client) {
        if (error == null) return false;
        if (error instanceof SftpHostKeys.Rejected) return false;
        if (client != null && !client.alive()) {
            return !isNonRecoverableSemanticError(error);
        }
        Throwable cursor = error;
        while (cursor != null) {
            if (cursor instanceof SftpHostKeys.Rejected) return false;
            if (cursor instanceof SSLHandshakeException || cursor instanceof SSLPeerUnverifiedException) {
                return false;
            }
            if (cursor instanceof SocketException
                    || cursor instanceof SocketTimeoutException
                    || cursor instanceof EOFException
                    || cursor instanceof ClosedChannelException
                    || cursor instanceof SSLException
                    || cursor instanceof TransportException
                    || cursor instanceof JSchException) {
                return true;
            }
            if (cursor instanceof SftpException) {
                int id = ((SftpException) cursor).id;
                if (id == ChannelSftp.SSH_FX_CONNECTION_LOST
                        || id == ChannelSftp.SSH_FX_NO_CONNECTION) {
                    return true;
                }
                if (id == ChannelSftp.SSH_FX_NO_SUCH_FILE
                        || id == ChannelSftp.SSH_FX_PERMISSION_DENIED) {
                    return false;
                }
            }
            cursor = cursor.getCause();
        }
        String msg = error.getMessage();
        if (msg != null) {
            if (msg.contains("FTP 连接已关闭")
                    || msg.contains("FTP 服务器关闭了连接")
                    || msg.contains("FTP 发送命令失败")
                    || msg.contains("控制通道")
                    || msg.contains("连接已断开")
                    || msg.contains("desync")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNonRecoverableSemanticError(IOException error) {
        Throwable cursor = error;
        while (cursor != null) {
            if (cursor instanceof SftpHostKeys.Rejected
                    || cursor instanceof SSLHandshakeException
                    || cursor instanceof SSLPeerUnverifiedException) {
                return true;
            }
            if (cursor instanceof SftpException) {
                int id = ((SftpException) cursor).id;
                if (id == ChannelSftp.SSH_FX_NO_SUCH_FILE
                        || id == ChannelSftp.SSH_FX_PERMISSION_DENIED) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    static void rejectControlChars(String value, String field) throws IOException {
        if (value == null) return;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n') {
                throw new IOException(field + "不能包含回车或换行符");
            }
        }
    }

    private static String normalizePath(String path, char sep) {
        if (path == null) return "";
        String value = sep == '\\' ? path.replace('/', '\\') : path;
        while (value.length() > 1 && value.charAt(value.length() - 1) == sep) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static String fileNameOf(String normalized, char sep) {
        if (normalized.isEmpty()) return "";
        if (normalized.length() == 1 && normalized.charAt(0) == sep) return "";
        int idx = normalized.lastIndexOf(sep);
        return idx < 0 ? normalized : normalized.substring(idx + 1);
    }

    private static String parentOf(String normalized, char sep) {
        int idx = normalized.lastIndexOf(sep);
        if (idx < 0) return "";
        if (idx == 0) return String.valueOf(sep);
        return normalized.substring(0, idx);
    }

    private static String join(String parent, String child, char sep) {
        if (parent == null || parent.isEmpty()) return child;
        if (parent.charAt(parent.length() - 1) == sep) return parent + child;
        return parent + sep + child;
    }

    private static void deleteQuietly(RemoteClient client, String tempPath, Throwable primary) {
        try {
            client.delete(tempPath, false);
        } catch (IOException | RuntimeException cleanupError) {
            if (primary != null && cleanupError != primary) {
                primary.addSuppressed(cleanupError);
            }
        }
    }

    private static void closeQuietly(RemoteClient client) {
        if (client == null) return;
        try {
            client.close();
        } catch (IOException | RuntimeException ignored) {
            // Already dead or closed.
        }
    }
}
