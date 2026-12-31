package cn.xianhua.pocketkit.vault;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;

import java.util.Arrays;
import java.util.Objects;

/**
 * In-memory lifecycle and inactivity guard for an unlocked password vault session.
 *
 * <p>Tracks foreground/background transitions, screen-off events, and a configurable
 * inactivity timeout. Whenever the vault locks (manual lock, background transition,
 * screen-off, timeout expiration, or Activity destruction), the held 32-byte master key
 * buffer is immediately zeroed with {@link Arrays#fill(byte[], byte)} and the decrypted
 * {@link VaultDocument} reference is cleared.
 */
public final class VaultSessionGuard {

    public static final long MIN_INACTIVITY_TIMEOUT_MS = 15_000L;
    public static final long DEFAULT_INACTIVITY_TIMEOUT_MS = 120_000L;
    public static final long MAX_INACTIVITY_TIMEOUT_MS = 15 * 60_000L;

    public enum LockReason {
        MANUAL,
        INACTIVITY_TIMEOUT,
        BACKGROUND,
        SCREEN_OFF,
        ACTIVITY_DESTROYED
    }

    public interface OnLockListener {
        void onVaultLocked(LockReason reason);
    }

    public interface Clock {
        long elapsedRealtimeMs();
    }

    public interface Cancellable {
        void cancel();
    }

    public interface Scheduler {
        Cancellable schedule(long delayMs, Runnable task);
    }

    private final Clock clock;
    private final Scheduler scheduler;
    private final OnLockListener lockListener;

    private long inactivityTimeoutMs;
    private boolean lockOnBackground;
    private boolean inForeground;
    private boolean unlocked;
    private long lastActivityElapsedMs;
    private byte[] masterKey;
    private VaultDocument document;
    private Cancellable pendingTimeout;

    public VaultSessionGuard(OnLockListener lockListener) {
        this(
                DEFAULT_INACTIVITY_TIMEOUT_MS,
                true,
                SystemClock::elapsedRealtime,
                new MainHandlerScheduler(),
                lockListener);
    }

    public VaultSessionGuard(long inactivityTimeoutMs, boolean lockOnBackground, OnLockListener lockListener) {
        this(
                inactivityTimeoutMs,
                lockOnBackground,
                SystemClock::elapsedRealtime,
                new MainHandlerScheduler(),
                lockListener);
    }

