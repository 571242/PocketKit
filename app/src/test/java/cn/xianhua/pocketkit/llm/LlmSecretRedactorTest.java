package cn.xianhua.pocketkit.llm;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LlmSecretRedactorTest {

    @Test
    public void stripsSkTokensAcrossProviderFormats() {
        String openAi = "sk-1234567890abcdef123456";
        String openAiProj = "sk-proj-AbCdEf_123456-7890xyz";
        String anthropic = "sk-ant-api03-SecretAnthropicToken_9988";
        String openRouter = "sk-or-v1-0123456789abcdef0123456789abcdef";

        String log = "Request failed for keys: " + openAi + ", " + openAiProj
                + ", " + anthropic + " and " + openRouter;
        String redacted = LlmSecretRedactor.redact(log);

        assertFalse(redacted.contains(openAi));
        assertFalse(redacted.contains(openAiProj));
        assertFalse(redacted.contains(anthropic));
        assertFalse(redacted.contains(openRouter));
        assertTrue(redacted.contains(LlmSecretRedactor.REDACTED_API_KEY_PLACEHOLDER));
        assertTrue(redacted.contains("Request failed for keys:"));
    }

    @Test
    public void stripsAuthorizationBearerHeadersAndStandaloneBearerTokens() {
        String httpTrace = "POST /v1/chat/completions HTTP/1.1\n"
                + "Host: api.openai.com\n"
                + "Authorization: Bearer sk-proj-HeaderSecretToken12345\n"
                + "authorization:   bearer   eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig\n"
                + "Fallback token: Bearer custom_token_without_sk_prefix\n";

        String redacted = LlmSecretRedactor.redact(httpTrace);

        assertFalse(redacted.contains("sk-proj-HeaderSecretToken12345"));
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"));
        assertFalse(redacted.contains("custom_token_without_sk_prefix"));
        assertTrue(redacted.contains("Authorization: Bearer [REDACTED]"));
        assertTrue(redacted.contains("Host: api.openai.com"));
    }

    @Test
    public void stripsApiKeyHeadersQueryParamsJsonFieldsAndKnownSecrets() {
        String customProxyKey = "pk_custom_proxy_secret_987654";
        String diagnostic = "x-api-key: anthropic_raw_key_123\n"
                + "api-key: azure_raw_key_456\n"
                + "x-goog-api-key: AIzaSyGeminiRawKey789\n"
                + "URL: https://generativelanguage.googleapis.com/v1/models?key=AIzaSyQueryKey000&alt=json\n"
                + "Body: {\"apiKey\":\"json_secret_111\",\"api_key\":\"json_secret_222\",\"model\":\"gpt-4.1\"}\n"
                + "Custom: " + customProxyKey;

        String redacted = LlmSecretRedactor.redact(diagnostic, customProxyKey);

        assertFalse(redacted.contains("anthropic_raw_key_123"));
        assertFalse(redacted.contains("azure_raw_key_456"));
        assertFalse(redacted.contains("AIzaSyGeminiRawKey789"));
        assertFalse(redacted.contains("AIzaSyQueryKey000"));
        assertFalse(redacted.contains("json_secret_111"));
        assertFalse(redacted.contains("json_secret_222"));
        assertFalse(redacted.contains(customProxyKey));
        assertTrue(redacted.contains("&alt=json"));
        assertTrue(redacted.contains("\"model\":\"gpt-4.1\""));
    }

    @Test
    public void redactsExceptionMessagesCauseChainsAndStackTraces() {
        IOException rootCause = new IOException(
                "401 Unauthorized for Authorization: Bearer sk-root-cause-secret-7777");
        IllegalStateException wrapper = new IllegalStateException(
                "LLM connectivity test failed with key sk-wrapper-secret-8888", rootCause);

        String message = LlmSecretRedactor.redactMessage(wrapper);
        assertFalse(message.contains("sk-root-cause-secret-7777"));
        assertFalse(message.contains("sk-wrapper-secret-8888"));
        assertTrue(message.contains("IllegalStateException"));
        assertTrue(message.contains("IOException"));
        assertTrue(message.contains(LlmSecretRedactor.REDACTED_PLACEHOLDER));
        assertTrue(message.contains(LlmSecretRedactor.REDACTED_API_KEY_PLACEHOLDER));

        String trace = LlmSecretRedactor.redactStackTrace(wrapper);
        assertFalse(trace.contains("sk-root-cause-secret-7777"));
        assertFalse(trace.contains("sk-wrapper-secret-8888"));
        assertTrue(trace.contains("IllegalStateException"));
    }

    @Test
    public void handlesNullAndEmptyInputsSafely() {
        assertNull(LlmSecretRedactor.redact(null));
        assertEquals("", LlmSecretRedactor.redact(""));
        assertEquals("plain diagnostic message", LlmSecretRedactor.redact("plain diagnostic message"));
        assertEquals("", LlmSecretRedactor.redactMessage(null));
        assertEquals("", LlmSecretRedactor.redactStackTrace(null));
    }
}
