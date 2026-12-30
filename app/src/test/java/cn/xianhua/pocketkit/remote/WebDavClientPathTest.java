package cn.xianhua.pocketkit.remote;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.Test;

/**
 * Pure Java 17 host-side self-test for {@link WebDavClient} path decoding, {@code rootPath}
 * boundary stripping, segment splitting, and normalization.
 */
public final class WebDavClientPathTest {

    private static int checks;

    @Test
    public void verifyWebDavClientPaths() throws Exception {
        main(new String[0]);
    }

    public static void main(String[] args) throws Exception {
        checks = 0;
        testPathOfUrl();
        testPathOfSingleDecodeAndBoundedStripping();
        testNameOfRawSegmentSplitting();
        testNormalizeDoesNotDecodeAndUnifiesRoot();
        testEndToEndSpecialPathsOverLoopback();
        System.out.println("WebDavClientPathTest: " + checks + " checks passed");
    }

    private static void testPathOfUrl() {
        checkEq("", WebDavClient.pathOfUrl("https://example.com"), "root URL without slash");
        checkEq("/", WebDavClient.pathOfUrl("https://example.com/"), "root URL with slash");
        checkEq("/", WebDavClient.pathOfUrl("https://example.com///"), "root URL with multiple slashes");
        checkEq("/dav", WebDavClient.pathOfUrl("https://example.com/dav/"), "simple base path trims trailing slash");
        checkEq("/My Files", WebDavClient.pathOfUrl("https://example.com/My%20Files/"), "percent-encoded space base path");
        checkEq("/My Files", WebDavClient.pathOfUrl("https://example.com/My Files/"), "unencoded space base path");
        checkEq("/资料/共享", WebDavClient.pathOfUrl("https://example.com/%E8%B5%84%E6%96%99/%E5%85%B1%E4%BA%AB/"),
                "percent-encoded non-ASCII base path");
        checkEq("/资料/共享", WebDavClient.pathOfUrl("https://example.com/资料/共享/"),
                "literal non-ASCII base path");
        checkEq("/dav/a+b/100%", WebDavClient.pathOfUrl("https://example.com/dav/a+b/100%25/"),
                "literal plus and percent in base path");
        checkEq("/dav/100%ok", WebDavClient.pathOfUrl("https://example.com/dav/100%ok/"),
                "malformed percent falls back safely");
        checkEq("", WebDavClient.pathOfUrl("not-a-valid-url"), "invalid URL returns empty");
    }

    private static void testPathOfSingleDecodeAndBoundedStripping() throws Exception {
        try (WebDavClient dav = clientWithUrl("https://example.com/dav/")) {
            checkEq("/", dav.pathOf("/dav"), "exact rootPath becomes root");
            checkEq("/", dav.pathOf("/dav/"), "rootPath with trailing slash becomes root");
            checkEq("/file.txt", dav.pathOf("/dav/file.txt"), "child under rootPath stripped");
            checkEq("/100%20.txt", dav.pathOf("/dav/100%2520.txt"), "percent sequence decoded once");
            checkEq("/100%20.txt", dav.pathOf("https://example.com/dav/100%2520.txt"),
                    "absolute href percent sequence decoded once");
            checkEq("/a+b.txt", dav.pathOf("/dav/a+b.txt"), "literal plus preserved");
            checkEq("/bad%ZZ.txt", dav.pathOf("/dav/bad%ZZ.txt"), "malformed percent falls back to raw");
            checkEq("/my file.txt", dav.pathOf("/dav/my file.txt"), "unencoded space in relative href");
            checkEq("/my file.txt", dav.pathOf("https://example.com/dav/my file.txt"),
                    "unencoded space in absolute href");
            checkEq("/dav2/file.txt", dav.pathOf("/dav2/file.txt"),
                    "sibling prefix folder must not be stripped");
            checkEq("/dav2", dav.pathOf("/dav2"), "sibling folder matching prefix must not be stripped");
            checkEq("https://example.com/dav/100%2520.txt", dav.urlFor(dav.pathOf("/dav/100%2520.txt")),
                    "urlFor round-trips single-decoded percent filename");
        }

        try (WebDavClient spaced = clientWithUrl("https://example.com/My%20Files/")) {
            checkEq("/", spaced.pathOf("/My%20Files/"), "encoded space rootPath stripped to root");
            checkEq("/hello world.txt", spaced.pathOf("/My%20Files/hello%20world.txt"),
                    "encoded space rootPath stripped from child");
            checkEq("/My Files 2/other.txt", spaced.pathOf("/My%20Files%202/other.txt"),
                    "sibling space-prefixed folder not stripped");
        }

        try (WebDavClient cjk = clientWithUrl("https://example.com/%E8%B5%84%E6%96%99/")) {
            checkEq("/", cjk.pathOf("/%E8%B5%84%E6%96%99/"), "non-ASCII rootPath stripped to root");
            checkEq("/文档 100%.pdf", cjk.pathOf("/%E8%B5%84%E6%96%99/%E6%96%87%E6%A1%A3%20100%25.pdf"),
                    "non-ASCII rootPath stripped and filename decoded once");
            checkEq("/资料库/a.txt", cjk.pathOf("/%E8%B5%84%E6%96%99%E5%BA%93/a.txt"),
                    "non-ASCII sibling prefix not stripped");
        }

        try (WebDavClient root = clientWithUrl("https://example.com/")) {
            checkEq("/", root.pathOf("/"), "root URL preserves root");
            checkEq("/", root.pathOf("https://example.com"), "root absolute URL without slash becomes /");
            checkEq("/100%20.txt", root.pathOf("/100%2520.txt"), "root URL decodes once");
        }
    }

