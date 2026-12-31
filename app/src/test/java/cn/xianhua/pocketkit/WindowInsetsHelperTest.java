package cn.xianhua.pocketkit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

/** Pure JVM assertions for WindowInsetsHelper math, bar appearance flags, and activity contracts. */
public final class WindowInsetsHelperTest {
    @Test
    public void verifyWindowInsetsHelper() throws Exception {
        main(new String[0]);
    }

    public static void main(String[] args) throws Exception {
        WindowInsetsHelper.EdgeInsets merged = WindowInsetsHelper.mergeInsets(
                0, 48, 0, 64,
                84, 32, 0, 0,
                420);
        require(merged.left == 84 && merged.top == 48 && merged.right == 0 && merged.bottom == 420,
                "cutout and IME should expand matching edges");

        WindowInsetsHelper.EdgeInsets asymmetric = WindowInsetsHelper.mergeInsets(
                16, 40, 20, 96,
                0, 72, 110, 24,
                0);
        require(asymmetric.left == 16 && asymmetric.top == 72 && asymmetric.right == 110 && asymmetric.bottom == 96,
                "asymmetric right cutout and system bottom should be preserved");

        int mask = 0x8 | 0x10;
        require(WindowInsetsHelper.appearanceFlags(true, mask) == mask, "light bars should set full mask");
        require(WindowInsetsHelper.appearanceFlags(false, mask) == 0, "dark bars should clear full mask");

        Path root = args.length == 0 ? TestPaths.repoRoot() : Path.of(args[0]);
        String helperSrc = read(root, "app/src/main/java/cn/xianhua/pocketkit/WindowInsetsHelper.java");
        require(helperSrc.contains("WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()"),
                "helper must combine systemBars() and displayCutout()");
        require(helperSrc.contains("getInsetsIgnoringVisibility("),
                "helper must support getInsetsIgnoringVisibility for immersive activities");
        require(helperSrc.contains("WindowInsets.Type.ime()"), "helper must support optional IME insets");
        require(helperSrc.contains("getDisplayCutout()"), "helper must merge DisplayCutout on API 28-29");
        require(helperSrc.contains("APPEARANCE_LIGHT_STATUS_BARS")
                && helperSrc.contains("APPEARANCE_LIGHT_NAVIGATION_BARS"),
                "helper must toggle both status and navigation light bar appearance flags");

        String[] consumers = {
                "app/src/main/java/cn/xianhua/pocketkit/BaseToolActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/PrivateBrowserActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/ScriptBrowserActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/StampStudioActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/PatchEditorActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/MockLocationActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/RangefinderActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/mtkit/MtTheme.java"
        };
        for (String rel : consumers) {
            String src = read(root, rel);
            require(src.contains("WindowInsetsHelper.edgeInsets("), rel + " must use WindowInsetsHelper.edgeInsets");
            require(src.contains("WindowInsetsHelper.applySystemBarAppearance("),
                    rel + " must use WindowInsetsHelper.applySystemBarAppearance");
            require(!src.contains("APPEARANCE_LIGHT_STATUS_BARS"),
                    rel + " should delegate bar appearance flags to WindowInsetsHelper");
        }

        String privateBrowser = read(root, "app/src/main/java/cn/xianhua/pocketkit/PrivateBrowserActivity.java");
        require(!privateBrowser.contains("setPaddingRelative("),
                "PrivateBrowserActivity must use physical setPadding for screen-edge insets");
        String scriptBrowser = read(root, "app/src/main/java/cn/xianhua/pocketkit/ScriptBrowserActivity.java");
        require(!scriptBrowser.contains("setPaddingRelative("),
                "ScriptBrowserActivity must use physical setPadding for screen-edge insets");

        String rangefinder = read(root, "app/src/main/java/cn/xianhua/pocketkit/RangefinderActivity.java");
        require(rangefinder.contains("WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), false)"),
                "RangefinderActivity must clear light bar appearance flags");

        String uvcMonitor = read(root, "app/src/main/java/cn/xianhua/pocketkit/UvcMonitorActivity.java");
        require(uvcMonitor.contains("WindowInsetsHelper.edgeInsetsIgnoringVisibility("),
                "UvcMonitorActivity must use WindowInsetsHelper.edgeInsetsIgnoringVisibility");
        require(uvcMonitor.contains("WindowInsetsHelper.applySystemBarAppearance(controller, false)"),
                "UvcMonitorActivity must clear light bar appearance flags in immersive mode");
        require(!uvcMonitor.contains("setPaddingRelative("),
                "UvcMonitorActivity must use physical setPadding for screen-edge insets");
        require(!uvcMonitor.contains("APPEARANCE_LIGHT_STATUS_BARS"),
                "UvcMonitorActivity should delegate bar appearance flags to WindowInsetsHelper");

        String mtTheme = read(root, "app/src/main/java/cn/xianhua/pocketkit/mtkit/MtTheme.java");
        require(mtTheme.contains("Build.VERSION.SDK_INT < 35"),
                "MtTheme.createFullscreenDialog must guard bar color setters below API 35");

        System.out.println("WindowInsetsHelperTest PASS: helper math, flags, and 9 consumer contracts verified");
    }

    private static String read(Path root, String relative) throws Exception {
        return new String(Files.readAllBytes(root.resolve(relative)), StandardCharsets.UTF_8);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
