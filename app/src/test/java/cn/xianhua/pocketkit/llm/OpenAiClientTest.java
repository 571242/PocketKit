package cn.xianhua.pocketkit.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLHandshakeException;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class OpenAiClientTest {

    @Test
    public void listModelsSendsBearerHeaderAndParsesModelList() throws Exception {
        String apiKey = "sk-models-secret-123";
        AtomicReference<CapturedRequest> captured = new AtomicReference<>();

        try (StubHttpServer server = new StubHttpServer((req, out) -> {
            captured.set(req);
            String json = "{\"object\":\"list\",\"data\":["
                    + "{\"id\":\"gpt-4o\",\"owned_by\":\"openai\",\"created\":1715367049},"
                    + "{\"id\":\"deepseek-reasoner\",\"owned_by\":\"deepseek\",\"created\":1737331200}"
                    + "]}";
            writeHttpResponse(out, 200, "OK", "application/json; charset=utf-8", null, json);
        })) {
            OpenAiConfig config = OpenAiConfig.builder(server.baseUrl() + "/")
                    .apiKey(apiKey)
                    .build();
            assertFalse("Config toString must never expose API key", config.toString().contains(apiKey));

            OpenAiClient client = new OpenAiClient(config);
            LlmResult<List<LlmModelInfo>> result = client.listModels();

            assertTrue(result.isOk());
            assertEquals(2, result.getValue().size());
            assertEquals("gpt-4o", result.getValue().get(0).getId());
            assertEquals("openai", result.getValue().get(0).getOwnedBy());
            assertEquals("deepseek-reasoner", result.getValue().get(1).getId());

            CapturedRequest req = captured.get();
            assertNotNull(req);
            assertEquals("GET", req.method);
            assertEquals("/v1/models", req.path);
            assertEquals("Bearer " + apiKey, req.headers.get("authorization"));
        }
    }

    @Test
    public void chatCompletionSerializesParametersUtf8AndParsesUsage() throws Exception {
        AtomicReference<CapturedRequest> captured = new AtomicReference<>();

        try (StubHttpServer server = new StubHttpServer((req, out) -> {
            captured.set(req);
            String json = "{\"id\":\"chatcmpl-utf8\",\"model\":\"gpt-4o-mini\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"你好，世界！\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":6,\"total_tokens\":18}}";
            writeHttpResponse(out, 200, "OK", "application/json; charset=utf-8", null, json);
        })) {
            OpenAiClient client = new OpenAiClient(OpenAiConfig.builder(server.baseUrl() + "/proxy")
                    .apiKey("sk-chat-key")
                    .build());
            LlmRequest request = LlmRequest.builder("gpt-4o-mini")
                    .systemPrompt("You are concise.")
                    .addUserMessage("请用中文问好")
                    .temperature(0.2)
                    .topP(0.9)
                    .maxTokens(128)
                    .build();

            LlmResult<LlmResponse> result = client.chat(request);

            assertTrue(result.isOk());
            assertEquals("你好，世界！", result.getValue().getContent());
            assertEquals("stop", result.getValue().getFinishReason());
            assertEquals(new LlmUsage(12, 6, 18), result.getValue().getUsage());

            CapturedRequest req = captured.get();
            assertNotNull(req);
            assertEquals("POST", req.method);
            assertEquals("/proxy/v1/chat/completions", req.path);
            assertTrue(req.headers.get("content-type").toLowerCase(Locale.US).contains("utf-8"));

            JSONObject sent = new JSONObject(req.body);
            assertEquals("gpt-4o-mini", sent.getString("model"));
            assertFalse(sent.getBoolean("stream"));
            assertEquals(0.2, sent.getDouble("temperature"), 0.0001);
            assertEquals(0.9, sent.getDouble("top_p"), 0.0001);
            assertEquals(128, sent.getInt("max_tokens"));
            JSONArray messages = sent.getJSONArray("messages");
            assertEquals(2, messages.length());
            assertEquals("system", messages.getJSONObject(0).getString("role"));
            assertEquals("You are concise.", messages.getJSONObject(0).getString("content"));
            assertEquals("user", messages.getJSONObject(1).getString("role"));
            assertEquals("请用中文问好", messages.getJSONObject(1).getString("content"));
        }
    }

    @Test
    public void streamChatEmitsIncrementalDeltasAndCompletes() throws Exception {
        try (StubHttpServer server = new StubHttpServer((req, out) -> {
            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.UTF_8));
            out.flush();

            String[] chunks = {
                    ": keep-alive\n\n",
                    "data: {\"id\":\"cmpl-s1\",\"model\":\"deepseek-r1\",\"choices\":[{\"delta\":{\"reasoning_content\":\"step1\"}}]}\n\n",
                    "data: {\"id\":\"cmpl-s1\",\"model\":\"deepseek-r1\",\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n",
                    "data: {\"id\":\"cmpl-s1\",\"model\":\"deepseek-r1\",\"choices\":[{\"delta\":{\"content\":\"lo 中文\"},\"finish_reason\":\"stop\"}]}\n\n",
                    "data: [DONE]\n\n"
            };
            for (String chunk : chunks) {
                out.write(chunk.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        })) {
            OpenAiClient client = new OpenAiClient(OpenAiConfig.builder(server.baseUrl())
                    .apiKey("sk-stream-key")
                    .build());
            LlmRequest request = LlmRequest.builder("deepseek-r1")
                    .addUserMessage("Hi")
                    .build();

            List<String> deltas = Collections.synchronizedList(new ArrayList<>());
            List<String> reasoning = Collections.synchronizedList(new ArrayList<>());
            AtomicReference<LlmResponse> completed = new AtomicReference<>();
            AtomicReference<LlmError> errorRef = new AtomicReference<>();
            AtomicInteger cancelledCount = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(1);

            client.streamChat(request, new LlmStreamListener() {
                @Override
                public void onDelta(String textDelta) {
                    deltas.add(textDelta);
                }

                @Override
                public void onReasoningDelta(String reasoningDelta) {
                    reasoning.add(reasoningDelta);
                }

                @Override
                public void onComplete(LlmResponse response) {
                    completed.set(response);
                    done.countDown();
                }

                @Override
                public void onError(LlmError error) {
                    errorRef.set(error);
                    done.countDown();
                }

                @Override
                public void onCancelled() {
                    cancelledCount.incrementAndGet();
                    done.countDown();
                }
            });

            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertNull(errorRef.get());
            assertEquals(0, cancelledCount.get());
            assertEquals(Arrays.asList("Hel", "lo 中文"), deltas);
            assertEquals(Collections.singletonList("step1"), reasoning);
            assertNotNull(completed.get());
            assertEquals("Hello 中文", completed.get().getContent());
            assertEquals("step1", completed.get().getReasoningContent());
            assertEquals("stop", completed.get().getFinishReason());
        }
    }

    @Test
    public void cancelUnblocksStalledStreamAndNotifiesOnCancelledOnce() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        CountDownLatch firstDeltaReceived = new CountDownLatch(1);
        CountDownLatch terminalLatch = new CountDownLatch(1);
        AtomicInteger onCancelledCalls = new AtomicInteger();
        AtomicInteger onErrorCalls = new AtomicInteger();
        AtomicInteger onCompleteCalls = new AtomicInteger();

        try (StubHttpServer server = new StubHttpServer((req, out) -> {
            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.UTF_8));
            out.write("data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            // Stall deliberately until test finishes so client is blocked in readLine().
            try {
                releaseServer.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        })) {
            OpenAiClient client = new OpenAiClient(OpenAiConfig.builder(server.baseUrl())
                    .readTimeoutMs(15_000)
                    .build());
            LlmRequest request = LlmRequest.builder("gpt-4o-mini")
                    .addUserMessage("Stream forever")
                    .build();

            LlmCall call = client.streamChat(request, new LlmStreamListener() {
                @Override
                public void onDelta(String textDelta) {
                    firstDeltaReceived.countDown();
                }

                @Override
                public void onComplete(LlmResponse response) {
                    onCompleteCalls.incrementAndGet();
                    terminalLatch.countDown();
                }

                @Override
                public void onError(LlmError error) {
                    onErrorCalls.incrementAndGet();
                    terminalLatch.countDown();
                }

                @Override
                public void onCancelled() {
                    onCancelledCalls.incrementAndGet();
                    terminalLatch.countDown();
                }
            });

            assertTrue("Should receive initial delta", firstDeltaReceived.await(3, TimeUnit.SECONDS));
            call.cancel();
            call.cancel(); // Idempotent second cancel

            assertTrue("Cancellation should unblock stream promptly",
                    terminalLatch.await(3, TimeUnit.SECONDS));
            assertTrue(call.isCancelled());
            assertEquals(1, onCancelledCalls.get());
            assertEquals(0, onErrorCalls.get());
            assertEquals(0, onCompleteCalls.get());
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    public void classifiesHttpStatusCodesAndRedactsApiKeyFromErrorMessages() throws Exception {
        String secretKey = "sk-proj-DO-NOT-LEAK-999999";

        assertHttpError(401, LlmError.Kind.UNAUTHORIZED, secretKey,
                "{\"error\":{\"message\":\"Incorrect API key provided: " + secretKey
                        + " (Authorization: Bearer " + secretKey + ")\",\"code\":\"invalid_api_key\"}}",
                null, "invalid_api_key", null);
        assertHttpError(403, LlmError.Kind.FORBIDDEN, secretKey,
                "{\"error\":{\"message\":\"Access denied\",\"code\":\"forbidden\"}}",
                null, "forbidden", null);
        assertHttpError(429, LlmError.Kind.RATE_LIMITED, secretKey,
                "{\"error\":{\"message\":\"Rate limit exceeded\",\"type\":\"rate_limit_error\"}}",
                "42", "rate_limit_error", 42);
        assertHttpError(400, LlmError.Kind.CLIENT_ERROR, secretKey,
                "{\"error\":{\"message\":\"Bad request\",\"code\":\"invalid_request_error\"}}",
                null, "invalid_request_error", null);
        assertHttpError(503, LlmError.Kind.SERVER_ERROR, secretKey,
                "Service temporarily unavailable",
                null, null, null);
    }

    @Test
    public void classifiesReadTimeoutAndTransportExceptions() throws Exception {
        String secretKey = "sk-timeout-secret-456";
        CountDownLatch releaseServer = new CountDownLatch(1);

        try (StubHttpServer server = new StubHttpServer((req, out) -> {
            try {
                releaseServer.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        })) {
            OpenAiClient client = new OpenAiClient(OpenAiConfig.builder(server.baseUrl())
                    .apiKey(secretKey)
                    .connectTimeoutMs(1000)
                    .readTimeoutMs(150)
                    .build());

            LlmResult<List<LlmModelInfo>> result = client.listModels();
            assertFalse(result.isOk());
            assertEquals(LlmError.Kind.TIMEOUT, result.getError().getKind());
            assertFalse(result.getError().getMessage().contains(secretKey));
        } finally {
            releaseServer.countDown();
        }

        // Verify deterministic exception classification and redaction for all transport exceptions.
        LlmError timeoutErr = LlmError.fromException(
                new SocketTimeoutException("Read timed out with " + secretKey), secretKey);
        assertEquals(LlmError.Kind.TIMEOUT, timeoutErr.getKind());
        assertFalse(timeoutErr.getMessage().contains(secretKey));

        LlmError dnsErr = LlmError.fromException(
                new UnknownHostException("api.invalid.local"), secretKey);
        assertEquals(LlmError.Kind.DNS_FAILURE, dnsErr.getKind());

        LlmError sslErr = LlmError.fromException(
                new SSLHandshakeException("PKIX path building failed; Bearer " + secretKey), secretKey);
        assertEquals(LlmError.Kind.SSL_ERROR, sslErr.getKind());
        assertFalse(sslErr.getMessage().contains(secretKey));

        LlmError ioErr = LlmError.fromException(
                new IOException("Connection reset"), secretKey);
        assertEquals(LlmError.Kind.NETWORK_ERROR, ioErr.getKind());
    }

    @Test
    public void streamChatReportsHttp401ErrorWithRedactedApiKey() throws Exception {
        String secretKey = "sk-stream-401-secret";
        try (StubHttpServer server = new StubHttpServer((req, out) -> {
            String body = "{\"error\":{\"message\":\"Invalid key " + secretKey + "\",\"code\":\"invalid_api_key\"}}";
            writeHttpResponse(out, 401, "Unauthorized", "application/json", null, body);
        })) {
            OpenAiClient client = new OpenAiClient(OpenAiConfig.builder(server.baseUrl())
                    .apiKey(secretKey)
                    .build());
            LlmRequest request = LlmRequest.builder("gpt-4o-mini").addUserMessage("Hi").build();

            AtomicReference<LlmError> errRef = new AtomicReference<>();
            AtomicInteger completeCalls = new AtomicInteger();
            AtomicInteger cancelCalls = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(1);

            client.streamChat(request, new LlmStreamListener() {
                @Override
                public void onDelta(String textDelta) {
                }

                @Override
                public void onComplete(LlmResponse response) {
                    completeCalls.incrementAndGet();
                    done.countDown();
                }

                @Override
                public void onError(LlmError error) {
                    errRef.set(error);
                    done.countDown();
                }

                @Override
                public void onCancelled() {
                    cancelCalls.incrementAndGet();
                    done.countDown();
                }
            });

            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals(0, completeCalls.get());
            assertEquals(0, cancelCalls.get());
            assertNotNull(errRef.get());
            assertEquals(LlmError.Kind.UNAUTHORIZED, errRef.get().getKind());
            assertEquals(401, errRef.get().getHttpStatus());
            assertFalse(errRef.get().getMessage().contains(secretKey));
        }
    }

    @Test
    public void preCancelledCallExitsImmediatelyWithoutConnecting() {
        OpenAiClient client = new OpenAiClient(OpenAiConfig.builder("http://127.0.0.1:1").build());
        LlmRequest request = LlmRequest.builder("gpt-4o-mini").addUserMessage("Hi").build();
        LlmCall call = new LlmCall();
        call.cancel();

        AtomicInteger cancelCalls = new AtomicInteger();
        AtomicInteger errorCalls = new AtomicInteger();
        client.streamChatSync(request, call, new LlmStreamListener() {
            @Override
            public void onDelta(String textDelta) {
            }

            @Override
            public void onComplete(LlmResponse response) {
            }

            @Override
            public void onError(LlmError error) {
                errorCalls.incrementAndGet();
            }

            @Override
            public void onCancelled() {
                cancelCalls.incrementAndGet();
            }
        });

        assertEquals(1, cancelCalls.get());
        assertEquals(0, errorCalls.get());
    }

    private static void assertHttpError(
            int statusCode,
            LlmError.Kind expectedKind,
            String secretKey,
            String body,
            String retryAfter,
            String expectedProviderCode,
            Integer expectedRetryAfter) throws Exception {
        try (StubHttpServer server = new StubHttpServer((req, out) -> {
            Map<String, String> extraHeaders = retryAfter == null
                    ? Collections.emptyMap()
                    : Collections.singletonMap("Retry-After", retryAfter);
            writeHttpResponse(out, statusCode, "Error", "application/json", extraHeaders, body);
        })) {
            OpenAiClient client = new OpenAiClient(OpenAiConfig.builder(server.baseUrl())
                    .apiKey(secretKey)
                    .build());
            LlmResult<List<LlmModelInfo>> result = client.listModels();
            assertFalse(result.isOk());
            LlmError error = result.getError();
            assertEquals(expectedKind, error.getKind());
            assertEquals(statusCode, error.getHttpStatus());
            assertEquals(expectedProviderCode, error.getProviderCode());
            assertEquals(expectedRetryAfter, error.getRetryAfterSeconds());
            assertFalse("API key must never appear in LlmError message",
                    error.getMessage().contains(secretKey));
            assertFalse("API key must never appear in LlmError toString",
                    error.toString().contains(secretKey));
        }
    }

    private static void writeHttpResponse(
            OutputStream out,
            int status,
            String reason,
            String contentType,
            Map<String, String> extraHeaders,
            String body) throws IOException {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(bodyBytes);
        out.flush();
    }

    private interface Handler {
        void handle(CapturedRequest request, OutputStream out) throws IOException;
    }

    private static final class CapturedRequest {
        final String method;
        final String path;
        final Map<String, String> headers;
        final String body;

        CapturedRequest(String method, String path, Map<String, String> headers, String body) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
        }
    }

    private static final class StubHttpServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final Thread acceptThread;

        StubHttpServer(Handler handler) throws IOException {
            this.serverSocket = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            this.acceptThread = new Thread(() -> {
                while (!serverSocket.isClosed()) {
                    try (Socket socket = serverSocket.accept()) {
                        CapturedRequest request = readRequest(socket);
                        handler.handle(request, socket.getOutputStream());
                    } catch (IOException ignored) {
                        if (serverSocket.isClosed()) {
                            break;
                        }
                    }
                }
            }, "test-stub-http-server");
            this.acceptThread.setDaemon(true);
            this.acceptThread.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
        }

        private static CapturedRequest readRequest(Socket socket) throws IOException {
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
            int b;
            int state = 0;
            while ((b = in.read()) != -1) {
                headerBytes.write(b);
                if (state == 0 && b == '\r') {
                    state = 1;
                } else if (state == 1 && b == '\n') {
                    state = 2;
                } else if (state == 2 && b == '\r') {
                    state = 3;
                } else if (state == 3 && b == '\n') {
                    break;
                } else {
                    state = (b == '\r') ? 1 : 0;
                }
            }
            String headerText = new String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1);
            String[] lines = headerText.split("\r\n");
            if (lines.length == 0 || lines[0].isEmpty()) {
                return new CapturedRequest("", "", Collections.emptyMap(), "");
            }
            String[] parts = lines[0].split(" ");
            String method = parts.length > 0 ? parts[0] : "";
            String path = parts.length > 1 ? parts[1] : "";

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) {
                    break;
                }
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(
                            line.substring(0, idx).trim().toLowerCase(Locale.US),
                            line.substring(idx + 1).trim());
                }
            }

            int contentLength = 0;
            String lenHeader = headers.get("content-length");
            if (lenHeader != null) {
                contentLength = Integer.parseInt(lenHeader);
            }
            String body = "";
            if (contentLength > 0) {
                byte[] buf = new byte[contentLength];
                int readTotal = 0;
                while (readTotal < contentLength) {
                    int n = in.read(buf, readTotal, contentLength - readTotal);
                    if (n < 0) {
                        break;
                    }
                    readTotal += n;
                }
                body = new String(buf, 0, readTotal, StandardCharsets.UTF_8);
            }
            return new CapturedRequest(method, path, headers, body);
        }
    }
}
