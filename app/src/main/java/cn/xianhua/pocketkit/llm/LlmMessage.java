package cn.xianhua.pocketkit.llm;

import java.util.Objects;
import org.json.JSONException;
import org.json.JSONObject;

/** Immutable chat message with role and text content. */
public final class LlmMessage {

    public static final String ROLE_SYSTEM = "system";
    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    private final String role;
    private final String content;

    public LlmMessage(String role, String content) {
        if (role == null || role.trim().isEmpty()) {
            throw new IllegalArgumentException("Message role must not be blank");
        }
        this.role = role.trim();
        this.content = content == null ? "" : content;
    }

    public static LlmMessage system(String content) {
        return new LlmMessage(ROLE_SYSTEM, content);
    }

    public static LlmMessage user(String content) {
        return new LlmMessage(ROLE_USER, content);
    }

    public static LlmMessage assistant(String content) {
        return new LlmMessage(ROLE_ASSISTANT, content);
    }

    public String getRole() {
        return role;
    }

    public String getContent() {
        return content;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("role", role);
        obj.put("content", content);
        return obj;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LlmMessage)) {
            return false;
        }
        LlmMessage that = (LlmMessage) other;
        return role.equals(that.role) && content.equals(that.content);
    }

    @Override
    public int hashCode() {
        return Objects.hash(role, content);
    }

    @Override
    public String toString() {
        return "LlmMessage{role='" + role + "', contentLength=" + content.length() + '}';
    }
}
