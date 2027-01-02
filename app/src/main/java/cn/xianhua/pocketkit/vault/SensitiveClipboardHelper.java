package cn.xianhua.pocketkit.vault;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;

import androidx.annotation.RequiresApi;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * Copies sensitive secrets (passwords, keys, tokens) to the Android clipboard safely:
 * <ul>
 *   <li>On API 33+, sets {@link ClipDescription#EXTRA_IS_SENSITIVE} so the system clipboard
 *       preview hides the secret text.</li>
 *   <li>Schedules an automatic clipboard clear after 30 seconds (default) using
 *       {@link ClipboardManager#clearPrimaryClip()} on API 28+ or an empty clip overwrite
 *       on API 26 and 27.</li>
 *   <li>Retains only a salted SHA-256 digest of the copied secret (never the plaintext secret)
 *       and skips clearing if the user copied different content before the timer fires.</li>
 * </ul>
 */
public final class SensitiveClipboardHelper {

    public static final long DEFAULT_CLEAR_DELAY_MS = 30_000L;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static volatile SensitiveClipboardHelper defaultInstance;

    public interface ClipboardBackend {
        void setPrimaryClip(String label, CharSequence text, boolean markSensitive);

        CharSequence getPrimaryClipText();

        void clearPrimaryClip();

        void overwriteWithEmptyClip();
    }

    public interface Cancellable {
        void cancel();
    }

    public interface Scheduler {
        Cancellable schedule(long delayMs, Runnable task);
    }

    private final ClipboardBackend backend;
    private final Scheduler scheduler;
    private final int sdkInt;

    private Cancellable pendingClear;
    private byte[] activeSalt;
    private byte[] activeDigest;
    private volatile boolean deferredClearPending;

    SensitiveClipboardHelper(ClipboardBackend backend, Scheduler scheduler, int sdkInt) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.sdkInt = sdkInt;
    }

    /**
     * Copies a sensitive secret using the shared Android clipboard helper with a 30-second
     * automatic clear timer.
     *
     * @return {@code true} if the clipboard service was available and the secret was copied.
     */
    public static boolean copySensitive(Context context, String label, CharSequence secret) {
        return copySensitive(context, label, secret, DEFAULT_CLEAR_DELAY_MS);
    }

    public static boolean copySensitive(Context context, String label, CharSequence secret, long clearDelayMs) {
        if (context == null || secret == null || secret.length() == 0) {
            return false;
        }
        ClipboardManager cm = (ClipboardManager) context.getApplicationContext()
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            return false;
        }
        SensitiveClipboardHelper helper = getDefault(context.getApplicationContext());
        if (helper == null) {
            return false;
        }
        helper.copy(label, secret, clearDelayMs);
        return true;
    }

    /**
     * Flushes any deferred clipboard clear that could not be verified while PocketKit was
     * in the background. Safe to call from {@code Activity.onWindowFocusChanged(true)}.
     */
    public static void flushPendingClearIfDue(Context context) {
        if (context == null) {
            return;
        }
        SensitiveClipboardHelper current = defaultInstance;
        if (current == null || !current.deferredClearPending) {
            return;
        }
        current.flushPendingClearIfDue();
    }

    private static SensitiveClipboardHelper getDefault(Context appContext) {
        SensitiveClipboardHelper current = defaultInstance;
        if (current != null) {
            return current;
        }
        synchronized (SensitiveClipboardHelper.class) {
            if (defaultInstance == null) {
                ClipboardManager cm = (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) {
                    return null;
                }
                defaultInstance = new SensitiveClipboardHelper(
                        new AndroidClipboardBackend(cm, Build.VERSION.SDK_INT),
                        new MainHandlerScheduler(),
                        Build.VERSION.SDK_INT);
            }
            return defaultInstance;
        }
    }

    public synchronized void copy(String label, CharSequence secret, long clearDelayMs) {
        if (secret == null || secret.length() == 0) {
            return;
        }
        cancelPendingLocked();

        boolean markSensitive = sdkInt >= 33;
        backend.setPrimaryClip(label == null ? "" : label, secret, markSensitive);

        byte[] salt = new byte[16];
        SECURE_RANDOM.nextBytes(salt);
        byte[] digest = saltedSha256(salt, secret);
        this.activeSalt = salt;
        this.activeDigest = digest;

        long delay = Math.max(0L, clearDelayMs);
        final byte[] expectedSalt = salt;
        final byte[] expectedDigest = digest;
        this.pendingClear = scheduler.schedule(delay, () -> clearIfStillMatching(expectedSalt, expectedDigest));
    }

    public synchronized void cancelPendingClear() {
        cancelPendingLocked();
    }

    public synchronized void flushPendingClearIfDue() {
        if (!deferredClearPending) {
            return;
        }
        byte[] expectedSalt = this.activeSalt;
        byte[] expectedDigest = this.activeDigest;
        if (expectedSalt == null || expectedDigest == null) {
            deferredClearPending = false;
            wipeActiveDigestLocked();
            return;
        }
        attemptClearOrDeferLocked(expectedSalt, expectedDigest, false);
    }

    synchronized boolean hasDeferredClear() {
        return deferredClearPending;
    }

    private synchronized void clearIfStillMatching(byte[] expectedSalt, byte[] expectedDigest) {
        // Ignore stale callback if a newer copy superseded this one.
        if (this.activeSalt != expectedSalt || this.activeDigest != expectedDigest) {
            return;
        }
        pendingClear = null;
        attemptClearOrDeferLocked(expectedSalt, expectedDigest, true);
    }

    private void attemptClearOrDeferLocked(byte[] expectedSalt, byte[] expectedDigest, boolean allowDefer) {
        CharSequence currentText;
        try {
            currentText = backend.getPrimaryClipText();
        } catch (RuntimeException ex) {
            currentText = null;
        }

        if (currentText == null) {
            if (allowDefer) {
                deferredClearPending = true;
            } else {
                deferredClearPending = false;
                wipeActiveDigestLocked();
            }
            return;
        }

        try {
            if (currentText.length() > 0) {
                byte[] currentDigest = saltedSha256(expectedSalt, currentText);
                try {
                    if (MessageDigest.isEqual(expectedDigest, currentDigest)) {
                        try {
                            if (sdkInt >= 28) {
                                backend.clearPrimaryClip();
                            } else {
                                backend.overwriteWithEmptyClip();
                            }
                        } catch (RuntimeException ignored) {
                            // Best-effort clear; ignore OEM clipboard security failures.
                        }
                    }
                } finally {
                    Arrays.fill(currentDigest, (byte) 0);
                }
            }
        } finally {
            deferredClearPending = false;
            wipeActiveDigestLocked();
        }
    }

    private void cancelPendingLocked() {
        if (pendingClear != null) {
            pendingClear.cancel();
            pendingClear = null;
        }
        deferredClearPending = false;
        wipeActiveDigestLocked();
    }

    private void wipeActiveDigestLocked() {
        if (activeSalt != null) {
            Arrays.fill(activeSalt, (byte) 0);
            activeSalt = null;
        }
        if (activeDigest != null) {
            Arrays.fill(activeDigest, (byte) 0);
            activeDigest = null;
        }
    }

    private static byte[] saltedSha256(byte[] salt, CharSequence text) {
        byte[] utf8 = text.toString().getBytes(StandardCharsets.UTF_8);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt);
            md.update(utf8);
            return md.digest();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        } finally {
            Arrays.fill(utf8, (byte) 0);
        }
    }

    private static final class AndroidClipboardBackend implements ClipboardBackend {
        private final ClipboardManager clipboardManager;
        private final int sdkInt;

        AndroidClipboardBackend(ClipboardManager clipboardManager, int sdkInt) {
            this.clipboardManager = clipboardManager;
            this.sdkInt = sdkInt;
        }

        @Override
        public void setPrimaryClip(String label, CharSequence text, boolean markSensitive) {
            ClipData clip = ClipData.newPlainText(label, text);
            if (markSensitive && sdkInt >= 33 && Build.VERSION.SDK_INT >= 33) {
                Api33Clip.markSensitive(clip);
            }
            clipboardManager.setPrimaryClip(clip);
        }

        @Override
        public CharSequence getPrimaryClipText() {
            try {
                if (!clipboardManager.hasPrimaryClip()) {
                    return null;
                }
                ClipData clip = clipboardManager.getPrimaryClip();
                if (clip == null || clip.getItemCount() == 0) {
                    return null;
                }
                ClipData.Item item = clip.getItemAt(0);
                return item == null ? null : item.getText();
            } catch (RuntimeException ex) {
                return null;
            }
        }

        @Override
        public void clearPrimaryClip() {
            try {
                if (sdkInt >= 28 && Build.VERSION.SDK_INT >= 28) {
                    Api28Clip.clear(clipboardManager);
                } else {
                    overwriteWithEmptyClip();
                }
            } catch (RuntimeException ignored) {
                // Best-effort clear; ignore OEM clipboard security failures.
            }
        }

        @Override
        public void overwriteWithEmptyClip() {
            try {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("", ""));
            } catch (RuntimeException ignored) {
                // Best-effort overwrite; ignore OEM clipboard security failures.
            }
        }
    }

    @RequiresApi(28)
    private static final class Api28Clip {
        static void clear(ClipboardManager cm) {
            cm.clearPrimaryClip();
        }
    }

    @RequiresApi(33)
    private static final class Api33Clip {
        static void markSensitive(ClipData clip) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
    }

    private static final class MainHandlerScheduler implements Scheduler {
        private final Handler handler = new Handler(Looper.getMainLooper());

        @Override
        public Cancellable schedule(long delayMs, Runnable task) {
            handler.postDelayed(task, Math.max(0L, delayMs));
            return () -> handler.removeCallbacks(task);
        }
    }
}
