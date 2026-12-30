package cn.xianhua.pocketkit.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Pure JVM unit tests for {@link BrowserProcessCoordinator}, covering :script_browser
 * UI/service refcounting, centralized idle shutdown, and immediate cancellation on reopen
 * or service restart.
 */
public final class BrowserProcessCoordinatorTest {

    private static final class ScheduledTask {
        final Runnable onReadyToTerminate;
        boolean cancelled;

        ScheduledTask(Runnable onReadyToTerminate) {
            this.onReadyToTerminate = onReadyToTerminate;
        }
    }

    private static final class FakeScheduler implements BrowserProcessCoordinator.Scheduler {
        final List<ScheduledTask> tasks = new ArrayList<>();

        @Override public BrowserProcessCoordinator.CancellationHandle schedule(Runnable onReadyToTerminate) {
            ScheduledTask task = new ScheduledTask(onReadyToTerminate);
            tasks.add(task);
            return () -> task.cancelled = true;
        }
    }

    @Test public void stoppingServiceWhileScriptsActivityOpenDoesNotScheduleShutdown() {
        AtomicInteger kills = new AtomicInteger();
        BrowserProcessCoordinator coordinator = new BrowserProcessCoordinator(kills::incrementAndGet);
        FakeScheduler scheduler = new FakeScheduler();

        coordinator.setTaskServiceRunning(true);
        coordinator.uiOpened(); // BrowserScriptsActivity opened from notification
        coordinator.setTaskServiceRunning(false); // User tapped stop all / stop last task

        assertFalse(coordinator.isIdle());
        assertTrue(coordinator.hasActiveUi());
        assertFalse(coordinator.requestIdleShutdown(scheduler));
        assertTrue(scheduler.tasks.isEmpty());
        assertEquals(0, kills.get());
    }

    @Test public void closingAllUiActivitiesAfterServiceStopsTriggersShutdown() {
        AtomicInteger kills = new AtomicInteger();
        BrowserProcessCoordinator coordinator = new BrowserProcessCoordinator(kills::incrementAndGet);
        FakeScheduler scheduler = new FakeScheduler();

        coordinator.uiOpened(); // ScriptBrowserActivity
        coordinator.uiOpened(); // BrowserScriptsActivity
        coordinator.setTaskServiceRunning(true);

        coordinator.setTaskServiceRunning(false);
        assertFalse(coordinator.requestIdleShutdown(scheduler));

        coordinator.uiClosed(); // First activity closes
        assertFalse(coordinator.isIdle());
        assertFalse(coordinator.requestIdleShutdown(scheduler));

        coordinator.uiClosed(); // Last activity closes
        assertTrue(coordinator.isIdle());
        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertEquals(1, scheduler.tasks.size());
        assertFalse(scheduler.tasks.get(0).cancelled);

        scheduler.tasks.get(0).onReadyToTerminate.run();
        assertEquals(1, kills.get());
    }

    @Test public void openingActivityDuringGracePeriodCancelsPendingShutdownAndIgnoresStaleCallback() {
        AtomicInteger kills = new AtomicInteger();
        BrowserProcessCoordinator coordinator = new BrowserProcessCoordinator(kills::incrementAndGet);
        FakeScheduler scheduler = new FakeScheduler();

        coordinator.uiOpened();
        coordinator.uiClosed();
        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertEquals(1, scheduler.tasks.size());

        // User reopens ScriptBrowserActivity or BrowserScriptsActivity during grace/cookie-settle
        coordinator.uiOpened();
        assertTrue(scheduler.tasks.get(0).cancelled);
        assertFalse(coordinator.isIdle());

        // Even if the stale callback fires after cancellation, it must not kill the process
        scheduler.tasks.get(0).onReadyToTerminate.run();
        assertEquals(0, kills.get());

        // Closing again schedules a fresh shutdown
        coordinator.uiClosed();
        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertEquals(2, scheduler.tasks.size());
        scheduler.tasks.get(1).onReadyToTerminate.run();
        assertEquals(1, kills.get());
    }

    @Test public void startingServiceDuringGracePeriodCancelsPendingShutdown() {
        AtomicInteger kills = new AtomicInteger();
        BrowserProcessCoordinator coordinator = new BrowserProcessCoordinator(kills::incrementAndGet);
        FakeScheduler scheduler = new FakeScheduler();

        coordinator.setTaskServiceRunning(true);
        coordinator.setTaskServiceRunning(false);
        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertEquals(1, scheduler.tasks.size());

        coordinator.setTaskServiceRunning(true);
        assertTrue(scheduler.tasks.get(0).cancelled);

        scheduler.tasks.get(0).onReadyToTerminate.run();
        assertEquals(0, kills.get());
    }

    @Test public void explicitCancelPendingShutdownAllowsSubsequentReschedule() {
        AtomicInteger kills = new AtomicInteger();
        BrowserProcessCoordinator coordinator = new BrowserProcessCoordinator(kills::incrementAndGet);
        FakeScheduler scheduler = new FakeScheduler();

        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertEquals(1, scheduler.tasks.size());

        // Simulates BrowserTaskService.onCreate() cancelling pending shutdown before onStartCommand
        coordinator.cancelPendingShutdown();
        assertTrue(scheduler.tasks.get(0).cancelled);
        scheduler.tasks.get(0).onReadyToTerminate.run();
        assertEquals(0, kills.get());

        // If onStartCommand then stops cleanly without starting tasks, onDestroy can schedule again
        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertEquals(2, scheduler.tasks.size());
        scheduler.tasks.get(1).onReadyToTerminate.run();
        assertEquals(1, kills.get());
    }

    @Test public void duplicateIdleShutdownRequestsReuseExistingPendingSchedule() {
        AtomicInteger kills = new AtomicInteger();
        BrowserProcessCoordinator coordinator = new BrowserProcessCoordinator(kills::incrementAndGet);
        FakeScheduler scheduler = new FakeScheduler();

        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertTrue(coordinator.requestIdleShutdown(scheduler));
        assertEquals(1, scheduler.tasks.size());

        scheduler.tasks.get(0).onReadyToTerminate.run();
        assertEquals(1, kills.get());
    }

    @Test public void concurrentUiOpenDuringScheduleCancelsHandleImmediately() {
        AtomicInteger kills = new AtomicInteger();
        BrowserProcessCoordinator coordinator = new BrowserProcessCoordinator(kills::incrementAndGet);
        List<ScheduledTask> scheduled = new ArrayList<>();

        boolean accepted = coordinator.requestIdleShutdown(onReadyToTerminate -> {
            ScheduledTask task = new ScheduledTask(onReadyToTerminate);
            scheduled.add(task);
            // Simulate uiOpened() arriving while scheduler.schedule(...) is still running
            coordinator.uiOpened();
            return () -> task.cancelled = true;
        });

        assertTrue(accepted);
        assertEquals(1, scheduled.size());
        assertTrue(scheduled.get(0).cancelled);
        scheduled.get(0).onReadyToTerminate.run();
        assertEquals(0, kills.get());
    }
}
