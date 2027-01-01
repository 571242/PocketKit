package cn.xianhua.pocketkit.vault;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight single-block credential field suggester.
 *
 * <p>Operates strictly on the lines explicitly selected by the user inside a Secure Note.
 * Never auto-splits an entire document and never persists anything without explicit manual review.
 */
public final class CredentialFieldSuggester {

    private static final Pattern URL_PATTERN = Pattern.compile("(?i)^(https?://\\S+|www\\.\\S+)$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Pattern LEADING_BULLET = Pattern.compile("^(?:[-*•·]+|\\d+[.)、])\\s+");
    private static final Pattern HEADING_PREFIX = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final Pattern BRACKET_TITLE = Pattern.compile("^(?:\\[([^\\]]+)]|【([^】]+)】)$");

    private static final Set<String> TITLE_KEYS = Set.of(
            "title", "name", "site", "service", "app", "platform", "system", "project",
            "标题", "名称", "平台", "网站", "应用", "服务", "项目", "系统", "站点");

    private static final Set<String> USERNAME_KEYS = Set.of(
            "username", "user", "user name", "account", "acct", "login", "id", "uid",
            "email", "e-mail", "mail", "phone", "mobile", "tel",
            "用户名", "账号", "帐号", "账户", "登录名", "登录账号", "登录帐号", "邮箱", "电子邮箱",
            "手机号", "手机", "电话", "工号", "学号");

    private static final Set<String> PASSWORD_KEYS = Set.of(
            "password", "passwd", "pass", "pwd", "passcode", "secret", "login password",
            "密码", "口令", "登录密码", "开机密码", "访问密码");

    private static final Set<String> URL_KEYS = Set.of(
            "url", "link", "web", "website", "host", "domain", "address", "uri", "homepage",
            "网址", "链接", "地址", "域名", "入口", "官网", "登录地址", "网站地址");

    private static final Set<String> CATEGORY_KEYS = Set.of(
            "category", "group", "folder", "tag", "tags", "type",
            "分类", "分组", "标签", "类别");

    private static final Set<String> NOTES_KEYS = Set.of(
            "note", "notes", "remark", "remarks", "memo", "comment", "comments", "desc", "description",
            "备注", "说明", "附注", "描述", "其他");

    private CredentialFieldSuggester() {
    }

    /**
     * Suggests candidate structured fields from a single user-selected block of lines.
     */
    public static Suggestion suggest(List<String> selectedLines) {
        if (selectedLines == null || selectedLines.isEmpty()) {
            return new Suggestion("", "", "", "", "", "", Collections.emptyMap(), "");
        }

        String rawSelection = String.join("\n", selectedLines);
        String title = "";
        String username = "";
        String password = "";
        String url = "";
        String category = "";
        List<String> noteLines = new ArrayList<>();
        Map<String, String> customFields = new LinkedHashMap<>();

        boolean seenKeyValue = false;

        for (String rawLine : selectedLines) {
            if (rawLine == null) {
                continue;
            }
            String cleaned = SecureNoteLineEditor.stripExtractedMarker(rawLine).trim();
            if (cleaned.isEmpty()) {
                continue;
            }

            // Markdown heading -> candidate title
            Matcher heading = HEADING_PREFIX.matcher(cleaned);
            if (heading.matches()) {
                String candidate = heading.group(1).trim();
                if (title.isEmpty()) {
                    title = candidate;
                } else {
                    noteLines.add(candidate);
                }
                continue;
            }

            // Strip common list bullets (-, *, •, 1.)
            cleaned = LEADING_BULLET.matcher(cleaned).replaceFirst("").trim();
            if (cleaned.isEmpty()) {
                continue;
            }

            // Bracketed title like [GitHub] or 【公司内网】
            Matcher bracket = BRACKET_TITLE.matcher(cleaned);
            if (bracket.matches()) {
                String candidate = (bracket.group(1) != null ? bracket.group(1) : bracket.group(2)).trim();
                if (title.isEmpty()) {
                    title = candidate;
                } else {
                    noteLines.add(cleaned);
                }
                continue;
            }

            // Bare URL line (must check BEFORE key:value so "https://..." isn't split at ':')
            if (URL_PATTERN.matcher(cleaned).matches()) {
                if (url.isEmpty()) {
                    url = cleaned;
                } else {
                    noteLines.add(cleaned);
                }
                continue;
            }

            // Try key-value split on ':', '：', '=', or '\t'
            KeyValue kv = splitKeyValue(cleaned);
            if (kv != null) {
                seenKeyValue = true;
                String normalizedKey = normalizeKey(kv.key);
                String value = kv.value;

                if (TITLE_KEYS.contains(normalizedKey)) {
                    if (title.isEmpty()) {
                        title = value;
                    } else {
                        putUniqueCustomField(customFields, kv.key, value);
                    }
                } else if (USERNAME_KEYS.contains(normalizedKey)) {
                    if (username.isEmpty()) {
                        username = value;
                    } else {
                        putUniqueCustomField(customFields, kv.key, value);
                    }
                } else if (PASSWORD_KEYS.contains(normalizedKey)) {
                    if (password.isEmpty()) {
                        password = value;
                    } else {
                        putUniqueCustomField(customFields, kv.key, value);
                    }
                } else if (URL_KEYS.contains(normalizedKey)) {
                    if (url.isEmpty()) {
                        url = value;
                    } else {
                        putUniqueCustomField(customFields, kv.key, value);
                    }
                } else if (CATEGORY_KEYS.contains(normalizedKey)) {
                    if (category.isEmpty()) {
                        category = value;
                    } else {
                        putUniqueCustomField(customFields, kv.key, value);
                    }
                } else if (NOTES_KEYS.contains(normalizedKey)) {
                    noteLines.add(value);
                } else {
                    putUniqueCustomField(customFields, kv.key, value);
                }
                continue;
            }

            // Bare email line
            if (EMAIL_PATTERN.matcher(cleaned).matches()) {
                if (username.isEmpty()) {
                    username = cleaned;
                } else {
                    noteLines.add(cleaned);
                }
                continue;
            }

            // First short unlabeled line before any key-value pair -> candidate title
            if (title.isEmpty() && !seenKeyValue && cleaned.length() <= 64) {
                title = cleaned;
            } else {
                noteLines.add(cleaned);
            }
        }

        // Fallback title from URL host if still empty
        if (title.isEmpty() && !url.isEmpty()) {
            title = hostFallbackTitle(url);
        }

        String notes = String.join("\n", noteLines);
        return new Suggestion(title, username, password, url, category, notes, customFields, rawSelection);
    }