    private static void testNameOfRawSegmentSplitting() {
        checkEq("", WebDavClient.nameOf("/"), "root slash has empty name");
        checkEq("", WebDavClient.nameOf("https://example.com/"), "root URL with slash has empty name");
        checkEq("", WebDavClient.nameOf("https://example.com"), "root URL without slash has empty name");
        checkEq("a/b.txt", WebDavClient.nameOf("/dav/a%2Fb.txt"), "encoded slash %2F stays inside name");
        checkEq("sub/dir", WebDavClient.nameOf("/dav/sub%2Fdir/"), "encoded slash %2F in directory name");
        checkEq("100%20.txt", WebDavClient.nameOf("/dav/100%2520.txt"), "nameOf decodes once");
        checkEq("100%20.txt", WebDavClient.nameOf("https://example.com/dav/100%2520.txt"),
                "nameOf absolute URI decodes once");
        checkEq("a+b.txt", WebDavClient.nameOf("/dav/a+b.txt"), "nameOf preserves literal plus");
        checkEq("bad%ZZ.txt", WebDavClient.nameOf("/dav/bad%ZZ.txt"), "nameOf falls back on malformed percent");
        checkEq("my file.txt", WebDavClient.nameOf("/dav/my file.txt"), "nameOf handles unencoded spaces");
        checkEq("文档.pdf", WebDavClient.nameOf("https://example.com/%E8%B5%84%E6%96%99/%E6%96%87%E6%A1%A3.pdf"),
                "nameOf decodes non-ASCII UTF-8");
    }

    private static void testNormalizeDoesNotDecodeAndUnifiesRoot() {
        checkEq("/", WebDavClient.normalize(null), "normalize(null) is /");
        checkEq("/", WebDavClient.normalize(""), "normalize empty is /");
        checkEq("/", WebDavClient.normalize("/"), "normalize / is /");
        checkEq("/", WebDavClient.normalize("///"), "normalize /// is /");
        checkEq("/sub", WebDavClient.normalize("/sub/"), "normalize trims trailing slash");
        checkEq("/sub", WebDavClient.normalize("sub/"), "normalize adds leading slash");
        checkEq("/100%20", WebDavClient.normalize("/100%20/"), "normalize must not decode percent sequences");
        checkEq("/a+b", WebDavClient.normalize("/a+b/"), "normalize preserves literal plus");
        check(!WebDavClient.normalize("/100%20").equals(WebDavClient.normalize("/100 ")),
                "normalize distinguishes literal %20 from space");
    }

