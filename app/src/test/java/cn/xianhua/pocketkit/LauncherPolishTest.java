package cn.xianhua.pocketkit;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM regression tests for Material 3 native-View launcher polish:
 * WCAG 2.1 AA dark/light contrast, per-tool icon differentiation, 48dp touch targets,
 * card tap-hijack fix, collapsible ProxyQuickPanel, Recents refresh, and direct sub-tool search.
 */
public final class LauncherPolishTest {

    @Test
    public void darkAndLightModeContrastMeetsWcagAa() {
        int darkAccent = 0xFF9BBCFF;
        int darkSurface = 0xFF1B293E;
        int lightAccent = 0xFF2264DC;
        int lightSurface = 0xFFFFFFFF;

        int onDarkAccent = ToolUi.onAccentColor(darkAccent);
        assertEquals(0xFF0B1A33, onDarkAccent);
        double darkButtonContrast = ToolUi.contrastRatio(onDarkAccent, darkAccent);
        assertTrue("Dark active button contrast must be >= 8.0:1, got " + darkButtonContrast,
                darkButtonContrast >= 8.0);

        int darkError = ToolUi.errorTextColor(darkSurface);
        assertEquals(0xFFF2B8B5, darkError);
        double darkErrorContrast = ToolUi.contrastRatio(darkError, darkSurface);
        assertTrue("Dark error text contrast must be >= 7.0:1, got " + darkErrorContrast,
                darkErrorContrast >= 7.0);

        int onLightAccent = ToolUi.onAccentColor(lightAccent);
        assertEquals(0xFFFFFFFF, onLightAccent);
        assertTrue("Light active button contrast must be >= 4.5:1",
                ToolUi.contrastRatio(onLightAccent, lightAccent) >= 4.5);

        int lightError = ToolUi.errorTextColor(lightSurface);
        assertEquals(0xFFB3261E, lightError);
        assertTrue("Light error text contrast must be >= 4.5:1",
                ToolUi.contrastRatio(lightError, lightSurface) >= 4.5);
    }

    @Test
    public void imageAndDailyCategoriesHaveDistinctToolIcons() throws Exception {
        Path root = TestPaths.repoRoot();
        JSONArray array = new JSONArray(TestPaths.readUtf8(root.resolve("app/src/main/assets/selected-tools.json")));

        Map<String, Set<String>> distinctKeysByCategory = new HashMap<>();
        Map<String, Integer> visibleCountByCategory = new HashMap<>();

        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.getJSONObject(i);
            String id = obj.getString("id");
            if (!ToolCatalog.visible(id)) continue;
            String category = ToolCatalog.category(id, obj.getString("category"));
            String key = ToolIconView.iconKeyFor(id, category);
            assertFalse("Icon key must not be empty for " + id, key == null || key.isEmpty());
            distinctKeysByCategory.computeIfAbsent(category, k -> new HashSet<>()).add(key);
            visibleCountByCategory.merge(category, 1, Integer::sum);
        }

        int imageVisible = visibleCountByCategory.getOrDefault("图片处理", 0);
        int imageDistinct = distinctKeysByCategory.getOrDefault("图片处理", new HashSet<>()).size();
        assertEquals("Expected 17 visible tools in 图片处理", 17, imageVisible);
        assertEquals("All 17 图片处理 tools must have distinct icon keys", imageVisible, imageDistinct);

