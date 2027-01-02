package cn.xianhua.pocketkit.aichat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cn.xianhua.pocketkit.LocalToolsActivity;
import cn.xianhua.pocketkit.TestPaths;
import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.local.AiApiChatTool;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Pure-JVM unit & local loopback HTTP integration tests for the D05 AI chat and API tester tool.
 */
public final class AiApiChatTest {

    private static final class MemoryKvStore implements ApiProfileStore.KeyValueStore {
        final Map<String, String> map = new HashMap<>();

        @Override
        public String getString(String key, String defaultValue) {
            return map.containsKey(key) ? map.get(key) : defaultValue;
        }

        @Override
        public boolean putStringCommit(String key, String value) {
            map.put(key, value);
            return true;
        }

        @Override
        public boolean removeCommit(String key) {
            map.remove(key);
            return true;
        }
    }

    @Test
    public void testLocalToolsActivityRegistersD05WithoutAndroidRuntimeClinit() {
        assertTrue("LocalToolsActivity must support D05", LocalToolsActivity.supports("D05"));
        String limit = LocalToolsActivity.limitation("D05");
        assertNotNull(limit);
        assertFalse(limit.trim().isEmpty());
        AiApiChatTool tool = new AiApiChatTool();
        assertEquals(1, tool.ids().length);
        assertEquals("D05", tool.ids()[0]);
    }

    @Test
    public void testApiProfileNormalizationAndValidation() {
        ApiProfile p1 = new ApiProfile(
                "p1", "OpenAI", "https://api.example.com/v1/chat/completions/", "sk-secret1234567890",
                "gpt-4o-mini", Arrays.asList("gpt-4o", "gpt-4o-mini"));
        assertEquals("https://api.example.com/v1", p1.baseUrl);
        assertEquals("https://api.example.com/v1/models", p1.modelsEndpoint());
        assertEquals("https://api.example.com/v1/chat/completions", p1.chatCompletionsEndpoint());
        assertEquals("", p1.validationError());
        assertFalse("toString must never leak raw API key", p1.toString().contains("sk-secret1234567890"));
        assertFalse("maskedApiKey must never leak raw API key", p1.maskedApiKey().contains("sk-secret1234567890"));

        ApiProfile badScheme = new ApiProfile("p2", "Bad", "ftp://example.com/v1", "", "m", null);
        assertFalse(badScheme.validationError().isEmpty());

        ApiProfile emptyName = new ApiProfile("p3", "  ", "https://example.com/v1", "", "m", null);
        assertFalse(emptyName.validationError().isEmpty());
    }

    @Test
    public void testApiProfileDelegatesBareHostAndRejectsEmbeddedCredentials() {
        assertEquals("https://api.openai.com/v1", ApiProfile.normalizeBaseUrl("https://api.openai.com"));
        assertEquals("https://api.openai.com/v1", ApiProfile.normalizeBaseUrl("https://api.openai.com/"));
        assertEquals("https://proxy.example.com/openai/v1",
                ApiProfile.normalizeBaseUrl("https://proxy.example.com/openai"));
        assertEquals("https://api.openai.com/v1",
                ApiProfile.normalizeBaseUrl("https://api.openai.com/models/"));
        assertEquals("http://127.0.0.1:11434/v1",
                ApiProfile.normalizeBaseUrl("http://127.0.0.1:11434"));

        ApiProfile bareHost = new ApiProfile(
                "p-bare", "OpenAI Bare", "https://api.openai.com", "sk-test-1234567890",
                "gpt-4o-mini", null);
        assertEquals("https://api.openai.com/v1", bareHost.baseUrl);
        assertEquals("https://api.openai.com/v1/models", bareHost.modelsEndpoint());
        assertEquals("https://api.openai.com/v1/chat/completions", bareHost.chatCompletionsEndpoint());
        assertEquals("", bareHost.validationError());

        ApiProfile embeddedCreds = new ApiProfile(
                "p-creds", "Creds", "https://user:pass@api.openai.com/v1", "", "gpt-4o-mini", null);
        String credsError = embeddedCreds.validationError();
        assertFalse("Embedded credentials must fail validation", credsError.isEmpty());
        assertTrue("Error should guide user to API Key field", credsError.contains("API Key"));

        OpenAiCompatClient client = new OpenAiCompatClient();
        OpenAiCompatClient.ConnectivityResult rejected = client.testConnectivity(embeddedCreds);
        assertFalse("Client must reject profile with embedded credentials", rejected.ok);
        assertEquals(0, rejected.httpCode);
        assertEquals(credsError, rejected.error);
    }

