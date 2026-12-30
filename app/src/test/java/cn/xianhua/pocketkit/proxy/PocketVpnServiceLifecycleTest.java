package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cn.xianhua.pocketkit.proxy.PocketVpnService.StartCommandDecision;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Pure-Java 17 regression tests for PocketVpnService probe startup cleanup,
 * ACTION_START foreground promotion decisions, and bounded onDestroy teardown.
 */
public final class PocketVpnServiceLifecycleTest {

    private static final String ACTION_RELOAD = "cn.xianhua.pocketkit.proxy.RELOAD";

    public static void main(String[] args) throws Exception {
        PocketVpnServiceLifecycleTest test = new PocketVpnServiceLifecycleTest();
        test.probeHandlesAssignedBeforeStartupAndCleanedOnError();
        test.actionStartAlwaysPromotesForegroundBeforeEarlyReturn();
        test.nonStartActionsRespectLifecycleGuards();
        test.onStartCommandSourcePromotesBeforeEarlyReturnsAndClearsPendingOnError();
        test.shutdownWorkerCompletesNormallyWithoutFallback();
        test.shutdownWorkerRunsFallbackOnTimeout();
        test.shutdownWorkerRunsFallbackOnRejectedExecution();
        test.shutdownWorkerRestoresInterruptFlagAndRunsFallback();
        test.onDestroySourceUsesBoundedWaitAndFallbackCleanup();
        test.shouldReloadForRuleModeDetectsRuleAndAdsChanges();
        test.switchModeOrReloadAndCandidateAcceptedHonorRuleFingerprintAndDnsFilter();
        System.out.println("PocketVpnServiceLifecycleTest PASS");
    }

    @Test
    public void probeHandlesAssignedBeforeStartupAndCleanedOnError() throws Exception {
        String source = readServiceSource();
        int methodStart = source.indexOf("public static ProbeSession startTempProbeSession(");
        int methodEnd = source.indexOf("public static void stopTempProbeSession()", methodStart);
        assertTrue("startTempProbeSession method should exist", methodStart >= 0 && methodEnd > methodStart);
        String body = source.substring(methodStart, methodEnd);

        int assignPlatform = body.indexOf("tempProbePlatform = headless;");
        int assignCore = body.indexOf("tempProbeCore = server;");
        int serverStart = body.indexOf("server.start();");
        int startOrReload = body.indexOf("server.startOrReloadService(");
        int catchCleanup = body.indexOf("stopTempProbeSessionLocked();", startOrReload);

        assertTrue("tempProbePlatform must be assigned in startTempProbeSession", assignPlatform >= 0);
        assertTrue("tempProbeCore must be assigned in startTempProbeSession", assignCore >= 0);
        assertTrue("server.start() must be called", serverStart >= 0);
        assertTrue("server.startOrReloadService() must be called", startOrReload >= 0);
        assertTrue("stopTempProbeSessionLocked() must run in catch block", catchCleanup > startOrReload);

        assertTrue("tempProbePlatform must be assigned before server.start()", assignPlatform < serverStart);
        assertTrue("tempProbeCore must be assigned before server.start()", assignCore < serverStart);
        assertTrue("server.start() must precede server.startOrReloadService()", serverStart < startOrReload);
    }

