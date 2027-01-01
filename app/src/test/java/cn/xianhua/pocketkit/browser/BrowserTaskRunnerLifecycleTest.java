package cn.xianhua.pocketkit.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * JVM unit tests for {@link BrowserTaskRunnerLifecycle}, covering WebView recreation
 * on recovery reloads, bounded backoff and slot release on WebView creation failures,
 * disposal during pending timers, and stale-WebView callback guards.
 */
public final class BrowserTaskRunnerLifecycleTest {

    private static final class FakeWebView {
        final int id;
        FakeWebView(int id) {
            this.id = id;
        }
        @Override public String toString() {
            return "wv#" + id;
        }
    }

    private static final class FakeRunnerHost implements BrowserTaskRunnerLifecycle.Host<FakeWebView> {
        int nextWebViewId = 1;
        final Queue<RuntimeException> createFailures = new ArrayDeque<>();
        boolean alwaysFailCreate;
        final List<String> events = new ArrayList<>();
        final List<Long> recoveryDelays = new ArrayList<>();
        boolean scheduledCyclePending;
        boolean loadTimeoutPending;
        boolean renderRecoveryPending;
        boolean startInitFailed;
        boolean recoveryExhausted;

        @Override public FakeWebView createWebView() {
            if (alwaysFailCreate) {
                events.add("createWebView:fail");
                throw new RuntimeException("MissingWebViewPackageException");
            }
            RuntimeException failure = createFailures.poll();
            if (failure != null) {
                events.add("createWebView:fail:" + failure.getMessage());
                throw failure;
            }
            FakeWebView wv = new FakeWebView(nextWebViewId++);
            events.add("createWebView:" + wv);
            return wv;
        }

        @Override public void destroyWebView(FakeWebView view) {
            events.add("destroyWebView:" + view);
        }

        @Override public void loadTargetUrl(FakeWebView view) {
            events.add("loadTargetUrl:" + view);
        }

        @Override public void executeScript(FakeWebView view, int cycleSeq) {
            events.add("executeScript:" + view + ":cycle=" + cycleSeq);
        }

        @Override public void cancelScheduledCycle() {
            scheduledCyclePending = false;
            events.add("cancelScheduledCycle");
        }

        @Override public void scheduleNextCycle() {
            scheduledCyclePending = true;
            events.add("scheduleNextCycle");
        }

        @Override public void cancelLoadTimeout() {
            loadTimeoutPending = false;
            events.add("cancelLoadTimeout");
        }

        @Override public void scheduleLoadTimeout() {
            loadTimeoutPending = true;
            events.add("scheduleLoadTimeout");
        }

        @Override public void cancelRenderRecovery() {
            renderRecoveryPending = false;
            events.add("cancelRenderRecovery");
        }

        @Override public void scheduleRenderRecovery(long delayMs) {
            renderRecoveryPending = true;
            recoveryDelays.add(delayMs);
            events.add("scheduleRenderRecovery:" + delayMs);
        }

        @Override public void onPageFinishedFlushCookies() {
            events.add("flushCookies");
        }

        @Override public void onLoadTimeout() {
            events.add("onLoadTimeout");
        }

        @Override public void onSslError() {
            events.add("onSslError");
        }

        @Override public void onMainFrameError(String description) {
            events.add("onMainFrameError:" + description);
        }

        @Override public void onRenderProcessGone(long recoveryDelayMs) {
            events.add("onRenderProcessGone:" + recoveryDelayMs);
        }

        @Override public void onWebViewInitFailedOnStart(RuntimeException error) {
            startInitFailed = true;
            events.add("onWebViewInitFailedOnStart:" + error.getMessage());
        }

        @Override public void onWebViewRecoveryRetryScheduled(
                int attempt, int maxAttempts, long delayMs, RuntimeException error) {
            events.add("onWebViewRecoveryRetryScheduled:" + attempt + "/" + maxAttempts + ":" + delayMs);
        }

        @Override public void onWebViewRecoveryExhausted(RuntimeException error) {
            recoveryExhausted = true;
            events.add("onWebViewRecoveryExhausted:" + error.getMessage());
        }
    }

