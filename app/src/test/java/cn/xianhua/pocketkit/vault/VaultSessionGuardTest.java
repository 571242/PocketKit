package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VaultSessionGuardTest {

    private static final class FakeScheduler implements VaultSessionGuard.Scheduler {
        static final class ScheduledTask {
            long delayMs;
            Runnable task;
            boolean cancelled;
        }

        final List<ScheduledTask> tasks = new ArrayList<>();

        @Override
        public VaultSessionGuard.Cancellable schedule(long delayMs, Runnable task) {
            ScheduledTask entry = new ScheduledTask();
            entry.delayMs = delayMs;
            entry.task = task;
            tasks.add(entry);
            return () -> entry.cancelled = true;
        }

        void runLatestActive() {
            for (int i = tasks.size() - 1; i >= 0; i--) {
                ScheduledTask entry = tasks.get(i);
                if (!entry.cancelled) {
                    entry.task.run();
                    return;
                }
            }
        }
    }

    private static byte[] sampleKey() {
        byte[] key = new byte[VaultKeyDerivation.KEY_BYTES];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (0x31 + i);
        }
        return key;
    }

    private static void assertAllZeros(byte[] bytes) {
        for (byte b : bytes) {
            assertEquals("Expected key buffer to be zeroed", 0, b);
        }
    }

    @Test
    public void unlockAndBackgroundLocksAndZeroesKeyBuffer() {
        AtomicLong clock = new AtomicLong(1_000L);
        FakeScheduler scheduler = new FakeScheduler();
        List<VaultSessionGuard.LockReason> reasons = new ArrayList<>();
        VaultSessionGuard guard = new VaultSessionGuard(
                60_000L, true, clock::get, scheduler, reasons::add);

        byte[] inputKey = sampleKey();
        VaultDocument doc = VaultDocument.createEmpty();
        guard.onForeground();
        guard.unlock(inputKey, doc);
        assertTrue(guard.isUnlocked());
        assertEquals(doc, guard.getDocument());

        byte[] internalRef = guard.internalKeyBufferForTest();
        assertNotNull(internalRef);
        assertArrayEquals(inputKey, internalRef);

        byte[] copy = guard.copyMasterKey();
        assertArrayEquals(inputKey, copy);
        VaultSessionGuard.wipeBytes(copy);
        assertAllZeros(copy);

        // Background transition locks immediately and zeroes the internal key buffer in place.
        guard.onBackground();
        assertFalse(guard.isUnlocked());
        assertNull(guard.getDocument());
        assertNull(guard.internalKeyBufferForTest());
        assertAllZeros(internalRef);
        assertEquals(1, reasons.size());
        assertEquals(VaultSessionGuard.LockReason.BACKGROUND, reasons.get(0));

        try {
            guard.copyMasterKey();
            fail("copyMasterKey must throw once locked");
        } catch (IllegalStateException expected) {
            // Expected.
        }
    }

    @Test
    public void inactivityTimeoutLocksAndWipesKeyAndUserInteractionResetsTimer() {
        AtomicLong clock = new AtomicLong(10_000L);
        FakeScheduler scheduler = new FakeScheduler();
        List<VaultSessionGuard.LockReason> reasons = new ArrayList<>();
        VaultSessionGuard guard = new VaultSessionGuard(
                30_000L, true, clock::get, scheduler, reasons::add);

        guard.onForeground();
        guard.unlock(sampleKey(), VaultDocument.createEmpty());
        byte[] internalRef = guard.internalKeyBufferForTest();

        // Advance 20s and interact -> timer resets.
        clock.addAndGet(20_000L);
        guard.onUserInteraction();
        assertTrue(guard.isUnlocked());

        // Advance another 20s (40s total, 20s since interaction) -> still unlocked.
        clock.addAndGet(20_000L);
        assertTrue(guard.isUnlocked());

        // Advance 10s more (30s since last interaction) and fire timer -> locks & wipes.
        clock.addAndGet(10_000L);
        scheduler.runLatestActive();
        assertFalse(guard.isUnlocked());
        assertAllZeros(internalRef);
        assertEquals(1, reasons.size());
        assertEquals(VaultSessionGuard.LockReason.INACTIVITY_TIMEOUT, reasons.get(0));
    }

    @Test
    public void screenOffAndActivityDestroyImmediatelyLockAndWipe() {
        AtomicLong clock = new AtomicLong(5_000L);
        FakeScheduler scheduler = new FakeScheduler();
        List<VaultSessionGuard.LockReason> reasons = new ArrayList<>();
        VaultSessionGuard guard = new VaultSessionGuard(
                120_000L, false, clock::get, scheduler, reasons::add);

        guard.unlock(sampleKey(), VaultDocument.createEmpty());
        byte[] firstRef = guard.internalKeyBufferForTest();
        guard.onScreenOff();
        assertFalse(guard.isUnlocked());
        assertAllZeros(firstRef);
        assertEquals(VaultSessionGuard.LockReason.SCREEN_OFF, reasons.get(0));

        guard.unlock(sampleKey(), VaultDocument.createEmpty());
        byte[] secondRef = guard.internalKeyBufferForTest();
        guard.onActivityDestroyed();
        assertFalse(guard.isUnlocked());
        assertAllZeros(secondRef);
        assertEquals(VaultSessionGuard.LockReason.ACTIVITY_DESTROYED, reasons.get(1));
    }

    @Test
    public void wipeCharsZeroesPasswordArray() {
        char[] password = "SuperSecretMasterPassword!123".toCharArray();
        VaultSessionGuard.wipeChars(password);
        char[] expected = new char[password.length];
        Arrays.fill(expected, '\0');
        assertArrayEquals(expected, password);
    }

    @Test
    public void toStringNeverLeaksSecrets() {
        VaultSessionGuard guard = new VaultSessionGuard(
                60_000L, true, () -> 100L, new FakeScheduler(), null);
        guard.unlock(sampleKey(), VaultDocument.createEmpty());
        String text = guard.toString();
        assertTrue(text.contains("unlocked=true"));
        assertFalse(text.contains("masterKey"));
    }
}
