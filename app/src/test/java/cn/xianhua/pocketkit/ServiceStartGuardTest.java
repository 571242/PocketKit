package cn.xianhua.pocketkit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import cn.xianhua.pocketkit.browser.BrowserTaskService;
import cn.xianhua.pocketkit.proxy.PocketVpnService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link ServiceStartGuard} and null-safe guarded entry points.
 */
public final class ServiceStartGuardTest {

    @Test
    public void guardReturnsOkWhenOperationSucceeds() {
        AtomicBoolean ran = new AtomicBoolean(false);
        ServiceStartGuard.Result result = ServiceStartGuard.guard(() -> ran.set(true));

        assertTrue(ran.get());
        assertTrue(result.succeeded());
        assertFalse(result.isBlocked());
        assertNull(result.error());
        assertEquals("", result.errorMessage());
    }

    @Test
    public void guardCatchesIllegalStateExceptionAndReturnsBlocked() {
        IllegalStateException boom = new IllegalStateException("Not allowed to start service");
        ServiceStartGuard.Result result = ServiceStartGuard.guard(() -> {
            throw boom;
        });

        assertFalse(result.succeeded());
        assertTrue(result.isBlocked());
        assertSame(boom, result.error());
        assertEquals("Not allowed to start service", result.errorMessage());
    }

    @Test
    public void guardCatchesSecurityExceptionWithNoMessageUsingSimpleClassName() {
        SecurityException boom = new SecurityException();
        ServiceStartGuard.Result result = ServiceStartGuard.guard(() -> {
            throw boom;
        });

        assertFalse(result.succeeded());
        assertTrue(result.isBlocked());
        assertSame(boom, result.error());
        assertEquals("SecurityException", result.errorMessage());
    }

    @Test
    public void guardHandlesNullOperationAndNullAndroidArgumentsSafely() {
        ServiceStartGuard.Result nullOp = ServiceStartGuard.guard(null);
        assertTrue(nullOp.isBlocked());
        assertNotNull(nullOp.error());

        assertTrue(ServiceStartGuard.startForegroundService(null, null).isBlocked());
        assertTrue(ServiceStartGuard.startService(null, null).isBlocked());
        assertTrue(ServiceStartGuard.stopService(null, null).isBlocked());
        assertTrue(ServiceStartGuard.startForeground(null, 1, null, 0).isBlocked());
    }

    @Test
    public void staticServiceLaunchHelpersReturnFalseOnNullContextWithoutThrowing() {
        assertFalse(PocketVpnService.start(null));
        assertFalse(PocketVpnService.stop(null));
        assertFalse(PocketVpnService.reload(null));
        assertFalse(BrowserTaskService.stopTask(null, "task-1"));
    }
}
