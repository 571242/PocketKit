package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link ProxyTileService} guarded VPN start/stop fallbacks.
 */
public final class ProxyTileServiceTest {

    private static final class FakeActions implements ProxyTileService.TileClickActions {
        boolean allowStart = true;
        boolean allowStop = true;
        final List<String> events = new ArrayList<>();

        @Override public boolean stopVpn() {
            events.add("stopVpn:" + allowStop);
            return allowStop;
        }

        @Override public boolean stopVpnServiceFallback() {
            events.add("stopVpnServiceFallback");
            return true;
        }

        @Override public boolean startVpn() {
            events.add("startVpn:" + allowStart);
            return allowStart;
        }

        @Override public void openWorkbench() {
            events.add("openWorkbench");
        }

        @Override public void syncTile() {
            events.add("syncTile");
        }
    }

    @Test
    public void startClickSucceedingSyncsTileWithoutOpeningWorkbench() {
        FakeActions actions = new FakeActions();
        actions.allowStart = true;

        ProxyTileService.handleStartClick(actions);

        assertEquals(List.of("startVpn:true", "syncTile"), actions.events);
    }

    @Test
    public void startClickBlockedOpensWorkbenchAndSyncsTile() {
        FakeActions actions = new FakeActions();
        actions.allowStart = false;

        ProxyTileService.handleStartClick(actions);

        assertEquals(List.of("startVpn:false", "openWorkbench", "syncTile"), actions.events);
    }

    @Test
    public void stopClickSucceedingSyncsTileWithoutFallbackStopService() {
        FakeActions actions = new FakeActions();
        actions.allowStop = true;

        ProxyTileService.handleStopClick(actions);

        assertEquals(List.of("stopVpn:true", "syncTile"), actions.events);
    }

    @Test
    public void stopClickBlockedFallsBackToStopServiceAndSyncsTile() {
        FakeActions actions = new FakeActions();
        actions.allowStop = false;

        ProxyTileService.handleStopClick(actions);

        assertEquals(
                List.of("stopVpn:false", "stopVpnServiceFallback", "syncTile"),
                actions.events);
    }
}
