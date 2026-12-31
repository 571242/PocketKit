package cn.xianhua.pocketkit.browser;

/**
 * Pure Java 17 process lifecycle and cancellable idle-shutdown coordinator for
 * {@code :script_browser}.
 *
 * <p>Tracks active UI activities and background service state, cancelling any pending
 * idle shutdown immediately when a UI activity opens or the background service starts.
 */
final class BrowserProcessCoordinator {
    interface CancellationHandle {
        void cancel();
    }

    interface Scheduler {
        CancellationHandle schedule(Runnable onReadyToTerminate);
    }

    interface ProcessTerminator {
        void terminateProcess();
    }

    private final ProcessTerminator terminator;
    private int activeUiActivities;
    private boolean taskServiceRunning;
    private long shutdownGeneration;
    private boolean shutdownScheduled;
    private CancellationHandle pendingShutdown;

    BrowserProcessCoordinator(ProcessTerminator terminator) {
        this.terminator = terminator;
    }

    void uiOpened() {
        CancellationHandle toCancel;
        synchronized (this) {
            activeUiActivities++;
            toCancel = clearPendingShutdownLocked();
        }
        if (toCancel != null) {
            toCancel.cancel();
        }
    }

    synchronized void uiClosed() {
        if (activeUiActivities > 0) {
            activeUiActivities--;
        }
    }

    synchronized boolean hasActiveUi() {
        return activeUiActivities > 0;
    }

    void setTaskServiceRunning(boolean running) {
        CancellationHandle toCancel = null;
        synchronized (this) {
            taskServiceRunning = running;
            if (running) {
                toCancel = clearPendingShutdownLocked();
            }
        }
        if (toCancel != null) {
            toCancel.cancel();
        }
    }

    synchronized boolean isTaskServiceRunning() {
        return taskServiceRunning;
    }

    synchronized boolean isIdle() {
        return activeUiActivities <= 0 && !taskServiceRunning;
    }

    void cancelPendingShutdown() {
        CancellationHandle toCancel;
        synchronized (this) {
            toCancel = clearPendingShutdownLocked();
        }
        if (toCancel != null) {
            toCancel.cancel();
        }
    }

    boolean requestIdleShutdown(Scheduler scheduler) {
        final long gen;
        synchronized (this) {
            if (!isIdle()) {
                return false;
            }
            if (shutdownScheduled) {
                return true;
            }
            gen = ++shutdownGeneration;
            shutdownScheduled = true;
        }
        CancellationHandle handle = scheduler.schedule(() -> finishIdleShutdown(gen));
        boolean cancelImmediately = false;
        synchronized (this) {
            if (shutdownScheduled && shutdownGeneration == gen && isIdle()) {
                pendingShutdown = handle;
            } else {
                cancelImmediately = true;
            }
        }
        if (cancelImmediately && handle != null) {
            handle.cancel();
        }
        return true;
    }

    private void finishIdleShutdown(long gen) {
        boolean shouldTerminate;
        synchronized (this) {
            shouldTerminate = shutdownScheduled && shutdownGeneration == gen && isIdle();
            if (shouldTerminate) {
                shutdownScheduled = false;
                pendingShutdown = null;
            }
        }
        if (shouldTerminate) {
            terminator.terminateProcess();
        }
    }

    private CancellationHandle clearPendingShutdownLocked() {
        shutdownGeneration++;
        shutdownScheduled = false;
        CancellationHandle handle = pendingShutdown;
        pendingShutdown = null;
        return handle;
    }
}
