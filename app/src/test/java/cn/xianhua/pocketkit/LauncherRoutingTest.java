package cn.xianhua.pocketkit;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.junit.Test;

/**
 * Host-JVM contract tests for unified launcher routing:
 * - Zero duplicate canonical tool IDs per rendered tab (Files, Security, and all Categories).
 * - Direct launch of 1-card categories (e.g. 影音工作台 -> V04).
 * - TotpActivity searchable and present in Security category and Security tab.
 * - 100% manifest-to-catalog parity for launcher tool activities.
 */
public final class LauncherRoutingTest {
    private static final Set<String> NON_LAUNCHER_ACTIVITIES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "MainActivity",
            "PrivateBrowserActivity",
            "BrowserScriptsActivity",
            "VoiceToolsActivity",
            "TotpQrScannerActivity",
            "AboutActivity"
    )));

    private static final Pattern ACTIVITY_NAME_PATTERN = Pattern.compile(
            "<activity\\s+[^>]*android:name=\"\\.([^\"]+)\"");

    @Test
    public void filesTabRendersExactlyFiveDistinctCanonicalTools() throws Exception {
        List<ToolRegistry.Entry> entries = loadEntries(TestPaths.repoRoot());
        List<ToolRegistry.Entry> fileTools = visibleInCategory(entries, "文件与存储");

        LauncherRouting.TabPlan plan = LauncherRouting.tabPlan(fileTools, LauncherRouting.FILES_HERO_ID);
        require(plan.hero != null && "M01".equals(plan.hero.id),
                "Files tab hero must be M01, got " + (plan.hero == null ? "null" : plan.hero.id));
        require(plan.gridTools.size() == 4,
                "Files tab grid must contain 4 remaining tools, got " + plan.gridTools.size());

        List<String> rendered = plan.renderedCanonicalIds();
        Set<String> unique = new HashSet<>(rendered);
        require(rendered.size() == 5 && unique.size() == 5,
                "Files tab must render 5 distinct canonical tool IDs with zero duplicates, got " + rendered);
        require(unique.equals(new HashSet<>(Arrays.asList("M01", "075", "076", "F02", "F03"))),
                "Unexpected Files tab tool set: " + unique);
        for (ToolRegistry.Entry gridTool : plan.gridTools) {
            require(!"M01".equals(gridTool.id), "Files tab grid must not duplicate M01 hero");
        }
    }

    @Test
    public void securityTabSeparatesVaultHeroAndTotpWithoutDuplicates() throws Exception {
        List<ToolRegistry.Entry> entries = loadEntries(TestPaths.repoRoot());
        List<ToolRegistry.Entry> securityTools = visibleInCategory(entries, "安全与隐私");

        LauncherRouting.TabPlan plan = LauncherRouting.tabPlan(securityTools, LauncherRouting.SECURITY_HERO_ID);
        require(plan.hero != null && "D06".equals(plan.hero.id),
                "Security tab hero must be D06 (VaultActivity), got " + (plan.hero == null ? "null" : plan.hero.id));
        require(plan.gridTools.size() == 4,
                "Security tab grid must contain 4 remaining tools, got " + plan.gridTools.size());

        List<String> rendered = plan.renderedCanonicalIds();
        Set<String> unique = new HashSet<>(rendered);
        require(rendered.size() == 5 && unique.size() == 5,
                "Security tab must render 5 distinct canonical tool IDs with zero duplicates, got " + rendered);
        require(unique.equals(new HashSet<>(Arrays.asList("D06", "D07", "A04", "D03", "N02"))),
                "Unexpected Security tab tool set: " + unique);
        boolean hasTotpInGrid = false;
        for (ToolRegistry.Entry gridTool : plan.gridTools) {
            require(!"D06".equals(gridTool.id), "Security tab grid must not duplicate D06 hero");
            if ("D07".equals(gridTool.id)) hasTotpInGrid = true;
        }
        require(hasTotpInGrid, "Security tab grid must expose D07 (TotpActivity) separately from D06");
    }

    @Test
    public void singleToolCategoryLaunchesDirectly() throws Exception {
        List<ToolRegistry.Entry> entries = loadEntries(TestPaths.repoRoot());
        ToolRegistry.Entry avDirect = LauncherRouting.singleToolForCategory(entries, "影音工作台");
        require(avDirect != null && "V04".equals(avDirect.id),
                "1-card category 影音工作台 must resolve directly to V04, got "
                        + (avDirect == null ? "null" : avDirect.id));
        require("AvWorkbenchActivity".equals(avDirect.module),
                "1-card category 影音工作台 must route to AvWorkbenchActivity, got " + avDirect.module);

        for (String category : ToolCatalog.CATEGORIES) {
            List<ToolRegistry.Entry> visible = visibleInCategory(entries, category);
            ToolRegistry.Entry single = LauncherRouting.singleToolForCategory(entries, category);
            if (visible.size() == 1) {
                require(single != null && single.id.equals(visible.get(0).id),
                        "Single-tool category " + category + " must direct-launch " + visible.get(0).id);
            } else {
                require(single == null,
                        "Multi-tool category " + category + " must not direct-launch a single tool");
            }
        }
    }

    @Test
    public void totpIsSearchableAndAppearsInSecurityCategory() throws Exception {
        List<ToolRegistry.Entry> entries = loadEntries(TestPaths.repoRoot());
        String[] queries = {"totp", "authenticator", "2fa", "动态口令", "验证器"};
        for (String query : queries) {
            boolean matched = false;
            for (ToolRegistry.Entry entry : entries) {
                if (ToolCatalog.visibleInSearch(entry.id, false)
                        && "D07".equals(entry.id)
                        && entry.searchText.contains(query.toLowerCase(Locale.ROOT))) {
                    matched = true;
                    break;
                }
            }
            require(matched, "Global search must return D07 (TotpActivity) for query: " + query);
        }
        List<ToolRegistry.Entry> security = visibleInCategory(entries, "安全与隐私");
        boolean inSecurityCategory = false;
        for (ToolRegistry.Entry entry : security) {
            if ("D07".equals(entry.id)) {
                inSecurityCategory = true;
                break;
            }
        }
        require(inSecurityCategory, "D07 (TotpActivity) must appear in 安全与隐私 category view");
    }

    @Test
    public void manifestToCatalogParityIsComplete() throws Exception {
        Path root = TestPaths.repoRoot();
        String manifest = TestPaths.readUtf8(root.resolve("app/src/main/AndroidManifest.xml"));
        List<ToolRegistry.Entry> entries = loadEntries(root);
        Set<String> catalogModules = new HashSet<>();
        for (ToolRegistry.Entry entry : entries) {
            catalogModules.add(entry.module);
        }

        Matcher matcher = ACTIVITY_NAME_PATTERN.matcher(manifest);
        Set<String> manifestActivities = new HashSet<>();
        List<String> orphaned = new ArrayList<>();
        while (matcher.find()) {
            String activityName = matcher.group(1);
            manifestActivities.add(activityName);
            if (!NON_LAUNCHER_ACTIVITIES.contains(activityName) && !catalogModules.contains(activityName)) {
                orphaned.add(activityName);
            }
        }
        require(!manifestActivities.isEmpty(), "Failed to parse activities from AndroidManifest.xml");
        require(orphaned.isEmpty(),
                "Manifest launcher tool activities missing from selected-tools.json: " + orphaned);
        for (String module : catalogModules) {
            require(manifestActivities.contains(module),
                    "Catalog module missing from AndroidManifest.xml: " + module);
        }
    }

    @Test
    public void mainActivityRoutesThroughSingleSourceOfTruth() throws Exception {
        String main = TestPaths.readUtf8(
                TestPaths.repoRoot().resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java"));
        require(!main.contains("import cn.xianhua.pocketkit.totp.TotpActivity;"),
                "MainActivity must not bypass ToolCatalog by importing TotpActivity directly");
        require(main.contains("LauncherRouting.singleToolForCategory("),
                "MainActivity.openCategory must use LauncherRouting.singleToolForCategory");

        int filesIdx = main.indexOf("private void renderFilesTab(");
        int secIdx = main.indexOf("private void renderSecurityTab(");
        int nextIdx = main.indexOf("private String previewNames(", secIdx);
        require(filesIdx > 0 && secIdx > filesIdx && nextIdx > secIdx, "Failed to locate tab renderers");

        String filesBody = main.substring(filesIdx, secIdx);
        require(filesBody.contains("LauncherRouting.tabPlan("), "renderFilesTab must use LauncherRouting.tabPlan");
        for (String duplicateCall : new String[]{"openId(\"F03\")", "openId(\"M02\")", "openId(\"076\")", "openId(\"F01\")"}) {
            require(!filesBody.contains(duplicateCall),
                    "renderFilesTab must not render duplicate shortcut card calling " + duplicateCall);
        }

        String secBody = main.substring(secIdx, nextIdx);
        require(secBody.contains("LauncherRouting.tabPlan("), "renderSecurityTab must use LauncherRouting.tabPlan");
        require(!secBody.contains("TotpActivity.class"),
                "renderSecurityTab must not hardcode TotpActivity launch outside ToolCatalog");
    }

    private static List<ToolRegistry.Entry> loadEntries(Path root) throws Exception {
        String json = TestPaths.readUtf8(root.resolve("app/src/main/assets/selected-tools.json"));
        JSONArray array = new JSONArray(json);
        List<ToolRegistry.Entry> entries = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            entries.add(new ToolRegistry.Entry(array.getJSONObject(i)));
        }
        return entries;
    }

    private static List<ToolRegistry.Entry> visibleInCategory(List<ToolRegistry.Entry> entries, String category) {
        Map<String, List<ToolRegistry.Entry>> byCategory = new LinkedHashMap<>();
        for (String cat : ToolCatalog.CATEGORIES) byCategory.put(cat, new ArrayList<>());
        for (ToolRegistry.Entry entry : entries) {
            if (entry.ready && ToolCatalog.visible(entry.id)) {
                List<ToolRegistry.Entry> bucket = byCategory.get(entry.category);
                if (bucket != null) bucket.add(entry);
            }
        }
        return byCategory.getOrDefault(category, Collections.emptyList());
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