    @Test
    public void actionStartAlwaysPromotesForegroundBeforeEarlyReturn() {
        assertEquals(
                StartCommandDecision.PROMOTE_AND_STOP_SELF,
                PocketVpnService.decideStartCommand(PocketVpnService.ACTION_START, true, false, false, false));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_STOP_SELF,
                PocketVpnService.decideStartCommand(PocketVpnService.ACTION_START, true, true, true, true));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_DEFER_RESTART,
                PocketVpnService.decideStartCommand(PocketVpnService.ACTION_START, false, true, false, false));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_IGNORE,
                PocketVpnService.decideStartCommand(PocketVpnService.ACTION_START, false, false, true, false));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_IGNORE,
                PocketVpnService.decideStartCommand(PocketVpnService.ACTION_START, false, false, false, true));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_START,
                PocketVpnService.decideStartCommand(PocketVpnService.ACTION_START, false, false, false, false));
    }

    @Test
    public void nonStartActionsRespectLifecycleGuards() {
        assertEquals(
                StartCommandDecision.STOP,
                PocketVpnService.decideStartCommand(PocketVpnService.ACTION_STOP, false, false, true, false));
        assertEquals(
                StartCommandDecision.STOP,
                PocketVpnService.decideStartCommand(null, false, false, false, false));
        assertEquals(
                StartCommandDecision.IGNORE,
                PocketVpnService.decideStartCommand(ACTION_RELOAD, true, false, false, false));
        assertEquals(
                StartCommandDecision.IGNORE,
                PocketVpnService.decideStartCommand(ACTION_RELOAD, false, true, false, false));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_START,
                PocketVpnService.decideStartCommand(ACTION_RELOAD, false, false, true, false));
        assertEquals(
                StartCommandDecision.IGNORE,
                PocketVpnService.decideStartCommand("cn.xianhua.pocketkit.proxy.UNKNOWN", false, false, false, false));
    }

    @Test
    public void onStartCommandSourcePromotesBeforeEarlyReturnsAndClearsPendingOnError() throws Exception {
        String source = readServiceSource();

        int helperStart = source.indexOf("private boolean promoteToForeground(");
        int onStart = source.indexOf("@Override public int onStartCommand(");
        assertTrue("promoteToForeground helper should exist", helperStart >= 0 && onStart > helperStart);
        String helperBody = source.substring(helperStart, onStart);
        assertTrue("helper must use FOREGROUND_SERVICE_TYPE_SPECIAL_USE on API 34+",
                helperBody.contains("Build.VERSION.SDK_INT >= 34")
                        && helperBody.contains("FOREGROUND_SERVICE_TYPE_SPECIAL_USE"));
        assertTrue("helper must clear pendingRestartAction and call fail on RuntimeException",
                helperBody.contains("catch (RuntimeException")
                        && helperBody.contains("pendingRestartAction = null;")
                        && helperBody.contains("fail("));

        int onStartEnd = source.indexOf("private void startCore(", onStart);
        String onStartBody = source.substring(onStart, onStartEnd);
        int promoteIdx = onStartBody.indexOf("promoteToForeground(");
        int stopSelfIdx = onStartBody.indexOf("PROMOTE_AND_STOP_SELF");
        int deferIdx = onStartBody.indexOf("PROMOTE_AND_DEFER_RESTART");
        int ignoreIdx = onStartBody.indexOf("if (decision == StartCommandDecision.PROMOTE_AND_IGNORE)");

        assertTrue("onStartCommand must call promoteToForeground", promoteIdx >= 0);
        assertTrue("promoteToForeground must run before destroyed stopSelf branch", promoteIdx < stopSelfIdx);
        assertTrue("promoteToForeground must run before stopping defer branch", promoteIdx < deferIdx);
        assertTrue("promoteToForeground must run before running/connecting ignore branch", promoteIdx < ignoreIdx);
        assertTrue("destroyed branch must remove foreground notification and stopSelf(startId)",
                onStartBody.contains("stopForeground(STOP_FOREGROUND_REMOVE);")
                        && onStartBody.contains("stopSelf(startId);"));
    }

    @Test
    public void shutdownWorkerCompletesNormallyWithoutFallback() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean fallback = new AtomicBoolean();

        boolean terminated = PocketVpnService.shutdownWorkerAndAwait(
                executor,
                () -> closed.set(true),
                1_000L,
                () -> fallback.set(true));

        assertTrue("fast close task should complete before timeout", terminated);
        assertTrue("close task must have completed", closed.get());
        assertFalse("fallback cleanup should not run when worker terminates cleanly", fallback.get());
        assertTrue("executor should be shut down", executor.isShutdown());
    }

    @Test
    public void shutdownWorkerRunsFallbackOnTimeout() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch releaseTask = new CountDownLatch(1);
        AtomicInteger fallbackCount = new AtomicInteger();

        long startNs = System.nanoTime();
        try {
            boolean terminated = PocketVpnService.shutdownWorkerAndAwait(
                    executor,
                    () -> {
                        taskStarted.countDown();
                        try {
                            releaseTask.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    },
                    60L,
                    fallbackCount::incrementAndGet);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

            assertFalse("blocked worker should time out", terminated);
            assertEquals("fallback cleanup must run once on timeout", 1, fallbackCount.get());
            assertTrue("timeout should stay bounded", elapsedMs < 1_000L);
            assertTrue("close task should have started", taskStarted.await(1, TimeUnit.SECONDS));
        } finally {
            releaseTask.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void shutdownWorkerRunsFallbackOnRejectedExecution() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        AtomicInteger fallbackCount = new AtomicInteger();

        boolean terminated = PocketVpnService.shutdownWorkerAndAwait(
                executor,
                () -> { },
                200L,
                fallbackCount::incrementAndGet);

        assertFalse("rejected execution should report not terminated", terminated);
        assertEquals("fallback cleanup must run when worker rejects task", 1, fallbackCount.get());
    }

    @Test
    public void shutdownWorkerRestoresInterruptFlagAndRunsFallback() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch releaseTask = new CountDownLatch(1);
        AtomicInteger fallbackCount = new AtomicInteger();
        AtomicBoolean terminatedResult = new AtomicBoolean(true);
        AtomicBoolean interruptRestored = new AtomicBoolean(false);

        Thread caller = new Thread(() -> {
            boolean terminated = PocketVpnService.shutdownWorkerAndAwait(
                    executor,
                    () -> {
                        try {
                            releaseTask.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    },
                    2_000L,
                    fallbackCount::incrementAndGet);
            terminatedResult.set(terminated);
            interruptRestored.set(Thread.currentThread().isInterrupted());
        });

        try {
            caller.start();
            Thread.sleep(50L);
            caller.interrupt();
            caller.join(1_000L);

            assertFalse("caller thread should finish promptly on interrupt", caller.isAlive());
            assertFalse("interrupted await should return false", terminatedResult.get());
            assertTrue("interrupt flag must be restored after InterruptedException", interruptRestored.get());
            assertEquals("fallback cleanup must run on interrupt", 1, fallbackCount.get());
        } finally {
            releaseTask.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void onDestroySourceUsesBoundedWaitAndFallbackCleanup() throws Exception {
        assertEquals("onDestroy timeout must be capped at 2 seconds", 2_000L, PocketVpnService.DESTROY_WAIT_TIMEOUT_MS);
        String source = readServiceSource();
        int destroyStart = source.indexOf("@Override public void onDestroy()");
        int destroyEnd = source.indexOf("private Notification notification(", destroyStart);
        assertTrue("onDestroy method should exist", destroyStart >= 0 && destroyEnd > destroyStart);
        String destroyBody = source.substring(destroyStart, destroyEnd);

        assertTrue("onDestroy must delegate to shutdownWorkerAndAwait",
                destroyBody.contains("shutdownWorkerAndAwait(")
                        && destroyBody.contains("DESTROY_WAIT_TIMEOUT_MS"));
        assertTrue("onDestroy fallback must close TUN and platform",
                destroyBody.contains("closeTun();") && destroyBody.contains("platform.close();"));
        assertTrue("onDestroy must transition ProxyState to DISCONNECTED when serviceEpoch matches",
                destroyBody.contains("if (serviceEpoch == SERVICE_EPOCH.get())")
                        && destroyBody.contains("ProxyState.get().setStatus(ProxyState.Status.DISCONNECTED);"));
    }

    @Test
    public void shouldReloadForRuleModeDetectsRuleAndAdsChanges() {
        assertFalse("Global mode should not trigger rule reload even when rules changed",
                PocketVpnService.shouldReloadForRuleMode(
                        ProxyState.Mode.GLOBAL, "cloud:v1", "ads1", "cloud:v2", "ads2"));
        assertFalse("Direct mode should not trigger rule reload even when rules changed",
                PocketVpnService.shouldReloadForRuleMode(
                        ProxyState.Mode.DIRECT, "cloud:v1", "ads1", "cloud:v2", "ads2"));
        assertFalse("Rule mode with identical fingerprints should keep Clash API hot-switch",
                PocketVpnService.shouldReloadForRuleMode(
                        ProxyState.Mode.RULE, "cloud:v1", "ads1", "cloud:v1", "ads1"));
        assertTrue("Rule mode with updated core rules must trigger reload",
                PocketVpnService.shouldReloadForRuleMode(
                        ProxyState.Mode.RULE, "cloud:v1", "ads1", "cloud:v2", "ads1"));
        assertTrue("Rule mode with updated ads .srs hash must trigger reload",
                PocketVpnService.shouldReloadForRuleMode(
                        ProxyState.Mode.RULE, "cloud:v1", "", "cloud:v1", "ads2"));
        assertTrue("Rule mode switching from built-in to cloud must trigger reload",
                PocketVpnService.shouldReloadForRuleMode(
                        ProxyState.Mode.RULE, "builtin:m1", "", "cloud:v1", ""));
    }

    @Test
    public void switchModeOrReloadAndCandidateAcceptedHonorRuleFingerprintAndDnsFilter() throws Exception {
        String source = readServiceSource();

        int switchStart = source.indexOf("public static void switchModeOrReload(");
        int switchEnd = source.indexOf("public static void switchNodeOrReload(", switchStart);
        assertTrue("switchModeOrReload should exist", switchStart >= 0 && switchEnd > switchStart);
        String switchBody = source.substring(switchStart, switchEnd);
        int staleCheck = switchBody.indexOf("isRuleFingerprintStale(");
        int clashPatch = switchBody.indexOf("clashApiRequest(");
        assertTrue("switchModeOrReload must check rule fingerprint staleness before Clash API PATCH",
                staleCheck >= 0 && clashPatch > staleCheck);

        int candStart = source.indexOf("public static boolean candidateAccepted(");
        int candEnd = source.indexOf("@Override public void onCreate()", candStart);
        assertTrue("candidateAccepted should exist", candStart >= 0 && candEnd > candStart);
        String candBody = source.substring(candStart, candEnd);
        assertTrue("candidateAccepted must support DnsFilterOptions and pass it to ProxyConfig",
                candBody.contains("ProxyRules.DnsFilterOptions")
                        && candBody.contains("buildRuntimeConfigWithPool(")
                        && candBody.contains("Libbox.checkConfig("));
    }

    private static String readServiceSource() throws Exception {
        Path rel = Path.of("app/src/main/java/cn/xianhua/pocketkit/proxy/PocketVpnService.java");
        Path file = Files.isRegularFile(rel) ? rel : Path.of("src/main/java/cn/xianhua/pocketkit/proxy/PocketVpnService.java");
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