    @Test public void reloadDuringRenderRecoveryRecreatesWebViewAndLoadsTarget() {
        FakeRunnerHost host = new FakeRunnerHost();
        BrowserTaskRunnerLifecycle<FakeWebView> lifecycle = new BrowserTaskRunnerLifecycle<>(host);

        assertTrue(lifecycle.start());
        FakeWebView firstView = lifecycle.currentView();
        assertNotNull(firstView);
        assertEquals(1, lifecycle.cycleSeq());

        // Renderer dies: WebView is destroyed, view becomes null, recovery delayed 5s.
        assertTrue(lifecycle.onRenderProcessGone(firstView));
        assertNull(lifecycle.currentView());
        assertTrue(host.renderRecoveryPending);
        assertFalse(lifecycle.isAwaitingFinish());

        // reloadNow runs during the 5-second recovery window.
        lifecycle.reloadNow();
        FakeWebView secondView = lifecycle.currentView();
        assertNotNull(secondView);
        assertNotSame(firstView, secondView);
        assertFalse(host.renderRecoveryPending);
        assertTrue(lifecycle.isAwaitingFinish());
        assertTrue(host.loadTimeoutPending);
        assertEquals(2, lifecycle.cycleSeq());
        assertTrue(host.events.contains("loadTargetUrl:" + secondView));

        // Page finishes on the recreated WebView and runs script.
        lifecycle.onPageFinished(secondView);
        assertTrue(lifecycle.isBootstrapped());
        assertFalse(lifecycle.isAwaitingFinish());
        assertFalse(host.loadTimeoutPending);
        assertTrue(host.events.contains("executeScript:" + secondView + ":cycle=2"));
    }

