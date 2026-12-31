package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pure Java 17 offline JUnit 4 tests for {@link VaultWebDavSyncClient},
 * {@link VaultWebDavSyncCoordinator}, {@link VaultConflictMerger}, and
 * {@link VaultSyncConfigStore} using an embedded loopback {@link ServerSocket}.
 */
public final class VaultWebDavSyncClientTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static final char[] MASTER_PW = "VaultSyncMasterPass!2026".toCharArray();

    private VaultStore newFastStore(File dir) {
        return new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    private byte[] createEncryptedVaultBytes(VaultDocument doc) throws Exception {
        byte[] json = doc.toJsonBytes();
        byte[] salt = Pkv1Envelope.generateSalt();
        try {
            return Pkv1Envelope.encrypt(
                    json,
                    MASTER_PW,
                    salt,
                    true,
                    Pkv1Header.MIN_MEMORY_KIB,
                    Pkv1Header.MIN_ITERATIONS,
                    Pkv1Header.MIN_PARALLELISM);
        } finally {
            VaultKeyDerivation.wipe(json);
            VaultKeyDerivation.wipe(salt);
        }
    }

    @Test
    public void httpsByDefaultAndCleartextOptInWarning() throws Exception {
        VaultSyncConfig httpDisallowed = VaultSyncConfig.builder()
                .host("http://127.0.0.1:8080/dav")
                .allowCleartextHttp(false)
                .build();
        try {
            new VaultWebDavSyncClient(httpDisallowed, "secret");
            fail("Cleartext HTTP must be rejected unless explicitly enabled");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("HTTPS"));
        }

        VaultSyncConfig httpAllowed = VaultSyncConfig.builder()
                .host("http://127.0.0.1:8080/dav")
                .allowCleartextHttp(true)
                .build();
        try (VaultWebDavSyncClient client = new VaultWebDavSyncClient(httpAllowed, "secret")) {
            assertTrue(client.isCleartextHttp());
            assertNotNull(client.getSecurityWarning());
            assertFalse(client.toString().contains("secret"));
        }

        VaultSyncConfig httpsDefault = VaultSyncConfig.builder()
                .host("https://vps.example.com/dav")
                .build();
        try (VaultWebDavSyncClient client = new VaultWebDavSyncClient(httpsDefault, "secret")) {
            assertFalse(client.isCleartextHttp());
            assertNull(client.getSecurityWarning());
        }
    }

    @Test
    public void propfindAndHeadMetadataParsesQuotedAndWeakEtags() throws Exception {
        byte[] vaultBytes = createEncryptedVaultBytes(VaultDocument.createEmpty());
        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav")) {
            server.putDirect("/dav/vault.pkv", vaultBytes, "\"quoted-etag-1\"");
            server.putDirect("/dav/weak.pkv", vaultBytes, "W/\"weak-etag-2\"");

            try (VaultWebDavSyncClient client = newLoopbackClient(server)) {
                VaultWebDavSyncClient.RemoteVaultMetadata quoted = client.fetchMetadata("/vault.pkv");
                assertTrue(quoted.exists());
                assertFalse(quoted.isDirectory());
                assertEquals("\"quoted-etag-1\"", quoted.getEtag());
                assertEquals(vaultBytes.length, quoted.getContentLength());
                assertTrue(quoted.getLastModifiedEpochMs() > 0);

                VaultWebDavSyncClient.RemoteVaultMetadata weak = client.fetchMetadata("/weak.pkv");
                assertTrue(weak.exists());
                assertEquals("W/\"weak-etag-2\"", weak.getEtag());
                assertTrue(VaultWebDavSyncClient.etagEquals("\"weak-etag-2\"", weak.getEtag()));

                VaultWebDavSyncClient.RemoteVaultMetadata head = client.fetchMetadataHead("/weak.pkv");
                assertTrue(head.exists());
                assertEquals("W/\"weak-etag-2\"", head.getEtag());
                assertEquals(vaultBytes.length, head.getContentLength());

                VaultWebDavSyncClient.RemoteVaultMetadata missing = client.fetchMetadata("/missing.pkv");
                assertFalse(missing.exists());

                // Fallback to HEAD when PROPFIND returns 405
                server.rejectPropfindWith405 = true;
                VaultWebDavSyncClient.RemoteVaultMetadata fallback = client.fetchMetadata("/vault.pkv");
                assertTrue(fallback.exists());
                assertEquals("\"quoted-etag-1\"", fallback.getEtag());
            }
        }
    }

    @Test
    public void downloadReturnsStreamAndEtagHeader() throws Exception {
        byte[] vaultBytes = createEncryptedVaultBytes(VaultDocument.createEmpty());
        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav")) {
            server.putDirect("/dav/vault.pkv", vaultBytes, "\"dl-etag-99\"");

            try (VaultWebDavSyncClient client = newLoopbackClient(server);
                 VaultWebDavSyncClient.DownloadedVault downloaded = client.download("/vault.pkv")) {
                assertEquals("\"dl-etag-99\"", downloaded.getEtag());
                assertEquals(vaultBytes.length, downloaded.getContentLength());
                assertArrayEquals(vaultBytes, readAll(downloaded.getStream()));
            }
        }
    }

    @Test
    public void firstUploadCreatesDirectoriesAndUsesIfNoneMatchStar() throws Exception {
        byte[] v1 = createEncryptedVaultBytes(VaultDocument.createEmpty());
        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {

            VaultWebDavSyncClient.UploadResult first = client.uploadWithBackupAndPruning(
                    "/nested/pocketkit/vault.pkv", v1, null, null, 3);
            assertTrue(first.getHttpStatus() == 201 || first.getHttpStatus() == 200);
            assertNotNull(first.getEtag());
            assertNull(first.getBackupPath());
            assertFalse(first.isWeakConflictDetection());
            assertTrue(server.directories.contains("/dav/nested"));
            assertTrue(server.directories.contains("/dav/nested/pocketkit"));
            assertTrue(server.recordedRequests.stream()
                    .anyMatch(r -> r.startsWith("PUT /dav/nested/pocketkit/vault.pkv|if-none-match=*")));

            // Attempting another create-only upload must fail with HTTP 412 REMOTE_ALREADY_EXISTS
            try {
                client.putConditional("/nested/pocketkit/vault.pkv", v1, null, true);
                fail("Expected HTTP 412 conflict on If-None-Match: * when file exists");
            } catch (VaultSyncConflictException conflict) {
                assertEquals(412, conflict.getHttpStatus());
                assertEquals(VaultSyncConflictException.ConflictReason.REMOTE_ALREADY_EXISTS, conflict.getReason());
            }
        }
    }

    @Test
    public void normalOverwriteWritesBackupsSendsIfMatchPrunesAndRestores() throws Exception {
        VaultEntry e1 = VaultEntry.newCredential("Bank").username("alice").password("pw1").build();
        VaultEntry e2 = VaultEntry.newCredential("Mail").username("alice").password("pw2").build();
        VaultEntry e3 = VaultEntry.newCredential("Git").username("alice").password("pw3").build();
        VaultEntry e4 = VaultEntry.newCredential("VPS").username("alice").password("pw4").build();

        VaultDocument d1 = VaultDocument.of(Collections.singletonList(e1));
        VaultDocument d2 = d1.withAddedEntry(e2);
        VaultDocument d3 = d2.withAddedEntry(e3);
        VaultDocument d4 = d3.withAddedEntry(e4);

        byte[] b1 = createEncryptedVaultBytes(d1);
        byte[] b2 = createEncryptedVaultBytes(d2);
        byte[] b3 = createEncryptedVaultBytes(d3);
        byte[] b4 = createEncryptedVaultBytes(d4);

        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {

            // Initial upload
            VaultWebDavSyncClient.UploadResult r1 = client.uploadWithBackupAndPruning("/vault.pkv", b1, null, null, 2);
            assertNotNull(r1.getEtag());

            // 3 consecutive updates with retentionCount = 2
            Thread.sleep(5);
            VaultWebDavSyncClient.UploadResult r2 = client.uploadWithBackupAndPruning(
                    "/vault.pkv", b2, r1.getEtag(), r1.getContentSha256Hex(), 2);
            assertNotNull(r2.getBackupPath());
            assertTrue(r2.getBackupPath().startsWith("/backups/vault-"));
            assertTrue(r2.getBackupPath().endsWith(".pkv"));

            Thread.sleep(5);
            VaultWebDavSyncClient.UploadResult r3 = client.uploadWithBackupAndPruning(
                    "/vault.pkv", b3, r2.getEtag(), r2.getContentSha256Hex(), 2);
            assertNotNull(r3.getBackupPath());

            Thread.sleep(5);
            VaultWebDavSyncClient.UploadResult r4 = client.uploadWithBackupAndPruning(
                    "/vault.pkv", b4, r3.getEtag(), r3.getContentSha256Hex(), 2);
            assertNotNull(r4.getBackupPath());

            // Verify retention limit = 2 kept the 2 newest backups (r3's backup of b2, r4's backup of b3)
            List<VaultWebDavSyncClient.BackupSnapshot> backups = client.listBackups("/vault.pkv");
            assertEquals(2, backups.size());
            assertEquals(r4.getBackupPath(), backups.get(0).getPath());
            assertEquals(r3.getBackupPath(), backups.get(1).getPath());

            // Restore newest backup (which holds d3) into a fresh VaultStore with master password
            VaultStore restoredStore = newFastStore(tempFolder.newFolder("restored"));
            VaultDocument restored = VaultWebDavSyncCoordinator.restoreFromBackup(
                    restoredStore, client, backups.get(0).getPath(), MASTER_PW);
            assertEquals(d3, restored);
            assertEquals(d3, restoredStore.unlock(MASTER_PW));
        }
    }

    @Test
    public void http412ConflictAbortsWithoutOverwritingOrPruningBackups() throws Exception {
        byte[] v1 = createEncryptedVaultBytes(VaultDocument.createEmpty());
        byte[] v2Remote = createEncryptedVaultBytes(VaultDocument.of(
                Collections.singletonList(VaultEntry.newSecureNote("RemoteEdit").notes("r").build())));
        byte[] v2Local = createEncryptedVaultBytes(VaultDocument.of(
                Collections.singletonList(VaultEntry.newSecureNote("LocalEdit").notes("l").build())));

        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {

            VaultWebDavSyncClient.UploadResult r1 = client.uploadWithBackupAndPruning("/vault.pkv", v1, null, null, 1);
            // Seed 2 existing backups to prove pruning does NOT happen when PUT fails with 412
            client.writeBackupSnapshot("/vault.pkv", v1, "vault", System.currentTimeMillis() - 10_000);
            client.writeBackupSnapshot("/vault.pkv", v1, "vault", System.currentTimeMillis() - 5_000);
            assertEquals(2, client.listBackups("/vault.pkv").size());

            // Another device updates the remote vault directly
            server.putDirect("/dav/vault.pkv", v2Remote, "\"etag-other-device\"");

            // Direct conditional PUT with stale ETag must throw HTTP 412
            try {
                client.putConditional("/vault.pkv", v2Local, r1.getEtag(), false);
                fail("Expected VaultSyncConflictException on HTTP 412");
            } catch (VaultSyncConflictException conflict) {
                assertEquals(412, conflict.getHttpStatus());
                assertEquals(VaultSyncConflictException.ConflictReason.HTTP_412_PRECONDITION_FAILED,
                        conflict.getReason());
            }

            // Full sync flow must also detect ETAG_MISMATCH and not overwrite or prune
            try {
                client.uploadWithBackupAndPruning("/vault.pkv", v2Local, r1.getEtag(), r1.getContentSha256Hex(), 1);
                fail("Expected VaultSyncConflictException on ETAG_MISMATCH");
            } catch (VaultSyncConflictException conflict) {
                assertEquals(VaultSyncConflictException.ConflictReason.ETAG_MISMATCH, conflict.getReason());
                assertEquals("\"etag-other-device\"", conflict.getActualRemoteEtag());
            }

            // Remote file must still be v2Remote and both prior backups must remain untouched
            assertArrayEquals(v2Remote, server.files.get("/dav/vault.pkv").bytes);
            assertEquals(2, client.listBackups("/vault.pkv").size());
        }
    }

    @Test
    public void missingEtagServerFallsBackToSha256AndWarnsWeakConflictDetection() throws Exception {
        byte[] v1 = createEncryptedVaultBytes(VaultDocument.createEmpty());
        byte[] v2 = createEncryptedVaultBytes(VaultDocument.of(
                Collections.singletonList(VaultEntry.newSecureNote("V2").notes("n2").build())));
        byte[] v3 = createEncryptedVaultBytes(VaultDocument.of(
                Collections.singletonList(VaultEntry.newSecureNote("V3").notes("n3").build())));

        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {
            server.omitEtags = true;

            // Initial upload succeeds with weakConflictDetection = true
            VaultWebDavSyncClient.UploadResult r1 = client.uploadWithBackupAndPruning("/vault.pkv", v1, null, null, 3);
            assertNull(r1.getEtag());
            assertTrue(r1.isWeakConflictDetection());
            assertEquals(VaultWebDavSyncClient.sha256Hex(v1), r1.getContentSha256Hex());

            // Update with matching SHA-256 succeeds and writes backup
            VaultWebDavSyncClient.UploadResult r2 = client.uploadWithBackupAndPruning(
                    "/vault.pkv", v2, null, r1.getContentSha256Hex(), 3);
            assertTrue(r2.isWeakConflictDetection());
            assertNotNull(r2.getBackupPath());

            // Simulate another device overwriting remote without updating our lastKnownSha256
            server.putDirect("/dav/vault.pkv", v3, null);
            try {
                client.uploadWithBackupAndPruning("/vault.pkv", v1, null, r2.getContentSha256Hex(), 3);
                fail("Expected CONTENT_HASH_MISMATCH when server omits ETag and remote bytes changed");
            } catch (VaultSyncConflictException conflict) {
                assertEquals(VaultSyncConflictException.ConflictReason.CONTENT_HASH_MISMATCH, conflict.getReason());
                assertTrue(conflict.isWeakConflictDetection());
                assertEquals(VaultWebDavSyncClient.sha256Hex(v3), conflict.getActualRemoteSha256());
            }
        }
    }

    @Test
    public void rejectsPlaintextUploadAndXxeXmlPayload() throws Exception {
        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {

            // Plaintext must be rejected before hitting the network
            try {
                client.putConditional("/vault.pkv", "plaintext-secret-json".getBytes(StandardCharsets.UTF_8), null, true);
                fail("Plaintext upload must be rejected");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("non-PKV1"));
            }
            assertTrue("No HTTP request should be sent for non-PKV1 payload", server.recordedRequests.isEmpty());

            // XXE DOCTYPE response must be rejected by hardened XML parser
            server.injectXxeOnPropfind = true;
            try {
                client.fetchMetadata("/vault.pkv");
                fail("XXE DOCTYPE response must be rejected");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("PROPFIND"));
            }
        }
    }

    @Test
    public void conflictResolutionAllThreeStrategiesPreserveAllData() throws Exception {
        File conflictDir = tempFolder.newFolder("conflicts");

        // Shared base entry + divergent entry + local-only + remote-only
        VaultEntry sharedUnchanged = VaultEntry.newCredential("Shared")
                .id("entry-shared")
                .username("u").password("p")
                .updatedAtEpochMs(1000L).revision(1L).build();
        VaultEntry divergentLocal = VaultEntry.newCredential("Bank")
                .id("entry-bank")
                .username("alice").password("local-new-pw")
                .updatedAtEpochMs(3000L).revision(2L).build();
        VaultEntry divergentRemote = VaultEntry.newCredential("Bank")
                .id("entry-bank")
                .username("alice").password("remote-alt-pw")
                .updatedAtEpochMs(2000L).revision(2L).build();
        VaultEntry localOnly = VaultEntry.newSecureNote("LocalNote")
                .id("entry-local").notes("only-local").build();
        VaultEntry remoteOnly = VaultEntry.newSecureNote("RemoteNote")
                .id("entry-remote").notes("only-remote").build();

        VaultDocument localDoc = VaultDocument.of(Arrays.asList(sharedUnchanged, divergentLocal, localOnly));
        VaultDocument remoteDoc = VaultDocument.of(Arrays.asList(sharedUnchanged, divergentRemote, remoteOnly));

        // Strategy 1: KEEP_LOCAL_SAVE_REMOTE_COPY
        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {
            VaultStore localStore = newFastStore(tempFolder.newFolder("strat1"));
            VaultDocument savedLocal = localStore.create(localDoc, MASTER_PW);
            server.putDirect("/dav/vault.pkv", createEncryptedVaultBytes(remoteDoc), "\"remote-etag-1\"");

            VaultSyncConfig config = loopbackConfig(server).toBuilder()
                    .lastSyncedEtag("\"stale-etag\"").build();
            VaultWebDavSyncCoordinator.SyncOutcome outcome = VaultWebDavSyncCoordinator.syncLocalToRemote(
                    localStore, client, config, MASTER_PW, conflictDir,
                    c -> VaultWebDavSyncCoordinator.ConflictResolutionChoice.KEEP_LOCAL_SAVE_REMOTE_COPY);

            assertTrue(outcome.isConflictResolved());
            assertNotNull(outcome.getRemoteConflictCopyPath());
            assertNotNull(outcome.getLocalConflictCopyFile());
            assertTrue(outcome.getLocalConflictCopyFile().isFile());
            // Remote now holds savedLocal
            VaultStore verifyRemote = newFastStore(tempFolder.newFolder("strat1-verify-remote"));
            assertEquals(savedLocal, VaultWebDavSyncCoordinator.restoreFromBackup(
                    verifyRemote, client, "/vault.pkv", MASTER_PW));
            // Remote conflict copy holds remoteDoc (zero data loss)
            VaultStore verifyCopy = newFastStore(tempFolder.newFolder("strat1-verify-copy"));
            assertEquals(remoteDoc, verifyCopy.importBackup(outcome.getLocalConflictCopyFile(), MASTER_PW));
        }

        // Strategy 2: KEEP_REMOTE_SAVE_LOCAL_COPY
        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {
            VaultStore localStore = newFastStore(tempFolder.newFolder("strat2"));
            VaultDocument savedLocal = localStore.create(localDoc, MASTER_PW);
            server.putDirect("/dav/vault.pkv", createEncryptedVaultBytes(remoteDoc), "\"remote-etag-2\"");

            VaultSyncConfig config = loopbackConfig(server).toBuilder()
                    .lastSyncedEtag("\"stale-etag\"").build();
            VaultWebDavSyncCoordinator.SyncOutcome outcome = VaultWebDavSyncCoordinator.syncLocalToRemote(
                    localStore, client, config, MASTER_PW, conflictDir,
                    c -> VaultWebDavSyncCoordinator.ConflictResolutionChoice.KEEP_REMOTE_SAVE_LOCAL_COPY);

            assertTrue(outcome.isConflictResolved());
            assertEquals("\"remote-etag-2\"", outcome.getUpdatedConfig().getLastSyncedEtag());
            assertEquals(remoteDoc, localStore.unlock(MASTER_PW));
            // Local conflict copy holds savedLocal (zero data loss)
            VaultStore verifyCopy = newFastStore(tempFolder.newFolder("strat2-verify-copy"));
            assertEquals(savedLocal, verifyCopy.importBackup(outcome.getLocalConflictCopyFile(), MASTER_PW));
        }

        // Strategy 3: ENTRY_LEVEL_MERGE
        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {
            VaultStore localStore = newFastStore(tempFolder.newFolder("strat3"));
            localStore.create(localDoc, MASTER_PW);
            server.putDirect("/dav/vault.pkv", createEncryptedVaultBytes(remoteDoc), "\"remote-etag-3\"");

            VaultSyncConfig config = loopbackConfig(server).toBuilder()
                    .lastSyncedEtag("\"stale-etag\"").build();
            VaultWebDavSyncCoordinator.SyncOutcome outcome = VaultWebDavSyncCoordinator.syncLocalToRemote(
                    localStore, client, config, MASTER_PW, conflictDir,
                    c -> VaultWebDavSyncCoordinator.ConflictResolutionChoice.ENTRY_LEVEL_MERGE);

            assertTrue(outcome.isConflictResolved());
            assertNotNull(outcome.getMergeResult());
            assertEquals(1, outcome.getMergeResult().getLocalOnlyCount());
            assertEquals(1, outcome.getMergeResult().getRemoteOnlyCount());
            assertEquals(1, outcome.getMergeResult().getIdenticalCount());
            assertEquals(1, outcome.getMergeResult().getPreservedConflictCopies().size());

            VaultDocument mergedLocal = localStore.unlock(MASTER_PW);
            // 1 shared + 1 localOnly + 1 remoteOnly + 1 winning Bank + 1 Bank (Conflict Copy) = 5 entries
            assertEquals(5, mergedLocal.getEntries().size());
            boolean hasLocalPw = false;
            boolean hasRemotePw = false;
            for (VaultEntry entry : mergedLocal.getEntries()) {
                if ("local-new-pw".equals(entry.getPassword())) hasLocalPw = true;
                if ("remote-alt-pw".equals(entry.getPassword())) hasRemotePw = true;
            }
            assertTrue("Winning local password must be present", hasLocalPw);
            assertTrue("Divergent remote password must be preserved as conflict copy", hasRemotePw);

            // Verify remote matches mergedLocal
            VaultStore verifyRemote = newFastStore(tempFolder.newFolder("strat3-verify-remote"));
            assertEquals(mergedLocal, VaultWebDavSyncCoordinator.restoreFromBackup(
                    verifyRemote, client, "/vault.pkv", MASTER_PW));
        }
    }

    @Test
    public void conflictMergerSameContentDetectsIssuerAccountTotpAndDeletedDifferences() throws Exception {
        TotpConfig totpA = TotpConfig.ofDefault("JBSWY3DPEHPK3PXP");
        TotpConfig totpB = TotpConfig.ofDefault("GEZDGNBVGY3TQOJQ");

        VaultEntry base = VaultEntry.newTotp("GitHub", "alice@example.com", totpA)
                .id("entry-totp-1")
                .updatedAtEpochMs(1000L)
                .revision(1L)
                .build();

        VaultEntry identical = base.toBuilder()
                .updatedAtEpochMs(2000L)
                .revision(2L)
                .build();
        assertTrue(VaultConflictMerger.sameContent(base, identical));

        VaultEntry diffIssuer = base.toBuilder().issuer("GitHub Enterprise").updatedAtEpochMs(2000L).build();
        assertFalse(VaultConflictMerger.sameContent(base, diffIssuer));

        VaultEntry diffAccount = base.toBuilder().account("bob@example.com").updatedAtEpochMs(2000L).build();
        assertFalse(VaultConflictMerger.sameContent(base, diffAccount));

        VaultEntry diffTotp = base.toBuilder().totp(totpB).updatedAtEpochMs(2000L).build();
        assertFalse(VaultConflictMerger.sameContent(base, diffTotp));

        VaultEntry deletedEntry = base.markDeleted(2000L);
        assertFalse(VaultConflictMerger.sameContent(base, deletedEntry));
        assertTrue(VaultConflictMerger.sameContent(deletedEntry, base.markDeleted(3000L)));

        // Merging divergent issuer, account, totp, or deleted state preserves conflict copies instead of dropping edits.
        VaultConflictMerger.MergeResult issuerMerge = VaultConflictMerger.merge(
                VaultDocument.of(Collections.singletonList(base)),
                VaultDocument.of(Collections.singletonList(diffIssuer)));
        assertEquals(1, issuerMerge.getPreservedConflictCopies().size());
        assertEquals(2, issuerMerge.getMergedDocument().getEntries().size());

        VaultConflictMerger.MergeResult accountMerge = VaultConflictMerger.merge(
                VaultDocument.of(Collections.singletonList(base)),
                VaultDocument.of(Collections.singletonList(diffAccount)));
        assertEquals(1, accountMerge.getPreservedConflictCopies().size());

        VaultConflictMerger.MergeResult totpMerge = VaultConflictMerger.merge(
                VaultDocument.of(Collections.singletonList(base)),
                VaultDocument.of(Collections.singletonList(diffTotp)));
        assertEquals(1, totpMerge.getPreservedConflictCopies().size());

        VaultConflictMerger.MergeResult deletedMerge = VaultConflictMerger.merge(
                VaultDocument.of(Collections.singletonList(base)),
                VaultDocument.of(Collections.singletonList(deletedEntry)));
        assertEquals(1, deletedMerge.getPreservedConflictCopies().size());
        assertEquals(2, deletedMerge.getMergedDocument().getEntries().size());
    }

    @Test
    public void syncCoordinatorRecoversLocalVaultWhenOnlyBakFileExists() throws Exception {
        File dir = tempFolder.newFolder("bak-recovery");
        File targetFile = new File(dir, VaultStore.DEFAULT_FILE_NAME);
        File bakFile = new File(targetFile.getPath() + ".bak");

        VaultDocument doc = VaultDocument.of(Collections.singletonList(
                VaultEntry.newSecureNote("Recovered").notes("From .bak").build()));
        byte[] encrypted = createEncryptedVaultBytes(doc);
        Files.write(bakFile.toPath(), encrypted);
        assertFalse("Primary target file must not exist", targetFile.exists());
        assertTrue("Backup .bak file must exist", bakFile.isFile());

        // Simulate Android AtomicFile backend where target is absent and only .bak exists.
        VaultFileBackend bakOnlyBackend = new VaultFileBackend() {
            @Override
            public File targetFile() {
                return targetFile;
            }

            @Override
            public boolean exists() {
                return targetFile.exists() || bakFile.exists();
            }

            @Override
            public byte[] read() throws IOException {
                return targetFile.exists()
                        ? Files.readAllBytes(targetFile.toPath())
                        : Files.readAllBytes(bakFile.toPath());
            }

            @Override
            public void write(byte[] data) throws IOException {
                Files.write(targetFile.toPath(), data);
                Files.deleteIfExists(bakFile.toPath());
            }

            @Override
            public void delete() throws IOException {
                Files.deleteIfExists(targetFile.toPath());
                Files.deleteIfExists(bakFile.toPath());
            }
        };

        VaultStore bakStore = new VaultStore(
                bakOnlyBackend,
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);

        assertArrayEquals(encrypted, VaultWebDavSyncCoordinator.readLocalEncryptedVault(bakStore));

        try (VaultLoopbackWebDavServer server = new VaultLoopbackWebDavServer("/dav");
             VaultWebDavSyncClient client = newLoopbackClient(server)) {
            VaultWebDavSyncCoordinator.SyncOutcome outcome = VaultWebDavSyncCoordinator.syncLocalToRemote(
                    bakStore, client, loopbackConfig(server), MASTER_PW, null, null);
            assertFalse(outcome.isConflictResolved());
            VaultStore verifyRemote = newFastStore(tempFolder.newFolder("bak-verify-remote"));
            assertEquals(doc, VaultWebDavSyncCoordinator.restoreFromBackup(
                    verifyRemote, client, "/vault.pkv", MASTER_PW));
        }
    }

    @Test
    public void vaultSyncConfigStoreSealsWithAesGcmAndFailsClosed() throws Exception {
        Map<String, String> backingMap = new HashMap<>();
        VaultSyncConfigStore.KeyValueStore memPrefs = new VaultSyncConfigStore.KeyValueStore() {
            @Override public String getString(String key, String defaultValue) {
                return backingMap.getOrDefault(key, defaultValue);
            }
            @Override public boolean putStringCommit(String key, String value) {
                backingMap.put(key, value);
                return true;
            }
            @Override public boolean removeCommit(String key) {
                backingMap.remove(key);
                return true;
            }
        };

        KeyGenerator keyGen = KeyGenerator.getInstance("AES");
        keyGen.init(256);
        SecretKey aesKey = keyGen.generateKey();
        VaultSyncConfigStore.SecretSealer workingSealer = new VaultSyncConfigStore.SecretSealer() {
            @Override public String seal(String plaintext) {
                return VaultSyncConfigStore.aesGcmSeal(aesKey, plaintext);
            }
            @Override public String open(String sealed) {
                return VaultSyncConfigStore.aesGcmOpen(aesKey, sealed);
            }
        };

        VaultSyncConfigStore store = new VaultSyncConfigStore(memPrefs, workingSealer);
        VaultSyncConfig cfg = VaultSyncConfig.builder()
                .host("https://vps.example.com/dav")
                .username("vaultuser")
                .vaultPath("/pocketkit/vault.pkv")
                .backupRetentionCount(7)
                .lastSyncedEtag("\"etag-42\"")
                .build();
        assertTrue(store.save(cfg, "SuperSecretWebDavPass!"));

        // Raw stored JSON must NEVER contain the plaintext password
        String rawStored = backingMap.values().iterator().next();
        assertFalse(rawStored.contains("SuperSecretWebDavPass!"));

        VaultSyncConfigStore.SavedConfig loaded = store.load();
        assertNotNull(loaded);
        assertEquals("SuperSecretWebDavPass!", loaded.password);
        assertEquals("https://vps.example.com/dav", loaded.config.getHost());
        assertEquals(7, loaded.config.getBackupRetentionCount());
        assertEquals("\"etag-42\"", loaded.config.getLastSyncedEtag());

        // Fail-closed test: broken keystore sealer must refuse to save and write NOTHING
        Map<String, String> failClosedMap = new HashMap<>();
        VaultSyncConfigStore.KeyValueStore failClosedPrefs = new VaultSyncConfigStore.KeyValueStore() {
            @Override public String getString(String key, String defaultValue) {
                return failClosedMap.getOrDefault(key, defaultValue);
            }
            @Override public boolean putStringCommit(String key, String value) {
                failClosedMap.put(key, value);
                return true;
            }
            @Override public boolean removeCommit(String key) {
                failClosedMap.remove(key);
                return true;
            }
        };
        VaultSyncConfigStore.SecretSealer brokenSealer = new VaultSyncConfigStore.SecretSealer() {
            @Override public String seal(String plaintext) { return ""; }
            @Override public String open(String sealed) { return ""; }
        };
        VaultSyncConfigStore brokenStore = new VaultSyncConfigStore(failClosedPrefs, brokenSealer);
        assertFalse("Must fail closed when keystore sealing fails",
                brokenStore.save(cfg, "NeverStorePlaintext!"));
        assertTrue("Nothing may be written when sealing fails", failClosedMap.isEmpty());
    }

    private VaultSyncConfig loopbackConfig(VaultLoopbackWebDavServer server) {
        return VaultSyncConfig.builder()
                .host("http://" + InetAddress.getLoopbackAddress().getHostAddress()
                        + ":" + server.port() + server.baseRaw)
                .allowCleartextHttp(true)
                .vaultPath("/vault.pkv")
                .backupRetentionCount(5)
                .build();
    }

    private VaultWebDavSyncClient newLoopbackClient(VaultLoopbackWebDavServer server) throws IOException {
        return new VaultWebDavSyncClient(loopbackConfig(server), "test-pass");
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /**
     * Pure Java 17 embedded loopback WebDAV server supporting PROPFIND (Depth 0 & 1 with getetag),
     * HEAD, GET, conditional PUT (If-Match, If-None-Match), MKCOL, and DELETE.
     */
    private static final class VaultLoopbackWebDavServer implements Closeable {
        static final class StoredFile {
            final byte[] bytes;
            final String etag;
            final String lastModified;

            StoredFile(byte[] bytes, String etag, String lastModified) {
                this.bytes = bytes;
                this.etag = etag;
                this.lastModified = lastModified;
            }
        }

        final String baseRaw;
        final Map<String, StoredFile> files = new ConcurrentHashMap<>();
        final Set<String> directories = ConcurrentHashMap.newKeySet();
        final List<String> recordedRequests = new CopyOnWriteArrayList<>();
        final AtomicInteger etagSeq = new AtomicInteger(1);
        volatile boolean omitEtags;
        volatile boolean rejectPropfindWith405;
        volatile boolean injectXxeOnPropfind;

        private final ServerSocket server;
        private volatile boolean stopped;

        VaultLoopbackWebDavServer(String baseRaw) throws IOException {
            this.baseRaw = baseRaw;
            this.directories.add(baseRaw);
            this.server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            Thread thread = new Thread(() -> {
                while (!stopped) {
                    try (Socket socket = server.accept()) {
                        handle(socket);
                    } catch (IOException ignored) {
                        if (stopped) break;
                    }
                }
            }, "vault-webdav-loopback");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        void putDirect(String path, byte[] bytes, String etag) {
            files.put(path, new StoredFile(bytes, etag, "Wed, 21 Oct 2026 07:28:00 GMT"));
        }

        @Override
        public void close() throws IOException {
            stopped = true;
            server.close();
        }

        private void handle(Socket socket) throws IOException {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String method = parts[0];
            String target = normalizeTarget(parts.length > 1 ? parts[1] : "/");

            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }
            int contentLength = headers.containsKey("content-length")
                    ? Integer.parseInt(headers.get("content-length")) : 0;
            byte[] body = new byte[contentLength];
            int offset = 0;
            while (offset < contentLength) {
                int r = in.read(body, offset, contentLength - offset);
                if (r == -1) break;
                offset += r;
            }

            StringBuilder log = new StringBuilder(method).append(' ').append(target);
            if (headers.containsKey("if-match")) log.append("|if-match=").append(headers.get("if-match"));
            if (headers.containsKey("if-none-match")) log.append("|if-none-match=").append(headers.get("if-none-match"));
            recordedRequests.add(log.toString());

            switch (method) {
                case "PROPFIND":
                    handlePropfind(target, headers.getOrDefault("depth", "0"), out);
                    return;
                case "HEAD":
                    handleGetOrHead(target, true, out);
                    return;
                case "GET":
                    handleGetOrHead(target, false, out);
                    return;
                case "PUT":
                    handlePut(target, headers, body, out);
                    return;
                case "MKCOL":
                    handleMkcol(target, out);
                    return;
                case "DELETE":
                    handleDelete(target, out);
                    return;
                default:
                    writeResponse(out, "405 Method Not Allowed", "text/plain", null, new byte[0]);
            }
        }

        private void handlePropfind(String target, String depth, OutputStream out) throws IOException {
            if (rejectPropfindWith405) {
                writeResponse(out, "405 Method Not Allowed", "text/plain", null, new byte[0]);
                return;
            }
            if (injectXxeOnPropfind) {
                String xxe = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                        + "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                        + "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>" + target
                        + "</d:href></d:response></d:multistatus>";
                writeResponse(out, "207 Multi-Status", "application/xml; charset=utf-8",
                        null, xxe.getBytes(StandardCharsets.UTF_8));
                return;
            }

            StoredFile file = files.get(target);
            boolean isDir = directories.contains(target);
            if (file == null && !isDir) {
                writeResponse(out, "404 Not Found", "text/plain", null, new byte[0]);
                return;
            }

            StringBuilder xml = new StringBuilder();
            xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\">");
            if (file != null) {
                appendFileResponse(xml, target, file);
            } else {
                xml.append("<d:response><d:href>").append(target).append("/</d:href>")
                        .append("<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>")
                        .append("</d:prop></d:propstat></d:response>");
                if ("1".equals(depth)) {
                    String prefix = target + "/";
                    for (Map.Entry<String, StoredFile> entry : files.entrySet()) {
                        String key = entry.getKey();
                        if (key.startsWith(prefix) && key.indexOf('/', prefix.length()) == -1) {
                            appendFileResponse(xml, key, entry.getValue());
                        }
                    }
                }
            }
            xml.append("</d:multistatus>");
            writeResponse(out, "207 Multi-Status", "application/xml; charset=utf-8",
                    null, xml.toString().getBytes(StandardCharsets.UTF_8));
        }

        private void appendFileResponse(StringBuilder xml, String href, StoredFile file) {
            xml.append("<d:response><d:href>").append(href).append("</d:href>")
                    .append("<d:propstat><d:prop>")
                    .append("<d:getcontentlength>").append(file.bytes.length).append("</d:getcontentlength>")
                    .append("<d:getlastmodified>").append(file.lastModified).append("</d:getlastmodified>");
            if (!omitEtags && file.etag != null) {
                xml.append("<d:getetag>").append(escapeXml(file.etag)).append("</d:getetag>");
            }
            xml.append("<d:resourcetype/></d:prop></d:propstat></d:response>");
        }

        private void handleGetOrHead(String target, boolean headOnly, OutputStream out) throws IOException {
            StoredFile file = files.get(target);
            if (file == null) {
                writeResponse(out, "404 Not Found", "text/plain", null, new byte[0]);
                return;
            }
            Map<String, String> extra = new LinkedHashMap<>();
            if (!omitEtags && file.etag != null) {
                extra.put("ETag", file.etag);
            }
            extra.put("Last-Modified", file.lastModified);
            if (headOnly) {
                extra.put("Content-Length", String.valueOf(file.bytes.length));
                writeHeadResponse(out, "200 OK", "application/octet-stream", extra);
            } else {
                writeResponse(out, "200 OK", "application/octet-stream", extra, file.bytes);
            }
        }

        private void handlePut(String target, Map<String, String> headers, byte[] body, OutputStream out)
                throws IOException {
            String parent = target.substring(0, Math.max(0, target.lastIndexOf('/')));
            if (!parent.isEmpty() && !directories.contains(parent)) {
                writeResponse(out, "409 Conflict", "text/plain", null, new byte[0]);
                return;
            }
            StoredFile existing = files.get(target);
            String ifNoneMatch = headers.get("if-none-match");
            if ("*".equals(ifNoneMatch) && existing != null) {
                Map<String, String> extra = new LinkedHashMap<>();
                if (!omitEtags && existing.etag != null) extra.put("ETag", existing.etag);
                writeResponse(out, "412 Precondition Failed", "text/plain", extra, new byte[0]);
                return;
            }
            String ifMatch = headers.get("if-match");
            if (ifMatch != null) {
                if (existing == null || existing.etag == null
                        || !VaultWebDavSyncClient.etagEquals(ifMatch, existing.etag)) {
                    Map<String, String> extra = new LinkedHashMap<>();
                    if (!omitEtags && existing != null && existing.etag != null) extra.put("ETag", existing.etag);
                    writeResponse(out, "412 Precondition Failed", "text/plain", extra, new byte[0]);
                    return;
                }
            }
            String newEtag = omitEtags ? null : "\"etag-" + etagSeq.getAndIncrement() + "\"";
            files.put(target, new StoredFile(body, newEtag, "Wed, 21 Oct 2026 07:29:00 GMT"));
            Map<String, String> extra = new LinkedHashMap<>();
            if (newEtag != null) extra.put("ETag", newEtag);
            writeResponse(out, existing == null ? "201 Created" : "204 No Content",
                    "text/plain", extra, new byte[0]);
        }

        private void handleMkcol(String target, OutputStream out) throws IOException {
            if (directories.contains(target)) {
                writeResponse(out, "405 Method Not Allowed", "text/plain", null, new byte[0]);
                return;
            }
            directories.add(target);
            writeResponse(out, "201 Created", "text/plain", null, new byte[0]);
        }

        private void handleDelete(String target, OutputStream out) throws IOException {
            if (files.remove(target) != null || directories.remove(target)) {
                writeResponse(out, "204 No Content", "text/plain", null, new byte[0]);
            } else {
                writeResponse(out, "404 Not Found", "text/plain", null, new byte[0]);
            }
        }

        private static String normalizeTarget(String target) {
            String out = target;
            while (out.endsWith("/") && out.length() > 1) {
                out = out.substring(0, out.length() - 1);
            }
            return out;
        }

        private static String escapeXml(String value) {
            return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    .replace("\"", "&quot;");
        }

        private static void writeHeadResponse(
                OutputStream out, String status, String contentType, Map<String, String> extra)
                throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(status).append("\r\n")
                    .append("Content-Type: ").append(contentType).append("\r\n");
            if (extra != null) {
                for (Map.Entry<String, String> e : extra.entrySet()) {
                    sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        private static void writeResponse(
                OutputStream out, String status, String contentType, Map<String, String> extra, byte[] body)
                throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(status).append("\r\n")
                    .append("Content-Type: ").append(contentType).append("\r\n")
                    .append("Content-Length: ").append(body.length).append("\r\n");
            if (extra != null) {
                for (Map.Entry<String, String> e : extra.entrySet()) {
                    sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    byte[] bytes = out.toByteArray();
                    int len = bytes.length;
                    if (len > 0 && bytes[len - 1] == '\r') len--;
                    return new String(bytes, 0, len, StandardCharsets.US_ASCII);
                }
                out.write(b);
            }
            return out.size() == 0 ? null : new String(out.toByteArray(), StandardCharsets.US_ASCII);
        }
    }
}
