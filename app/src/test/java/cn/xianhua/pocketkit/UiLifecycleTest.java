package cn.xianhua.pocketkit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.ActivityNotFoundException;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link UiLifecycle}.
 */
public final class UiLifecycleTest {

    @Test
    public void isAliveReturnsFalseForNullActivity() {
        assertFalse(UiLifecycle.isAlive(null));
    }

    @Test
    public void runIfAliveDropsNullArgumentsWithoutThrowing() {
        AtomicBoolean ran = new AtomicBoolean(false);
        assertFalse(UiLifecycle.runIfAlive(null, () -> ran.set(true)));
        assertFalse(UiLifecycle.runIfAlive(null, null));
        assertFalse(UiLifecycle.runIfAlive(() -> true, null, () -> ran.set(true)));
        assertFalse(UiLifecycle.runIfAlive(() -> true, Runnable::run, null));
        assertFalse(UiLifecycle.runIfAlive(null, Runnable::run, () -> ran.set(true)));
        assertFalse(ran.get());
    }

    @Test
    public void runIfAliveDropsCallbackWhenActivityNotAliveBeforePost() {
        AtomicBoolean alive = new AtomicBoolean(false);
        AtomicInteger postedCount = new AtomicInteger(0);
        AtomicBoolean ran = new AtomicBoolean(false);

        boolean scheduled = UiLifecycle.runIfAlive(
                alive::get,
                r -> {
                    postedCount.incrementAndGet();
                    r.run();
                },
                () -> ran.set(true));

        assertFalse(scheduled);
        assertEquals(0, postedCount.get());
        assertFalse(ran.get());
    }

    @Test
    public void runIfAliveDropsCallbackWhenActivityFinishesBeforeMainThreadExecution() {
        AtomicBoolean alive = new AtomicBoolean(true);
        Queue<Runnable> mainQueue = new ArrayDeque<>();
        AtomicBoolean ran = new AtomicBoolean(false);

        boolean scheduled = UiLifecycle.runIfAlive(
                alive::get,
                mainQueue::add,
                () -> ran.set(true));

        assertTrue(scheduled);
        assertEquals(1, mainQueue.size());

        // Simulate Activity.finish() / onDestroy() before the UI thread drains the queue.
        alive.set(false);
        mainQueue.poll().run();

        assertFalse("Callback must not run after activity finishes or is destroyed", ran.get());
    }

    @Test
    public void runIfAliveExecutesCallbackWhenActivityStaysAlive() {
        AtomicBoolean alive = new AtomicBoolean(true);
        Queue<Runnable> mainQueue = new ArrayDeque<>();
        AtomicInteger runCount = new AtomicInteger(0);

        boolean scheduled = UiLifecycle.runIfAlive(
                alive::get,
                mainQueue::add,
                runCount::incrementAndGet);

        assertTrue(scheduled);
        assertEquals(1, mainQueue.size());
        mainQueue.poll().run();
        assertEquals(1, runCount.get());
    }

    @Test
    public void startActivityForResultSafeRunsCleanupAndErrorOnNullActivityOrIntent() {
        AtomicBoolean cleaned = new AtomicBoolean(false);
        AtomicReference<Throwable> reported = new AtomicReference<>();

        boolean launched = UiLifecycle.startActivityForResultSafe(
                null,
                null,
                101,
                () -> cleaned.set(true),
                reported::set);

        assertFalse(launched);
        assertTrue(cleaned.get());
        assertNotNull(reported.get());
        assertTrue(reported.get().getMessage().contains("本机没有可以处理该操作的应用"));
    }

    @Test
    public void startActivityForResultSafeSucceedsWithoutCallingCleanupOrError() {
        AtomicBoolean launchedFlag = new AtomicBoolean(false);
        AtomicBoolean cleaned = new AtomicBoolean(false);
        AtomicReference<Throwable> reported = new AtomicReference<>();

        boolean launched = UiLifecycle.startActivityForResultSafe(
                () -> launchedFlag.set(true),
                () -> cleaned.set(true),
                reported::set);

        assertTrue(launched);
        assertTrue(launchedFlag.get());
        assertFalse(cleaned.get());
        assertNull(reported.get());
    }

    @Test
    public void startActivityForResultSafeCatchesActivityNotFoundAndRunsCleanup() {
        AtomicBoolean pendingCleared = new AtomicBoolean(false);
        AtomicReference<Throwable> reported = new AtomicReference<>();

        boolean launched = UiLifecycle.startActivityForResultSafe(
                () -> {
                    throw new ActivityNotFoundException("No Activity found to handle Intent");
                },
                () -> pendingCleared.set(true),
                reported::set);

        assertFalse(launched);
        assertTrue("Pending state cleanup hook must run on ActivityNotFoundException", pendingCleared.get());
        assertNotNull("Readable error must be delivered to onFailure", reported.get());
        assertTrue(reported.get() instanceof IllegalStateException);
        assertTrue(reported.get().getMessage().contains("本机没有可以处理该操作的应用"));
    }

    @Test
    public void startActivityForResultSafeCatchesSecurityExceptionAndRunsCleanup() {
        SecurityException denied = new SecurityException("permission denied");
        AtomicBoolean pendingCleared = new AtomicBoolean(false);
        AtomicReference<Throwable> reported = new AtomicReference<>();

        boolean launched = UiLifecycle.startActivityForResultSafe(
                () -> {
                    throw denied;
                },
                () -> pendingCleared.set(true),
                reported::set);

        assertFalse(launched);
        assertTrue(pendingCleared.get());
        assertSame(denied, reported.get());
    }
}
