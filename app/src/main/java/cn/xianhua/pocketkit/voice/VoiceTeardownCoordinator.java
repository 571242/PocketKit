package cn.xianhua.pocketkit.voice;

/**
 * Pure-Java lifecycle coordinator that tracks active background voice workers and ensures
 * owned resources are released exactly once after the last active worker exits (or immediately
 * if no worker is running when destroy is requested).
 */
public final class VoiceTeardownCoordinator {
    private int activeWorkers;
    private boolean destroyRequested;
    private boolean released;
    private Runnable pendingRelease;

    /**
     * Attempts to register a background worker as active.
     *
     * @return {@code true} if the worker may proceed; {@code false} if teardown has already been
     *     requested and the worker must abort without touching owned resources.
     */
    public synchronized boolean tryEnterWorker() {
        if (destroyRequested) {
            return false;
        }
        activeWorkers++;
        return true;
    }

    /**
     * Marks a previously entered worker as finished. If teardown was requested while this worker
     * was active and this was the last active worker, runs the deferred release callback outside
     * the coordinator lock.
     */
    public void exitWorker() {
        Runnable toRun = null;
        synchronized (this) {
            if (activeWorkers <= 0) {
                return;
            }
            activeWorkers--;
            if (destroyRequested && activeWorkers == 0 && !released) {
                released = true;
                toRun = pendingRelease;
                pendingRelease = null;
            }
        }
        if (toRun != null) {
            toRun.run();
        }
    }

    /**
     * Requests teardown. If no worker is currently active, {@code releaseResources} runs
     * immediately on the caller thread (outside the coordinator lock); otherwise it is deferred
     * until the last active worker calls {@link #exitWorker()}. Subsequent calls are ignored.
     */
    public void requestDestroy(Runnable releaseResources) {
        Runnable toRun = null;
        synchronized (this) {
            if (destroyRequested) {
                return;
            }
            destroyRequested = true;
            if (activeWorkers == 0 && !released) {
                released = true;
                toRun = releaseResources;
            } else {
                pendingRelease = releaseResources;
            }
        }
        if (toRun != null) {
            toRun.run();
        }
    }

    public synchronized boolean isDestroyRequested() {
        return destroyRequested;
    }

    public synchronized int activeWorkerCount() {
        return activeWorkers;
    }
}
