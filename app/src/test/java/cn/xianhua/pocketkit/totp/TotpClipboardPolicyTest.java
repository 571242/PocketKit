package cn.xianhua.pocketkit.totp;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies {@link TotpClipboardPolicy} and {@link TotpClipboardClearScheduler} across API levels,
 * Activity exit, and Android 10+ background restrictions.
 */
public class TotpClipboardPolicyTest {

    @Test
    public void sensitivityExtraEnabledOnlyOnApi33AndAbove() {
        assertFalse(TotpClipboardPolicy.shouldMarkSensitive(26));
        assertFalse(TotpClipboardPolicy.shouldMarkSensitive(32));
        assertTrue(TotpClipboardPolicy.shouldMarkSensitive(33));
        assertTrue(TotpClipboardPolicy.shouldMarkSensitive(36));
    }

    @Test
    public void matchingClipUsesClearPrimaryClipOnApi28Plus() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.CLEAR_PRIMARY_CLIP,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 28));
        assertEquals(
                TotpClipboardPolicy.ClearAction.CLEAR_PRIMARY_CLIP,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 36));
    }

    @Test
    public void matchingClipUsesEmptyTextFallbackOnApi26To27() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.OVERWRITE_EMPTY_TEXT,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 26));
        assertEquals(
                TotpClipboardPolicy.ClearAction.OVERWRITE_EMPTY_TEXT,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 27));
    }

    @Test
    public void nonMatchingClipIsPreserved() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.SKIP_MISMATCH,
                TotpClipboardPolicy.decideClearAction("user copied something else", "287082", 34));
    }

    @Test
    public void nullClipOnBackgroundApi29PlusSkipsWithoutOverwriting() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.SKIP_UNVERIFIABLE,
                TotpClipboardPolicy.decideClearAction(null, "287082", 29));
        assertEquals(
                TotpClipboardPolicy.ClearAction.SKIP_UNVERIFIABLE,
                TotpClipboardPolicy.decideClearAction(null, "287082", 36));
    }

    @Test
    public void appScopedSchedulerCompletes30SecondClearAfterActivityExit() {
        List<Runnable> scheduledTasks = new ArrayList<>();
        List<Long> scheduledDelays = new ArrayList<>();
        List<AtomicBoolean> cancelledFlags = new ArrayList<>();
        AtomicLong clockMs = new AtomicLong(1_000L);

        TotpClipboardClearScheduler scheduler = new TotpClipboardClearScheduler(
                (task, delayMs) -> {
                    scheduledTasks.add(task);
                    scheduledDelays.add(delayMs);
                    AtomicBoolean cancelled = new AtomicBoolean(false);
                    cancelledFlags.add(cancelled);
                    return () -> cancelled.set(true);
                },
                clockMs::get);

        AtomicReference<CharSequence> clipText = new AtomicReference<>("287082");
        AtomicInteger clearCalls = new AtomicInteger(0);
        AtomicInteger overwriteCalls = new AtomicInteger(0);
        TotpClipboardClearScheduler.ClipboardBridge bridge = new TotpClipboardClearScheduler.ClipboardBridge() {
            @Override
            public CharSequence readPrimaryClipText() {
                return clipText.get();
            }

            @Override
            public void clearPrimaryClip() {
                clearCalls.incrementAndGet();
                clipText.set(null);
            }

            @Override
            public void overwriteEmptyText() {
                overwriteCalls.incrementAndGet();
                clipText.set("");
            }
        };

        scheduler.scheduleClear(bridge, "287082", TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS, 34);
        assertEquals(1, scheduledTasks.size());
        assertEquals(Long.valueOf(TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS), scheduledDelays.get(0));
        assertTrue(scheduler.hasPendingClear());
        assertFalse(cancelledFlags.get(0).get());

        // Timer fires 30 seconds later (after Activity has already exited).
        clockMs.addAndGet(TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS);
        scheduledTasks.get(0).run();

        assertFalse(scheduler.hasPendingClear());
        assertEquals(1, clearCalls.get());
        assertEquals(0, overwriteCalls.get());
        assertNull(clipText.get());
    }

    @Test
    public void appScopedSchedulerReplacesPreviousTimerAndFlushesDeferredBackgroundClear() {
        List<Runnable> scheduledTasks = new ArrayList<>();
        List<AtomicBoolean> cancelledFlags = new ArrayList<>();
        AtomicLong clockMs = new AtomicLong(5_000L);

        TotpClipboardClearScheduler scheduler = new TotpClipboardClearScheduler(
                (task, delayMs) -> {
                    scheduledTasks.add(task);
                    AtomicBoolean cancelled = new AtomicBoolean(false);
                    cancelledFlags.add(cancelled);
                    return () -> cancelled.set(true);
                },
                clockMs::get);

        AtomicReference<CharSequence> clipText = new AtomicReference<>(null);
        AtomicInteger clearCalls = new AtomicInteger(0);
        TotpClipboardClearScheduler.ClipboardBridge bridge = new TotpClipboardClearScheduler.ClipboardBridge() {
            @Override
            public CharSequence readPrimaryClipText() {
                return clipText.get();
            }

            @Override
            public void clearPrimaryClip() {
                clearCalls.incrementAndGet();
                clipText.set(null);
            }

            @Override
            public void overwriteEmptyText() {
                clipText.set("");
            }
        };

        scheduler.scheduleClear(bridge, "111111", TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS, 34);
        scheduler.scheduleClear(bridge, "222222", TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS, 34);
        assertTrue("Previous pending clear must be cancelled when a newer code is copied",
                cancelledFlags.get(0).get());
        assertFalse(cancelledFlags.get(1).get());

        // Timer fires while unfocused on API 34 (readPrimaryClipText returns null -> deferred).
        clockMs.addAndGet(TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS);
        scheduledTasks.get(1).run();
        assertEquals(0, clearCalls.get());
        assertTrue(scheduler.hasDeferredClear());

        // User returns focus to PocketKit; clipboard still holds "222222" -> cleared!
        clipText.set("222222");
        scheduler.flushDeferredClearIfDue(bridge, 34);
        assertEquals(1, clearCalls.get());
        assertFalse(scheduler.hasDeferredClear());
        assertNull(clipText.get());
    }
}
