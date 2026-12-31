package cn.xianhua.pocketkit.mocklocation;

/**
 * Pure Java 17 command routing and foreground-promotion decision helper for
 * {@link MockLocationService#onStartCommand}.
 *
 * <p>Handles {@link #ACTION_STOP} and inactive {@link #ACTION_TOGGLE} / {@link #ACTION_FAST}
 * commands before foreground promotion, preserves the foreground promotion contract for
 * {@link #ACTION_START}, and tears down session and test providers cleanly when promotion fails.
 */
final class MockLocationCommandRouter {
    static final String ACTION_START = "cn.xianhua.pocketkit.mocklocation.START";
    static final String ACTION_STOP = "cn.xianhua.pocketkit.mocklocation.STOP";
    static final String ACTION_TOGGLE = "cn.xianhua.pocketkit.mocklocation.TOGGLE";
    static final String ACTION_FAST = "cn.xianhua.pocketkit.mocklocation.FAST";

    enum Outcome {
        STOPPED,
        STOPPED_INACTIVE,
        TOGGLED,
        SPEED_UPDATED,
        STOPPED_FOREGROUND_BLOCKED,
        ARM_FAILED,
        RUNNING
    }

    interface Host {
        boolean isSessionActive();
        boolean isSessionArmed();
        boolean startInForeground();
        boolean armSession();
        void togglePaused();
        void toggleSpeedMultiplier();
        void tickNow();
        void beginTicking();
        void updateNotification();
        void shutdown();
        void stopSelf();
    }

    private MockLocationCommandRouter() {
    }

    static Outcome dispatch(String action, Host host) {
        if (ACTION_STOP.equals(action)) {
            host.shutdown();
            return Outcome.STOPPED;
        }
        if (ACTION_TOGGLE.equals(action)) {
            if (!host.isSessionActive()) {
                host.shutdown();
                return Outcome.STOPPED_INACTIVE;
            }
            host.togglePaused();
            if (host.isSessionActive()) {
                host.beginTicking();
            }
            host.updateNotification();
            return Outcome.TOGGLED;
        }
        if (ACTION_FAST.equals(action)) {
            if (!host.isSessionActive()) {
                host.shutdown();
                return Outcome.STOPPED_INACTIVE;
            }
            host.toggleSpeedMultiplier();
            if (host.isSessionActive()) {
                host.beginTicking();
            }
            host.updateNotification();
            return Outcome.SPEED_UPDATED;
        }

        if (!host.startInForeground()) {
            host.shutdown();
            return Outcome.STOPPED_FOREGROUND_BLOCKED;
        }

        if (host.isSessionActive() && host.isSessionArmed()) {
            host.beginTicking();
            host.updateNotification();
            return Outcome.RUNNING;
        }
        if (!host.armSession()) {
            host.updateNotification();
            host.stopSelf();
            return Outcome.ARM_FAILED;
        }
        host.tickNow();
        host.beginTicking();
        host.updateNotification();
        return Outcome.RUNNING;
    }
}
