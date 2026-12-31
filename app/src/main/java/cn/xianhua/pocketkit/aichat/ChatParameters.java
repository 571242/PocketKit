package cn.xianhua.pocketkit.aichat;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Validated generation parameters and built-in prompt presets for OpenAI-compatible chat.
 */
public final class ChatParameters {

    public static final double DEFAULT_TEMPERATURE = 0.7;
    public static final double DEFAULT_TOP_P = 1.0;
    public static final int DEFAULT_MAX_TOKENS = 1024;
    public static final int MAX_ALLOWED_TOKENS = 128000;

    public static final class PresetPrompt {
        public final String title;
        public final String systemPrompt;
        public final String samplePrompt;

        public PresetPrompt(String title, String systemPrompt, String samplePrompt) {
            this.title = title;
            this.systemPrompt = systemPrompt;
            this.samplePrompt = samplePrompt;
        }
    }

    public static final List<PresetPrompt> PRESETS = Collections.unmodifiableList(Arrays.asList(
            new PresetPrompt(
                    "通用助手",
                    "你是一个准确、简洁的中文助手，请直接给出清晰答案。",
                    ""),
            new PresetPrompt(
                    "API 连通性速测",
                    "你是接口连通性验证助手，只用一句话回复当前状态。",
                    "请用一句话回复：连通性正常。"),
            new PresetPrompt(
                    "代码审查专家",
                    "你是资深软件工程师，请重点指出潜在缺陷、边界条件与安全隐患，并用要点列出修改建议。",
                    "请审查以下代码的边界条件与异常安全问题：\n"),
            new PresetPrompt(
                    "中英专业翻译",
                    "你是专业技术翻译，请准确传达原意，保留专有名词与代码标识，只输出译文。",
                    "请翻译以下内容：\n"),
            new PresetPrompt(
                    "精炼摘要",
                    "请将用户输入整理为 3-5 条结构化要点摘要，不遗漏关键数字与结论。",
                    "请提炼以下内容的核心要点：\n")
    ));

    public final double temperature;
    public final double topP;
    public final Integer maxTokens;
    public final String systemPrompt;
    public final boolean markdownEnabled;

    public ChatParameters(
            double temperature,
            double topP,
            Integer maxTokens,
            String systemPrompt,
            boolean markdownEnabled) {
        this.temperature = temperature;
        this.topP = topP;
        this.maxTokens = maxTokens;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt.trim();
        this.markdownEnabled = markdownEnabled;
    }

    public static ChatParameters defaults() {
        return new ChatParameters(
                DEFAULT_TEMPERATURE,
                DEFAULT_TOP_P,
                DEFAULT_MAX_TOKENS,
                PRESETS.get(0).systemPrompt,
                true);
    }

    /**
     * Parses and validates user input strings for temperature, top_p, and max_tokens.
     *
     * @throws IllegalArgumentException with a clear Chinese message when a value is out of range.
     */
    public static ChatParameters parse(
            String tempText,
            String topPText,
            String maxTokensText,
            String systemPrompt,
            boolean markdownEnabled) {
        double temp = parseDouble(tempText, DEFAULT_TEMPERATURE, "temperature");
        if (Double.isNaN(temp) || Double.isInfinite(temp) || temp < 0.0 || temp > 2.0) {
            throw new IllegalArgumentException("temperature 需在 0.0 到 2.0 之间。");
        }
        double topP = parseDouble(topPText, DEFAULT_TOP_P, "top_p");
        if (Double.isNaN(topP) || Double.isInfinite(topP) || topP <= 0.0 || topP > 1.0) {
            throw new IllegalArgumentException("top_p 需在 (0.0, 1.0] 范围内。");
        }
        Integer maxTokens = null;
        if (maxTokensText != null && !maxTokensText.trim().isEmpty()) {
            try {
                int parsed = Integer.parseInt(maxTokensText.trim());
                if (parsed < 1 || parsed > MAX_ALLOWED_TOKENS) {
                    throw new IllegalArgumentException("max_tokens 需在 1 到 " + MAX_ALLOWED_TOKENS + " 之间（或留空）。");
                }
                maxTokens = parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("max_tokens 必须是整数（或留空）。");
            }
        }
        return new ChatParameters(temp, topP, maxTokens, systemPrompt, markdownEnabled);
    }

    private static double parseDouble(String raw, double fallback, String field) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " 格式无效，请输入数字。");
        }
    }
}
