package cn.xianhua.pocketkit.vault;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
import okio.Buffer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VaultGitHubSyncClientTest {

    private static final String TEST_PAT = "github_pat_11TESTSECRET000111222333444555";
    private static final VaultGitHubConfig TEST_CONFIG =
            new VaultGitHubConfig("alice/private-vault", "main", "vault.pkv1");

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class RecordedRequest {
        final String method;
        final String url;
        final String authorization;
        final String accept;
        final String body;

        RecordedRequest(Request req) throws IOException {
            this.method = req.method();
            this.url = req.url().toString();
            this.authorization = req.header("Authorization");
            this.accept = req.header("Accept");
            if (req.body() != null) {
                Buffer buf = new Buffer();
                req.body().writeTo(buf);
                this.body = buf.readUtf8();
            } else {
                this.body = "";
            }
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

    private static Response rawResponse(Request req, int code, byte[] bytes, String etag) {
        Response.Builder builder = new Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("HTTP " + code)
                .body(ResponseBody.create(bytes, MediaType.parse("application/octet-stream")));
        if (etag != null) {
            builder.header("ETag", etag);
        }
        return builder.build();
    }

    private static byte[] createEncryptedVault(char[] password, String entryTitle, String entrySecret) throws Exception {
        VaultEntry entry = VaultEntry.newCredential(entryTitle)
                .username("alice")
                .password(entrySecret)
                .build();
        VaultDocument doc = VaultDocument.of(Arrays.asList(entry));
        byte[] json = doc.toJsonBytes();
        byte[] salt = Pkv1Envelope.generateSalt();
        return Pkv1Envelope.encrypt(
                json,
                password,
                salt,
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    private VaultStore newFastVaultStore(File dir) {
        return new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    private static VaultGitHubCredentialStore newInMemoryCredentialStore() throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        SecretKey key = gen.generateKey();
        SecureRandom random = new SecureRandom();
        Map<String, String> map = new HashMap<>();

        VaultGitHubCredentialStore.KeyValueBackend kv = new VaultGitHubCredentialStore.KeyValueBackend() {
            @Override
            public String getString(String k, String def) {
                return map.getOrDefault(k, def);
            }

            @Override
            public boolean putBatch(String repository, String branch, String vaultPath, String sealedPat) {
                map.put(VaultGitHubCredentialStore.KEY_REPOSITORY, repository);
                map.put(VaultGitHubCredentialStore.KEY_BRANCH, branch);
                map.put(VaultGitHubCredentialStore.KEY_VAULT_PATH, vaultPath);
                map.put(VaultGitHubCredentialStore.KEY_SEALED_PAT, sealedPat);
                return true;
            }

            @Override
            public boolean putString(String k, String v) {
                map.put(k, v);
                return true;
            }

            @Override
            public boolean clearAll() {
                map.clear();
                return true;
            }
        };

        VaultGitHubCredentialStore.SecretSealer sealer = new VaultGitHubCredentialStore.SecretSealer() {
            @Override
            public String seal(String plaintext) throws Exception {
                byte[] iv = new byte[12];
                random.nextBytes(iv);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
                return VaultGitHubCredentialStore.encodeSealed(iv, cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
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

    @Test
    public void publicRepositoryIsBlockedAtPreFlightBeforeAnyPutExecutes() throws Exception {
        List<RecordedRequest> recorded = new ArrayList<>();
        Interceptor mockTransport = chain -> {
            Request req = chain.request();
            recorded.add(new RecordedRequest(req));
            if ("GET".equals(req.method()) && req.url().encodedPath().equals("/repos/alice/private-vault")) {
                return jsonResponse(req, 200, "{\"full_name\":\"alice/private-vault\",\"private\":false,\"default_branch\":\"main\"}");
            }
            fail("Unexpected request after public repo check: " + req.method() + " " + req.url());
            return null;
        };

        VaultGitHubSyncClient client = new VaultGitHubSyncClient(mockTransport);
        byte[] ciphertext = createEncryptedVault("MasterPass#1".toCharArray(), "Bank", "SuperSecret123");

        try {
            client.pushVault(TEST_CONFIG, TEST_PAT, ciphertext, "", "initial sync");
            fail("Expected VaultSyncException for public repository");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED, ex.getErrorCode());
            assertFalse(ex.getMessage().contains(TEST_PAT));
        }

        assertEquals("Only the pre-flight GET should execute", 1, recorded.size());
        assertEquals("GET", recorded.get(0).method);
        assertEquals("https://api.github.com/repos/alice/private-vault", recorded.get(0).url);
        assertEquals("Bearer " + TEST_PAT, recorded.get(0).authorization);
    }

    @Test
    public void plaintextPayloadIsRejectedLocallyBeforeAnyNetworkCall() {
        List<RecordedRequest> recorded = new ArrayList<>();
        VaultGitHubSyncClient client = new VaultGitHubSyncClient(chain -> {
            recorded.add(new RecordedRequest(chain.request()));
            fail("No HTTP call must occur for non-PKV1 plaintext payload");
            return null;
        });

        byte[] plaintextJson = "{\"entries\":[{\"password\":\"plaintext-secret\"}]}".getBytes(StandardCharsets.UTF_8);
        try {
            client.pushVault(TEST_CONFIG, TEST_PAT, plaintextJson, "", "should fail");
            fail("Expected VaultSyncException for plaintext payload");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.INVALID_CIPHERTEXT, ex.getErrorCode());
        }
        assertTrue("Zero HTTP calls should have been made", recorded.isEmpty());
    }

    @Test
    public void base64CiphertextUploadAndTrackedShaUpdateSucceed() throws Exception {
        List<RecordedRequest> recorded = new ArrayList<>();
        String initialBlobSha = "1111111111111111111111111111111111111111";
        String updatedBlobSha = "2222222222222222222222222222222222222222";
        String newCommitSha = "3333333333333333333333333333333333333333";

        Interceptor mockTransport = chain -> {
            Request req = chain.request();
            recorded.add(new RecordedRequest(req));
            if ("GET".equals(req.method()) && req.url().encodedPath().equals("/repos/alice/private-vault")) {
                return jsonResponse(req, 200, "{\"private\":true,\"default_branch\":\"main\"}");
            }
            if ("PUT".equals(req.method()) && req.url().encodedPath().equals("/repos/alice/private-vault/contents/vault.pkv1")) {
                return jsonResponse(req, 200,
                        "{\"content\":{\"sha\":\"" + updatedBlobSha + "\"},\"commit\":{\"sha\":\"" + newCommitSha + "\"}}");
            }
            return jsonResponse(req, 404, "{\"message\":\"Not Found\"}");
        };

        VaultGitHubSyncClient client = new VaultGitHubSyncClient(mockTransport);
        byte[] ciphertext = createEncryptedVault("MasterPass#2".toCharArray(), "Email", "TopSecretMailPass");

        VaultGitHubSyncClient.SyncPushResult result =
                client.pushVault(TEST_CONFIG, TEST_PAT, ciphertext, initialBlobSha, "update vault");

        assertTrue(result.isSuccess());
        assertFalse(result.isConflict());
        assertEquals(VaultGitHubSyncClient.SyncPushResult.Status.UPDATED, result.status);
        assertEquals(updatedBlobSha, result.blobSha);
        assertEquals(newCommitSha, result.commitSha);
        assertEquals(2, recorded.size());

        RecordedRequest putReq = recorded.get(1);
        assertEquals("PUT", putReq.method);
        assertEquals("https://api.github.com/repos/alice/private-vault/contents/vault.pkv1", putReq.url);
        JSONObject putBody = new JSONObject(putReq.body);
        assertEquals("main", putBody.getString("branch"));
        assertEquals(initialBlobSha, putBody.getString("sha"));
        assertEquals("update vault", putBody.getString("message"));
        byte[] decodedUpload = Base64.getDecoder().decode(putBody.getString("content"));
        assertArrayEquals(ciphertext, decodedUpload);
        assertFalse("Plaintext secret must never appear in request body", putReq.body.contains("TopSecretMailPass"));
    }

    @Test
    public void staleBlobShaReturnsStructuredConflictOnHttp409And422WithoutModifyingLocalVault() throws Exception {
        for (int conflictCode : new int[]{409, 422}) {
            File dir = tempFolder.newFolder("conflict-" + conflictCode);
            VaultStore store = newFastVaultStore(dir);
            char[] password = ("MasterConflict#" + conflictCode).toCharArray();
            VaultEntry entry = VaultEntry.newCredential("LocalEntry").password("LocalSecret").build();
            store.create(VaultDocument.of(Arrays.asList(entry)), password);
            byte[] localBefore = store.readEncryptedEnvelopeBytes();

            VaultGitHubCredentialStore credStore = newInMemoryCredentialStore();
            String staleSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            credStore.setTrackedBlobSha(TEST_CONFIG, staleSha);

            Interceptor mockTransport = chain -> {
                Request req = chain.request();
                if ("GET".equals(req.method())) {
                    return jsonResponse(req, 200, "{\"private\":true,\"default_branch\":\"main\"}");
                }
                if ("PUT".equals(req.method())) {
                    return jsonResponse(req, conflictCode, "{\"message\":\"vault.pkv1 does not match " + staleSha + "\"}");
                }
                return jsonResponse(req, 500, "{}");
            };

            VaultGitHubSyncCoordinator coordinator = new VaultGitHubSyncCoordinator(
                    store,
                    new VaultGitHubSyncClient(mockTransport),
                    credStore);

            VaultGitHubSyncClient.SyncPushResult result =
                    coordinator.pushLocalVault(TEST_CONFIG, TEST_PAT, "stale update");

            assertTrue("Expected conflict on HTTP " + conflictCode, result.isConflict());
            assertFalse(result.isSuccess());
            assertEquals(conflictCode, result.httpStatus);
            assertEquals("Tracked SHA must remain unchanged on conflict", staleSha, credStore.getTrackedBlobSha(TEST_CONFIG));
            assertArrayEquals("Local vault bytes must remain untouched on conflict", localBefore, store.readEncryptedEnvelopeBytes());
        }
    }

    @Test
    public void listsCommitHistoryAndRestoresExactHistoricalSnapshotAfterDecryption() throws Exception {
        char[] password = "MasterRollbackPassword#99".toCharArray();
        byte[] v1Ciphertext = createEncryptedVault(password, "V1-Deleted-Entry", "V1SecretValue");
        byte[] v2Ciphertext = createEncryptedVault(password, "V2-Current-Entry", "V2SecretValue");

        String commitV1 = "1111111111111111111111111111111111111111";
        String commitV2 = "2222222222222222222222222222222222222222";
        // Simulate GitHub's line-wrapped Base64 content
        String v1B64Wrapped = Base64.getMimeEncoder(60, new byte[]{'\n'}).encodeToString(v1Ciphertext);

        String commitsJson = new JSONArray()
                .put(new JSONObject()
                        .put("sha", commitV2)
                        .put("commit", new JSONObject()
                                .put("message", "PocketKit encrypted vault sync v2\nsecond line")
                                .put("author", new JSONObject().put("name", "Alice").put("date", "2026-12-31T10:00:00Z"))
                                .put("committer", new JSONObject().put("name", "Alice").put("date", "2026-12-31T10:00:00Z"))))
                .put(new JSONObject()
                        .put("sha", commitV1)
                        .put("commit", new JSONObject()
                                .put("message", "PocketKit encrypted vault sync v1")
                                .put("author", new JSONObject().put("name", "Alice").put("date", "2026-12-30T09:30:00Z"))
                                .put("committer", new JSONObject().put("name", "Alice").put("date", "2026-12-30T09:30:00Z"))))
                .toString();
        String v1ContentsJson = new JSONObject()
                .put("sha", "blobv1sha")
                .put("size", v1Ciphertext.length)
                .put("encoding", "base64")
                .put("content", v1B64Wrapped)
                .toString();

        Interceptor mockTransport = chain -> {
            Request req = chain.request();
            String path = req.url().encodedPath();
            if ("GET".equals(req.method()) && path.equals("/repos/alice/private-vault/commits")) {
                assertEquals("vault.pkv1", req.url().queryParameter("path"));
                assertEquals("main", req.url().queryParameter("sha"));
                return jsonResponse(req, 200, commitsJson);
            }
            if ("GET".equals(req.method()) && path.equals("/repos/alice/private-vault/contents/vault.pkv1")) {
                assertEquals(commitV1, req.url().queryParameter("ref"));
                return jsonResponse(req, 200, v1ContentsJson);
            }
            return jsonResponse(req, 404, "{}");
        };

        File dir = tempFolder.newFolder("rollback");
        VaultStore store = newFastVaultStore(dir);
        store.importBackupBytes(v2Ciphertext, password);
        assertEquals("V2-Current-Entry", store.unlock(password).getEntries().get(0).getTitle());

        VaultGitHubSyncCoordinator coordinator = new VaultGitHubSyncCoordinator(
                store,
                new VaultGitHubSyncClient(mockTransport),
                newInMemoryCredentialStore());

        List<VaultGitHubSyncClient.VaultCommitSummary> history = coordinator.listHistory(TEST_CONFIG, TEST_PAT, 10);
        assertEquals(2, history.size());
        assertEquals(commitV2, history.get(0).commitSha);
        assertEquals("2026-12-31T10:00:00Z", history.get(0).timestampIso);
        assertEquals("PocketKit encrypted vault sync v2", history.get(0).message);
        assertEquals(commitV1, history.get(1).commitSha);
        assertEquals("2026-12-30T09:30:00Z", history.get(1).timestampIso);
        assertEquals(Instant.parse("2026-12-30T09:30:00Z").toEpochMilli(), history.get(1).epochMillis);

        // Preview does not mutate local vault
        VaultDocument preview = coordinator.previewRollback(TEST_CONFIG, TEST_PAT, commitV1, password);
        assertEquals("V1-Deleted-Entry", preview.getEntries().get(0).getTitle());
        assertEquals("V2-Current-Entry", store.unlock(password).getEntries().get(0).getTitle());

        // Wrong password during restore leaves local vault untouched
        try {
            coordinator.restoreFromCommit(TEST_CONFIG, TEST_PAT, commitV1, "WrongPassword".toCharArray());
            fail("Expected VaultException for wrong master password");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }
        assertEquals("V2-Current-Entry", store.unlock(password).getEntries().get(0).getTitle());

        // Valid restore replaces local vault atomically with exact historical snapshot
        VaultDocument restored = coordinator.restoreFromCommit(TEST_CONFIG, TEST_PAT, commitV1, password);
        assertEquals("V1-Deleted-Entry", restored.getEntries().get(0).getTitle());
        assertEquals("V1SecretValue", store.unlock(password).getEntries().get(0).getPassword());
    }

    @Test
    public void versionedBackupUploadsUnderBackupsDirectoryDistinctFromLiveSync() throws Exception {
        List<RecordedRequest> recorded = new ArrayList<>();
        Interceptor mockTransport = chain -> {
            Request req = chain.request();
            recorded.add(new RecordedRequest(req));
            if ("GET".equals(req.method())) {
                return jsonResponse(req, 200, "{\"private\":true,\"default_branch\":\"main\"}");
            }
            if ("PUT".equals(req.method())) {
                return jsonResponse(req, 201,
                        "{\"content\":{\"sha\":\"backupsha123\"},\"commit\":{\"sha\":\"backupcommit456\"}}");
            }
            return jsonResponse(req, 404, "{}");
        };

        VaultGitHubSyncClient client = new VaultGitHubSyncClient(mockTransport);
        byte[] ciphertext = createEncryptedVault("MasterBackup#1".toCharArray(), "Backup", "Secret");
        Instant ts = Instant.parse("2026-12-31T11:07:58Z");

        VaultGitHubSyncClient.SyncPushResult result =
                client.uploadBackupSnapshot(TEST_CONFIG, TEST_PAT, ciphertext, ts);

        assertTrue(result.isSuccess());
        assertEquals(VaultGitHubSyncClient.SyncPushResult.Status.CREATED, result.status);
        assertEquals("backups/vault-20261231T110758Z.pkv", result.path);
        assertEquals(2, recorded.size());
        assertEquals(
                "https://api.github.com/repos/alice/private-vault/contents/backups/vault-20261231T110758Z.pkv",
                recorded.get(1).url);
        JSONObject putBody = new JSONObject(recorded.get(1).body);
        assertFalse("New versioned backup must not include live sync sha", putBody.has("sha"));
    }

    @Test
    public void fallsBackToRawMediaTypeForFilesOverOneMiBAndEmitsUploadSizeWarning() throws Exception {
        byte[] ciphertext = createEncryptedVault("MasterLarge#1".toCharArray(), "Large", "Payload");
        List<RecordedRequest> recorded = new ArrayList<>();

        Interceptor mockTransport = chain -> {
            Request req = chain.request();
            recorded.add(new RecordedRequest(req));
            if ("GET".equals(req.method()) && req.url().encodedPath().equals("/repos/alice/private-vault")) {
                return jsonResponse(req, 200, "{\"private\":true,\"default_branch\":\"main\"}");
            }
            if ("GET".equals(req.method()) && req.url().encodedPath().equals("/repos/alice/private-vault/contents/vault.pkv1")) {
                if (VaultGitHubSyncClient.MEDIA_TYPE_RAW.equals(req.header("Accept"))) {
                    return rawResponse(req, 200, ciphertext, "\"rawblobsha999\"");
                }
                // Simulate >1 MiB GitHub Contents API JSON response with encoding="none"
                return jsonResponse(req, 200,
                        "{\"sha\":\"rawblobsha999\",\"size\":2097152,\"encoding\":\"none\",\"content\":\"\"}");
            }
            if ("PUT".equals(req.method())) {
                return jsonResponse(req, 201,
                        "{\"content\":{\"sha\":\"newsha\"},\"commit\":{\"sha\":\"newcommit\"}}");
            }
            return jsonResponse(req, 404, "{}");
        };

        // Low warning threshold in test to verify warning without allocating 10 MiB
        VaultGitHubSyncClient client = new VaultGitHubSyncClient(mockTransport, 64);

        VaultGitHubSyncClient.RemoteVaultFile pulled = client.pullVault(TEST_CONFIG, TEST_PAT);
        assertTrue(pulled.fetchedViaRawMediaType);
        assertEquals("rawblobsha999", pulled.blobSha);
        assertArrayEquals(ciphertext, pulled.getCiphertext());
        assertEquals(2, recorded.size());
        assertEquals(VaultGitHubSyncClient.MEDIA_TYPE_JSON, recorded.get(0).accept);
        assertEquals(VaultGitHubSyncClient.MEDIA_TYPE_RAW, recorded.get(1).accept);

        VaultGitHubSyncClient.SyncPushResult pushed =
                client.pushVault(TEST_CONFIG, TEST_PAT, ciphertext, "", "large push");
        assertTrue(pushed.isSuccess());
        assertTrue("Expected size warning when ciphertext exceeds threshold", pushed.hasSizeWarning());
    }

    @Test
    public void fallsBackToRawMediaTypeOnHttp403TooLargeAndExtractsEtagSha() throws Exception {
        byte[] ciphertext = createEncryptedVault("Master403Large#1".toCharArray(), "Large403", "Payload403");
        List<RecordedRequest> recorded = new ArrayList<>();

        Interceptor mockTransport = chain -> {
            Request req = chain.request();
            recorded.add(new RecordedRequest(req));
            if (VaultGitHubSyncClient.MEDIA_TYPE_RAW.equals(req.header("Accept"))) {
                return rawResponse(req, 200, ciphertext, "W/\"etagsha403fallback\"");
            }
            return jsonResponse(req, 403,
                    "{\"message\":\"This API returns blobs up to 1 MB in size.\",\"errors\":[{\"code\":\"too_large\"}]}");
        };

        VaultGitHubSyncClient client = new VaultGitHubSyncClient(mockTransport);
        VaultGitHubSyncClient.RemoteVaultFile pulled = client.pullVault(TEST_CONFIG, TEST_PAT);
        assertTrue(pulled.fetchedViaRawMediaType);
        assertEquals("etagsha403fallback", pulled.blobSha);
        assertArrayEquals(ciphertext, pulled.getCiphertext());
        assertEquals(2, recorded.size());
        assertEquals(VaultGitHubSyncClient.MEDIA_TYPE_JSON, recorded.get(0).accept);
        assertEquals(VaultGitHubSyncClient.MEDIA_TYPE_RAW, recorded.get(1).accept);
    }

    @Test
    public void blocksRedirectsAndNeverLeaksPatInExceptionMessages() {
        // 1. 302 Redirect must NOT be followed
        VaultGitHubSyncClient redirectClient = new VaultGitHubSyncClient(chain -> new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(302)
                .message("Found")
                .header("Location", "https://evil.example.com/steal-auth")
                .body(ResponseBody.create("", MediaType.parse("text/plain")))
                .build());

        try {
            redirectClient.verifyPrivateRepository(TEST_CONFIG, TEST_PAT);
            fail("Expected REDIRECT_BLOCKED");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.REDIRECT_BLOCKED, ex.getErrorCode());
            assertFalse(ex.getMessage().contains(TEST_PAT));
        }

        // 2. Network exception echoing PAT or Bearer token must be redacted
        VaultGitHubSyncClient leakyErrorClient = new VaultGitHubSyncClient(chain -> {
            throw new IOException("Upstream failure with Authorization: Bearer " + TEST_PAT + " and ghp_Leak9999");
        });

        try {
            leakyErrorClient.verifyPrivateRepository(TEST_CONFIG, TEST_PAT);
            fail("Expected NETWORK_ERROR");
        } catch (VaultSyncException ex) {
            assertEquals(VaultSyncException.ErrorCode.NETWORK_ERROR, ex.getErrorCode());
            assertNotNull(ex.getMessage());
            assertFalse("PAT must never appear in exception message", ex.getMessage().contains(TEST_PAT));
            assertFalse("GitHub token pattern must be redacted", ex.getMessage().contains("ghp_Leak9999"));
        }
    }
}
