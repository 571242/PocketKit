package cn.xianhua.pocketkit.aichat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pure-Java OpenAI-compatible HTTP client backed by bundled OkHttp 4.12.0.
 *
 * <p>Supports one-tap connectivity checks ({@code GET /models}), streaming SSE chat completions
 * ({@code POST /chat/completions}), graceful non-streaming JSON fallback, immediate cancellation,
 * and strict credential redaction so API keys are never logged or leaked into error messages.
 */
public final class OpenAiCompatClient {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]{4,}");
    private static final Pattern SK_PATTERN = Pattern.compile("\\bsk-[A-Za-z0-9_-]{8,}");

    private final OkHttpClient httpClient;

    public OpenAiCompatClient() {
        this(new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .build());
    }

    public OpenAiCompatClient(OkHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public static final class ConnectivityResult {
        public final boolean ok;
        public final int httpCode;
        public final long latencyMs;
        public final List<String> models;
        public final String summary;
        public final String error;

        public ConnectivityResult(
                boolean ok,
                int httpCode,
                long latencyMs,
                List<String> models,
                String summary,
                String error) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.latencyMs = Math.max(0L, latencyMs);
            this.models = models == null ? Collections.emptyList() : Collections.unmodifiableList(models);
            this.summary = summary == null ? "" : summary;
            this.error = error == null ? "" : error;
        }
    }

    public interface StreamListener {
        void onDelta(String delta, String fullText);

        void onComplete(String fullText, long latencyMs, boolean stopped);

        void onError(String sanitizedError, long latencyMs);
    }

    /** Handle returned by {@link #startChatStream} so the UI can cancel an active stream. */
    public static final class StreamHandle {
        private final Call call;
        private volatile boolean cancelled;

        StreamHandle(Call call) {
            this.call = call;
        }

        public void cancel() {
            cancelled = true;
            call.cancel();
        }

        public boolean isCancelled() {
            return cancelled || call.isCanceled();
        }
    }

    /** Runs a synchronous connectivity probe against {@code GET {baseUrl}/models}. */
    public ConnectivityResult testConnectivity(ApiProfile profile) {
        if (profile == null) {
            return new ConnectivityResult(false, 0, 0L, Collections.emptyList(), "", "未选择有效的 API 配置。");
        }
        String err = profile.validationError();
        if (!err.isEmpty()) {
            return new ConnectivityResult(false, 0, 0L, Collections.emptyList(), "", err);
        }
        Request.Builder rb = new Request.Builder()
                .url(profile.modelsEndpoint())
                .get()
                .header("Accept", "application/json");
        if (!profile.apiKey.isEmpty()) {
            rb.header("Authorization", "Bearer " + profile.apiKey);
        }
        long startNs = System.nanoTime();
        try (Response response = httpClient.newCall(rb.build()).execute()) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            int code = response.code();
            ResponseBody body = response.body();
            String rawBody = body == null ? "" : body.string();
            if (!response.isSuccessful()) {
                String apiErr = extractErrorMessage(rawBody);
                String detail = redactSecrets(
                        apiErr.isEmpty() ? ("HTTP " + code + " " + response.message()) : ("HTTP " + code + "：" + apiErr),
                        profile.apiKey);
                String summary = String.format(Locale.US,
                        "连通性失败\n端点：%s\nHTTP 状态：%d\n延迟：%d ms\n错误：%s",
                        profile.modelsEndpoint(), code, latencyMs, detail);
                return new ConnectivityResult(false, code, latencyMs, Collections.emptyList(), summary, detail);
            }
            List<String> models = parseModelIds(rawBody);
            StringBuilder sb = new StringBuilder();
            sb.append("连通性正常\n");
            sb.append("端点：").append(profile.modelsEndpoint()).append('\n');
            sb.append("HTTP 状态：").append(code).append('\n');
            sb.append("延迟：").append(latencyMs).append(" ms\n");
            sb.append("可用模型数：").append(models.size());
            if (!models.isEmpty()) {
                sb.append("\n示例模型：");
                int limit = Math.min(models.size(), 5);
                for (int i = 0; i < limit; i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(models.get(i));
                }
                if (models.size() > limit) {
                    sb.append(" ...");
                }
            }
            return new ConnectivityResult(true, code, latencyMs, models, sb.toString(), "");
        } catch (Exception e) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            String detail = redactSecrets(
                    e.getMessage() == null || e.getMessage().trim().isEmpty()
                            ? e.getClass().getSimpleName()
                            : e.getMessage(),
                    profile.apiKey);
            String summary = String.format(Locale.US,
                    "连通性失败\n端点：%s\n延迟：%d ms\n错误：%s",
                    profile.modelsEndpoint(), latencyMs, detail);
            return new ConnectivityResult(false, 0, latencyMs, Collections.emptyList(), summary, detail);
        }
    }

    /**
     * Builds the OpenAI-compatible {@code /chat/completions} request body JSON.
     */
    public static JSONObject buildChatPayload(
            String model,
            JSONArray messages,
            ChatParameters params,
            boolean stream) throws Exception {
        JSONObject payload = new JSONObject();
        payload.put("model", model);
        payload.put("messages", messages);
        payload.put("stream", stream);
        payload.put("temperature", params.temperature);
        payload.put("top_p", params.topP);
        if (params.maxTokens != null) {
            payload.put("max_tokens", params.maxTokens.intValue());
        }
        return payload;
    }

    /**
     * Prepares a cancellable streaming call; callers execute {@link #executeStream} on a worker thread.
     */
    public StreamHandle createChatStreamHandle(
            ApiProfile profile,
            String model,
            JSONArray messages,
            ChatParameters params) throws Exception {
        String err = profile.validationError();
        if (!err.isEmpty()) {
            throw new IllegalArgumentException(err);
        }
        String effectiveModel = (model == null || model.trim().isEmpty()) ? profile.defaultModel : model.trim();
        if (effectiveModel.isEmpty()) {
            throw new IllegalArgumentException("请先选择或填写模型名称。");
        }
        JSONObject payload = buildChatPayload(effectiveModel, messages, params, true);
        Request.Builder rb = new Request.Builder()
                .url(profile.chatCompletionsEndpoint())
                .post(RequestBody.create(payload.toString(), JSON_MEDIA))
                .header("Accept", "text/event-stream, application/json");
        if (!profile.apiKey.isEmpty()) {
            rb.header("Authorization", "Bearer " + profile.apiKey);
        }
        return new StreamHandle(httpClient.newCall(rb.build()));
    }

    /** Executes the streaming call synchronously on the caller's background thread. */
    public void executeStream(StreamHandle handle, String apiKeyForRedaction, StreamListener listener) {
        long startNs = System.nanoTime();
        StringBuilder fullText = new StringBuilder();
        try (Response response = handle.call.execute()) {
            int code = response.code();
            ResponseBody body = response.body();
            if (!response.isSuccessful()) {
                String raw = body == null ? "" : body.string();
                String apiErr = extractErrorMessage(raw);
                String msg = redactSecrets(
                        apiErr.isEmpty() ? ("HTTP " + code + " " + response.message()) : ("HTTP " + code + "：" + apiErr),
                        apiKeyForRedaction);
                listener.onError(msg, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
                return;
            }
            if (body == null) {
                listener.onError("服务端返回空响应体。", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
                return;
            }
            String contentType = response.header("Content-Type", "");
            boolean isSse = contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
            if (!isSse) {
                // Some proxies omit text/event-stream or return a single JSON completion object.
                String raw = body.string();
                if (raw.contains("data:")) {
                    for (String line : raw.split("\\r?\\n")) {
                        if (handle.isCancelled()) break;
                        SseChunk chunk = parseSseLine(line);
                        if (chunk.done) break;
                        if (!chunk.delta.isEmpty()) {
                            fullText.append(chunk.delta);
                            listener.onDelta(chunk.delta, fullText.toString());
                        }
                    }
                } else {
                    String single = extractNonStreamContent(raw);
                    if (!single.isEmpty()) {
                        fullText.append(single);
                        listener.onDelta(single, fullText.toString());
                    }
                }
                listener.onComplete(
                        fullText.toString(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs),
                        handle.isCancelled());
                return;
            }

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (handle.isCancelled()) {
                        break;
                    }
                    SseChunk chunk = parseSseLine(line);
                    if (chunk.done) {
                        break;
                    }
                    if (!chunk.delta.isEmpty()) {
                        fullText.append(chunk.delta);
                        listener.onDelta(chunk.delta, fullText.toString());
                    }
                }
            }
            listener.onComplete(
                    fullText.toString(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs),
                    handle.isCancelled());
        } catch (IOException e) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            if (handle.isCancelled()) {
                listener.onComplete(fullText.toString(), latencyMs, true);
            } else {
                String msg = redactSecrets(
                        e.getMessage() == null || e.getMessage().trim().isEmpty()
                                ? e.getClass().getSimpleName()
                                : e.getMessage(),
                        apiKeyForRedaction);
                listener.onError(msg, latencyMs);
            }
        } catch (Exception e) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            String msg = redactSecrets(
                    e.getMessage() == null || e.getMessage().trim().isEmpty()
                            ? e.getClass().getSimpleName()
                            : e.getMessage(),
                    apiKeyForRedaction);
            listener.onError(msg, latencyMs);
        }
    }

    public static final class SseChunk {
        public final String delta;
        public final boolean done;

        public SseChunk(String delta, boolean done) {
            this.delta = delta == null ? "" : delta;
            this.done = done;
        }
    }

    /** Parses a single SSE line from an OpenAI-compatible stream. */
    public static SseChunk parseSseLine(String line) {
        if (line == null) return new SseChunk("", false);
        String trimmed = line.trim();
        if (!trimmed.startsWith("data:")) {
            return new SseChunk("", false);
        }
        String data = trimmed.substring("data:".length()).trim();
        if (data.isEmpty()) {
            return new SseChunk("", false);
        }
        if ("[DONE]".equals(data)) {
            return new SseChunk("", true);
        }
        try {
            JSONObject obj = new JSONObject(data);
            JSONArray choices = obj.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                return new SseChunk("", false);
            }
            JSONObject first = choices.optJSONObject(0);
            if (first == null) return new SseChunk("", false);
            JSONObject delta = first.optJSONObject("delta");
            if (delta != null) {
                if (!delta.isNull("content")) {
                    String content = delta.optString("content", "");
                    if (!content.isEmpty()) {
                        return new SseChunk(content, false);
                    }
                }
            }
            JSONObject message = first.optJSONObject("message");
            if (message != null && !message.isNull("content")) {
                return new SseChunk(message.optString("content", ""), false);
            }
        } catch (Exception ignored) {
            // Ignore malformed keepalive or vendor-specific lines.
        }
        return new SseChunk("", false);
    }

    public static String extractNonStreamContent(String jsonBody) {
        if (jsonBody == null || jsonBody.trim().isEmpty()) return "";
        try {
            JSONObject obj = new JSONObject(jsonBody);
            JSONArray choices = obj.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return "";
            JSONObject first = choices.optJSONObject(0);
            if (first == null) return "";
            JSONObject message = first.optJSONObject("message");
            if (message != null && !message.isNull("content")) {
                return message.optString("content", "");
            }
            if (!first.isNull("text")) {
                return first.optString("text", "");
            }
        } catch (Exception ignored) {
            return "";
        }
        return "";
    }

    public static List<String> parseModelIds(String jsonBody) {
        List<String> ids = new ArrayList<>();
        if (jsonBody == null || jsonBody.trim().isEmpty()) return ids;
        try {
            JSONObject obj = new JSONObject(jsonBody);
            JSONArray data = obj.optJSONArray("data");
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    JSONObject item = data.optJSONObject(i);
                    if (item == null) continue;
                    String id = item.optString("id", "").trim();
                    if (!id.isEmpty() && !ids.contains(id)) {
                        ids.add(id);
                    }
                }
            }
        } catch (Exception ignored) {
            // Return empty list if server returned a non-standard body.
        }
        Collections.sort(ids);
        return ids;
    }

    public static String extractErrorMessage(String rawBody) {
        if (rawBody == null || rawBody.trim().isEmpty()) return "";
        try {
            JSONObject obj = new JSONObject(rawBody);
            JSONObject err = obj.optJSONObject("error");
            if (err != null) {
                String msg = err.optString("message", "").trim();
                if (!msg.isEmpty()) return msg;
            }
            String topMsg = obj.optString("message", "").trim();
            if (!topMsg.isEmpty()) return topMsg;
        } catch (Exception ignored) {
            String compact = rawBody.trim().replaceAll("\\s+", " ");
            return compact.length() > 200 ? compact.substring(0, 200) + "..." : compact;
        }
        return "";
    }

    /** Removes raw API keys and Bearer tokens from error strings before displaying to the user. */
    public static String redactSecrets(String text, String apiKey) {
        if (text == null || text.isEmpty()) return "";
        String safe = text;
        if (apiKey != null && apiKey.trim().length() >= 4) {
            safe = safe.replace(apiKey.trim(), "[REDACTED]");
        }
        safe = BEARER_PATTERN.matcher(safe).replaceAll("Bearer [REDACTED]");
        safe = SK_PATTERN.matcher(safe).replaceAll("[REDACTED]");
        return safe;
    }
}
