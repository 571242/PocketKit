package cn.xianhua.pocketkit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Pure JVM regression tests for Tier 1 retired tool notices, Tier 2 Labs demotion, and uploader removal. */
public final class RemovedToolNoticeTest {
    private static final Set<String> TIER1_IDS = new HashSet<>(Arrays.asList(
            "010", "022", "095", "097", "106", "111", "113"));

    private static final Set<String> FORMER_TIER2_STANDALONE_IDS = new HashSet<>(Arrays.asList(
            "042", "044", "046", "054", "056", "059", "060", "061", "014", "033", "096"));

    private static final Set<String> FORMER_TIER2_ALIAS_IDS = new HashSet<>(Arrays.asList(
            "031", "043", "057", "062", "088"));

    @Test
    public void allTier1IdsHaveLocalizedMigrationNotices() {
        assertTrue(RemovedToolNotice.allIds().containsAll(TIER1_IDS));
        for (String id : TIER1_IDS) {
            assertTrue("Expected retired: " + id, RemovedToolNotice.isRemoved(id));
            RemovedToolNotice.Entry entry = RemovedToolNotice.get(id);
            assertNotNull("Expected notice entry for " + id, entry);
            String msg = entry.dialogMessage();
            assertTrue("Notice must mention tool ID " + id, msg.contains(id));
            assertTrue("Notice must confirm local data safety for " + id, msg.contains(RemovedToolNotice.DATA_SAFE_NOTE));
            assertTrue("Notice must include reason for " + id, entry.reason != null && !entry.reason.trim().isEmpty());
            if (entry.suggestedToolId != null) {
                assertFalse("Suggested alternative must not itself be retired: " + entry.suggestedToolId,
                        RemovedToolNotice.isRemoved(entry.suggestedToolId));
            }
        }
        assertFalse(RemovedToolNotice.isRemoved(null));
        assertFalse(RemovedToolNotice.isRemoved("034"));
        assertFalse(RemovedToolNotice.isRemoved("072"));
    }

    @Test
    public void retiredArchivedFilterUnifiesStandaloneToolsAndKeepsAliasesHidden() {
        assertTrue("ARCHIVED visibility filter should be empty", ToolCatalog.ARCHIVED.isEmpty());
        for (String id : FORMER_TIER2_STANDALONE_IDS) {
            assertFalse("Standalone tool must not be archived: " + id, ToolCatalog.archived(id));
            assertTrue("Standalone tool must be visible in unified catalog: " + id, ToolCatalog.visible(id));
            assertTrue("Standalone tool must appear in search: " + id, ToolCatalog.visibleInSearch(id, false));
            assertTrue("Standalone tool must appear in search with Labs toggle on: " + id, ToolCatalog.visibleInSearch(id, true));
        }
        for (String id : FORMER_TIER2_ALIAS_IDS) {
            assertFalse("Alias must not be archived: " + id, ToolCatalog.archived(id));
            assertFalse("Alias must stay hidden from default catalog: " + id, ToolCatalog.visible(id));
            assertFalse("Alias must stay hidden from search: " + id, ToolCatalog.visibleInSearch(id, false));
            assertFalse("Alias must stay hidden from search even with Labs toggle on: " + id, ToolCatalog.visibleInSearch(id, true));
        }
        // Merged legacy aliases remain hidden even when Labs in Search is enabled.
        assertFalse(ToolCatalog.visibleInSearch("048", true));
        assertFalse(ToolCatalog.visibleInSearch("V02", true));
        assertFalse(ToolCatalog.visibleInSearch("015", true));
    }

    @Test
    public void publicImageUploadHostsCompletelyRemovedFromMainSource() throws Exception {
        Path mainJava = TestPaths.repoRoot().resolve("app/src/main/java");
        try (Stream<Path> walk = Files.walk(mainJava)) {
            walk.filter(p -> p.toString().endsWith(".java")).forEach(path -> {
                try {
                    String content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
                    assertFalse("0x0.st still present in " + path, content.contains("0x0.st"));
                    assertFalse("catbox.moe still present in " + path, content.contains("catbox.moe"));
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
        }
    }
}
