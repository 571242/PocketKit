package cn.xianhua.pocketkit.llm;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redacts LLM API keys and authorization credentials from logs, exceptions,
 * HTTP traces, and diagnostic messages.
 *
 * <p>Strips {@code sk-*} tokens, {@code Authorization: Bearer ...} headers, standalone
 * {@code Bearer ...} tokens, common API-key headers/query parameters/JSON fields, and
 * any caller-supplied known secret literals.
 */
public final class LlmSecretRedactor {

    public static final String REDACTED_PLACEHOLDER = "[REDACTED]";
    public static final String REDACTED_API_KEY_PLACEHOLDER = "[REDACTED_API_KEY]";

    // Authorization: Bearer <token> (case-insensitive header and scheme)
    private static final Pattern AUTH_BEARER_HEADER = Pattern.compile(
            "(?i)(authorization\\s*[:=]\\s*bearer\\s+)([^\\s\"',;\\r\\n\\]\\)}]+)");

    // Standalone Bearer <token> (e.g., in exception messages or header values)
    private static final Pattern STANDALONE_BEARER = Pattern.compile(
            "(?i)(\\bbearer\\s+)(?!\\[REDACTED\\])([^\\s\"',;\\r\\n\\]\\)}]+)");

    // Common API key headers: x-api-key, api-key, x-goog-api-key
    private static final Pattern API_KEY_HEADER = Pattern.compile(
            "(?i)((?:x-api-key|api-key|x-goog-api-key)\\s*[:=]\\s*)(?!\\[REDACTED\\])([^\\s\"',;\\r\\n\\]\\)}]+)");

    // sk-* tokens (OpenAI sk-..., sk-proj-..., sk-svcacct-..., Anthropic sk-ant-..., OpenRouter sk-or-v1-..., etc.)
    private static final Pattern SK_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9_])sk-[A-Za-z0-9._-]{4,}");

    // Query parameters such as ?key=... or &api_key=...
    private static final Pattern QUERY_API_KEY = Pattern.compile(
            "(?i)([?&](?:api_?key|key)=)(?!\\[REDACTED\\])([^&#\\s\"'\\r\\n]+)");

    // JSON fields such as "apiKey": "...", "api_key": "...", "authorization": "..."
    private static final Pattern JSON_SECRET_FIELD = Pattern.compile(
            "(?i)(\"(?:api_?key|authorization)\"\\s*:\\s*\")(?!\\[REDACTED\\])([^\"]+)(\")");

    private LlmSecretRedactor() {
    }

    /**
     * Redacts API keys and authorization tokens from {@code input}.
     * Returns {@code null} if {@code input} is {@code null}.
     */
    public static String redact(String input) {
        return redact(input, Collections.emptyList());
    }

    /**
     * Redacts any explicit {@code knownSecrets} as well as standard LLM API key and
     * Bearer authorization patterns from {@code input}.
     */
    public static String redact(String input, String... knownSecrets) {
        if (knownSecrets == null || knownSecrets.length == 0) {
            return redact(input, Collections.emptyList());
        }
        return redact(input, Arrays.asList(knownSecrets));
    }

    /**
     * Redacts any explicit {@code knownSecrets} as well as standard LLM API key and
     * Bearer authorization patterns from {@code input}.
     */
    public static String redact(String input, Collection<String> knownSecrets) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String sanitized = input;
        if (knownSecrets != null && !knownSecrets.isEmpty()) {
            List<String> sorted = new ArrayList<>();
            for (String secret : knownSecrets) {
                if (secret != null && !secret.trim().isEmpty()) {
                    sorted.add(secret);
                }
            }
            sorted.sort(Comparator.comparingInt(String::length).reversed());
            for (String secret : sorted) {
                if (sanitized.contains(secret)) {
                    sanitized = sanitized.replace(secret, REDACTED_PLACEHOLDER);
                }
            }
        }

        sanitized = replaceGroupOnePrefix(AUTH_BEARER_HEADER, sanitized, REDACTED_PLACEHOLDER);
        sanitized = replaceGroupOnePrefix(STANDALONE_BEARER, sanitized, REDACTED_PLACEHOLDER);
        sanitized = replaceGroupOnePrefix(API_KEY_HEADER, sanitized, REDACTED_PLACEHOLDER);
        sanitized = replaceGroupOnePrefix(QUERY_API_KEY, sanitized, REDACTED_PLACEHOLDER);
        sanitized = replaceJsonField(JSON_SECRET_FIELD, sanitized, REDACTED_PLACEHOLDER);
        sanitized = SK_TOKEN.matcher(sanitized).replaceAll(Matcher.quoteReplacement(REDACTED_API_KEY_PLACEHOLDER));
        return sanitized;
    }

    /**
     * Formats a redacted diagnostic summary for {@code throwable} and its cause chain.
     */
    public static String redactMessage(Throwable throwable, String... knownSecrets) {
        if (throwable == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        boolean first = true;
        while (current != null && visited.add(current)) {
            if (!first) {
                sb.append(" -> ");
            }
            first = false;
            sb.append(current.getClass().getSimpleName());
            String msg = current.getMessage();
            if (msg != null && !msg.isEmpty()) {
                sb.append(": ").append(redact(msg, knownSecrets));
            }
            current = current.getCause();
        }
        return sb.toString();
    }

    /**
     * Captures and redacts the full stack trace of {@code throwable}.
     */
    public static String redactStackTrace(Throwable throwable, String... knownSecrets) {
        if (throwable == null) {
            return "";
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        throwable.printStackTrace(pw);
        pw.flush();
        return redact(sw.toString(), knownSecrets);
    }

    private static String replaceGroupOnePrefix(Pattern pattern, String input, String replacement) {
        Matcher matcher = pattern.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(1) + replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String replaceJsonField(Pattern pattern, String input, String replacement) {
        Matcher matcher = pattern.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(
                    sb,
                    Matcher.quoteReplacement(matcher.group(1) + replacement + matcher.group(3)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
