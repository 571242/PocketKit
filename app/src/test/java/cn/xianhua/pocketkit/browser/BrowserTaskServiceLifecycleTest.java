package cn.xianhua.pocketkit.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/**
 * JVM unit tests for {@link BrowserTaskCommandRouter}, covering stop actions,
 * null sticky intents, blocked foreground-service starts, and store-unavailable paths.
 */
public final class BrowserTaskServiceLifecycleTest {

    private static final class FakeHost implements BrowserTaskCommandRouter.Host {
        boolean storeReady = true;
        boolean allowForegroundStart = true;
        final Set<String> activeRunners = new LinkedHashSet<>();
        final Set<String> enabledTasks = new LinkedHashSet<>();
        final List<String> events = new ArrayList<>();
        Boolean blockedStickyNullIntent;

        @Override public boolean isStoreReady() {
            return storeReady;
        }

        @Override public boolean startInForeground() {
            events.add("startInForeground:" + allowForegroundStart);
            return allowForegroundStart;
        }

        @Override public boolean hasActiveRunners() {
            return !activeRunners.isEmpty();
        }

        @Override public void prepareWebViewAndLock() {
            events.add("prepareWebViewAndLock");
        }

        @Override public void startTask(String taskId) {
            events.add("startTask:" + taskId);
            if (taskId != null && !taskId.isEmpty()) {
                activeRunners.add(taskId);
            }
        }

        @Override public void startEnabledTasks() {
            events.add("startEnabledTasks");
            activeRunners.addAll(enabledTasks);
        }

        @Override public void stopTask(String taskId) {
            events.add("stopTask:" + taskId);
            activeRunners.remove(taskId);
        }

        @Override public void onForegroundStartBlocked(boolean stickyNullIntent) {
            blockedStickyNullIntent = stickyNullIntent;
            events.add("onForegroundStartBlocked:" + stickyNullIntent);
        }

        @Override public void acquireWakeLock() {
            events.add("acquireWakeLock");
        }

        @Override public void publishState() {
            events.add("publishState");
        }

        @Override public void stopCleanly() {
            events.add("stopCleanly");
            activeRunners.clear();
        }
    }

    @Test public void nullStoreStopsCleanlyWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.storeReady = false;

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                false, BrowserTaskCommandRouter.ACTION_START_ENABLED, null, host);

        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, result);
        assertEquals(List.of("stopCleanly"), host.events);
    }

    @Test public void stopAllStopsCleanlyWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.activeRunners.add("task-1");

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                false, BrowserTaskCommandRouter.ACTION_STOP_ALL, null, host);

        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, result);
        assertTrue(host.activeRunners.isEmpty());
        assertEquals(List.of("stopCleanly"), host.events);
    }

    @Test public void stopTaskStopsCleanlyWhenLastRunnerEndsWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.activeRunners.add("task-1");

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                false, BrowserTaskCommandRouter.ACTION_STOP_TASK, "task-1", host);

        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, result);
        assertTrue(host.activeRunners.isEmpty());
        assertEquals(List.of("stopTask:task-1", "stopCleanly"), host.events);
    }

    @Test public void stopTaskKeepsStickyAndPublishesStateWhenOtherRunnersRemain() {
        FakeHost host = new FakeHost();
        host.activeRunners.add("task-1");
        host.activeRunners.add("task-2");

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                false, BrowserTaskCommandRouter.ACTION_STOP_TASK, "task-1", host);

        assertEquals(BrowserTaskCommandRouter.StartResult.STICKY, result);
        assertEquals(Set.of("task-2"), host.activeRunners);
        assertEquals(List.of("stopTask:task-1", "publishState"), host.events);
    }

    @Test public void stickyNullIntentBlockedInBackgroundLogsAndStopsNotSticky() {
        FakeHost host = new FakeHost();
        host.allowForegroundStart = false;
        host.enabledTasks.add("task-1");

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                true, null, null, host);

        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, result);
        assertEquals(Boolean.TRUE, host.blockedStickyNullIntent);
        assertTrue(host.activeRunners.isEmpty());
        assertEquals(
                List.of("startInForeground:false", "onForegroundStartBlocked:true", "stopCleanly"),
                host.events);
    }

    @Test public void stickyNullIntentPermittedRestartsEnabledTasksAndReturnsSticky() {
        FakeHost host = new FakeHost();
        host.enabledTasks.add("task-1");

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                true, null, null, host);

        assertEquals(BrowserTaskCommandRouter.StartResult.STICKY, result);
        assertEquals(Set.of("task-1"), host.activeRunners);
        assertEquals(
                List.of(
                        "startInForeground:true",
                        "prepareWebViewAndLock",
                        "startEnabledTasks",
                        "acquireWakeLock",
                        "publishState"),
                host.events);
    }

    @Test public void stickyNullIntentWithNoEnabledTasksStopsNotSticky() {
        FakeHost host = new FakeHost();

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                true, null, null, host);

        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, result);
        assertEquals(
                List.of(
                        "startInForeground:true",
                        "prepareWebViewAndLock",
                        "startEnabledTasks",
                        "stopCleanly"),
                host.events);
    }

    @Test public void startTaskBlockedInBackgroundLogsAndStopsNotSticky() {
        FakeHost host = new FakeHost();
        host.allowForegroundStart = false;

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                false, BrowserTaskCommandRouter.ACTION_START_TASK, "task-9", host);

        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, result);
        assertEquals(Boolean.FALSE, host.blockedStickyNullIntent);
        assertEquals(
                List.of("startInForeground:false", "onForegroundStartBlocked:false", "stopCleanly"),
                host.events);
    }

    @Test public void startTaskNormalFlowPromotesAndReturnsSticky() {
        FakeHost host = new FakeHost();

        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                false, BrowserTaskCommandRouter.ACTION_START_TASK, "task-9", host);

        assertEquals(BrowserTaskCommandRouter.StartResult.STICKY, result);
        assertEquals(Set.of("task-9"), host.activeRunners);
        assertEquals(
                List.of(
                        "startInForeground:true",
                        "prepareWebViewAndLock",
                        "startTask:task-9",
                        "acquireWakeLock",
                        "publishState"),
                host.events);
    }

    @Test public void unknownActionDoesNotPromoteToForeground() {
        FakeHost idleHost = new FakeHost();
        BrowserTaskCommandRouter.StartResult idleResult = BrowserTaskCommandRouter.dispatch(
                false, "cn.xianhua.pocketkit.browser.UNKNOWN", null, idleHost);
        assertEquals(BrowserTaskCommandRouter.StartResult.NOT_STICKY, idleResult);
        assertEquals(List.of("stopCleanly"), idleHost.events);
        assertFalse(idleHost.events.stream().anyMatch(e -> e.startsWith("startInForeground")));

        FakeHost activeHost = new FakeHost();
        activeHost.activeRunners.add("task-1");
        BrowserTaskCommandRouter.StartResult activeResult = BrowserTaskCommandRouter.dispatch(
                false, null, null, activeHost);
        assertEquals(BrowserTaskCommandRouter.StartResult.STICKY, activeResult);
        assertEquals(List.of("publishState"), activeHost.events);
    }
}
