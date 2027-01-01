package cn.xianhua.pocketkit.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cn.xianhua.pocketkit.proxy.ProxyState;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link UpdateManager} guarded background VPN reload decisions.
 */
public final class UpdateManagerReloadTest {

    @Test
    public void skipsReloadWhenVpnIsInactive() {
        AtomicInteger calls = new AtomicInteger();

        assertFalse(UpdateManager.ReloadGuard.triggerIfEligible(
                true, ProxyState.Mode.RULE, ProxyState.Status.DISCONNECTED, () -> {
                    calls.incrementAndGet();
                    return true;
                }));
        assertFalse(UpdateManager.ReloadGuard.triggerIfEligible(
                true, ProxyState.Mode.RULE, ProxyState.Status.DISCONNECTING, () -> {
                    calls.incrementAndGet();
                    return true;
                }));
        assertFalse(UpdateManager.ReloadGuard.triggerIfEligible(
                false, ProxyState.Mode.RULE, null, () -> {
                    calls.incrementAndGet();
                    return true;
                }));
        assertEquals(0, calls.get());
    }

    @Test
    public void skipsRuleOnlyReloadWhenModeIsNotRule() {
        AtomicInteger calls = new AtomicInteger();

        assertFalse(UpdateManager.ReloadGuard.triggerIfEligible(
                false, ProxyState.Mode.GLOBAL, ProxyState.Status.CONNECTED, () -> {
                    calls.incrementAndGet();
                    return true;
                }));
        assertFalse(UpdateManager.ReloadGuard.triggerIfEligible(
                false, ProxyState.Mode.DIRECT, ProxyState.Status.CONNECTING, () -> {
                    calls.incrementAndGet();
                    return true;
                }));
        assertEquals(0, calls.get());
    }

    @Test
    public void reloadsWhenConfigSyncedEvenInGlobalModeIfVpnActive() {
        AtomicInteger calls = new AtomicInteger();

        assertTrue(UpdateManager.ReloadGuard.triggerIfEligible(
                true, ProxyState.Mode.GLOBAL, ProxyState.Status.CONNECTED, () -> {
                    calls.incrementAndGet();
                    return true;
                }));
        assertEquals(1, calls.get());
    }

    @Test
    public void skipsSilentlyWhenGuardedReloadIsBlockedInBackground() {
        AtomicInteger calls = new AtomicInteger();

        assertFalse(UpdateManager.ReloadGuard.triggerIfEligible(
                false, ProxyState.Mode.RULE, ProxyState.Status.CONNECTING, () -> {
                    calls.incrementAndGet();
                    return false;
                }));
        assertEquals(1, calls.get());
    }
}
