package cn.xianhua.pocketkit.llm;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Typed error model classifying HTTP status codes and transport failures while ensuring API keys
 * and {@code Authorization} headers never leak into error messages.
 */
public final class LlmError {

    public enum Kind {
        UNAUTHORIZED,
        FORBIDDEN,
        RATE_LIMITED,
        CLIENT_ERROR,
        SERVER_ERROR,
        TIMEOUT,
        DNS_FAILURE,
        SSL_ERROR,
        NETWORK_ERROR,
        INVALID_URL,
        PARSE_ERROR,
        CANCELLED
    }

    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[^\\s,;\"']+");
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile("(?i)Authorization\\s*:\\s*[^\\r\\n]+");
    private static final int MAX_MESSAGE_LENGTH = 512;

    private final Kind kind;
    private final int httpStatus;
    private final String providerCode;
    private final String message;
    private final Integer retryAfterSeconds;

    public LlmError(
            Kind kind,
            int httpStatus,
            String providerCode,
            String message,
            Integer retryAfterSeconds) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.httpStatus = Math.max(0, httpStatus);
        this.providerCode = providerCode;
        this.message = message == null ? "" : message;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public Kind getKind() {
        return kind;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public String getProviderCode() {
        return providerCode;
    }

    public String getMessage() {
        return message;
    }

    public Integer getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    public static Kind classifyHttpStatus(int statusCode) {
        if (statusCode == 401) {
            return Kind.UNAUTHORIZED;
        }
        if (statusCode == 403) {
            return Kind.FORBIDDEN;
        }
        if (statusCode == 429) {
            return Kind.RATE_LIMITED;
        }
        if (statusCode >= 400 && statusCode < 500) {
            return Kind.CLIENT_ERROR;
        }
        if (statusCode >= 500 && statusCode < 600) {
            return Kind.SERVER_ERROR;
        }
        return Kind.NETWORK_ERROR;
    }

    public static LlmError fromHttpStatus(
            int statusCode,
            String rawErrorBody,
            String retryAfterHeader,
            String apiKey) {
        Kind kind = classifyHttpStatus(statusCode);
        String providerCode = null;
        String detail = null;

        if (rawErrorBody != null && !rawErrorBody.trim().isEmpty()) {
            String trimmed = rawErrorBody.trim();
            try {
                JSONObject root = new JSONObject(trimmed);
                JSONObject err = root.optJSONObject("error");
                if (err != null) {
                    detail = JsonSupport.optNullableString(err, "message");
                    providerCode = JsonSupport.optNullableString(err, "code");
                    if (providerCode == null) {
                        providerCode = JsonSupport.optNullableString(err, "type");
                    }
                } else {
                    detail = JsonSupport.optNullableString(root, "message");
                }
            } catch (JSONException ignored) {
                detail = trimmed;
            }
        }

        if (detail == null || detail.trim().isEmpty()) {
            detail = "HTTP " + statusCode;
        } else {
            detail = "HTTP " + statusCode + ": " + detail.trim();
        }

        Integer retryAfter = parseRetryAfterSeconds(retryAfterHeader);
        return new LlmError(
                kind,
                statusCode,
                sanitize(providerCode, apiKey),
                truncate(sanitize(detail, apiKey)),
                retryAfter);
    }

    public static LlmError fromProviderErrorJson(JSONObject errorObj, int httpStatus, String apiKey) {
        String detail = JsonSupport.optNullableString(errorObj, "message");
        String code = JsonSupport.optNullableString(errorObj, "code");
        if (code == null) {
            code = JsonSupport.optNullableString(errorObj, "type");
        }
        Kind kind = httpStatus >= 400 ? classifyHttpStatus(httpStatus) : Kind.SERVER_ERROR;
        String msg = detail == null || detail.trim().isEmpty() ? "Provider returned an error" : detail.trim();
        return new LlmError(kind, httpStatus, sanitize(code, apiKey), truncate(sanitize(msg, apiKey)), null);
    }

    public static LlmError fromException(Throwable ex, String apiKey) {
        if (ex instanceof SocketTimeoutException) {
            return new LlmError(
                    Kind.TIMEOUT,
                    0,
                    null,
                    truncate(sanitize("Request timed out: " + safeExMessage(ex), apiKey)),
                    null);
        }
        if (ex instanceof UnknownHostException) {
            return new LlmError(
                    Kind.DNS_FAILURE,
                    0,
                    null,
                    truncate(sanitize("Unable to resolve host: " + safeExMessage(ex), apiKey)),
                    null);
        }
        if (ex instanceof SSLException) {
            return new LlmError(
                    Kind.SSL_ERROR,
                    0,
                    null,
                    truncate(sanitize("TLS/SSL handshake failed: " + safeExMessage(ex), apiKey)),
                    null);
        }
        if (ex instanceof MalformedURLException || ex instanceof IllegalArgumentException) {
            return new LlmError(
                    Kind.INVALID_URL,
                    0,
                    null,
                    truncate(sanitize("Invalid URL: " + safeExMessage(ex), apiKey)),
                    null);
        }
        if (ex instanceof JSONException) {
            return new LlmError(
                    Kind.PARSE_ERROR,
                    0,
                    null,
                    truncate(sanitize("Failed to parse JSON response: " + safeExMessage(ex), apiKey)),
                    null);
        }
        if (ex instanceof IOException) {
            return new LlmError(
                    Kind.NETWORK_ERROR,
                    0,
                    null,
                    truncate(sanitize("Network error: " + safeExMessage(ex), apiKey)),
                    null);
        }
        return new LlmError(
                Kind.NETWORK_ERROR,
                0,
                null,
                truncate(sanitize("Unexpected error: " + safeExMessage(ex), apiKey)),
                null);
    }

    public static LlmError parseError(String detail, String apiKey) {
        String msg = detail == null || detail.trim().isEmpty() ? "Invalid response format" : detail.trim();
        return new LlmError(Kind.PARSE_ERROR, 0, null, truncate(sanitize(msg, apiKey)), null);
    }

    public static LlmError cancelled() {
        return new LlmError(Kind.CANCELLED, 0, null, "Request cancelled", null);
    }

    /** Strips any API key occurrences and Authorization/Bearer tokens from text. */
    public static String sanitize(String text, String apiKey) {
        if (text == null) {
            return null;
        }
        String result = text;
        if (apiKey != null && !apiKey.isEmpty()) {
            result = result.replace(apiKey, "[REDACTED]");
            String trimmedKey = apiKey.trim();
            if (!trimmedKey.isEmpty() && !trimmedKey.equals(apiKey)) {
                result = result.replace(trimmedKey, "[REDACTED]");
            }
        }
        result = AUTH_HEADER_PATTERN.matcher(result).replaceAll("Authorization: [REDACTED]");
        result = BEARER_PATTERN.matcher(result).replaceAll("Bearer [REDACTED]");
        return result;
    }

    private static Integer parseRetryAfterSeconds(String header) {
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            int seconds = Integer.parseInt(trimmed);
            return seconds >= 0 ? seconds : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String safeExMessage(Throwable ex) {
        String msg = ex == null ? null : ex.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return ex == null ? "unknown" : ex.getClass().getSimpleName();
        }
        return msg.trim();
    }

    private static String truncate(String text) {
        if (text == null || text.length() <= MAX_MESSAGE_LENGTH) {
            return text;
        }
        return text.substring(0, MAX_MESSAGE_LENGTH) + "...";
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LlmError)) {
            return false;
        }
        LlmError that = (LlmError) other;
        return kind == that.kind
                && httpStatus == that.httpStatus
                && Objects.equals(providerCode, that.providerCode)
                && message.equals(that.message)
                && Objects.equals(retryAfterSeconds, that.retryAfterSeconds);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, httpStatus, providerCode, message, retryAfterSeconds);
    }

    @Override
    public String toString() {
        return "LlmError{kind=" + kind
                + ", httpStatus=" + httpStatus
                + ", providerCode='" + providerCode
                + "', message='" + message
                + "', retryAfterSeconds=" + retryAfterSeconds + '}';
    }
}