        int dailyVisible = visibleCountByCategory.getOrDefault("日常效率", 0);
        int dailyDistinct = distinctKeysByCategory.getOrDefault("日常效率", new HashSet<>()).size();
        assertEquals("Expected 16 visible tools in 日常效率", 16, dailyVisible);
        assertEquals("All 16 日常效率 tools must have distinct icon keys", dailyVisible, dailyDistinct);
    }

    @Test
    public void all55MergedSubToolsAreDirectlySearchable() throws Exception {
        Path root = TestPaths.repoRoot();
        JSONArray array = new JSONArray(TestPaths.readUtf8(root.resolve("app/src/main/assets/selected-tools.json")));
        int aliasCount = 0;
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.getJSONObject(i);
            ToolRegistry.Entry entry = new ToolRegistry.Entry(obj);
            if (!ToolCatalog.isAlias(entry.id)) continue;
            aliasCount++;
            assertTrue("Sub-tool must be visible in search: " + entry.id,
                    ToolCatalog.visibleInSearch(entry.id, false));
            assertTrue("Sub-tool searchText must match its own name: " + entry.id,
                    entry.searchText.contains(entry.rawName.toLowerCase(Locale.ROOT)));
            assertTrue("Sub-tool searchText must match its own ID: " + entry.id,
                    entry.searchText.contains(entry.id.toLowerCase(Locale.ROOT)));
        }
        assertEquals("Expected 55 merged sub-tools directly searchable", 55, aliasCount);
    }

    @Test
    public void launcherUiAndAccessibilityContractsHold() throws Exception {
        Path root = TestPaths.repoRoot();

        String main = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java"));
        assertTrue("MainActivity overflow button must be 48x48dp",
                main.contains("updateBtn.setMinWidth(dp(48)); updateBtn.setMinHeight(dp(48));"));
        assertTrue("MainActivity card star button must be fixed 48x48dp without weight=1",
                main.contains("top.addView(star, new LinearLayout.LayoutParams(dp(48), dp(48)));"));
        assertFalse("MainActivity must not give star button weight=1",
                main.contains("top.addView(star, new LinearLayout.LayoutParams(0, -2, 1))"));
        assertTrue("MainActivity must use compact horizontal workbench strip on Home",
                main.contains("addWorkbenchStrip(workbenches)"));
        assertTrue("MainActivity must apply 1dp hairline outline and 2dp elevation to cards",
                main.contains("ToolUi.ripple(this, surface, dp(20), outline, dp(1))")
                        && main.contains("card.setElevation(dp(2))"));
        assertTrue("MainActivity must bound card and hub titles to 2 lines with ellipsis",
                main.contains("title.setMaxLines(2);") && main.contains("name.setMaxLines(2);")
                        && main.contains("TextUtils.TruncateAt.END"));
        assertTrue("MainActivity must bind per-tool icons via ToolIconView.iconKeyFor",
                main.contains("ToolIconView.iconKeyFor(e.id, e.category)"));
        assertTrue("MainActivity must mark recentsDirty in open() and check it in syncUserLists()",
                main.contains("recentsDirty = true;") && main.contains("boolean changed = recentsDirty ||"));

        String proxy = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyQuickPanel.java"));
        assertTrue("ProxyQuickPanel must default to collapsed strip",
                proxy.contains("private boolean expanded = false;")
                        && proxy.contains("detailsContainer.setVisibility(View.GONE);"));
        assertTrue("ProxyQuickPanel must use ToolUi.onAccentColor for active mode pills",
                proxy.contains("ToolUi.onAccentColor(accent)"));
        assertTrue("ProxyQuickPanel controls must meet 48dp touch target minimum",
                proxy.contains("ipText.setMinHeight(dp(48))")
                        && proxy.contains("btnSpeedTab.setMinHeight(dp(48))")
                        && proxy.contains("tv.setMinHeight(dp(48))"));

        String updateSheet = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/update/UpdateSheet.java"));
        assertTrue("UpdateSheet must use ToolUi.onAccentColor and ToolUi.errorTextColor",
                updateSheet.contains("ToolUi.onAccentColor(accent)")
                        && updateSheet.contains("ToolUi.errorTextColor(surface)"));

        String tabBar = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/WorkbenchTabBar.java"));
        assertTrue("WorkbenchTabBar tab pills must be >= 48dp",
                tabBar.contains("Math.round(48 * density)"));

        String baseTool = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/BaseToolActivity.java"));
        assertTrue("BaseToolActivity copy button must be 48dp tall",
                baseTool.contains("ToolUi.touch(copyOutputBtn, dp(48))")
                        && baseTool.contains("new LinearLayout.LayoutParams(-2, dp(48))"));
    }
}