    @Test public void createWebViewFailureOnInitialStartDisposesAndStopsServiceCleanly() {
        FakeRunnerHost runnerHost = new FakeRunnerHost();
        runnerHost.createFailures.add(new RuntimeException("No WebView provider"));
        BrowserTaskRunnerLifecycle<FakeWebView> lifecycle = new BrowserTaskRunnerLifecycle<>(runnerHost);

        Set<String> activeRunners = new LinkedHashSet<>();
        List<String> routerEvents = new ArrayList<>();

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                false,
                BrowserTaskCommandRouter.ACTION_START_TASK,
                "task-1",
                new BrowserTaskCommandRouter.Host() {
                    @Override public boolean isStoreReady() { return true; }
                    @Override public boolean startInForeground() {
                        routerEvents.add("startInForeground");
                        return true;
                    }
                    @Override public boolean hasActiveRunners() { return !activeRunners.isEmpty(); }
                    @Override public void prepareWebViewAndLock() { routerEvents.add("prepareWebViewAndLock"); }
                    @Override public void startTask(String taskId) {
                        routerEvents.add("startTask:" + taskId);
                        if (lifecycle.start()) {
                            activeRunners.add(taskId);
                        }
                    }
                    @Override public void startEnabledTasks() { }
                    @Override public void stopTask(String taskId) { activeRunners.remove(taskId); }
                    @Override public void onForegroundStartBlocked(boolean stickyNullIntent) { }
                    @Override public void acquireWakeLock() { routerEvents.add("acquireWakeLock"); }
                    @Override public void publishState() { routerEvents.add("publishState"); }
                    @Override public void stopCleanly() {
                        routerEvents.add("stopCleanly");
                        activeRunners.clear();
                    }
                });

        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, result);
        assertTrue(activeRunners.isEmpty());
        assertTrue(lifecycle.isDisposed());
        assertTrue(runnerHost.startInitFailed);
        assertFalse(runnerHost.renderRecoveryPending);
        assertFalse(routerEvents.contains("acquireWakeLock"));
        assertTrue(routerEvents.contains("stopCleanly"));
    }

    @Test public void recoveryBackoffRetriesWithBoundedDelaysAndResetsAfterSuccess() {
        FakeRunnerHost host = new FakeRunnerHost();
        BrowserTaskRunnerLifecycle<FakeWebView> lifecycle = new BrowserTaskRunnerLifecycle<>(host);

        assertTrue(lifecycle.start());
        FakeWebView initialView = lifecycle.currentView();

        // Fail twice during recovery, then succeed on the third attempt.
        host.createFailures.add(new RuntimeException("provider updating 1"));
        host.createFailures.add(new RuntimeException("provider updating 2"));

        lifecycle.onRenderProcessGone(initialView);
        assertEquals(List.of(5_000L), host.recoveryDelays);

        // Attempt 1 fails -> schedules 5s backoff.
        lifecycle.onRenderRecoveryTimer();
        assertEquals(1, lifecycle.createFailureCount());
        assertNull(lifecycle.currentView());
        assertFalse(lifecycle.isDisposed());
        assertEquals(List.of(5_000L, 5_000L), host.recoveryDelays);

        // Attempt 2 fails -> schedules 10s backoff.
        lifecycle.onRenderRecoveryTimer();
        assertEquals(2, lifecycle.createFailureCount());
        assertNull(lifecycle.currentView());
        assertFalse(lifecycle.isDisposed());
        assertEquals(List.of(5_000L, 5_000L, 10_000L), host.recoveryDelays);

        // Attempt 3 succeeds -> resets failure count and loads target.
        lifecycle.onRenderRecoveryTimer();
        assertEquals(0, lifecycle.createFailureCount());
        assertNotNull(lifecycle.currentView());
        assertFalse(lifecycle.isDisposed());
        assertFalse(host.recoveryExhausted);
        assertTrue(lifecycle.isAwaitingFinish());
    }

    @Test public void exhaustedRecoveryRetriesDisposeRunnerAndReleaseSlot() {
        FakeRunnerHost host = new FakeRunnerHost();
        BrowserTaskRunnerLifecycle<FakeWebView> lifecycle = new BrowserTaskRunnerLifecycle<>(host);

        assertTrue(lifecycle.start());
        FakeWebView initialView = lifecycle.currentView();
        host.alwaysFailCreate = true;

        lifecycle.onRenderProcessGone(initialView);
        assertEquals(List.of(5_000L), host.recoveryDelays);

        // Failures 1, 2, 3 schedule 5s, 10s, 20s retries.
        lifecycle.onRenderRecoveryTimer();
        assertEquals(1, lifecycle.createFailureCount());
        assertFalse(lifecycle.isDisposed());

        lifecycle.onRenderRecoveryTimer();
        assertEquals(2, lifecycle.createFailureCount());
        assertFalse(lifecycle.isDisposed());

        lifecycle.onRenderRecoveryTimer();
        assertEquals(3, lifecycle.createFailureCount());
        assertFalse(lifecycle.isDisposed());
        assertEquals(List.of(5_000L, 5_000L, 10_000L, 20_000L), host.recoveryDelays);

        // Failure 4 exhausts retries -> runner disposed and host notified to release slot.
        lifecycle.onRenderRecoveryTimer();
        assertTrue(lifecycle.isDisposed());
        assertTrue(host.recoveryExhausted);
        assertFalse(host.renderRecoveryPending);

        // Subsequent reloadNow or timer calls are ignored after disposal.
        int eventsBefore = host.events.size();
        lifecycle.reloadNow();
        lifecycle.onRenderRecoveryTimer();
        lifecycle.onScheduledCycleTimer(true);
        assertEquals(eventsBefore, host.events.size());
    }

    @Test public void repeatedReloadNowDuringProviderOutageRespectsBoundedRetryCap() {
        FakeRunnerHost host = new FakeRunnerHost();
        BrowserTaskRunnerLifecycle<FakeWebView> lifecycle = new BrowserTaskRunnerLifecycle<>(host);

        assertTrue(lifecycle.start());
        FakeWebView initialView = lifecycle.currentView();
        host.alwaysFailCreate = true;

        lifecycle.onRenderProcessGone(initialView);

        // Repeated reloadNow calls must increment the same failure counter and stop after cap.
        lifecycle.reloadNow();
        assertEquals(1, lifecycle.createFailureCount());
        assertFalse(lifecycle.isDisposed());

        lifecycle.reloadNow();
        assertEquals(2, lifecycle.createFailureCount());
        assertFalse(lifecycle.isDisposed());

        lifecycle.reloadNow();
        assertEquals(3, lifecycle.createFailureCount());
        assertFalse(lifecycle.isDisposed());

        lifecycle.reloadNow();
        assertTrue(lifecycle.isDisposed());
        assertTrue(host.recoveryExhausted);
        assertEquals(List.of(5_000L, 5_000L, 10_000L, 20_000L), host.recoveryDelays);
    }

    @Test public void destroyWhileBackoffPendingCancelsRecoveryAndIgnoresCallbacks() {
        FakeRunnerHost host = new FakeRunnerHost();
        BrowserTaskRunnerLifecycle<FakeWebView> lifecycle = new BrowserTaskRunnerLifecycle<>(host);

        assertTrue(lifecycle.start());
        FakeWebView initialView = lifecycle.currentView();
        host.alwaysFailCreate = true;

        lifecycle.onRenderProcessGone(initialView);
        lifecycle.onRenderRecoveryTimer();
        assertTrue(host.renderRecoveryPending);

        lifecycle.destroy();
        assertTrue(lifecycle.isDisposed());
        assertFalse(host.renderRecoveryPending);

        int eventsBefore = host.events.size();
        lifecycle.onRenderRecoveryTimer();
        lifecycle.onScheduledCycleTimer(false);
        lifecycle.onLoadTimeout();
        lifecycle.reloadNow();
        assertEquals(eventsBefore, host.events.size());
        assertFalse(host.recoveryExhausted);
    }

    @Test public void staleWebViewErrorCallbacksDoNotCorruptActiveCycleAndAlwaysCancelSsl() {
        FakeRunnerHost host = new FakeRunnerHost();
        BrowserTaskRunnerLifecycle<FakeWebView> lifecycle = new BrowserTaskRunnerLifecycle<>(host);

        assertTrue(lifecycle.start());
        FakeWebView staleView = lifecycle.currentView();

        // Replace WebView via render crash + reload.
        lifecycle.onRenderProcessGone(staleView);
        lifecycle.reloadNow();
        FakeWebView activeView = lifecycle.currentView();
        assertNotNull(activeView);
        assertNotSame(staleView, activeView);
        assertTrue(lifecycle.isAwaitingFinish());
        assertTrue(host.loadTimeoutPending);
        assertFalse(host.scheduledCyclePending);

        // Stale SSL error must still cancel SslErrorHandler, but must NOT clear awaitingFinish or cancel loadTimeout.
        AtomicInteger sslCancelCount = new AtomicInteger();
        lifecycle.onReceivedSslError(staleView, sslCancelCount::incrementAndGet);
        assertEquals(1, sslCancelCount.get());
        assertTrue(lifecycle.isAwaitingFinish());
        assertTrue(host.loadTimeoutPending);
        assertFalse(host.scheduledCyclePending);
        assertFalse(host.events.contains("onSslError"));

        // Stale main-frame error must be ignored completely.
        lifecycle.onReceivedError(staleView, true, "ERR_CONNECTION_RESET");
        assertTrue(lifecycle.isAwaitingFinish());
        assertTrue(host.loadTimeoutPending);
        assertFalse(host.scheduledCyclePending);
        assertFalse(host.events.contains("onMainFrameError:ERR_CONNECTION_RESET"));

        // Sub-frame error on active WebView must also be ignored.
        lifecycle.onReceivedError(activeView, false, "ERR_SUBRESOURCE");
        assertTrue(lifecycle.isAwaitingFinish());
        assertTrue(host.loadTimeoutPending);
        assertFalse(host.scheduledCyclePending);

        // Stale page finish and stale render-process-gone must be ignored.
        lifecycle.onPageFinished(staleView);
        assertFalse(lifecycle.isBootstrapped());
        assertTrue(lifecycle.isAwaitingFinish());
        assertTrue(lifecycle.onRenderProcessGone(staleView));
        assertSame(activeView, lifecycle.currentView());

        // Active WebView SSL error DOES cancel handler and advance cycle.
        lifecycle.onReceivedSslError(activeView, sslCancelCount::incrementAndGet);
        assertEquals(2, sslCancelCount.get());
        assertFalse(lifecycle.isAwaitingFinish());
        assertFalse(host.loadTimeoutPending);
        assertTrue(host.scheduledCyclePending);
        assertTrue(host.events.contains("onSslError"));

        // Disposed runner still cancels SSL error handler.
        lifecycle.destroy();
        lifecycle.onReceivedSslError(activeView, sslCancelCount::incrementAndGet);
        assertEquals(3, sslCancelCount.get());
    }
}
