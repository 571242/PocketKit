package cn.xianhua.pocketkit.aichat;

import cn.xianhua.pocketkit.llm.OpenAiUrlNormalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Immutable OpenAI-compatible API endpoint profile.
 *
 * <p>Pure Java (no Android UI dependencies) so it can be unit-tested on the host JVM.
 * Never includes the raw API key in {@link #toString()}.
 */
public final class ApiProfile {

    public static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL = "gpt-4o-mini";

    public final String id;
    public final String name;
    public final String baseUrl;
    public final String apiKey;
    public final String defaultModel;
    public final List<String> models;

    public ApiProfile(
            String id,
            String name,
            String baseUrl,
            String apiKey,
            String defaultModel,
            List<String> models) {
        this.id = clean(id);
        this.name = clean(name);
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        String normDefault = clean(defaultModel);
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (!normDefault.isEmpty()) {
            merged.add(normDefault);
        }
        if (models != null) {
            for (String m : models) {
                String cleaned = clean(m);
                if (!cleaned.isEmpty()) {
                    merged.add(cleaned);
                }
            }
        }
        if (merged.isEmpty()) {
            merged.add(DEFAULT_MODEL);
        }
        this.defaultModel = normDefault.isEmpty() ? merged.iterator().next() : normDefault;
        this.models = Collections.unmodifiableList(new ArrayList<>(merged));
    }

    public ApiProfile withModels(List<String> updatedModels, String preferredDefault) {
        String nextDefault = clean(preferredDefault);
        if (nextDefault.isEmpty()) {
            nextDefault = this.defaultModel;
        }
        return new ApiProfile(id, name, baseUrl, apiKey, nextDefault, updatedModels);
    }

    /**
     * Normalizes a user-supplied OpenAI-compatible base URL via {@link OpenAiUrlNormalizer}.
     *
     * <p>Bare hosts automatically receive {@code /v1}. Invalid URLs (such as unsupported schemes
     * or URLs with embedded credentials) are returned trimmed without throwing so callers can
     * construct an {@link ApiProfile} and surface a localized message via {@link #validationError()}.
     */
    public static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        try {
            return OpenAiUrlNormalizer.normalizeBaseUrl(trimmed);
        } catch (IllegalArgumentException ignored) {
            return trimmed;
        }
    }

    /** Validates that the profile has a valid http/https base URL (without embedded credentials) and non-empty name. */
    public String validationError() {
        if (name.isEmpty()) {
            return "请填写配置名称。";
        }
        if (baseUrl.isEmpty()) {
            return "请填写 API Base URL（例如 https://api.openai.com/v1）。";
        }
        try {
            OpenAiUrlNormalizer.normalizeBaseUrl(baseUrl);
        } catch (IllegalArgumentException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("embedded credentials")) {
                return "Base URL 不可包含内嵌凭据（user:pass@），请将密钥填写到 API Key 字段。";
            }
            if (msg.contains("scheme")) {
                return "Base URL 仅支持 http:// 或 https:// 协议。";
            }
            if (msg.contains("valid host")) {
                return "Base URL 缺少有效主机名。";
            }
            return "Base URL 格式无效：" + (msg.isEmpty() ? "请检查地址格式" : msg);
        }
        return "";
    }

    public String modelsEndpoint() {
        return baseUrl + "/models";
    }

    public String chatCompletionsEndpoint() {
        return baseUrl + "/chat/completions";
    }

    /** Safe masked representation of the API key for UI display (never returns plaintext). */
    public String maskedApiKey() {
        if (apiKey.isEmpty()) {
            return "未设置（本地无鉴权端点可用）";
        }
        if (apiKey.length() <= 8) {
            return "••••••";
        }
        return apiKey.substring(0, 3) + "••••" + apiKey.substring(apiKey.length() - 4);
    }

    public static List<String> parseModelCsv(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return out;
        }
        for (String part : raw.split("[,\\n\\r]+")) {
            String item = part.trim();
            if (!item.isEmpty() && !out.contains(item)) {
                out.add(item);
            }
        }
        return out;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    @Override
    public String toString() {
        return "ApiProfile{id='" + id + "', name='" + name + "', baseUrl='" + baseUrl
                + "', defaultModel='" + defaultModel + "', hasKey=" + (!apiKey.isEmpty()) + "}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ApiProfile)) return false;
        ApiProfile that = (ApiProfile) o;
        return Objects.equals(id, that.id)
                && Objects.equals(name, that.name)
                && Objects.equals(baseUrl, that.baseUrl)
                && Objects.equals(apiKey, that.apiKey)
                && Objects.equals(defaultModel, that.defaultModel)
                && Objects.equals(models, that.models);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, baseUrl, apiKey, defaultModel, models);
    }
}
