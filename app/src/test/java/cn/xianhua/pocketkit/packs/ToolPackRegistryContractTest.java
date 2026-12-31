package cn.xianhua.pocketkit.packs;

import cn.xianhua.pocketkit.RemovedToolNotice;
import cn.xianhua.pocketkit.TestPaths;
import cn.xianhua.pocketkit.ToolDescriptions;
import cn.xianhua.pocketkit.ToolRegistry;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Pure JVM contract tests for ToolRegistry dynamic reload, PackCatalog alignment, and UI entry points. */
public final class ToolPackRegistryContractTest {
    @After
    public void tearDown() {
        ToolRegistry.setDynamicEntries(Collections.emptyList());
    }

    @Test
    public void dynamicPackEntriesTriggerReloadListenersAndExposeDescriptions() {
        AtomicInteger notifications = new AtomicInteger(0);
        Runnable listener = notifications::incrementAndGet;
        ToolRegistry.addReloadListener(listener);
        try {
            ToolRegistry.Entry entry = ToolRegistry.Entry.dynamicPack(
                    "010", "图片转链接", "图片处理", "自定义图床扩展包", "");
            assertTrue(entry.optionalPack);
            assertTrue(entry.ensureReady());
            assertEquals("自定义图床扩展包", ToolDescriptions.get(entry));
            assertTrue(entry.searchText.contains("图片转链接"));
            assertTrue(entry.searchText.contains("010"));

            ToolRegistry.setDynamicEntries(Collections.singletonList(entry));
            assertEquals(1, notifications.get());
            assertEquals(1, ToolRegistry.dynamicEntries().size());

            ToolRegistry.setDynamicEntries(Collections.emptyList());
            assertEquals(2, notifications.get());
            assertTrue(ToolRegistry.dynamicEntries().isEmpty());
        } finally {
            ToolRegistry.removeReloadListener(listener);
        }
    }

    @Test
    public void packCatalogAlignsWithRemovedToolNoticeAndPreservesGuardrails() throws Exception {
        for (String retiredId : RemovedToolNotice.allIds()) {
            PackCatalog.PackSpec spec = PackCatalog.findByToolId(retiredId);
            assertNotNull("Missing optional pack spec for retired tool " + retiredId, spec);
            assertEquals(retiredId, spec.toolId);
            assertNotNull(PackCatalog.findByPackId(spec.packId));
            assertTrue("Expected positive byte size for " + retiredId, spec.expectedBytes > 0);
        }

        Path root = TestPaths.repoRoot();
        String mainActivity = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java"));
        String updateSheet = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/update/UpdateSheet.java"));
        String labsSheet = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/LabsSheet.java"));
        String managerSheet = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/packs/ToolPackManagerSheet.java"));
        String downloader = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/packs/HttpPackDownloader.java"));

        assertTrue("MainActivity must wire openToolPackManager", mainActivity.contains("openToolPackManager("));
        assertTrue("MainActivity must offer pack install CTA in RemovedToolNotice", mainActivity.contains("安装扩展包"));
        assertTrue("UpdateSheet must expose ToolPackManagerSheet entry", updateSheet.contains("打开扩展工具包管理"));
        assertTrue("LabsSheet must expose ToolPackManagerSheet entry", labsSheet.contains("扩展工具包管理"));
        assertTrue("ToolPackManagerSheet must preserve DATA_SAFE_NOTE", managerSheet.contains("RemovedToolNotice.DATA_SAFE_NOTE"));
        assertFalse("ToolPackManagerSheet must not hand off downloads to ACTION_VIEW", managerSheet.contains("ACTION_VIEW"));
        assertFalse("HttpPackDownloader must not hand off downloads to ACTION_VIEW", downloader.contains("ACTION_VIEW"));
    }
}
