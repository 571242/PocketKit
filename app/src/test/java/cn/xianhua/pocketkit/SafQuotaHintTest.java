package cn.xianhua.pocketkit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cn.xianhua.pocketkit.manager.BookmarkHistoryManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

public final class SafQuotaHintTest {

    @Test
    public void limitForSdkMatchesAndroidThresholds() {
        assertEquals(128, SafQuotaHint.limitForSdk(26));
        assertEquals(128, SafQuotaHint.limitForSdk(29));
        assertEquals(512, SafQuotaHint.limitForSdk(30));
        assertEquals(512, SafQuotaHint.limitForSdk(34));
        assertEquals(512, SafQuotaHint.limitForSdk(36));
    }

    @Test
    public void thresholdChecksPreApi30() {
        assertFalse(SafQuotaHint.isAtOrNearLimit(119, 29));
        assertTrue(SafQuotaHint.isAtOrNearLimit(120, 29));
        assertFalse(SafQuotaHint.isAtLimit(127, 29));
        assertTrue(SafQuotaHint.isAtOrNearLimit(127, 29));
        assertTrue(SafQuotaHint.isAtLimit(128, 29));
        assertTrue(SafQuotaHint.isAtOrNearLimit(128, 29));
    }

    @Test
    public void thresholdChecksApi30Plus() {
        assertFalse(SafQuotaHint.isAtOrNearLimit(503, 30));
        assertTrue(SafQuotaHint.isAtOrNearLimit(504, 30));
        assertFalse(SafQuotaHint.isAtLimit(511, 34));
        assertTrue(SafQuotaHint.isAtOrNearLimit(511, 34));
        assertTrue(SafQuotaHint.isAtLimit(512, 36));
        assertTrue(SafQuotaHint.isAtOrNearLimit(520, 36));
    }

    @Test
    public void securityExceptionMessageDistinguishesQuotaFromTransientProvider() {
        assertEquals("此来源只提供临时授权", SafQuotaHint.securityExceptionMessage(10, 29));
        assertEquals("此来源只提供临时授权", SafQuotaHint.securityExceptionMessage(100, 34));

        String nearPre30 = SafQuotaHint.securityExceptionMessage(128, 29);
        assertTrue(nearPre30.contains("128/128"));
        assertTrue(nearPre30.contains("上限"));

        String nearApi30 = SafQuotaHint.securityExceptionMessage(510, 30);
        assertTrue(nearApi30.contains("510/512"));
        assertTrue(nearApi30.contains("上限"));
    }

