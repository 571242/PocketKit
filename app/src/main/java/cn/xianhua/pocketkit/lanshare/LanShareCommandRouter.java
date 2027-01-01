package cn.xianhua.pocketkit.lanshare;

/**
 * Pure Java 17 command routing and foreground-promotion decision helper for
 * {@link LanShareService#onStartCommand}.
 *
 * <p>Handles {@link #ACTION_STOP} and inactive {@link LanSession} states before
 * attempting foreground promotion, and tears down session state cleanly when
 * Android blocks {@code startForeground}.
 */
final class LanShareCommandRouter {
    static final String ACTION_START = "cn.xianhua.pocketkit.lanshare.START";
    static final String ACTION_STOP = "cn.xianhua.pocketkit.lanshare.STOP";

    enum Outcome {
        STOPPED,
        STOPPED_INACTIVE,
        STOPPED_FOREGROUND_BLOCKED,
        RUNNING
    }

    interface Host {
        boolean isSessionRunning();
        boolean startInForeground();
        void startWatching();
        void updateNotification();
        void stopSession();
        void stopSelf();
    }

    private LanShareCommandRouter() {
    }

    static Outcome dispatch(String action, Host host) {
        if (ACTION_STOP.equals(action)) {
            host.stopSession();
            host.stopSelf();
            return Outcome.STOPPED;
        }
        if (!host.isSessionRunning()) {
            host.stopSelf();
            return Outcome.STOPPED_INACTIVE;
        }
        if (!host.startInForeground()) {
            host.stopSession();
            host.stopSelf();
            return Outcome.STOPPED_FOREGROUND_BLOCKED;
        }
        host.startWatching();
        host.updateNotification();
        return Outcome.RUNNING;
    }
}
