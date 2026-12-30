package cn.xianhua.pocketkit.uvc;

import java.util.List;

import cn.xianhua.pocketkit.ToolCatalog;
import cn.xianhua.pocketkit.UvcMonitorActivity;

/**
 * Standalone desktop JVM harness verifying U01 (UvcMonitorActivity) registration,
 * desktop-safe reflection without native library loading, UVC mode negotiation,
 * and pure-Java USB path/class helpers.
 */
public final class UvcMonitorUnitTest {

    public static void main(String[] args) {
        activitySupportsAndLimitationAreDesktopSafe();
        catalogRegistersU01InDeviceCategoryWithKeywords();
        negotiates1080pMjpegFirstThenFallsBackTo720pAndYuyv();
        fallbackPlanWorksWithEmptyOrInvalidDescriptor();
        preferredModeIsAttemptedFirst();
        parsesUsbPathCorrectly();
        identifiesUvcVideoClass();
        System.out.println("PASS: UvcMonitorUnitTest (7/7 assertions passed)");
    }

    private static void activitySupportsAndLimitationAreDesktopSafe() {
        check(UvcMonitorActivity.supports("U01"), "supports(U01) should be true");
        check(!UvcMonitorActivity.supports("D01"), "supports(D01) should be false");
        check(!UvcMonitorActivity.supports(null), "supports(null) should be false");
        check(!UvcMonitorActivity.limitation("U01").trim().isEmpty(), "limitation(U01) should be non-empty");
        check("".equals(UvcMonitorActivity.limitation("D01")), "limitation(D01) should be empty");
    }

    private static void catalogRegistersU01InDeviceCategoryWithKeywords() {
        check("设备测量".equals(ToolCatalog.category("U01", "")), "U01 should be in 设备测量");
        String kw = ToolCatalog.keywords("U01").toLowerCase();
        check(kw.contains("uvc"), "keywords should contain uvc");
        check(kw.contains("hdmi"), "keywords should contain hdmi");
        check(kw.contains("capture card"), "keywords should contain capture card");
        check(kw.contains("portable display"), "keywords should contain portable display");
        check(kw.contains("ms2109"), "keywords should contain ms2109");
        check(kw.contains("ms2130"), "keywords should contain ms2130");
    }

    private static void negotiates1080pMjpegFirstThenFallsBackTo720pAndYuyv() {
        String ms2130Json = "{\"formats\":["
                + "{\"index\":1,\"type\":6,\"default\":1,\"size\":[\"1920x1080\",\"1280x720\",\"640x480\"]},"
                + "{\"index\":2,\"type\":4,\"default\":1,\"size\":[\"1280x720\",\"640x480\"]}"
                + "]}";
        List<UvcModeNegotiator.VideoMode> plan = UvcModeNegotiator.buildNegotiationPlan(ms2130Json, null);
        check(plan.size() >= 5, "plan should have at least 5 candidates");
        checkEquals(new UvcModeNegotiator.VideoMode(1920, 1080, 60, UvcModeNegotiator.FORMAT_MJPEG), plan.get(0));
        checkEquals(new UvcModeNegotiator.VideoMode(1920, 1080, 30, UvcModeNegotiator.FORMAT_MJPEG), plan.get(1));
        checkEquals(new UvcModeNegotiator.VideoMode(1280, 720, 60, UvcModeNegotiator.FORMAT_MJPEG), plan.get(2));
        checkEquals(new UvcModeNegotiator.VideoMode(1280, 720, 30, UvcModeNegotiator.FORMAT_MJPEG), plan.get(3));
        checkEquals(new UvcModeNegotiator.VideoMode(1280, 720, 30, UvcModeNegotiator.FORMAT_YUYV), plan.get(4));
    }

    private static void fallbackPlanWorksWithEmptyOrInvalidDescriptor() {
        List<UvcModeNegotiator.VideoMode> plan = UvcModeNegotiator.buildNegotiationPlan("{bad-json", null);
        checkEquals(UvcModeNegotiator.standardFallbacks(), plan);
    }

    private static void preferredModeIsAttemptedFirst() {
        UvcModeNegotiator.VideoMode pref = new UvcModeNegotiator.VideoMode(1280, 720, 30, UvcModeNegotiator.FORMAT_YUYV);
        List<UvcModeNegotiator.VideoMode> plan = UvcModeNegotiator.buildNegotiationPlan("", pref);
        checkEquals(pref, plan.get(0));
    }

    private static void parsesUsbPathCorrectly() {
        UvcUsbHelper.UsbPath p = UvcUsbHelper.parseUsbPath("/dev/bus/usb/002/007");
        checkEquals("/dev/bus/usb", p.usbfs);
        checkEquals(2, p.busNum);
        checkEquals(7, p.devNum);

        UvcUsbHelper.UsbPath fallback = UvcUsbHelper.parseUsbPath("");
        checkEquals("/dev/bus/usb", fallback.usbfs);
        checkEquals(0, fallback.busNum);
        checkEquals(0, fallback.devNum);
    }

    private static void identifiesUvcVideoClass() {
        check(UvcUsbHelper.isUvcClass(14), "USB_CLASS_VIDEO (14) should match");
        check(!UvcUsbHelper.isUvcClass(1), "USB_CLASS_AUDIO (1) should not match");
        check(!UvcUsbHelper.isUvcClass(8), "USB_CLASS_MASS_STORAGE (8) should not match");
    }

    private static void check(boolean cond, String message) {
        if (!cond) throw new AssertionError(message);
    }

    private static void checkEquals(Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Expected <" + expected + "> but got <" + actual + ">");
        }
    }
}
