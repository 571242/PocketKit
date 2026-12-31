package cn.xianhua.pocketkit.lanshare;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link LanShareCommandRouter}, verifying stop and inactive
 * paths bypass foreground promotion and blocked foreground starts tear down cleanly.
 */
public final class LanShareCommandRouterTest {

    private static final class FakeHost implements LanShareCommandRouter.Host {
        boolean sessionRunning = true;
        boolean allowForegroundStart = true;
        final List<String> events = new ArrayList<>();

        @Override public boolean isSessionRunning() {
            return sessionRunning;
        }

        @Override public boolean startInForeground() {
            events.add("startInForeground:" + allowForegroundStart);
            return allowForegroundStart;
        }

        @Override public void startWatching() {
            events.add("startWatching");
        }

        @Override public void updateNotification() {
            events.add("updateNotification");
        }

        @Override public void stopSession() {
            sessionRunning = false;
            events.add("stopSession");
        }

        @Override public void stopSelf() {
            events.add("stopSelf");
        }
    }

    @Test
    public void stopActionStopsSessionAndSelfWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.sessionRunning = true;

        LanShareCommandRouter.Outcome outcome =
                LanShareCommandRouter.dispatch(LanShareCommandRouter.ACTION_STOP, host);

        assertEquals(LanShareCommandRouter.Outcome.STOPPED, outcome);
        assertFalse(host.sessionRunning);
        assertEquals(List.of("stopSession", "stopSelf"), host.events);
    }

    @Test
    public void stopActionWhenAlreadyInactiveStillCleansUpWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.sessionRunning = false;
        host.allowForegroundStart = false;

        LanShareCommandRouter.Outcome outcome =
                LanShareCommandRouter.dispatch(LanShareCommandRouter.ACTION_STOP, host);

        assertEquals(LanShareCommandRouter.Outcome.STOPPED, outcome);
        assertEquals(List.of("stopSession", "stopSelf"), host.events);
    }

    @Test
    public void inactiveSessionStopsSelfWithoutForegroundPromotion() {
        FakeHost host = new FakeHost();
        host.sessionRunning = false;
        host.allowForegroundStart = false;

        LanShareCommandRouter.Outcome outcome =
                LanShareCommandRouter.dispatch(LanShareCommandRouter.ACTION_START, host);

        assertEquals(LanShareCommandRouter.Outcome.STOPPED_INACTIVE, outcome);
        assertEquals(List.of("stopSelf"), host.events);
    }

    @Test
    public void activeStartPromotesAndStartsWatching() {
        FakeHost host = new FakeHost();
        host.sessionRunning = true;
        host.allowForegroundStart = true;

        LanShareCommandRouter.Outcome outcome =
                LanShareCommandRouter.dispatch(LanShareCommandRouter.ACTION_START, host);

        assertEquals(LanShareCommandRouter.Outcome.RUNNING, outcome);
        assertEquals(
                List.of("startInForeground:true", "startWatching", "updateNotification"),
                host.events);
    }

    @Test
    public void blockedForegroundPromotionStopsSessionAndSelf() {
        FakeHost host = new FakeHost();
        host.sessionRunning = true;
        host.allowForegroundStart = false;

        LanShareCommandRouter.Outcome outcome =
                LanShareCommandRouter.dispatch(LanShareCommandRouter.ACTION_START, host);

        assertEquals(LanShareCommandRouter.Outcome.STOPPED_FOREGROUND_BLOCKED, outcome);
        assertFalse(host.sessionRunning);
        assertEquals(
                List.of("startInForeground:false", "stopSession", "stopSelf"),
                host.events);
    }

    @Test
    public void nullActionWithActiveSessionPromotesAndRuns() {
        FakeHost host = new FakeHost();
        host.sessionRunning = true;

        LanShareCommandRouter.Outcome outcome = LanShareCommandRouter.dispatch(null, host);

        assertEquals(LanShareCommandRouter.Outcome.RUNNING, outcome);
        assertEquals(
                List.of("startInForeground:true", "startWatching", "updateNotification"),
                host.events);
    }
}
