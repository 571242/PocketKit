package cn.xianhua.pocketkit;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM tests for workbench title preservation and tab-bar alignment across
 * {@link ManagerActivity}, {@link VoiceToolsActivity}, and {@link MockLocationActivity}.
 */
public final class WorkbenchUiFixesTest {

    @Test
    public void managerActivityPreservesWorkbenchTitleUnlessLocatingOrBlank() {
        assertEquals("双窗口管理器", ManagerActivity.resolveTitle(false, "双窗口管理器"));
        assertEquals("压缩与解压", ManagerActivity.resolveTitle(false, "压缩与解压"));
        assertEquals("应用管理", ManagerActivity.resolveTitle(false, "应用管理"));
        assertEquals("管理器", ManagerActivity.resolveTitle(false, null));
        assertEquals("管理器", ManagerActivity.resolveTitle(false, ""));
        assertEquals("管理器", ManagerActivity.resolveTitle(false, "   "));
        assertEquals("定位文件位置", ManagerActivity.resolveTitle(true, "双窗口管理器"));
        assertEquals("定位文件位置", ManagerActivity.resolveTitle(true, null));
    }

    @Test
    public void mockLocationMountsWorkbenchTabBarAndRemovesCustomSwitchButton() throws Exception {
        Path root = TestPaths.repoRoot();
        String src = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/MockLocationActivity.java")),
                StandardCharsets.UTF_8);
        assertTrue("MockLocationActivity must mount WorkbenchTabBar",
                src.contains("WorkbenchTabBar.create(this, toolId, surface, accent, muted)"));
        assertTrue("MockLocationActivity must respect EXTRA_HIDE_TABS",
                src.contains("WorkbenchTabBar.EXTRA_HIDE_TABS"));
        assertFalse("MockLocationActivity must not keep custom switchMode button",
                src.contains("switchMode"));
    }

    @Test
    public void voiceToolsReplacesDuplicateInnerTabBarWithSpinner() throws Exception {
        Path root = TestPaths.repoRoot();
        String src = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/VoiceToolsActivity.java")),
                StandardCharsets.UTF_8);
        assertFalse("VoiceToolsActivity must not render duplicate inputTabs pill bar",
                src.contains("inputTabs"));
        assertTrue("VoiceToolsActivity must expose inputModeSpinner for 048/V01/V02",
                src.contains("inputModeSpinner"));
    }
}