    private static void testEndToEndSpecialPathsOverLoopback() throws Exception {
        String baseRaw = "/My%20Files/%E8%B5%84%E6%96%99";
        String fileRaw = baseRaw + "/100%2520%2Ba.txt";
        String payload = "exact-webdav-content";

        Map<String, byte[]> files = new HashMap<>();
        files.put(fileRaw, payload.getBytes(StandardCharsets.UTF_8));

        try (LoopbackServer server = new LoopbackServer(baseRaw, files)) {
            RemoteSession session = new RemoteSession();
            session.protocol = RemoteSession.Protocol.WEBDAV;
            session.host = "http://" + InetAddress.getLoopbackAddress().getHostAddress()
                    + ":" + server.port() + baseRaw + "/";
            session.secure = false;

            try (WebDavClient client = new WebDavClient(session, "")) {
                List<RemoteClient.Entry> entries = client.list("");
                check(entries.size() == 1, "self-entry skipped even when list(\"\") is called, got " + entries.size());
                RemoteClient.Entry entry = entries.get(0);
                checkEq("100%20+a.txt", entry.name, "listed entry name decoded once");
                checkEq("/100%20+a.txt", entry.path, "listed entry path stripped base and decoded once");

                try (InputStream in = client.open(entry.path)) {
                    String body = new String(readAll(in), StandardCharsets.UTF_8);
                    checkEq(payload, body, "follow-up GET hits exact server path without 404");
                }
            }
        }
    }

    private static WebDavClient clientWithUrl(String url) throws IOException {
        RemoteSession session = new RemoteSession();
        session.protocol = RemoteSession.Protocol.WEBDAV;
        session.host = url;
        session.secure = url.startsWith("https://");
        return new WebDavClient(session, "");
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void checkEq(String expected, String actual, String label) {
        checks++;
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
    }

    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError(label);
    }

    private static final class LoopbackServer implements Closeable {
        private final ServerSocket server;
        private volatile boolean stopped;

        LoopbackServer(String baseRaw, Map<String, byte[]> files) throws IOException {
            this.server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            Thread thread = new Thread(() -> {
                while (!stopped) {
                    try (Socket socket = server.accept()) {
                        handle(socket, baseRaw, files);
                    } catch (IOException ignored) {
                        if (stopped) break;
                    }
                }
            }, "webdav-path-test-server");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override public void close() throws IOException {
            stopped = true;
            server.close();
        }

        private static void handle(Socket socket, String baseRaw, Map<String, byte[]> files) throws IOException {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String method = parts[0];
            String target = parts.length > 1 ? parts[1] : "/";
            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0 && "content-length".equals(line.substring(0, colon).trim().toLowerCase(Locale.ROOT))) {
                    contentLength = Integer.parseInt(line.substring(colon + 1).trim());
                }
            }
            for (int i = 0; i < contentLength; i++) {
                if (in.read() == -1) break;
            }

            if ("PROPFIND".equals(method) && (target.equals(baseRaw) || target.equals(baseRaw + "/"))) {
                StringBuilder xml = new StringBuilder();
                xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                        .append("<d:multistatus xmlns:d=\"DAV:\">")
                        .append("<d:response><d:href>").append(baseRaw).append("/</d:href>")
                        .append("<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>")
                        .append("</d:prop></d:propstat></d:response>");
                for (Map.Entry<String, byte[]> e : files.entrySet()) {
                    xml.append("<d:response><d:href>").append(e.getKey()).append("</d:href>")
                            .append("<d:propstat><d:prop>")
                            .append("<d:getcontentlength>").append(e.getValue().length).append("</d:getcontentlength>")
                            .append("<d:resourcetype/>")
                            .append("</d:prop></d:propstat></d:response>");
                }
                xml.append("</d:multistatus>");
                byte[] body = xml.toString().getBytes(StandardCharsets.UTF_8);
                writeResponse(out, "207 Multi-Status", "application/xml; charset=utf-8", body);
                return;
            }
            if ("GET".equals(method) && files.containsKey(target)) {
                writeResponse(out, "200 OK", "application/octet-stream", files.get(target));
                return;
            }
            writeResponse(out, "404 Not Found", "text/plain; charset=utf-8", new byte[0]);
        }

        private static void writeResponse(OutputStream out, String status, String contentType, byte[] body)
                throws IOException {
            String header = "HTTP/1.1 " + status + "\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(header.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    byte[] bytes = out.toByteArray();
                    int len = bytes.length;
                    if (len > 0 && bytes[len - 1] == '\r') len--;
                    return new String(bytes, 0, len, StandardCharsets.US_ASCII);
                }
                out.write(b);
            }
            return out.size() == 0 ? null : new String(out.toByteArray(), StandardCharsets.US_ASCII);
        }
    }
}
