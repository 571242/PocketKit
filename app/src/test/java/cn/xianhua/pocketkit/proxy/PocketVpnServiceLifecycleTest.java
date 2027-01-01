package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.net.VpnService;
import android.os.PowerManager;
import cn.xianhua.pocketkit.proxy.PocketVpnService.PowerTransition;
import cn.xianhua.pocketkit.proxy.PocketVpnService.StartCommandDecision;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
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
        test.alwaysOnVpnServiceInterfaceTreatedAsStartAction();
        test.filterValidOutboundsIsolatesBadNodesInLogarithmicChecks();
        test.filterValidOutboundsStopsImmediatelyWhenCancelled();
        test.activeStateFieldsAreVolatileAndHotReloadReadsLiveSessionOnWorker();
        test.fallbackValidationUsesBasePreCheckAndCancellation();
        test.powerTransitionStateMachineDeduplicatesAndRespectsLifecycle();
        test.notificationPrePostGatingRespectsInteractivePausedThrottleAndDiff();
        test.powerReceiverCorePausedAndWakeupGatingContractsHold();
        test.tempProbeValidationCancelsPromptlyWithoutBlockingCoreLock();
        test.overlappingTempProbeBatchesUseIsolatedCancelTokens();
        test.startTempProbeSessionValidatesOutsideCoreLockAndStartCoreCancelsBeforeLock();
        test.stableNodeTagIsDeterministicAcrossListReordersAndAsciiSafe();
        test.resolveUniqueNodeTagResolvesCollisionsAndAvoidsReservedTags();
        test.syncClashApiStateAfterStartSendsModeAndProxyWithBoundedRetry();
        test.syncClashApiStateAfterStartAbortsImmediatelyWhenCancelled();
        test.syncClashApiStateAfterStartSendsLoopbackHttpRequests();
        test.startCoreLockedUsesStableTagsTracksEffectiveSelectedAndSyncsClashApi();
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

    @Test
    public void alwaysOnVpnServiceInterfaceTreatedAsStartAction() {
        String alwaysOnAction = VpnService.SERVICE_INTERFACE;
        assertEquals("android.net.VpnService", alwaysOnAction);
        assertEquals(
                StartCommandDecision.PROMOTE_AND_STOP_SELF,
                PocketVpnService.decideStartCommand(alwaysOnAction, true, false, false, false));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_DEFER_RESTART,
                PocketVpnService.decideStartCommand(alwaysOnAction, false, true, false, false));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_IGNORE,
                PocketVpnService.decideStartCommand(alwaysOnAction, false, false, true, false));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_IGNORE,
                PocketVpnService.decideStartCommand(alwaysOnAction, false, false, false, true));
        assertEquals(
                StartCommandDecision.PROMOTE_AND_START,
                PocketVpnService.decideStartCommand(alwaysOnAction, false, false, false, false));
    }

    @Test
    public void filterValidOutboundsIsolatesBadNodesInLogarithmicChecks() {
        Map<String, String> allNodes = new LinkedHashMap<>();
        for (int i = 0; i < 120; i++) {
            allNodes.put("node_" + i, "{\"id\":" + i + "}");
        }

        // Single bad node out of 120 should be isolated in O(log N) checks (~15 checks, far below 120).
        AtomicInteger checks = new AtomicInteger();
        Map<String, String> filtered = PocketVpnService.filterValidOutbounds(
                allNodes,
                batch -> {
                    checks.incrementAndGet();
                    return !batch.containsKey("node_87");
                },
                () -> false);
        assertEquals("119 valid nodes should remain", 119, filtered.size());
        assertFalse("bad node must be excluded", filtered.containsKey("node_87"));
        assertTrue("binary split must run in O(log N) checks, got " + checks.get(), checks.get() <= 16);

        // Order preservation check.
        List<String> expectedOrder = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            if (i != 87) expectedOrder.add("node_" + i);
        }
        assertEquals("insertion order must be preserved", expectedOrder, new ArrayList<>(filtered.keySet()));

        // All valid fast path: 1 check.
        AtomicInteger allValidChecks = new AtomicInteger();
        Map<String, String> allValid = PocketVpnService.filterValidOutbounds(
                allNodes,
                batch -> {
                    allValidChecks.incrementAndGet();
                    return true;
                },
                () -> false);
        assertEquals(120, allValid.size());
        assertEquals("all-valid batch should complete in 1 check", 1, allValidChecks.get());

        // Multiple bad nodes (first, middle, last).
        Map<String, String> multiFiltered = PocketVpnService.filterValidOutbounds(
                allNodes,
                batch -> !batch.containsKey("node_0")
                        && !batch.containsKey("node_59")
                        && !batch.containsKey("node_119"),
                () -> false);
        assertEquals(117, multiFiltered.size());
        assertFalse(multiFiltered.containsKey("node_0"));
        assertFalse(multiFiltered.containsKey("node_59"));
        assertFalse(multiFiltered.containsKey("node_119"));

        // All bad nodes.
        Map<String, String> small = new LinkedHashMap<>();
        small.put("a", "{}");
        small.put("b", "{}");
        assertTrue("all bad nodes should yield empty map",
                PocketVpnService.filterValidOutbounds(small, batch -> false, () -> false).isEmpty());

        // Empty / null input.
        AtomicInteger emptyChecks = new AtomicInteger();
        assertTrue(PocketVpnService.filterValidOutbounds(null, batch -> {
            emptyChecks.incrementAndGet();
            return true;
        }, () -> false).isEmpty());
        assertTrue(PocketVpnService.filterValidOutbounds(new LinkedHashMap<>(), batch -> {
            emptyChecks.incrementAndGet();
            return true;
        }, () -> false).isEmpty());
        assertEquals(0, emptyChecks.get());
    }

    @Test
    public void filterValidOutboundsStopsImmediatelyWhenCancelled() {
        Map<String, String> nodes = new LinkedHashMap<>();
        for (int i = 0; i < 120; i++) {
            nodes.put("node_" + i, "{\"id\":" + i + "}");
        }

        // Pre-cancelled: zero validator calls.
        AtomicInteger preChecks = new AtomicInteger();
        Map<String, String> preResult = PocketVpnService.filterValidOutbounds(
                nodes,
                batch -> {
                    preChecks.incrementAndGet();
                    return true;
                },
                () -> true);
        assertTrue(preResult.isEmpty());
        assertEquals("pre-cancelled filter must perform 0 checks", 0, preChecks.get());

        // Cancelled mid-way: stops without exploring remaining splits.
        AtomicInteger midChecks = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        PocketVpnService.filterValidOutbounds(
                nodes,
                batch -> {
                    if (midChecks.incrementAndGet() >= 2) {
                        cancelled.set(true);
                    }
                    return false;
                },
                cancelled::get);
        assertEquals("cancelled filter must stop immediately after cancellation", 2, midChecks.get());
    }

    @Test
    public void activeStateFieldsAreVolatileAndHotReloadReadsLiveSessionOnWorker() throws Exception {
        assertTrue("activeMode must be volatile for cross-thread rollback visibility",
                Modifier.isVolatile(PocketVpnService.class.getDeclaredField("activeMode").getModifiers()));
        assertTrue("activeProxy must be volatile for cross-thread rollback visibility",
                Modifier.isVolatile(PocketVpnService.class.getDeclaredField("activeProxy").getModifiers()));

        String source = readServiceSource();

        int modeStart = source.indexOf("public static void switchModeOrReload(");
        int nodeStart = source.indexOf("public static void switchNodeOrReload(", modeStart);
        int clashStart = source.indexOf("private static boolean clashApiRequest(", nodeStart);
        assertTrue("switchModeOrReload and switchNodeOrReload should exist",
                modeStart >= 0 && nodeStart > modeStart && clashStart > nodeStart);

        String modeBody = source.substring(modeStart, nodeStart);
        int modeWorkerExec = modeBody.indexOf("owner.worker.execute(");
        assertTrue("switchModeOrReload must queue work on owner.worker", modeWorkerExec > 0);
        String modeBeforeWorker = modeBody.substring(0, modeWorkerExec);
        String modeInsideWorker = modeBody.substring(modeWorkerExec);
        assertFalse("switchModeOrReload must not snapshot activeProbeSession before owner.worker.execute()",
                modeBeforeWorker.contains("activeProbeSession"));
        assertTrue("switchModeOrReload must read activeProbeSession under CORE_LOCK on owner.worker",
                modeInsideWorker.contains("synchronized (CORE_LOCK)")
                        && modeInsideWorker.contains("activeProbeSession"));

        String nodeBody = source.substring(nodeStart, clashStart);
        int nodeWorkerExec = nodeBody.indexOf("owner.worker.execute(");
        assertTrue("switchNodeOrReload must queue work on owner.worker", nodeWorkerExec > 0);
        String nodeBeforeWorker = nodeBody.substring(0, nodeWorkerExec);
        String nodeInsideWorker = nodeBody.substring(nodeWorkerExec);
        assertFalse("switchNodeOrReload must not snapshot activeProbeSession before owner.worker.execute()",
                nodeBeforeWorker.contains("activeProbeSession"));
        assertFalse("switchNodeOrReload must not resolve session.tagFor before owner.worker.execute()",
                nodeBeforeWorker.contains("tagFor("));
        assertTrue("switchNodeOrReload must read activeProbeSession under CORE_LOCK and resolve tagFor on owner.worker",
                nodeInsideWorker.contains("synchronized (CORE_LOCK)")
                        && nodeInsideWorker.contains("activeProbeSession")
                        && nodeInsideWorker.contains("session.tagFor("));
    }

    @Test
    public void fallbackValidationUsesBasePreCheckAndCancellation() throws Exception {
        String source = readServiceSource();

        int probeStart = source.indexOf("public static ProbeSession startTempProbeSession(");
        int probeEnd = source.indexOf("public static void stopTempProbeSession()", probeStart);
        assertTrue("startTempProbeSession should exist", probeStart >= 0 && probeEnd > probeStart);
        String probeBody = source.substring(probeStart, probeEnd);
        assertTrue("startTempProbeSession must pre-check base config with empty map",
                probeBody.contains("ProxyConfig.buildUrlTestConfig(Collections.emptyMap()"));
        assertTrue("startTempProbeSession must check interrupt and coreOwner.running cancellation",
                probeBody.contains("Thread.currentThread().isInterrupted()")
                        && probeBody.contains("coreOwner != null && coreOwner.running"));
        assertTrue("startTempProbeSession must delegate fallback filtering to filterValidOutbounds",
                probeBody.contains("filterValidOutbounds("));

        int coreStart = source.indexOf("private void startCoreLocked(");
        int coreEnd = source.indexOf("private static void initializeCore(", coreStart);
        assertTrue("startCoreLocked should exist", coreStart >= 0 && coreEnd > coreStart);
        String coreBody = source.substring(coreStart, coreEnd);
        assertTrue("startCoreLocked must pre-check base config with placeholder outbound via buildRuntimeConfigWithPool",
                coreBody.contains("ProxyConfig.buildRuntimeConfigWithPool(")
                        && coreBody.contains("PLACEHOLDER_OUTBOUND_JSON"));
        assertTrue("startCoreLocked must cancel fallback validation on generation mismatch",
                coreBody.contains("token != generation.get()"));
        assertTrue("startCoreLocked must delegate fallback filtering to filterValidOutbounds",
                coreBody.contains("filterValidOutbounds("));
    }

    @Test
    public void powerTransitionStateMachineDeduplicatesAndRespectsLifecycle() {
        // Ignored when not running, stopping, or destroyed.
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, true, false, false, false, false));
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, true, true, true, false, false));
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, true, true, false, true, false));
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                Intent.ACTION_SCREEN_ON, false, false, false, false, true));

        // Entering Doze pauses once and deduplicates repeated pause intents.
        assertEquals(PowerTransition.PAUSE, PocketVpnService.decidePowerTransition(
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, true, true, false, false, false));
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, true, true, false, false, true));

        // Exiting Doze wakes once and deduplicates repeated wake intents.
        assertEquals(PowerTransition.WAKE, PocketVpnService.decidePowerTransition(
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, false, true, false, false, true));
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, false, true, false, false, false));

        // Screen on wakes when paused and deduplicates when active.
        assertEquals(PowerTransition.WAKE, PocketVpnService.decidePowerTransition(
                Intent.ACTION_SCREEN_ON, false, true, false, false, true));
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                Intent.ACTION_SCREEN_ON, false, true, false, false, false));

        // Screen off does not immediately pause active background traffic.
        assertEquals(PowerTransition.NONE, PocketVpnService.decidePowerTransition(
                Intent.ACTION_SCREEN_OFF, false, true, false, false, false));
    }

    @Test
    public void notificationPrePostGatingRespectsInteractivePausedThrottleAndDiff() {
        assertFalse("non-interactive screen must suppress notification posts",
                PocketVpnService.shouldPostNotificationUpdate(false, false, 10_000L, 0L, "new", "old"));
        assertFalse("paused core must suppress notification posts",
                PocketVpnService.shouldPostNotificationUpdate(true, true, 10_000L, 0L, "new", "old"));
        assertFalse("unchanged text must suppress notification posts",
                PocketVpnService.shouldPostNotificationUpdate(true, false, 10_000L, 0L, "same", "same"));
        assertFalse("updates within 2s window must be throttled before main.post",
                PocketVpnService.shouldPostNotificationUpdate(true, false, 5_500L, 4_000L, "new", "old"));
        assertTrue("interactive update after >=2s with changed text must post",
                PocketVpnService.shouldPostNotificationUpdate(true, false, 6_000L, 4_000L, "new", "old"));
        assertTrue("first interactive update with lastPostMs=0 must post",
                PocketVpnService.shouldPostNotificationUpdate(true, false, 500L, 0L, "new", ""));
    }

    @Test
    public void powerReceiverCorePausedAndWakeupGatingContractsHold() throws Exception {
        assertTrue("corePaused must be volatile",
                Modifier.isVolatile(PocketVpnService.class.getDeclaredField("corePaused").getModifiers()));
        assertTrue("screenInteractive must be volatile",
                Modifier.isVolatile(PocketVpnService.class.getDeclaredField("screenInteractive").getModifiers()));

        String serviceSource = readServiceSource();

        // onCreate dynamic receiver registration with RECEIVER_NOT_EXPORTED on API 33+
        int onCreateStart = serviceSource.indexOf("@Override public void onCreate()");
        int onCreateEnd = serviceSource.indexOf("private boolean promoteToForeground(", onCreateStart);
        String onCreateBody = serviceSource.substring(onCreateStart, onCreateEnd);
        assertTrue("onCreate must register ACTION_SCREEN_OFF, ACTION_SCREEN_ON, ACTION_DEVICE_IDLE_MODE_CHANGED",
                onCreateBody.contains("Intent.ACTION_SCREEN_OFF")
                        && onCreateBody.contains("Intent.ACTION_SCREEN_ON")
                        && onCreateBody.contains("PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED")
                        && onCreateBody.contains("Context.RECEIVER_NOT_EXPORTED")
                        && onCreateBody.contains("Build.VERSION_CODES.TIRAMISU"));

        // onDestroy safe unregistration
        int onDestroyStart = serviceSource.indexOf("@Override public void onDestroy()");
        int onDestroyEnd = serviceSource.indexOf("private Notification notification(", onDestroyStart);
        String onDestroyBody = serviceSource.substring(onDestroyStart, onDestroyEnd);
        assertTrue("onDestroy must unregister powerStateReceiver inside IllegalArgumentException catch",
                onDestroyBody.contains("unregisterReceiver(powerStateReceiver)")
                        && onDestroyBody.contains("catch (IllegalArgumentException"));

        // closeCore resets corePaused
        int closeStart = serviceSource.indexOf("private void closeCore()");
        int closeEnd = serviceSource.indexOf("private void fail(", closeStart);
        String closeBody = serviceSource.substring(closeStart, closeEnd);
        assertTrue("closeCore must reset corePaused = false",
                closeBody.contains("corePaused = false;"));

        // handlePowerEvent serializes on worker under CORE_LOCK with full guards
        int powerStart = serviceSource.indexOf("private void handlePowerEvent(");
        int powerEnd = serviceSource.indexOf("private String formatNotificationText(", powerStart);
        String powerBody = serviceSource.substring(powerStart, powerEnd);
        assertTrue("handlePowerEvent must execute on worker under CORE_LOCK and invoke current.pause()/wake()",
                powerBody.contains("worker.execute(")
                        && powerBody.contains("synchronized (CORE_LOCK)")
                        && powerBody.contains("coreOwner != PocketVpnService.this")
                        && powerBody.contains("current.pause()")
                        && powerBody.contains("current.wake()")
                        && powerBody.contains("updateNotification(true)"));

        // startCoreLocked uses enabled nodes only
        int coreStart = serviceSource.indexOf("private void startCoreLocked(");
        int coreEnd = serviceSource.indexOf("private static void initializeCore(", coreStart);
        String coreBody = serviceSource.substring(coreStart, coreEnd);
        assertTrue("startCoreLocked must iterate profiles.getEnabledNodes()",
                coreBody.contains("profiles.getEnabledNodes()"));
        assertFalse("startCoreLocked must not iterate profiles.getNodes()",
                coreBody.contains("profiles.getNodes()"));

        // Option 1 UI/state source contracts
        String proxyStateSource = readProxySource("ProxyState.java");
        int emitStart = proxyStateSource.indexOf("private void emit(");
        int emitEnd = proxyStateSource.indexOf("public void addListener(", emitStart);
        assertTrue("ProxyState.emit must short-circuit when listeners.isEmpty()",
                proxyStateSource.substring(emitStart, emitEnd).contains("if (listeners.isEmpty()) return;"));

        String quickPanelSource = readProxySource("ProxyQuickPanel.java");
        assertTrue("ProxyQuickPanel must override onWindowVisibilityChanged to gate listener registration",
                quickPanelSource.contains("onWindowVisibilityChanged(int visibility)")
                        && quickPanelSource.contains("updateListenerRegistration()"));

        String activitySource = readProxySource("ProxyActivity.java");
        assertTrue("ProxyActivity must guard durationTicker and onStatusChanged with isStarted",
                activitySource.contains("private boolean isStarted;")
                        && activitySource.contains("isStarted = true;")
                        && activitySource.contains("isStarted = false;")
                        && activitySource.contains("if (!isStarted) return;"));
    }

    @Test
    public void tempProbeValidationCancelsPromptlyWithoutBlockingCoreLock() throws Exception {
        Map<String, String> nodes = new LinkedHashMap<>();
        for (int i = 0; i < 64; i++) {
            nodes.put("probe_" + i, "{\"id\":" + i + "}");
        }

        CountDownLatch validatorEntered = new CountDownLatch(1);
        CountDownLatch allowValidatorContinue = new CountDownLatch(1);
        CountDownLatch workerFinished = new CountDownLatch(1);
        AtomicInteger checks = new AtomicInteger();
        AtomicBoolean coreLockAcquiredDuringValidation = new AtomicBoolean(false);
        AtomicBoolean cancelToken = new AtomicBoolean(false);

        Thread probeThread = new Thread(() -> {
            try {
                PocketVpnService.filterTempProbeOutbounds(
                        nodes,
                        batch -> {
                            int count = checks.incrementAndGet();
                            if (count == 1) {
                                validatorEntered.countDown();
                                try {
                                    allowValidatorContinue.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            return false;
                        },
                        cancelToken);
            } finally {
                workerFinished.countDown();
            }
        });
        probeThread.start();

        try {
            assertTrue("validation should enter batch validator", validatorEntered.await(2, TimeUnit.SECONDS));

            // Verify CORE_LOCK is not held while filterTempProbeOutbounds is running.
            CountDownLatch lockAcquired = new CountDownLatch(1);
            Thread coreThread = new Thread(() -> PocketVpnService.runWithCoreLockForTest(() -> {
                coreLockAcquiredDuringValidation.set(true);
                lockAcquired.countDown();
            }));
            coreThread.start();
            assertTrue("CORE_LOCK must remain acquirable during temp probe validation",
                    lockAcquired.await(1, TimeUnit.SECONDS));
            assertTrue(coreLockAcquiredDuringValidation.get());

            // Simulate startCore() cancelling active temp probes before acquiring CORE_LOCK.
            PocketVpnService.cancelActiveTempProbes();
            assertTrue("cancelActiveTempProbes() must set the active batch token", cancelToken.get());
            allowValidatorContinue.countDown();

            assertTrue("cancelled temp probe validation must exit promptly",
                    workerFinished.await(2, TimeUnit.SECONDS));
            assertEquals("cancelled validation must not explore remaining binary splits", 1, checks.get());
        } finally {
            allowValidatorContinue.countDown();
            probeThread.join(2000);
        }
    }

    @Test
    public void overlappingTempProbeBatchesUseIsolatedCancelTokens() throws Exception {
        Map<String, String> nodes = new LinkedHashMap<>();
        for (int i = 0; i < 8; i++) {
            nodes.put("n_" + i, "{\"id\":" + i + "}");
        }

        AtomicBoolean batch1Token = new AtomicBoolean(false);
        AtomicBoolean batch2Token = new AtomicBoolean(false);
        CountDownLatch batch1Started = new CountDownLatch(1);
        CountDownLatch releaseBatch1 = new CountDownLatch(1);
        AtomicInteger batch1Checks = new AtomicInteger();

        Thread batch1 = new Thread(() -> PocketVpnService.filterTempProbeOutbounds(
                nodes,
                batch -> {
                    if (batch1Checks.incrementAndGet() == 1) {
                        batch1Started.countDown();
                        try {
                            releaseBatch1.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return false;
                },
                batch1Token));
        batch1.start();

        try {
            assertTrue(batch1Started.await(2, TimeUnit.SECONDS));

            // Cancelling batch 1's token must not affect batch 2's independent token.
            batch1Token.set(true);
            releaseBatch1.countDown();
            batch1.join(2000);
            assertEquals("batch 1 should abort immediately on its token", 1, batch1Checks.get());

            Map<String, String> batch2Result = PocketVpnService.filterTempProbeOutbounds(
                    nodes,
                    batch -> true,
                    batch2Token);
            assertEquals("batch 2 must complete unaffected by batch 1 cancellation", nodes.size(), batch2Result.size());
        } finally {
            releaseBatch1.countDown();
            batch1.join(2000);
        }
    }

    @Test
    public void startTempProbeSessionValidatesOutsideCoreLockAndStartCoreCancelsBeforeLock() throws Exception {
        assertTrue("coreOwner must be volatile for lock-free cancellation checks",
                Modifier.isVolatile(PocketVpnService.class.getDeclaredField("coreOwner").getModifiers()));

        String source = readServiceSource();

        int probeStart = source.indexOf("public static ProbeSession startTempProbeSession(");
        int probeEnd = source.indexOf("static void cancelActiveTempProbes()", probeStart);
        assertTrue("startTempProbeSession should exist", probeStart >= 0 && probeEnd > probeStart);
        String probeBody = source.substring(probeStart, probeEnd);

        int firstLock = probeBody.indexOf("synchronized (CORE_LOCK)");
        int filterIdx = probeBody.indexOf("filterValidOutbounds(");
        int secondLock = probeBody.indexOf("synchronized (CORE_LOCK)", filterIdx);
        int serverStart = probeBody.indexOf("server.start();", secondLock);

        assertTrue("startTempProbeSession must initialize under CORE_LOCK before validation",
                firstLock >= 0 && filterIdx > firstLock);
        assertTrue("startTempProbeSession must re-acquire CORE_LOCK after filterValidOutbounds before server.start()",
                secondLock > filterIdx && serverStart > secondLock);

        int startCoreStart = source.indexOf("private void startCore(");
        int startCoreEnd = source.indexOf("private void startCoreLocked(", startCoreStart);
        assertTrue("startCore should exist", startCoreStart >= 0 && startCoreEnd > startCoreStart);
        String startCoreBody = source.substring(startCoreStart, startCoreEnd);
        int cancelIdx = startCoreBody.indexOf("cancelActiveTempProbes();");
        int lockIdx = startCoreBody.indexOf("synchronized (CORE_LOCK)");
        assertTrue("startCore must cancel active temp probes before acquiring CORE_LOCK",
                cancelIdx >= 0 && lockIdx > cancelIdx);
    }

    @Test
    public void stableNodeTagIsDeterministicAcrossListReordersAndAsciiSafe() {
        List<ProxyProfileManager.Node> originalOrder = Arrays.asList(
                new ProxyProfileManager.Node("香港 01 🇭🇰", "trojan", "hk1.example.com", 443, "sub-a", "SubA", "{}", null),
                new ProxyProfileManager.Node("日本 02", "vless", "jp2.example.com", 443, "sub-a", "SubA", "{}", null),
                new ProxyProfileManager.Node("香港 01 🇭🇰", "trojan", "hk1-b.example.com", 443, "sub-b", "SubB", "{}", null));
        List<ProxyProfileManager.Node> reordered = Arrays.asList(
                originalOrder.get(2), originalOrder.get(0), originalOrder.get(1));

        Map<String, String> tagsFirst = new LinkedHashMap<>();
        Set<String> usedFirst = new HashSet<>();
        for (ProxyProfileManager.Node node : originalOrder) {
            String tag = PocketVpnService.allocateStableNodeTag(node.uniqueKey(), usedFirst);
            usedFirst.add(tag);
            tagsFirst.put(node.uniqueKey(), tag);
        }

        Map<String, String> tagsSecond = new LinkedHashMap<>();
        Set<String> usedSecond = new HashSet<>();
        for (ProxyProfileManager.Node node : reordered) {
            String tag = PocketVpnService.allocateStableNodeTag(node.uniqueKey(), usedSecond);
            usedSecond.add(tag);
            tagsSecond.put(node.uniqueKey(), tag);
        }

        assertEquals("reordered subscriptions must preserve identical uniqueKey -> tag mapping",
                tagsFirst, tagsSecond);
        assertEquals("same-name nodes in different subscriptions must get distinct tags",
                3, new HashSet<>(tagsFirst.values()).size());
        for (String tag : tagsFirst.values()) {
            assertTrue("tag must match node_<16 lowercase hex>: " + tag,
                    tag.matches("^node_[0-9a-f]{16}$"));
            assertFalse("tag must never be reserved: " + tag, PocketVpnService.isReservedOutboundTag(tag));
            assertFalse("direct".equals(tag));
            assertFalse("proxy".equals(tag));
            assertFalse(ProxyConfig.AUTO_SELECT_TAG.equals(tag));
        }
    }

    @Test
    public void resolveUniqueNodeTagResolvesCollisionsAndAvoidsReservedTags() {
        Set<String> used = new HashSet<>();
        String first = PocketVpnService.resolveUniqueNodeTag("node_0123456789abcdef", used);
        used.add(first);
        String second = PocketVpnService.resolveUniqueNodeTag("node_0123456789abcdef", used);
        used.add(second);
        String third = PocketVpnService.resolveUniqueNodeTag("node_0123456789abcdef", used);

        assertEquals("node_0123456789abcdef", first);
        assertEquals("node_0123456789abcdef_2", second);
        assertEquals("node_0123456789abcdef_3", third);

        // Reserved and blank tags must be safely remapped away from direct/proxy/auto.
        for (String reserved : Arrays.asList("direct", "proxy", ProxyConfig.AUTO_SELECT_TAG, "", null)) {
            assertTrue("reserved tag should be detected: " + reserved,
                    PocketVpnService.isReservedOutboundTag(reserved));
            String safe = PocketVpnService.resolveUniqueNodeTag(reserved, Collections.emptySet());
            assertFalse("resolved tag must never be reserved: " + safe,
                    PocketVpnService.isReservedOutboundTag(safe));
            assertTrue("resolved tag must use node_ prefix: " + safe, safe.startsWith("node_"));
        }
    }

    @Test
    public void syncClashApiStateAfterStartSendsModeAndProxyWithBoundedRetry() {
        List<String> calls = new ArrayList<>();
        List<Long> sleeps = new ArrayList<>();
        AtomicInteger modeAttempts = new AtomicInteger();
        AtomicInteger proxyAttempts = new AtomicInteger();

        // Transient bind failures on initial attempts recover via bounded backoff.
        boolean ok = PocketVpnService.syncClashApiStateAfterStart(
                ProxyState.Mode.RULE,
                true,
                "node_a1b2c3d4e5f60718",
                () -> false,
                (method, path, body) -> {
                    calls.add(method + " " + path + " " + body);
                    if ("PATCH".equals(method) && "/configs".equals(path)) {
                        return modeAttempts.incrementAndGet() >= 3;
                    }
                    if ("PUT".equals(method) && "/proxies/proxy".equals(path)) {
                        return proxyAttempts.incrementAndGet() >= 2;
                    }
                    return false;
                },
                sleeps::add);

        assertTrue("sync should succeed once listener becomes ready", ok);
        assertEquals(3, modeAttempts.get());
        assertEquals(2, proxyAttempts.get());
        assertEquals(Arrays.asList(25L, 50L, 25L), sleeps);
        assertTrue(calls.get(0).equals("PATCH /configs {\"mode\":\"Rule\"}"));
        assertTrue(calls.get(calls.size() - 1).equals("PUT /proxies/proxy {\"name\":\"node_a1b2c3d4e5f60718\"}"));

        // Non-unified (bare direct) mode must only PATCH /configs and skip PUT /proxies/proxy.
        List<String> directCalls = new ArrayList<>();
        boolean directOk = PocketVpnService.syncClashApiStateAfterStart(
                ProxyState.Mode.DIRECT,
                false,
                null,
                () -> false,
                (method, path, body) -> {
                    directCalls.add(method + " " + path + " " + body);
                    return true;
                },
                ms -> { });
        assertTrue("bare direct sync should succeed with mode PATCH only", directOk);
        assertEquals(Collections.singletonList("PATCH /configs {\"mode\":\"Direct\"}"), directCalls);

        // Exhausted retries must return false cleanly without exceeding max attempts.
        AtomicInteger exhaustedAttempts = new AtomicInteger();
        List<Long> exhaustedSleeps = new ArrayList<>();
        boolean failed = PocketVpnService.syncClashApiStateAfterStart(
                ProxyState.Mode.GLOBAL,
                true,
                "node_a1b2c3d4e5f60718",
                () -> false,
                (method, path, body) -> {
                    exhaustedAttempts.incrementAndGet();
                    return false;
                },
                exhaustedSleeps::add);
        assertFalse("exhausted sync attempts must report failure", failed);
        assertEquals(PocketVpnService.CLASH_SYNC_MAX_ATTEMPTS, exhaustedAttempts.get());
        assertEquals(PocketVpnService.CLASH_SYNC_MAX_ATTEMPTS - 1, exhaustedSleeps.size());
    }

    @Test
    public void syncClashApiStateAfterStartAbortsImmediatelyWhenCancelled() {
        // Pre-cancelled: zero requests and zero sleeps.
        AtomicInteger preCalls = new AtomicInteger();
        boolean preResult = PocketVpnService.syncClashApiStateAfterStart(
                ProxyState.Mode.RULE,
                true,
                "node_a1b2c3d4e5f60718",
                () -> true,
                (method, path, body) -> {
                    preCalls.incrementAndGet();
                    return true;
                },
                ms -> preCalls.incrementAndGet());
        assertFalse(preResult);
        assertEquals("pre-cancelled sync must not send requests or sleep", 0, preCalls.get());

        // Cancelled mid-retry: stops immediately without sleeping or retrying further.
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger midCalls = new AtomicInteger();
        AtomicInteger midSleeps = new AtomicInteger();
        boolean midResult = PocketVpnService.syncClashApiStateAfterStart(
                ProxyState.Mode.RULE,
                true,
                "node_a1b2c3d4e5f60718",
                cancelled::get,
                (method, path, body) -> {
                    midCalls.incrementAndGet();
                    cancelled.set(true);
                    return false;
                },
                ms -> midSleeps.incrementAndGet());
        assertFalse(midResult);
        assertEquals(1, midCalls.get());
        assertEquals("cancelled sync must abort before backoff sleep", 0, midSleeps.get());
    }

    @Test
    public void syncClashApiStateAfterStartSendsLoopbackHttpRequests() throws Exception {
        String secret = "test-secret-token";
        String expectedTag = PocketVpnService.stableNodeTag("sub1::Tokyo-01");
        List<String> received = new CopyOnWriteArrayList<>();

        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(3000);
            int port = server.getLocalPort();
            Thread serverThread = new Thread(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(2000);
                        BufferedReader reader = new BufferedReader(
                                new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                        String requestLine = reader.readLine();
                        int contentLength = 0;
                        String authHeader = "";
                        String line;
                        while ((line = reader.readLine()) != null && !line.isEmpty()) {
                            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                                contentLength = Integer.parseInt(line.substring(15).trim());
                            } else if (line.regionMatches(true, 0, "Authorization:", 0, 14)) {
                                authHeader = line.substring(14).trim();
                            }
                        }
                        char[] bodyChars = new char[contentLength];
                        int read = 0;
                        while (read < contentLength) {
                            int n = reader.read(bodyChars, read, contentLength - read);
                            if (n < 0) break;
                            read += n;
                        }
                        received.add(requestLine + "|" + authHeader + "|" + new String(bodyChars, 0, read));
                        OutputStream out = client.getOutputStream();
                        out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });
            serverThread.start();

            boolean synced = PocketVpnService.syncClashApiStateAfterStart(
                    port, secret, ProxyState.Mode.RULE, true, expectedTag, () -> false);
            serverThread.join(3000);

            assertTrue("loopback Clash API sync should succeed against HTTP 204 server", synced);
            assertEquals(2, received.size());
            assertEquals("PATCH /configs HTTP/1.1|Bearer " + secret + "|{\"mode\":\"Rule\"}", received.get(0));
            assertEquals("PUT /proxies/proxy HTTP/1.1|Bearer " + secret + "|{\"name\":\"" + expectedTag + "\"}",
                    received.get(1));
        }
    }

    @Test
    public void startCoreLockedUsesStableTagsTracksEffectiveSelectedAndSyncsClashApi() throws Exception {
        String serviceSource = readServiceSource();
        int coreStart = serviceSource.indexOf("private void startCoreLocked(");
        int coreEnd = serviceSource.indexOf("private static void initializeCore(", coreStart);
        assertTrue("startCoreLocked should exist", coreStart >= 0 && coreEnd > coreStart);
        String coreBody = serviceSource.substring(coreStart, coreEnd);

        assertFalse("startCoreLocked must not use positional node_0..N tags",
                coreBody.contains("\"node_\" +"));
        assertTrue("startCoreLocked must assign deterministic tags via allocateStableNodeTag",
                coreBody.contains("allocateStableNodeTag("));
        assertTrue("startCoreLocked must track effectiveSelectedTag across primary and fallback paths",
                coreBody.contains("effectiveSelectedTag = selectedTag;")
                        && coreBody.contains("effectiveSelectedTag = filteredSelected;"));

        int reloadIdx = coreBody.indexOf("core.startOrReloadService(config, new OverrideOptions());");
        int syncIdx = coreBody.indexOf("syncClashApiStateAfterStart(", reloadIdx);
        int activeModeIdx = coreBody.indexOf("activeMode = requestedMode;", syncIdx);
        int tokenGuardIdx = coreBody.indexOf("if (token != generation.get()) { closeCore(); return; }", syncIdx);
        assertTrue("syncClashApiStateAfterStart must run after startOrReloadService and before activeMode update",
                reloadIdx >= 0 && syncIdx > reloadIdx && tokenGuardIdx > syncIdx && activeModeIdx > tokenGuardIdx);

        // ProxyConfig must preserve warm cache.db settings (store_dns and store_fakeip).
        String configSource = readProxySource("ProxyConfig.java");
        assertTrue("ProxyConfig must preserve cache_file.enabled, cache.db, store_dns, and store_fakeip",
                configSource.contains("cacheFile.put(\"enabled\", true);")
                        && configSource.contains("cacheFile.put(\"path\", \"cache.db\");")
                        && configSource.contains("cacheFile.put(\"store_dns\", true);")
                        && configSource.contains("cacheFile.put(\"store_fakeip\", true);"));
    }

    private static String readServiceSource() throws Exception {
        return readProxySource("PocketVpnService.java");
    }

    private static String readProxySource(String fileName) throws Exception {
        Path rel = Path.of("app/src/main/java/cn/xianhua/pocketkit/proxy/" + fileName);
        Path file = Files.isRegularFile(rel) ? rel : Path.of("src/main/java/cn/xianhua/pocketkit/proxy/" + fileName);
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
