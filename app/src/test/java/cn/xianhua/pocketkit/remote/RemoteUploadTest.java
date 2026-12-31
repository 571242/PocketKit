package cn.xianhua.pocketkit.remote;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Host-side JVM self-test for whole-file {@link RemoteClient#upload(String, File)} across FTP,
 * WebDAV, and the shared 64 KiB {@link RemoteClients#copy(InputStream, OutputStream)} helper.
 */
public final class RemoteUploadTest {

    public static void main(String[] args) throws Exception {
        RemoteUploadTest suite = new RemoteUploadTest();
        suite.ftpUploadClosesDataSocketAndReads226BeforeList();
        suite.ftpUploadRejectsMissingSourceWithoutSendingStor();
        suite.webDavUploadSendsDirectPutWithoutTempFilesAndRefreshesList();
        suite.webDavUploadAbortsWithoutPartialPutOnInvalidSource();
        suite.sharedCopyWritesBulkChunksAndHandlesZeroReads();
        System.out.println("RemoteUploadTest: all 5 tests passed");
    }

    @Test
    public void ftpUploadClosesDataSocketAndReads226BeforeList() throws Exception {
        byte[] payload = patternBytes(200 * 1024 + 137);
        File source = writeTempFile("ftp-upload", payload);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        Map<String, byte[]> stored = new ConcurrentHashMap<>();
        AtomicReference<Throwable> serverError = new AtomicReference<>();

        try (ServerSocket controlServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = startLoopbackFtpServer(controlServer, events, stored, serverError);
            RemoteSession session = new RemoteSession();
            session.protocol = RemoteSession.Protocol.FTP;
            session.host = InetAddress.getLoopbackAddress().getHostAddress();
            session.port = controlServer.getLocalPort();
            session.username = "tester";
            session.startPath = "/";
            session.secure = false;

            try (FtpClient client = new FtpClient(session, "secret")) {
                client.upload("/upload.bin", source);
                List<RemoteClient.Entry> entries = client.list("/");

                check(stored.containsKey("/upload.bin"), "FTP server stored uploaded file");
                check(Arrays.equals(payload, stored.get("/upload.bin")),
                        "FTP uploaded payload matches source byte-for-byte");
                check(entries.size() == 1 && "upload.bin".equals(entries.get(0).name)
                                && entries.get(0).size == payload.length,
                        "FTP list() after upload returns uploaded file with exact size");

                int storIndex = events.indexOf("STOR /upload.bin");
                int eofIndex = events.indexOf("DATA_EOF");
                int reply226Index = events.indexOf("SENT_226");
                int mlsdIndex = events.indexOf("MLSD /");
                check(storIndex >= 0 && eofIndex > storIndex && reply226Index > eofIndex
                                && mlsdIndex > reply226Index,
                        "FTP ordering must be STOR -> DATA_EOF -> 226 -> MLSD, got: " + events);
            }
            serverThread.join(5000);
            if (serverError.get() != null) {
                throw new AssertionError("FTP server error", serverError.get());
            }
        } finally {
            source.delete();
        }
    }

    @Test
    public void ftpUploadRejectsMissingSourceWithoutSendingStor() throws Exception {
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        Map<String, byte[]> stored = new ConcurrentHashMap<>();
        AtomicReference<Throwable> serverError = new AtomicReference<>();
        File missing = new File(System.getProperty("java.io.tmpdir"),
                "pocketkit-missing-" + System.nanoTime() + ".bin");
        File dir = Files.createTempDirectory("pocketkit-dir").toFile();

        try (ServerSocket controlServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = startLoopbackFtpServer(controlServer, events, stored, serverError);
            RemoteSession session = new RemoteSession();
            session.protocol = RemoteSession.Protocol.FTP;
            session.host = InetAddress.getLoopbackAddress().getHostAddress();
            session.port = controlServer.getLocalPort();
            session.username = "tester";
            session.startPath = "/";
            session.secure = false;

            try (FtpClient client = new FtpClient(session, "secret")) {
                expectIOException(() -> client.upload("/missing.bin", missing),
                        "FTP upload must reject missing source");
                expectIOException(() -> client.upload("/dir.bin", dir),
                        "FTP upload must reject directory source");
                check(events.stream().noneMatch(e -> e.startsWith("STOR ")),
                        "FTP must not send STOR for invalid source files: " + events);
                check(client.alive(), "FTP control channel stays healthy after rejected local upload");
            }
            serverThread.join(5000);
            if (serverError.get() != null) {
                throw new AssertionError("FTP server error", serverError.get());
            }
        } finally {
            dir.delete();
        }
    }

    @Test
    public void webDavUploadSendsDirectPutWithoutTempFilesAndRefreshesList() throws Exception {
        byte[] payload = patternBytes(200 * 1024 + 59);
        File source = writeTempFile("dav-upload", payload);
        Map<String, byte[]> files = new ConcurrentHashMap<>();
        AtomicInteger putCount = new AtomicInteger();
        AtomicReference<String> contentLength = new AtomicReference<>();
        AtomicBoolean sawPartTempFile = new AtomicBoolean();
        File tmpDir = new File(System.getProperty("java.io.tmpdir"));

        try (LoopbackWebDavServer server = new LoopbackWebDavServer(files, putCount, contentLength,
                sawPartTempFile, tmpDir)) {
            RemoteSession session = new RemoteSession();
            session.protocol = RemoteSession.Protocol.WEBDAV;
            session.host = InetAddress.getLoopbackAddress().getHostAddress();
            session.port = server.port();
            session.basePath = "/";
            session.secure = false;

            try (WebDavClient client = new WebDavClient(session, "")) {
                client.upload("/report.bin", source);
                List<RemoteClient.Entry> entries = client.list("/");

                check(putCount.get() == 1, "WebDAV sent exactly one PUT");
                check(String.valueOf(payload.length).equals(contentLength.get()),
                        "WebDAV PUT sent exact Content-Length: " + contentLength.get());
                check(!sawPartTempFile.get() && !hasUploadPartTempFiles(tmpDir),
                        "WebDAV upload must not stage pocketkit-upload*.part temp files");
                check(Arrays.equals(payload, files.get("/report.bin")),
                        "WebDAV PUT body matches source file byte-for-byte");
                check(entries.size() == 1 && "report.bin".equals(entries.get(0).name)
                                && entries.get(0).size == payload.length,
                        "WebDAV list() after upload shows uploaded file");
            }
        } finally {
            source.delete();
        }
    }

    @Test
    public void webDavUploadAbortsWithoutPartialPutOnInvalidSource() throws Exception {
        byte[] original = "original-remote-content".getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> files = new ConcurrentHashMap<>();
        files.put("/important.txt", original);
        AtomicInteger putCount = new AtomicInteger();
        AtomicReference<String> contentLength = new AtomicReference<>();
        AtomicBoolean sawPartTempFile = new AtomicBoolean();
        File tmpDir = new File(System.getProperty("java.io.tmpdir"));

        File missing = new File(tmpDir, "pocketkit-missing-" + System.nanoTime() + ".txt");
        File dir = Files.createTempDirectory("pocketkit-dav-dir").toFile();
        File unreadable = writeTempFile("dav-unreadable", "secret".getBytes(StandardCharsets.UTF_8));
        boolean madeUnreadable = unreadable.setReadable(false, false);

        try (LoopbackWebDavServer server = new LoopbackWebDavServer(files, putCount, contentLength,
                sawPartTempFile, tmpDir)) {
            RemoteSession session = new RemoteSession();
            session.protocol = RemoteSession.Protocol.WEBDAV;
            session.host = InetAddress.getLoopbackAddress().getHostAddress();
            session.port = server.port();
            session.basePath = "/";
            session.secure = false;

            try (WebDavClient client = new WebDavClient(session, "")) {
                expectIOException(() -> client.upload("/important.txt", null),
                        "WebDAV upload must reject null source");
                expectIOException(() -> client.upload("/important.txt", missing),
                        "WebDAV upload must reject missing source");
                expectIOException(() -> client.upload("/important.txt", dir),
                        "WebDAV upload must reject directory source");
                if (madeUnreadable && !unreadable.canRead()) {
                    expectIOException(() -> client.upload("/important.txt", unreadable),
                            "WebDAV upload must reject unreadable source");
                }
            }

            check(putCount.get() == 0, "WebDAV must not issue PUT when local source is invalid");
            check(Arrays.equals(original, files.get("/important.txt")),
                    "Existing remote WebDAV file remains untouched after aborted upload");
        } finally {
            unreadable.setReadable(true, false);
            unreadable.delete();
            dir.delete();
        }
    }

    @Test
    public void sharedCopyWritesBulkChunksAndHandlesZeroReads() throws Exception {
        byte[] payload = patternBytes(200 * 1024 + 31);
        InputStream stuttering = new InputStream() {
            private final ByteArrayInputStream delegate = new ByteArrayInputStream(payload);
            private boolean emitZero = true;

            @Override public int read() {
                return delegate.read();
            }

            @Override public int read(byte[] b, int off, int len) {
                if (delegate.available() == 0) return -1;
                if (emitZero) {
                    emitZero = false;
                    return 0;
                }
                emitZero = true;
                return delegate.read(b, off, len);
            }
        };

        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        AtomicInteger singleByteWrites = new AtomicInteger();
        List<Integer> chunkSizes = new ArrayList<>();
        OutputStream spy = new OutputStream() {
            @Override public void write(int b) {
                singleByteWrites.incrementAndGet();
                collected.write(b);
            }

            @Override public void write(byte[] b, int off, int len) {
                chunkSizes.add(len);
                collected.write(b, off, len);
            }
        };

        RemoteClients.copy(stuttering, spy);

        check(singleByteWrites.get() == 0,
                "RemoteClients.copy must never degrade to single-byte write(int)");
        check(chunkSizes.size() == 4,
                "200 KiB + 31 B should transfer in 4 chunks of up to 64 KiB, got: " + chunkSizes);
        check(chunkSizes.get(0) == RemoteClients.COPY_BUFFER_SIZE
                        && chunkSizes.get(1) == RemoteClients.COPY_BUFFER_SIZE
                        && chunkSizes.get(2) == RemoteClients.COPY_BUFFER_SIZE
                        && chunkSizes.get(3) == (200 * 1024 + 31) - (3 * RemoteClients.COPY_BUFFER_SIZE),
                "Chunk sizes must match 64 KiB bulk writes: " + chunkSizes);
        check(Arrays.equals(payload, collected.toByteArray()),
                "Copied payload matches input despite interleaved 0-byte reads");
    }

    private static final class LoopbackWebDavServer implements Closeable {
        private final ServerSocket server;
        private final Thread thread;
        private volatile boolean stopped;

        LoopbackWebDavServer(Map<String, byte[]> files, AtomicInteger putCount,
                             AtomicReference<String> contentLength, AtomicBoolean sawPartTempFile,
                             File tmpDir) throws IOException {
            this.server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            this.thread = new Thread(() -> {
                while (!stopped) {
                    try (Socket socket = server.accept()) {
                        handle(socket, files, putCount, contentLength, sawPartTempFile, tmpDir);
                    } catch (IOException ignored) {
                        if (stopped) break;
                    }
                }
            }, "loopback-webdav-test");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override public void close() throws IOException {
            stopped = true;
            server.close();
        }

        private static void handle(Socket socket, Map<String, byte[]> files, AtomicInteger putCount,
                                   AtomicReference<String> contentLength,
                                   AtomicBoolean sawPartTempFile, File tmpDir) throws IOException {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String requestLine = readHttpLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String method = parts[0];
            String path = parts.length > 1 ? parts[1] : "/";
            Map<String, String> headers = new HashMap<>();
            String headerLine;
            while ((headerLine = readHttpLine(in)) != null && !headerLine.isEmpty()) {
                int colon = headerLine.indexOf(':');
                if (colon > 0) {
                    headers.put(headerLine.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            headerLine.substring(colon + 1).trim());
                }
            }
            int length = 0;
            String cl = headers.get("content-length");
            if (cl != null) length = Integer.parseInt(cl);
            byte[] body = readExact(in, length);

            if ("PUT".equals(method)) {
                putCount.incrementAndGet();
                contentLength.set(cl);
                if (hasUploadPartTempFiles(tmpDir)) sawPartTempFile.set(true);
                files.put(path, body);
                String response = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }
            if ("PROPFIND".equals(method)) {
                StringBuilder xml = new StringBuilder();
                xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                        .append("<d:multistatus xmlns:d=\"DAV:\">")
                        .append("<d:response><d:href>/</d:href><d:propstat><d:prop>")
                        .append("<d:resourcetype><d:collection/></d:resourcetype>")
                        .append("</d:prop></d:propstat></d:response>");
                for (Map.Entry<String, byte[]> entry : files.entrySet()) {
                    xml.append("<d:response><d:href>").append(entry.getKey()).append("</d:href>")
                            .append("<d:propstat><d:prop>")
                            .append("<d:getcontentlength>").append(entry.getValue().length).append("</d:getcontentlength>")
                            .append("<d:resourcetype/>")
                            .append("</d:prop></d:propstat></d:response>");
                }
                xml.append("</d:multistatus>");
                byte[] xmlBytes = xml.toString().getBytes(StandardCharsets.UTF_8);
                String header = "HTTP/1.1 207 Multi-Status\r\n"
                        + "Content-Type: application/xml; charset=utf-8\r\n"
                        + "Content-Length: " + xmlBytes.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(header.getBytes(StandardCharsets.US_ASCII));
                out.write(xmlBytes);
                out.flush();
                return;
            }
            String response = "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        private static String readHttpLine(InputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int prev = -1;
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    byte[] bytes = line.toByteArray();
                    int len = bytes.length;
                    if (len > 0 && bytes[len - 1] == '\r') len--;
                    return new String(bytes, 0, len, StandardCharsets.US_ASCII);
                }
                line.write(b);
                prev = b;
            }
            if (prev == -1 && line.size() == 0) return null;
            return new String(line.toByteArray(), StandardCharsets.US_ASCII);
        }

        private static byte[] readExact(InputStream in, int length) throws IOException {
            byte[] out = new byte[length];
            int offset = 0;
            while (offset < length) {
                int n = in.read(out, offset, length - offset);
                if (n == -1) throw new IOException("Unexpected EOF");
                offset += n;
            }
            return out;
        }
    }

    private static Thread startLoopbackFtpServer(ServerSocket controlServer, List<String> events,
                                                 Map<String, byte[]> stored,
                                                 AtomicReference<Throwable> serverError) {
        Thread thread = new Thread(() -> {
            try (Socket control = controlServer.accept();
                 BufferedReader in = new BufferedReader(new InputStreamReader(
                         control.getInputStream(), StandardCharsets.UTF_8));
                 OutputStream out = control.getOutputStream()) {
                writeLine(out, "220 Loopback FTP ready");
                ServerSocket passive = null;
                try {
                    String line;
                    while ((line = in.readLine()) != null) {
                        events.add(line);
                        if (line.startsWith("USER ")) {
                            writeLine(out, "331 Password required");
                        } else if (line.startsWith("PASS ")) {
                            writeLine(out, "230 Logged in");
                        } else if ("TYPE I".equals(line)) {
                            writeLine(out, "200 Binary mode");
                        } else if ("NOOP".equals(line)) {
                            writeLine(out, "200 OK");
                        } else if ("EPSV".equals(line)) {
                            if (passive != null) passive.close();
                            passive = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                            writeLine(out, "229 Entering Extended Passive Mode (|||"
                                    + passive.getLocalPort() + "|)");
                        } else if (line.startsWith("STOR ")) {
                            String path = line.substring(5).trim();
                            if (passive == null) {
                                writeLine(out, "425 Use EPSV first");
                                continue;
                            }
                            writeLine(out, "150 Opening data connection");
                            try (Socket data = passive.accept()) {
                                byte[] bytes = readAll(data.getInputStream());
                                stored.put(path, bytes);
                            } finally {
                                passive.close();
                                passive = null;
                            }
                            events.add("DATA_EOF");
                            writeLine(out, "226 Transfer complete");
                            events.add("SENT_226");
                        } else if (line.startsWith("MLSD")) {
                            if (passive == null) {
                                writeLine(out, "425 Use EPSV first");
                                continue;
                            }
                            writeLine(out, "150 Opening directory listing");
                            try (Socket data = passive.accept();
                                 OutputStream dataOut = data.getOutputStream()) {
                                for (Map.Entry<String, byte[]> entry : stored.entrySet()) {
                                    String name = entry.getKey().startsWith("/")
                                            ? entry.getKey().substring(1) : entry.getKey();
                                    String row = "type=file;size=" + entry.getValue().length
                                            + ";modify=20261230120000; " + name + "\r\n";
                                    dataOut.write(row.getBytes(StandardCharsets.UTF_8));
                                }
                                dataOut.flush();
                            } finally {
                                passive.close();
                                passive = null;
                            }
                            writeLine(out, "226 Directory send OK");
                        } else if ("QUIT".equals(line)) {
                            writeLine(out, "221 Goodbye");
                            break;
                        } else {
                            writeLine(out, "502 Command not implemented");
                        }
                    }
                } finally {
                    if (passive != null) passive.close();
                }
            } catch (Throwable t) {
                serverError.set(t);
            }
        }, "loopback-ftp-test");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void writeLine(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n == 0) continue;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] patternBytes(int length) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (byte) ((i * 31 + 17) & 0xFF);
        }
        return data;
    }

    private static File writeTempFile(String prefix, byte[] data) throws IOException {
        File file = File.createTempFile("pocketkit-test-" + prefix, ".bin");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
        return file;
    }

    private static boolean hasUploadPartTempFiles(File dir) {
        File[] matches = dir.listFiles((d, name) -> name.startsWith("pocketkit-upload") && name.endsWith(".part"));
        return matches != null && matches.length > 0;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void expectIOException(ThrowingRunnable action, String message) throws Exception {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
