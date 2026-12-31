package cn.xianhua.pocketkit.llm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Immutable chat completion request model. */
public final class LlmRequest {

    private final String model;
    private final String systemPrompt;
    private final List<LlmMessage> messages;
    private final Double temperature;
    private final Double topP;
    private final Integer maxTokens;

    private LlmRequest(Builder builder) {
        this.model = builder.model;
        this.systemPrompt = builder.systemPrompt;
        this.messages = Collections.unmodifiableList(new ArrayList<>(builder.messages));
        this.temperature = builder.temperature;
        this.topP = builder.topP;
        this.maxTokens = builder.maxTokens;
    }

    public static Builder builder(String model) {
        return new Builder(model);
    }

    public String getModel() {
        return model;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public List<LlmMessage> getMessages() {
        return messages;
    }

    public Double getTemperature() {
        return temperature;
    }

    public Double getTopP() {
        return topP;
    }

    public Integer getMaxTokens() {
        return maxTokens;
    }

    /** Serializes this request into an OpenAI {@code /v1/chat/completions} JSON payload. */
    public JSONObject toJson(boolean stream) throws JSONException {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("stream", stream);

        JSONArray array = new JSONArray();
        if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
            array.put(LlmMessage.system(systemPrompt).toJson());
        }
        for (LlmMessage message : messages) {
            array.put(message.toJson());
        }
        body.put("messages", array);

        if (temperature != null) {
            body.put("temperature", temperature.doubleValue());
        }
        if (topP != null) {
            body.put("top_p", topP.doubleValue());
        }
        if (maxTokens != null) {
            body.put("max_tokens", maxTokens.intValue());
        }
        return body;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LlmRequest)) {
            return false;
        }
        LlmRequest that = (LlmRequest) other;
        return model.equals(that.model)
                && Objects.equals(systemPrompt, that.systemPrompt)
                && messages.equals(that.messages)
                && Objects.equals(temperature, that.temperature)
                && Objects.equals(topP, that.topP)
                && Objects.equals(maxTokens, that.maxTokens);
    }

    @Override
    public int hashCode() {
        return Objects.hash(model, systemPrompt, messages, temperature, topP, maxTokens);
    }

    @Override
    public String toString() {
        return "LlmRequest{model='" + model + "', messages=" + messages.size()
                + ", temperature=" + temperature + ", topP=" + topP
                + ", maxTokens=" + maxTokens + '}';
    }

    public static final class Builder {
        private final String model;
        private String systemPrompt;
        private final List<LlmMessage> messages = new ArrayList<>();
        private Double temperature;
        private Double topP;
        private Integer maxTokens;

        public Builder(String model) {
            if (model == null || model.trim().isEmpty()) {
                throw new IllegalArgumentException("Model ID must not be blank");
            }
            this.model = model.trim();
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder addMessage(LlmMessage message) {
            if (message == null) {
                throw new IllegalArgumentException("Message must not be null");
            }
            this.messages.add(message);
            return this;
        }

        public Builder addUserMessage(String content) {
            return addMessage(LlmMessage.user(content));
        }

        public Builder addAssistantMessage(String content) {
            return addMessage(LlmMessage.assistant(content));
        }

        public Builder messages(List<LlmMessage> messages) {
            this.messages.clear();
            if (messages != null) {
                for (LlmMessage message : messages) {
                    addMessage(message);
                }
            }
            return this;
        }

        public Builder temperature(Double temperature) {
            if (temperature != null && (!Double.isFinite(temperature) || temperature < 0.0)) {
                throw new IllegalArgumentException("Temperature must be finite and non-negative");
            }
            this.temperature = temperature;
            return this;
        }

        public Builder topP(Double topP) {
            if (topP != null && (!Double.isFinite(topP) || topP <= 0.0 || topP > 1.0)) {
                throw new IllegalArgumentException("top_p must be in (0.0, 1.0]");
            }
            this.topP = topP;
            return this;
        }

        public Builder maxTokens(Integer maxTokens) {
            if (maxTokens != null && maxTokens <= 0) {
                throw new IllegalArgumentException("max_tokens must be positive");
            }
            this.maxTokens = maxTokens;
            return this;
        }

        public LlmRequest build() {
            if (messages.isEmpty() && (systemPrompt == null || systemPrompt.trim().isEmpty())) {
                throw new IllegalArgumentException("Request must contain at least one message");
            }
            return new LlmRequest(this);
        }
    }
}
