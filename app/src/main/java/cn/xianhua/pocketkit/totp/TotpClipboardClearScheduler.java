package cn.xianhua.pocketkit.totp;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.Objects;

/**
 * Application-scoped scheduler for the 30-second TOTP clipboard auto-clear timer.
 *
 * <p>Survives {@link TotpActivity#onDestroy()} without holding a reference to any
 * {@link android.app.Activity}, using only {@link Context#getApplicationContext()}.
 * All Android framework calls are lazily initialized so host JVM class loading
 * ({@code <clinit>}) never fails against {@code android.jar} stubs.
 */
final class TotpClipboardClearScheduler {

    interface Cancellable {
        void cancel();
    }

    interface DelayScheduler {
        Cancellable schedule(Runnable task, long delayMs);
    }

    interface Clock {
        long elapsedRealtimeMs();
    }

    interface ClipboardBridge {
        CharSequence readPrimaryClipText();

        void clearPrimaryClip();

        void overwriteEmptyText();
    }

    private static final TotpClipboardClearScheduler INSTANCE = new TotpClipboardClearScheduler(
            new MainThreadDelayScheduler(),
            SystemClock::elapsedRealtime);

    private final DelayScheduler delayScheduler;
    private final Clock clock;

    private Cancellable pendingTask;
    private String deferredCode;
    private long deferredDueElapsedMs;

    TotpClipboardClearScheduler(DelayScheduler delayScheduler, Clock clock) {
        this.delayScheduler = Objects.requireNonNull(delayScheduler, "delayScheduler");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    static TotpClipboardClearScheduler getInstance() {
        return INSTANCE;
    }

    void scheduleClear(Context context, String expectedCode, long delayMs) {
        if (context == null || expectedCode == null || expectedCode.isEmpty()) {
            return;
        }
        Context appContext = context.getApplicationContext();
        Context effectiveContext = appContext != null ? appContext : context;
        scheduleClear(
                new AndroidClipboardBridge(effectiveContext),
                expectedCode,
                delayMs,
                Build.VERSION.SDK_INT);
    }

    synchronized void scheduleClear(
            ClipboardBridge clipboard,
            String expectedCode,
            long delayMs,
            int sdkInt) {
        if (clipboard == null || expectedCode == null || expectedCode.isEmpty()) {
            return;
        }
        if (pendingTask != null) {
            pendingTask.cancel();
            pendingTask = null;
        }
        deferredCode = null;
        deferredDueElapsedMs = 0L;

        final Runnable task = new Runnable() {
            @Override
            public void run() {
                synchronized (TotpClipboardClearScheduler.this) {
                    pendingTask = null;
                    clearClipboardIfMatchesLocked(clipboard, expectedCode, sdkInt, true);
                }
            }
        };
        pendingTask = delayScheduler.schedule(task, Math.max(0L, delayMs));
    }

    void flushDeferredClearIfDue(Context context) {
        if (context == null) {
            return;
        }
        Context appContext = context.getApplicationContext();
        Context effectiveContext = appContext != null ? appContext : context;
        flushDeferredClearIfDue(new AndroidClipboardBridge(effectiveContext), Build.VERSION.SDK_INT);
    }

    synchronized void flushDeferredClearIfDue(ClipboardBridge clipboard, int sdkInt) {
        if (clipboard == null || deferredCode == null) {
            return;
        }
        if (clock.elapsedRealtimeMs() < deferredDueElapsedMs) {
            return;
        }
        String codeToCheck = deferredCode;
        deferredCode = null;
        deferredDueElapsedMs = 0L;
        clearClipboardIfMatchesLocked(clipboard, codeToCheck, sdkInt, false);
    }

    synchronized boolean hasPendingClear() {
        return pendingTask != null;
    }

    synchronized boolean hasDeferredClear() {
        return deferredCode != null;
    }

    private void clearClipboardIfMatchesLocked(
            ClipboardBridge clipboard,
            String expectedCode,
            int sdkInt,
            boolean allowDeferOnBackground) {
        CharSequence currentText = clipboard.readPrimaryClipText();
        TotpClipboardPolicy.ClearAction action =
                TotpClipboardPolicy.decideClearAction(currentText, expectedCode, sdkInt);
        switch (action) {
            case CLEAR_PRIMARY_CLIP:
                clipboard.clearPrimaryClip();
                break;
            case OVERWRITE_EMPTY_TEXT:
                clipboard.overwriteEmptyText();
                break;
            case SKIP_UNVERIFIABLE:
                if (allowDeferOnBackground) {
                    deferredCode = expectedCode;
                    deferredDueElapsedMs = clock.elapsedRealtimeMs();
                }
                break;
            case SKIP_MISMATCH:
            default:
                break;
        }
    }

    private static final class MainThreadDelayScheduler implements DelayScheduler {
        private volatile Handler handler;

        @Override
        public Cancellable schedule(Runnable task, long delayMs) {
            Handler h = ensureHandler();
            h.postDelayed(task, delayMs);
            return () -> h.removeCallbacks(task);
        }

        private Handler ensureHandler() {
            Handler current = handler;
            if (current == null) {
                synchronized (this) {
                    current = handler;
                    if (current == null) {
                        current = new Handler(Looper.getMainLooper());
                        handler = current;
                    }
                }
            }
            return current;
        }
    }

    private static final class AndroidClipboardBridge implements ClipboardBridge {
        private final Context appContext;

        AndroidClipboardBridge(Context appContext) {
            this.appContext = appContext;
        }

        @Override
        public CharSequence readPrimaryClipText() {
            ClipboardManager cm = (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                return null;
            }
            try {
                if (!cm.hasPrimaryClip()) {
                    return null;
                }
                ClipData current = cm.getPrimaryClip();
                if (current == null || current.getItemCount() == 0) {
                    return null;
                }
                return current.getItemAt(0).getText();
            } catch (RuntimeException ex) {
                return null;
            }
        }

        @Override
        public void clearPrimaryClip() {
            ClipboardManager cm = (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip();
            }
        }

        @Override
        public void overwriteEmptyText() {
            ClipboardManager cm = (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("", ""));
            }
        }
    }
}
