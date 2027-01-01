package cn.xianhua.pocketkit.voice;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM tests for {@link VoiceTeardownCoordinator} single-execution cleanup across
 * idle destroy, active-worker deferral, and post-destroy rejection paths.
 */
public final class VoiceTeardownCoordinatorTest {

    @Test
    public void idleDestroyRunsReleaseImmediatelyAndRejectsLateWorkers() {
        VoiceTeardownCoordinator coordinator = new VoiceTeardownCoordinator();
        AtomicInteger releaseCount = new AtomicInteger();

        coordinator.requestDestroy(releaseCount::incrementAndGet);

        assertTrue(coordinator.isDestroyRequested());
        assertEquals("idle destroy must run release immediately", 1, releaseCount.get());
        assertFalse("workers entering after destroy must be rejected", coordinator.tryEnterWorker());

        // Second destroy request and stray exitWorker calls must not re-run release.
        coordinator.requestDestroy(releaseCount::incrementAndGet);
        coordinator.exitWorker();
        assertEquals("release must execute at most once", 1, releaseCount.get());
    }

    @Test
    public void activeWorkerDefersDestroyUntilWorkerExits() {
        VoiceTeardownCoordinator coordinator = new VoiceTeardownCoordinator();
        AtomicInteger releaseCount = new AtomicInteger();

        assertTrue(coordinator.tryEnterWorker());
        assertEquals(1, coordinator.activeWorkerCount());

        coordinator.requestDestroy(releaseCount::incrementAndGet);

        assertTrue(coordinator.isDestroyRequested());
        assertEquals("release must wait for active worker", 0, releaseCount.get());
        assertFalse("post-destroy worker must be rejected", coordinator.tryEnterWorker());

        coordinator.exitWorker();

        assertEquals(0, coordinator.activeWorkerCount());
        assertEquals("release must run once after active worker exits", 1, releaseCount.get());

        // Duplicate destroy or exit must remain idempotent.
        coordinator.requestDestroy(releaseCount::incrementAndGet);
        coordinator.exitWorker();
        assertEquals(1, releaseCount.get());
    }

    @Test
    public void multipleActiveWorkersWaitForLastWorkerToExit() {
        VoiceTeardownCoordinator coordinator = new VoiceTeardownCoordinator();
        AtomicInteger releaseCount = new AtomicInteger();

        assertTrue(coordinator.tryEnterWorker());
        assertTrue(coordinator.tryEnterWorker());
        assertEquals(2, coordinator.activeWorkerCount());

        coordinator.requestDestroy(releaseCount::incrementAndGet);
        assertEquals(0, releaseCount.get());

        coordinator.exitWorker();
        assertEquals(1, coordinator.activeWorkerCount());
        assertEquals("release must wait until all workers exit", 0, releaseCount.get());

        coordinator.exitWorker();
        assertEquals(0, coordinator.activeWorkerCount());
        assertEquals("release must run once after last worker exits", 1, releaseCount.get());
    }

    @Test
    public void concurrentWorkerExitAndDestroyRunsReleaseOnceAfterWorkerCompletes() throws Exception {
        for (int i = 0; i < 40; i++) {
            VoiceTeardownCoordinator coordinator = new VoiceTeardownCoordinator();
            AtomicInteger releaseCount = new AtomicInteger();
            AtomicBoolean workerFinished = new AtomicBoolean();
            AtomicBoolean releasedBeforeWorkerFinished = new AtomicBoolean();

            CountDownLatch workerEntered = new CountDownLatch(1);
            CountDownLatch startRace = new CountDownLatch(1);

            Thread worker = new Thread(() -> {
                assertTrue(coordinator.tryEnterWorker());
                workerEntered.countDown();
                try {
                    startRace.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    workerFinished.set(true);
                    coordinator.exitWorker();
                }
            });
            worker.start();

            assertTrue(workerEntered.await(5, TimeUnit.SECONDS));
            startRace.countDown();

            coordinator.requestDestroy(() -> {
                if (!workerFinished.get()) {
                    releasedBeforeWorkerFinished.set(true);
                }
                releaseCount.incrementAndGet();
            });

            worker.join(5000);
            assertFalse(worker.isAlive());
            assertFalse("release must never run before active worker finishes", releasedBeforeWorkerFinished.get());
            assertEquals("release must run exactly once", 1, releaseCount.get());
        }
    }
}
