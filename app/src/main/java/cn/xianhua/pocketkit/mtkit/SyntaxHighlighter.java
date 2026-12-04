package cn.xianhua.pocketkit.mtkit;

import android.text.Editable;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量级视口窗口增量语法高亮引擎。
 * 使用专用 Span 子类隔离输入法组合态与搜索高亮态，仅对当前屏幕可见区域附近字符染色，保证千行代码输入丝滑。
 */
public final class SyntaxHighlighter {
    private SyntaxHighlighter() {}

    /** 专用语法颜色 Span，避免清除高亮时误伤系统输入法 ComposingSpan 或搜索背景 Span */
    public static final class SyntaxColorSpan extends ForegroundColorSpan {
        public SyntaxColorSpan(int color) {
            super(color);
        }
    }

    /** 支持的语法高亮语言 */
    public enum Language {
        PLAIN("纯文本"),
        JAVA("Java / C / JS"),
        XML("XML / HTML"),
        JSON("JSON"),
        SHELL("Shell 脚本"),
        PROPERTIES("Properties / INI / YAML"),
        MARKDOWN("Markdown"),
        SMALI("Smali");

        public final String label;

        Language(String label) {
            this.label = label;
        }
    }

    private static final Set<String> JAVA_KEYWORDS = new HashSet<>(Arrays.asList(
            "package", "import", "public", "private", "protected", "class", "interface", "enum", "record",
            "extends", "implements", "static", "final", "abstract", "synchronized", "volatile", "transient",
            "native", "void", "boolean", "byte", "char", "short", "int", "long", "float", "double",
            "if", "else", "switch", "case", "default", "for", "while", "do", "break", "continue", "return",
            "try", "catch", "finally", "throw", "throws", "new", "this", "super", "instanceof", "null",
            "true", "false", "var", "val", "fun", "const", "let", "function", "async", "await", "struct"
    ));

    private static final Set<String> SHELL_KEYWORDS = new HashSet<>(Arrays.asList(
            "if", "then", "else", "elif", "fi", "case", "esac", "for", "in", "while", "until", "do", "done",
            "function", "return", "exit", "export", "local", "readonly", "set", "unset", "shift",
            "echo", "printf", "cd", "pwd", "ls", "cp", "mv", "rm", "mkdir", "chmod", "chown", "grep", "sed", "awk"
    ));

    private static final Pattern XML_TOKEN = Pattern.compile(
            "(<!--[\\s\\S]*?-->)|(<\\!\\[CDATA\\[[\\s\\S]*?\\]\\]>)|(<\\?[\\s\\S]*?\\?>)"
                    + "|(</?[a-zA-Z0-9_.:-]+)|(/?>)"
                    + "|([a-zA-Z0-9_.:-]+)(\\s*=)"
                    + "|(\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*')"
    );

    private static final Pattern JSON_TOKEN = Pattern.compile(
            "(\"(?:\\\\.|[^\"\\\\])*\")(\\s*:)?|\\b(true|false|null)\\b|(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)"
    );

    private static final Pattern CODE_TOKEN = Pattern.compile(
            "(//[^\\n]*)|(/\\*[\\s\\S]*?\\*/)"
                    + "|(\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*')"
                    + "|(@[a-zA-Z_][a-zA-Z0-9_]*)"
                    + "|\\b(0x[0-9a-fA-F_]+|\\d+(?:\\.\\d+)?[lLfFdD]?)\\b"
                    + "|\\b([a-zA-Z_$][a-zA-Z0-9_$]*)\\b"
    );

    private static final Pattern SHELL_TOKEN = Pattern.compile(
            "(#[^\\n]*)"
                    + "|(\"(?:\\\\.|[^\"\\\\])*\"|'[^']*')"
                    + "|(\\$\\{?[a-zA-Z0-9_@#?*!-]+\\}?)"
                    + "|\\b(\\d+)\\b"
                    + "|\\b([a-zA-Z_][a-zA-Z0-9_-]*)\\b"
    );

    private static final Pattern PROP_LINE = Pattern.compile(
            "(?m)^(\\s*[#;!][^\\n]*)|^(\\s*[\\[\\]][^\\n]*)|^(\\s*[^:=#;!\\n]+?)(\\s*[:=])(.*)$"
    );

    private static final Pattern MD_TOKEN = Pattern.compile(
            "(?m)^(#{1,6}\\s+[^\\n]+)|(```[\\s\\S]*?```)|(`[^`\\n]+`)"
                    + "|(\\*\\*[^*\\n]+\\*\\*|__[^_\\n]+__)"
                    + "|(\\[[^\\]\\n]+\\]\\([^)\\n]+\\))|^(\\s*>\\s+[^\\n]*)"
    );

    private static final Pattern SMALI_TOKEN = Pattern.compile(
            "(#[^\\n]*)"
                    + "|(\"(?:\\\\.|[^\"\\\\\\n])*\")"
                    + "|(\\.[a-zA-Z][a-zA-Z0-9_-]*)"
                    + "|\\b([vp]\\d+)\\b"
                    + "|(L[a-zA-Z0-9_/$]+;)"
                    + "|\\b(-?0x[0-9a-fA-F]+|-?\\d+)\\b"
    );

