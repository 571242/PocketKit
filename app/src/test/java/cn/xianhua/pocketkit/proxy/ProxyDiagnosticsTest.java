package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 regression tests for {@link ProxyDiagnostics}:
 * deadlock-free async aggregation, site matrix ordering and error fallbacks,
 * post-release cancellation/connection disconnect, and DNS TXID/QR validation.
 */
public final class ProxyDiagnosticsTest {

    @Test
    public void overlappingProbesCompleteWithoutThreadStarvationOnSmallPool() throws Exception {
        // A 2-thread pool would immediately deadlock with nested Future.get() coordinators
        // when multiple overlapping probes are launched simultaneously.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override
            public ProxyDiagnostics.ExitInfo queryDirectExit() {
                sleepQuietly(15);
                return new ProxyDiagnostics.ExitInfo("国内直连出口", "1.2.3.4", "CN", 15, true);
            }

            @Override
            public ProxyDiagnostics.ExitInfo queryProxyExit() {
                sleepQuietly(15);
                return new ProxyDiagnostics.ExitInfo("代理隧道出口", "5.6.7.8", "SG", 15, true);
            }

            @Override
            public boolean isVpnConnected() {
                return true;
            }

            @Override
            public ProxyDiagnostics.SiteProbeResult probeSite(String name, String host, String urlStr,
                                                              String expectedRoute, boolean useLocalMixedProxy) {
                sleepQuietly(10);
                return new ProxyDiagnostics.SiteProbeResult(name, host, expectedRoute, 204, 10, true);
            }
        });

        int rounds = 8;
        CountDownLatch done = new CountDownLatch(rounds * 2);
        AtomicInteger dualCount = new AtomicInteger();
        AtomicInteger matrixCount = new AtomicInteger();
        ProxyRules rules = ProxyRules.fallback();

        try {
            for (int i = 0; i < rounds; i++) {
                diag.probeDualExits(res -> {
                    assertNotNull(res);
                    assertEquals("1.2.3.4", res.direct.ip);
                    assertEquals("5.6.7.8", res.proxy.ip);
                    dualCount.incrementAndGet();
                    done.countDown();
                });
                diag.probeSiteMatrix(rules, ProxyState.Mode.RULE, list -> {
                    assertNotNull(list);
                    assertEquals(ProxyDiagnostics.SITE_MATRIX.length, list.size());
                    matrixCount.incrementAndGet();
                    done.countDown();
                });
            }

            assertTrue("Overlapping probes deadlocked or timed out", done.await(10, TimeUnit.SECONDS));
            assertEquals(rounds, dualCount.get());
            assertEquals(rounds, matrixCount.get());
        } finally {
            diag.release();
        }
    }

    @Test
    public void probeSiteMatrixPreservesOrderAndReturnsFailedEntryOnChildError() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override
            public ProxyDiagnostics.ExitInfo queryDirectExit() {
                return new ProxyDiagnostics.ExitInfo("国内直连出口", "1.1.1.1", "CN", 5, true);
            }

            @Override
            public ProxyDiagnostics.ExitInfo queryProxyExit() {
                return new ProxyDiagnostics.ExitInfo("代理隧道出口", "8.8.8.8", "US", 5, true);
            }

            @Override
            public boolean isVpnConnected() {
                return false;
            }

            @Override
            public ProxyDiagnostics.SiteProbeResult probeSite(String name, String host, String urlStr,
                                                              String expectedRoute, boolean useLocalMixedProxy) {
                // Reverse completion order so later sites finish first.
                int idx = 0;
                for (int i = 0; i < ProxyDiagnostics.SITE_MATRIX.length; i++) {
                    if (ProxyDiagnostics.SITE_MATRIX[i][1].equals(host)) {
                        idx = i;
                        break;
                    }
                }
                sleepQuietly((ProxyDiagnostics.SITE_MATRIX.length - idx) * 15L);
                if (idx == 2) {
                    throw new RuntimeException("simulated child failure");
                }
                return new ProxyDiagnostics.SiteProbeResult(name, host, expectedRoute, 200, 20 + idx, true);
            }
        });

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<List<ProxyDiagnostics.SiteProbeResult>> ref = new AtomicReference<>();
        try {
            diag.probeSiteMatrix(ProxyRules.fallback(), ProxyState.Mode.RULE, list -> {
                ref.set(list);
                latch.countDown();
            });
            assertTrue(latch.await(5, TimeUnit.SECONDS));
            List<ProxyDiagnostics.SiteProbeResult> list = ref.get();
            assertNotNull(list);
            assertEquals(ProxyDiagnostics.SITE_MATRIX.length, list.size());
            for (int i = 0; i < ProxyDiagnostics.SITE_MATRIX.length; i++) {
                assertEquals(ProxyDiagnostics.SITE_MATRIX[i][0], list.get(i).name);
                assertEquals(ProxyDiagnostics.SITE_MATRIX[i][1], list.get(i).host);
                if (i == 2) {
                    assertFalse(list.get(i).ok);
                    assertEquals(-1, list.get(i).statusCode);
                } else {
                    assertTrue(list.get(i).ok);
                    assertEquals(200, list.get(i).statusCode);
                }
            }
        } finally {
            diag.release();
        }
    }

    @Test
    public void probeDualExitsReturnsFallbackExitInfoWhenChildThrows() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override
            public ProxyDiagnostics.ExitInfo queryDirectExit() {
                throw new RuntimeException("direct boom");
            }

            @Override
            public ProxyDiagnostics.ExitInfo queryProxyExit() {
                throw new RuntimeException("proxy boom");
            }

            @Override
            public boolean isVpnConnected() {
                return false;
            }

            @Override
            public ProxyDiagnostics.SiteProbeResult probeSite(String name, String host, String urlStr,
                                                              String expectedRoute, boolean useLocalMixedProxy) {
                return new ProxyDiagnostics.SiteProbeResult(name, host, expectedRoute, -1, -1, false);
            }
        });

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<ProxyDiagnostics.DualExitResult> ref = new AtomicReference<>();
        try {
            diag.probeDualExits(res -> {
                ref.set(res);
                latch.countDown();
            });
            assertTrue(latch.await(5, TimeUnit.SECONDS));
            ProxyDiagnostics.DualExitResult res = ref.get();
            assertNotNull(res);
            assertFalse(res.direct.reachable);
            assertEquals("物理网卡直连", res.direct.label);
            assertEquals("探测失败", res.direct.ip);
            assertFalse(res.proxy.reachable);
            assertEquals("代理隧道出口", res.proxy.label);
            assertEquals("未连接或超时", res.proxy.ip);
        } finally {
            diag.release();
        }
    }

    @Test
    public void releaseDisconnectsTrackedConnectionsAndSuppressesCallbacks() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch probeStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        AtomicBoolean callbackInvoked = new AtomicBoolean(false);
        AtomicBoolean disconnected = new AtomicBoolean(false);

        HttpURLConnection fakeConn = new HttpURLConnection(new URL("http://127.0.0.1/")) {
            @Override public void disconnect() { disconnected.set(true); }
            @Override public boolean usingProxy() { return false; }
            @Override public void connect() {}
        };

        AtomicReference<ProxyDiagnostics> diagRef = new AtomicReference<>();
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override
            public ProxyDiagnostics.ExitInfo queryDirectExit() {
                try {
                    diagRef.get().trackConnection(fakeConn);
                    probeStarted.countDown();
                    allowFinish.await(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                } finally {
                    diagRef.get().untrackConnection(fakeConn);
                }
                return new ProxyDiagnostics.ExitInfo("国内直连出口", "1.2.3.4", "CN", 5, true);
            }

            @Override
            public ProxyDiagnostics.ExitInfo queryProxyExit() {
                return new ProxyDiagnostics.ExitInfo("代理隧道出口", "5.6.7.8", "US", 5, true);
            }

            @Override
            public boolean isVpnConnected() {
                return false;
            }

            @Override
            public ProxyDiagnostics.SiteProbeResult probeSite(String name, String host, String urlStr,
                                                              String expectedRoute, boolean useLocalMixedProxy) {
                return new ProxyDiagnostics.SiteProbeResult(name, host, expectedRoute, 200, 5, true);
            }
        });
        diagRef.set(diag);

        diag.probeDualExits(res -> callbackInvoked.set(true));
        assertTrue(probeStarted.await(5, TimeUnit.SECONDS));

        diag.release();
        allowFinish.countDown();

        assertTrue("release() must disconnect tracked HttpURLConnection", disconnected.get());
        assertTrue(diag.isReleased());

        // Subsequent calls after release() must not throw RejectedExecutionException or invoke callbacks.
        diag.probeDualExits(res -> callbackInvoked.set(true));
        diag.probeSiteMatrix(ProxyRules.fallback(), ProxyState.Mode.RULE, res -> callbackInvoked.set(true));
        diag.resolveDomainForSimulation("example.com", res -> callbackInvoked.set(true));

        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        assertFalse("Callbacks must not fire after release()", callbackInvoked.get());
    }

    @Test
    public void probeSingleSiteTracksInFlightConnectionAndReleaseDrainsIt() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override public ProxyDiagnostics.ExitInfo queryDirectExit() { return null; }
            @Override public ProxyDiagnostics.ExitInfo queryProxyExit() { return null; }
            @Override public boolean isVpnConnected() { return false; }
            @Override public ProxyDiagnostics.SiteProbeResult probeSite(String n, String h, String u, String e, boolean p) { return null; }
        });

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CountDownLatch accepted = new CountDownLatch(1);
            CountDownLatch releaseDone = new CountDownLatch(1);
            Thread serverThread = new Thread(() -> {
                try (Socket s = server.accept()) {
                    accepted.countDown();
                    releaseDone.await(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            });
            serverThread.setDaemon(true);
            serverThread.start();

            CountDownLatch probeFinished = new CountDownLatch(1);
            AtomicReference<ProxyDiagnostics.SiteProbeResult> resultRef = new AtomicReference<>();
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/stall";
            Thread clientThread = new Thread(() -> {
                resultRef.set(diag.probeSingleSite("Local", "127.0.0.1", url, "直连", false));
                probeFinished.countDown();
            });
            clientThread.start();

            assertTrue(accepted.await(5, TimeUnit.SECONDS));
            assertEquals("In-flight probeSingleSite must register its HttpURLConnection",
                    1, diag.activeConnectionCount());

            diag.release();
            assertEquals("release() must drain and disconnect all active connections",
                    0, diag.activeConnectionCount());
            releaseDone.countDown();

            assertTrue(probeFinished.await(5, TimeUnit.SECONDS));
            assertNotNull(resultRef.get());
            assertFalse(resultRef.get().ok);

            // Post-release probeSingleSite must abort immediately without touching the network.
            ProxyDiagnostics.SiteProbeResult afterRelease =
                    diag.probeSingleSite("Local", "127.0.0.1", url, "直连", false);
            assertFalse(afterRelease.ok);
            assertEquals(-1, afterRelease.statusCode);
        }
    }

    @Test
    public void httpGetTracksConnectionAndRejectsAfterRelease() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override public ProxyDiagnostics.ExitInfo queryDirectExit() { return null; }
            @Override public ProxyDiagnostics.ExitInfo queryProxyExit() { return null; }
            @Override public boolean isVpnConnected() { return false; }
            @Override public ProxyDiagnostics.SiteProbeResult probeSite(String n, String h, String u, String e, boolean p) { return null; }
        });

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.getInputStream().read(new byte[1024]);
                    byte[] body = "ok-body".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    String resp = "HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                    s.getOutputStream().write(resp.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    s.getOutputStream().write(body);
                    s.getOutputStream().flush();
                } catch (IOException ignored) {}
            });
            serverThread.setDaemon(true);
            serverThread.start();

            String url = "http://127.0.0.1:" + server.getLocalPort() + "/ip";
            String body = diag.httpGet(url, null, false);
            assertEquals("ok-body", body);
            assertEquals("httpGet() must untrack its connection in finally", 0, diag.activeConnectionCount());

            diag.release();
            boolean threw = false;
            try {
                diag.httpGet(url, null, false);
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue("httpGet() must reject calls after release()", threw);
        }
    }

    @Test
    public void queryUdpDnsARejectsMismatchedTxIdAndQrBitThenAcceptsValidResponse() throws Exception {
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            int port = server.getLocalPort();
            Set<Integer> seenTxIds = new HashSet<>();

            Thread responder = new Thread(() -> {
                try {
                    byte[] buf = new byte[512];
                    DatagramPacket req = new DatagramPacket(buf, buf.length);
                    server.receive(req);
                    int txId = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
                    seenTxIds.add(txId);

                    // 1. Send response with wrong TXID (should be ignored).
                    byte[] wrongTx = buildDnsAResponse(txId ^ 0x00FF, true, "example.com", new byte[]{10, 0, 0, 1});
                    server.send(new DatagramPacket(wrongTx, wrongTx.length, req.getAddress(), req.getPort()));

                    // 2. Send packet with matching TXID but QR=0 (query, not response — should be ignored).
                    byte[] wrongQr = buildDnsAResponse(txId, false, "example.com", new byte[]{10, 0, 0, 2});
                    server.send(new DatagramPacket(wrongQr, wrongQr.length, req.getAddress(), req.getPort()));

                    // 3. Send valid response with matching TXID and QR=1.
                    byte[] valid = buildDnsAResponse(txId, true, "example.com", new byte[]{93, (byte) 184, (byte) 216, 34});
                    server.send(new DatagramPacket(valid, valid.length, req.getAddress(), req.getPort()));
                } catch (IOException ignored) {}
            });
            responder.setDaemon(true);
            responder.start();

            String ip = ProxyDiagnostics.queryUdpDnsA("127.0.0.1", port, "example.com", 2000, null);
            assertEquals("93.184.216.34", ip);
            responder.join(2000);
            assertEquals(1, seenTxIds.size());
        }
    }

    @Test
    public void queryUdpDnsAReturnsEmptyOnTimeoutWhenOnlyMismatchedTxIdArrives() throws Exception {
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            int port = server.getLocalPort();

            Thread responder = new Thread(() -> {
                try {
                    byte[] buf = new byte[512];
                    DatagramPacket req = new DatagramPacket(buf, buf.length);
                    server.receive(req);
                    int txId = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
                    byte[] wrongTx = buildDnsAResponse(txId ^ 0xFFFF, true, "example.com", new byte[]{1, 2, 3, 4});
                    server.send(new DatagramPacket(wrongTx, wrongTx.length, req.getAddress(), req.getPort()));
                } catch (IOException ignored) {}
            });
            responder.setDaemon(true);
            responder.start();

            String ip = ProxyDiagnostics.queryUdpDnsA("127.0.0.1", port, "example.com", 250, null);
            assertEquals("", ip);
            responder.join(2000);
        }
    }

    @Test
    public void releaseClosesInFlightUdpDatagramSocketAndUnblocksReceivePromptly() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override public ProxyDiagnostics.ExitInfo queryDirectExit() { return null; }
            @Override public ProxyDiagnostics.ExitInfo queryProxyExit() { return null; }
            @Override public boolean isVpnConnected() { return false; }
            @Override public ProxyDiagnostics.SiteProbeResult probeSite(String n, String h, String u, String e, boolean p) { return null; }
        });

        try (DatagramSocket silentServer = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            silentServer.setSoTimeout(5000);
            int port = silentServer.getLocalPort();
            CountDownLatch requestReceived = new CountDownLatch(1);
            Thread serverThread = new Thread(() -> {
                try {
                    byte[] buf = new byte[512];
                    DatagramPacket req = new DatagramPacket(buf, buf.length);
                    silentServer.receive(req);
                    // Intentionally never reply so the client stays blocked in socket.receive().
                    requestReceived.countDown();
                } catch (IOException ignored) {}
            });
            serverThread.setDaemon(true);
            serverThread.start();

            CountDownLatch queryDone = new CountDownLatch(1);
            AtomicReference<String> resultRef = new AtomicReference<>();
            long startNs = System.nanoTime();
            Thread clientThread = new Thread(() -> {
                resultRef.set(diag.queryTrackedUdpDnsA("127.0.0.1", port, "example.com", 5000, null));
                queryDone.countDown();
            });
            clientThread.start();

            assertTrue("Silent UDP server should receive the DNS query",
                    requestReceived.await(3, TimeUnit.SECONDS));
            assertEquals("In-flight UDP DNS query must register its DatagramSocket",
                    1, diag.activeDatagramSocketCount());

            long releaseNs = System.nanoTime();
            diag.release();
            assertEquals("release() must drain and close all tracked DatagramSockets",
                    0, diag.activeDatagramSocketCount());

            assertTrue("release() must unblock socket.receive() promptly",
                    queryDone.await(1, TimeUnit.SECONDS));
            long unblockMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseNs);
            assertTrue("UDP receive() should unblock well before the 5s timeout (took " + unblockMs + "ms)",
                    unblockMs < 1000L);
            assertEquals("", resultRef.get());
            assertEquals(0, diag.activeDatagramSocketCount());

            // Post-release tracked query must abort immediately without opening a socket.
            long postNs = System.nanoTime();
            assertEquals("", diag.queryTrackedUdpDnsA("127.0.0.1", port, "example.com", 5000, null));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - postNs) < 500L);
            assertEquals(0, diag.activeDatagramSocketCount());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs) < 4000L);
        }
    }

    @Test
    public void untrackDatagramSocketIgnoresConcurrentCloseAndLeavesSetEmpty() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ProxyDiagnostics diag = new ProxyDiagnostics(pool, Runnable::run, new ProxyDiagnostics.ProbeBackend() {
            @Override public ProxyDiagnostics.ExitInfo queryDirectExit() { return null; }
            @Override public ProxyDiagnostics.ExitInfo queryProxyExit() { return null; }
            @Override public boolean isVpnConnected() { return false; }
            @Override public ProxyDiagnostics.SiteProbeResult probeSite(String n, String h, String u, String e, boolean p) { return null; }
        });

        DatagramSocket socket = new DatagramSocket();
        diag.trackDatagramSocket(socket);
        assertEquals(1, diag.activeDatagramSocketCount());
        diag.release();
        assertTrue("release() must close tracked DatagramSocket", socket.isClosed());
        assertEquals(0, diag.activeDatagramSocketCount());
        // Calling untrack concurrently/after release must not throw and must leave tracking empty.
        diag.untrackDatagramSocket(socket);
        assertEquals(0, diag.activeDatagramSocketCount());
    }

    private static byte[] buildDnsAResponse(int txId, boolean qrResponse, String domain, byte[] ipv4) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((txId >>> 8) & 0xFF);
        out.write(txId & 0xFF);
        out.write(qrResponse ? 0x81 : 0x01); // QR=1 or QR=0, RD=1
        out.write(0x80); // RA=1
        out.write(0x00); out.write(0x01); // QDCOUNT=1
        out.write(0x00); out.write(0x01); // ANCOUNT=1
        out.write(0x00); out.write(0x00); // NSCOUNT=0
        out.write(0x00); out.write(0x00); // ARCOUNT=0
        for (String label : domain.split("\\.")) {
            byte[] lb = label.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.write(lb.length);
            out.write(lb, 0, lb.length);
        }
        out.write(0x00);
        out.write(0x00); out.write(0x01); // QTYPE=A
        out.write(0x00); out.write(0x01); // QCLASS=IN
        // Answer using compression pointer to offset 12 (0xC00C)
        out.write(0xC0); out.write(0x0C);
        out.write(0x00); out.write(0x01); // TYPE=A
        out.write(0x00); out.write(0x01); // CLASS=IN
        out.write(0x00); out.write(0x00); out.write(0x00); out.write(0x3C); // TTL=60
        out.write(0x00); out.write(0x04); // RDLENGTH=4
        out.write(ipv4, 0, 4);
        return out.toByteArray();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
