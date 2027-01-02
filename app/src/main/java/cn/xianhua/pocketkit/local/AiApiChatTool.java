package cn.xianhua.pocketkit.local;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Html;
import android.text.InputType;
import android.text.Spanned;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import cn.xianhua.pocketkit.LocalToolsActivity;
import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.aichat.ApiChatMarkdown;
import cn.xianhua.pocketkit.aichat.ApiProfile;
import cn.xianhua.pocketkit.aichat.ApiProfileStore;
import cn.xianhua.pocketkit.aichat.ChatMessage;
import cn.xianhua.pocketkit.aichat.ChatParameters;
import cn.xianhua.pocketkit.aichat.OpenAiCompatClient;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * D05 AI 对话与 API 测试（内嵌于 {@link LocalToolsActivity} 的 {@link LocalTool} 实现）。
 *
 * <p>特性：
 * <ul>
 *   <li>无新增 Activity / AndroidManifest 条目，复用 {@link cn.xianhua.pocketkit.BaseToolActivity} 表单壳与 {@link ToolUi}；</li>
 *   <li>OpenAI 兼容配置档案管理（API Key 经 AndroidKeyStore AES/GCM 故障关闭式加密存储）、模型选择与一键连通性测试；</li>
 *   <li>可折叠参数面板（temperature、top_p、max_tokens、system prompt、内置预设与 CommonMark 渲染开关）；</li>
 *   <li>多轮流式 SSE 对话（支持发送/停止、单条与末条复制、重新生成、清空对话）；</li>
 *   <li>工具活跃期间动态启用 {@code FLAG_SECURE} 与自动填充抑制，绝不记录明文密钥。</li>
 * </ul>
 */
public final class AiApiChatTool implements LocalTool {

    public static final String TOOL_ID = "D05";

    private static final int COLOR_DANGER = 0xFFB3261E;
    private static final int COLOR_OUTLINE_SUBTLE = 0x338091AF;
    private static final int COLOR_USER_TINT = 0x1A2264DC;
    private static final int COLOR_ERROR_TINT_LIGHT = 0x1AB3261E;
    private static final int COLOR_ERROR_TINT_DARK = 0x1AF2B8B5;

    private LocalToolsActivity hostRef;
    private ApiProfileStore profileStore;
    private OpenAiCompatClient client;
    private ExecutorService networkExecutor;
    private final ChatMessage.ChatSession session = new ChatMessage.ChatSession();
    private final AtomicReference<OpenAiCompatClient.StreamHandle> activeStream = new AtomicReference<>();
    private AlertDialog activeDialog;
    private volatile boolean released;

    private final List<ApiProfile> profiles = new ArrayList<>();
    private final List<String> currentModels = new ArrayList<>();

    private Spinner profileSpinner;
    private TextView profileSummaryView;
    private Spinner modelSpinner;
    private EditText customModelField;
    private EditText tempField;
    private EditText topPField;
    private EditText maxTokensField;
    private EditText systemPromptField;
    private CheckBox markdownCheck;
    private LinearLayout transcriptContainer;
    private EditText promptInput;
    private Button sendStopBtn;
    private TextView activeStreamingBodyView;
    private TextView activeStreamingMetaView;

    @Override
    public String[] ids() {
        return new String[]{TOOL_ID};
    }

    @Override
    public Map<String, String> limitations() {
        return Collections.singletonMap(
                TOOL_ID,
                "支持 OpenAI 兼容接口连通性测试与多轮流式对话；API Key 仅使用本机 AndroidKeyStore AES/GCM 加密保存于设备本地，暂未接入 PKV1 密码保险库同步，活跃期间自动启用防截屏与禁自动填充。");
    }

    /** Returns a WCAG 2.1 AA danger foreground color adapted to the given surface luminance. */
    public static int dangerForegroundColor(int surfaceColor) {
        return ToolUi.errorTextColor(surfaceColor);
    }

    /** Returns a theme-aware translucent error card tint color adapted to the given surface luminance. */
    public static int errorCardTintColor(int surfaceColor) {
        return ToolUi.relativeLuminance(surfaceColor) < 0.30
                ? COLOR_ERROR_TINT_DARK
                : COLOR_ERROR_TINT_LIGHT;
    }

    /** Formats the profile summary banner shown in the D05 UI (pure Java for host JVM tests). */
    public static String formatProfileSummary(ApiProfile profile) {
        if (profile == null) {
            return "";
        }
        return "端点：" + profile.baseUrl
                + "\n密钥：" + profile.maskedApiKey()
                + "\n存储：仅本机 AndroidKeyStore AES/GCM 加密保存，暂未同步至 PKV1 保险库。";
    }

