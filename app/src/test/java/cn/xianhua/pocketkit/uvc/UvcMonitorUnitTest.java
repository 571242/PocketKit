package cn.xianhua.pocketkit.uvc;

import org.junit.Test;

import java.util.List;

import cn.xianhua.pocketkit.ToolCatalog;
import cn.xianhua.pocketkit.UvcMonitorActivity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests verifying U01 (UvcMonitorActivity) registration,
 * desktop-safe reflection without native library loading, UVC mode negotiation,
 * and pure-Java USB path/class helpers.
 */
public final class UvcMonitorUnitTest {

    @Test
    public void activitySupportsAndLimitationAreDesktopSafe() {
        assertTrue("supports(U01) should be true", UvcMonitorActivity.supports("U01"));
        assertFalse("supports(D01) should be false", UvcMonitorActivity.supports("D01"));
        assertFalse("supports(null) should be false", UvcMonitorActivity.supports(null));
        assertFalse("limitation(U01) should be non-empty", UvcMonitorActivity.limitation("U01").trim().isEmpty());
        assertEquals("", UvcMonitorActivity.limitation("D01"));
    }

    @Test
    public void catalogRegistersU01InDeviceCategoryWithKeywords() {
        assertEquals("设备与系统", ToolCatalog.category("U01", ""));
        String kw = ToolCatalog.keywords("U01").toLowerCase();
        assertTrue("keywords should contain uvc", kw.contains("uvc"));
        assertTrue("keywords should contain hdmi", kw.contains("hdmi"));
        assertTrue("keywords should contain capture card", kw.contains("capture card"));
        assertTrue("keywords should contain portable display", kw.contains("portable display"));
        assertTrue("keywords should contain ms2109", kw.contains("ms2109"));
        assertTrue("keywords should contain ms2130", kw.contains("ms2130"));
    }

    @Test
    public void negotiates1080pMjpegFirstThenFallsBackTo720pAndYuyv() {
        String ms2130Json = "{\"formats\":["
                + "{\"index\":1,\"type\":6,\"default\":1,\"size\":[\"1920x1080\",\"1280x720\",\"640x480\"]},"
                + "{\"index\":2,\"type\":4,\"default\":1,\"size\":[\"1280x720\",\"640x480\"]}"
                + "]}";
        List<UvcModeNegotiator.VideoMode> plan = UvcModeNegotiator.buildNegotiationPlan(ms2130Json, null);
        assertTrue("plan should have at least 5 candidates", plan.size() >= 5);
        assertEquals(new UvcModeNegotiator.VideoMode(1920, 1080, 60, UvcModeNegotiator.FORMAT_MJPEG), plan.get(0));
        assertEquals(new UvcModeNegotiator.VideoMode(1920, 1080, 30, UvcModeNegotiator.FORMAT_MJPEG), plan.get(1));
        assertEquals(new UvcModeNegotiator.VideoMode(1280, 720, 60, UvcModeNegotiator.FORMAT_MJPEG), plan.get(2));
        assertEquals(new UvcModeNegotiator.VideoMode(1280, 720, 30, UvcModeNegotiator.FORMAT_MJPEG), plan.get(3));
        assertEquals(new UvcModeNegotiator.VideoMode(1280, 720, 30, UvcModeNegotiator.FORMAT_YUYV), plan.get(4));
    }

    @Test
    public void fallbackPlanWorksWithEmptyOrInvalidDescriptor() {
        List<UvcModeNegotiator.VideoMode> plan = UvcModeNegotiator.buildNegotiationPlan("{bad-json", null);
        assertEquals(UvcModeNegotiator.standardFallbacks(), plan);
    }

    @Test
    public void preferredModeIsAttemptedFirst() {
        UvcModeNegotiator.VideoMode pref = new UvcModeNegotiator.VideoMode(1280, 720, 30, UvcModeNegotiator.FORMAT_YUYV);
        List<UvcModeNegotiator.VideoMode> plan = UvcModeNegotiator.buildNegotiationPlan("", pref);
        assertEquals(pref, plan.get(0));
    }

    @Test
    public void parsesUsbPathCorrectly() {
        UvcUsbHelper.UsbPath p = UvcUsbHelper.parseUsbPath("/dev/bus/usb/002/007");
        assertEquals("/dev/bus/usb", p.usbfs);
        assertEquals(2, p.busNum);
        assertEquals(7, p.devNum);

        UvcUsbHelper.UsbPath fallback = UvcUsbHelper.parseUsbPath("");
        assertEquals("/dev/bus/usb", fallback.usbfs);
        assertEquals(0, fallback.busNum);
        assertEquals(0, fallback.devNum);
    }

    @Test
    public void identifiesUvcVideoClass() {
        assertTrue("USB_CLASS_VIDEO (14) should match", UvcUsbHelper.isUvcClass(14));
        assertFalse("USB_CLASS_AUDIO (1) should not match", UvcUsbHelper.isUvcClass(1));
        assertFalse("USB_CLASS_MASS_STORAGE (8) should not match", UvcUsbHelper.isUvcClass(8));
    }

    @Test
    public void clampsStatusCardWidthForWideAndNarrowWindows() {
        int max420dpAt3x = 1260;
        assertEquals("wide landscape window should cap at 420dp",
                max420dpAt3x, UvcMonitorActivity.clampStatusCardWidth(2400, max420dpAt3x));
        assertEquals("exact 420dp available width should stay unchanged",
                max420dpAt3x, UvcMonitorActivity.clampStatusCardWidth(max420dpAt3x, max420dpAt3x));
        assertEquals("narrow split-screen window should shrink to available width",
                780, UvcMonitorActivity.clampStatusCardWidth(780, max420dpAt3x));
        assertEquals("zero available width should clamp to zero",
                0, UvcMonitorActivity.clampStatusCardWidth(0, max420dpAt3x));
        assertEquals("negative available width should clamp to zero",
                0, UvcMonitorActivity.clampStatusCardWidth(-64, max420dpAt3x));
        assertEquals("non-positive max width should clamp to zero",
                0, UvcMonitorActivity.clampStatusCardWidth(800, 0));
    }
}
