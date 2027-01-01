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

        @Override
        public void setPrimaryClip(String label, CharSequence text, boolean markSensitive) {
            this.label = label;
            this.currentText = text;
            this.lastMarkedSensitive = markSensitive;
        }

        @Override
        public CharSequence getPrimaryClipText() {
            return currentText;
        }

        @Override
        public void clearPrimaryClip() {
            clearPrimaryClipCalls++;
            currentText = null;
        }

        @Override
        public void overwriteWithEmptyClip() {
            overwriteEmptyCalls++;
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
}