    VaultSessionGuard(
            long inactivityTimeoutMs,
            boolean lockOnBackground,
            Clock clock,
            Scheduler scheduler,
            OnLockListener lockListener) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.lockListener = lockListener;
        this.inactivityTimeoutMs = clampTimeout(inactivityTimeoutMs);
        this.lockOnBackground = lockOnBackground;
    }

    public static long clampTimeout(long timeoutMs) {
        if (timeoutMs < MIN_INACTIVITY_TIMEOUT_MS) {
            return MIN_INACTIVITY_TIMEOUT_MS;
        }
        if (timeoutMs > MAX_INACTIVITY_TIMEOUT_MS) {
            return MAX_INACTIVITY_TIMEOUT_MS;
        }
        return timeoutMs;
    }

    /**
     * Unlocks the session with a defensive copy of {@code keyBytes} and the decrypted document.
     * Caller should still wipe its own {@code keyBytes} array in a {@code finally} block.
     */
    public synchronized void unlock(byte[] keyBytes, VaultDocument doc) {
        if (keyBytes == null || keyBytes.length != VaultKeyDerivation.KEY_BYTES) {
            throw new IllegalArgumentException("Invalid vault master key length");
        }
        Objects.requireNonNull(doc, "doc");
        wipeBytes(this.masterKey);
        this.masterKey = Arrays.copyOf(keyBytes, keyBytes.length);
        this.document = doc;
        this.unlocked = true;
        this.lastActivityElapsedMs = clock.elapsedRealtimeMs();
        rescheduleTimeoutLocked();
    }

    public synchronized boolean isUnlocked() {
        if (!unlocked) {
            return false;
        }
        if (isTimeoutExpiredLocked()) {
            lockInternal(LockReason.INACTIVITY_TIMEOUT);
            return false;
        }
        return true;
    }

    public synchronized VaultDocument getDocument() {
        if (!isUnlocked()) {
            return null;
        }
        return document;
    }

    public synchronized void updateDocument(VaultDocument updated) {
        Objects.requireNonNull(updated, "updated");
        if (!isUnlocked()) {
            throw new IllegalStateException("Vault session is locked");
        }
        this.document = updated;
        this.lastActivityElapsedMs = clock.elapsedRealtimeMs();
        rescheduleTimeoutLocked();
    }

    /**
     * Returns a fresh defensive copy of the unlocked 32-byte master key.
     * Caller MUST wipe the returned array with {@link #wipeBytes(byte[])} in a {@code finally} block.
     */
    public synchronized byte[] copyMasterKey() {
        if (!isUnlocked() || masterKey == null) {
            throw new IllegalStateException("Vault session is locked");
        }
        return Arrays.copyOf(masterKey, masterKey.length);
    }

    public synchronized long getInactivityTimeoutMs() {
        return inactivityTimeoutMs;
    }

    public synchronized void setInactivityTimeoutMs(long timeoutMs) {
        this.inactivityTimeoutMs = clampTimeout(timeoutMs);
        if (unlocked) {
            if (isTimeoutExpiredLocked()) {
                lockInternal(LockReason.INACTIVITY_TIMEOUT);
            } else {
                rescheduleTimeoutLocked();
            }
        }
    }

    public synchronized boolean isLockOnBackground() {
        return lockOnBackground;
    }

    public synchronized void setLockOnBackground(boolean lockOnBackground) {
        this.lockOnBackground = lockOnBackground;
    }

    public synchronized boolean isInForeground() {
        return inForeground;
    }

    public synchronized void onForeground() {
        inForeground = true;
        if (unlocked) {
            if (isTimeoutExpiredLocked()) {
                lockInternal(LockReason.INACTIVITY_TIMEOUT);
            } else {
                rescheduleTimeoutLocked();
            }
        }
    }

    public synchronized void onBackground() {
        inForeground = false;
        if (!unlocked) {
            return;
        }
        if (lockOnBackground) {
            lockInternal(LockReason.BACKGROUND);
        } else if (isTimeoutExpiredLocked()) {
            lockInternal(LockReason.INACTIVITY_TIMEOUT);
        }
    }

    public synchronized void onScreenOff() {
        if (unlocked) {
            lockInternal(LockReason.SCREEN_OFF);
        }
    }

    public synchronized void onUserInteraction() {
        if (!unlocked) {
            return;
        }
        if (isTimeoutExpiredLocked()) {
            lockInternal(LockReason.INACTIVITY_TIMEOUT);
            return;
        }
        lastActivityElapsedMs = clock.elapsedRealtimeMs();
        rescheduleTimeoutLocked();
    }

    public synchronized void onActivityDestroyed() {
        inForeground = false;
        lockInternal(LockReason.ACTIVITY_DESTROYED);
    }

    public synchronized void lock() {
        lockInternal(LockReason.MANUAL);
    }

    public synchronized void lock(LockReason reason) {
        lockInternal(reason == null ? LockReason.MANUAL : reason);
    }

    /** Package-private for unit tests verifying the internal buffer is zeroed in place. */
    synchronized byte[] internalKeyBufferForTest() {
        return masterKey;
    }

    private boolean isTimeoutExpiredLocked() {
        long elapsed = clock.elapsedRealtimeMs() - lastActivityElapsedMs;
        return elapsed >= inactivityTimeoutMs;
    }

    private void rescheduleTimeoutLocked() {
        cancelPendingTimeoutLocked();
        long elapsed = Math.max(0L, clock.elapsedRealtimeMs() - lastActivityElapsedMs);
        long remaining = Math.max(0L, inactivityTimeoutMs - elapsed);
        pendingTimeout = scheduler.schedule(remaining, this::checkInactivityTimeout);
    }

    private void checkInactivityTimeout() {
        synchronized (this) {
            if (!unlocked) {
                return;
            }
            if (isTimeoutExpiredLocked()) {
                lockInternal(LockReason.INACTIVITY_TIMEOUT);
            } else {
                rescheduleTimeoutLocked();
            }
        }
    }

    private void cancelPendingTimeoutLocked() {
        if (pendingTimeout != null) {
            pendingTimeout.cancel();
            pendingTimeout = null;
        }
    }

    private void lockInternal(LockReason reason) {
        cancelPendingTimeoutLocked();
        boolean wasUnlocked = unlocked;
        wipeBytes(masterKey);
        masterKey = null;
        document = null;
        unlocked = false;
        lastActivityElapsedMs = 0L;
        if (wasUnlocked && lockListener != null) {
            lockListener.onVaultLocked(reason);
        }
    }

    public static void wipeBytes(byte[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    public static void wipeChars(char[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, '\0');
        }
    }

    /**
     * Copies characters out of an Android {@link Editable} into a fresh {@code char[]}
     * without creating an intermediate {@link String}, and clears the {@link Editable}.
     * Caller must wipe the returned array with {@link #wipeChars(char[])} in a {@code finally} block.
     */
    public static char[] extractAndClear(Editable editable) {
        if (editable == null) {
            return new char[0];
        }
        int len = editable.length();
        char[] out = new char[len];
        if (len > 0) {
            editable.getChars(0, len, out, 0);
            editable.clear();
        }
        return out;
    }

    /**
     * Registers a {@link BroadcastReceiver} for {@link Intent#ACTION_SCREEN_OFF} that locks
     * this session guard immediately when the device screen turns off.
     */
    public static BroadcastReceiver registerScreenOffReceiver(Context context, VaultSessionGuard guard) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(guard, "guard");
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent != null && Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    guard.onScreenOff();
                }
            }
        };
        context.registerReceiver(receiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        return receiver;
    }

    private static final class MainHandlerScheduler implements Scheduler {
        private final Handler handler = new Handler(Looper.getMainLooper());

        @Override
        public Cancellable schedule(long delayMs, Runnable task) {
            handler.postDelayed(task, Math.max(0L, delayMs));
            return () -> handler.removeCallbacks(task);
        }
    }

    @Override
    public String toString() {
        return "VaultSessionGuard{unlocked=" + unlocked
                + ", inForeground=" + inForeground
                + ", timeoutMs=" + inactivityTimeoutMs + "}";
    }
}
