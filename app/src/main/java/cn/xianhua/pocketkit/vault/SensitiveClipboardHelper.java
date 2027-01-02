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

    private synchronized void clearIfStillMatching(byte[] expectedSalt, byte[] expectedDigest) {
        // Ignore stale callback if a newer copy superseded this one.
        if (this.activeSalt != expectedSalt || this.activeDigest != expectedDigest) {
            return;
        }
        try {
            CharSequence currentText = backend.getPrimaryClipText();
            if (currentText != null && currentText.length() > 0) {
                byte[] currentDigest = saltedSha256(expectedSalt, currentText);
                try {
                    if (MessageDigest.isEqual(expectedDigest, currentDigest)) {
                        if (sdkInt >= 28) {
                            backend.clearPrimaryClip();
                        } else {
                            backend.overwriteWithEmptyClip();
                        }
                    }
                } finally {
                    Arrays.fill(currentDigest, (byte) 0);
                }
            }
        } finally {
            wipeActiveDigestLocked();
            pendingClear = null;
        }
    }

    private void cancelPendingLocked() {
        if (pendingClear != null) {
            pendingClear.cancel();
            pendingClear = null;
        }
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
            if (!clipboardManager.hasPrimaryClip()) {
                return null;
            }
            ClipData clip = clipboardManager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return null;
            }
            ClipData.Item item = clip.getItemAt(0);
            return item == null ? null : item.getText();
        }

        @Override
        public void clearPrimaryClip() {
            if (sdkInt >= 28 && Build.VERSION.SDK_INT >= 28) {
                Api28Clip.clear(clipboardManager);
            } else {
                overwriteWithEmptyClip();
            }
        }

        @Override
        public void overwriteWithEmptyClip() {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("", ""));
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
