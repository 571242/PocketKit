package cn.xianhua.pocketkit;

import android.content.res.Configuration;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM tests for {@link ToolUi.Palette} WCAG contrast tokens, dark-mode accent foregrounds,
 * live {@code onConfigurationChanged} handling across all {@code uiMode} Activities in
 * {@code AndroidManifest.xml}, and outlined dialog surfaces in {@link LabsSheet} and
 * {@link cn.xianhua.pocketkit.update.UpdateSheet}.
 */
public final class ThemeContrastAndSwitchingTest {

    @Test
    public void paletteLightAndDarkTokensMeetWcagContrastRatios() {
        ToolUi.Palette light = ToolUi.Palette.of(false);
        ToolUi.Palette dark = ToolUi.Palette.of(true);

        assertFalse(light.dark);
        assertTrue(dark.dark);
        assertEquals(light, ToolUi.Palette.fromUiMode(Configuration.UI_MODE_NIGHT_NO));
        assertEquals(dark, ToolUi.Palette.fromUiMode(Configuration.UI_MODE_NIGHT_YES));

        // Accent foreground contrast: >= 5.35:1 in light mode, >= 9.12:1 in dark mode (WCAG AA >= 4.5:1)
        assertEquals(0xFFFFFFFF, light.onAccent);
        assertEquals(0xFF0B1A33, dark.onAccent);
        double lightAccentRatio = ToolUi.contrastRatio(light.onAccent, light.accent);
        double darkAccentRatio = ToolUi.contrastRatio(dark.onAccent, dark.accent);
        assertTrue("Light onAccent/accent contrast must be >= 5.30 (WCAG AA >= 4.5), was " + lightAccentRatio,
                lightAccentRatio >= 5.30);
        assertTrue("Dark onAccent/accent contrast must be >= 9.10 (WCAG AAA >= 7.0), was " + darkAccentRatio,
                darkAccentRatio >= 9.10);

        // Danger red stays white while dark pale accent uses deep navy
        assertEquals(0xFFFFFFFF, ToolUi.onAccentColor(0xFFB3261E));
        assertEquals(0xFF0B1A33, ToolUi.onAccentColor(0xFF9BBCFF));

        // Primary ink and error tokens remain readable on all surface tokens
        assertTrue(ToolUi.contrastRatio(light.ink, light.surface) >= 4.5);
        assertTrue(ToolUi.contrastRatio(light.ink, light.surfaceTonal) >= 4.5);
        assertTrue(ToolUi.contrastRatio(light.ink, light.base) >= 4.5);
        assertTrue(ToolUi.contrastRatio(light.error, light.surface) >= 4.5);

        assertTrue(ToolUi.contrastRatio(dark.ink, dark.surface) >= 4.5);
        assertTrue(ToolUi.contrastRatio(dark.ink, dark.surfaceTonal) >= 4.5);
        assertTrue(ToolUi.contrastRatio(dark.ink, dark.base) >= 4.5);
        assertTrue(ToolUi.contrastRatio(dark.error, dark.surface) >= 4.5);

        // Dialog tonal surfaces separate cleanly from default AlertDialog white / dark surfaces
        assertNotEquals("Light surfaceTonal must differ from white surface", light.surface, light.surfaceTonal);
        assertNotEquals("Dark surfaceTonal must differ from dark surface", dark.surface, dark.surfaceTonal);
    }

    @Test
    public void noHardcodedWhiteOnAccentFillsInAuditedActivities() throws Exception {
        Path root = TestPaths.repoRoot();

        String proxy = read(root, "app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyActivity.java");
        assertFalse("ProxyActivity must not hardcode Color.WHITE on accent controls",
                proxy.contains("Color.WHITE"));
        assertTrue("ProxyActivity must use ToolUi.onAccentColor",
                proxy.contains("ToolUi.onAccentColor("));

        String browserScripts = read(root, "app/src/main/java/cn/xianhua/pocketkit/BrowserScriptsActivity.java");
        assertFalse("BrowserScriptsActivity must not hardcode Color.WHITE on accent/bg controls",
                browserScripts.contains("Color.WHITE"));
        assertTrue("BrowserScriptsActivity must compute foreground with ToolUi.onAccentColor(bg)",
                browserScripts.contains("ToolUi.onAccentColor(bg)"));

        String scriptBrowser = read(root, "app/src/main/java/cn/xianhua/pocketkit/ScriptBrowserActivity.java");
        assertFalse("ScriptBrowserActivity must not hardcode Color.WHITE on statusPill or badge",
                scriptBrowser.contains("Color.WHITE"));
        assertTrue("ScriptBrowserActivity must use ToolUi.onAccentColor(accent)",
                scriptBrowser.contains("ToolUi.onAccentColor(accent)"));

        String uvc = read(root, "app/src/main/java/cn/xianhua/pocketkit/UvcMonitorActivity.java");
        assertFalse("UvcMonitorActivity statusActionBtn must not hardcode Color.WHITE",
                uvc.contains("ToolUi.text(statusActionBtn, Color.WHITE"));
        assertTrue("UvcMonitorActivity statusActionBtn must use ToolUi.onAccentColor",
                uvc.contains("ToolUi.text(statusActionBtn, ToolUi.onAccentColor(accentColor)"));
    }

