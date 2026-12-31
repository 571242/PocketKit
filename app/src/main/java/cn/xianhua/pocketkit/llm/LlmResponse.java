package cn.xianhua.pocketkit.llm;

import java.util.Objects;

/** Immutable chat completion response model. */
public final class LlmResponse {

    private final String id;
    private final String model;
    private final String content;
    private final String reasoningContent;
    private final String finishReason;
    private final LlmUsage usage;

    public LlmResponse(
            String id,
            String model,
            String content,
            String reasoningContent,
            String finishReason,
            LlmUsage usage) {
        this.id = id;
        this.model = model;
        this.content = content == null ? "" : content;
        this.reasoningContent = reasoningContent == null ? "" : reasoningContent;
        this.finishReason = finishReason;
        this.usage = usage;
    }

    public String getId() {
        return id;
    }

    public String getModel() {
        return model;
    }

    public String getContent() {
        return content;
    }

    public String getReasoningContent() {
        return reasoningContent;
    }

    public String getFinishReason() {
        return finishReason;
    }

    public LlmUsage getUsage() {
        return usage;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LlmResponse)) {
            return false;
        }
        LlmResponse that = (LlmResponse) other;
        return Objects.equals(id, that.id)
                && Objects.equals(model, that.model)
                && content.equals(that.content)
                && reasoningContent.equals(that.reasoningContent)
                && Objects.equals(finishReason, that.finishReason)
                && Objects.equals(usage, that.usage);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, model, content, reasoningContent, finishReason, usage);
    }

    @Override
    public String toString() {
        return "LlmResponse{id='" + id + "', model='" + model
                + "', contentLength=" + content.length()
                + ", reasoningLength=" + reasoningContent.length()
                + ", finishReason='" + finishReason
                + "', usage=" + usage + '}';
    }
}