    @Override
    public void install(LocalToolsActivity host) {
        this.hostRef = host;
        this.released = false;
        this.profileStore = new ApiProfileStore(host);
        this.client = new OpenAiCompatClient();
        this.networkExecutor = Executors.newSingleThreadExecutor();

        applySecurityGuards(host);

        // ---- 1. API 配置与连通性测试 ----
        section(host, "1. API 配置与连通性测试");
        profileSpinner = host.uiSelect("接口配置档案", "加载中…");
        profileSummaryView = new TextView(host);
        ToolUi.text(profileSummaryView, host.uiMuted(), 13);
        profileSummaryView.setPadding(host.uiDp(12), host.uiDp(8), host.uiDp(12), host.uiDp(8));
        profileSummaryView.setBackground(ToolUi.fill(host.uiSurface(), host.uiDp(12), COLOR_OUTLINE_SUBTLE, host.uiDp(1)));
        LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(-1, -2);
        sumLp.topMargin = host.uiDp(8);
        host.uiBody().addView(profileSummaryView, sumLp);

        LinearLayout profileActions = horizontalRow(host, 8);
        profileActions.addView(compactButton(host, "新增配置", false, () -> showProfileDialog(host, null)), weightedLp(host, 6));
        profileActions.addView(compactButton(host, "编辑配置", false, () -> {
            ApiProfile selected = selectedProfile();
            showProfileDialog(host, selected);
        }), weightedLp(host, 6));
        profileActions.addView(compactButton(host, "删除配置", true, () -> confirmDeleteProfile(host)), weightedLp(host, 0));
        host.uiAdd(profileActions);

        modelSpinner = host.uiSelect("模型选择", ApiProfile.DEFAULT_MODEL);
        customModelField = host.uiField("自定义模型（可选，填写后优先于上方选择）", "例如 gpt-4o-mini / deepseek-chat / qwen2.5:7b");
        customModelField.setSingleLine(true);

        host.uiButton("测试连通性（GET /models）", () -> runConnectivityTest(host));

        // ---- 2. 折叠参数与预设 ----
        host.uiGap();
        LinearLayout paramsContainer = new LinearLayout(host);
        paramsContainer.setOrientation(LinearLayout.VERTICAL);
        paramsContainer.setPadding(host.uiDp(12), host.uiDp(10), host.uiDp(12), host.uiDp(12));
        paramsContainer.setBackground(ToolUi.fill(host.uiSurface(), host.uiDp(14), COLOR_OUTLINE_SUBTLE, host.uiDp(1)));
        paramsContainer.setVisibility(View.GONE);

        Button paramsToggle = host.uiButton("展开参数与预设 ▸", () -> {
            boolean show = paramsContainer.getVisibility() != View.VISIBLE;
            paramsContainer.setVisibility(show ? View.VISIBLE : View.GONE);
            // Update label via tag/reference below
        });
        paramsToggle.setOnClickListener(v -> {
            boolean show = paramsContainer.getVisibility() != View.VISIBLE;
            paramsContainer.setVisibility(show ? View.VISIBLE : View.GONE);
            paramsToggle.setText(show ? "收起参数与预设 ▾" : "展开参数与预设 ▸");
        });

        LinearLayout.LayoutParams paramsLp = new LinearLayout.LayoutParams(-1, -2);
        paramsLp.topMargin = host.uiDp(8);
        host.uiBody().addView(paramsContainer, paramsLp);

        buildParametersPanel(host, paramsContainer);

        // ---- 3. 多轮对话记录与输入区 ----
        host.uiGap();
        section(host, "2. 多轮流式对话");
        transcriptContainer = host.uiContainer();
        renderTranscript(host);

        promptInput = host.uiField("消息输入", "输入提示词（多轮上下文自动附带）");
        promptInput.setMinLines(3);
        promptInput.setMaxLines(6);
        promptInput.setGravity(Gravity.TOP | Gravity.START);
        promptInput.setImeOptions(promptInput.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        promptInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);

        sendStopBtn = host.uiButton("发送", () -> onSendOrStopClicked(host));

        LinearLayout chatActions = horizontalRow(host, 8);
        chatActions.addView(compactButton(host, "复制末条", false, () -> copyLatestAssistant(host)), weightedLp(host, 6));
        chatActions.addView(compactButton(host, "重新生成", false, () -> onRegenerateClicked(host)), weightedLp(host, 6));
        chatActions.addView(compactButton(host, "清空对话", true, () -> onClearClicked(host)), weightedLp(host, 0));
        host.uiAdd(chatActions);

        // Wire profile spinner listener and load initial profiles.
        profileSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < profiles.size()) {
                    ApiProfile p = profiles.get(position);
                    profileStore.setSelectedProfileId(p.id);
                    bindSelectedProfile(host, p);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) { }
        });

        reloadProfiles(host, profileStore.getSelectedProfileId());
    }

    @Override
    public void release() {
        released = true;
        dismissActiveDialog();
        OpenAiCompatClient.StreamHandle handle = activeStream.getAndSet(null);
        if (handle != null) {
            handle.cancel();
        }
        if (networkExecutor != null) {
            networkExecutor.shutdownNow();
            networkExecutor = null;
        }
        LocalToolsActivity host = hostRef;
        hostRef = null;
        if (host != null) {
            Window window = host.getWindow();
            if (window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
        }
        activeStreamingBodyView = null;
        activeStreamingMetaView = null;
    }

    private void applySecurityGuards(LocalToolsActivity host) {
        Window window = host.getWindow();
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        host.uiBody().setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
    }

    private void buildParametersPanel(LocalToolsActivity host, LinearLayout panel) {
        ChatParameters defaults = ChatParameters.defaults();

        TextView presetLabel = inlineLabel(host, "内置提示词预设");
        panel.addView(presetLabel);

        String[] presetTitles = new String[ChatParameters.PRESETS.size()];
        for (int i = 0; i < ChatParameters.PRESETS.size(); i++) {
            presetTitles[i] = ChatParameters.PRESETS.get(i).title;
        }
        Spinner presetSpinner = styledSpinner(host, presetTitles);
        panel.addView(presetSpinner, new LinearLayout.LayoutParams(-1, host.uiDp(48)));

        Button applyPresetBtn = compactButton(host, "应用所选预设", false, () -> {
            int pos = presetSpinner.getSelectedItemPosition();
            if (pos >= 0 && pos < ChatParameters.PRESETS.size()) {
                ChatParameters.PresetPrompt preset = ChatParameters.PRESETS.get(pos);
                systemPromptField.setText(preset.systemPrompt);
                if (!preset.samplePrompt.isEmpty() && promptInput != null
                        && promptInput.getText().toString().trim().isEmpty()) {
                    promptInput.setText(preset.samplePrompt);
                }
                Toast.makeText(host, "已应用预设：" + preset.title, Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(-1, -2);
        applyLp.topMargin = host.uiDp(8);
        panel.addView(applyPresetBtn, applyLp);

        tempField = inlineField(host, panel, "temperature（0.0 ~ 2.0）", "0.7",
                String.valueOf(defaults.temperature),
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);

        topPField = inlineField(host, panel, "top_p（0.0 ~ 1.0）", "1.0",
                String.valueOf(defaults.topP),
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);

        maxTokensField = inlineField(host, panel, "max_tokens（正整数，留空由服务端决定）", "1024",
                String.valueOf(defaults.maxTokens),
                InputType.TYPE_CLASS_NUMBER);

        systemPromptField = inlineField(host, panel, "System Prompt（系统提示词）", "可选系统角色设定",
                defaults.systemPrompt,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        systemPromptField.setMinLines(2);
        systemPromptField.setMaxLines(5);

        markdownCheck = new CheckBox(host);
        markdownCheck.setText("使用 CommonMark 渲染助手回复（关闭则显示纯文本）");
        markdownCheck.setTextColor(host.uiInk());
        markdownCheck.setTextSize(14);
        markdownCheck.setChecked(defaults.markdownEnabled);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-1, -2);
        cbLp.topMargin = host.uiDp(8);
        panel.addView(markdownCheck, cbLp);
    }

    private void reloadProfiles(LocalToolsActivity host, String preferredId) {
        profiles.clear();
        List<ApiProfile> stored = profileStore.loadProfiles();
        if (stored.isEmpty()) {
            profiles.addAll(ApiProfileStore.defaultTemplates());
        } else {
            profiles.addAll(stored);
        }
        String[] labels = new String[profiles.size()];
        int selectedIdx = 0;
        for (int i = 0; i < profiles.size(); i++) {
            ApiProfile p = profiles.get(i);
            labels[i] = p.name;
            if (preferredId != null && preferredId.equals(p.id)) {
                selectedIdx = i;
            }
        }
        setSpinnerItems(host, profileSpinner, labels);
        profileSpinner.setSelection(selectedIdx);
        bindSelectedProfile(host, profiles.get(selectedIdx));
    }

    private void bindSelectedProfile(LocalToolsActivity host, ApiProfile profile) {
        if (profile == null) return;
        profileSummaryView.setText(formatProfileSummary(profile));
        currentModels.clear();
        currentModels.addAll(profile.models);
        if (currentModels.isEmpty()) {
            currentModels.add(ApiProfile.DEFAULT_MODEL);
        }
        String[] items = currentModels.toArray(new String[0]);
        setSpinnerItems(host, modelSpinner, items);
        int defaultIdx = currentModels.indexOf(profile.defaultModel);
        if (defaultIdx >= 0) {
            modelSpinner.setSelection(defaultIdx);
        }
    }

    private ApiProfile selectedProfile() {
        int pos = profileSpinner == null ? -1 : profileSpinner.getSelectedItemPosition();
        if (pos >= 0 && pos < profiles.size()) {
            return profiles.get(pos);
        }
        return profiles.isEmpty() ? null : profiles.get(0);
    }

    private String selectedModel(ApiProfile profile) {
        String custom = customModelField == null ? "" : customModelField.getText().toString().trim();
        if (!custom.isEmpty()) {
            return custom;
        }
        int pos = modelSpinner == null ? -1 : modelSpinner.getSelectedItemPosition();
        if (pos >= 0 && pos < currentModels.size()) {
            return currentModels.get(pos);
        }
        return profile == null ? ApiProfile.DEFAULT_MODEL : profile.defaultModel;
    }

    private void runConnectivityTest(LocalToolsActivity host) {
        ApiProfile profile = selectedProfile();
        if (profile == null) {
            host.uiFail(new IllegalStateException("请先新增并选择一个 API 配置。"));
            return;
        }
        String err = profile.validationError();
        if (!err.isEmpty()) {
            host.uiFail(new IllegalArgumentException(err));
            return;
        }
        host.uiShow("正在测试连通性：" + profile.modelsEndpoint() + " …");
        ExecutorService exec = networkExecutor;
        if (exec == null || exec.isShutdown()) return;
        exec.execute(() -> {
            OpenAiCompatClient.ConnectivityResult result = client.testConnectivity(profile);
            runSafeOnUi(host, () -> {
                host.uiShow(result.summary);
                if (result.ok && !result.models.isEmpty()) {
                    List<String> merged = new ArrayList<>();
                    merged.add(profile.defaultModel);
                    for (String m : result.models) {
                        if (!merged.contains(m)) {
                            merged.add(m);
                        }
                    }
                    ApiProfile updated = profile.withModels(merged, profile.defaultModel);
                    int idx = profileSpinner.getSelectedItemPosition();
                    if (idx >= 0 && idx < profiles.size()) {
                        profiles.set(idx, updated);
                    }
                    // Persist updated model list only if this profile is already saved.
                    if (!profile.id.startsWith("tpl-")) {
                        profileStore.upsertProfile(updated);
                    }
                    bindSelectedProfile(host, updated);
                }
            });
        });
    }

    private void onSendOrStopClicked(LocalToolsActivity host) {
        OpenAiCompatClient.StreamHandle existing = activeStream.get();
        if (existing != null) {
            existing.cancel();
            Toast.makeText(host, "已请求停止生成", Toast.LENGTH_SHORT).show();
            return;
        }
        String prompt = promptInput.getText().toString().trim();
        if (prompt.isEmpty()) {
            host.uiFail(new IllegalArgumentException("请输入要发送的消息内容。"));
            return;
        }
        ApiProfile profile = selectedProfile();
        if (profile == null) {
            host.uiFail(new IllegalStateException("请先配置 API 档案。"));
            return;
        }
        ChatParameters params;
        try {
            params = readParameters();
        } catch (IllegalArgumentException e) {
            host.uiFail(e);
            return;
        }
        session.addUserMessage(prompt);
        promptInput.setText("");
        startAssistantGeneration(host, profile, selectedModel(profile), params);
    }

    private void onRegenerateClicked(LocalToolsActivity host) {
        if (activeStream.get() != null) {
            Toast.makeText(host, "当前正在生成回复，请先点击停止。", Toast.LENGTH_SHORT).show();
            return;
        }
        ApiProfile profile = selectedProfile();
        if (profile == null) {
            host.uiFail(new IllegalStateException("请先配置 API 档案。"));
            return;
        }
        ChatParameters params;
        try {
            params = readParameters();
        } catch (IllegalArgumentException e) {
            host.uiFail(e);
            return;
        }
        if (!session.prepareRegenerate()) {
            Toast.makeText(host, "暂无可重新生成的对话轮次。", Toast.LENGTH_SHORT).show();
            return;
        }
        startAssistantGeneration(host, profile, selectedModel(profile), params);
    }

    private void onClearClicked(LocalToolsActivity host) {
        OpenAiCompatClient.StreamHandle existing = activeStream.getAndSet(null);
        if (existing != null) {
            existing.cancel();
        }
        session.clear();
        setSendButtonStreaming(host, false);
        renderTranscript(host);
        host.uiShow("对话已清空。");
    }

    private void copyLatestAssistant(LocalToolsActivity host) {
        String latest = session.latestAssistantText();
        if (latest.isEmpty()) {
            Toast.makeText(host, "暂无可复制的助手回复。", Toast.LENGTH_SHORT).show();
            return;
        }
        copyText(host, "AI 回复", latest);
    }

    private void startAssistantGeneration(
            LocalToolsActivity host,
            ApiProfile profile,
            String model,
            ChatParameters params) {
        final int assistantIndex = session.beginAssistantReply();
        renderTranscript(host);
        setSendButtonStreaming(host, true);

        final JSONArray requestMessages;
        final OpenAiCompatClient.StreamHandle handle;
        try {
            requestMessages = session.toOpenAiMessages(params.systemPrompt, assistantIndex);
            handle = client.createChatStreamHandle(profile, model, requestMessages, params);
        } catch (Exception e) {
            String safeErr = OpenAiCompatClient.redactSecrets(
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                    profile.apiKey);
            session.updateAssistantReply(assistantIndex, "请求构造失败：" + safeErr, 0L, false, true);
            setSendButtonStreaming(host, false);
            renderTranscript(host);
            host.uiShow("未完成：" + safeErr);
            return;
        }

        activeStream.set(handle);
        ExecutorService exec = networkExecutor;
        if (exec == null || exec.isShutdown()) {
            activeStream.compareAndSet(handle, null);
            setSendButtonStreaming(host, false);
            return;
        }

        exec.execute(() -> client.executeStream(handle, profile.apiKey, new OpenAiCompatClient.StreamListener() {
            private long lastUiUpdateNs = 0L;

            @Override
            public void onDelta(String delta, String fullText) {
                session.updateAssistantReply(assistantIndex, fullText, 0L, false, false);
                long now = System.nanoTime();
                if (now - lastUiUpdateNs < 40_000_000L) {
                    return;
                }
                lastUiUpdateNs = now;
                runSafeOnUi(host, () -> {
                    if (activeStreamingBodyView != null) {
                        activeStreamingBodyView.setText(fullText);
                    }
                    if (activeStreamingMetaView != null) {
                        activeStreamingMetaView.setText("助手 · 生成中…");
                    }
                });
            }

            @Override
            public void onComplete(String fullText, long latencyMs, boolean stopped) {
                activeStream.compareAndSet(handle, null);
                String finalBody = fullText;
                if (finalBody.isEmpty() && stopped) {
                    finalBody = "（已手动停止）";
                } else if (finalBody.isEmpty()) {
                    finalBody = "（服务端未返回文本内容）";
                }
                session.updateAssistantReply(assistantIndex, finalBody, latencyMs, stopped, false);
                runSafeOnUi(host, () -> {
                    setSendButtonStreaming(host, false);
                    renderTranscript(host);
                    host.uiShow(String.format(Locale.US,
                            "%s · 模型：%s · 耗时：%d ms",
                            stopped ? "已停止生成" : "回复完成", model, latencyMs));
                });
            }

            @Override
            public void onError(String sanitizedError, long latencyMs) {
                activeStream.compareAndSet(handle, null);
                session.updateAssistantReply(assistantIndex, "请求失败：" + sanitizedError, latencyMs, false, true);
                runSafeOnUi(host, () -> {
                    setSendButtonStreaming(host, false);
                    renderTranscript(host);
                    host.uiShow(String.format(Locale.US,
                            "请求失败（%d ms）：%s", latencyMs, sanitizedError));
                });
            }
        }));
    }

    private ChatParameters readParameters() {
        return ChatParameters.parse(
                tempField == null ? "" : tempField.getText().toString(),
                topPField == null ? "" : topPField.getText().toString(),
                maxTokensField == null ? "" : maxTokensField.getText().toString(),
                systemPromptField == null ? "" : systemPromptField.getText().toString(),
                markdownCheck == null || markdownCheck.isChecked());
    }

    private void setSendButtonStreaming(LocalToolsActivity host, boolean streaming) {
        if (sendStopBtn == null) return;
        sendStopBtn.setText(streaming ? "停止生成" : "发送");
        ToolUi.text(sendStopBtn, streaming ? Color.WHITE : host.uiSurface(), 15);
        sendStopBtn.setBackground(ToolUi.ripple(
                host,
                streaming ? COLOR_DANGER : host.uiAccent(),
                host.uiDp(15),
                Color.TRANSPARENT,
                0));
    }

    private void renderTranscript(LocalToolsActivity host) {
        if (transcriptContainer == null) return;
        transcriptContainer.removeAllViews();
        activeStreamingBodyView = null;
        activeStreamingMetaView = null;

        List<ChatMessage> snapshot = session.snapshot();
        if (snapshot.isEmpty()) {
            TextView empty = new TextView(host);
            empty.setText("暂无对话记录。选择配置后可先点击「测试连通性」，或在下方输入提示词开始多轮对话。");
            ToolUi.text(empty, host.uiMuted(), 14);
            empty.setPadding(host.uiDp(12), host.uiDp(12), host.uiDp(12), host.uiDp(12));
            empty.setBackground(ToolUi.fill(host.uiSurface(), host.uiDp(12), COLOR_OUTLINE_SUBTLE, host.uiDp(1)));
            transcriptContainer.addView(empty, new LinearLayout.LayoutParams(-1, -2));
            return;
        }

        boolean useMarkdown = markdownCheck == null || markdownCheck.isChecked();
        boolean streaming = activeStream.get() != null;

        for (int i = 0; i < snapshot.size(); i++) {
            ChatMessage msg = snapshot.get(i);
            boolean isLastStreaming = streaming && i == snapshot.size() - 1 && msg.isAssistant();

            LinearLayout card = new LinearLayout(host);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(host.uiDp(12), host.uiDp(10), host.uiDp(12), host.uiDp(10));
            int bgColor = msg.error
                    ? errorCardTintColor(host.uiSurface())
                    : (msg.isUser() ? COLOR_USER_TINT : host.uiSurface());
            card.setBackground(ToolUi.fill(bgColor, host.uiDp(12), COLOR_OUTLINE_SUBTLE, host.uiDp(1)));

            LinearLayout topRow = new LinearLayout(host);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView meta = new TextView(host);
            StringBuilder metaText = new StringBuilder(msg.isUser() ? "用户" : (msg.error ? "助手 · 错误" : "助手"));
            if (isLastStreaming) {
                metaText.append(" · 生成中…");
            } else {
                if (msg.stopped) metaText.append(" · 已停止");
                if (msg.latencyMs > 0) metaText.append(" · ").append(msg.latencyMs).append(" ms");
            }
            meta.setText(metaText.toString());
            ToolUi.text(meta, msg.error ? dangerForegroundColor(host.uiSurface()) : (msg.isUser() ? host.uiAccent() : host.uiMuted()), 12.5f);
            meta.setTypeface(null, Typeface.BOLD);
            topRow.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));

            TextView copyBtn = new TextView(host);
            copyBtn.setText("复制");
            copyBtn.setGravity(Gravity.CENTER);
            ToolUi.text(copyBtn, host.uiAccent(), 12.5f);
            int minTouchPx = host.uiDp(ToolUi.MIN_TOUCH_DP);
            ToolUi.touch(copyBtn, minTouchPx);
            copyBtn.setMinWidth(minTouchPx);
            copyBtn.setMinimumWidth(minTouchPx);
            copyBtn.setContentDescription(msg.isUser() ? "复制用户消息" : "复制助手回复");
            copyBtn.setPadding(host.uiDp(8), host.uiDp(4), host.uiDp(8), host.uiDp(4));
            copyBtn.setBackground(ToolUi.ripple(host, Color.TRANSPARENT, host.uiDp(8), COLOR_OUTLINE_SUBTLE, host.uiDp(1)));
            final String contentToCopy = msg.content;
            copyBtn.setOnClickListener(v -> copyText(host, msg.isUser() ? "用户消息" : "助手回复", contentToCopy));
            topRow.addView(copyBtn, new LinearLayout.LayoutParams(-2, -2));
            card.addView(topRow);

            TextView bodyTv = new TextView(host);
            ToolUi.text(bodyTv, host.uiInk(), 15);
            bodyTv.setTextIsSelectable(true);
            bodyTv.setPadding(0, host.uiDp(6), 0, 0);
            if (msg.isAssistant() && !msg.error && !isLastStreaming && useMarkdown && !msg.content.isEmpty()) {
                String safeHtml = ApiChatMarkdown.toSafeHtml(msg.content);
                Spanned spanned = Html.fromHtml(safeHtml, Html.FROM_HTML_MODE_COMPACT);
                bodyTv.setText(trimTrailingWhitespace(spanned));
            } else {
                bodyTv.setText(msg.content.isEmpty() && isLastStreaming ? "…" : msg.content);
            }
            card.addView(bodyTv);

            if (isLastStreaming) {
                activeStreamingBodyView = bodyTv;
                activeStreamingMetaView = meta;
            }

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
            if (i > 0) cardLp.topMargin = host.uiDp(8);
            transcriptContainer.addView(card, cardLp);
        }
    }

    private void showProfileDialog(LocalToolsActivity host, ApiProfile existing) {
        if (!canShowDialog(host)) {
            return;
        }
        boolean isEdit = existing != null && !existing.id.startsWith("tpl-");
        LinearLayout form = new LinearLayout(host);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(host.uiDp(18), host.uiDp(12), host.uiDp(18), host.uiDp(8));
        form.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);

        EditText nameEt = dialogField(host, form, "配置名称", "例如 DeepSeek / OpenAI / 本机 Ollama",
                existing == null ? "" : existing.name, InputType.TYPE_CLASS_TEXT);
        EditText urlEt = dialogField(host, form, "API Base URL（裸域名将自动补全 /v1）", "https://api.openai.com/v1",
                existing == null ? ApiProfile.DEFAULT_BASE_URL : existing.baseUrl,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText keyEt = dialogField(host, form, "API Key（可选，仅本机 AndroidKeyStore AES/GCM 加密，未同步 PKV1 保险库）", "sk-...",
                existing == null ? "" : existing.apiKey,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyEt.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        keyEt.setImeOptions(keyEt.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);

        CheckBox showKeyCb = new CheckBox(host);
        showKeyCb.setText("显示 API Key 明文");
        showKeyCb.setTextColor(host.uiMuted());
        showKeyCb.setTextSize(13);
        showKeyCb.setOnCheckedChangeListener((buttonView, isChecked) -> {
            int sel = keyEt.getSelectionEnd();
            keyEt.setInputType(isChecked
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                    : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            if (sel >= 0 && sel <= keyEt.length()) {
                keyEt.setSelection(sel);
            }
        });
        form.addView(showKeyCb);

        EditText defaultModelEt = dialogField(host, form, "默认模型", ApiProfile.DEFAULT_MODEL,
                existing == null ? ApiProfile.DEFAULT_MODEL : existing.defaultModel,
                InputType.TYPE_CLASS_TEXT);
        String existingModelsCsv = existing == null ? "" : String.join(", ", existing.models);
        EditText modelsEt = dialogField(host, form, "候选模型列表（逗号分隔，可选）", "gpt-4o-mini, gpt-4o",
                existingModelsCsv, InputType.TYPE_CLASS_TEXT);

        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(isEdit ? "编辑 API 配置" : "新增 API 配置")
                .setView(form)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        if (!showTrackedDialog(host, dialog)) {
            return;
        }
        Button positiveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positiveBtn != null) {
            positiveBtn.setOnClickListener(v -> {
                if (!canShowDialog(host)) {
                    return;
                }
                String id = isEdit ? existing.id : ApiProfileStore.newProfileId();
                ApiProfile candidate = new ApiProfile(
                        id,
                        nameEt.getText().toString(),
                        urlEt.getText().toString(),
                        keyEt.getText().toString(),
                        defaultModelEt.getText().toString(),
                        ApiProfile.parseModelCsv(modelsEt.getText().toString()));
                String err = candidate.validationError();
                if (!err.isEmpty()) {
                    Toast.makeText(host, err, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!profileStore.upsertProfile(candidate)) {
                    Toast.makeText(host, "保存失败：系统密钥库加密不可用，已拒绝明文落盘。", Toast.LENGTH_LONG).show();
                    return;
                }
                profileStore.setSelectedProfileId(candidate.id);
                reloadProfiles(host, candidate.id);
                dialog.dismiss();
                Toast.makeText(host, "已保存配置：" + candidate.name, Toast.LENGTH_SHORT).show();
            });
        }
    }

    private void confirmDeleteProfile(LocalToolsActivity host) {
        if (!canShowDialog(host)) {
            return;
        }
        ApiProfile selected = selectedProfile();
        if (selected == null || selected.id.startsWith("tpl-")) {
            Toast.makeText(host, "当前为内置示例模板，无需删除。", Toast.LENGTH_SHORT).show();
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle("删除 API 配置")
                .setMessage("确定删除配置「" + selected.name + "」及其加密密钥吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, which) -> {
                    if (!canShowDialog(host)) {
                        return;
                    }
                    profileStore.deleteProfile(selected.id);
                    reloadProfiles(host, "");
                    Toast.makeText(host, "已删除配置", Toast.LENGTH_SHORT).show();
                })
                .create();
        showTrackedDialog(host, dialog);
    }

    private boolean canShowDialog(LocalToolsActivity host) {
        return !released && host != null && !host.isFinishing() && !host.isDestroyed();
    }

    private boolean showTrackedDialog(LocalToolsActivity host, AlertDialog dialog) {
        if (dialog == null || !canShowDialog(host)) {
            return false;
        }
        dismissActiveDialog();
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });
        applySecureWindow(dialog);
        try {
            dialog.show();
            return true;
        } catch (WindowManager.BadTokenException | IllegalStateException ignored) {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
            return false;
        }
    }

    private void dismissActiveDialog() {
        AlertDialog dialog = activeDialog;
        activeDialog = null;
        if (dialog != null) {
            try {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // Window token may already be detached during activity teardown or rotation.
            }
        }
    }

    private static void applySecureWindow(AlertDialog dialog) {
        if (dialog == null) return;
        Window w = dialog.getWindow();
        if (w != null) {
            w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private void runSafeOnUi(LocalToolsActivity host, Runnable task) {
        if (released || host == null) return;
        host.uiRunOnUiThread(() -> {
            if (released || host.isFinishing() || host.isDestroyed()) return;
            task.run();
        });
    }

    private static void copyText(LocalToolsActivity host, String label, String text) {
        if (text == null || text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) host.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(host, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
        }
    }

    private static CharSequence trimTrailingWhitespace(CharSequence source) {
        if (source == null) return "";
        int end = source.length();
        while (end > 0 && Character.isWhitespace(source.charAt(end - 1))) {
            end--;
        }
        return source.subSequence(0, end);
    }

    private static void section(LocalToolsActivity host, String title) {
        TextView tv = new TextView(host);
        tv.setText(title);
        ToolUi.text(tv, host.uiInk(), 16);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, host.uiDp(6), 0, host.uiDp(4));
        host.uiAdd(tv);
    }

    private static TextView inlineLabel(LocalToolsActivity host, String text) {
        TextView tv = new TextView(host);
        tv.setText(text);
        ToolUi.text(tv, host.uiMuted(), 13);
        tv.setPadding(0, host.uiDp(8), 0, host.uiDp(4));
        return tv;
    }

    private static EditText inlineField(
            LocalToolsActivity host,
            LinearLayout parent,
            String label,
            String hint,
            String initialValue,
            int inputType) {
        parent.addView(inlineLabel(host, label));
        EditText et = new EditText(host);
        et.setHint(hint);
        et.setText(initialValue);
        et.setInputType(inputType);
        et.setHintTextColor(host.uiMuted());
        ToolUi.text(et, host.uiInk(), 15);
        et.setMinHeight(host.uiDp(48));
        et.setPadding(host.uiDp(12), host.uiDp(8), host.uiDp(12), host.uiDp(8));
        et.setBackground(ToolUi.ripple(host, host.uiSurface(), host.uiDp(12), COLOR_OUTLINE_SUBTLE, host.uiDp(1)));
        parent.addView(et, new LinearLayout.LayoutParams(-1, -2));
        return et;
    }

    private static EditText dialogField(
            LocalToolsActivity host,
            LinearLayout parent,
            String label,
            String hint,
            String initialValue,
            int inputType) {
        TextView tv = new TextView(host);
        tv.setText(label);
        ToolUi.text(tv, host.uiMuted(), 13);
        tv.setPadding(0, host.uiDp(8), 0, host.uiDp(2));
        parent.addView(tv);

        EditText et = new EditText(host);
        et.setHint(hint);
        et.setText(initialValue);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setTextColor(host.uiInk());
        et.setHintTextColor(host.uiMuted());
        parent.addView(et, new LinearLayout.LayoutParams(-1, -2));
        return et;
    }

    private static Spinner styledSpinner(LocalToolsActivity host, String[] items) {
        Spinner spinner = new Spinner(host);
        setSpinnerItems(host, spinner, items);
        spinner.setBackground(ToolUi.ripple(host, host.uiSurface(), host.uiDp(12), COLOR_OUTLINE_SUBTLE, host.uiDp(1)));
        spinner.setPadding(host.uiDp(10), 0, host.uiDp(10), 0);
        return spinner;
    }

    private static void setSpinnerItems(LocalToolsActivity host, Spinner spinner, String[] items) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(host, android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int position, View convertView, android.view.ViewGroup parent) {
                TextView view = (TextView) super.getView(position, convertView, parent);
                ToolUi.text(view, host.uiInk(), 15);
                return view;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
    }

    private static LinearLayout horizontalRow(LocalToolsActivity host, int topMarginDp) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, host.uiDp(topMarginDp), 0, 0);
        return row;
    }

    private static LinearLayout.LayoutParams weightedLp(LocalToolsActivity host, int rightMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (rightMarginDp > 0) {
            lp.rightMargin = host.uiDp(rightMarginDp);
        }
        return lp;
    }

    private static Button compactButton(
            LocalToolsActivity host,
            String label,
            boolean destructive,
            Runnable action) {
        Button b = new Button(host);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinHeight(host.uiDp(48));
        b.setPadding(host.uiDp(10), host.uiDp(8), host.uiDp(10), host.uiDp(8));
        b.setStateListAnimator(null);
        int dangerColor = dangerForegroundColor(host.uiSurface());
        ToolUi.text(b, destructive ? dangerColor : host.uiAccent(), 13.5f);
        b.setBackground(ToolUi.ripple(
                host,
                host.uiSurface(),
                host.uiDp(12),
                destructive ? dangerColor : COLOR_OUTLINE_SUBTLE,
                host.uiDp(1)));
        b.setOnClickListener(v -> {
            try {
                action.run();
            } catch (Exception ex) {
                host.uiFail(ex);
            }
        });
        return b;
    }
}
