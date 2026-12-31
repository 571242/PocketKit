package cn.xianhua.pocketkit.llm;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Zero-dependency OpenAI-compatible HTTP and SSE client built directly on
 * {@link HttpURLConnection}, standard JDK I/O, and {@code org.json}.
 *
 * <p>Supports {@code GET /v1/models}, non-streaming {@code POST /v1/chat/completions}, and
 * incremental SSE streaming with best-effort cancellation via {@link LlmCall#cancel()}.
 */
public final class OpenAiClient {

    private static final int MAX_JSON_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_BODY_BYTES = 64 * 1024;

    private final OpenAiConfig config;
    private final Executor streamExecutor;

    public OpenAiClient(OpenAiConfig config) {
        this(config, null);
    }

    /**
     * Creates a client with an optional custom {@link Executor} for {@link #streamChat}. When
     * {@code streamExecutor} is {@code null}, each asynchronous stream runs on its own short-lived
     * daemon thread that exits immediately upon completion or cancellation.
     */
    public OpenAiClient(OpenAiConfig config, Executor streamExecutor) {
        this.config = Objects.requireNonNull(config, "config");
        this.streamExecutor = streamExecutor;
    }

    public OpenAiConfig getConfig() {
        return config;
    }

    /** Fetches available models via {@code GET /v1/models}. */
    public LlmResult<List<LlmModelInfo>> listModels() {
        HttpURLConnection connection = null;
        try {
            String endpoint = OpenAiUrlNormalizer.modelsUrl(config.getBaseUrl());
            connection = openConnection(endpoint, "GET", "application/json", true);
            int status = connection.getResponseCode();
            if (status >= 400) {
                String errorBody = readBoundedStream(
                        connection.getErrorStream(),
                        connection.getContentEncoding(),
                        MAX_ERROR_BODY_BYTES);
                return LlmResult.failure(LlmError.fromHttpStatus(
                        status,
                        errorBody,
                        connection.getHeaderField("Retry-After"),
                        config.getApiKey()));
            }
            String body = readBoundedStream(
                    connection.getInputStream(),
                    connection.getContentEncoding(),
                    MAX_JSON_RESPONSE_BYTES);
            return LlmResult.ok(parseModelsResponse(body));
        } catch (JSONException ex) {
            return LlmResult.failure(LlmError.fromException(ex, config.getApiKey()));
        } catch (IOException ex) {
            return LlmResult.failure(LlmError.fromException(ex, config.getApiKey()));
        } finally {
            disconnectQuietly(connection);
        }
    }

    /** Executes a non-streaming {@code POST /v1/chat/completions} request. */
    public LlmResult<LlmResponse> chat(LlmRequest request) {
        Objects.requireNonNull(request, "request");
        HttpURLConnection connection = null;
        try {
            byte[] payload = request.toJson(false).toString().getBytes(StandardCharsets.UTF_8);
            String endpoint = OpenAiUrlNormalizer.chatCompletionsUrl(config.getBaseUrl());
            connection = openConnection(endpoint, "POST", "application/json", true);
            writeJsonBody(connection, payload);

            int status = connection.getResponseCode();
            if (status >= 400) {
                String errorBody = readBoundedStream(
                        connection.getErrorStream(),
                        connection.getContentEncoding(),
                        MAX_ERROR_BODY_BYTES);
                return LlmResult.failure(LlmError.fromHttpStatus(
                        status,
                        errorBody,
                        connection.getHeaderField("Retry-After"),
                        config.getApiKey()));
            }

            String body = readBoundedStream(
                    connection.getInputStream(),
                    connection.getContentEncoding(),
                    MAX_JSON_RESPONSE_BYTES);
            return LlmResult.ok(parseChatResponse(body));
        } catch (JSONException ex) {
            return LlmResult.failure(LlmError.fromException(ex, config.getApiKey()));
        } catch (IOException ex) {
            return LlmResult.failure(LlmError.fromException(ex, config.getApiKey()));
        } finally {
            disconnectQuietly(connection);
        }
    }

    /**
     * Starts an asynchronous streaming {@code POST /v1/chat/completions} request and returns a
     * cancellation handle immediately.
     */
    public LlmCall streamChat(LlmRequest request, LlmStreamListener listener) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(listener, "listener");
        LlmCall call = new LlmCall();
        Runnable task = () -> streamChatSync(request, call, listener);
        if (streamExecutor != null) {
            streamExecutor.execute(task);
        } else {
            Thread worker = new Thread(task, "pocketkit-llm-stream");
            worker.setDaemon(true);
            worker.start();
        }
        return call;
    }

    /**
     * Executes a streaming {@code POST /v1/chat/completions} request synchronously on the current
     * thread using the supplied {@link LlmCall} cancellation handle.
     */
    public void streamChatSync(LlmRequest request, LlmCall call, LlmStreamListener listener) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(call, "call");
        Objects.requireNonNull(listener, "listener");

        AtomicBoolean terminalEmitted = new AtomicBoolean(false);
        HttpURLConnection connection = null;
        try {
            if (call.isCancelled()) {
                emitCancelled(listener, terminalEmitted);
                return;
            }

            byte[] payload = request.toJson(true).toString().getBytes(StandardCharsets.UTF_8);
            String endpoint = OpenAiUrlNormalizer.chatCompletionsUrl(config.getBaseUrl());
            connection = openConnection(endpoint, "POST", "text/event-stream", false);
            call.attachConnection(connection);

            if (call.isCancelled()) {
                emitCancelled(listener, terminalEmitted);
                return;
            }

            writeJsonBody(connection, payload);

            int status = connection.getResponseCode();
            if (call.isCancelled()) {
                emitCancelled(listener, terminalEmitted);
                return;
            }

            if (status >= 400) {
                String errorBody = readBoundedStream(
                        connection.getErrorStream(),
                        connection.getContentEncoding(),
                        MAX_ERROR_BODY_BYTES);
                emitError(
                        listener,
                        terminalEmitted,
                        LlmError.fromHttpStatus(
                                status,
                                errorBody,
                                connection.getHeaderField("Retry-After"),
                                config.getApiKey()));
                return;
            }

            String contentType = connection.getContentType();
            if (contentType != null && contentType.toLowerCase(Locale.US).contains("application/json")) {
                String body = readBoundedStream(
                        connection.getInputStream(),
                        connection.getContentEncoding(),
                        MAX_JSON_RESPONSE_BYTES);
                if (call.isCancelled()) {
                    emitCancelled(listener, terminalEmitted);
                    return;
                }
                JSONObject json = new JSONObject(body);
                JSONObject errObj = json.optJSONObject("error");
                if (errObj != null) {
                    emitError(
                            listener,
                            terminalEmitted,
                            LlmError.fromProviderErrorJson(errObj, status, config.getApiKey()));
                    return;
                }
                LlmResponse response = parseChatResponseObject(json);
                if (!response.getReasoningContent().isEmpty() && !call.isCancelled()) {
                    listener.onReasoningDelta(response.getReasoningContent());
                }
                if (!response.getContent().isEmpty() && !call.isCancelled()) {
                    listener.onDelta(response.getContent());
                }
                if (call.isCancelled()) {
                    emitCancelled(listener, terminalEmitted);
                } else {
                    emitComplete(listener, terminalEmitted, response);
                }
                return;
            }

            InputStream rawStream = connection.getInputStream();
            if (rawStream == null) {
                emitError(
                        listener,
                        terminalEmitted,
                        LlmError.parseError("Empty response stream", config.getApiKey()));
                return;
            }

            InputStream decoded = maybeGunzip(rawStream, connection.getContentEncoding());
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(decoded, StandardCharsets.UTF_8))) {
                SseParser.ParseResult result = SseParser.parse(
                        reader,
                        listener,
                        call::isCancelled,
                        config.getApiKey());
                if (call.isCancelled() || result.isCancelled()) {
                    emitCancelled(listener, terminalEmitted);
                } else if (result.getError() != null) {
                    emitError(listener, terminalEmitted, result.getError());
                } else {
                    emitComplete(listener, terminalEmitted, result.getResponse());
                }
            }
        } catch (JSONException ex) {
            if (call.isCancelled()) {
                emitCancelled(listener, terminalEmitted);
            } else {
                emitError(listener, terminalEmitted, LlmError.fromException(ex, config.getApiKey()));
            }
        } catch (IOException ex) {
            if (call.isCancelled()) {
                emitCancelled(listener, terminalEmitted);
            } else {
                emitError(listener, terminalEmitted, LlmError.fromException(ex, config.getApiKey()));
            }
        } catch (RuntimeException ex) {
            if (call.isCancelled()) {
                emitCancelled(listener, terminalEmitted);
            } else {
                emitError(listener, terminalEmitted, LlmError.fromException(ex, config.getApiKey()));
            }
        } finally {
            call.clearConnection(connection);
            disconnectQuietly(connection);
        }
    }

    private HttpURLConnection openConnection(
            String endpoint,
            String method,
            String accept,
            boolean allowGzip) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(endpoint).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(config.getConnectTimeoutMs());
        connection.setReadTimeout(config.getReadTimeoutMs());
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", config.getUserAgent());
        connection.setRequestProperty("Accept", accept);
        connection.setRequestProperty("Accept-Encoding", allowGzip ? "gzip" : "identity");
        String apiKey = config.getApiKey();
        if (!apiKey.isEmpty()) {
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
        return connection;
    }

    private static void writeJsonBody(HttpURLConnection connection, byte[] payload) throws IOException {
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        connection.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(payload);
            out.flush();
        }
    }

    private static List<LlmModelInfo> parseModelsResponse(String body) throws JSONException {
        JSONObject root = new JSONObject(body);
        JSONArray data = root.optJSONArray("data");
        if (data == null) {
            throw new JSONException("Missing 'data' array in /v1/models response");
        }
        List<LlmModelInfo> models = new ArrayList<>(data.length());
        for (int i = 0; i < data.length(); i++) {
            JSONObject item = data.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String id = JsonSupport.optNullableString(item, "id");
            if (id == null || id.trim().isEmpty()) {
                continue;
            }
            String ownedBy = JsonSupport.optNullableString(item, "owned_by");
            long created = JsonSupport.optLong(item, "created", 0L);
            models.add(new LlmModelInfo(id, ownedBy, created));
        }
        return Collections.unmodifiableList(models);
    }

    private static LlmResponse parseChatResponse(String body) throws JSONException {
        return parseChatResponseObject(new JSONObject(body));
    }

    private static LlmResponse parseChatResponseObject(JSONObject root) throws JSONException {
        String id = JsonSupport.optNullableString(root, "id");
        String model = JsonSupport.optNullableString(root, "model");
        LlmUsage usage = LlmUsage.fromJson(root.optJSONObject("usage"));

        String content = "";
        String reasoning = "";
        String finishReason = null;

        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            throw new JSONException("Missing 'choices' array in chat completion response");
        }
        JSONObject first = choices.optJSONObject(0);
        if (first != null) {
            finishReason = JsonSupport.optNullableString(first, "finish_reason");
            JSONObject message = first.optJSONObject("message");
            if (message != null) {
                String c = JsonSupport.optNullableString(message, "content");
                if (c != null) {
                    content = c;
                }
                String r = JsonSupport.optNullableString(message, "reasoning_content");
                if (r != null) {
                    reasoning = r;
                }
            }
        }
        return new LlmResponse(id, model, content, reasoning, finishReason, usage);
    }

    private static String readBoundedStream(InputStream raw, String contentEncoding, int maxBytes)
            throws IOException {
        if (raw == null) {
            return "";
        }
        InputStream stream = maybeGunzip(raw, contentEncoding);
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buf)) > 0) {
                int remaining = maxBytes - total;
                if (remaining <= 0) {
                    break;
                }
                int toWrite = Math.min(read, remaining);
                out.write(buf, 0, toWrite);
                total += toWrite;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static InputStream maybeGunzip(InputStream raw, String contentEncoding) throws IOException {
        if (contentEncoding != null && contentEncoding.toLowerCase(Locale.US).contains("gzip")) {
            return new GZIPInputStream(raw);
        }
        return raw;
    }

    private static void emitComplete(
            LlmStreamListener listener,
            AtomicBoolean terminalEmitted,
            LlmResponse response) {
        if (terminalEmitted.compareAndSet(false, true)) {
            listener.onComplete(response);
        }
    }

    private static void emitError(
            LlmStreamListener listener,
            AtomicBoolean terminalEmitted,
            LlmError error) {
        if (terminalEmitted.compareAndSet(false, true)) {
            listener.onError(error);
        }
    }

    private static void emitCancelled(LlmStreamListener listener, AtomicBoolean terminalEmitted) {
        if (terminalEmitted.compareAndSet(false, true)) {
            listener.onCancelled();
        }
    }

    private static void disconnectQuietly(HttpURLConnection connection) {
        if (connection != null) {
            try {
                connection.disconnect();
            } catch (Throwable ignored) {
                // Ignore disconnect errors on cleanup.
            }
        }
    }
}
