package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SensitiveClipboardHelperTest {

    private static final class FakeClipboard implements SensitiveClipboardHelper.ClipboardBackend {
        String label;
        CharSequence currentText;
        boolean lastMarkedSensitive;
        int clearPrimaryClipCalls;
        int overwriteEmptyCalls;
        boolean simulateBackgroundNullRead;
        RuntimeException readException;
        RuntimeException clearException;

        @Override
        public void setPrimaryClip(String label, CharSequence text, boolean markSensitive) {
            this.label = label;
            this.currentText = text;
            this.lastMarkedSensitive = markSensitive;
        }

        @Override
        public CharSequence getPrimaryClipText() {
            if (readException != null) {
                throw readException;
            }
            if (simulateBackgroundNullRead) {
                return null;
            }
            return currentText;
        }

        @Override
        public void clearPrimaryClip() {
            clearPrimaryClipCalls++;
            if (clearException != null) {
                throw clearException;
            }
            currentText = null;
        }

        @Override
        public void overwriteWithEmptyClip() {
            overwriteEmptyCalls++;
            if (clearException != null) {
                throw clearException;
            }
            currentText = "";
        }
    }

    private static final class FakeScheduler implements SensitiveClipboardHelper.Scheduler {
        static final class Scheduled {
            long delayMs;
            Runnable task;
            boolean cancelled;
        }

        final List<Scheduled> entries = new ArrayList<>();

        @Override
        public SensitiveClipboardHelper.Cancellable schedule(long delayMs, Runnable task) {
            Scheduled s = new Scheduled();
            s.delayMs = delayMs;
            s.task = task;
            entries.add(s);
            return () -> s.cancelled = true;
        }

        void runLastActive() {
            for (int i = entries.size() - 1; i >= 0; i--) {
                if (!entries.get(i).cancelled) {
                    entries.get(i).task.run();
                    return;
                }
            }
        }
    }

    @Test
    public void api33MarksExtraIsSensitiveAndClearsWithClearPrimaryClipAfter30s() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 33);

        helper.copy("保险库密码", "P@ssw0rd!2026", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        assertTrue("API 33+ must set EXTRA_IS_SENSITIVE", clipboard.lastMarkedSensitive);
        assertEquals("P@ssw0rd!2026", clipboard.currentText);
        assertEquals(30_000L, scheduler.entries.get(0).delayMs);

        scheduler.runLastActive();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertEquals(0, clipboard.overwriteEmptyCalls);
        assertNull(clipboard.currentText);
    }

    @Test
    public void api28DoesNotMarkSensitiveAndUsesClearPrimaryClip() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 28);

        helper.copy("随机密码", "Abc123!@#", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        assertFalse("API 28 must not set API 33 EXTRA_IS_SENSITIVE", clipboard.lastMarkedSensitive);

        scheduler.runLastActive();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertEquals(0, clipboard.overwriteEmptyCalls);
        assertNull(clipboard.currentText);
    }

    @Test
    public void api26And27OverwriteWithEmptyClipInsteadOfClearPrimaryClip() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 26);

        helper.copy("随机密码", "OldApiSecret#26", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        assertFalse(clipboard.lastMarkedSensitive);

        scheduler.runLastActive();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals(1, clipboard.overwriteEmptyCalls);
        assertEquals("", clipboard.currentText);
    }

    @Test
    public void skipsClearingIfUserCopiedDifferentContentBeforeTimerFires() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 34);

        helper.copy("保险库密码", "VaultSecret-1", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        // User copies something else before 30s elapses.
        clipboard.currentText = "https://example.com/public-article";

        scheduler.runLastActive();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals(0, clipboard.overwriteEmptyCalls);
        assertEquals("https://example.com/public-article", clipboard.currentText);
    }

    @Test
    public void secondSensitiveCopyCancelsFirstTimer() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 33);

        helper.copy("密码1", "Secret-One", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        helper.copy("密码2", "Secret-Two", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);

        assertEquals(2, scheduler.entries.size());
        assertTrue(scheduler.entries.get(0).cancelled);
        assertFalse(scheduler.entries.get(1).cancelled);

        // Even if the stale first runnable were invoked, it must not clear the second secret.
        scheduler.entries.get(0).task.run();
        assertEquals("Secret-Two", clipboard.currentText);
        assertEquals(0, clipboard.clearPrimaryClipCalls);

        // When the second timer fires, it clears Secret-Two.
        scheduler.entries.get(1).task.run();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertNull(clipboard.currentText);
    }

    @Test
    public void backgroundNullReadDefersClearAndFlushesOnForegroundFocus() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 36);

        helper.copy("保险库密码", "BgSecret!36", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.simulateBackgroundNullRead = true;

        // Timer fires while app is in background: cannot read clipboard, so clear is deferred.
        scheduler.runLastActive();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals("BgSecret!36", clipboard.currentText);
        assertTrue(helper.hasDeferredClear());

        // App regains foreground focus: clipboard is now readable and still matches.
        clipboard.simulateBackgroundNullRead = false;
        helper.flushPendingClearIfDue();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertNull(clipboard.currentText);
        assertFalse(helper.hasDeferredClear());

        // Subsequent focus events are no-ops.
        helper.flushPendingClearIfDue();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
    }

    @Test
    public void backgroundNullReadDefersAndOverwritesEmptyClipOnApi26() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 26);

        helper.copy("随机密码", "BgApi26Secret", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.simulateBackgroundNullRead = true;

        scheduler.runLastActive();
        assertEquals(0, clipboard.overwriteEmptyCalls);
        assertTrue(helper.hasDeferredClear());

        clipboard.simulateBackgroundNullRead = false;
        helper.flushPendingClearIfDue();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals(1, clipboard.overwriteEmptyCalls);
        assertEquals("", clipboard.currentText);
        assertFalse(helper.hasDeferredClear());
    }

    @Test
    public void runtimeExceptionOnReadDefersClearAndFlushesWhenRecovered() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 35);

        helper.copy("保险库密码", "OemSecret#35", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.readException = new SecurityException("OEM background clipboard denied");

        scheduler.runLastActive();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals("OemSecret#35", clipboard.currentText);
        assertTrue(helper.hasDeferredClear());

        clipboard.readException = null;
        helper.flushPendingClearIfDue();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertNull(clipboard.currentText);
        assertFalse(helper.hasDeferredClear());
    }

    @Test
    public void deferredFlushSkipsClearingIfClipboardContentChanged() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 34);

        helper.copy("保险库密码", "OldSecret!1", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.simulateBackgroundNullRead = true;

        scheduler.runLastActive();
        assertTrue(helper.hasDeferredClear());

        // User copied unrelated text in another app before returning to PocketKit.
        clipboard.currentText = "Unrelated text copied elsewhere";
        clipboard.simulateBackgroundNullRead = false;

        helper.flushPendingClearIfDue();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals(0, clipboard.overwriteEmptyCalls);
        assertEquals("Unrelated text copied elsewhere", clipboard.currentText);
        assertFalse(helper.hasDeferredClear());
    }

    @Test
    public void deferredFlushWipesStateWhenForegroundClipboardIsNull() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 34);

        helper.copy("保险库密码", "GoneSecret!1", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.simulateBackgroundNullRead = true;
        scheduler.runLastActive();
        assertTrue(helper.hasDeferredClear());

        // Clipboard was cleared externally before foreground focus returned.
        clipboard.currentText = null;
        clipboard.simulateBackgroundNullRead = false;
        helper.flushPendingClearIfDue();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertFalse(helper.hasDeferredClear());
    }

    @Test
    public void newerCopyDiscardsStaleDeferredClear() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 35);

        helper.copy("密码1", "FirstSecret", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.simulateBackgroundNullRead = true;
        scheduler.runLastActive();
        assertTrue(helper.hasDeferredClear());

        // Newer copy supersedes the deferred clear and starts a fresh timer.
        clipboard.simulateBackgroundNullRead = false;
        helper.copy("密码2", "SecondSecret", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        assertFalse(helper.hasDeferredClear());

        // Focus flush must not clear the newly copied secret before its own timer fires.
        helper.flushPendingClearIfDue();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals("SecondSecret", clipboard.currentText);

        // Second timer clears SecondSecret normally.
        scheduler.runLastActive();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertNull(clipboard.currentText);
    }

    @Test
    public void cancelPendingClearDiscardsDeferredState() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 35);

        helper.copy("密码", "CancelMe", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.simulateBackgroundNullRead = true;
        scheduler.runLastActive();
        assertTrue(helper.hasDeferredClear());

        helper.cancelPendingClear();
        assertFalse(helper.hasDeferredClear());

        clipboard.simulateBackgroundNullRead = false;
        helper.flushPendingClearIfDue();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals("CancelMe", clipboard.currentText);
    }

    @Test
    public void flushBeforeTimerExpiryIsNoOpAndPreservesActiveTimer() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 35);

        helper.copy("保险库密码", "StillActiveSecret", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        assertFalse(helper.hasDeferredClear());

        // Window regains focus before 30s timer elapses.
        helper.flushPendingClearIfDue();
        assertEquals(0, clipboard.clearPrimaryClipCalls);
        assertEquals("StillActiveSecret", clipboard.currentText);
        assertFalse(scheduler.entries.get(0).cancelled);

        // Timer still clears the secret when it fires.
        scheduler.runLastActive();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertNull(clipboard.currentText);
    }

    @Test
    public void clearPrimaryClipRuntimeExceptionIsSwallowedAndWipesState() {
        FakeClipboard clipboard = new FakeClipboard();
        FakeScheduler scheduler = new FakeScheduler();
        SensitiveClipboardHelper helper = new SensitiveClipboardHelper(clipboard, scheduler, 35);

        helper.copy("保险库密码", "ThrowOnClear", SensitiveClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
        clipboard.clearException = new SecurityException("OEM clear failed");

        scheduler.runLastActive();
        assertEquals(1, clipboard.clearPrimaryClipCalls);
        assertFalse(helper.hasDeferredClear());
    }

    @Test
    public void staticFlushWithNullContextIsNoOp() {
        SensitiveClipboardHelper.flushPendingClearIfDue(null);
    }
}
