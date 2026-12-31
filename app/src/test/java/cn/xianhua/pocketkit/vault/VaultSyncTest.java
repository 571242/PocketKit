package cn.xianhua.pocketkit.vault;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VaultSyncTest {

    private static final MediaType OCTET_STREAM = MediaType.parse("application/octet-stream");
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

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

    @Test
    public void webDavZeroKnowledgeSyncMergesConcurrentEditsAcrossTwoDevices() throws Exception {
        AtomicReference<byte[]> serverBytes = new AtomicReference<>(null);
        AtomicReference<String> serverEtag = new AtomicReference<>(null);
        AtomicInteger etagSeq = new AtomicInteger(0);
        AtomicInteger simulatedConflictOnce = new AtomicInteger(0);
        List<byte[]> capturedUploads = Collections.synchronizedList(new ArrayList<>());

        String expectedAuth = "Basic " + Base64.getEncoder()
                .encodeToString("syncuser:syncpass".getBytes(StandardCharsets.UTF_8));

        OkHttpClient mockHttp = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    Request req = chain.request();
                    if (!expectedAuth.equals(req.header("Authorization"))) {
                        return response(req, 401, null, new byte[0], OCTET_STREAM);
                    }
                    String method = req.method();
                    if ("GET".equalsIgnoreCase(method)) {
                        byte[] current = serverBytes.get();
                        if (current == null) {
                            return response(req, 404, null, new byte[0], OCTET_STREAM);
                        }
                        return response(req, 200, serverEtag.get(), current, OCTET_STREAM);
                    } else if ("PUT".equalsIgnoreCase(method)) {
                        byte[] body = readBody(req.body());
                        if (simulatedConflictOnce.compareAndSet(1, 0)) {
                            return response(req, 412, null, new byte[0], OCTET_STREAM);
                        }
                        String ifMatch = req.header("If-Match");
                        String currentEtag = serverEtag.get();
                        if (ifMatch != null && currentEtag != null && !ifMatch.equals(currentEtag)) {
                            return response(req, 412, null, new byte[0], OCTET_STREAM);
                        }
                        capturedUploads.add(body);
                        serverBytes.set(body);
                        String nextEtag = "\"v" + etagSeq.incrementAndGet() + "\"";
                        serverEtag.set(nextEtag);
                        return response(req, 201, nextEtag, new byte[0], OCTET_STREAM);
                    }
                    return response(req, 405, null, new byte[0], OCTET_STREAM);
                })
                .build();

        WebDavVaultSyncTransport transport = new WebDavVaultSyncTransport(
                mockHttp, "https://dav.example.test/pocketkit/vault.pkv1", "syncuser", "syncpass");

        // Client-side zero-knowledge guard: plaintext bytes must never be uploaded.
        try {
            transport.upload("{\"plaintext\":\"secret\"}".getBytes(StandardCharsets.UTF_8), null);
            fail("WebDAV transport must reject non-PKV1 plaintext uploads");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
        }

        char[] masterPassword = "WebDavSyncMasterPassword!2026".toCharArray();
        VaultStore deviceA = newFastStore(tempFolder.newFolder("webdav-a"));
        VaultStore deviceB = newFastStore(tempFolder.newFolder("webdav-b"));

        VaultEntry initialTotp = VaultEntry.newTotp("GitHub", "alice@example.com",
                TotpConfig.ofDefault("JBSWY3DPEHPK3PXP"))
                .id("entry-gh")
                .createdAtEpochMs(1000L)
                .updatedAtEpochMs(1000L)
                .build();
        deviceA.create(VaultDocument.of(Arrays.asList(initialTotp)), masterPassword);

        // Device A pushes initial encrypted vault.
        VaultSyncEngine.SyncResult syncA1 = VaultSyncEngine.sync(deviceA, transport, masterPassword);
        assertTrue(syncA1.isUploaded());

        // Device B pulls initial encrypted vault.
        VaultSyncEngine.SyncResult syncB1 = VaultSyncEngine.sync(deviceB, transport, masterPassword);
        assertEquals(1, syncB1.getDocument().listAuthenticatorItems().size());

        // Concurrent offline edits:
        // Device A adds a password with attached TOTP.
        VaultEntry loginWithTotp = VaultEntry.newCredential("Cloudflare")
                .id("entry-cf")
                .username("ops@example.com")
                .password("CfSecretPass#88")
                .totp(TotpConfig.ofDefault("GEZDGNBVGY3TQOJQ"))
                .createdAtEpochMs(2000L)
                .updatedAtEpochMs(2000L)
                .build();
        deviceA.save(deviceA.unlock(masterPassword).withUpsertedEntry(loginWithTotp), masterPassword);

        // Device B adds a standalone TOTP and deletes entry-gh.
        VaultEntry gitlabTotp = VaultEntry.newTotp("GitLab", "dev@example.com",
                TotpConfig.ofDefault("MFRGGZDFMZTWQ2LK"))
                .id("entry-gl")
                .createdAtEpochMs(2100L)
                .updatedAtEpochMs(2100L)
                .build();
        VaultDocument docBEdited = deviceB.unlock(masterPassword)
                .withUpsertedEntry(gitlabTotp)
                .withDeletedEntry("entry-gh", 3000L);
        deviceB.save(docBEdited, masterPassword);

        // Device A syncs first; Device B syncs with a simulated 412 conflict retry; Device A syncs again.
        VaultSyncEngine.sync(deviceA, transport, masterPassword);
        simulatedConflictOnce.set(1);
        VaultSyncEngine.sync(deviceB, transport, masterPassword);
        VaultSyncEngine.sync(deviceA, transport, masterPassword);

        VaultDocument finalA = deviceA.unlock(masterPassword);
        VaultDocument finalB = deviceB.unlock(masterPassword);
        assertEquals(finalA.getEntries(), finalB.getEntries());
        assertEquals(2, finalA.listAuthenticatorItems().size());
        assertEquals(2, finalB.listAuthenticatorItems().size());

        // Verify every uploaded payload on the wire is a valid PKV1 envelope with zero plaintext secrets.
        assertFalse(capturedUploads.isEmpty());
        for (byte[] uploaded : capturedUploads) {
            Pkv1Header header = Pkv1Envelope.inspectHeader(uploaded);
            assertNotNull(header);
            String wireText = new String(uploaded, StandardCharsets.ISO_8859_1);
            assertFalse(wireText.contains("JBSWY3DPEHPK3PXP"));
            assertFalse(wireText.contains("GEZDGNBVGY3TQOJQ"));
            assertFalse(wireText.contains("MFRGGZDFMZTWQ2LK"));
            assertFalse(wireText.contains("CfSecretPass#88"));
        }
    }

    @Test
    public void gitHubContentsApiZeroKnowledgeSyncMergesConcurrentEdits() throws Exception {
        AtomicReference<byte[]> blobBytes = new AtomicReference<>(null);
        AtomicReference<String> blobSha = new AtomicReference<>(null);
        AtomicInteger simulatedConflictOnce = new AtomicInteger(0);
        List<String> capturedCommitBodies = Collections.synchronizedList(new ArrayList<>());

        OkHttpClient mockHttp = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    Request req = chain.request();
                    if (!"Bearer ghp_test_token_123".equals(req.header("Authorization"))) {
                        return response(req, 401, null, new byte[0], JSON);
                    }
                    String path = req.url().encodedPath();
                    if (!"/repos/alice/private-vault/contents/vault/pocketkit.pkv1".equals(path)) {
                        return response(req, 404, null, new byte[0], JSON);
                    }
                    String method = req.method();
                    try {
                        if ("GET".equalsIgnoreCase(method)) {
                            byte[] current = blobBytes.get();
                            if (current == null) {
                                return response(req, 404, null, new byte[0], JSON);
                            }
                            JSONObject resp = new JSONObject();
                            resp.put("sha", blobSha.get());
                            resp.put("encoding", "base64");
                            // Mimic GitHub's 60-char line-wrapped base64 content.
                            resp.put("content", Base64.getMimeEncoder(60, new byte[]{'\n'}).encodeToString(current));
                            return response(req, 200, null, resp.toString().getBytes(StandardCharsets.UTF_8), JSON);
                        } else if ("PUT".equalsIgnoreCase(method)) {
                            String reqStr = new String(readBody(req.body()), StandardCharsets.UTF_8);
                            if (simulatedConflictOnce.compareAndSet(1, 0)) {
                                return response(req, 409, null, new byte[0], JSON);
                            }
                            JSONObject reqObj = new JSONObject(reqStr);
                            String expectedSha = reqObj.optString("sha", "");
                            String currentSha = blobSha.get();
                            if (currentSha != null && !currentSha.equals(expectedSha)) {
                                return response(req, 409, null, new byte[0], JSON);
                            }
                            byte[] decoded = Base64.getDecoder().decode(reqObj.getString("content"));
                            capturedCommitBodies.add(reqStr);
                            blobBytes.set(decoded);
                            String nextSha = sha1Hex(decoded);
                            blobSha.set(nextSha);

                            JSONObject contentObj = new JSONObject();
                            contentObj.put("sha", nextSha);
                            JSONObject respObj = new JSONObject();
                            respObj.put("content", contentObj);
                            return response(req, 200, null, respObj.toString().getBytes(StandardCharsets.UTF_8), JSON);
                        }
                    } catch (Exception ex) {
                        throw new IOException("Mock GitHub error", ex);
                    }
                    return response(req, 405, null, new byte[0], JSON);
                })
                .build();

        GitHubVaultSyncTransport transport = new GitHubVaultSyncTransport(
                mockHttp,
                "https://api.github.test",
                "alice",
                "private-vault",
                "vault/pocketkit.pkv1",
                "main",
                "ghp_test_token_123",
                "Sync encrypted vault");

        // Client-side zero-knowledge guard: plaintext bytes must never be committed.
        try {
            transport.upload("NOT_A_PKV1_VAULT_PLAINTEXT".getBytes(StandardCharsets.UTF_8), null);
            fail("GitHub transport must reject non-PKV1 plaintext uploads");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
        }

        char[] masterPassword = "GitHubSyncMasterPassword!2026".toCharArray();
        VaultStore deviceA = newFastStore(tempFolder.newFolder("gh-a"));
        VaultStore deviceB = newFastStore(tempFolder.newFolder("gh-b"));

        VaultEntry totpA = VaultEntry.newTotp("Stripe", "billing@example.com",
                TotpConfig.ofDefault("JBSWY3DPEHPK3PXP"))
                .id("totp-stripe")
                .createdAtEpochMs(1000L)
                .updatedAtEpochMs(1000L)
                .build();
        deviceA.create(VaultDocument.of(Arrays.asList(totpA)), masterPassword);
        VaultSyncEngine.sync(deviceA, transport, masterPassword);

        // Device B creates its own offline edit without having pulled first.
        VaultEntry totpB = VaultEntry.newTotp("Linear", "eng@example.com",
                TotpConfig.ofDefault("GEZDGNBVGY3TQOJQ"))
                .id("totp-linear")
                .createdAtEpochMs(2000L)
                .updatedAtEpochMs(2000L)
                .build();
        deviceB.create(VaultDocument.of(Arrays.asList(totpB)), masterPassword);

        simulatedConflictOnce.set(1);
        VaultSyncEngine.sync(deviceB, transport, masterPassword);
        VaultSyncEngine.sync(deviceA, transport, masterPassword);

        VaultDocument finalA = deviceA.unlock(masterPassword);
        VaultDocument finalB = deviceB.unlock(masterPassword);
        assertEquals(finalA.getEntries(), finalB.getEntries());
        assertEquals(2, finalA.listAuthenticatorItems().size());

        // Verify every GitHub commit body contains only Base64-encoded PKV1 ciphertext.
        assertFalse(capturedCommitBodies.isEmpty());
        for (String commitJson : capturedCommitBodies) {
            assertFalse(commitJson.contains("JBSWY3DPEHPK3PXP"));
            assertFalse(commitJson.contains("GEZDGNBVGY3TQOJQ"));
            assertFalse(commitJson.contains("billing@example.com"));
            byte[] decoded = Base64.getDecoder().decode(new JSONObject(commitJson).getString("content"));
            assertNotNull(Pkv1Envelope.inspectHeader(decoded));
        }
    }

    @Test
    public void gitHubContentsApiEncodesPathSegmentsWithSpacesAndNonAscii() throws Exception {
        AtomicReference<String> capturedPath = new AtomicReference<>(null);
        AtomicReference<String> capturedQuery = new AtomicReference<>(null);

        OkHttpClient mockHttp = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    Request req = chain.request();
                    capturedPath.set(req.url().encodedPath());
                    capturedQuery.set(req.url().encodedQuery());
                    return response(req, 404, null, new byte[0], JSON);
                })
                .build();

        GitHubVaultSyncTransport transport = new GitHubVaultSyncTransport(
                mockHttp,
                "https://api.github.test",
                "alice",
                "private-vault",
                "my vault/\u5907\u4efd vault.pkv1",
                "release/v1 \u5907\u4efd",
                "ghp_test_token_123",
                "Sync encrypted vault");

        VaultSyncTransport.RemoteSnapshot snapshot = transport.download();
        assertFalse(snapshot.exists());
        assertEquals(
                "/repos/alice/private-vault/contents/my%20vault/%E5%A4%87%E4%BB%BD%20vault.pkv1",
                capturedPath.get());
        assertEquals(
                "ref=release%2Fv1%20%E5%A4%87%E4%BB%BD",
                capturedQuery.get());
    }

    @Test
    public void webDavVaultSyncTransportRejectsCleartextHttpByDefaultAndAllowsExplicitOptIn() throws Exception {
        OkHttpClient mockHttp = new OkHttpClient.Builder()
                .addInterceptor(chain -> response(chain.request(), 201, null, new byte[0], OCTET_STREAM))
                .build();

        // Default constructors reject http:// (including mixed case) and non-HTTP(S) schemes.
        try {
            new WebDavVaultSyncTransport("http://lan.example.test/vault.pkv1", "user", "pass");
            fail("Default WebDavVaultSyncTransport must reject http:// URLs");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("HTTPS"));
        }

        try {
            new WebDavVaultSyncTransport(mockHttp, "HTTP://lan.example.test/vault.pkv1", "user", "pass");
            fail("Default WebDavVaultSyncTransport(OkHttpClient, ...) must reject HTTP:// URLs");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("HTTPS"));
        }

        try {
            new WebDavVaultSyncTransport(mockHttp, "ftp://lan.example.test/vault.pkv1", "user", "pass", true);
            fail("Non-HTTP(S) schemes must be rejected even with cleartext opt-in");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("https://"));
        }

        // HTTPS works by default, and ensureCollection rejects http:// when cleartext is not enabled.
        WebDavVaultSyncTransport httpsTransport = new WebDavVaultSyncTransport(
                mockHttp, "https://dav.example.test/pocketkit/vault.pkv1", "user", "pass");
        assertFalse(httpsTransport.isCleartextHttpAllowed());
        httpsTransport.ensureCollection("https://dav.example.test/pocketkit/");
        try {
            httpsTransport.ensureCollection("http://dav.example.test/pocketkit/");
            fail("ensureCollection must reject http:// when cleartext opt-in is false");
        } catch (VaultException expected) {
            assertEquals(VaultException.ErrorCode.INVALID_FORMAT, expected.getErrorCode());
        }

        // Explicit opt-in allows http:// for both fileUrl and ensureCollection.
        WebDavVaultSyncTransport cleartextTransport = new WebDavVaultSyncTransport(
                mockHttp, "http://192.168.1.10/pocketkit/vault.pkv1", "user", "pass", true);
        assertTrue(cleartextTransport.isCleartextHttpAllowed());
        cleartextTransport.ensureCollection("http://192.168.1.10/pocketkit/");

        WebDavVaultSyncTransport defaultClientCleartext = new WebDavVaultSyncTransport(
                "http://192.168.1.10/pocketkit/vault.pkv1", "user", "pass", true);
        assertTrue(defaultClientCleartext.isCleartextHttpAllowed());
    }

    @Test
    public void gitHubVaultSyncEncodesUtf8AndSpacesAsPercent20() throws Exception {
        assertEquals("my%20vault%20file.pkv1", GitHubVaultSyncTransport.encodeSegment("my vault file.pkv1"));
        assertEquals("a%2Bb", GitHubVaultSyncTransport.encodeSegment("a+b"));
        assertEquals("%E4%BF%9D%E9%99%A9%E5%BA%93%20v1", GitHubVaultSyncTransport.encodeSegment("保险库 v1"));

        AtomicReference<String> requestedPath = new AtomicReference<>(null);
        OkHttpClient mockHttp = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    Request req = chain.request();
                    requestedPath.set(req.url().encodedPath());
                    return response(req, 404, null, new byte[0], JSON);
                })
                .build();

        GitHubVaultSyncTransport transport = new GitHubVaultSyncTransport(
                mockHttp,
                "https://api.github.test",
                "alice",
                "my vault",
                "保险库 folder/my+vault 1.pkv1",
                "main",
                "ghp_test_token_123",
                "Sync encrypted vault");
        transport.download();
        assertEquals(
                "/repos/alice/my%20vault/contents/%E4%BF%9D%E9%99%A9%E5%BA%93%20folder/my%2Bvault%201.pkv1",
                requestedPath.get());
    }

    private static byte[] readBody(RequestBody body) throws IOException {
        if (body == null) {
            return new byte[0];
        }
        Buffer buffer = new Buffer();
        body.writeTo(buffer);
        return buffer.readByteArray();
    }

    private static Response response(
            Request req,
            int code,
            String etag,
            byte[] bodyBytes,
            MediaType mediaType) {
        Response.Builder builder = new Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("HTTP " + code)
                .body(ResponseBody.create(bodyBytes, mediaType));
        if (etag != null) {
            builder.header("ETag", etag);
        }
        return builder.build();
    }

    private static String sha1Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
