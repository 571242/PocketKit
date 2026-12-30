package cn.xianhua.pocketkit.browser;

/**
 * Pure Java 17 command routing and foreground-promotion decision helper for
 * {@link BrowserTaskService#onStartCommand}.
 *
 * <p>Routes {@code store == null} and stop commands before attempting foreground
 * promotion, and stops cleanly with {@link StartResult#NOT_STICKY} when Android
 * blocks background foreground-service starts.
 */
final class BrowserTaskCommandRouter {
    static final String ACTION_START_TASK = "cn.xianhua.pocketkit.browser.START_TASK";
    static final String ACTION_START_ENABLED = "cn.xianhua.pocketkit.browser.START_ENABLED";
    static final String ACTION_STOP_TASK = "cn.xianhua.pocketkit.browser.STOP_TASK";
    static final String ACTION_STOP_ALL = "cn.xianhua.pocketkit.browser.STOP_ALL";

    enum StartResult {
        STICKY,
        NOT_STICKY
    }

    interface Host {
        boolean isStoreReady();
        boolean startInForeground();
        boolean hasActiveRunners();
        void prepareWebViewAndLock();
        void startTask(String taskId);
        void startEnabledTasks();
        void stopTask(String taskId);
        void onForegroundStartBlocked(boolean stickyNullIntent);
        void acquireWakeLock();
        void publishState();
        void stopCleanly();
    }

    private BrowserTaskCommandRouter() { }

    static StartResult dispatch(boolean nullIntent, String action, String taskId, Host host) {
        if (!host.isStoreReady()) {
            host.stopCleanly();
            return StartResult.NOT_STICKY;
        }

        // nullIntent == true indicates Android restarted this sticky service after process reclaim.
        String effectiveAction = nullIntent ? ACTION_START_ENABLED : action;

        if (ACTION_STOP_ALL.equals(effectiveAction)) {
            host.stopCleanly();
            return StartResult.NOT_STICKY;
        }

        if (ACTION_STOP_TASK.equals(effectiveAction)) {
            host.stopTask(taskId);
            if (!host.hasActiveRunners()) {
                host.stopCleanly();
                return StartResult.NOT_STICKY;
            }
            host.publishState();
            return StartResult.STICKY;
        }

        boolean isStartTask = ACTION_START_TASK.equals(effectiveAction) && !nullIntent;
        boolean isStartEnabled = ACTION_START_ENABLED.equals(effectiveAction);
        if (!isStartTask && !isStartEnabled) {
            if (!host.hasActiveRunners()) {
                host.stopCleanly();
                return StartResult.NOT_STICKY;
            }
            host.publishState();
            return StartResult.STICKY;
        }

        if (!host.startInForeground()) {
            host.onForegroundStartBlocked(nullIntent);
            host.stopCleanly();
            return StartResult.NOT_STICKY;
        }

        host.prepareWebViewAndLock();
        if (isStartTask) {
            host.startTask(taskId);
        } else {
            host.startEnabledTasks();
        }

        if (!host.hasActiveRunners()) {
            host.stopCleanly();
            return StartResult.NOT_STICKY;
        }
        host.acquireWakeLock();
        host.publishState();
        return StartResult.STICKY;
    }
}