    /**
     * Convenience overload accepting a multi-line string block.
     */
    public static Suggestion suggest(String selectedBlock) {
        return suggest(SecureNoteLineEditor.splitLines(selectedBlock));
    }

    private static KeyValue splitKeyValue(String line) {
        int sepIndex = -1;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == ':' || ch == '：' || ch == '=' || ch == '\t') {
                sepIndex = i;
                break;
            }
        }
        if (sepIndex <= 0) {
            return null;
        }
        String key = line.substring(0, sepIndex).trim();
        String value = line.substring(sepIndex + 1).trim();
        // Avoid treating a long prose sentence with a colon as a key-value label
        if (key.isEmpty() || key.length() > 32 || value.isEmpty()) {
            return null;
        }
        // Guard against scheme-like prefixes (e.g., "http", "https", "ftp")
        String lowerKey = key.toLowerCase(Locale.ROOT);
        if ((lowerKey.equals("http") || lowerKey.equals("https") || lowerKey.equals("ftp"))
                && value.startsWith("//")) {
            return null;
        }
        return new KeyValue(key, value);
    }

    private static String normalizeKey(String key) {
        return key.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-]+", " ");
    }

    private static void putUniqueCustomField(Map<String, String> map, String key, String value) {
        String base = key.trim();
        if (!map.containsKey(base)) {
            map.put(base, value);
            return;
        }
        int suffix = 2;
        while (map.containsKey(base + " (" + suffix + ")")) {
            suffix++;
        }
        map.put(base + " (" + suffix + ")", value);
    }

    private static String hostFallbackTitle(String url) {
        String s = url.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int port = s.indexOf(':');
        if (port >= 0) {
            s = s.substring(0, port);
        }
        if (s.toLowerCase(Locale.ROOT).startsWith("www.")) {
            s = s.substring(4);
        }
        return s;
    }

    private static final class KeyValue {
        final String key;
        final String value;

        KeyValue(String key, String value) {
            this.key = key;
            this.value = value;
        }
    }

    /**
     * Candidate fields suggested from a user-selected block.
     *
     * <p>{@link #toString()} intentionally omits secret values so nothing leaks to logs.
     */
    public static final class Suggestion {
        private final String title;
        private final String username;
        private final String password;
        private final String url;
        private final String category;
        private final String notes;
        private final Map<String, String> customFields;
        private final String rawSelection;

        Suggestion(
                String title,
                String username,
                String password,
                String url,
                String category,
                String notes,
                Map<String, String> customFields,
                String rawSelection) {
            this.title = title;
            this.username = username;
            this.password = password;
            this.url = url;
            this.category = category;
            this.notes = notes;
            this.customFields = Collections.unmodifiableMap(new LinkedHashMap<>(customFields));
            this.rawSelection = rawSelection;
        }

        public String getTitle() {
            return title;
        }

        public String getUsername() {
            return username;
        }

        public String getPassword() {
            return password;
        }

        public String getUrl() {
            return url;
        }

        public String getCategory() {
            return category;
        }

        public String getNotes() {
            return notes;
        }

        public Map<String, String> getCustomFields() {
            return customFields;
        }

        public String getRawSelection() {
            return rawSelection;
        }

        @Override
        public String toString() {
            return "Suggestion{hasTitle=" + !title.isEmpty()
                    + ", hasUsername=" + !username.isEmpty()
                    + ", hasPassword=" + !password.isEmpty()
                    + ", hasUrl=" + !url.isEmpty()
                    + ", customFieldCount=" + customFields.size()
                    + ", redacted=true}";
        }
    }
}
