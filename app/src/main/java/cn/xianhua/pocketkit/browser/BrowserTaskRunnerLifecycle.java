package cn.xianhua.pocketkit.browser;

/**
 * Pure Java 17 lifecycle state helper for {@link BrowserTaskService}'s per-task runner.
 *
 * <p>Coordinates WebView recreation during renderer recovery and reload calls, bounded
 * backoff when {@code createWebView()} fails, clean disposal on exhaustion or initial
 * start failure, and stale-WebView identity guards on error/page callbacks.
 *
 * @param <V> WebView handle type (real {@code android.webkit.WebView} in production or a
 *            lightweight test double on the host JVM)
 */
final class BrowserTaskRunnerLifecycle<V> {
    static final long RENDER_RECOVERY_DELAY_MS = 5_000L;
    static final long[] WEBVIEW_RETRY_BACKOFF_MS = { 5_000L, 10_000L, 20_000L };

    interface Host<V> {
        V createWebView();
        void destroyWebView(V view);
        void loadTargetUrl(V view);
        void executeScript(V view, int cycleSeq);
        void cancelScheduledCycle();
        void scheduleNextCycle();
        void cancelLoadTimeout();
        void scheduleLoadTimeout();
        void cancelRenderRecovery();
        void scheduleRenderRecovery(long delayMs);
        void onPageFinishedFlushCookies();
        void onLoadTimeout();
        void onSslError();
        void onMainFrameError(String description);
        void onRenderProcessGone(long recoveryDelayMs);
        void onWebViewInitFailedOnStart(RuntimeException error);
        void onWebViewRecoveryRetryScheduled(int attempt, int maxAttempts, long delayMs, RuntimeException error);
        void onWebViewRecoveryExhausted(RuntimeException error);
    }

    private final Host<V> host;
    private V view;
    private boolean disposed;
    private boolean bootstrapped;
    private boolean awaitingFinish;
    private int cycleSeq;
    private int createFailureCount;

    BrowserTaskRunnerLifecycle(Host<V> host) {
        this.host = host;
    }

    boolean start() {
        if (disposed) return false;
        if (!ensureWebView(true)) return false;
        loadTargetWithCurrentView();
        return true;
    }

    void reloadNow() {
        if (disposed) return;
        host.cancelScheduledCycle();
        host.cancelRenderRecovery();
        bootstrapped = false;
        loadTarget();
    }

    void onRenderRecoveryTimer() {
        if (disposed) return;
        bootstrapped = false;
        loadTarget();
    }

    void onScheduledCycleTimer(boolean reloadLoopMode) {
        if (disposed) return;
        if (reloadLoopMode || !bootstrapped || view == null) {
            loadTarget();
        } else {
            host.executeScript(view, cycleSeq);
        }
    }

    boolean loadTarget() {
        if (disposed) return false;
        if (!ensureWebView(false)) return false;
        loadTargetWithCurrentView();
        return true;
    }

    boolean ensureWebView(boolean initialStart) {
        if (disposed) return false;
        if (view != null) return true;
        try {
            V created = host.createWebView();
            if (created == null) {
                throw new IllegalStateException("createWebView returned null");
            }
            if (disposed) {
                host.destroyWebView(created);
                return false;
            }
            view = created;
            createFailureCount = 0;
            return true;
        } catch (RuntimeException ex) {
            handleCreateWebViewFailure(initialStart, ex);
            return false;
        }
    }

    private void handleCreateWebViewFailure(boolean initialStart, RuntimeException error) {
        awaitingFinish = false;
        host.cancelScheduledCycle();
        host.cancelLoadTimeout();
        host.cancelRenderRecovery();
        if (initialStart) {
            disposed = true;
            host.onWebViewInitFailedOnStart(error);
            return;
        }
        createFailureCount++;
        if (createFailureCount <= WEBVIEW_RETRY_BACKOFF_MS.length) {
            long delayMs = WEBVIEW_RETRY_BACKOFF_MS[createFailureCount - 1];
            host.onWebViewRecoveryRetryScheduled(
                    createFailureCount, WEBVIEW_RETRY_BACKOFF_MS.length, delayMs, error);
            host.scheduleRenderRecovery(delayMs);
        } else {
            disposed = true;
            host.onWebViewRecoveryExhausted(error);
        }
    }

    private void loadTargetWithCurrentView() {
        host.cancelScheduledCycle();
        host.cancelLoadTimeout();
        cycleSeq++;
        awaitingFinish = true;
        host.scheduleLoadTimeout();
        host.loadTargetUrl(view);
    }

    void onLoadTimeout() {
        if (disposed || !awaitingFinish) return;
        awaitingFinish = false;
        host.onLoadTimeout();
        host.scheduleNextCycle();
    }

    void onPageFinished(V callbackView) {
        if (disposed || callbackView != view) return;
        host.onPageFinishedFlushCookies();
        if (!awaitingFinish) return;
        awaitingFinish = false;
        host.cancelLoadTimeout();
        bootstrapped = true;
        host.executeScript(view, cycleSeq);
    }

    void onReceivedSslError(V callbackView, Runnable cancelHandler) {
        if (cancelHandler != null) {
            cancelHandler.run();
        }
        if (disposed || callbackView != view) return;
        awaitingFinish = false;
        host.cancelLoadTimeout();
        host.onSslError();
        host.scheduleNextCycle();
    }

    void onReceivedError(V callbackView, boolean isForMainFrame, String description) {
        if (disposed || callbackView != view || !isForMainFrame) return;
        awaitingFinish = false;
        host.cancelLoadTimeout();
        host.onMainFrameError(description);
        host.scheduleNextCycle();
    }

    boolean onRenderProcessGone(V callbackView) {
        if (disposed || callbackView != view) return true;
        awaitingFinish = false;
        bootstrapped = false;
        host.cancelScheduledCycle();
        host.cancelLoadTimeout();
        host.cancelRenderRecovery();
        destroyWebViewOnly();
        host.onRenderProcessGone(RENDER_RECOVERY_DELAY_MS);
        host.scheduleRenderRecovery(RENDER_RECOVERY_DELAY_MS);
        return true;
    }

    boolean isScriptResultCurrent(int resultCycleSeq) {
        return !disposed && resultCycleSeq == cycleSeq;
    }

    void destroy() {
        disposed = true;
        awaitingFinish = false;
        host.cancelScheduledCycle();
        host.cancelLoadTimeout();
        host.cancelRenderRecovery();
        destroyWebViewOnly();
    }

    private void destroyWebViewOnly() {
        V old = view;
        view = null;
        if (old != null) {
            host.destroyWebView(old);
        }
    }

    V currentView() {
        return view;
    }

    boolean isDisposed() {
        return disposed;
    }

    boolean isBootstrapped() {
        return bootstrapped;
    }

    boolean isAwaitingFinish() {
        return awaitingFinish;
    }

    int cycleSeq() {
        return cycleSeq;
    }

    int createFailureCount() {
        return createFailureCount;
    }
}
