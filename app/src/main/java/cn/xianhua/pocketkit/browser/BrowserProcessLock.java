package cn.xianhua.pocketkit.browser;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.webkit.CookieManager;
import android.webkit.WebView;
import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Process-level coordinator inside :script_browser so ScriptBrowserActivity,
 * BrowserScriptsActivity, and BrowserTaskService share one persistent WebView
 * profile ("script_browser") completely isolated from :private_browser.
 */
public final class BrowserProcessLock {
    public static final String SCRIPT_PROFILE_SUFFIX = "script_browser";
    private static final long IDLE_GRACE_MS = 400L;
    private static final long STORE_FLUSH_TIMEOUT_MS = 1500L;
    private static final long COOKIE_SETTLE_DEADLINE_MS = 1200L;
    private static final long COOKIE_STABLE_WINDOW_MS = 200L;
    private static final long COOKIE_POLL_INTERVAL_MS = 100L;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final BrowserProcessCoordinator COORDINATOR =
            new BrowserProcessCoordinator(() -> Process.killProcess(Process.myPid()));

    private static boolean suffixSet;

    private BrowserProcessLock() { }

    public static synchronized void ensureWebViewProfile() {
        if (!suffixSet) {
            if (Build.VERSION.SDK_INT >= 28) {
                WebView.setDataDirectorySuffix(SCRIPT_PROFILE_SUFFIX);
            }
            WebView.setWebContentsDebuggingEnabled(false);
            suffixSet = true;
        }
    }

    private static synchronized boolean isWebViewProfileInitialized() {
        return suffixSet;
    }

    public static void uiOpened() {
        COORDINATOR.uiOpened();
    }

    public static void uiClosed() {
        COORDINATOR.uiClosed();
    }

    public static boolean hasActiveUi() {
        return COORDINATOR.hasActiveUi();
    }

    public static void setTaskServiceRunning(boolean running) {
        COORDINATOR.setTaskServiceRunning(running);
    }

    public static boolean isTaskServiceRunning() {
        return COORDINATOR.isTaskServiceRunning();
    }

    public static boolean isIdle() {
        return COORDINATOR.isIdle();
    }

    public static void cancelPendingShutdown() {
        COORDINATOR.cancelPendingShutdown();
    }

    /**
     * Schedules a cancellable idle shutdown of {@code :script_browser} when no UI activity
     * is active and {@link BrowserTaskService} is not running. Flushes pending
     * {@link BrowserScriptStore} writes and settles WebView cookies on disk before exiting.
     */
    public static void requestIdleShutdown(Context context) {
        if (!COORDINATOR.isIdle()) {
            return;
        }
        boolean webViewInitialized = isWebViewProfileInitialized();
        if (webViewInitialized) {
            try {
                CookieManager.getInstance().flush();
            } catch (Exception | LinkageError ignored) { }
        }
        final File profile = resolveProfileDir(context, webViewInitialized);
        COORDINATOR.requestIdleShutdown(onReadyToTerminate -> scheduleIdleExit(profile, onReadyToTerminate));
    }

    private static File resolveProfileDir(Context context, boolean webViewInitialized) {
        if (!webViewInitialized || context == null) {
            return null;
        }
        ApplicationInfo info = context.getApplicationInfo();
        if (info == null || info.dataDir == null || info.dataDir.isEmpty()) {
            return null;
        }
        return new File(info.dataDir, "app_webview_" + SCRIPT_PROFILE_SUFFIX);
    }

    private static BrowserProcessCoordinator.CancellationHandle scheduleIdleExit(
            File profile, Runnable onReadyToTerminate) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<Thread> settleThreadRef = new AtomicReference<>();

        final Runnable killRunnable = () -> {
            if (!cancelled.get()) {
                onReadyToTerminate.run();
            }
        };

        final Runnable graceRunnable = () -> {
            if (cancelled.get() || !COORDINATOR.isIdle()) {
                return;
            }
            boolean hasCookies = profile != null && profile.isDirectory();
            boolean hasStore = BrowserScriptStore.hasActiveInstance();
            if (!hasCookies && !hasStore) {
                killRunnable.run();
                return;
            }
            Thread settleThread = new Thread(() -> {
                if (cancelled.get()) {
                    return;
                }
                if (hasStore) {
                    BrowserScriptStore.flushActiveInstanceIfPresent(STORE_FLUSH_TIMEOUT_MS);
                }
                if (!cancelled.get() && hasCookies) {
                    settledCookies(profile, cancelled);
                }
                if (!cancelled.get() && !Thread.currentThread().isInterrupted()) {
                    MAIN_HANDLER.post(killRunnable);
                }
            }, "script-browser-idle-settle");
            settleThread.setDaemon(true);
            settleThreadRef.set(settleThread);
            if (cancelled.get()) {
                settleThreadRef.compareAndSet(settleThread, null);
                return;
            }
            settleThread.start();
        };

        MAIN_HANDLER.postDelayed(graceRunnable, IDLE_GRACE_MS);

        return () -> {
            cancelled.set(true);
            MAIN_HANDLER.removeCallbacks(graceRunnable);
            MAIN_HANDLER.removeCallbacks(killRunnable);
            Thread running = settleThreadRef.getAndSet(null);
            if (running != null) {
                running.interrupt();
            }
        };
    }

    private static void settledCookies(File profile, AtomicBoolean cancelled) {
        if (profile == null || !profile.isDirectory()) {
            return;
        }
        File cookies = new File(profile, "Default/Cookies");
        long last = -1;
        long stableSince = 0;
        long deadline = SystemClock.elapsedRealtime() + COOKIE_SETTLE_DEADLINE_MS;
        while (!cancelled.get() && SystemClock.elapsedRealtime() < deadline) {
            long now = SystemClock.elapsedRealtime();
            long stamp = cookies.lastModified();
            boolean journal = new File(profile, "Default/Cookies-journal").exists();
            if (stamp > 0 && stamp == last && !journal) {
                if (stableSince == 0) {
                    stableSince = now;
                }
                if (now - stableSince >= COOKIE_STABLE_WINDOW_MS) {
                    return;
                }
            } else {
                last = stamp;
                stableSince = 0;
            }
            try {
                Thread.sleep(COOKIE_POLL_INTERVAL_MS);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
