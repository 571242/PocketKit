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

    private static final Set<String> TIER2_IDS = new HashSet<>(Arrays.asList(
            "042", "043", "044", "046", "054", "056", "057", "059", "060", "061", "062",
            "014", "017", "031", "033", "088", "092", "096"));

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
    public void allTier2IdsAreArchivedAndHiddenByDefault() {
        for (String id : TIER2_IDS) {
            assertTrue("Expected archived: " + id, ToolCatalog.archived(id));
            assertFalse("Archived tool must be hidden from default catalog: " + id, ToolCatalog.visible(id));
            assertFalse("Archived tool must be hidden from search by default: " + id,
                    ToolCatalog.visibleInSearch(id, false));
            assertTrue("Archived tool must appear in search when Labs toggle is on: " + id,
                    ToolCatalog.visibleInSearch(id, true));
        }
        // Merged aliases remain hidden even when Labs in Search is enabled.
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
