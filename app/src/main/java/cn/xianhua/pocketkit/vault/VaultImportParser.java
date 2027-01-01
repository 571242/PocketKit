package cn.xianhua.pocketkit.vault;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Assisted parser for migrating raw plaintext notes/credentials into editable {@link Candidate}
 * drafts.
 *
 * <p>This parser NEVER persists entries automatically. Every candidate must be explicitly
 * reviewed, optionally edited, and confirmed by the user before saving into {@link VaultStore}.
 */
public final class VaultImportParser {

    private VaultImportParser() {
    }

    public static final class Candidate {
        public boolean selected = true;
        public VaultEntry.Type type;
        public String title;
        public String username;
        public String password;
        public String url;
        public String category;
        public String notes;
        public final Map<String, String> customFields = new LinkedHashMap<>();

        public Candidate(
                VaultEntry.Type type,
                String title,
                String username,
                String password,
                String url,
                String category,
                String notes) {
            this.type = type == null ? VaultEntry.Type.SECURE_NOTE : type;
            this.title = title == null ? "" : title;
            this.username = username == null ? "" : username;
            this.password = password == null ? "" : password;
            this.url = url == null ? "" : url;
            this.category = category == null ? "" : category;
            this.notes = notes == null ? "" : notes;
        }

        public VaultEntry toVaultEntry() {
            String safeTitle = title == null || title.trim().isEmpty() ? "导入条目" : title.trim();
            VaultEntry.Builder builder = type == VaultEntry.Type.CREDENTIAL
                    ? VaultEntry.newCredential(safeTitle)
                    : VaultEntry.newSecureNote(safeTitle);
            builder.username(username == null ? "" : username.trim())
                    .password(password == null ? "" : password)
                    .url(url == null ? "" : url.trim())
                    .category(category == null ? "" : category.trim())
                    .notes(notes == null ? "" : notes.trim());
            for (Map.Entry<String, String> entry : customFields.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().trim().isEmpty()) {
                    builder.customField(entry.getKey().trim(), entry.getValue() == null ? "" : entry.getValue());
                }
            }
            return builder.build();
        }
    }

    /**
     * Parses pasted plaintext into a list of editable draft candidates split by blank lines
     * or separator lines ({@code ---}).
     */
    public static List<Candidate> parseDrafts(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String normalized = rawText.replace("\r\n", "\n").replace('\r', '\n');
        List<List<String>> blocks = splitBlocks(normalized);
        List<Candidate> results = new ArrayList<>(blocks.size());
        int index = 1;
        for (List<String> block : blocks) {
            Candidate candidate = parseBlock(block, index++);
            if (candidate != null) {
                results.add(candidate);
            }
        }
        return results;
    }

    private static List<List<String>> splitBlocks(String text) {
        List<List<String>> blocks = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.matches("^-{3,}$") || trimmed.matches("^={3,}$")) {
                if (!current.isEmpty()) {
                    blocks.add(current);
                    current = new ArrayList<>();
                }
            } else {
                current.add(trimmed);
            }
        }
        if (!current.isEmpty()) {
            blocks.add(current);
        }
        return blocks;
    }

    private static Candidate parseBlock(List<String> lines, int index) {
        if (lines.isEmpty()) {
            return null;
        }
        String title = "";
        String username = "";
        String password = "";
        String url = "";
        String category = "";
        StringBuilder notes = new StringBuilder();
        Map<String, String> extras = new LinkedHashMap<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int sep = findSeparator(line);
            if (sep > 0) {
                String rawKey = line.substring(0, sep).trim();
                String val = line.substring(sep + 1).trim();
                String key = rawKey.toLowerCase(Locale.ROOT);
                if (isTitleKey(key)) {
                    if (title.isEmpty()) title = val;
                    else appendNote(notes, line);
                } else if (isUsernameKey(key)) {
                    if (username.isEmpty()) username = val;
                    else extras.put(rawKey, val);
                } else if (isPasswordKey(key)) {
                    if (password.isEmpty()) password = val;
                    else extras.put(rawKey, val);
                } else if (isUrlKey(key)) {
                    if (url.isEmpty()) url = val;
                    else extras.put(rawKey, val);
                } else if (isCategoryKey(key)) {
                    if (category.isEmpty()) category = val;
                    else extras.put(rawKey, val);
                } else if (isNotesKey(key)) {
                    appendNote(notes, val);
                } else if (line.startsWith("http://") || line.startsWith("https://")) {
                    if (url.isEmpty()) url = line;
                    else appendNote(notes, line);
                } else {
                    appendNote(notes, line);
                }
            } else if (line.startsWith("http://") || line.startsWith("https://")) {
                if (url.isEmpty()) url = line;
                else appendNote(notes, line);
            } else if (i == 0 && title.isEmpty()) {
                title = line;
            } else {
                appendNote(notes, line);
            }
        }

        if (title.isEmpty()) {
            title = !url.isEmpty() ? url : (!username.isEmpty() ? username : "导入草稿 #" + index);
        }
        VaultEntry.Type suggestedType = (!username.isEmpty() || !password.isEmpty())
                ? VaultEntry.Type.CREDENTIAL
                : VaultEntry.Type.SECURE_NOTE;
        Candidate candidate = new Candidate(
                suggestedType,
                title,
                username,
                password,
                url,
                category,
                notes.toString());
        candidate.customFields.putAll(extras);
        return candidate;
    }

    private static int findSeparator(String line) {
        if (line.startsWith("http://") || line.startsWith("https://")) {
            return -1;
        }
        int colon = line.indexOf(':');
        int cnColon = line.indexOf('：');
        int eq = line.indexOf('=');
        int best = -1;
        if (colon > 0 && colon <= 24) best = colon;
        if (cnColon > 0 && cnColon <= 24 && (best < 0 || cnColon < best)) best = cnColon;
        if (eq > 0 && eq <= 24 && (best < 0 || eq < best)) best = eq;
        return best;
    }

    private static boolean isTitleKey(String k) {
        return k.equals("title") || k.equals("name") || k.equals("site") || k.equals("service")
                || k.equals("标题") || k.equals("名称") || k.equals("网站") || k.equals("应用") || k.equals("平台");
    }

    private static boolean isUsernameKey(String k) {
        return k.equals("user") || k.equals("username") || k.equals("account") || k.equals("login")
                || k.equals("email") || k.equals("mail") || k.equals("phone")
                || k.equals("账号") || k.equals("帐号") || k.equals("用户名") || k.equals("邮箱") || k.equals("手机");
    }

    private static boolean isPasswordKey(String k) {
        return k.equals("pass") || k.equals("password") || k.equals("pwd") || k.equals("secret") || k.equals("pin")
                || k.equals("密码") || k.equals("口令") || k.equals("密钥");
    }

    private static boolean isUrlKey(String k) {
        return k.equals("url") || k.equals("link") || k.equals("website") || k.equals("host")
                || k.equals("网址") || k.equals("链接") || k.equals("地址");
    }

    private static boolean isCategoryKey(String k) {
        return k.equals("category") || k.equals("folder") || k.equals("group") || k.equals("tag")
                || k.equals("分类") || k.equals("分组") || k.equals("目录") || k.equals("标签");
    }

    private static boolean isNotesKey(String k) {
        return k.equals("note") || k.equals("notes") || k.equals("memo") || k.equals("remark")
                || k.equals("备注") || k.equals("说明") || k.equals("笔记");
    }

    private static void appendNote(StringBuilder sb, String line) {
        if (line == null || line.isEmpty()) return;
        if (sb.length() > 0) sb.append('\n');
        sb.append(line);
    }
}
