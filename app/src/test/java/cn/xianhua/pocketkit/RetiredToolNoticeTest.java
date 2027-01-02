package cn.xianhua.pocketkit;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Pure JVM regression tests for retired tool notices, orphaned icon cleanup, and Home Labs badge wiring. */
public final class RetiredToolNoticeTest {
    private static final Map<String, String> EXPECTED_RETIRED_TITLES;

    static {
        Map<String, String> map = new HashMap<>();
        map.put("095", "每日60s看世界");
        map.put("097", "快递查询");
        map.put("106", "历史上的今天");
        map.put("111", "QQ强制会话");
        EXPECTED_RETIRED_TITLES = Collections.unmodifiableMap(map);
    }

    @Test
    public void retiredTierAToolsReturnCompleteLocalizedNotices() throws Exception {
        Path root = TestPaths.repoRoot();
        JSONArray array = new JSONArray(TestPaths.readUtf8(root.resolve("app/src/main/assets/selected-tools.json")));
        Set<String> catalogIds = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            catalogIds.add(array.getJSONObject(i).getString("id"));
        }

        assertEquals("Exactly the 4 retired Tier A tools must be registered",
                EXPECTED_RETIRED_TITLES.keySet(), RetiredToolNotice.allIds());

        for (Map.Entry<String, String> expected : EXPECTED_RETIRED_TITLES.entrySet()) {
            String id = expected.getKey();
            String expectedTitle = expected.getValue();

            assertTrue("Expected retired ID: " + id, RetiredToolNotice.isRetired(id));
            RetiredToolNotice.Entry entry = RetiredToolNotice.get(id);
            assertNotNull("Expected RetiredToolNotice.Entry for " + id, entry);
            assertEquals(id, entry.id);
            assertEquals(expectedTitle, entry.title);
            assertTrue("Reason must not be empty for " + id,
                    entry.reason != null && !entry.reason.trim().isEmpty());
            assertTrue("Alternative must not be empty for " + id,
                    entry.alternative != null && !entry.alternative.trim().isEmpty());

            String msg = entry.dialogMessage();
            assertTrue("Dialog message must include ID " + id, msg.contains(id));
            assertTrue("Dialog message must include title " + expectedTitle, msg.contains(expectedTitle));
            assertTrue("Dialog message must include reason for " + id, msg.contains(entry.reason));
            assertTrue("Dialog message must include alternative for " + id, msg.contains(entry.alternative));
            assertTrue("Dialog message must confirm local data safety for " + id,
                    msg.contains(RetiredToolNotice.DATA_SAFE_NOTE));

            if (entry.hasSuggestedTool()) {
                assertFalse("Suggested tool must not itself be retired: " + entry.suggestedToolId,
                        RetiredToolNotice.isRetired(entry.suggestedToolId));
                assertTrue("Suggested tool must exist in selected-tools.json: " + entry.suggestedToolId,
                        catalogIds.contains(entry.suggestedToolId));
                assertTrue("Suggested tool must be visible in main catalog: " + entry.suggestedToolId,
                        ToolCatalog.visible(entry.suggestedToolId));
            }
        }

        assertFalse(RetiredToolNotice.isRetired(null));
        assertNull(RetiredToolNotice.get(null));
        assertFalse(RetiredToolNotice.isRetired(""));
        assertNull(RetiredToolNotice.get(""));
    }

    @Test
    public void ownerKeptAndActiveOrArchivedToolsAreNeverRegisteredAsRetired() throws Exception {
        for (String protectedId : Arrays.asList("010", "022", "072", "113")) {
            assertFalse("Owner-kept tool must never be retired: " + protectedId,
                    RetiredToolNotice.isRetired(protectedId));
            assertNull("Owner-kept tool must not return a retirement notice: " + protectedId,
                    RetiredToolNotice.get(protectedId));
        }

        for (String archivedId : ToolCatalog.ARCHIVED) {
            assertFalse("Archived Labs tool must not be registered as retired: " + archivedId,
                    RetiredToolNotice.isRetired(archivedId));
            assertNull(RetiredToolNotice.get(archivedId));
        }

        Path root = TestPaths.repoRoot();
        JSONArray array = new JSONArray(TestPaths.readUtf8(root.resolve("app/src/main/assets/selected-tools.json")));
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.getJSONObject(i);
            String id = obj.getString("id");
            assertFalse("Catalog tool must never be registered as retired: " + id,
                    RetiredToolNotice.isRetired(id));
            assertNull(RetiredToolNotice.get(id));
        }
    }

    @Test
    public void orphanedIconCasesRemovedFromToolIconView() throws Exception {
        for (String retiredId : Arrays.asList("095", "097", "106", "111")) {
            assertEquals("Retired ID " + retiredId + " should fall back to category icon",
                    "日常效率", ToolIconView.iconKeyFor(retiredId, "日常效率"));
        }

        Path root = TestPaths.repoRoot();
        String iconSource = TestPaths.readUtf8(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/ToolIconView.java"));
        for (String retiredId : Arrays.asList("095", "097", "106", "111")) {
            assertFalse("ToolIconView.java must not retain orphaned case for " + retiredId,
                    iconSource.contains("case \"" + retiredId + "\":"));
        }
    }

    @Test
    public void mainActivityResolvesArchivedHomeEntriesAndRetiredNotices() throws Exception {
        Path root = TestPaths.repoRoot();
        String main = TestPaths.readUtf8(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java"));

        assertTrue("renderHome must resolve pinned/recent entries from all ready non-alias tools",
                main.contains("for (ToolRegistry.Entry e : tools)")
                        && main.contains("if (!e.ready || ToolCatalog.isAlias(e.id)) continue;"));
        assertTrue("CardHolder must include a subtle 实验室 badge toggled per bindCard",
                main.contains("text(\"实验室\",")
                        && main.contains("holder.labsBadge.setVisibility(isArchived ? View.VISIBLE : View.GONE);"));
        assertTrue("bindCard must include 实验室工具 in contentDescription for archived tools",
                main.contains("isArchived ? \"，实验室工具\" : \"\""));
        assertTrue("openId must check RetiredToolNotice and show retirement dialog",
                main.contains("RetiredToolNotice.get(id)")
                        && main.contains("showRetiredToolNotice(retired)"));
    }
}
