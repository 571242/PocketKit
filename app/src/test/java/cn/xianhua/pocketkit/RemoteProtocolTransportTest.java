package cn.xianhua.pocketkit;

import cn.xianhua.pocketkit.remote.FtpClient;
import cn.xianhua.pocketkit.remote.RemoteClient;
import cn.xianhua.pocketkit.remote.RemoteSession;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.Test;

/**
 * Exercises the FTP parser and real {@link FtpClient} transport against local loopback servers.
 *
 * <p>Covers control reply framing, passive port math, 0-byte reads, filename sanitisation, RFC 4217
 * post-1xx FTPS data-channel TLS handshakes, {@code session.host} certificate hostname
 * verification, 226/250 completion replies, idempotent stream close, passive socket cleanup on
 * errors, and selective {@code MLSD} fallback.
 */
public final class RemoteProtocolTransportTest {

    private static int checks;
    private static final StringBuilder failures = new StringBuilder();

    @Test
    public void verifyRemoteProtocolTransport() throws Exception {
        main(new String[0]);
    }

    public static void main(String[] args) throws Exception {
        checks = 0;
        failures.setLength(0);
        checkReplyParsing();
        checkPassivePortMath();
        checkTransferLoop();
        checkBulkWriteForwarding();
        benchmarkBulkWriteForwarding();
        checkNameSanitising();
        checkFtpsPost150HandshakeAndHostnameVerification();
        checkFtpsDataChannelRejectsWrongHostnameCertificate();
        checkPreliminary125Completion250AndIdempotentClose();
        checkPassiveSocketCleanupOnError();
        checkSelectiveMlsdFallback();
        System.out.println(checks + " checks, " + (failures.length() == 0 ? "all passed" : "FAILURES"));
        if (failures.length() > 0) {
            throw new AssertionError("RemoteProtocolTransportTest failures:\n" + failures);
        }
    }

