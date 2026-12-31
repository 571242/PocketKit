package cn.xianhua.pocketkit.llm;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Pure Java 17 OpenAI-compatible chat completions client and payload helpers. */
public final class LlmChatClient {
    public static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL = "gpt-4o-mini";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    public static final class Message {
        public final String role;
        public final String content;

        public Message(String role, String content) {
            this.role = role == null ? "" : role;
            this.content = content == null ? "" : content;
        }
    }

    private final OkHttpClient httpClient;

    public LlmChatClient() {
        this(new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build());
    }

    public LlmChatClient(OkHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    /** Normalizes a base URL or full completions endpoint into a /chat/completions URL. */
    public static String resolveEndpoint(String rawBaseUrl) {
        String trimmed = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        if (trimmed.isEmpty()) {
            trimmed = DEFAULT_BASE_URL;
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed;
        }
        return trimmed + "/chat/completions";
    }

    /** Builds the OpenAI-compatible chat completions JSON request body. */
    public static String buildRequestJson(String model, String systemPrompt, List<Message> history) throws JSONException {
        String cleanModel = model == null ? "" : model.trim();
        if (cleanModel.isEmpty()) {
            cleanModel = DEFAULT_MODEL;
        }
        JSONObject payload = new JSONObject();
        payload.put("model", cleanModel);
        JSONArray messages = new JSONArray();
        if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
            messages.put(new JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt.trim()));
        }
        if (history != null) {
            for (Message msg : history) {
                if (msg == null || msg.content.trim().isEmpty()) continue;
                messages.put(new JSONObject()
                        .put("role", msg.role)
                        .put("content", msg.content));
            }
        }
        payload.put("messages", messages);
        return payload.toString();
    }

    /** Extracts the assistant reply text from a chat completions JSON response. */
    public static String parseAssistantReply(String responseJson) throws JSONException, IOException {
        if (responseJson == null || responseJson.trim().isEmpty()) {
            throw new IOException("接口返回了空响应");
        }
        JSONObject root = new JSONObject(responseJson);
        if (root.has("error") && !root.isNull("error")) {
            Object errObj = root.get("error");
            if (errObj instanceof JSONObject) {
                String msg = ((JSONObject) errObj).optString("message", errObj.toString());
                throw new IOException(msg);
            }
            throw new IOException(String.valueOf(errObj));
        }
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            throw new IOException("响应中缺少 choices 字段");
        }
        JSONObject first = choices.getJSONObject(0);
        JSONObject message = first.optJSONObject("message");
        if (message == null) {
            throw new IOException("响应中缺少 message 字段");
        }
        String content = message.optString("content", "").trim();
        if (content.isEmpty()) {
            throw new IOException("模型返回了空内容");
        }
        return content;
    }

    /** Formats a human-readable error message from a non-2xx HTTP response body. */
    public static String extractHttpError(int code, String responseBody) {
        if (responseBody != null && !responseBody.trim().isEmpty()) {
            try {
                JSONObject root = new JSONObject(responseBody);
                JSONObject err = root.optJSONObject("error");
                if (err != null && !err.optString("message", "").trim().isEmpty()) {
                    return "HTTP " + code + ": " + err.optString("message").trim();
                }
            } catch (JSONException ignored) {
                // Fall back to raw snippet below.
            }
            String snippet = responseBody.trim();
            if (snippet.length() > 240) {
                snippet = snippet.substring(0, 240) + "…";
            }
            return "HTTP " + code + ": " + snippet;
        }
        return "HTTP " + code;
    }

    /** Sends a synchronous OpenAI-compatible chat completion request. */
    public String complete(String baseUrl, String apiKey, String model, String systemPrompt, List<Message> history)
            throws IOException, JSONException {
        String endpoint = resolveEndpoint(baseUrl);
        String bodyJson = buildRequestJson(model, systemPrompt, history);
        Request.Builder builder = new Request.Builder()
                .url(endpoint)
                .header("Accept", "application/json")
                .post(RequestBody.create(bodyJson, JSON_MEDIA_TYPE));
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey.trim());
        }
        try (Response response = httpClient.newCall(builder.build()).execute()) {
            ResponseBody body = response.body();
            String raw = body == null ? "" : body.string();
            if (!response.isSuccessful()) {
                throw new IOException(extractHttpError(response.code(), raw));
            }
            return parseAssistantReply(raw);
        }
    }
}