    /** 根据文件名后缀与首部内容自动识别语法语言 */
    public static Language detectLanguage(String fileName, String sample) {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".xml") || lower.endsWith(".axml") || lower.endsWith(".html")
                || lower.endsWith(".htm") || lower.endsWith(".xhtml") || lower.endsWith(".svg")) {
            return Language.XML;
        }
        if (lower.endsWith(".json") || lower.endsWith(".arb") || lower.endsWith(".geojson")) {
            return Language.JSON;
        }
        if (lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts")
                || lower.endsWith(".c") || lower.endsWith(".h") || lower.endsWith(".cpp")
                || lower.endsWith(".js") || lower.endsWith(".ts") || lower.endsWith(".gradle")
                || lower.endsWith(".cs") || lower.endsWith(".go") || lower.endsWith(".rs")) {
            return Language.JAVA;
        }
        if (lower.endsWith(".sh") || lower.endsWith(".bash") || lower.endsWith(".zsh") || lower.endsWith(".rc")) {
            return Language.SHELL;
        }
        if (lower.endsWith(".properties") || lower.endsWith(".prop") || lower.endsWith(".ini")
                || lower.endsWith(".conf") || lower.endsWith(".cfg") || lower.endsWith(".toml")
                || lower.endsWith(".yaml") || lower.endsWith(".yml") || lower.endsWith(".env")) {
            return Language.PROPERTIES;
        }
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            return Language.MARKDOWN;
        }
        if (lower.endsWith(".smali")) {
            return Language.SMALI;
        }

        if (sample != null) {
            String head = sample.length() > 256 ? sample.substring(0, 256).trim() : sample.trim();
            if (head.startsWith("<?xml") || head.startsWith("<manifest") || head.startsWith("<!DOCTYPE html")) {
                return Language.XML;
            }
            if ((head.startsWith("{") && head.contains("\":")) || head.startsWith("[{")) {
                return Language.JSON;
            }
            if (head.startsWith("#!/")) {
                return Language.SHELL;
            }
        }
        return Language.PLAIN;
    }

    /**
     * 对指定字符窗口范围应用增量语法高亮染色。
     */
    public static void highlightWindow(Editable editable, Language lang, MtTheme theme,
                                       int rawStart, int rawEnd) {
        if (editable == null) return;
        int len = editable.length();
        if (len == 0) return;

        int start = Math.max(0, rawStart);
        int end = Math.min(len, rawEnd);
        if (start >= end) return;

        // 将窗口对齐到完整行边界，避免切断单行词法单元
        while (start > 0 && editable.charAt(start - 1) != '\n') start--;
        while (end < len && editable.charAt(end) != '\n') end++;

        SyntaxColorSpan[] existing = editable.getSpans(start, end, SyntaxColorSpan.class);
        for (SyntaxColorSpan span : existing) {
            int spStart = editable.getSpanStart(span);
            int spEnd = editable.getSpanEnd(span);
            if (spStart >= start && spEnd <= end) {
                editable.removeSpan(span);
            }
        }

        if (lang == null || lang == Language.PLAIN) {
            return;
        }

        String sub = editable.subSequence(start, end).toString();
        switch (lang) {
            case XML:
                highlightXml(editable, sub, start, theme);
                break;
            case JSON:
                highlightJson(editable, sub, start, theme);
                break;
            case JAVA:
                highlightCode(editable, sub, start, theme);
                break;
            case SHELL:
                highlightShell(editable, sub, start, theme);
                break;
            case PROPERTIES:
                highlightProperties(editable, sub, start, theme);
                break;
            case MARKDOWN:
                highlightMarkdown(editable, sub, start, theme);
                break;
            case SMALI:
                highlightSmali(editable, sub, start, theme);
                break;
            default:
                break;
        }
    }

    /** 全量清除所有语法高亮 Span */
    public static void clearAll(Editable editable) {
        if (editable == null) return;
        SyntaxColorSpan[] spans = editable.getSpans(0, editable.length(), SyntaxColorSpan.class);
        for (SyntaxColorSpan span : spans) {
            editable.removeSpan(span);
        }
    }

    private static void highlightXml(Editable ed, String sub, int base, MtTheme t) {
        Matcher m = XML_TOKEN.matcher(sub);
        while (m.find()) {
            if (m.group(1) != null) {
                span(ed, base + m.start(1), base + m.end(1), t.synComment);
            } else if (m.group(2) != null || m.group(3) != null) {
                span(ed, base + m.start(), base + m.end(), t.synKeyword);
            } else if (m.group(4) != null || m.group(5) != null) {
                span(ed, base + m.start(), base + m.end(), t.synTag);
            } else if (m.group(6) != null) {
                span(ed, base + m.start(6), base + m.end(6), t.synAttr);
            } else if (m.group(8) != null) {
                span(ed, base + m.start(8), base + m.end(8), t.synString);
            }
        }
    }

    private static void highlightJson(Editable ed, String sub, int base, MtTheme t) {
        Matcher m = JSON_TOKEN.matcher(sub);
        while (m.find()) {
            if (m.group(1) != null) {
                boolean isKey = m.group(2) != null;
                span(ed, base + m.start(1), base + m.end(1), isKey ? t.synAttr : t.synString);
            } else if (m.group(3) != null) {
                span(ed, base + m.start(3), base + m.end(3), t.synKeyword);
            } else if (m.group(4) != null) {
                span(ed, base + m.start(4), base + m.end(4), t.synNumber);
            }
        }
    }

    private static void highlightCode(Editable ed, String sub, int base, MtTheme t) {
        Matcher m = CODE_TOKEN.matcher(sub);
        while (m.find()) {
            if (m.group(1) != null || m.group(2) != null) {
                span(ed, base + m.start(), base + m.end(), t.synComment);
            } else if (m.group(3) != null) {
                span(ed, base + m.start(3), base + m.end(3), t.synString);
            } else if (m.group(4) != null) {
                span(ed, base + m.start(4), base + m.end(4), t.synAttr);
            } else if (m.group(5) != null) {
                span(ed, base + m.start(5), base + m.end(5), t.synNumber);
            } else if (m.group(6) != null) {
                String word = m.group(6);
                if (JAVA_KEYWORDS.contains(word)) {
                    span(ed, base + m.start(6), base + m.end(6), t.synKeyword);
                } else if (Character.isUpperCase(word.charAt(0))) {
                    span(ed, base + m.start(6), base + m.end(6), t.synType);
                }
            }
        }
    }

    private static void highlightShell(Editable ed, String sub, int base, MtTheme t) {
        Matcher m = SHELL_TOKEN.matcher(sub);
        while (m.find()) {
            if (m.group(1) != null) {
                span(ed, base + m.start(1), base + m.end(1), t.synComment);
            } else if (m.group(2) != null) {
                span(ed, base + m.start(2), base + m.end(2), t.synString);
            } else if (m.group(3) != null) {
                span(ed, base + m.start(3), base + m.end(3), t.synAttr);
            } else if (m.group(4) != null) {
                span(ed, base + m.start(4), base + m.end(4), t.synNumber);
            } else if (m.group(5) != null && SHELL_KEYWORDS.contains(m.group(5))) {
                span(ed, base + m.start(5), base + m.end(5), t.synKeyword);
            }
        }
    }

    private static void highlightProperties(Editable ed, String sub, int base, MtTheme t) {
        Matcher m = PROP_LINE.matcher(sub);
        while (m.find()) {
            if (m.group(1) != null) {
                span(ed, base + m.start(1), base + m.end(1), t.synComment);
            } else if (m.group(2) != null) {
                span(ed, base + m.start(2), base + m.end(2), t.synKeyword);
            } else if (m.group(3) != null) {
                span(ed, base + m.start(3), base + m.end(3), t.synAttr);
                if (m.group(5) != null && !m.group(5).isEmpty()) {
                    span(ed, base + m.start(5), base + m.end(5), t.synString);
                }
            }
        }
    }

    private static void highlightMarkdown(Editable ed, String sub, int base, MtTheme t) {
        Matcher m = MD_TOKEN.matcher(sub);
        while (m.find()) {
            if (m.group(1) != null) {
                span(ed, base + m.start(1), base + m.end(1), t.synKeyword);
            } else if (m.group(2) != null || m.group(3) != null) {
                span(ed, base + m.start(), base + m.end(), t.synString);
            } else if (m.group(4) != null) {
                span(ed, base + m.start(4), base + m.end(4), t.synAttr);
            } else if (m.group(5) != null) {
                span(ed, base + m.start(5), base + m.end(5), t.synType);
            } else if (m.group(6) != null) {
                span(ed, base + m.start(6), base + m.end(6), t.synComment);
            }
        }
    }

    private static void highlightSmali(Editable ed, String sub, int base, MtTheme t) {
        Matcher m = SMALI_TOKEN.matcher(sub);
        while (m.find()) {
            if (m.group(1) != null) {
                span(ed, base + m.start(1), base + m.end(1), t.synComment);
            } else if (m.group(2) != null) {
                span(ed, base + m.start(2), base + m.end(2), t.synString);
            } else if (m.group(3) != null) {
                span(ed, base + m.start(3), base + m.end(3), t.synKeyword);
            } else if (m.group(4) != null) {
                span(ed, base + m.start(4), base + m.end(4), t.synAttr);
            } else if (m.group(5) != null) {
                span(ed, base + m.start(5), base + m.end(5), t.synType);
            } else if (m.group(6) != null) {
                span(ed, base + m.start(6), base + m.end(6), t.synNumber);
            }
        }
    }

    private static void span(Editable ed, int start, int end, int color) {
        if (start < end && start >= 0 && end <= ed.length()) {
            ed.setSpan(new SyntaxColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }
}