    @Test
    public void everyUiModeActivityInManifestHandlesOnConfigurationChanged() throws Exception {
        Path root = TestPaths.repoRoot();
        String manifest = read(root, "app/src/main/AndroidManifest.xml");

        Pattern activityPattern = Pattern.compile("<activity\\b[^>]*>", Pattern.DOTALL);
        Pattern namePattern = Pattern.compile("android:name=\"([^\"]+)\"");
        Pattern configPattern = Pattern.compile("android:configChanges=\"([^\"]+)\"");

        List<String> uiModeActivities = new ArrayList<>();
        Matcher matcher = activityPattern.matcher(manifest);
        while (matcher.find()) {
            String tag = matcher.group();
            Matcher cfgMatcher = configPattern.matcher(tag);
            if (!cfgMatcher.find() || !cfgMatcher.group(1).contains("uiMode")) {
                continue;
            }
            Matcher nameMatcher = namePattern.matcher(tag);
            assertTrue("Activity tag with uiMode must declare android:name: " + tag, nameMatcher.find());
            uiModeActivities.add(nameMatcher.group(1));
        }

        assertTrue("Expected at least 8 uiMode Activities in AndroidManifest.xml, found " + uiModeActivities.size(),
                uiModeActivities.size() >= 8);

        for (String name : uiModeActivities) {
            String relativeClass = name.startsWith(".") ? name.substring(1) : name;
            String javaRelPath = "app/src/main/java/cn/xianhua/pocketkit/"
                    + relativeClass.replace('.', '/') + ".java";
            String src = read(root, javaRelPath);
            assertTrue(relativeClass + " declares uiMode in configChanges and must override onConfigurationChanged",
                    src.contains("public void onConfigurationChanged(Configuration")
                            || src.contains("public void onConfigurationChanged(android.content.res.Configuration"));
            boolean updatesBars = src.contains("WindowInsetsHelper.applySystemBarAppearance")
                    || src.contains("applyImmersiveMode()");
            assertTrue(relativeClass + " must update system bar appearance", updatesBars);
            if (!"ScreenTestActivity".equals(relativeClass)) {
                assertTrue(relativeClass + " must adopt ToolUi.Palette",
                        src.contains("ToolUi.Palette.from("));
                assertFalse(relativeClass + " must not recreate() during live theme switch",
                        src.contains("recreate()"));
            }
        }
    }

    @Test
    public void labsSheetAndUpdateSheetRenderOutlinedTonalDialogSurfaces() throws Exception {
        Path root = TestPaths.repoRoot();

        String labs = read(root, "app/src/main/java/cn/xianhua/pocketkit/LabsSheet.java");
        assertTrue("LabsSheet toggleRow must use surfaceTonal with dp(1) outline stroke",
                labs.contains("ToolUi.fill(surfaceTonal, dp(12), outline, dp(1))"));
        assertTrue("LabsSheet archived rows must use surfaceTonal with dp(1) outline stroke",
                labs.contains("ToolUi.ripple(activity, surfaceTonal, dp(12), outline, dp(1))"));

        String update = read(root, "app/src/main/java/cn/xianhua/pocketkit/update/UpdateSheet.java");
        assertTrue("UpdateSheet Labs secondary button must use surfaceTonal and dp(1) outline stroke",
                update.contains("action(\"打开实验室 / 归档工具\", surfaceTonal, accent, outline, dp(1)"));
        assertTrue("UpdateSheet Open Repository secondary button must use surfaceTonal and dp(1) outline stroke",
                update.contains("action(\"打开仓库\", surfaceTonal, accent, outline, dp(1)"));
        assertTrue("UpdateSheet action() must pass strokeColor and strokeWidth to ToolUi.ripple",
                update.contains("ToolUi.ripple(activity, background, dp(12), strokeColor, strokeWidth)"));

        String screenTest = read(root, "app/src/main/java/cn/xianhua/pocketkit/ScreenTestActivity.java");
        assertTrue("ScreenTestActivity must preserve immersive mode handling in onConfigurationChanged",
                screenTest.contains("public void onConfigurationChanged(Configuration newConfig)")
                        && screenTest.contains("applyImmersiveMode();"));
    }

    private static String read(Path root, String relativePath) throws Exception {
        return new String(Files.readAllBytes(root.resolve(relativePath)), StandardCharsets.UTF_8);
    }
}