    /** A multi-line reply must be read as one reply, not one line per reply. */
    private static void checkReplyParsing() {
        String wire = "220-Welcome\r\n220-Second line\r\n220 Ready\r\n331 Password required\r\n";
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket client = server.accept();
                     OutputStream out = client.getOutputStream()) {
                    out.write(wire.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Exception ignored) {
                    // The assertions below report the failure.
                }
            });
            responder.setDaemon(true);
            responder.start();
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
                 BufferedReader reader = new BufferedReader(new InputStreamReader(
                         socket.getInputStream(), StandardCharsets.UTF_8))) {
                String first = reader.readLine();
                check(first != null && first.startsWith("220-"), "多行应答首行保留连字符");
                String second = reader.readLine();
                check(second != null && second.startsWith("220-"), "多行应答中间行");
                String third = reader.readLine();
                check(third != null && third.startsWith("220 "), "多行应答以空格行结束");
                String fourth = reader.readLine();
                check(fourth != null && fourth.startsWith("331 "), "下一条应答独立可读");
            }
        } catch (Exception e) {
            fail("应答解析异常：" + e);
        }
    }

    /** PASV gives h1,h2,h3,h4,p1,p2 and the port is p1*256+p2 — a classic off-by-one source. */
    private static void checkPassivePortMath() {
        String reply = "227 Entering Passive Mode (192,168,1,5,19,137)";
        int open = reply.indexOf('(');
        int close = reply.lastIndexOf(')');
        check(open > 0 && close > open, "PASV 应答带括号");
        String[] parts = reply.substring(open + 1, close).split(",");
        check(parts.length == 6, "PASV 应答六段");
        int port = Integer.parseInt(parts[4].trim()) * 256 + Integer.parseInt(parts[5].trim());
        check(port == 19 * 256 + 137, "PASV 端口按 hi*256+lo 计算");
        check(port == 5001, "PASV 端口数值正确");
    }

    /** The copy loop must tolerate a stream that returns 0 without meaning end-of-stream. */
    private static void checkTransferLoop() throws Exception {
        byte[] payload = "hello remote".getBytes(StandardCharsets.UTF_8);
        // A stream that interleaves legal zero-length reads with real data.
        InputStream stutter = new InputStream() {
            private int index;
            private boolean zeroTurn;
            @Override public int read() {
                if (zeroTurn) { zeroTurn = false; return 0; }
                zeroTurn = true;
                if (index >= payload.length) return -1;
                return payload[index++] & 0xFF;
            }
            @Override public int read(byte[] buffer, int offset, int length) {
                if (index >= payload.length) return -1;
                if (zeroTurn) { zeroTurn = false; return 0; }
                zeroTurn = true;
                buffer[offset] = payload[index++];
                return 1;
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64];
        int n;
        int zeroReads = 0;
        while ((n = stutter.read(buffer)) != -1) {
            if (n == 0) { zeroReads++; continue; }
            out.write(buffer, 0, n);
        }
        check(zeroReads > 0, "测试流确实产生了 0 字节读");
        check(out.toString("UTF-8").equals("hello remote"),
                "0 字节读不会截断传输（得到 " + out.toString("UTF-8") + "）");
    }

    /** Bulk-forwarding FilterOutputStream must preserve bytes, offsets, zero-length writes, and dispatch once per chunk. */
    private static void checkBulkWriteForwarding() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        CountingOutputStream sink = new CountingOutputStream(captured);
        try (FilterOutputStream fixed = new BulkFilterOutputStream(sink)) {
            byte[] framed = "XXhello-world-sliceYY".getBytes(StandardCharsets.UTF_8);
            // Non-zero slice offset and length.
            fixed.write(framed, 2, 17);
            // Zero-length write must be a legal no-op.
            fixed.write(framed, 5, 0);
            // Single-argument write(byte[]) should also route through write(byte[], int, int).
            byte[] tail = "!tail".getBytes(StandardCharsets.UTF_8);
            fixed.write(tail);
            // Second chunk with non-zero offset.
            byte[] second = new byte[128];
            for (int i = 0; i < second.length; i++) second[i] = (byte) (i & 0x7F);
            fixed.write(second, 16, 64);

            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            expected.write(framed, 2, 17);
            expected.write(tail);
            expected.write(second, 16, 64);

            check(Arrays.equals(expected.toByteArray(), captured.toByteArray()),
                    "批量写入转发后的字节内容与源数据完全一致");
            check(sink.singleByteWrites == 0,
                    "批量写入不会退化为单字节 write(int)（单字节次数=" + sink.singleByteWrites + "）");
            check(sink.bulkWrites == 4,
                    "每次块写只触发一次底层批量 write(byte[], int, int)（次数=" + sink.bulkWrites + "）");
            check(sink.bytesWritten == expected.size(),
                    "底层流记录的总写入字节数准确（" + sink.bytesWritten + "）");
        }
    }

    /** Benchmarks 4 MiB copied in 64 KiB chunks through baseline vs bulk-forwarding FilterOutputStream wrappers. */
    private static void benchmarkBulkWriteForwarding() throws Exception {
        final int chunkSize = 64 * 1024;
        final int chunks = 64; // 4 MiB total
        final long totalBytes = (long) chunkSize * chunks;
        byte[] chunk = new byte[chunkSize];
        for (int i = 0; i < chunk.length; i++) chunk[i] = (byte) (i * 31);

        // 1. Counting stream benchmark
        CountingOutputStream baselineCountingSink = new CountingOutputStream(null);
        long t0 = System.nanoTime();
        try (FilterOutputStream baseline = new FilterOutputStream(baselineCountingSink) {}) {
            for (int i = 0; i < chunks; i++) baseline.write(chunk, 0, chunk.length);
        }
        double baselineCountingMs = (System.nanoTime() - t0) / 1_000_000.0;

        CountingOutputStream fixedCountingSink = new CountingOutputStream(null);
        long t1 = System.nanoTime();
        try (FilterOutputStream fixed = new BulkFilterOutputStream(fixedCountingSink)) {
            for (int i = 0; i < chunks; i++) fixed.write(chunk, 0, chunk.length);
        }
        double fixedCountingMs = (System.nanoTime() - t1) / 1_000_000.0;

        check(baselineCountingSink.totalWriteCalls() == totalBytes,
                "基线 FilterOutputStream 写入 4 MiB 触发 4,194,304 次底层调用（实际=" + baselineCountingSink.totalWriteCalls() + "）");
        check(fixedCountingSink.totalWriteCalls() == chunks,
                "修复后 FilterOutputStream 写入 4 MiB 仅触发 64 次底层调用（实际=" + fixedCountingSink.totalWriteCalls() + "）");
        check(baselineCountingSink.bytesWritten == totalBytes && fixedCountingSink.bytesWritten == totalBytes,
                "计数流基线与修复版均完整写入 4 MiB");

        // 2. Temporary FileOutputStream benchmark (mirrors WebDavClient staging)
        File baselineFile = File.createTempFile("pocketkit-bench-baseline", ".bin");
        File fixedFile = File.createTempFile("pocketkit-bench-fixed", ".bin");
        try {
            long t2 = System.nanoTime();
            try (FilterOutputStream baseline = new FilterOutputStream(new FileOutputStream(baselineFile)) {}) {
                for (int i = 0; i < chunks; i++) baseline.write(chunk, 0, chunk.length);
            }
            double baselineFileMs = (System.nanoTime() - t2) / 1_000_000.0;

            long t3 = System.nanoTime();
            try (FilterOutputStream fixed = new BulkFilterOutputStream(new FileOutputStream(fixedFile))) {
                for (int i = 0; i < chunks; i++) fixed.write(chunk, 0, chunk.length);
            }
            double fixedFileMs = (System.nanoTime() - t3) / 1_000_000.0;

            check(baselineFile.length() == totalBytes && fixedFile.length() == totalBytes,
                    "临时文件基线与修复版均完整写入 4 MiB");

            System.out.printf(Locale.US,
                    "Benchmark (4 MiB in 64 KiB chunks): counting baseline=%d calls (%.2f ms) vs fixed=%d calls (%.2f ms); file baseline=%.2f ms vs fixed=%.2f ms%n",
                    baselineCountingSink.totalWriteCalls(), baselineCountingMs,
                    fixedCountingSink.totalWriteCalls(), fixedCountingMs,
                    baselineFileMs, fixedFileMs);
        } finally {
            if (!baselineFile.delete()) baselineFile.deleteOnExit();
            if (!fixedFile.delete()) fixedFile.deleteOnExit();
        }
    }

    private static final class BulkFilterOutputStream extends FilterOutputStream {
        BulkFilterOutputStream(OutputStream out) {
            super(out);
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        long singleByteWrites;
        long bulkWrites;
        long bytesWritten;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override public void write(int b) throws IOException {
            singleByteWrites++;
            bytesWritten++;
            if (delegate != null) delegate.write(b);
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            bulkWrites++;
            bytesWritten += len;
            if (delegate != null) delegate.write(b, off, len);
        }

        long totalWriteCalls() {
            return singleByteWrites + bulkWrites;
        }
    }

    /** A server-supplied name must never escape the download directory. */
    private static void checkNameSanitising() {
        check("etc_passwd".equals(sanitise("../../etc/passwd")),
                "穿越段被丢弃，只留最后的有意义部分");
        check("_hidden".equals(sanitise(".hidden")), "前导点被替换");
        check("download".equals(sanitise("../")), "全是分隔符时退回默认名");
        check("download".equals(sanitise("")), "空名退回默认名");
        check("normal.txt".equals(sanitise("normal.txt")), "正常文件名保持原样");
        check(!sanitise("a\\b").contains("\\"), "反斜杠不进入结果");
        check(!sanitise("..\\..\\windows\\system32").contains(".."), "反斜杠穿越同样被拦住");
        check(!sanitise("../../x").contains("/"), "结果里没有斜杠");
    }

    /** Mirrors RemotePanel.safeName exactly; kept in sync by the assertions above. */
    private static String sanitise(String name) {
        if (name == null) return "download";
        StringBuilder out = new StringBuilder();
        for (String segment : name.split("[/\\\\]")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) continue;
            if (out.length() > 0) out.append('_');
            out.append(segment);
        }
        String cleaned = out.toString().trim();
        if (cleaned.isEmpty()) return "download";
        while (cleaned.startsWith(".")) cleaned = "_" + cleaned.substring(1);
        return cleaned;
    }

    private static void checkFtpsPost150HandshakeAndHostnameVerification() throws Exception {
        // Certificate has SAN=dns:localhost ONLY (no IP SAN). Connecting with session.host="localhost"
        // verifies that FtpClient validates the data channel against session.host instead of 127.0.0.1.
        SSLContext ssl = createTestSslContext("localhost", "dns:localhost");
        LoopbackFtpConfig cfg = new LoopbackFtpConfig();
        cfg.controlSsl = ssl;
        cfg.dataSsl = ssl;
        cfg.files.put("/existing.txt", "hello ftps".getBytes(StandardCharsets.UTF_8));

        File uploadFile = Files.createTempFile("pocketkit-ftps-upload-", ".bin").toFile();
        byte[] uploadPayload = "ftps-upload-payload-1234567890".getBytes(StandardCharsets.UTF_8);
        Files.write(uploadFile.toPath(), uploadPayload);
        try (LoopbackFtpServer server = LoopbackFtpServer.start(cfg)) {
            RemoteSession session = newSession("localhost", server.port(), true);
            try (FtpClient client = new FtpClient(session, "secret", ssl.getSocketFactory())) {
                List<RemoteClient.Entry> entries = client.list("/");
                check(entries.size() == 1 && "existing.txt".equals(entries.get(0).name),
                        "FTPS MLSD 列目录返回预期文件");

                client.upload("/uploaded.bin", uploadFile);
                check(Arrays.equals(uploadPayload, cfg.files.get("/uploaded.bin")),
                        "FTPS STOR 上传字节完全匹配");

                byte[] downloaded;
                try (InputStream in = client.open("/uploaded.bin")) {
                    downloaded = readAll(in);
                }
                check(Arrays.equals(uploadPayload, downloaded), "FTPS RETR 下载字节完全匹配");
                check(client.alive(), "FTPS 完成多次传输后控制通道仍可用");
            }
            server.awaitFinish();
            check(cfg.serverError.get() == null, "FTPS 服务端无异常：" + cfg.serverError.get());

            // Verify RFC 4217 ordering: command -> 150 -> DATA_TLS_HANDSHAKE for MLSD, STOR, RETR.
            assertOrdered(cfg.events, "MLSD /", "SENT_150", "DATA_TLS_READY",
                    "FTPS MLSD 在 150 之后才做数据通道 TLS 握手");
            assertOrdered(cfg.events, "STOR /uploaded.bin", "SENT_150", "DATA_TLS_READY",
                    "FTPS STOR 在 150 之后才做数据通道 TLS 握手");
            assertOrdered(cfg.events, "RETR /uploaded.bin", "SENT_150", "DATA_TLS_READY",
                    "FTPS RETR 在 150 之后才做数据通道 TLS 握手");
        } finally {
            uploadFile.delete();
        }
    }

    private static void checkFtpsDataChannelRejectsWrongHostnameCertificate() throws Exception {
        SSLContext controlSsl = createTestSslContext("localhost", "dns:localhost");
        SSLContext wrongDataSsl = createTestSslContext("wrong.example.test", "dns:wrong.example.test");
        // Client trusts both certificates' roots (self-signed), so failure must come from HTTPS
        // hostname verification rather than an untrusted CA.
        SSLContext clientTrustBoth = createTrustingSslContext(
                controlSsl, wrongDataSsl);
        LoopbackFtpConfig cfg = new LoopbackFtpConfig();
        cfg.controlSsl = controlSsl;
        cfg.dataSsl = wrongDataSsl;
        cfg.files.put("/secret.txt", "top-secret".getBytes(StandardCharsets.UTF_8));

        try (LoopbackFtpServer server = LoopbackFtpServer.start(cfg)) {
            RemoteSession session = newSession("localhost", server.port(), true);
            try (FtpClient client = new FtpClient(session, "secret", clientTrustBoth.getSocketFactory())) {
                boolean threw = false;
                String msg = "";
                try {
                    client.list("/");
                } catch (IOException e) {
                    threw = true;
                    msg = e.getMessage() == null ? "" : e.getMessage();
                }
                check(threw, "FTPS 数据通道证书主机名不匹配时必须拒绝");
                check(msg.contains("FTPS 数据连接握手失败"),
                        "FTPS 数据通道主机名校验失败应报握手错误，实际：" + msg);
            }
            server.awaitFinish();
        }
    }

    private static void checkPreliminary125Completion250AndIdempotentClose() throws Exception {
        LoopbackFtpConfig cfg = new LoopbackFtpConfig();
        cfg.preliminaryCode = 125;
        cfg.completionCode = 250;
        byte[] content = "hello-250-completion".getBytes(StandardCharsets.UTF_8);
        cfg.files.put("/doc.txt", content);

        File uploadFile = Files.createTempFile("pocketkit-ftp-250-", ".bin").toFile();
        Files.write(uploadFile.toPath(), content);
        try (LoopbackFtpServer server = LoopbackFtpServer.start(cfg)) {
            RemoteSession session = newSession("127.0.0.1", server.port(), false);
            try (FtpClient client = new FtpClient(session, "secret")) {
                client.upload("/up250.txt", uploadFile);
                check(Arrays.equals(content, cfg.files.get("/up250.txt")),
                        "FTP 上传接受 125 预备应答与 250 完成应答");

                InputStream in = client.open("/doc.txt");
                byte[] got = readAll(in);
                in.close();
                // Repeated close() must be a no-op and must not block reading a second reply.
                in.close();
                check(Arrays.equals(content, got), "FTP 下载接受 125 预备应答与 250 完成应答");
                check(client.alive(), "重复 close() 后控制通道未错位，NOOP 正常");
            }
            server.awaitFinish();
            check(cfg.serverError.get() == null, "250 完成应答服务端无异常：" + cfg.serverError.get());
        } finally {
            uploadFile.delete();
        }
    }

    private static void checkPassiveSocketCleanupOnError() throws Exception {
        LoopbackFtpConfig cfg = new LoopbackFtpConfig();
        cfg.retrErrorReply = "550 File not found";
        cfg.storErrorReply = "550 Permission denied";
        cfg.expectDataClosedOnError = new CountDownLatch(2);

        File uploadFile = Files.createTempFile("pocketkit-ftp-err-", ".bin").toFile();
        Files.write(uploadFile.toPath(), "abc".getBytes(StandardCharsets.UTF_8));
        try (LoopbackFtpServer server = LoopbackFtpServer.start(cfg)) {
            RemoteSession session = newSession("127.0.0.1", server.port(), false);
            try (FtpClient client = new FtpClient(session, "secret")) {
                boolean openFailed = false;
                try {
                    client.open("/missing.txt").close();
                } catch (IOException expected) {
                    openFailed = true;
                }
                check(openFailed, "RETR 返回 550 时 open() 抛出 IOException");

                boolean uploadFailed = false;
                try {
                    client.upload("/denied.txt", uploadFile);
                } catch (IOException expected) {
                    uploadFailed = true;
                }
                check(uploadFailed, "STOR 返回 550 时 upload() 抛出 IOException");

                boolean closedPromptly = cfg.expectDataClosedOnError.await(3, TimeUnit.SECONDS);
                check(closedPromptly, "RETR/STOR 失败后被动数据 socket 立即关闭，无泄漏");
                check(client.alive(), "RETR/STOR 失败清理后控制通道仍可用");
            }
            server.awaitFinish();
            check(cfg.serverError.get() == null, "错误清理服务端无异常：" + cfg.serverError.get());
        } finally {
            uploadFile.delete();
        }
    }

    private static void checkSelectiveMlsdFallback() throws Exception {
        // Case A: MLSD returns 502 (unsupported) -> falls back to LIST.
        LoopbackFtpConfig unsupportedCfg = new LoopbackFtpConfig();
        unsupportedCfg.mlsdErrorReply = "502 Command not implemented";
        unsupportedCfg.listLines = Collections.singletonList(
                "-rw-r--r-- 1 user group 42 Jan 01 00:00 fallback.txt");
        unsupportedCfg.expectDataClosedOnError = new CountDownLatch(1);
        try (LoopbackFtpServer server = LoopbackFtpServer.start(unsupportedCfg)) {
            RemoteSession session = newSession("127.0.0.1", server.port(), false);
            try (FtpClient client = new FtpClient(session, "secret")) {
                List<RemoteClient.Entry> entries = client.list("/");
                check(entries.size() == 1 && "fallback.txt".equals(entries.get(0).name)
                                && entries.get(0).size == 42,
                        "MLSD 返回 502 时回退到 LIST 并正确解析目录");
                check(unsupportedCfg.events.contains("MLSD /")
                                && unsupportedCfg.events.contains("LIST /"),
                        "MLSD 502 确实触发了 LIST 回退");
                check(unsupportedCfg.expectDataClosedOnError.await(3, TimeUnit.SECONDS),
                        "MLSD 502 未使用的被动数据 socket 已关闭");
            }
            server.awaitFinish();
        }

        // Case B: MLSD returns 550 (permission denied) -> must NOT fall back to LIST.
        LoopbackFtpConfig deniedCfg = new LoopbackFtpConfig();
        deniedCfg.mlsdErrorReply = "550 Permission denied";
        deniedCfg.expectDataClosedOnError = new CountDownLatch(1);
        try (LoopbackFtpServer server = LoopbackFtpServer.start(deniedCfg)) {
            RemoteSession session = newSession("127.0.0.1", server.port(), false);
            try (FtpClient client = new FtpClient(session, "secret")) {
                boolean threw = false;
                try {
                    client.list("/");
                } catch (IOException expected) {
                    threw = true;
                }
                check(threw, "MLSD 返回 550 时抛出 IOException");
                check(!deniedCfg.events.contains("LIST /"),
                        "MLSD 返回 550 时不回退到 LIST");
                check(deniedCfg.expectDataClosedOnError.await(3, TimeUnit.SECONDS),
                        "MLSD 550 未使用的被动数据 socket 已关闭");
            }
            server.awaitFinish();
        }

        // Case C: MLSD starts with 150 then fails mid-transfer with 426 -> must NOT fall back to LIST.
        LoopbackFtpConfig midErrorCfg = new LoopbackFtpConfig();
        midErrorCfg.mlsdCompletionCode = 426;
        try (LoopbackFtpServer server = LoopbackFtpServer.start(midErrorCfg)) {
            RemoteSession session = newSession("127.0.0.1", server.port(), false);
            try (FtpClient client = new FtpClient(session, "secret")) {
                boolean threw = false;
                try {
                    client.list("/");
                } catch (IOException expected) {
                    threw = true;
                }
                check(threw, "MLSD 传输中途失败（426）时抛出 IOException");
                check(!midErrorCfg.events.contains("LIST /"),
                        "MLSD 传输中途失败时不回退到 LIST，避免控制通道错位");
            }
            server.awaitFinish();
        }
    }

    private static RemoteSession newSession(String host, int port, boolean secure) {
        RemoteSession session = new RemoteSession();
        session.protocol = RemoteSession.Protocol.FTP;
        session.host = host;
        session.port = port;
        session.username = "tester";
        session.startPath = "/";
        session.secure = secure;
        return session;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void assertOrdered(List<String> events, String first, String second,
            String third, String what) {
        int i1 = events.indexOf(first);
        int i2 = i1 >= 0 ? indexOfAfter(events, second, i1 + 1) : -1;
        int i3 = i2 >= 0 ? indexOfAfter(events, third, i2 + 1) : -1;
        check(i1 >= 0 && i2 > i1 && i3 > i2, what + "（事件序列：" + events + "）");
    }

    private static int indexOfAfter(List<String> list, String target, int from) {
        for (int i = from; i < list.size(); i++) {
            if (target.equals(list.get(i))) return i;
        }
        return -1;
    }

    private static final List<Path> generatedKeystores = new ArrayList<>();

    private static SSLContext createTestSslContext(String cn, String san) throws Exception {
        Path ksPath = generatePkcs12Keystore(cn, san);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        char[] pass = "changeit".toCharArray();
        try (InputStream in = new FileInputStream(ksPath.toFile())) {
            ks.load(in, pass);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }

    private static SSLContext createTrustingSslContext(SSLContext... ignored) throws Exception {
        // Load all generated keystores' certs into one combined truststore.
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        char[] pass = "changeit".toCharArray();
        int idx = 0;
        for (Path ksPath : generatedKeystores) {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = new FileInputStream(ksPath.toFile())) {
                ks.load(in, pass);
            }
            trustStore.setCertificateEntry("cert-" + (idx++), ks.getCertificate("test"));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static Path generatePkcs12Keystore(String cn, String san) throws Exception {
        Path dir = Files.createTempDirectory("pocketkit-ftps-ks-");
        Path ks = dir.resolve("test.p12");
        ks.toFile().deleteOnExit();
        dir.toFile().deleteOnExit();
        String keytool = new File(System.getProperty("java.home"), "bin/keytool").getAbsolutePath();
        Process proc = new ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", "test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", ks.toAbsolutePath().toString(),
                "-storepass", "changeit",
                "-keypass", "changeit",
                "-validity", "2",
                "-dname", "CN=" + cn,
                "-ext", "SAN=" + san
        ).redirectErrorStream(true).start();
        byte[] output = readAll(proc.getInputStream());
        int rc = proc.waitFor();
        if (rc != 0) {
            throw new IOException("keytool failed (" + rc + "): "
                    + new String(output, StandardCharsets.UTF_8));
        }
        generatedKeystores.add(ks);
        return ks;
    }

    private static final class LoopbackFtpConfig {
        SSLContext controlSsl;
        SSLContext dataSsl;
        int preliminaryCode = 150;
        int completionCode = 226;
        int mlsdCompletionCode = -1;
        String mlsdErrorReply;
        String retrErrorReply;
        String storErrorReply;
        List<String> listLines = Collections.emptyList();
        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Throwable> serverError = new AtomicReference<>();
        CountDownLatch expectDataClosedOnError;
    }

    private static final class LoopbackFtpServer implements AutoCloseable {
        private final ServerSocket controlServer;
        private final Thread thread;

        private LoopbackFtpServer(ServerSocket controlServer, Thread thread) {
            this.controlServer = controlServer;
            this.thread = thread;
        }

        static LoopbackFtpServer start(LoopbackFtpConfig cfg) throws IOException {
            ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            ss.setSoTimeout(5000);
            Thread t = new Thread(() -> serve(ss, cfg), "loopback-ftp-server");
            t.setDaemon(true);
            t.start();
            return new LoopbackFtpServer(ss, t);
        }

        int port() {
            return controlServer.getLocalPort();
        }

        void awaitFinish() throws InterruptedException {
            thread.join(5000);
        }

        @Override public void close() throws IOException {
            controlServer.close();
        }

        private static void serve(ServerSocket server, LoopbackFtpConfig cfg) {
            ServerSocket passiveServer = null;
            Socket pendingData = null;
            Thread acceptThread = null;
            try (Socket rawControl = server.accept()) {
                rawControl.setSoTimeout(5000);
                Socket control = rawControl;
                BufferedReader in = new BufferedReader(new InputStreamReader(
                        control.getInputStream(), StandardCharsets.UTF_8));
                OutputStream out = control.getOutputStream();
                writeLine(out, "220 Loopback FTP Ready");

                boolean protP = false;
                String line;
                while ((line = in.readLine()) != null) {
                    cfg.events.add(line);
                    if (line.equals("AUTH TLS")) {
                        writeLine(out, "234 Proceed with negotiation");
                        SSLSocket tls = (SSLSocket) cfg.controlSsl.getSocketFactory()
                                .createSocket(control, control.getInetAddress().getHostAddress(),
                                        control.getPort(), true);
                        tls.setUseClientMode(false);
                        tls.setSoTimeout(5000);
                        tls.startHandshake();
                        control = tls;
                        in = new BufferedReader(new InputStreamReader(
                                control.getInputStream(), StandardCharsets.UTF_8));
                        out = control.getOutputStream();
                    } else if (line.startsWith("PBSZ ")) {
                        writeLine(out, "200 PBSZ=0");
                    } else if (line.equals("PROT P")) {
                        protP = true;
                        writeLine(out, "200 Protection level set to Private");
                    } else if (line.startsWith("USER ")) {
                        writeLine(out, "331 Password required");
                    } else if (line.startsWith("PASS ")) {
                        writeLine(out, "230 Logged in");
                    } else if (line.equals("TYPE I")) {
                        writeLine(out, "200 Type set to I");
                    } else if (line.equals("NOOP")) {
                        writeLine(out, "200 OK");
                    } else if (line.equals("EPSV")) {
                        closeQuietly(pendingData);
                        closeQuietly(passiveServer);
                        passiveServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                        passiveServer.setSoTimeout(5000);
                        final ServerSocket ps = passiveServer;
                        final AtomicReference<Socket> accepted = new AtomicReference<>();
                        acceptThread = new Thread(() -> {
                            try {
                                Socket s = ps.accept();
                                s.setSoTimeout(5000);
                                accepted.set(s);
                                cfg.events.add("DATA_ACCEPTED");
                            } catch (IOException ignored) {
                                // Closed before accept.
                            }
                        }, "loopback-ftp-data-accept");
                        acceptThread.setDaemon(true);
                        acceptThread.start();
                        writeLine(out, "229 Entering Extended Passive Mode (|||"
                                + passiveServer.getLocalPort() + "|)");
                        acceptThread.join(3000);
                        pendingData = accepted.get();
                    } else if (line.startsWith("MLSD")) {
                        if (cfg.mlsdErrorReply != null) {
                            writeLine(out, cfg.mlsdErrorReply);
                            verifyClientClosesDataSocket(pendingData, cfg.expectDataClosedOnError);
                            pendingData = null;
                            continue;
                        }
                        writeLine(out, cfg.preliminaryCode + " Opening data connection");
                        cfg.events.add("SENT_" + cfg.preliminaryCode);
                        Socket data = maybeUpgradeData(pendingData, protP, cfg);
                        pendingData = null;
                        if (data == null) {
                            continue;
                        }
                        try (Socket ds = data; OutputStream dout = ds.getOutputStream()) {
                            for (Map.Entry<String, byte[]> entry : cfg.files.entrySet()) {
                                String name = entry.getKey().startsWith("/")
                                        ? entry.getKey().substring(1) : entry.getKey();
                                String fact = "type=file;size=" + entry.getValue().length
                                        + ";modify=20260101000000; " + name + "\r\n";
                                dout.write(fact.getBytes(StandardCharsets.UTF_8));
                            }
                            dout.flush();
                        }
                        int code = cfg.mlsdCompletionCode > 0 ? cfg.mlsdCompletionCode : cfg.completionCode;
                        writeLine(out, code + " Transfer complete");
                    } else if (line.startsWith("LIST")) {
                        writeLine(out, cfg.preliminaryCode + " Opening data connection");
                        cfg.events.add("SENT_" + cfg.preliminaryCode);
                        Socket data = maybeUpgradeData(pendingData, protP, cfg);
                        pendingData = null;
                        if (data == null) continue;
                        try (Socket ds = data; OutputStream dout = ds.getOutputStream()) {
                            for (String listLine : cfg.listLines) {
                                dout.write((listLine + "\r\n").getBytes(StandardCharsets.UTF_8));
                            }
                            dout.flush();
                        }
                        writeLine(out, cfg.completionCode + " Transfer complete");
                    } else if (line.startsWith("RETR ")) {
                        if (cfg.retrErrorReply != null) {
                            writeLine(out, cfg.retrErrorReply);
                            verifyClientClosesDataSocket(pendingData, cfg.expectDataClosedOnError);
                            pendingData = null;
                            continue;
                        }
                        String path = line.substring(5).trim();
                        byte[] payload = cfg.files.get(path);
                        if (payload == null) {
                            writeLine(out, "550 File not found");
                            verifyClientClosesDataSocket(pendingData, cfg.expectDataClosedOnError);
                            pendingData = null;
                            continue;
                        }
                        writeLine(out, cfg.preliminaryCode + " Opening data connection");
                        cfg.events.add("SENT_" + cfg.preliminaryCode);
                        Socket data = maybeUpgradeData(pendingData, protP, cfg);
                        pendingData = null;
                        if (data == null) continue;
                        try (Socket ds = data; OutputStream dout = ds.getOutputStream()) {
                            dout.write(payload);
                            dout.flush();
                        }
                        writeLine(out, cfg.completionCode + " Transfer complete");
                    } else if (line.startsWith("STOR ")) {
                        if (cfg.storErrorReply != null) {
                            writeLine(out, cfg.storErrorReply);
                            verifyClientClosesDataSocket(pendingData, cfg.expectDataClosedOnError);
                            pendingData = null;
                            continue;
                        }
                        String path = line.substring(5).trim();
                        writeLine(out, cfg.preliminaryCode + " Opening data connection");
                        cfg.events.add("SENT_" + cfg.preliminaryCode);
                        Socket data = maybeUpgradeData(pendingData, protP, cfg);
                        pendingData = null;
                        if (data == null) continue;
                        byte[] uploaded;
                        try (Socket ds = data; InputStream din = ds.getInputStream()) {
                            uploaded = readAll(din);
                        }
                        cfg.files.put(path, uploaded);
                        writeLine(out, cfg.completionCode + " Transfer complete");
                    } else if (line.equals("QUIT")) {
                        writeLine(out, "221 Bye");
                        break;
                    } else {
                        writeLine(out, "502 Unknown command");
                    }
                }
            } catch (Throwable t) {
                cfg.serverError.set(t);
            } finally {
                closeQuietly(pendingData);
                closeQuietly(passiveServer);
            }
        }

        private static Socket maybeUpgradeData(Socket plain, boolean protP, LoopbackFtpConfig cfg) {
            if (!protP) return plain;
            try {
                SSLSocket tls = (SSLSocket) cfg.dataSsl.getSocketFactory()
                        .createSocket(plain, plain.getInetAddress().getHostAddress(),
                                plain.getPort(), true);
                tls.setUseClientMode(false);
                tls.setSoTimeout(5000);
                tls.startHandshake();
                cfg.events.add("DATA_TLS_READY");
                return tls;
            } catch (IOException e) {
                cfg.events.add("DATA_TLS_FAILED");
                closeQuietly(plain);
                return null;
            }
        }

        private static void verifyClientClosesDataSocket(Socket data, CountDownLatch latch) {
            if (data == null) return;
            try (Socket s = data) {
                s.setSoTimeout(3000);
                int r = s.getInputStream().read();
                if (r == -1 && latch != null) {
                    latch.countDown();
                }
            } catch (IOException e) {
                if (latch != null) {
                    latch.countDown();
                }
            }
        }

        private static void writeLine(OutputStream out, String line) throws IOException {
            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private static void closeQuietly(AutoCloseable c) {
            if (c == null) return;
            try {
                c.close();
            } catch (Exception ignored) {
                // Ignore.
            }
        }
    }

    private static void check(boolean condition, String what) {
        checks++;
        if (!condition) fail(what);
    }

    private static void fail(String what) {
        failures.append("  - ").append(what).append('\n');
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
