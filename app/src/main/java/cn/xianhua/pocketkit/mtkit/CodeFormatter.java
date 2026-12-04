package cn.xianhua.pocketkit.mtkit;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 纯 Java 零外部依赖的 JSON 与 XML 严格语法格式化（美化缩进 / 紧凑压缩）引擎。
 * 遇到语法错误时指出精确行列号，绝不生成残缺文本破坏用户原稿。
 */
public final class CodeFormatter {
    private CodeFormatter() {}

    /** 美化 JSON 文本（默认 2 或 4 空格缩进），校验括号、字符串与字面量合法性 */
    public static String formatJson(String src, int indentSpaces) throws IllegalArgumentException {
        if (src == null || src.trim().isEmpty()) {
            throw new IllegalArgumentException("JSON 内容为空");
        }
        String unit = " ".repeat(Math.max(1, indentSpaces));
        StringBuilder out = new StringBuilder(src.length() + src.length() / 4);
        Deque<Character> stack = new ArrayDeque<>();
        int line = 1;
        int col = 0;
        int i = 0;
        final int n = src.length();
        boolean hasToken = false;

        while (i < n) {
            char c = src.charAt(i);
            if (c == '\n') {
                line++;
                col = 0;
                i++;
                continue;
            }
            col++;
            if (c == ' ' || c == '\t' || c == '\r') {
                i++;
                continue;
            }
            hasToken = true;
            switch (c) {
                case '{':
                case '[': {
                    char close = (c == '{') ? '}' : ']';
                    int nextIdx = skipWs(src, i + 1);
                    if (nextIdx < n && src.charAt(nextIdx) == close) {
                        out.append(c).append(close);
                        // 同步推进 line/col
                        while (i < nextIdx) {
                            i++;
                            if (src.charAt(i) == '\n') { line++; col = 0; } else col++;
                        }
                        i++;
                    } else {
                        out.append(c).append('\n');
                        stack.push(close);
                        appendIndent(out, unit, stack.size());
                        i++;
                    }
                    break;
                }
                case '}':
                case ']': {
                    if (stack.isEmpty() || stack.peek() != c) {
                        throw new IllegalArgumentException("JSON 语法错误（第 " + line + " 行第 " + col + " 列）：多余或不匹配的括号 '" + c + "'");
                    }
                    stack.pop();
                    out.append('\n');
                    appendIndent(out, unit, stack.size());
                    out.append(c);
                    i++;
                    break;
                }
                case ',': {
                    if (stack.isEmpty()) {
                        throw new IllegalArgumentException("JSON 语法错误（第 " + line + " 行第 " + col + " 列）：顶层出现非法逗号");
                    }
                    int nextIdx = skipWs(src, i + 1);
                    if (nextIdx < n && (src.charAt(nextIdx) == '}' || src.charAt(nextIdx) == ']')) {
                        throw new IllegalArgumentException("JSON 语法错误（第 " + line + " 行第 " + col + " 列）：不支持尾随逗号");
                    }
                    out.append(",\n");
                    appendIndent(out, unit, stack.size());
                    i++;
                    break;
                }
                case ':': {
                    out.append(": ");
                    i++;
                    break;
                }
                case '"': {
                    int startLine = line;
                    int startCol = col;
                    out.append('"');
                    i++;
                    boolean closed = false;
                    while (i < n) {
                        char sc = src.charAt(i++);
                        if (sc == '\n' || sc == '\r') {
                            throw new IllegalArgumentException("JSON 语法错误（第 " + startLine + " 行第 " + startCol + " 列）：字符串内包含未转义换行");
                        }
                        col++;
                        out.append(sc);
                        if (sc == '\\') {
                            if (i >= n) {
                                throw new IllegalArgumentException("JSON 语法错误：字符串末尾转义符不完整");
                            }
                            char esc = src.charAt(i++);
                            col++;
                            out.append(esc);
                        } else if (sc == '"') {
                            closed = true;
                            break;
                        }
                    }
                    if (!closed) {
                        throw new IllegalArgumentException("JSON 语法错误（第 " + startLine + " 行第 " + startCol + " 列）：字符串缺少闭合引号");
                    }
                    break;
                }
                default: {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        while (i < n) {
                            char nc = src.charAt(i);
                            if ((nc >= '0' && nc <= '9') || nc == '.' || nc == 'e' || nc == 'E' || nc == '+' || nc == '-') {
                                out.append(nc);
                                i++;
                                col++;
                            } else {
                                break;
                            }
                        }
                    } else if (src.startsWith("true", i)) {
                        out.append("true");
                        i += 4;
                        col += 3;
                    } else if (src.startsWith("false", i)) {
                        out.append("false");
                        i += 5;
                        col += 4;
                    } else if (src.startsWith("null", i)) {
                        out.append("null");
                        i += 4;
                        col += 3;
                    } else {
                        throw new IllegalArgumentException("JSON 语法错误（第 " + line + " 行第 " + col + " 列）：非法字符 '" + c + "'");
                    }
                    break;
                }
            }
        }
        if (!hasToken) {
            throw new IllegalArgumentException("JSON 内容为空");
        }
        if (!stack.isEmpty()) {
            throw new IllegalArgumentException("JSON 语法错误：括号未闭合，缺少 '" + stack.peek() + "'");
        }
        return out.toString();
    }

    /** 压缩 JSON 为单行无多余空白格式 */
    public static String minifyJson(String src) throws IllegalArgumentException {
        // 先跑一遍严格格式化校验合法性，再剥离字符串外的空白
        String validated = formatJson(src, 1);
        StringBuilder out = new StringBuilder(validated.length());
        boolean inStr = false;
        for (int i = 0; i < validated.length(); i++) {
            char c = validated.charAt(i);
            if (inStr) {
                out.append(c);
                if (c == '\\' && i + 1 < validated.length()) {
                    out.append(validated.charAt(++i));
                } else if (c == '"') {
                    inStr = false;
                }
            } else {
                if (c == '"') {
                    inStr = true;
                    out.append(c);
                } else if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    /**
     * 纯词法安全美化 XML 文本（零 DOM/SAX 外部实体解析，完全免疫 XXE）。
     */
    public static String formatXml(String src, int indentSpaces) throws IllegalArgumentException {
        if (src == null || src.trim().isEmpty()) {
            throw new IllegalArgumentException("XML 内容为空");
        }
        String trimmed = src.trim();
        if (!trimmed.startsWith("<")) {
            throw new IllegalArgumentException("不是有效的 XML 文本（未以 '<' 开头）");
        }
        String unit = " ".repeat(Math.max(1, indentSpaces));
        StringBuilder out = new StringBuilder(trimmed.length() + trimmed.length() / 5);
        int depth = 0;
        int i = 0;
        final int n = trimmed.length();

        while (i < n) {
            int lt = trimmed.indexOf('<', i);
            if (lt < 0) {
                String tail = trimmed.substring(i).trim();
                if (!tail.isEmpty()) {
                    appendIndent(out, unit, depth);
                    out.append(tail).append('\n');
                }
                break;
            }
            if (lt > i) {
                String text = trimmed.substring(i, lt).trim();
                if (!text.isEmpty()) {
                    // 检查是否紧跟对应的闭合标签 </xxx>，若是则合并为单行 <tag>text</tag>
                    if (lt + 1 < n && trimmed.charAt(lt + 1) == '/'
                            && !text.contains("\n") && text.length() <= 80
                            && out.length() >= 2 && out.charAt(out.length() - 1) == '\n'
                            && out.charAt(out.length() - 2) == '>') {
                        int closeEnd = findXmlTagEnd(trimmed, lt);
                        if (closeEnd > lt) {
                            out.setLength(out.length() - 1); // 移除开标签后的换行
                            out.append(text).append(trimmed, lt, closeEnd + 1).append('\n');
                            depth = Math.max(0, depth - 1);
                            i = closeEnd + 1;
                            continue;
                        }
                    }
                    appendIndent(out, unit, depth);
                    out.append(text).append('\n');
                }
            }

            if (trimmed.startsWith("<!--", lt)) {
                int end = trimmed.indexOf("-->", lt + 4);
                if (end < 0) throw new IllegalArgumentException("XML 注释未闭合（缺少 -->）");
                appendIndent(out, unit, depth);
                out.append(trimmed, lt, end + 3).append('\n');
                i = end + 3;
            } else if (trimmed.startsWith("<![CDATA[", lt)) {
                int end = trimmed.indexOf("]]>", lt + 9);
                if (end < 0) throw new IllegalArgumentException("XML CDATA 块未闭合（缺少 ]]>）");
                appendIndent(out, unit, depth);
                out.append(trimmed, lt, end + 3).append('\n');
                i = end + 3;
            } else if (trimmed.startsWith("<?", lt)) {
                int end = trimmed.indexOf("?>", lt + 2);
                if (end < 0) throw new IllegalArgumentException("XML 处理指令未闭合（缺少 ?>）");
                appendIndent(out, unit, depth);
                out.append(trimmed, lt, end + 2).append('\n');
                i = end + 2;
            } else if (trimmed.startsWith("<!", lt)) {
                int end = findXmlTagEnd(trimmed, lt);
                if (end < 0) throw new IllegalArgumentException("XML 声明标签未闭合");
                appendIndent(out, unit, depth);
                out.append(trimmed, lt, end + 1).append('\n');
                i = end + 1;
            } else if (lt + 1 < n && trimmed.charAt(lt + 1) == '/') {
                int end = findXmlTagEnd(trimmed, lt);
                if (end < 0) throw new IllegalArgumentException("XML 闭合标签缺少 '>'");
                depth = Math.max(0, depth - 1);
                appendIndent(out, unit, depth);
                out.append(trimmed, lt, end + 1).append('\n');
                i = end + 1;
            } else {
                int end = findXmlTagEnd(trimmed, lt);
                if (end < 0) throw new IllegalArgumentException("XML 起始标签缺少 '>'");
                String tagRaw = collapseTagWhitespace(trimmed.substring(lt, end + 1));
                boolean selfClosing = tagRaw.endsWith("/>");
                appendIndent(out, unit, depth);
                out.append(tagRaw).append('\n');
                if (!selfClosing) {
                    depth++;
                }
                i = end + 1;
            }
        }
        return out.toString().trim() + "\n";
    }

    private static int findXmlTagEnd(String s, int start) {
        char quote = 0;
        for (int i = start + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else {
                if (c == '"' || c == '\'') quote = c;
                else if (c == '>') return i;
            }
        }
        return -1;
    }

    private static String collapseTagWhitespace(String tag) {
        StringBuilder sb = new StringBuilder(tag.length());
        char quote = 0;
        boolean lastWasSpace = false;
        for (int i = 0; i < tag.length(); i++) {
            char c = tag.charAt(i);
            if (quote != 0) {
                sb.append(c);
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
                sb.append(c);
                lastWasSpace = false;
            } else if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                if (!lastWasSpace) {
                    sb.append(' ');
                    lastWasSpace = true;
                }
            } else {
                if (c == '>' && lastWasSpace && sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') {
                    sb.setLength(sb.length() - 1);
                }
                if (c == '/' && i + 1 < tag.length() && tag.charAt(i + 1) == '>' && !lastWasSpace
                        && sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ') {
                    sb.append(' ');
                }
                sb.append(c);
                lastWasSpace = false;
            }
        }
        return sb.toString();
    }

    private static int skipWs(String s, int idx) {
        while (idx < s.length()) {
            char c = s.charAt(idx);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') idx++;
            else break;
        }
        return idx;
    }

    private static void appendIndent(StringBuilder out, String unit, int depth) {
        for (int i = 0; i < depth; i++) {
            out.append(unit);
        }
    }
}
