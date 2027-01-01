package cn.xianhua.pocketkit.remote;

import com.hierynomus.smbj.SmbConfig;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Protocol-level safety tests covering SFTP glob escaping, SMB bounded timeouts & non-overwriting
 * rename, and FTP post-1xx reply draining, control socket poisoning, CRLF rejection, and
 * EPSV/PASV port validation.
 */
public final class RemoteTransportSafetyTest {

    @Test
    public void sftpEscapesGlobMetacharacters() {
        checkEq("", SftpClient.escapeGlob(""), "empty path unchanged");
        checkEq("/normal/path/file.txt", SftpClient.escapeGlob("/normal/path/file.txt"),
                "normal path unchanged");
        checkEq("/dir/\\*.txt", SftpClient.escapeGlob("/dir/*.txt"), "asterisk escaped");
        checkEq("/dir/file\\?.txt", SftpClient.escapeGlob("/dir/file?.txt"), "question mark escaped");
        checkEq("/dir/a\\\\b.txt", SftpClient.escapeGlob("/dir/a\\b.txt"), "backslash escaped");
        checkEq("/a\\*b\\?c\\\\d/\\*\\?\\\\",
                SftpClient.escapeGlob("/a*b?c\\d/*?\\"),
                "combined glob metacharacters escaped in order");
    }

    @Test
    public void smbConfigUsesBoundedRpcAndSocketTimeouts() {
        SmbConfig config = SmbClient.createConfig();
        check(config.getReadTimeout() == SmbClient.RPC_TIMEOUT_MS
                        && config.getReadTimeout() < 60_000L,
                "SMB read timeout must be bounded below 60s, got " + config.getReadTimeout());
        check(config.getWriteTimeout() == SmbClient.RPC_TIMEOUT_MS
                        && config.getWriteTimeout() < 60_000L,
                "SMB write timeout must be bounded below 60s, got " + config.getWriteTimeout());
        check(config.getTransactTimeout() == SmbClient.RPC_TIMEOUT_MS
                        && config.getTransactTimeout() < 60_000L,
                "SMB transact timeout must be bounded below 60s, got " + config.getTransactTimeout());
        check(config.getSoTimeout() == SmbClient.SO_TIMEOUT_MS && config.getSoTimeout() > 0,
                "SMB socket timeout must be positive and bounded, got " + config.getSoTimeout());
    }

    @Test
    public void ftpValidatesEpsvAndPasvPortsStrictly() throws Exception {
        check(FtpClient.parseEpsvPort("229 Entering Extended Passive Mode (|||2121|)") == 2121,
                "valid EPSV port parsed");
        check(FtpClient.parseEpsvPort("229 Extended Passive (!!!65535!)") == 65535,
                "valid EPSV custom delimiter and max port parsed");
        check(FtpClient.parsePasvPort("227 Entering Passive Mode (192,168,1,5,19,137)") == 5001,
                "valid PASV port parsed");

        // Invalid EPSV ports: 0, >65535, int overflow, non-numeric, malformed delimiters.
        expectIOException(() -> FtpClient.parseEpsvPort("229 (|||0|)"), "EPSV port 0 rejected");
        expectIOException(() -> FtpClient.parseEpsvPort("229 (|||65536|)"), "EPSV port 65536 rejected");
        expectIOException(() -> FtpClient.parseEpsvPort("229 (|||999999999999|)"),
                "EPSV int overflow rejected");
        expectIOException(() -> FtpClient.parseEpsvPort("229 (|||abc|)"), "EPSV non-numeric rejected");
        expectIOException(() -> FtpClient.parseEpsvPort("229 (|1|2|21|)"), "EPSV bad delimiter rejected");
        expectIOException(() -> FtpClient.parseEpsvPort("229 no parens"), "EPSV missing parens rejected");

        // Invalid PASV ports: 0, octets > 255 or < 0, non-numeric, too few segments.
        expectIOException(() -> FtpClient.parsePasvPort("227 (127,0,0,1,0,0)"), "PASV port 0 rejected");
        expectIOException(() -> FtpClient.parsePasvPort("227 (127,0,0,1,256,1)"), "PASV hi>255 rejected");
        expectIOException(() -> FtpClient.parsePasvPort("227 (127,0,0,1,1,256)"), "PASV lo>255 rejected");
        expectIOException(() -> FtpClient.parsePasvPort("227 (127,0,0,1,-1,1)"), "PASV negative rejected");
        expectIOException(() -> FtpClient.parsePasvPort("227 (127,0,0,1,x,1)"), "PASV non-numeric rejected");
        expectIOException(() -> FtpClient.parsePasvPort("227 (127,0,0,1,1)"), "PASV short tuple rejected");
    }