    @Test
    public void testLegacyStoredBareHostProfileNormalizesOnLoad() throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        SecretKey key = gen.generateKey();

        MemoryKvStore kv = new MemoryKvStore();
        String sealedKey = ApiProfileStore.aesGcmSeal(key, "sk-legacy-key-123456");
        JSONArray legacy = new JSONArray().put(new JSONObject()
                .put("id", "legacy-1")
                .put("name", "Legacy Bare")
                .put("baseUrl", "https://api.openai.com")
                .put("apiKey", sealedKey)
                .put("defaultModel", "gpt-4o-mini")
                .put("models", new JSONArray().put("gpt-4o-mini")));
        kv.putStringCommit("profiles_v1", legacy.toString());

        ApiProfileStore store = new ApiProfileStore(kv, new ApiProfileStore.SecretSealer() {
            @Override public String seal(String plaintext) { return ApiProfileStore.aesGcmSeal(key, plaintext); }
            @Override public String open(String sealed) { return ApiProfileStore.aesGcmOpen(key, sealed); }
        });

        List<ApiProfile> loaded = store.loadProfiles();
        assertEquals(1, loaded.size());
        assertEquals("https://api.openai.com/v1", loaded.get(0).baseUrl);
        assertEquals("sk-legacy-key-123456", loaded.get(0).apiKey);
        assertEquals("", loaded.get(0).validationError());
    }

    @Test
    public void testD05UiCopyDisclosesDeviceLocalAndroidKeyStoreStorage() {
        String limit = LocalToolsActivity.limitation("D05");
        assertTrue("Limitations must mention AndroidKeyStore", limit.contains("AndroidKeyStore"));
        assertTrue("Limitations must mention PKV1 non-sync status", limit.contains("PKV1"));

        ApiProfile profile = new ApiProfile(
                "p1", "OpenAI", "https://api.openai.com", "sk-secret1234567890",
                "gpt-4o-mini", Collections.singletonList("gpt-4o-mini"));
        String summary = AiApiChatTool.formatProfileSummary(profile);
        assertTrue("Summary must show normalized /v1 endpoint", summary.contains("https://api.openai.com/v1"));
        assertTrue("Summary must mention AndroidKeyStore", summary.contains("AndroidKeyStore"));
        assertTrue("Summary must mention PKV1", summary.contains("PKV1"));
        assertFalse("Summary must never leak plaintext API key", summary.contains("sk-secret1234567890"));
    }

    @Test
    public void testProfileStoreAesGcmRoundTripAndFailClosed() throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        SecretKey key = gen.generateKey();

        MemoryKvStore kv = new MemoryKvStore();
        ApiProfileStore.SecretSealer workingSealer = new ApiProfileStore.SecretSealer() {
            @Override public String seal(String plaintext) { return ApiProfileStore.aesGcmSeal(key, plaintext); }
            @Override public String open(String sealed) { return ApiProfileStore.aesGcmOpen(key, sealed); }
        };

        ApiProfileStore store = new ApiProfileStore(kv, workingSealer);
        ApiProfile saved = new ApiProfile(
                "p1", "Prod", "https://api.example.com/v1", "sk-live-super-secret-9999",
                "gpt-4o-mini", Arrays.asList("gpt-4o-mini", "gpt-4o"));
        assertTrue(store.upsertProfile(saved));

        // Raw persisted JSON must NOT contain the plaintext API key.
        String rawStored = kv.getString("profiles_v1", "");
        assertFalse("Persisted prefs must never contain plaintext API key",
                rawStored.contains("sk-live-super-secret-9999"));

        List<ApiProfile> loaded = store.loadProfiles();
        assertEquals(1, loaded.size());
        assertEquals("sk-live-super-secret-9999", loaded.get(0).apiKey);
        assertEquals("Prod", loaded.get(0).name);

        // Fail-closed: if sealing fails, nothing is written.
        MemoryKvStore failKv = new MemoryKvStore();
        ApiProfileStore.SecretSealer brokenSealer = new ApiProfileStore.SecretSealer() {
            @Override public String seal(String plaintext) { return ""; }
            @Override public String open(String sealed) { return ""; }
        };
        ApiProfileStore failClosedStore = new ApiProfileStore(failKv, brokenSealer);
        assertFalse("Fail-closed store must refuse saving when sealing fails",
                failClosedStore.upsertProfile(saved));
        assertTrue("No data should be written on fail-closed refusal", failKv.map.isEmpty());
    }

    @Test
    public void testChatParametersValidationAndPresets() {
        ChatParameters defaults = ChatParameters.defaults();
        assertEquals(0.7, defaults.temperature, 0.0001);
        assertEquals(1.0, defaults.topP, 0.0001);
        assertEquals(Integer.valueOf(1024), defaults.maxTokens);
        assertTrue(ChatParameters.PRESETS.size() >= 4);

        ChatParameters emptyMax = ChatParameters.parse("0.2", "0.9", "", "Be brief.", false);
        assertEquals(0.2, emptyMax.temperature, 0.0001);
        assertEquals(0.9, emptyMax.topP, 0.0001);
        assertNull(emptyMax.maxTokens);
        assertFalse(emptyMax.markdownEnabled);

        try {
            ChatParameters.parse("2.5", "1.0", "100", "", true);
            fail("Expected out-of-range temperature to throw");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            ChatParameters.parse("0.7", "0.0", "100", "", true);
            fail("Expected top_p <= 0 to throw");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test
    public void testChatSessionMultiTurnRegenerateAndClear() throws Exception {
        ChatMessage.ChatSession session = new ChatMessage.ChatSession();
        session.addUserMessage("Hello");
        int a1 = session.beginAssistantReply();
        session.updateAssistantReply(a1, "Hi there!", 120L, false, false);

        session.addUserMessage("Second turn");
        int a2 = session.beginAssistantReply();
        session.updateAssistantReply(a2, "Old reply", 90L, false, false);

        assertEquals("Old reply", session.latestAssistantText());
        assertTrue(session.prepareRegenerate());
        assertEquals(3, session.size());
        assertEquals("Second turn", session.snapshot().get(2).content);

        JSONArray payload = session.toOpenAiMessages("You are helpful.", -1);
        assertEquals(4, payload.length());
        assertEquals("system", payload.getJSONObject(0).getString("role"));
        assertEquals("user", payload.getJSONObject(1).getString("role"));
        assertEquals("assistant", payload.getJSONObject(2).getString("role"));
        assertEquals("user", payload.getJSONObject(3).getString("role"));

        session.clear();
        assertTrue(session.isEmpty());
        assertFalse(session.prepareRegenerate());
    }

    @Test
    public void testSseParsingAndSecretRedaction() {
        OpenAiCompatClient.SseChunk c1 = OpenAiCompatClient.parseSseLine(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}");
        assertFalse(c1.done);
        assertEquals("Hello", c1.delta);

        OpenAiCompatClient.SseChunk done = OpenAiCompatClient.parseSseLine("data: [DONE]");
        assertTrue(done.done);
        assertEquals("", done.delta);

        String redacted = OpenAiCompatClient.redactSecrets(
                "Auth failed for Bearer sk-abc1234567890xyz and raw my-secret-token-42",
                "my-secret-token-42");
        assertFalse(redacted.contains("sk-abc1234567890xyz"));
        assertFalse(redacted.contains("my-secret-token-42"));
        assertTrue(redacted.contains("[REDACTED]"));
    }

    @Test
    public void testCommonMarkEscapesRawHtml() {
        String html = ApiChatMarkdown.toSafeHtml("**Bold** and `code` <script>alert(1)</script>");
        assertTrue(html.contains("<strong>Bold</strong>"));
        assertTrue(html.contains("<code>code</code>"));
        assertFalse("Raw script tag must be escaped", html.contains("<script>"));
        assertTrue(html.contains("&lt;script&gt;"));
    }

    @Test
    public void testDangerColorsMeetWcagAaInDarkAndLightThemes() {
        int darkSurface = 0xFF1B293E;
        int darkBase = 0xFF101B2B;
        int darkInk = 0xFFE7EEFC;
        int lightSurface = 0xFFFFFFFF;
        int lightBase = 0xFFF3F6FB;
        int lightInk = 0xFF172D4D;

        int darkDanger = AiApiChatTool.dangerForegroundColor(darkSurface);
        int lightDanger = AiApiChatTool.dangerForegroundColor(lightSurface);
        assertEquals(0xFFF2B8B5, darkDanger);
        assertEquals(0xFFB3261E, lightDanger);

        assertTrue("Dark destructive button contrast must be >= 4.5:1",
                ToolUi.contrastRatio(darkDanger, darkSurface) >= 4.5);
        assertTrue("Light destructive button contrast must be >= 4.5:1",
                ToolUi.contrastRatio(lightDanger, lightSurface) >= 4.5);

        int darkErrorTint = AiApiChatTool.errorCardTintColor(darkSurface);
        int lightErrorTint = AiApiChatTool.errorCardTintColor(lightSurface);
        assertEquals(0x1AF2B8B5, darkErrorTint);
        assertEquals(0x1AB3261E, lightErrorTint);

        int darkErrorCardBg = compositeOver(darkErrorTint, darkBase);
        int lightErrorCardBg = compositeOver(lightErrorTint, lightBase);
        assertTrue("Dark error header contrast over tinted error card must be >= 4.5:1",
                ToolUi.contrastRatio(darkDanger, darkErrorCardBg) >= 4.5);
        assertTrue("Dark error body contrast over tinted error card must be >= 4.5:1",
                ToolUi.contrastRatio(darkInk, darkErrorCardBg) >= 4.5);
        assertTrue("Light error header contrast over tinted error card must be >= 4.5:1",
                ToolUi.contrastRatio(lightDanger, lightErrorCardBg) >= 4.5);
        assertTrue("Light error body contrast over tinted error card must be >= 4.5:1",
                ToolUi.contrastRatio(lightInk, lightErrorCardBg) >= 4.5);
    }

    @Test
    public void testDialogLifecycleAndCopyTargetContractsInSource() throws Exception {
        String source = TestPaths.readRepoFile(
                "app/src/main/java/cn/xianhua/pocketkit/local/AiApiChatTool.java");

        assertTrue("AiApiChatTool must track activeDialog", source.contains("private AlertDialog activeDialog;"));
        assertTrue("AiApiChatTool must guard dialog display with isFinishing()", source.contains("host.isFinishing()"));
        assertTrue("AiApiChatTool must guard dialog display with isDestroyed()", source.contains("host.isDestroyed()"));
        assertTrue("AiApiChatTool must dismiss active dialog before showing another", source.contains("dismissActiveDialog();"));
        assertTrue("AiApiChatTool must clear activeDialog on dismiss", source.contains("setOnDismissListener("));
        assertTrue("AiApiChatTool must catch detached window exceptions on dismiss",
                source.contains("IllegalArgumentException"));

        int releaseIdx = source.indexOf("public void release()");
        assertTrue("release() must exist", releaseIdx >= 0);
        int releaseEnd = source.indexOf("\n    }", releaseIdx);
        assertTrue("release() body must be well-formed", releaseEnd > releaseIdx);
        String releaseBody = source.substring(releaseIdx, releaseEnd);
        assertTrue("release() must call dismissActiveDialog()", releaseBody.contains("dismissActiveDialog();"));

        assertTrue("copyBtn must enforce 48dp height via ToolUi.touch", source.contains("ToolUi.touch(copyBtn,"));
        assertTrue("copyBtn must enforce 48dp minWidth", source.contains("copyBtn.setMinWidth("));
        assertTrue("copyBtn must enforce 48dp minimumWidth", source.contains("copyBtn.setMinimumWidth("));
        assertTrue("copyBtn must set descriptive Chinese contentDescription",
                source.contains("copyBtn.setContentDescription(msg.isUser() ? \"复制用户消息\" : \"复制助手回复\")"));
    }

    private static int compositeOver(int fgArgb, int bgRgb) {
        double alpha = ((fgArgb >>> 24) & 0xFF) / 255.0;
        int r = (int) Math.round(alpha * ((fgArgb >> 16) & 0xFF) + (1.0 - alpha) * ((bgRgb >> 16) & 0xFF));
        int g = (int) Math.round(alpha * ((fgArgb >> 8) & 0xFF) + (1.0 - alpha) * ((bgRgb >> 8) & 0xFF));
        int b = (int) Math.round(alpha * (fgArgb & 0xFF) + (1.0 - alpha) * (bgRgb & 0xFF));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    @Test
    public void testLoopbackConnectivityStreamingAndCancel() throws Exception {
        final AtomicReference<String> seenAuth = new AtomicReference<>("");
        final CountDownLatch cancelChunkSent = new CountDownLatch(1);
        final ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        final AtomicBoolean running = new AtomicBoolean(true);

        Thread acceptLoop = new Thread(() -> {
            while (running.get()) {
                try {
                    Socket sock = server.accept();
                    new Thread(() -> handleLoopbackClient(sock, seenAuth, cancelChunkSent)).start();
                } catch (Exception ignored) {
                    if (!running.get()) break;
                }
            }
        });
        acceptLoop.setDaemon(true);
        acceptLoop.start();

        try {
            int port = server.getLocalPort();
            ApiProfile profile = new ApiProfile(
                    "local", "Loopback", "http://127.0.0.1:" + port + "/v1",
                    "sk-test-loopback-key-99", "gpt-4o-mini", Collections.singletonList("gpt-4o-mini"));
            OpenAiCompatClient client = new OpenAiCompatClient();

            // 1. Connectivity probe
            OpenAiCompatClient.ConnectivityResult conn = client.testConnectivity(profile);
            assertTrue("Connectivity should succeed: " + conn.error, conn.ok);
            assertEquals(200, conn.httpCode);
            assertEquals(2, conn.models.size());
            assertEquals("Bearer sk-test-loopback-key-99", seenAuth.get());
            assertTrue(conn.summary.contains("200"));

            // 2. Streaming SSE completion
            JSONArray msgs = new JSONArray().put(new JSONObject().put("role", "user").put("content", "Say hi"));
            OpenAiCompatClient.StreamHandle handle = client.createChatStreamHandle(
                    profile, "gpt-4o-mini", msgs, ChatParameters.defaults());
            List<String> deltas = new ArrayList<>();
            AtomicReference<String> completed = new AtomicReference<>("");
            AtomicBoolean wasStopped = new AtomicBoolean(false);
            client.executeStream(handle, profile.apiKey, new OpenAiCompatClient.StreamListener() {
                @Override public void onDelta(String delta, String fullText) { deltas.add(delta); }
                @Override public void onComplete(String fullText, long latencyMs, boolean stopped) {
                    completed.set(fullText);
                    wasStopped.set(stopped);
                }
                @Override public void onError(String sanitizedError, long latencyMs) {
                    fail("Unexpected stream error: " + sanitizedError);
                }
            });
            assertEquals("Hello World", completed.get());
            assertFalse(wasStopped.get());
            assertEquals(2, deltas.size());

            // 3. Stream cancellation (Stop button)
            JSONArray slowMsgs = new JSONArray().put(new JSONObject().put("role", "user").put("content", "SLOW_CANCEL"));
            OpenAiCompatClient.StreamHandle slowHandle = client.createChatStreamHandle(
                    profile, "gpt-4o-mini", slowMsgs, ChatParameters.defaults());
            AtomicBoolean stoppedFlag = new AtomicBoolean(false);
            AtomicReference<String> partialText = new AtomicReference<>("");
            CountDownLatch doneLatch = new CountDownLatch(1);
            Thread worker = new Thread(() -> client.executeStream(slowHandle, profile.apiKey, new OpenAiCompatClient.StreamListener() {
                @Override public void onDelta(String delta, String fullText) { }
                @Override public void onComplete(String fullText, long latencyMs, boolean stopped) {
                    partialText.set(fullText);
                    stoppedFlag.set(stopped);
                    doneLatch.countDown();
                }
                @Override public void onError(String sanitizedError, long latencyMs) {
                    doneLatch.countDown();
                }
            }));
            worker.start();
            assertTrue("First chunk should arrive", cancelChunkSent.await(3, TimeUnit.SECONDS));
            Thread.sleep(100);
            slowHandle.cancel();
            assertTrue("Cancelled stream should finish promptly", doneLatch.await(3, TimeUnit.SECONDS));
            assertTrue("Stream should report stopped=true", stoppedFlag.get());
            assertTrue("Partial streamed content should be preserved", partialText.get().startsWith("Hello"));
        } finally {
            running.set(false);
            server.close();
        }
    }

    private static void handleLoopbackClient(
            Socket sock,
            AtomicReference<String> seenAuth,
            CountDownLatch cancelChunkSent) {
        try (Socket s = sock) {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null) return;
            int contentLength = 0;
            String header;
            while ((header = reader.readLine()) != null && !header.isEmpty()) {
                int idx = header.indexOf(':');
                if (idx > 0) {
                    String name = header.substring(0, idx).trim();
                    String val = header.substring(idx + 1).trim();
                    if ("Authorization".equalsIgnoreCase(name)) {
                        seenAuth.set(val);
                    } else if ("Content-Length".equalsIgnoreCase(name)) {
                        contentLength = Integer.parseInt(val);
                    }
                }
            }
            char[] bodyChars = new char[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = reader.read(bodyChars, read, contentLength - read);
                if (n < 0) break;
                read += n;
            }
            String reqBody = new String(bodyChars, 0, read);
            OutputStream os = s.getOutputStream();

            if (requestLine.contains("/v1/models")) {
                byte[] resp = "{\"data\":[{\"id\":\"gpt-4o-mini\"},{\"id\":\"deepseek-chat\"}]}"
                        .getBytes(StandardCharsets.UTF_8);
                String headers = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: " + resp.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                os.write(headers.getBytes(StandardCharsets.UTF_8));
                os.write(resp);
                os.flush();
            } else if (requestLine.contains("/v1/chat/completions")) {
                boolean slowMode = reqBody.contains("SLOW_CANCEL");
                String headers = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream; charset=utf-8\r\n"
                        + "Connection: close\r\n\r\n";
                os.write(headers.getBytes(StandardCharsets.UTF_8));
                os.write("data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                if (slowMode) {
                    cancelChunkSent.countDown();
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                os.write("data: {\"choices\":[{\"delta\":{\"content\":\"World\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (Exception ignored) {
            // Expected when client closes socket during cancellation test.
        }
    }
}
