package cn.xianhua.pocketkit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public final class SafGrantRegistryTest {

    private static final String TREE_DOWNLOAD =
            "content://com.android.externalstorage.documents/tree/primary%3ADownload";
    private static final String TREE_DOWNLOAD_CHILD =
            TREE_DOWNLOAD + "/document/primary%3ADownload%2FSub";
    private static final String TREE_DOWNLOAD2 =
            "content://com.android.externalstorage.documents/tree/primary%3ADownload2";
    private static final String TREE_DOCUMENTS =
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments";
    private static final String TREE_PICTURES =
            "content://com.android.externalstorage.documents/tree/primary%3APictures";

    @Test
    public void managerPrefsNameMatchesActivityLocalClassNameAcrossBuildTypes() {
        assertEquals("ManagerActivity", SafGrantRegistry.managerPrefsName("cn.xianhua.pocketkit"));
        assertEquals(
                "cn.xianhua.pocketkit.ManagerActivity",
                SafGrantRegistry.managerPrefsName("cn.xianhua.pocketkit.debug"));
        assertEquals(
                "cn.xianhua.pocketkit.ManagerActivity",
                SafGrantRegistry.managerPrefsName(""));
        assertEquals(
                "cn.xianhua.pocketkit.ManagerActivity",
                SafGrantRegistry.managerPrefsName(null));
    }

    @Test
    public void uriReferencesGrantMatchesExactAndChildButNotSiblingPrefix() {
        assertTrue(SafGrantRegistry.uriReferencesGrant(TREE_DOWNLOAD, TREE_DOWNLOAD));
        assertTrue(SafGrantRegistry.uriReferencesGrant(TREE_DOWNLOAD_CHILD, TREE_DOWNLOAD));
        assertFalse(SafGrantRegistry.uriReferencesGrant(TREE_DOWNLOAD2, TREE_DOWNLOAD));
        assertFalse(SafGrantRegistry.uriReferencesGrant("", TREE_DOWNLOAD));
        assertFalse(SafGrantRegistry.uriReferencesGrant(null, TREE_DOWNLOAD));
        assertFalse(SafGrantRegistry.uriReferencesGrant(TREE_DOWNLOAD, null));
    }

    @Test
    public void shouldReleaseRejectsNonContentUrisAndUnreadableSnapshots() {
        SafGrantRegistry.PersistedSnapshot empty =
                SafGrantRegistry.PersistedSnapshot.of("[]", "", "", "");
        assertFalse(SafGrantRegistry.shouldRelease(null, empty, null, null));
        assertFalse(SafGrantRegistry.shouldRelease("", empty, null, null));
        assertFalse(SafGrantRegistry.shouldRelease(
                "file:///storage/emulated/0/Download", empty, null, null));
        assertFalse(SafGrantRegistry.shouldRelease(TREE_DOWNLOAD, null, null, null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD, SafGrantRegistry.PersistedSnapshot.unreadable(), null, null));
    }

    @Test
    public void shouldReleaseAllowsUnusedContentTreeUri() {
        SafGrantRegistry.PersistedSnapshot snapshot = SafGrantRegistry.PersistedSnapshot.of(
                "[{\"name\":\"Docs\",\"uri\":\"" + TREE_DOCUMENTS + "\"}]",
                "[\"file:///storage/emulated/0\"]",
                "[\"" + TREE_DOWNLOAD2 + "\"]",
                TREE_PICTURES);
        assertTrue(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                snapshot,
                Collections.singletonList(TREE_DOCUMENTS),
                Collections.singletonList(TREE_PICTURES)));
    }

    @Test
    public void shouldReleaseBlocksWhenReferencedByAnyPersistedHolder() {
        // Bookmark exact and child document URI
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of(
                        "[{\"name\":\"DL\",\"uri\":\"" + TREE_DOWNLOAD + "\"}]", "", "", ""),
                null,
                null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of(
                        "[{\"name\":\"Sub\",\"uri\":\"" + TREE_DOWNLOAD_CHILD + "\"}]", "", "", ""),
                null,
                null));

        // pane0 JSON chain and pane1 legacy single URI
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of(
                        "[]", "[\"" + TREE_DOWNLOAD_CHILD + "\"]", "", ""),
                null,
                null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of("[]", "", TREE_DOWNLOAD, ""),
                null,
                null));

        // lan_share_ui receiver preference
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of("[]", "", "", TREE_DOWNLOAD),
                null,
                null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of("[]", "", "", TREE_DOWNLOAD_CHILD),
                null,
                null));
    }

    @Test
    public void shouldReleaseBlocksWhenReferencedByToolSlotsOrActiveLeases() {
        SafGrantRegistry.PersistedSnapshot empty =
                SafGrantRegistry.PersistedSnapshot.of("[]", "", "", "");

        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD, empty, Collections.singletonList(TREE_DOWNLOAD), null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD, empty, Collections.singletonList(TREE_DOWNLOAD_CHILD), null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD, empty, null, Collections.singletonList(TREE_DOWNLOAD)));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD, empty, null, Collections.singletonList(TREE_DOWNLOAD_CHILD)));
    }

    @Test
    public void shouldReleaseFailsClosedOnMalformedPreferenceJson() {
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of("{broken", "", "", ""),
                null,
                null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of("[]", "[broken", "", ""),
                null,
                null));
        assertFalse(SafGrantRegistry.shouldRelease(
                TREE_DOWNLOAD,
                SafGrantRegistry.PersistedSnapshot.of("[]", "", "[broken", ""),
                null,
                null));
    }

    @Test
    public void switchingFoldersInOtherToolDoesNotRevokeSharedManagerBookmark() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        SafGrantRegistry.HolderSource holders = () -> SafGrantRegistry.PersistedSnapshot.of(
                "[{\"name\":\"Downloads\",\"uri\":\"" + TREE_DOWNLOAD + "\"}]", "", "", "");

        coordinator.setToolSlot(SafGrantRegistry.SLOT_STORAGE_CLEAN, TREE_DOWNLOAD);
        coordinator.setToolSlot(SafGrantRegistry.SLOT_STORAGE_CLEAN, TREE_DOCUMENTS);
        SafGrantRegistry.ReleaseOutcome outcome =
                coordinator.releaseOrDefer(TREE_DOWNLOAD, holders, revoked::add);

        assertEquals(SafGrantRegistry.ReleaseOutcome.RETAINED, outcome);
        assertTrue(revoked.isEmpty());
    }

    @Test
    public void switchingFoldersAcrossToolsProtectsOtherToolSlotUntilCleared() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        SafGrantRegistry.HolderSource empty =
                () -> SafGrantRegistry.PersistedSnapshot.of("[]", "", "", "");

        coordinator.setToolSlot(SafGrantRegistry.SLOT_ARCHIVE, TREE_DOWNLOAD);
        coordinator.setToolSlot(SafGrantRegistry.SLOT_FILE_TOOLS, TREE_DOWNLOAD);

        // FileTools switches away while ArchiveActivity still holds TREE_DOWNLOAD.
        coordinator.setToolSlot(SafGrantRegistry.SLOT_FILE_TOOLS, TREE_DOCUMENTS);
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.RETAINED,
                coordinator.releaseOrDefer(TREE_DOWNLOAD, empty, revoked::add));
        assertTrue(revoked.isEmpty());

        // ArchiveActivity later switches away; now TREE_DOWNLOAD has no holders and is revoked.
        coordinator.setToolSlot(SafGrantRegistry.SLOT_ARCHIVE, TREE_PICTURES);
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.RELEASED,
                coordinator.releaseOrDefer(TREE_DOWNLOAD, empty, revoked::add));
        assertEquals(Collections.singletonList(TREE_DOWNLOAD), revoked);
    }

    @Test
    public void lanShareMidSessionSwitchDefersReleaseUntilSessionStops() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        String[] lanReceiverPref = {TREE_DOWNLOAD};
        SafGrantRegistry.HolderSource holders = () -> SafGrantRegistry.PersistedSnapshot.of(
                "[]", "", "", lanReceiverPref[0]);

        // LanSession.start acquires lease on TREE_DOWNLOAD.
        long lease = coordinator.acquireLease(TREE_DOWNLOAD);
        assertEquals(1, coordinator.activeLeaseCount());

        // User picks TREE_DOCUMENTS in LanShareActivity while session is still running.
        lanReceiverPref[0] = TREE_DOCUMENTS;
        SafGrantRegistry.ReleaseOutcome outcome =
                coordinator.releaseOrDefer(TREE_DOWNLOAD, holders, revoked::add);
        assertEquals(SafGrantRegistry.ReleaseOutcome.DEFERRED, outcome);
        assertEquals(1, coordinator.deferredCount());
        assertTrue(revoked.isEmpty());

        // LanSession.stop releases the lease and drains the deferred release.
        int drained = coordinator.releaseLease(lease, holders, revoked::add);
        assertEquals(1, drained);
        assertEquals(0, coordinator.activeLeaseCount());
        assertEquals(0, coordinator.deferredCount());
        assertEquals(Collections.singletonList(TREE_DOWNLOAD), revoked);
    }

    @Test
    public void lanShareMidSessionSwitchBackToOriginalDoesNotRevokeOnStop() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        String[] lanReceiverPref = {TREE_DOWNLOAD};
        SafGrantRegistry.HolderSource holders = () -> SafGrantRegistry.PersistedSnapshot.of(
                "[]", "", "", lanReceiverPref[0]);

        long lease = coordinator.acquireLease(TREE_DOWNLOAD);

        // Switch A -> B while running (A is deferred).
        lanReceiverPref[0] = TREE_DOCUMENTS;
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.DEFERRED,
                coordinator.releaseOrDefer(TREE_DOWNLOAD, holders, revoked::add));

        // Switch B -> A while still running (B is unused -> released immediately).
        lanReceiverPref[0] = TREE_DOWNLOAD;
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.RELEASED,
                coordinator.releaseOrDefer(TREE_DOCUMENTS, holders, revoked::add));
        assertEquals(Collections.singletonList(TREE_DOCUMENTS), revoked);

        // Stopping LanSession sees A is once again referenced by lan_share_ui receiver.
        int drained = coordinator.releaseLease(lease, holders, revoked::add);
        assertEquals(0, drained);
        assertEquals(Collections.singletonList(TREE_DOCUMENTS), revoked);
    }

    @Test
    public void lanShareDeferredReleaseSkipsRevocationIfAnotherHolderStillReferencesIt() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        String[] lanReceiverPref = {TREE_DOWNLOAD};
        SafGrantRegistry.HolderSource holders = () -> SafGrantRegistry.PersistedSnapshot.of(
                "[{\"name\":\"DL\",\"uri\":\"" + TREE_DOWNLOAD + "\"}]",
                "",
                "",
                lanReceiverPref[0]);

        long lease = coordinator.acquireLease(TREE_DOWNLOAD);
        lanReceiverPref[0] = TREE_DOCUMENTS;
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.DEFERRED,
                coordinator.releaseOrDefer(TREE_DOWNLOAD, holders, revoked::add));

        // On stop, bookmark still references TREE_DOWNLOAD so it must not be revoked.
        int drained = coordinator.releaseLease(lease, holders, revoked::add);
        assertEquals(0, drained);
        assertEquals(0, coordinator.deferredCount());
        assertTrue(revoked.isEmpty());
    }

    @Test
    public void fileToolsActiveScanLeaseDefersReleaseUntilScanCompletes() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        SafGrantRegistry.HolderSource empty =
                () -> SafGrantRegistry.PersistedSnapshot.of("[]", "", "", "");

        coordinator.setToolSlot(SafGrantRegistry.SLOT_FILE_TOOLS, TREE_DOWNLOAD);
        long scanLease = coordinator.acquireLease(TREE_DOWNLOAD);

        // User picks a new folder while the scan is still running.
        coordinator.setToolSlot(SafGrantRegistry.SLOT_FILE_TOOLS, TREE_DOCUMENTS);
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.DEFERRED,
                coordinator.releaseOrDefer(TREE_DOWNLOAD, empty, revoked::add));
        assertTrue(revoked.isEmpty());

        // Scan ends -> deferred TREE_DOWNLOAD is revoked.
        int drained = coordinator.releaseLease(scanLease, empty, revoked::add);
        assertEquals(1, drained);
        assertEquals(Collections.singletonList(TREE_DOWNLOAD), revoked);
    }

    @Test
    public void overlappingLeasesKeepGrantAliveUntilAllLeasesRelease() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        SafGrantRegistry.HolderSource empty =
                () -> SafGrantRegistry.PersistedSnapshot.of("[]", "", "", "");

        long lease1 = coordinator.acquireLease(TREE_DOWNLOAD);
        long lease2 = coordinator.acquireLease(TREE_DOWNLOAD);
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.DEFERRED,
                coordinator.releaseOrDefer(TREE_DOWNLOAD, empty, revoked::add));

        // Releasing the first lease must keep TREE_DOWNLOAD deferred while lease2 is active.
        assertEquals(0, coordinator.releaseLease(lease1, empty, revoked::add));
        assertEquals(1, coordinator.deferredCount());
        assertTrue(revoked.isEmpty());

        // Releasing the second lease drains and revokes TREE_DOWNLOAD.
        assertEquals(1, coordinator.releaseLease(lease2, empty, revoked::add));
        assertEquals(0, coordinator.deferredCount());
        assertEquals(Collections.singletonList(TREE_DOWNLOAD), revoked);
    }

    @Test
    public void lanShareMidSessionSwitchThreeFoldersReleasesIntermediateImmediately() {
        SafGrantRegistry.Coordinator coordinator = new SafGrantRegistry.Coordinator();
        List<String> revoked = new ArrayList<>();
        String[] lanReceiverPref = {TREE_DOWNLOAD};
        SafGrantRegistry.HolderSource holders = () -> SafGrantRegistry.PersistedSnapshot.of(
                "[]", "", "", lanReceiverPref[0]);

        long lease = coordinator.acquireLease(TREE_DOWNLOAD);

        // A -> B (A is leased -> deferred)
        lanReceiverPref[0] = TREE_DOCUMENTS;
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.DEFERRED,
                coordinator.releaseOrDefer(TREE_DOWNLOAD, holders, revoked::add));

        // B -> C (B is NOT leased -> released immediately)
        lanReceiverPref[0] = TREE_PICTURES;
        assertEquals(
                SafGrantRegistry.ReleaseOutcome.RELEASED,
                coordinator.releaseOrDefer(TREE_DOCUMENTS, holders, revoked::add));
        assertEquals(Collections.singletonList(TREE_DOCUMENTS), revoked);

        // Stop session -> A is released
        assertEquals(1, coordinator.releaseLease(lease, holders, revoked::add));
        assertEquals(Arrays.asList(TREE_DOCUMENTS, TREE_DOWNLOAD), revoked);
    }
}
