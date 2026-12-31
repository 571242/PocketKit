package cn.xianhua.pocketkit.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Pure JVM unit tests for D06 LLM chat client helpers and activity static probes. */
public final class LlmChatClientTest {

    @Test
    public void activitySupportsOnlyD06WithoutAndroidRuntime() {
        assertTrue(LlmChatActivity.supports("D06"));
        assertFalse(LlmChatActivity.supports("D05"));
        assertFalse(LlmChatActivity.supports(null));
        assertEquals("", LlmChatActivity.limitation("D06"));
    }

    @Test
    public void resolveEndpointNormalizesBaseAndFullUrls() {
        assertEquals("https://api.openai.com/v1/chat/completions", LlmChatClient.resolveEndpoint(""));
        assertEquals("https://api.openai.com/v1/chat/completions", LlmChatClient.resolveEndpoint("https://api.openai.com/v1/"));
        assertEquals("https://example.com/v1/chat/completions",
                LlmChatClient.resolveEndpoint("https://example.com/v1/chat/completions/"));
    }

    @Test
    public void buildRequestJsonIncludesSystemPromptAndHistory() throws Exception {
        String raw = LlmChatClient.buildRequestJson(
                "deepseek-chat",
                "Be concise.",
                Arrays.asList(
                        new LlmChatClient.Message("user", "Hello"),
                        new LlmChatClient.Message("assistant", "Hi!"),
                        new LlmChatClient.Message("user", "Summarize")));
        JSONObject obj = new JSONObject(raw);
        assertEquals("deepseek-chat", obj.getString("model"));
        JSONArray messages = obj.getJSONArray("messages");
        assertEquals(4, messages.length());
        assertEquals("system", messages.getJSONObject(0).getString("role"));
        assertEquals("Be concise.", messages.getJSONObject(0).getString("content"));
        assertEquals("user", messages.getJSONObject(1).getString("role"));
        assertEquals("Hello", messages.getJSONObject(1).getString("content"));
        assertEquals("assistant", messages.getJSONObject(2).getString("role"));
        assertEquals("Summarize", messages.getJSONObject(3).getString("content"));
    }

    @Test
    public void buildRequestJsonDefaultsModelAndSkipsBlankSystemPrompt() throws Exception {
        String raw = LlmChatClient.buildRequestJson(
                "  ",
                "  ",
                Collections.singletonList(new LlmChatClient.Message("user", "Ping")));
        JSONObject obj = new JSONObject(raw);
        assertEquals(LlmChatClient.DEFAULT_MODEL, obj.getString("model"));
        JSONArray messages = obj.getJSONArray("messages");
        assertEquals(1, messages.length());
        assertEquals("Ping", messages.getJSONObject(0).getString("content"));
    }

    @Test
    public void parseAssistantReplyExtractsContentOrReportsErrors() throws Exception {
        String ok = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"  Hello world!  \"}}]}";
        assertEquals("Hello world!", LlmChatClient.parseAssistantReply(ok));

        String err = "{\"error\":{\"message\":\"Invalid API key\"}}";
        try {
            LlmChatClient.parseAssistantReply(err);
            fail("Expected IOException for error payload");
        } catch (IOException expected) {
            assertEquals("Invalid API key", expected.getMessage());
        }

        assertEquals("HTTP 401: Invalid API key", LlmChatClient.extractHttpError(401, err));
        assertEquals("HTTP 502", LlmChatClient.extractHttpError(502, ""));
    }
}
