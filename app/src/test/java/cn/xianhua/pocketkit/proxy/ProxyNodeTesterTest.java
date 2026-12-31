package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 regression tests for async probe teardown, session-guarded
 * temp probe cleanup, generation-gated completion delivery, AtomicLong progress
 * throttling, pre-timed physical DNS resolution, and per-node probe modes.
 */
public final class ProxyNodeTesterTest {

    @Test
    public void cancelAndReleaseOffloadTempProbeTeardownWithoutBlockingCaller() throws Exception {
        ExecutorService coord = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-coord");
            t.setDaemon(true);
            return t;
        });
        ExecutorService cleanup = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-cleanup");
            t.setDaemon(true);
            return t;
        });

        CountDownLatch firstStopEntered = new CountDownLatch(1);
        CountDownLatch allowFirstStopFinish = new CountDownLatch(1);
        CountDownLatch secondStopDone = new CountDownLatch(1);
        AtomicReference<String> stopThreadName = new AtomicReference<>();
        AtomicInteger stopCalls = new AtomicInteger();

        ProxyNodeTester tester = new ProxyNodeTester(
                null,
                null,
                coord,
                cleanup,
                session -> {
                    int call = stopCalls.incrementAndGet();
                    stopThreadName.set(Thread.currentThread().getName());
                    if (call == 1) {
                        firstStopEntered.countDown();
                        try {
                            allowFirstStopFinish.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    } else {
                        secondStopDone.countDown();
                    }
                });

        try {
            PocketVpnService.ProbeSession s1 = new PocketVpnService.ProbeSession(
                    19091, "sec1", Collections.singletonMap("n1", "probe_0"));
            tester.trackActiveTempSessionForTest(s1);

            long t0 = System.nanoTime();
            tester.cancel();
            long cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertTrue("cancel() must return promptly without blocking on teardown (elapsed=" + cancelElapsedMs + "ms)",
                    cancelElapsedMs < 100L);
            assertTrue("teardown must run asynchronously on cleanup executor",
                    firstStopEntered.await(1, TimeUnit.SECONDS));
            assertEquals("test-cleanup", stopThreadName.get());

            PocketVpnService.ProbeSession s2 = new PocketVpnService.ProbeSession(
                    19092, "sec2", Collections.singletonMap("n2", "probe_0"));
            tester.trackActiveTempSessionForTest(s2);

            long t1 = System.nanoTime();
            tester.release();
            long releaseElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

            assertTrue("release() must return promptly without blocking on teardown (elapsed=" + releaseElapsedMs + "ms)",
                    releaseElapsedMs < 100L);

            allowFirstStopFinish.countDown();
            assertTrue("queued teardown submitted by release() must still execute to completion",
                    secondStopDone.await(1, TimeUnit.SECONDS));
            assertEquals(2, stopCalls.get());
        } finally {
            allowFirstStopFinish.countDown();
            coord.shutdownNow();
            cleanup.shutdownNow();
        }
    }

    @Test
    public void stopTempProbeSessionWithExpectedSessionIgnoresStaleToken() throws Exception {
        Field sessionField = PocketVpnService.class.getDeclaredField("tempProbeSession");
        sessionField.setAccessible(true);

        PocketVpnService.ProbeSession oldSession = new PocketVpnService.ProbeSession(
                19091, "old", Collections.singletonMap("a", "probe_0"));
        PocketVpnService.ProbeSession newSession = new PocketVpnService.ProbeSession(
                19092, "new", Collections.singletonMap("b", "probe_0"));

        try {
            sessionField.set(null, newSession);

            // Stale cleanup from an earlier canceled batch must not close the newer session
            PocketVpnService.stopTempProbeSession(oldSession);
            assertSame("stale stopTempProbeSession must preserve newer session",
                    newSession, sessionField.get(null));

            // Matching session token closes cleanly
            PocketVpnService.stopTempProbeSession(newSession);
            assertNull("matching stopTempProbeSession must clear tempProbeSession",
                    sessionField.get(null));
        } finally {
            sessionField.set(null, null);
        }
    }

    @Test
    public void shouldDeliverCompletionGatesSupersededAndReleasedBatches() {
        assertTrue("active batch completion should be delivered",
                ProxyNodeTester.shouldDeliverCompletion(1, 1, false));
        assertTrue("explicitly canceled batch with no newer batch should still deliver",
                ProxyNodeTester.shouldDeliverCompletion(2, 2, false));
        assertFalse("superseded batch must suppress onCompleted",
                ProxyNodeTester.shouldDeliverCompletion(1, 2, false));
        assertFalse("released tester must suppress onCompleted",
                ProxyNodeTester.shouldDeliverCompletion(2, 2, true));
    }

    @Test
    public void tryAcquireProgressSlotIsThreadSafeAcrossConcurrentWorkers() throws Exception {
        AtomicLong lastUiMs = new AtomicLong(0L);
        int threads = 16;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(threads);
        AtomicInteger winners = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        startGate.await(2, TimeUnit.SECONDS);
                        if (ProxyNodeTester.tryAcquireProgressSlot(lastUiMs, 1000L, 120L, false)) {
                            winners.incrementAndGet();
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneGate.countDown();
                    }
                });
            }
            startGate.countDown();
            assertTrue(doneGate.await(3, TimeUnit.SECONDS));
            assertEquals("exactly one worker should win the throttle slot at t=1000ms", 1, winners.get());
            assertEquals(1000L, lastUiMs.get());

            assertFalse("within 120ms window should be throttled",
                    ProxyNodeTester.tryAcquireProgressSlot(lastUiMs, 1080L, 120L, false));
            assertTrue("after 120ms window should acquire slot",
                    ProxyNodeTester.tryAcquireProgressSlot(lastUiMs, 1120L, 120L, false));
            assertEquals(1120L, lastUiMs.get());
            assertTrue("final progress update must always emit even inside throttle window",
                    ProxyNodeTester.tryAcquireProgressSlot(lastUiMs, 1125L, 120L, true));
            assertEquals(1125L, lastUiMs.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void sourceContractsForAsyncTeardownDnsResolutionAndPerNodeModes() throws Exception {
        String testerSource = readSource("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyNodeTester.java");

        // 1. cancel() must not call synchronous PocketVpnService.stopTempProbeSession()
        int cancelStart = testerSource.indexOf("public void cancel()");
        int releaseStart = testerSource.indexOf("public void release()", cancelStart);
        assertTrue("cancel() should exist", cancelStart >= 0 && releaseStart > cancelStart);
        String cancelBody = testerSource.substring(cancelStart, releaseStart);
        assertFalse("cancel() must not call PocketVpnService.stopTempProbeSession() synchronously",
                cancelBody.contains("PocketVpnService.stopTempProbeSession("));
        assertTrue("cancel() must submit async cleanup",
                cancelBody.contains("submitTempProbeCleanup("));

        // 2. executeBatch() must use AtomicLong (not long[] lastUiMs) and gate onCompleted
        int batchStart = testerSource.indexOf("private void executeBatch(");
        int probeSingleStart = testerSource.indexOf("private ProbeOutcome probeSingle(", batchStart);
        assertTrue("executeBatch() should exist", batchStart >= 0 && probeSingleStart > batchStart);
        String batchBody = testerSource.substring(batchStart, probeSingleStart);
        assertFalse("executeBatch must not use unsynchronized long[] lastUiMs",
                batchBody.contains("long[] lastUiMs"));
        assertTrue("executeBatch must use AtomicLong lastUiMs",
                batchBody.contains("AtomicLong lastUiMs"));
        assertTrue("executeBatch must gate onCompleted with shouldDeliverCompletion",
                batchBody.contains("shouldDeliverCompletion("));
        assertTrue("executeBatch must persist per-node modes via updateNodeDelaysByKey",
                batchBody.contains("updateNodeDelaysByKey(results, resultModes, modeLabel)"));

        // 3. probePhysicalTcp() must resolve DNS via physicalNet.getByName(host) before t0
        int tcpStart = testerSource.indexOf("private int probePhysicalTcp(");
        int tcpEnd = testerSource.indexOf("public static Network findPhysicalDirectNetwork(", tcpStart);
        assertTrue("probePhysicalTcp() should exist", tcpStart >= 0 && tcpEnd > tcpStart);
        String tcpBody = testerSource.substring(tcpStart, tcpEnd);
        int resolveIdx = tcpBody.indexOf("physicalNet.getByName(host)");
        int fallbackResolveIdx = tcpBody.indexOf("InetAddress.getByName(host)");
        int t0Idx = tcpBody.indexOf("long t0 = SystemClock.elapsedRealtime();");
        int connectIdx = tcpBody.indexOf("new InetSocketAddress(addr, port)");
        assertTrue("probePhysicalTcp must resolve host via physicalNet.getByName(host)", resolveIdx >= 0);
        assertTrue("probePhysicalTcp must fall back to InetAddress.getByName(host)", fallbackResolveIdx >= 0);
        assertTrue("DNS resolution must precede t0 timer", resolveIdx < t0Idx && fallbackResolveIdx < t0Idx);
        assertTrue("socket.connect must use resolved InetAddress after t0", connectIdx > t0Idx);

        // 4. ProxyActivity.effectiveDelayMode() must use liveProbeModes and bindNodeRow must show modeTag
        String activitySource = readSource("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyActivity.java");
        int effStart = activitySource.indexOf("private String effectiveDelayMode(");
        int effEnd = activitySource.indexOf("private void renderNodes()", effStart);
        assertTrue("effectiveDelayMode() should exist", effStart >= 0 && effEnd > effStart);
        String effBody = activitySource.substring(effStart, effEnd);
        assertTrue("effectiveDelayMode must read per-node liveProbeModes",
                effBody.contains("liveProbeModes.get("));

        // 5. ProbeOutcome carries per-node mode
        ProxyNodeTester.ProbeOutcome httpOutcome = new ProxyNodeTester.ProbeOutcome(42, -1, ProxyNodeTester.MODE_HTTP204);
        ProxyNodeTester.ProbeOutcome tcpOutcome = new ProxyNodeTester.ProbeOutcome(18, 2, ProxyNodeTester.MODE_TCP);
        assertNotNull(httpOutcome.toMetric());
        assertEquals(ProxyNodeTester.MODE_HTTP204, httpOutcome.mode);
        assertEquals(ProxyNodeTester.MODE_TCP, tcpOutcome.mode);
        assertEquals(18, tcpOutcome.toMetric()[0]);
        assertEquals(2, tcpOutcome.toMetric()[1]);
    }

    @Test
    public void cancelSignalsActiveTempProbeTokenWithoutAffectingNewerBatchToken() {
        ExecutorService coord = Executors.newSingleThreadExecutor();
        ExecutorService cleanup = Executors.newSingleThreadExecutor();
        ProxyNodeTester tester = new ProxyNodeTester(null, null, coord, cleanup, session -> { });
        try {
            AtomicBoolean firstToken = new AtomicBoolean(false);
            tester.trackActiveTempProbeCancelForTest(firstToken);
            tester.cancel();
            assertTrue("cancel() must immediately set the active temp probe cancellation token", firstToken.get());

            AtomicBoolean secondToken = new AtomicBoolean(false);
            tester.trackActiveTempProbeCancelForTest(secondToken);
            assertFalse("prior cancel() must not pre-cancel a newer batch token", secondToken.get());

            tester.cancel();
            assertTrue("subsequent cancel() must cancel the newer batch token", secondToken.get());
        } finally {
            coord.shutdownNow();
            cleanup.shutdownNow();
        }
    }

    private static String readSource(String relativeFromRepoRoot) throws Exception {
        Path rel = Path.of(relativeFromRepoRoot);
        Path file = Files.isRegularFile(rel)
                ? rel
                : Path.of(relativeFromRepoRoot.replaceFirst("^app/", ""));
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
