package cn.xianhua.pocketkit.llm;

import java.util.Objects;
import org.json.JSONObject;

/** Immutable token usage statistics returned by OpenAI-compatible endpoints. */
public final class LlmUsage {

    private final int promptTokens;
    private final int completionTokens;
    private final int totalTokens;

    public LlmUsage(int promptTokens, int completionTokens, int totalTokens) {
        this.promptTokens = Math.max(0, promptTokens);
        this.completionTokens = Math.max(0, completionTokens);
        this.totalTokens = Math.max(0, totalTokens);
    }

    public static LlmUsage fromJson(JSONObject json) {
        if (json == null) {
            return null;
        }
        int prompt = JsonSupport.optInt(json, "prompt_tokens", 0);
        int completion = JsonSupport.optInt(json, "completion_tokens", 0);
        int total = JsonSupport.optInt(json, "total_tokens", prompt + completion);
        return new LlmUsage(prompt, completion, total);
    }

    public int getPromptTokens() {
        return promptTokens;
    }

    public int getCompletionTokens() {
        return completionTokens;
    }

    public int getTotalTokens() {
        return totalTokens;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LlmUsage)) {
            return false;
        }
        LlmUsage that = (LlmUsage) other;
        return promptTokens == that.promptTokens
                && completionTokens == that.completionTokens
                && totalTokens == that.totalTokens;
    }

    @Override
    public int hashCode() {
        return Objects.hash(promptTokens, completionTokens, totalTokens);
    }

    @Override
    public String toString() {
        return "LlmUsage{promptTokens=" + promptTokens
                + ", completionTokens=" + completionTokens
                + ", totalTokens=" + totalTokens + '}';
    }
}
