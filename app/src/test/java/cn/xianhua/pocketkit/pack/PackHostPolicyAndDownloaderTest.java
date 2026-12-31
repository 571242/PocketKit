package cn.xianhua.pocketkit.pack;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

public class PackHostPolicyAndDownloaderTest {
    private Path tempDir;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("pack-downloader-test-");
    }

    @After
    public void tearDown() throws Exception {
        deleteRecursively(tempDir);
    }

    @Test
    public void productionPolicyAllowsOnlyCanonicalRepoAndObjectsOverHttps() throws Exception {
        PackHostPolicy policy = PackHostPolicy.production();

        assertEquals("https://api.github.com/repos/571242/PocketKit/releases/latest",
                PackHostPolicy.latestReleaseApiUrl());
        assertNotNull(policy.validate("https://api.github.com/repos/571242/PocketKit/releases/latest"));
        assertNotNull(policy.validate("https://github.com/571242/PocketKit/releases/download/v0.27.0/pack.apk"));
        assertNotNull(policy.validate("https://objects.githubusercontent.com/github-production-release-asset-123/pack.apk?sig=abc"));

        // Non-HTTPS rejected
        assertSecurityFailure(PackSecurityException.Reason.INSECURE_SCHEME,
                () -> policy.validate("http://github.com/571242/PocketKit/releases/download/v1/pack.apk"));

        // Off-host URLs rejected
        assertSecurityFailure(PackSecurityException.Reason.HOST_NOT_ALLOWED,
                () -> policy.validate("https://evil.example.com/571242/PocketKit/pack.apk"));
        assertSecurityFailure(PackSecurityException.Reason.HOST_NOT_ALLOWED,
                () -> policy.validate("https://raw.githubusercontent.com/571242/PocketKit/master/pack.apk"));
        assertSecurityFailure(PackSecurityException.Reason.HOST_NOT_ALLOWED,
                () -> policy.validate("https://github.com.evil.com/571242/PocketKit/pack.apk"));

        // Other GitHub repositories (forks) rejected
        assertSecurityFailure(PackSecurityException.Reason.REPO_NOT_ALLOWED,
                () -> policy.validate("https://github.com/attacker/PocketKit/releases/download/v1/pack.apk"));
        assertSecurityFailure(PackSecurityException.Reason.REPO_NOT_ALLOWED,
                () -> policy.validate("https://api.github.com/repos/attacker/PocketKit/releases/latest"));

        // Path traversal, embedded credentials, and non-default ports rejected
        assertSecurityFailure(PackSecurityException.Reason.REPO_NOT_ALLOWED,
                () -> policy.validate("https://github.com/571242/PocketKit/../../attacker/evil/pack.apk"));
        assertSecurityFailure(PackSecurityException.Reason.HOST_NOT_ALLOWED,
                () -> policy.validate("https://user:pass@github.com/571242/PocketKit/releases/download/v1/pack.apk"));
        assertSecurityFailure(PackSecurityException.Reason.HOST_NOT_ALLOWED,
                () -> policy.validate("https://github.com:8443/571242/PocketKit/releases/download/v1/pack.apk"));
    }

    @Test
    public void downloaderFollowsAllowlistedRedirectAndBlocksOffHostRedirect() throws Exception {
        byte[] payload = "verified-pack-bytes-0123456789".getBytes(StandardCharsets.UTF_8);
        String expectedSha = sha256Hex(payload);
        AtomicInteger evilHits = new AtomicInteger(0);

        TinyHttpServer evilServer = new TinyHttpServer((path, out) -> {
            evilHits.incrementAndGet();
            writeBody(out, payload);
        });
        int evilPort = evilServer.port();

        TinyHttpServer allowedServer = new TinyHttpServer(null);
        int allowedPort = allowedServer.port();
        allowedServer.setHandler((path, out) -> {
            if ("/ok-redirect".equals(path)) {
                writeRedirect(out, "http://127.0.0.1:" + allowedPort + "/payload");
            } else if ("/evil-redirect".equals(path)) {
                writeRedirect(out, "http://localhost:" + evilPort + "/payload");
            } else if ("/loop".equals(path)) {
                writeRedirect(out, "http://127.0.0.1:" + allowedPort + "/loop");
            } else if ("/payload".equals(path)) {
                writeBody(out, payload);
            } else {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
            }
        });

        try {
            // Policy allows only 127.0.0.1, NOT localhost
            PackHostPolicy testPolicy = new PackHostPolicy(false, false, Collections.singleton("127.0.0.1"));
            PackDownloader downloader = new PackDownloader(new OkHttpClient(), testPolicy);

            // 1. Allowlisted redirect succeeds with matching size + SHA-256
            Path okFile = tempDir.resolve("ok.tmp");
            PackDownloader.DownloadResult res = downloader.downloadToFile(
                    "http://127.0.0.1:" + allowedPort + "/ok-redirect",
                    okFile,
                    payload.length,
                    expectedSha);
            assertEquals(payload.length, res.bytes);
            assertEquals(expectedSha, res.sha256Hex);

            // 2. Off-host redirect is blocked BEFORE contacting evilServer
            Path blockedFile = tempDir.resolve("blocked.tmp");
            assertSecurityFailure(PackSecurityException.Reason.HOST_NOT_ALLOWED,
                    () -> downloader.downloadToFile(
                            "http://127.0.0.1:" + allowedPort + "/evil-redirect",
                            blockedFile,
                            payload.length,
                            expectedSha));
            assertEquals("Disallowed redirect target must never be contacted", 0, evilHits.get());

            // 3. Redirect loop fails with REDIRECT_LIMIT
            Path loopFile = tempDir.resolve("loop.tmp");
            assertSecurityFailure(PackSecurityException.Reason.REDIRECT_LIMIT,
                    () -> downloader.downloadToFile(
                            "http://127.0.0.1:" + allowedPort + "/loop",
                            loopFile,
                            payload.length,
                            expectedSha));

            // 4. Size mismatch rejected
            Path badSizeFile = tempDir.resolve("badsize.tmp");
            assertSecurityFailure(PackSecurityException.Reason.SIZE_MISMATCH,
                    () -> downloader.downloadToFile(
                            "http://127.0.0.1:" + allowedPort + "/payload",
                            badSizeFile,
                            payload.length + 1,
                            expectedSha));

            // 5. SHA-256 mismatch rejected
            Path badShaFile = tempDir.resolve("badsha.tmp");
            String wrongSha = "0000000000000000000000000000000000000000000000000000000000000000";
            assertSecurityFailure(PackSecurityException.Reason.SHA256_MISMATCH,
                    () -> downloader.downloadToFile(
                            "http://127.0.0.1:" + allowedPort + "/payload",
                            badShaFile,
                            payload.length,
                            wrongSha));
        } finally {
            allowedServer.close();
            evilServer.close();
        }
    }

    @Test
    public void parseSha256SidecarHandlesStandardAndRejectsMalformed() throws Exception {
        String hex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
        assertEquals(hex, PackDownloader.parseSha256Sidecar(hex.toUpperCase() + "  pack.apk\n"));
        assertEquals(hex, PackDownloader.parseSha256Sidecar("  " + hex + "\r\n"));
        assertSecurityFailure(PackSecurityException.Reason.SHA256_MISMATCH,
                () -> PackDownloader.parseSha256Sidecar("not-a-hash"));
    }

    @FunctionalInterface
    private interface HttpHandler {
        void handle(String path, OutputStream out) throws IOException;
    }

    private static final class TinyHttpServer implements AutoCloseable {
        private final ServerSocket socket;
        private volatile HttpHandler handler;
        private volatile boolean running = true;

        TinyHttpServer(HttpHandler handler) throws IOException {
            this.handler = handler;
            this.socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this::serveLoop, "tiny-http-test");
            t.setDaemon(true);
            t.start();
        }

        void setHandler(HttpHandler handler) {
            this.handler = handler;
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serveLoop() {
            while (running) {
                try (Socket client = socket.accept()) {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    String reqLine = br.readLine();
                    if (reqLine == null) continue;
                    String[] parts = reqLine.split(" ");
                    String path = parts.length >= 2 ? parts[1] : "/";
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        // drain headers
                    }
                    OutputStream out = client.getOutputStream();
                    HttpHandler h = this.handler;
                    if (h != null) {
                        h.handle(path, out);
                    }
                    out.flush();
                } catch (IOException ignored) {
                }
            }
        }

        @Override
        public void close() throws IOException {
            running = false;
            socket.close();
        }
    }

    private static void writeRedirect(OutputStream out, String location) throws IOException {
        String resp = "HTTP/1.1 302 Found\r\n"
                + "Location: " + location + "\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
    }

    private static void writeBody(OutputStream out, byte[] body) throws IOException {
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void assertSecurityFailure(PackSecurityException.Reason expected, ThrowingAction action) {
        try {
            action.run();
            fail("Expected PackSecurityException(" + expected + ") but succeeded");
        } catch (PackSecurityException ex) {
            assertEquals("Unexpected reason: " + ex.getMessage(), expected, ex.getReason());
        } catch (Exception ex) {
            fail("Expected PackSecurityException(" + expected + ") but got " + ex);
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return PackDownloader.toHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        Files.walk(root)
                .sorted((a, b) -> b.compareTo(a))
                .forEach(p -> {
                    p.toFile().setWritable(true, false);
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
    }
}
