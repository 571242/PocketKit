package cn.xianhua.pocketkit.aichat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Multi-turn chat message model and in-memory session state manager.
 */
public final class ChatMessage {

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    public final String role;
    public final String content;
    public final long timestampMs;
    public final long latencyMs;
    public final boolean stopped;
    public final boolean error;

    public ChatMessage(
            String role,
            String content,
            long timestampMs,
            long latencyMs,
            boolean stopped,
            boolean error) {
        this.role = role == null ? ROLE_ASSISTANT : role;
        this.content = content == null ? "" : content;
        this.timestampMs = timestampMs;
        this.latencyMs = Math.max(0L, latencyMs);
        this.stopped = stopped;
        this.error = error;
    }

    public boolean isUser() {
        return ROLE_USER.equals(role);
    }

    public boolean isAssistant() {
        return ROLE_ASSISTANT.equals(role);
    }

    /** Stateful multi-turn conversation transcript with regenerate and OpenAI payload building. */
    public static final class ChatSession {
        private final List<ChatMessage> messages = new ArrayList<>();

        public synchronized List<ChatMessage> snapshot() {
            return Collections.unmodifiableList(new ArrayList<>(messages));
        }

        public synchronized boolean isEmpty() {
            return messages.isEmpty();
        }

        public synchronized int size() {
            return messages.size();
        }

        public synchronized ChatMessage addUserMessage(String prompt) {
            String trimmed = prompt == null ? "" : prompt.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("请输入消息内容。");
            }
            ChatMessage msg = new ChatMessage(ROLE_USER, trimmed, System.currentTimeMillis(), 0L, false, false);
            messages.add(msg);
            return msg;
        }

        public synchronized int beginAssistantReply() {
            ChatMessage placeholder = new ChatMessage(ROLE_ASSISTANT, "", System.currentTimeMillis(), 0L, false, false);
            messages.add(placeholder);
            return messages.size() - 1;
        }

        public synchronized ChatMessage updateAssistantReply(
                int index, String content, long latencyMs, boolean stopped, boolean error) {
            if (index < 0 || index >= messages.size()) {
                return null;
            }
            ChatMessage prev = messages.get(index);
            ChatMessage updated = new ChatMessage(
                    ROLE_ASSISTANT,
                    content == null ? "" : content,
                    prev.timestampMs,
                    latencyMs,
                    stopped,
                    error);
            messages.set(index, updated);
            return updated;
        }

        /**
         * Prepares the session to regenerate the last assistant reply.
         *
         * @return {@code true} if there is a user turn ready to re-run; {@code false} if no user turn exists.
         */
        public synchronized boolean prepareRegenerate() {
            if (messages.isEmpty()) {
                return false;
            }
            // Drop trailing assistant turn(s) so the last message is the user prompt to regenerate for.
            while (!messages.isEmpty() && messages.get(messages.size() - 1).isAssistant()) {
                messages.remove(messages.size() - 1);
            }
            return !messages.isEmpty() && messages.get(messages.size() - 1).isUser();
        }

        public synchronized String latestAssistantText() {
            for (int i = messages.size() - 1; i >= 0; i--) {
                ChatMessage m = messages.get(i);
                if (m.isAssistant() && !m.content.trim().isEmpty()) {
                    return m.content;
                }
            }
            return "";
        }

        public synchronized void clear() {
            messages.clear();
        }

        /**
         * Builds the OpenAI {@code messages} array including optional system prompt and all
         * completed non-error turns up to {@code excludeIndex} (pass {@code -1} to include all).
         */
        public synchronized JSONArray toOpenAiMessages(String systemPrompt, int excludeIndex) throws JSONException {
            JSONArray array = new JSONArray();
            if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
                array.put(new JSONObject()
                        .put("role", "system")
                        .put("content", systemPrompt.trim()));
            }
            for (int i = 0; i < messages.size(); i++) {
                if (i == excludeIndex) continue;
                ChatMessage m = messages.get(i);
                if (m.error) continue;
                if (m.isAssistant() && m.content.isEmpty()) continue;
                array.put(new JSONObject()
                        .put("role", m.role)
                        .put("content", m.content));
            }
            return array;
        }
    }
}