    @Test
    public void bookmarkReleaseRejectsNonContentUris() {
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(null, "[]", "", ""));
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant("", "[]", "", ""));
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(
                "file:///storage/emulated/0/Download", "[]", "", ""));
    }

    @Test
    public void bookmarkReleaseAllowsUnusedContentTreeUri() {
        String removed = "content://com.android.externalstorage.documents/tree/primary%3ADownload";
        String remaining = "[{\"name\":\"Docs\",\"uri\":\"content://com.android.externalstorage.documents/tree/primary%3ADocuments\"}]";
        String pane0 = "[\"file:///storage/emulated/0\"]";
        String pane1 = "[\"content://com.android.externalstorage.documents/tree/primary%3ADownload2\"]";
        assertTrue(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, remaining, pane0, pane1));
    }

    @Test
    public void bookmarkReleaseBlocksWhenReferencedByRemainingBookmark() {
        String removed = "content://com.android.externalstorage.documents/tree/primary%3ADownload";
        String exactRemaining = "[{\"name\":\"DL\",\"uri\":\"" + removed + "\"}]";
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, exactRemaining, "", ""));

        String childRemaining = "[{\"name\":\"Sub\",\"uri\":\"" + removed + "/document/primary%3ADownload%2FSub\"}]";
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, childRemaining, "", ""));
    }

    @Test
    public void bookmarkReleaseBlocksWhenReferencedBySavedPane() {
        String removed = "content://com.android.externalstorage.documents/tree/primary%3ADownload";
        String chainPane = "[\"" + removed + "\",\"" + removed + "/document/primary%3ADownload%2FSub\"]";
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, "[]", chainPane, ""));

        String childOnlyPane = "[\"" + removed + "/document/primary%3ADownload%2FSub\"]";
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, "[]", "", childOnlyPane));

        // Legacy single-URI pane format (non-JSON array)
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, "[]", "", removed));
    }

    @Test
    public void bookmarkReleaseIsConservativeOnMalformedJson() {
        String removed = "content://com.android.externalstorage.documents/tree/primary%3ADownload";
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, "{broken", "", ""));
        assertFalse(BookmarkHistoryManager.shouldReleaseBookmarkGrant(removed, "[]", "[broken", ""));
    }

    @Test
    public void sourceContractVerifiesTransientCleanupAndGrantRelease() throws Exception {
        Path root = TestPaths.repoRoot();

        String pin = read(root, "app/src/main/java/cn/xianhua/pocketkit/PinImageActivity.java");
        assertFalse(pin.contains("takePersistableUriPermission"));
        assertFalse(pin.contains("FLAG_GRANT_PERSISTABLE_URI_PERMISSION"));

        String reader = read(root, "app/src/main/java/cn/xianhua/pocketkit/ReaderActivity.java");
        assertFalse(reader.contains("takePersistableUriPermission"));
        assertFalse(reader.contains("FLAG_GRANT_PERSISTABLE_URI_PERMISSION"));

        String storageClean = read(root, "app/src/main/java/cn/xianhua/pocketkit/device/StorageCleanTool.java");
        assertFalse(storageClean.contains("takePersistableUriPermission"));
        assertFalse(storageClean.contains("releasePersistableUriPermission"));
        assertTrue(storageClean.contains("SafGrantRegistry."));

        String lanShare = read(root, "app/src/main/java/cn/xianhua/pocketkit/LanShareActivity.java");
        int addStart = lanShare.indexOf("private void addSelectedUri(");
        int addEnd = lanShare.indexOf("private void handleIncoming(");
        assertTrue(addStart > 0 && addEnd > addStart);
        assertFalse(lanShare.substring(addStart, addEnd).contains("takePersistableUriPermission"));
        assertFalse(lanShare.contains("releasePersistableUriPermission"));
        assertTrue(lanShare.contains("SafGrantRegistry."));

        String lanSession = read(root, "app/src/main/java/cn/xianhua/pocketkit/lanshare/LanSession.java");
        assertTrue(lanSession.contains("SafGrantRegistry.acquireLease"));
        assertTrue(lanSession.contains("SafGrantRegistry.releaseLease"));

        String manager = read(root, "app/src/main/java/cn/xianhua/pocketkit/ManagerActivity.java");
        assertFalse(manager.contains("request == TREE || request == FILE"));
        assertTrue(manager.contains("SafQuotaHint.securityExceptionMessage"));

        String archive = read(root, "app/src/main/java/cn/xianhua/pocketkit/archive/ArchiveActivity.java");
        assertFalse(archive.contains("releasePersistableUriPermission"));
        assertTrue(archive.contains("SafGrantRegistry."));

        String fileTools = read(root, "app/src/main/java/cn/xianhua/pocketkit/filetools/FileToolsActivity.java");
        assertFalse(fileTools.contains("releasePersistableUriPermission"));
        assertTrue(fileTools.contains("SafGrantRegistry."));

        String bookmarks = read(root, "app/src/main/java/cn/xianhua/pocketkit/manager/BookmarkHistoryManager.java");
        assertFalse(bookmarks.contains("releasePersistableUriPermission"));
        assertTrue(bookmarks.contains("SafGrantRegistry."));

        String registry = read(root, "app/src/main/java/cn/xianhua/pocketkit/SafGrantRegistry.java");
        assertTrue(registry.contains("releasePersistableUriPermission"));
    }

    private static String read(Path root, String relative) throws Exception {
        return new String(Files.readAllBytes(root.resolve(relative)), StandardCharsets.UTF_8);
    }
}
