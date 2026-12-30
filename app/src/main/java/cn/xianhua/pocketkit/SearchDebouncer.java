package cn.xianhua.pocketkit;

/** Coalesces rapid search keystrokes onto a single delayed render while allowing immediate flushes and clean teardown. */
final class SearchDebouncer {
    static final long DEFAULT_DELAY_MS = 110L;

    interface Scheduler {
        void postDelayed(Runnable task, long delayMs);
        void removeCallbacks(Runnable task);
    }

    private final Scheduler scheduler;
    private final Runnable action;
    private final long delayMs;
    private final Runnable pendingTask;
    private boolean pending;

    SearchDebouncer(Scheduler scheduler, Runnable action) {
        this(scheduler, action, DEFAULT_DELAY_MS);
    }

    SearchDebouncer(Scheduler scheduler, Runnable action, long delayMs) {
        this.scheduler = scheduler;
        this.action = action;
        this.delayMs = delayMs;
        this.pendingTask = () -> {
            pending = false;
            this.action.run();
        };
    }

    void onQueryChanged(CharSequence query) {
        cancel();
        if (query == null || query.length() == 0) {
            action.run();
            return;
        }
        pending = true;
        scheduler.postDelayed(pendingTask, delayMs);
    }

    void runNow() {
        cancel();
        action.run();
    }

    void cancel() {
        if (pending) {
            pending = false;
            scheduler.removeCallbacks(pendingTask);
        }
    }

    boolean isPending() {
        return pending;
    }

    long delayMs() {
        return delayMs;
    }
}