    @Test
    public void ftpRejectsCrLfInjectionInCommand() throws Exception {
        List<String> receivedCommands = Collections.synchronizedList(new ArrayList<>());
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             client.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = client.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    String line;
                    while ((line = in.readLine()) != null) {
                        receivedCommands.add(line);
                        if (line.startsWith("USER ")) writeLine(out, "331 Password");
                        else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                        else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                        else if ("NOOP".equals(line)) writeLine(out, "200 OK");
                        else if ("QUIT".equals(line)) { writeLine(out, "221 Bye"); break; }
                        else writeLine(out, "502 Unsupported");
                    }
                } catch (IOException ignored) {
                    // Closed by client.
                }
            }, "ftp-crlf-server");
            serverThread.setDaemon(true);
            serverThread.start();

            RemoteSession session = new RemoteSession();
            session.protocol = RemoteSession.Protocol.FTP;
            session.host = InetAddress.getLoopbackAddress().getHostAddress();
            session.port = server.getLocalPort();
            session.username = "user";
            session.startPath = "/";
            session.secure = false;

            try (FtpClient ftp = new FtpClient(session, "pass")) {
                expectIOException(() -> ftp.delete("/a\r\nDELE /victim", false),
                        "FTP delete must reject CRLF injection");
                expectIOException(() -> ftp.mkdir("/dir\nMKD /evil"),
                        "FTP mkdir must reject LF injection");
                expectIOException(() -> ftp.rename("/a", "b\rDELE /c"),
                        "FTP rename must reject CR injection");
                check(ftp.alive(), "control channel remains healthy after rejected CRLF commands");
            }
            serverThread.join(3000);
            check(receivedCommands.stream().noneMatch(c -> c.contains("victim") || c.contains("evil")),
                    "injected commands must never reach the server: " + receivedCommands);
        }
    }

    @Test
    public void ftpDrainsPost1xxReplyOnErrorAndPoisonsControlWhenDrainFails() throws Exception {
        // Case A: Server sends 150, closes data abruptly with RST, then sends 426.
        // Client must drain 426 so subsequent NOOP stays synchronized.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    ServerSocket passive = null;
                    try {
                        String line;
                        while ((line = in.readLine()) != null) {
                            if (line.startsWith("USER ")) writeLine(out, "331 Password");
                            else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                            else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                            else if ("NOOP".equals(line)) writeLine(out, "200 OK");
                            else if ("EPSV".equals(line)) {
                                if (passive != null) passive.close();
                                passive = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                                writeLine(out, "229 (|||" + passive.getLocalPort() + "|)");
                            } else if (line.startsWith("STOR ")) {
                                writeLine(out, "150 Opening data");
                                try (Socket data = passive.accept()) {
                                    // Reset data socket immediately to provoke write failure.
                                    data.setSoLinger(true, 0);
                                }
                                passive.close();
                                passive = null;
                                writeLine(out, "426 Connection closed; transfer aborted");
                            } else if ("QUIT".equals(line)) {
                                writeLine(out, "221 Bye");
                                break;
                            }
                        }
                    } finally {
                        if (passive != null) passive.close();
                    }
                } catch (IOException ignored) {
                    // Test complete.
                }
            }, "ftp-drain-426-server");
            serverThread.setDaemon(true);
            serverThread.start();

            File payload = Files.createTempFile("pocketkit-ftp-rst-", ".bin").toFile();
            byte[] large = new byte[512 * 1024];
            Files.write(payload.toPath(), large);
            try {
                RemoteSession session = new RemoteSession();
                session.protocol = RemoteSession.Protocol.FTP;
                session.host = InetAddress.getLoopbackAddress().getHostAddress();
                session.port = server.getLocalPort();
                session.username = "u";
                session.startPath = "/";
                session.secure = false;

                try (FtpClient ftp = new FtpClient(session, "p")) {
                    expectIOException(() -> ftp.upload("/big.bin", payload),
                            "STOR with reset data socket fails");
                    check(ftp.alive(),
                            "control channel remains synchronized after draining 426 reply");
                }
            } finally {
                payload.delete();
            }
            serverThread.join(3000);
        }

        // Case B: Server sends 150, resets data, and closes control without sending 426/226.
        // Drain fails -> FtpClient poisons control socket, and SafeRemoteClient recovers on read.
        AtomicInteger connections = new AtomicInteger();
        AtomicBoolean firstTransferDone = new AtomicBoolean();
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                for (int conn = 0; conn < 2; conn++) {
                    try (Socket control = server.accept();
                         BufferedReader in = new BufferedReader(new InputStreamReader(
                                 control.getInputStream(), StandardCharsets.UTF_8));
                         OutputStream out = control.getOutputStream()) {
                        int id = connections.incrementAndGet();
                        writeLine(out, "220 Ready");
                        ServerSocket passive = null;
                        try {
                            String line;
                            while ((line = in.readLine()) != null) {
                                if (line.startsWith("USER ")) writeLine(out, "331 Password");
                                else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                                else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                                else if ("NOOP".equals(line)) writeLine(out, "200 OK");
                                else if ("EPSV".equals(line)) {
                                    if (passive != null) passive.close();
                                    passive = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                                    writeLine(out, "229 (|||" + passive.getLocalPort() + "|)");
                                } else if (line.startsWith("MLSD")) {
                                    writeLine(out, "150 Opening listing");
                                    try (Socket data = passive.accept()) {
                                        if (id == 1) {
                                            // Drop both data and control without completion reply!
                                            data.setSoLinger(true, 0);
                                            firstTransferDone.set(true);
                                            break;
                                        }
                                        OutputStream dout = data.getOutputStream();
                                        dout.write("type=file;size=5; recovered.txt\r\n"
                                                .getBytes(StandardCharsets.UTF_8));
                                        dout.flush();
                                    } finally {
                                        passive.close();
                                        passive = null;
                                    }
                                    writeLine(out, "226 Listing complete");
                                } else if ("QUIT".equals(line)) {
                                    writeLine(out, "221 Bye");
                                    break;
                                }
                            }
                        } finally {
                            if (passive != null) passive.close();
                        }
                    } catch (IOException ignored) {
                        // Next connection or finished.
                    }
                }
            }, "ftp-poison-recover-server");
            serverThread.setDaemon(true);
            serverThread.start();

            RemoteSession session = new RemoteSession();
            session.protocol = RemoteSession.Protocol.FTP;
            session.host = InetAddress.getLoopbackAddress().getHostAddress();
            session.port = server.getLocalPort();
            session.username = "u";
            session.startPath = "/";
            session.secure = false;

            // Raw FtpClient gets poisoned on missing completion reply; SafeRemoteClient recovers!
            try (RemoteClient safe = RemoteClients.open(session, "p")) {
                List<RemoteClient.Entry> entries = safe.list("/");
                check(firstTransferDone.get(), "first connection hit mid-transfer drop");
                check(connections.get() == 2,
                        "SafeRemoteClient reconnected once after poisoned FTP control socket");
                check(entries.size() == 1 && "recovered.txt".equals(entries.get(0).name),
                        "SafeRemoteClient recovered list() transparently");
            }
            serverThread.join(3000);
        }
    }

    @Test
    public void ftpReadReplyTimeoutPoisonsControlAndBlocksAlive() throws Exception {
        CountDownLatch allowLateReply = new CountDownLatch(1);
        List<String> receivedCommands = Collections.synchronizedList(new ArrayList<>());
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    String line;
                    while ((line = in.readLine()) != null) {
                        receivedCommands.add(line);
                        if (line.startsWith("USER ")) writeLine(out, "331 Password");
                        else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                        else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                        else if (line.startsWith("DELE ")) {
                            // Delay longer than client timeout, then send a late 250 reply.
                            allowLateReply.await(3, TimeUnit.SECONDS);
                            writeLine(out, "250 Late delete reply");
                        } else if ("NOOP".equals(line)) {
                            writeLine(out, "200 OK");
                        } else if ("QUIT".equals(line)) {
                            writeLine(out, "221 Bye");
                            break;
                        }
                    }
                } catch (IOException | InterruptedException ignored) {
                    // Client closed poisoned socket.
                }
            }, "ftp-read-timeout-server");
            serverThread.setDaemon(true);
            serverThread.start();

            RemoteSession session = loopbackFtpSession(server.getLocalPort());
            try (FtpClient ftp = new FtpClient(session, "p", null, 150, 150)) {
                try {
                    ftp.delete("/slow.txt", false);
                    throw new AssertionError("Expected SocketTimeoutException on slow DELE");
                } catch (SocketTimeoutException expected) {
                    // Expected.
                }
                allowLateReply.countDown();
                check(ftp.isPoisoned(), "control socket must be poisoned after readReply timeout");
                check(!ftp.alive(), "alive() must return false after readReply timeout desync");
                expectIOException(() -> ftp.mkdir("/after-timeout"),
                        "subsequent command on poisoned FtpClient must fail fast");
            }
            serverThread.join(3000);
            check(receivedCommands.stream().noneMatch(c -> "NOOP".equals(c) || c.startsWith("MKD ")),
                    "poisoned client must not send NOOP or MKD over desynced socket: " + receivedCommands);
        }
    }

    @Test
    public void ftpReadReplyUnexpectedEofAndMalformedStatusPoisonControl() throws Exception {
        // Case A: Unexpected EOF (server closes socket before sending reply).
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (line.startsWith("USER ")) writeLine(out, "331 Password");
                        else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                        else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                        else if (line.startsWith("MKD ")) break; // Close without reply.
                    }
                } catch (IOException ignored) {
                    // Test complete.
                }
            }, "ftp-eof-server");
            serverThread.setDaemon(true);
            serverThread.start();

            try (FtpClient ftp = new FtpClient(loopbackFtpSession(server.getLocalPort()), "p", null, 500, 150)) {
                expectIOException(() -> ftp.mkdir("/eof"), "unexpected EOF must fail");
                check(ftp.isPoisoned(), "unexpected EOF must poison control socket");
                check(!ftp.alive(), "alive() must be false after unexpected EOF");
            }
            serverThread.join(3000);
        }

        // Case B: Malformed status line.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (line.startsWith("USER ")) writeLine(out, "331 Password");
                        else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                        else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                        else if (line.startsWith("MKD ")) {
                            writeLine(out, "NOT-A-CODE malformed");
                            break;
                        }
                    }
                } catch (IOException ignored) {
                    // Test complete.
                }
            }, "ftp-malformed-server");
            serverThread.setDaemon(true);
            serverThread.start();

            try (FtpClient ftp = new FtpClient(loopbackFtpSession(server.getLocalPort()), "p", null, 500, 150)) {
                expectIOException(() -> ftp.mkdir("/bad"), "malformed status line must fail");
                check(ftp.isPoisoned(), "malformed status line must poison control socket");
                check(!ftp.alive(), "alive() must be false after malformed status line");
            }
            serverThread.join(3000);
        }
    }

    @Test
    public void ftpReadReplyRejectsMidMultiLineEofAndPoisonsControl() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (line.startsWith("USER ")) writeLine(out, "331 Password");
                        else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                        else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                        else if (line.startsWith("MKD ")) {
                            writeLine(out, "257-First line of multi-line reply");
                            writeLine(out, " middle line without terminator");
                            break; // Drop connection mid-reply.
                        }
                    }
                } catch (IOException ignored) {
                    // Test complete.
                }
            }, "ftp-multiline-eof-server");
            serverThread.setDaemon(true);
            serverThread.start();

            try (FtpClient ftp = new FtpClient(loopbackFtpSession(server.getLocalPort()), "p", null, 500, 150)) {
                expectIOException(() -> ftp.mkdir("/multi"),
                        "truncated multi-line reply must throw IOException");
                check(ftp.isPoisoned(), "mid-multi-line EOF must poison control socket");
                check(!ftp.alive(), "alive() must be false after mid-multi-line EOF");
            }
            serverThread.join(3000);
        }
    }

    @Test
    public void ftpEarlyDownloadCloseAccepts426AndBoundsSlowDrain() throws Exception {
        // Case A: Early close before EOF receives RFC 959 426 -> no exception, control stays healthy.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    ServerSocket passive = null;
                    try {
                        String line;
                        while ((line = in.readLine()) != null) {
                            if (line.startsWith("USER ")) writeLine(out, "331 Password");
                            else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                            else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                            else if ("NOOP".equals(line)) writeLine(out, "200 OK");
                            else if ("EPSV".equals(line)) {
                                if (passive != null) passive.close();
                                passive = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                                writeLine(out, "229 (|||" + passive.getLocalPort() + "|)");
                            } else if (line.startsWith("RETR ")) {
                                writeLine(out, "150 Opening data");
                                try (Socket data = passive.accept()) {
                                    OutputStream dout = data.getOutputStream();
                                    byte[] chunk = new byte[8192];
                                    for (int i = 0; i < 64; i++) {
                                        dout.write(chunk);
                                        dout.flush();
                                    }
                                } catch (IOException ignored) {
                                    // Client closed early.
                                } finally {
                                    passive.close();
                                    passive = null;
                                }
                                writeLine(out, "426 Transfer aborted by client");
                            } else if ("QUIT".equals(line)) {
                                writeLine(out, "221 Bye");
                                break;
                            }
                        }
                    } finally {
                        if (passive != null) passive.close();
                    }
                } catch (IOException ignored) {
                    // Test complete.
                }
            }, "ftp-early-426-server");
            serverThread.setDaemon(true);
            serverThread.start();

            try (FtpClient ftp = new FtpClient(loopbackFtpSession(server.getLocalPort()), "p", null, 3000, 300)) {
                InputStream in = ftp.open("/large.bin");
                check(in.read() != -1, "read initial byte before early close");
                in.close();
                in.close(); // Idempotent close.
                check(!ftp.isPoisoned(), "early close with 426 must not poison control socket");
                check(ftp.alive(), "control socket stays synchronized after early close 426");
            }
            serverThread.join(3000);
        }

        // Case B: Early close before EOF when server stalls completion reply -> bounded by drainTimeoutMs,
        // poisons control without throwing a spurious error.
        CountDownLatch releaseServer = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    ServerSocket passive = null;
                    try {
                        String line;
                        while ((line = in.readLine()) != null) {
                            if (line.startsWith("USER ")) writeLine(out, "331 Password");
                            else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                            else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                            else if ("EPSV".equals(line)) {
                                if (passive != null) passive.close();
                                passive = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                                writeLine(out, "229 (|||" + passive.getLocalPort() + "|)");
                            } else if (line.startsWith("RETR ")) {
                                writeLine(out, "150 Opening data");
                                try (Socket data = passive.accept()) {
                                    data.getOutputStream().write(new byte[64 * 1024]);
                                    data.getOutputStream().flush();
                                    releaseServer.await(5, TimeUnit.SECONDS);
                                } catch (IOException | InterruptedException ignored) {
                                    // Client closed early.
                                } finally {
                                    passive.close();
                                    passive = null;
                                }
                                // Hold control open without sending 226/426 until test finishes.
                                releaseServer.await(5, TimeUnit.SECONDS);
                                break;
                            }
                        }
                    } finally {
                        if (passive != null) passive.close();
                    }
                } catch (IOException | InterruptedException ignored) {
                    // Test complete.
                }
            }, "ftp-early-timeout-server");
            serverThread.setDaemon(true);
            serverThread.start();

            try (FtpClient ftp = new FtpClient(loopbackFtpSession(server.getLocalPort()), "p", null, 5000, 150)) {
                InputStream in = ftp.open("/stalled.bin");
                byte[] buf = new byte[16];
                check(in.read(buf) > 0, "read partial chunk before early close");
                long startNs = System.nanoTime();
                in.close();
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                check(elapsedMs < 2000,
                        "early close drain must be bounded by drainTimeoutMs, took " + elapsedMs + "ms");
                check(ftp.isPoisoned(), "timed-out early close drain must poison control socket");
                check(!ftp.alive(), "alive() must be false after timed-out early close drain");
            } finally {
                releaseServer.countDown();
            }
            serverThread.join(3000);
        }

        // Case C: Normal EOF close must still reject 426 via expectTransferComplete.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket control = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(
                             control.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = control.getOutputStream()) {
                    writeLine(out, "220 Ready");
                    ServerSocket passive = null;
                    try {
                        String line;
                        while ((line = in.readLine()) != null) {
                            if (line.startsWith("USER ")) writeLine(out, "331 Password");
                            else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                            else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                            else if ("EPSV".equals(line)) {
                                if (passive != null) passive.close();
                                passive = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                                writeLine(out, "229 (|||" + passive.getLocalPort() + "|)");
                            } else if (line.startsWith("RETR ")) {
                                writeLine(out, "150 Opening data");
                                try (Socket data = passive.accept()) {
                                    data.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
                                    data.getOutputStream().flush();
                                } finally {
                                    passive.close();
                                    passive = null;
                                }
                                writeLine(out, "426 Truncated on server");
                            } else if ("QUIT".equals(line)) {
                                writeLine(out, "221 Bye");
                                break;
                            }
                        }
                    } finally {
                        if (passive != null) passive.close();
                    }
                } catch (IOException ignored) {
                    // Test complete.
                }
            }, "ftp-eof-426-server");
            serverThread.setDaemon(true);
            serverThread.start();

            try (FtpClient ftp = new FtpClient(loopbackFtpSession(server.getLocalPort()), "p", null, 3000, 300)) {
                InputStream in = ftp.open("/short.txt");
                byte[] buf = new byte[32];
                while (in.read(buf) != -1) {
                    // Drain to EOF.
                }
                expectIOException(in::close, "normal EOF close must reject 426");
            }
            serverThread.join(3000);
        }
    }

    @Test
    public void safeRemoteClientReplacesPoisonedFtpForReadsAndSubsequentMutations() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        List<String> conn3Commands = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch releaseStalls = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                for (int conn = 0; conn < 3; conn++) {
                    final Socket accepted;
                    try {
                        accepted = server.accept();
                    } catch (IOException ignored) {
                        break;
                    }
                    final int id = connections.incrementAndGet();
                    Thread handler = new Thread(() -> {
                        try (Socket control = accepted;
                             BufferedReader in = new BufferedReader(new InputStreamReader(
                                     control.getInputStream(), StandardCharsets.UTF_8));
                             OutputStream out = control.getOutputStream()) {
                            writeLine(out, "220 Ready");
                            ServerSocket passive = null;
                            try {
                                String line;
                                while ((line = in.readLine()) != null) {
                                    if (id == 3) conn3Commands.add(line);
                                    if (line.startsWith("USER ")) writeLine(out, "331 Password");
                                    else if (line.startsWith("PASS ")) writeLine(out, "230 Logged in");
                                    else if ("TYPE I".equals(line)) writeLine(out, "200 Binary");
                                    else if ("NOOP".equals(line)) writeLine(out, "200 OK");
                                    else if ("EPSV".equals(line)) {
                                        if (passive != null) passive.close();
                                        passive = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                                        writeLine(out, "229 (|||" + passive.getLocalPort() + "|)");
                                    } else if (line.startsWith("MLSD")) {
                                        if (id == 1) {
                                            // Stall readReply past timeoutMs on conn 1.
                                            releaseStalls.await(5, TimeUnit.SECONDS);
                                            break;
                                        }
                                        writeLine(out, "150 Opening listing");
                                        try (Socket data = passive.accept()) {
                                            data.getOutputStream().write("type=file;size=3; ok.txt\r\n"
                                                    .getBytes(StandardCharsets.UTF_8));
                                            data.getOutputStream().flush();
                                        } finally {
                                            passive.close();
                                            passive = null;
                                        }
                                        writeLine(out, "226 Done");
                                    } else if (line.startsWith("DELE ")) {
                                        if (id == 2) {
                                            // Stall mutation reply past timeoutMs on conn 2.
                                            releaseStalls.await(5, TimeUnit.SECONDS);
                                            break;
                                        }
                                        writeLine(out, "250 Deleted");
                                    } else if (line.startsWith("MKD ")) {
                                        writeLine(out, "257 Created");
                                    } else if ("QUIT".equals(line)) {
                                        writeLine(out, "221 Bye");
                                        break;
                                    }
                                }
                            } finally {
                                if (passive != null) passive.close();
                            }
                        } catch (IOException | InterruptedException ignored) {
                            // Connection finished.
                        }
                    }, "ftp-safe-recovery-conn-" + id);
                    handler.setDaemon(true);
                    handler.start();
                }
            }, "ftp-safe-recovery-server");
            serverThread.setDaemon(true);
            serverThread.start();

            RemoteSession session = loopbackFtpSession(server.getLocalPort());
            FtpClient initial = new FtpClient(session, "p", null, 150, 150);
            try (SafeRemoteClient safe = new SafeRemoteClient(
                    RemoteSession.Protocol.FTP,
                    initial,
                    () -> new FtpClient(session, "p", null, 150, 150))) {
                // 1. Read timeout on conn 1 poisons it; SafeRemoteClient recovers once on conn 2.
                List<RemoteClient.Entry> entries = safe.list("/");
                check(connections.get() == 2,
                        "SafeRemoteClient must reconnect once after readReply timeout: " + connections.get());
                check(entries.size() == 1 && "ok.txt".equals(entries.get(0).name),
                        "recovered list() returned expected entry");

                // 2. Mid-flight mutation timeout on conn 2 must propagate without retrying.
                expectIOException(() -> safe.delete("/timeout.txt", false),
                        "timed-out DELE must propagate without auto-retry");
                check(connections.get() == 2,
                        "failed mutation must not auto-retry or reconnect immediately: " + connections.get());

                // 3. Subsequent mutation sees poisoned FtpClient and reconnects cleanly to conn 3.
                safe.mkdir("/fresh-dir");
                check(connections.get() == 3,
                        "subsequent mutation must replace poisoned FtpClient: " + connections.get());
                check(conn3Commands.contains("MKD /fresh-dir"),
                        "MKD executed on fresh connection 3: " + conn3Commands);
            } finally {
                releaseStalls.countDown();
            }
            serverThread.join(3000);
        }
    }

    private static RemoteSession loopbackFtpSession(int port) {
        RemoteSession session = new RemoteSession();
        session.protocol = RemoteSession.Protocol.FTP;
        session.host = InetAddress.getLoopbackAddress().getHostAddress();
        session.port = port;
        session.username = "u";
        session.startPath = "/";
        session.secure = false;
        return session;
    }

    private static void writeLine(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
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
        throw new AssertionError("Expected IOException: " + message);
    }

    private static void checkEq(String expected, String actual, String message) {
        if (!expected.equals(actual)) {
            throw new AssertionError(message + ": expected <" + expected + "> got <" + actual + ">");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
