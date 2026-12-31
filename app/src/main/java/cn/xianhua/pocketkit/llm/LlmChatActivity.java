package cn.xianhua.pocketkit.llm;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.widget.EditText;
import cn.xianhua.pocketkit.BaseToolActivity;
import java.util.ArrayList;
import java.util.List;

/**
 * Tool D06: OpenAI-compatible LLM API chat workbench.
 *
 * <p>Keeps static initializers free of Android runtime calls and native loads so
 * {@code tools/release-coverage.py} can probe {@link #supports(String)} on host JDK 17.
 */
public final class LlmChatActivity extends BaseToolActivity {
    public static boolean supports(String id) {
        return "D06".equals(id);
    }

    public static String limitation(String id) {
        return "";
    }

    private static final String PREFS_NAME = "llm_chat_prefs";
    private static final String KEY_BASE_URL = "base_url";
    private static final String KEY_API_KEY = "api_key";
    private static final String KEY_MODEL = "model";
    private static final String KEY_SYSTEM_PROMPT = "system_prompt";

    private final List<LlmChatClient.Message> history = new ArrayList<>();
    private LlmChatClient client;
    private SharedPreferences prefs;
    private EditText baseUrlField;
    private EditText apiKeyField;
    private EditText modelField;
    private EditText systemPromptField;
    private EditText promptField;

    @Override
    protected void onCreate(Bundle state) {
        if (getIntent().getStringExtra("title") == null || getIntent().getStringExtra("title").isEmpty()) {
            getIntent().putExtra("title", "AI 对话助手");
        }
        super.onCreate(state);
        client = new LlmChatClient();
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        note("连接任意 OpenAI 兼容接口（OpenAI / DeepSeek / Ollama 等），配置仅保存在本机。");

        baseUrlField = field("API Base URL", LlmChatClient.DEFAULT_BASE_URL);
        baseUrlField.setSingleLine(true);
        baseUrlField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        baseUrlField.setText(prefs.getString(KEY_BASE_URL, LlmChatClient.DEFAULT_BASE_URL));

        apiKeyField = field("API Key（仅保存在本机应用私有目录）", "sk-...");
        apiKeyField.setSingleLine(true);
        apiKeyField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiKeyField.setText(prefs.getString(KEY_API_KEY, ""));

        modelField = field("模型名称", LlmChatClient.DEFAULT_MODEL);
        modelField.setSingleLine(true);
        modelField.setText(prefs.getString(KEY_MODEL, LlmChatClient.DEFAULT_MODEL));

        systemPromptField = field("系统提示词（可选）", "你是一位简洁、准确的助手。");
        systemPromptField.setText(prefs.getString(KEY_SYSTEM_PROMPT, ""));

        promptField = field("输入消息", "输入想问的问题或代码片段…");
        promptField.setMinLines(3);

        button("发送对话", this::sendMessage);
        button("保存配置", () -> {
            saveConfig();
            show("配置已保存到本机。");
        });
        button("清空对话", () -> {
            history.clear();
            show("已清空对话上下文。");
        });
    }

    private void saveConfig() {
        prefs.edit()
                .putString(KEY_BASE_URL, textOf(baseUrlField))
                .putString(KEY_API_KEY, textOf(apiKeyField))
                .putString(KEY_MODEL, textOf(modelField))
                .putString(KEY_SYSTEM_PROMPT, textOf(systemPromptField))
                .apply();
    }

    private void sendMessage() {
        String userText = textOf(promptField);
        if (userText.isEmpty()) {
            show("请先输入消息内容。");
            return;
        }
        String baseUrl = textOf(baseUrlField);
        String apiKey = textOf(apiKeyField);
        String model = textOf(modelField);
        String systemPrompt = textOf(systemPromptField);
        saveConfig();

        List<LlmChatClient.Message> requestHistory = new ArrayList<>(history);
        requestHistory.add(new LlmChatClient.Message("user", userText));

        background(() -> {
            String reply = client.complete(baseUrl, apiKey, model, systemPrompt, requestHistory);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                history.add(new LlmChatClient.Message("user", userText));
                history.add(new LlmChatClient.Message("assistant", reply));
                promptField.setText("");
                show(formatTranscript(history));
            });
        });
    }

    private static String formatTranscript(List<LlmChatClient.Message> messages) {
        StringBuilder sb = new StringBuilder();
        for (LlmChatClient.Message msg : messages) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("user".equals(msg.role) ? "我：" : "AI：").append('\n').append(msg.content);
        }
        return sb.toString();
    }

    private static String textOf(EditText field) {
        return field == null || field.getText() == null ? "" : field.getText().toString().trim();
    }
}
