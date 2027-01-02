package cn.xianhua.pocketkit.vault;

import org.json.JSONArray;
import org.json.JSONObject;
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
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Unit tests for {@link VaultSyncUiHelper}, {@link VaultSessionManager#reloadFromStore()},
 * fail-closed credential saving/clearing, mandatory GitHub private-repository verification across
 * all coordinator actions, WebDAV conflict prompt mapping, and post-restore session broadcast.
 */
public final class VaultSyncCoordinatorWiringTest {

    private static final String TEST_PAT = "github_pat_11WIRINGTEST000111222333444";
    private static final VaultGitHubConfig GH_CONFIG =
            new VaultGitHubConfig("alice/private-vault", "main", "vault.pkv1");
    private static final char[] MASTER_PW = "MasterWiringPass#2026".toCharArray();

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private VaultStore newFastStore(File dir) {
        return new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    private VaultSessionManager newSessionManager(VaultStore store) {
        return VaultSessionManager.createForTesting(
                store,
                (task, delayMs) -> () -> {},
                () -> 0L);
    }

    private static byte[] encryptDoc(VaultDocument doc, char[] password) throws Exception {
        byte[] json = doc.toJsonBytes();
        byte[] salt = Pkv1Envelope.generateSalt();
        try {
            return Pkv1Envelope.encrypt(
                    json,
                    password,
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

    private static Response jsonResponse(Request req, int code, String json) {
        return new Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("HTTP " + code)
                .body(ResponseBody.create(json, MediaType.parse("application/json; charset=utf-8")))
                .build();
    }

    private static VaultGitHubCredentialStore newGitHubStore(boolean failSeal, Map<String, String> backing)
            throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        SecretKey key = gen.generateKey();
        SecureRandom random = new SecureRandom();

        VaultGitHubCredentialStore.KeyValueBackend kv = new VaultGitHubCredentialStore.KeyValueBackend() {
            @Override
            public String getString(String k, String def) {
                return backing.getOrDefault(k, def);
            }

            @Override
            public boolean putBatch(String repository, String branch, String vaultPath, String sealedPat) {
                backing.put(VaultGitHubCredentialStore.KEY_REPOSITORY, repository);
                backing.put(VaultGitHubCredentialStore.KEY_BRANCH, branch);
                backing.put(VaultGitHubCredentialStore.KEY_VAULT_PATH, vaultPath);
                backing.put(VaultGitHubCredentialStore.KEY_SEALED_PAT, sealedPat);
                return true;
            }

            @Override
            public boolean putString(String k, String v) {
                backing.put(k, v);
                return true;
            }

            @Override
            public boolean clearAll() {
                backing.clear();
                return true;
            }
        };

        VaultGitHubCredentialStore.SecretSealer sealer = new VaultGitHubCredentialStore.SecretSealer() {
            @Override
            public String seal(String plaintext) throws Exception {
                if (failSeal) {
                    throw new IllegalStateException("Keystore unavailable");
                }
                byte[] iv = new byte[12];
                random.nextBytes(iv);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
                return VaultGitHubCredentialStore.encodeSealed(
                        iv, cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
            }

            @Override
            public String open(String sealed) throws Exception {
                byte[][] parts = VaultGitHubCredentialStore.decodeSealed(sealed);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, parts[0]));
                return new String(cipher.doFinal(parts[1]), StandardCharsets.UTF_8);
            }
        };

        return new VaultGitHubCredentialStore(kv, sealer);
    }

    private static VaultSyncConfigStore newWebDavStore(boolean failSeal, Map<String, String> backing)
            throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        SecretKey key = gen.generateKey();

        VaultSyncConfigStore.KeyValueStore kv = new VaultSyncConfigStore.KeyValueStore() {
            @Override
            public String getString(String k, String defaultValue) {
                return backing.getOrDefault(k, defaultValue);
            }

            @Override
            public boolean putStringCommit(String k, String value) {
                backing.put(k, value);
                return true;
            }

            @Override
            public boolean removeCommit(String k) {
                backing.remove(k);
                return true;
            }
        };

        VaultSyncConfigStore.SecretSealer sealer = new VaultSyncConfigStore.SecretSealer() {
            @Override
            public String seal(String plaintext) {
                return failSeal ? "" : VaultSyncConfigStore.aesGcmSeal(key, plaintext);
            }

            @Override
            public String open(String sealed) {
                return VaultSyncConfigStore.aesGcmOpen(key, sealed);
            }
        };

        return new VaultSyncConfigStore(kv, sealer);
    }

    @Test
    public void gitHubAndWebDavCredentialSaveClearAndFailClosed() throws Exception {
        // 1. GitHub save, reload, clear
        Map<String, String> ghMap = new HashMap<>();
        VaultGitHubCredentialStore ghStore = newGitHubStore(false, ghMap);
        assertEquals(
                VaultSyncUiHelper.CredentialSaveResult.NOT_REQUESTED,
                VaultSyncUiHelper.saveGitHubCredentials(ghStore, GH_CONFIG, TEST_PAT, false));
        assertTrue(ghMap.isEmpty());

        assertEquals(
                VaultSyncUiHelper.CredentialSaveResult.SAVED,
                VaultSyncUiHelper.saveGitHubCredentials(ghStore, GH_CONFIG, TEST_PAT, true));
        assertFalse("PAT must never be stored in plaintext", ghMap.values().contains(TEST_PAT));
        ghStore.setTrackedBlobSha(GH_CONFIG, "abc1234567890");
        VaultGitHubCredentialStore.SavedCredentials loadedGh = ghStore.load();
        assertNotNull(loadedGh);
        assertEquals(GH_CONFIG, loadedGh.config);
        assertEquals(TEST_PAT, loadedGh.pat);

        assertTrue(ghStore.clear());
        assertNull(ghStore.load());
        assertEquals("", ghStore.getTrackedBlobSha(GH_CONFIG));

        // 2. GitHub fail-closed when Keystore sealing fails
        Map<String, String> ghFailMap = new HashMap<>();
        VaultGitHubCredentialStore ghFailStore = newGitHubStore(true, ghFailMap);
        assertEquals(
                VaultSyncUiHelper.CredentialSaveResult.SEAL_FAILED_IN_MEMORY_ONLY,
                VaultSyncUiHelper.saveGitHubCredentials(ghFailStore, GH_CONFIG, TEST_PAT, true));
        assertTrue("Nothing must be written to disk on sealing failure", ghFailMap.isEmpty());

        // 3. WebDAV save, reload, clear
        Map<String, String> davMap = new HashMap<>();
        VaultSyncConfigStore davStore = newWebDavStore(false, davMap);
        VaultSyncConfig davCfg = VaultSyncUiHelper.buildWebDavConfig(
                "dav.example.com", 443, "/dav", "/vault.pkv", "alice", false, 10, null);
        assertEquals(
                VaultSyncUiHelper.CredentialSaveResult.SAVED,
                VaultSyncUiHelper.saveWebDavCredentials(davStore, davCfg, "WebDavSecret!99", true));
        assertFalse(davMap.toString().contains("WebDavSecret!99"));
        VaultSyncConfigStore.SavedConfig loadedDav = davStore.load();
        assertNotNull(loadedDav);
        assertEquals("dav.example.com", loadedDav.config.getHost());
        assertEquals("WebDavSecret!99", loadedDav.password);

        assertTrue(davStore.clear());
        assertNull(davStore.load());

        // 4. WebDAV fail-closed when Keystore sealing fails
        Map<String, String> davFailMap = new HashMap<>();
        VaultSyncConfigStore davFailStore = newWebDavStore(true, davFailMap);
        assertEquals(
                VaultSyncUiHelper.CredentialSaveResult.SEAL_FAILED_IN_MEMORY_ONLY,
                VaultSyncUiHelper.saveWebDavCredentials(davFailStore, davCfg, "WebDavSecret!99", true));
        assertTrue("Nothing must be written to disk on WebDAV sealing failure", davFailMap.isEmpty());
    }

    @Test
    public void publicGitHubRepositoryRejectedBeforeEveryAction() throws Exception {
        File dir = tempFolder.newFolder("public-repo-reject");
        VaultStore store = newFastStore(dir);
        VaultSessionManager manager = newSessionManager(store);
        VaultEntry local = VaultEntry.newCredential("LocalSecret").password("pw1").build();
        manager.createAndUnlock(VaultDocument.of(Arrays.asList(local)), MASTER_PW);

        List<String> pathsCalled = new ArrayList<>();
        Interceptor publicRepoTransport = chain -> {
            Request req = chain.request();
            pathsCalled.add(req.method() + " " + req.url().encodedPath());
            if ("GET".equals(req.method()) && req.url().encodedPath().equals("/repos/alice/private-vault")) {
                return jsonResponse(req, 200, "{\"full_name\":\"alice/private-vault\",\"private\":false,\"default_branch\":\"main\"}");
            }
            fail("No upload, download, or history request may execute for a public repo: " + req.url());
            return null;
        };

        VaultGitHubSyncCoordinator coordinator = new VaultGitHubSyncCoordinator(
                store,
                new VaultGitHubSyncClient(publicRepoTransport),
                newGitHubStore(false, new HashMap<>()));

        // Push
        try {
            VaultSyncUiHelper.verifiedGitHubPush(coordinator, GH_CONFIG, TEST_PAT, "push");
            fail("Expected PUBLIC_REPOSITORY_REJECTED on push");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED, ex.getErrorCode());
            assertTrue(VaultSyncUiHelper.describeGitHubSyncError(ex).contains("私有仓库"));
        }

        // Pull
        try {
            VaultSyncUiHelper.verifiedGitHubPull(coordinator, manager, GH_CONFIG, TEST_PAT, MASTER_PW);
            fail("Expected PUBLIC_REPOSITORY_REJECTED on pull");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED, ex.getErrorCode());
        }

        // Backup upload
        try {
            VaultSyncUiHelper.verifiedGitHubBackup(coordinator, GH_CONFIG, TEST_PAT, Instant.now());
            fail("Expected PUBLIC_REPOSITORY_REJECTED on backup");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED, ex.getErrorCode());
        }

        // History listing
        try {
            VaultSyncUiHelper.verifiedGitHubHistory(coordinator, GH_CONFIG, TEST_PAT, 10);
            fail("Expected PUBLIC_REPOSITORY_REJECTED on listHistory");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED, ex.getErrorCode());
        }

        // Preview rollback
        String sha = "1111111111111111111111111111111111111111";
        try {
            VaultSyncUiHelper.verifiedGitHubPreviewRollback(coordinator, GH_CONFIG, TEST_PAT, sha, MASTER_PW);
            fail("Expected PUBLIC_REPOSITORY_REJECTED on previewRollback");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED, ex.getErrorCode());
        }

        // Restore commit
        try {
            VaultSyncUiHelper.verifiedGitHubRestoreFromCommit(coordinator, manager, GH_CONFIG, TEST_PAT, sha, MASTER_PW);
            fail("Expected PUBLIC_REPOSITORY_REJECTED on restoreFromCommit");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED, ex.getErrorCode());
        }

        assertEquals(6, pathsCalled.size());
        for (String call : pathsCalled) {
            assertEquals("GET /repos/alice/private-vault", call);
        }
    }

    @Test
    public void gitHubRollbackPreviewDoesNotModifyDiskAndRestoreRefreshesSessionAndListeners() throws Exception {
        File dir = tempFolder.newFolder("gh-rollback-refresh");
        VaultStore store = newFastStore(dir);
        VaultSessionManager manager = newSessionManager(store);

        VaultEntry v2Entry = VaultEntry.newCredential("V2-Current").password("v2pw").build();
        manager.createAndUnlock(VaultDocument.of(Arrays.asList(v2Entry)), MASTER_PW);
        byte[] diskBeforePreview = store.readEncryptedEnvelopeBytes();

        VaultEntry v1Entry = VaultEntry.newCredential("V1-Restored").password("v1pw").build();
        VaultDocument v1Doc = VaultDocument.of(Arrays.asList(v1Entry));
        byte[] v1Ciphertext = encryptDoc(v1Doc, MASTER_PW);

        String commitV1 = "1111111111111111111111111111111111111111";
        String commitsJson = new JSONArray()
                .put(new JSONObject()
                        .put("sha", commitV1)
                        .put("commit", new JSONObject()
                                .put("message", "V1 backup")
                                .put("author", new JSONObject().put("name", "Alice").put("date", "2026-12-30T09:30:00Z"))))
                .toString();
        String v1ContentsJson = new JSONObject()
                .put("sha", "blobv1sha")
                .put("size", v1Ciphertext.length)
                .put("encoding", "base64")
                .put("content", Base64.getEncoder().encodeToString(v1Ciphertext))
                .toString();

        Interceptor mockTransport = chain -> {
            Request req = chain.request();
            String path = req.url().encodedPath();
            if ("GET".equals(req.method()) && path.equals("/repos/alice/private-vault")) {
                return jsonResponse(req, 200, "{\"private\":true,\"default_branch\":\"main\"}");
            }
            if ("GET".equals(req.method()) && path.equals("/repos/alice/private-vault/commits")) {
                return jsonResponse(req, 200, commitsJson);
            }
            if ("GET".equals(req.method()) && path.equals("/repos/alice/private-vault/contents/vault.pkv1")) {
                return jsonResponse(req, 200, v1ContentsJson);
            }
            return jsonResponse(req, 404, "{}");
        };

        VaultGitHubSyncCoordinator coordinator = new VaultGitHubSyncCoordinator(
                store,
                new VaultGitHubSyncClient(mockTransport),
                newGitHubStore(false, new HashMap<>()));

        AtomicReference<VaultDocument> broadcastDoc = new AtomicReference<>();
        AtomicInteger broadcastCount = new AtomicInteger();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                broadcastDoc.set(document);
                broadcastCount.incrementAndGet();
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
            }
        });

        List<VaultGitHubSyncClient.VaultCommitSummary> history =
                VaultSyncUiHelper.verifiedGitHubHistory(coordinator, GH_CONFIG, TEST_PAT, 10);
        assertEquals(1, history.size());

        // Preview must not modify disk or active session
        VaultDocument preview = VaultSyncUiHelper.verifiedGitHubPreviewRollback(
                coordinator, GH_CONFIG, TEST_PAT, commitV1, MASTER_PW);
        assertEquals("V1-Restored", preview.getActiveEntries().get(0).getTitle());
        assertArrayEquals(diskBeforePreview, store.readEncryptedEnvelopeBytes());
        assertEquals("V2-Current", manager.getDocument().getActiveEntries().get(0).getTitle());
        assertEquals(0, broadcastCount.get());
        String summary = VaultSyncUiHelper.formatRollbackPreview(history.get(0), preview);
        assertTrue(summary.contains("1111111"));
        assertTrue(summary.contains("有效条目：1"));

        // Confirmed restore updates both VaultStore and active VaultSessionManager + notifies listeners
        VaultDocument restored = VaultSyncUiHelper.verifiedGitHubRestoreFromCommit(
                coordinator, manager, GH_CONFIG, TEST_PAT, commitV1, MASTER_PW);
        assertEquals("V1-Restored", restored.getActiveEntries().get(0).getTitle());
        assertEquals("V1-Restored", manager.getDocument().getActiveEntries().get(0).getTitle());
        assertEquals("V1-Restored", store.unlock(MASTER_PW).getActiveEntries().get(0).getTitle());
        assertEquals(1, broadcastCount.get());
        assertNotNull(broadcastDoc.get());
        assertEquals("V1-Restored", broadcastDoc.get().getActiveEntries().get(0).getTitle());
    }

    @Test
    public void webDavConflictPromptMappingAndConfigTargetPreservation() {
        assertEquals(3, VaultSyncUiHelper.conflictChoiceLabels().length);
        assertEquals(
                VaultWebDavSyncCoordinator.ConflictResolutionChoice.KEEP_LOCAL_SAVE_REMOTE_COPY,
                VaultSyncUiHelper.conflictChoiceForIndex(0));
        assertEquals(
                VaultWebDavSyncCoordinator.ConflictResolutionChoice.KEEP_REMOTE_SAVE_LOCAL_COPY,
                VaultSyncUiHelper.conflictChoiceForIndex(1));
        assertEquals(
                VaultWebDavSyncCoordinator.ConflictResolutionChoice.ENTRY_LEVEL_MERGE,
                VaultSyncUiHelper.conflictChoiceForIndex(2));
        assertNull(VaultSyncUiHelper.conflictChoiceForIndex(-1));
        assertNull(VaultSyncUiHelper.conflictChoiceForIndex(3));

        VaultSyncConfig prev = VaultSyncConfig.builder()
                .host("dav.example.com")
                .port(443)
                .basePath("/dav")
                .vaultPath("/vault.pkv")
                .username("alice")
                .lastSyncedEtag("\"etag-1\"")
                .lastSyncedSha256("sha256-1")
                .build();

        VaultSyncConfig sameTarget = VaultSyncUiHelper.buildWebDavConfig(
                "dav.example.com", 443, "/dav", "/vault.pkv", "alice", false, 10, prev);
        assertEquals("\"etag-1\"", sameTarget.getLastSyncedEtag());
        assertEquals("sha256-1", sameTarget.getLastSyncedSha256());

        VaultSyncConfig changedTarget = VaultSyncUiHelper.buildWebDavConfig(
                "other.example.com", 443, "/dav", "/vault.pkv", "alice", false, 10, prev);
        assertNull(changedTarget.getLastSyncedEtag());
        assertNull(changedTarget.getLastSyncedSha256());
    }

    @Test
    public void webDavConflictMergeAndBackupRestoreRefreshSessionAndBroadcastListeners() throws Exception {
        File dir = tempFolder.newFolder("webdav-session-refresh");
        File conflictDir = tempFolder.newFolder("webdav-conflicts");
        VaultStore store = newFastStore(dir);
        VaultSessionManager manager = newSessionManager(store);

        VaultEntry localEntry = VaultEntry.newCredential("LocalItem").password("local-pw").build();
        manager.createAndUnlock(VaultDocument.of(Arrays.asList(localEntry)), MASTER_PW);

        VaultEntry remoteEntry = VaultEntry.newCredential("RemoteItem").password("remote-pw").build();
        VaultDocument remoteDoc = VaultDocument.of(Arrays.asList(remoteEntry));
        byte[] remoteBytes = encryptDoc(remoteDoc, MASTER_PW);

        VaultEntry backupEntry = VaultEntry.newCredential("BackupItem").password("backup-pw").build();
        byte[] backupBytes = encryptDoc(VaultDocument.of(Arrays.asList(backupEntry)), MASTER_PW);

        try (MinimalWebDavServer server = new MinimalWebDavServer()) {
            server.putFile("/vault.pkv", remoteBytes, "\"etag-remote-1\"");
            server.putFile("/backups/vault-20261231T010203000Z-abcdef12.pkv", backupBytes, "\"etag-bak-1\"");

            VaultSyncConfig config = VaultSyncConfig.builder()
                    .host(server.rootUrl())
                    .vaultPath("/vault.pkv")
                    .allowCleartextHttp(true)
                    .backupRetentionCount(5)
                    .build();

            AtomicReference<VaultDocument> lastBroadcast = new AtomicReference<>();
            AtomicInteger broadcastCount = new AtomicInteger();
            manager.addListener(new VaultSessionManager.SessionListener() {
                @Override
                public void onDocumentUpdated(VaultDocument document) {
                    lastBroadcast.set(document);
                    broadcastCount.incrementAndGet();
                }

                @Override
                public void onVaultLocked(VaultSessionManager.LockReason reason) {
                }
            });

            try (VaultWebDavSyncClient client = new VaultWebDavSyncClient(config, "")) {
                // 1. Conflict triggers resolver; choosing ENTRY_LEVEL_MERGE refreshes session & broadcasts
                VaultWebDavSyncCoordinator.SyncOutcome outcome =
                        VaultSyncUiHelper.syncWebDavAndRefreshSession(
                                manager,
                                client,
                                config,
                                MASTER_PW,
                                conflictDir,
                                conflict -> VaultWebDavSyncCoordinator.ConflictResolutionChoice.ENTRY_LEVEL_MERGE);

                assertTrue(outcome.isConflictResolved());
                assertEquals(
                        VaultWebDavSyncCoordinator.ConflictResolutionChoice.ENTRY_LEVEL_MERGE,
                        outcome.getResolutionChoice());
                assertEquals(2, manager.getDocument().getActiveEntries().size());
                assertEquals(1, broadcastCount.get());
                assertEquals(2, lastBroadcast.get().getActiveEntries().size());

                // 2. Restore from backup refreshes session & broadcasts
                VaultDocument restored = VaultSyncUiHelper.restoreWebDavBackupAndRefreshSession(
                        manager,
                        client,
                        "/backups/vault-20261231T010203000Z-abcdef12.pkv",
                        MASTER_PW);
                assertEquals(1, restored.getActiveEntries().size());
                assertEquals("BackupItem", restored.getActiveEntries().get(0).getTitle());
                assertEquals("BackupItem", manager.getDocument().getActiveEntries().get(0).getTitle());
                assertEquals(2, broadcastCount.get());
                assertEquals("BackupItem", lastBroadcast.get().getActiveEntries().get(0).getTitle());
            }
        }
    }

    /** Minimal loopback HTTP WebDAV server for coordinator integration tests. */
    private static final class MinimalWebDavServer implements Closeable {
        private final ServerSocket socket;
        private final Map<String, byte[]> files = new ConcurrentHashMap<>();
        private final Map<String, String> etags = new ConcurrentHashMap<>();
        private final AtomicInteger etagSeq = new AtomicInteger(10);
        private volatile boolean running = true;

        MinimalWebDavServer() throws IOException {
            this.socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            Thread thread = new Thread(this::acceptLoop, "test-webdav-server");
            thread.setDaemon(true);
            thread.start();
        }

        String rootUrl() {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }

        void putFile(String path, byte[] data, String etag) {
            files.put(path, data);
            etags.put(path, etag);
        }

        private void acceptLoop() {
            while (running) {
                try (Socket client = socket.accept()) {
                    handle(client);
                } catch (IOException ignored) {
                    if (!running) return;
                }
            }
        }

        private void handle(Socket client) throws IOException {
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String method = parts[0];
            String path = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }
            int contentLen = 0;
            if (headers.containsKey("content-length")) {
                contentLen = Integer.parseInt(headers.get("content-length"));
            }
            byte[] body = readExact(in, contentLen);

            if ("MKCOL".equals(method)) {
                writeResponse(out, 201, "Created", null, new byte[0]);
            } else if ("PROPFIND".equals(method)) {
                if ("/backups".equals(path)) {
                    StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\">");
                    for (Map.Entry<String, byte[]> entry : files.entrySet()) {
                        if (entry.getKey().startsWith("/backups/")) {
                            xml.append("<d:response><d:href>").append(entry.getKey()).append("</d:href>")
                                    .append("<d:propstat><d:prop><d:getetag>").append(etags.get(entry.getKey()))
                                    .append("</d:getetag><d:getcontentlength>").append(entry.getValue().length)
                                    .append("</d:getcontentlength></d:prop></d:propstat></d:response>");
                        }
                    }
                    xml.append("</d:multistatus>");
                    writeResponse(out, 207, "Multi-Status", null, xml.toString().getBytes(StandardCharsets.UTF_8));
                } else if (files.containsKey(path)) {
                    String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\">"
                            + "<d:response><d:href>" + path + "</d:href><d:propstat><d:prop>"
                            + "<d:getetag>" + etags.get(path) + "</d:getetag>"
                            + "<d:getcontentlength>" + files.get(path).length + "</d:getcontentlength>"
                            + "</d:prop></d:propstat></d:response></d:multistatus>";
                    writeResponse(out, 207, "Multi-Status", etags.get(path), xml.getBytes(StandardCharsets.UTF_8));
                } else {
                    writeResponse(out, 404, "Not Found", null, new byte[0]);
                }
            } else if ("GET".equals(method)) {
                byte[] data = files.get(path);
                if (data == null) {
                    writeResponse(out, 404, "Not Found", null, new byte[0]);
                } else {
                    writeResponse(out, 200, "OK", etags.get(path), data);
                }
            } else if ("PUT".equals(method)) {
                String ifNoneMatch = headers.get("if-none-match");
                String ifMatch = headers.get("if-match");
                String currentEtag = etags.get(path);
                if ("*".equals(ifNoneMatch) && files.containsKey(path)) {
                    writeResponse(out, 412, "Precondition Failed", currentEtag, new byte[0]);
                    return;
                }
                if (ifMatch != null && currentEtag != null && !ifMatch.equals(currentEtag)) {
                    writeResponse(out, 412, "Precondition Failed", currentEtag, new byte[0]);
                    return;
                }
                String nextEtag = "\"etag-" + etagSeq.incrementAndGet() + "\"";
                files.put(path, body);
                etags.put(path, nextEtag);
                writeResponse(out, 200, "OK", nextEtag, new byte[0]);
            } else if ("DELETE".equals(method)) {
                files.remove(path);
                etags.remove(path);
                writeResponse(out, 204, "No Content", null, new byte[0]);
            } else {
                writeResponse(out, 405, "Method Not Allowed", null, new byte[0]);
            }
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') break;
                if (b != '\r') buf.write(b);
            }
            if (b == -1 && buf.size() == 0) return null;
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }

        private static byte[] readExact(InputStream in, int len) throws IOException {
            byte[] data = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(data, off, len - off);
                if (n < 0) break;
                off += n;
            }
            return data;
        }

        private static void writeResponse(OutputStream out, int code, String reason, String etag, byte[] body)
                throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
            if (etag != null) {
                sb.append("ETag: ").append(etag).append("\r\n");
            }
            sb.append("Content-Length: ").append(body.length).append("\r\n");
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            if (body.length > 0) {
                out.write(body);
            }
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            socket.close();
        }
    }
}
