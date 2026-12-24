package cn.xianhua.pocketkit.browser;

import android.os.Build;
import android.webkit.WebView;

/**
 * Process-level coordinator inside :script_browser so ScriptBrowserActivity,
 * BrowserScriptsActivity, and BrowserTaskService share one persistent WebView
 * profile ("script_browser") completely isolated from :private_browser.
 */
public final class BrowserProcessLock {
    public static final String SCRIPT_PROFILE_SUFFIX = "script_browser";

    private static boolean suffixSet;
    private static int activeUiActivities;
    private static volatile boolean taskServiceRunning;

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

    public static synchronized void uiOpened() {
        activeUiActivities++;
    }

    public static synchronized void uiClosed() {
        if (activeUiActivities > 0) activeUiActivities--;
    }

    public static synchronized boolean hasActiveUi() {
        return activeUiActivities > 0;
    }

    public static void setTaskServiceRunning(boolean running) {
        taskServiceRunning = running;
    }

    public static boolean isTaskServiceRunning() {
        return taskServiceRunning;
    }

    public static synchronized boolean isIdle() {
        return activeUiActivities <= 0 && !taskServiceRunning;
    }
}
