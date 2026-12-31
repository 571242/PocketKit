package cn.xianhua.pocketkit.mocklocation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link MockLocationCommandRouter}, verifying stop and inactive
 * notification controls bypass foreground promotion while active start preserves promotion and
 * cleans up on failure.
 */
public final class MockLocationCommandRouterTest {

    private static final class FakeHost implements MockLocationCommandRouter.Host {
        boolean sessionActive;
        boolean sessionArmed;
        boolean allowForegroundStart = true;
        boolean allowArm = true;
        final List<String> events = new ArrayList<>();

        @Override public boolean isSessionActive() {
            return sessionActive;
        }

        @Override public boolean isSessionArmed() {
            return sessionArmed;
        }

        @Override public boolean startInForeground() {
            events.add("startInForeground:" + allowForegroundStart);
            return allowForegroundStart;
        }

        @Override public boolean armSession() {
            events.add("armSession:" + allowArm);
            if (allowArm) {
                sessionActive = true;
                sessionArmed = true;
            }
            return allowArm;
        }

        @Override public void togglePaused() {
            events.add("togglePaused");
        }

        @Override public void toggleSpeedMultiplier() {
            events.add("toggleSpeedMultiplier");
        }

        @Override public void tickNow() {
            events.add("tickNow");
        }

        @Override public void beginTicking() {
            events.add("beginTicking");
        }

        @Override public void updateNotification() {
            events.add("updateNotification");
        }

        @Override public void shutdown() {
            sessionActive = false;
            sessionArmed = false;
            events.add("shutdown");
        }

        @Override public void stopSelf() {
            events.add("stopSelf");
        }
    }

    @Test
    public void stopActionShutsDownWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.sessionActive = true;
        host.sessionArmed = true;
        host.allowForegroundStart = false;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_STOP, host);

        assertEquals(MockLocationCommandRouter.Outcome.STOPPED, outcome);
        assertFalse(host.sessionActive);
        assertFalse(host.sessionArmed);
        assertEquals(List.of("shutdown"), host.events);
    }

    @Test
    public void inactiveToggleShutsDownWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.sessionActive = false;
        host.allowForegroundStart = false;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_TOGGLE, host);

        assertEquals(MockLocationCommandRouter.Outcome.STOPPED_INACTIVE, outcome);
        assertEquals(List.of("shutdown"), host.events);
    }

    @Test
    public void inactiveFastShutsDownWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.sessionActive = false;
        host.allowForegroundStart = false;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_FAST, host);

        assertEquals(MockLocationCommandRouter.Outcome.STOPPED_INACTIVE, outcome);
        assertEquals(List.of("shutdown"), host.events);
    }

    @Test
    public void activeToggleUpdatesPauseAndNotificationWithoutRePromoting() {
        FakeHost host = new FakeHost();
        host.sessionActive = true;
        host.sessionArmed = true;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_TOGGLE, host);

        assertEquals(MockLocationCommandRouter.Outcome.TOGGLED, outcome);
        assertEquals(List.of("togglePaused", "beginTicking", "updateNotification"), host.events);
    }

    @Test
    public void activeFastUpdatesMultiplierAndNotificationWithoutRePromoting() {
        FakeHost host = new FakeHost();
        host.sessionActive = true;
        host.sessionArmed = true;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_FAST, host);

        assertEquals(MockLocationCommandRouter.Outcome.SPEED_UPDATED, outcome);
        assertEquals(
                List.of("toggleSpeedMultiplier", "beginTicking", "updateNotification"),
                host.events);
    }

    @Test
    public void startActionBlockedInForegroundShutsDownAndDisarms() {
        FakeHost host = new FakeHost();
        host.allowForegroundStart = false;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_START, host);

        assertEquals(MockLocationCommandRouter.Outcome.STOPPED_FOREGROUND_BLOCKED, outcome);
        assertEquals(List.of("startInForeground:false", "shutdown"), host.events);
    }

    @Test
    public void startActionFirstRunPromotesArmsTicksAndNotifies() {
        FakeHost host = new FakeHost();

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_START, host);

        assertEquals(MockLocationCommandRouter.Outcome.RUNNING, outcome);
        assertEquals(
                List.of(
                        "startInForeground:true",
                        "armSession:true",
                        "tickNow",
                        "beginTicking",
                        "updateNotification"),
                host.events);
    }

    @Test
    public void startActionWhenAlreadyArmedPromotesAndResumesTickingWithoutRearming() {
        FakeHost host = new FakeHost();
        host.sessionActive = true;
        host.sessionArmed = true;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_START, host);

        assertEquals(MockLocationCommandRouter.Outcome.RUNNING, outcome);
        assertEquals(
                List.of("startInForeground:true", "beginTicking", "updateNotification"),
                host.events);
    }

    @Test
    public void startActionWhenArmFailsNotifiesAndStopsSelf() {
        FakeHost host = new FakeHost();
        host.allowArm = false;

        MockLocationCommandRouter.Outcome outcome =
                MockLocationCommandRouter.dispatch(MockLocationCommandRouter.ACTION_START, host);

        assertEquals(MockLocationCommandRouter.Outcome.ARM_FAILED, outcome);
        assertEquals(
                List.of("startInForeground:true", "armSession:false", "updateNotification", "stopSelf"),
                host.events);
    }
}
