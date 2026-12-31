package cn.xianhua.pocketkit.llm;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Normalizes user-supplied OpenAI-compatible base URLs into canonical endpoint URLs.
 *
 * <p>Examples:
 * <ul>
 *   <li>{@code https://api.openai.com} -> {@code https://api.openai.com/v1}</li>
 *   <li>{@code https://api.openai.com/} -> {@code https://api.openai.com/v1}</li>
 *   <li>{@code https://api.openai.com/v1/} -> {@code https://api.openai.com/v1}</li>
 *   <li>{@code https://proxy.example.com/openai} -> {@code https://proxy.example.com/openai/v1}</li>
 *   <li>{@code https://proxy.example.com/compatible-mode/v1/} -> {@code https://proxy.example.com/compatible-mode/v1}</li>
 * </ul>
 */
public final class OpenAiUrlNormalizer {

    private static final String SUFFIX_CHAT_COMPLETIONS = "/chat/completions";
    private static final String SUFFIX_MODELS = "/models";
    private static final String SUFFIX_V1 = "/v1";

    private OpenAiUrlNormalizer() {
    }

    /**
     * Normalizes a user-supplied base URL to end with {@code /v1} and have no trailing slash.
     *
     * @throws IllegalArgumentException if the URL is null, blank, malformed, lacks a host, or uses
     *                                  a scheme other than {@code http} or {@code https}.
     */
    public static String normalizeBaseUrl(String rawBaseUrl) {
        if (rawBaseUrl == null) {
            throw new IllegalArgumentException("Base URL must not be null");
        }
        String trimmed = rawBaseUrl.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Base URL must not be empty");
        }

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Invalid base URL syntax", ex);
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("Base URL must include http:// or https:// scheme");
        }
        String normalizedScheme = scheme.toLowerCase(Locale.US);
        if (!"http".equals(normalizedScheme) && !"https".equals(normalizedScheme)) {
            throw new IllegalArgumentException("Unsupported URL scheme: " + normalizedScheme);
        }

        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("Base URL must include a valid host");
        }

        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Base URL must not include embedded credentials");
        }

        String path = uri.getRawPath();
        if (path == null) {
            path = "";
        }
        path = stripTrailingSlashes(path);

        if (endsWithPathSegmentIgnoreCase(path, SUFFIX_CHAT_COMPLETIONS)) {
            path = stripTrailingSlashes(path.substring(0, path.length() - SUFFIX_CHAT_COMPLETIONS.length()));
        } else if (endsWithPathSegmentIgnoreCase(path, SUFFIX_MODELS)) {
            path = stripTrailingSlashes(path.substring(0, path.length() - SUFFIX_MODELS.length()));
        }

        if (!endsWithPathSegmentIgnoreCase(path, SUFFIX_V1)) {
            path = path + SUFFIX_V1;
        }

        StringBuilder out = new StringBuilder();
        out.append(normalizedScheme).append("://").append(host);
        if (uri.getPort() != -1) {
            out.append(':').append(uri.getPort());
        }
        out.append(path);
        return out.toString();
    }

    /** Returns the normalized {@code /v1/models} endpoint URL. */
    public static String modelsUrl(String rawBaseUrl) {
        return normalizeBaseUrl(rawBaseUrl) + SUFFIX_MODELS;
    }

    /** Returns the normalized {@code /v1/chat/completions} endpoint URL. */
    public static String chatCompletionsUrl(String rawBaseUrl) {
        return normalizeBaseUrl(rawBaseUrl) + SUFFIX_CHAT_COMPLETIONS;
    }

    private static String stripTrailingSlashes(String path) {
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }

    private static boolean endsWithPathSegmentIgnoreCase(String path, String suffix) {
        int pathLen = path.length();
        int suffixLen = suffix.length();
        if (pathLen < suffixLen) {
            return false;
        }
        return path.regionMatches(true, pathLen - suffixLen, suffix, 0, suffixLen);
    }
}
