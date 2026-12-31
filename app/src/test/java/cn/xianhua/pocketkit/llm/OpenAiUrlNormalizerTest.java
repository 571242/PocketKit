package cn.xianhua.pocketkit.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

public final class OpenAiUrlNormalizerTest {

    @Test
    public void normalizesBareHostAndTrailingSlashes() {
        assertEquals(
                "https://api.openai.com/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://api.openai.com"));
        assertEquals(
                "https://api.openai.com/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://api.openai.com/"));
        assertEquals(
                "https://api.openai.com/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("  https://api.openai.com///  "));
    }

    @Test
    public void preservesExistingV1Suffix() {
        assertEquals(
                "https://api.openai.com/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://api.openai.com/v1"));
        assertEquals(
                "https://api.openai.com/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://api.openai.com/v1/"));
        assertEquals(
                "https://api.openai.com/v1/models",
                OpenAiUrlNormalizer.modelsUrl("https://api.openai.com/v1/"));
        assertEquals(
                "https://api.openai.com/v1/chat/completions",
                OpenAiUrlNormalizer.chatCompletionsUrl("https://api.openai.com/v1"));
    }

    @Test
    public void preservesCustomProxySubpathsAndPorts() {
        assertEquals(
                "https://proxy.example.com/openai/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://proxy.example.com/openai"));
        assertEquals(
                "https://proxy.example.com/openai/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://proxy.example.com/openai/"));
        assertEquals(
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1/"));
        assertEquals(
                "http://127.0.0.1:8080/v1/chat/completions",
                OpenAiUrlNormalizer.chatCompletionsUrl("http://127.0.0.1:8080"));
        assertEquals(
                "http://127.0.0.1:11434/v1/models",
                OpenAiUrlNormalizer.modelsUrl("http://127.0.0.1:11434/v1/"));
    }

    @Test
    public void stripsAccidentalEndpointSuffixes() {
        assertEquals(
                "https://api.openai.com/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://api.openai.com/v1/chat/completions"));
        assertEquals(
                "https://api.openai.com/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://api.openai.com/v1/models/"));
        assertEquals(
                "https://proxy.example.com/custom/v1",
                OpenAiUrlNormalizer.normalizeBaseUrl("https://proxy.example.com/custom/chat/completions"));
    }

    @Test
    public void rejectsInvalidUrlsAndSchemes() {
        String[] invalid = {
                null,
                "",
                "   ",
                "api.openai.com",
                "ftp://api.openai.com/v1",
                "file:///etc/passwd",
                "https://",
                "https://user:pass@api.openai.com/v1"
        };
        for (String url : invalid) {
            try {
                OpenAiUrlNormalizer.normalizeBaseUrl(url);
                fail("Expected IllegalArgumentException for URL: " + url);
            } catch (IllegalArgumentException expected) {
                // Expected
            }
        }
    }
}
