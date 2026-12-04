package cn.xianhua.pocketkit.local;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import cn.xianhua.pocketkit.LocalToolsActivity;
import cn.xianhua.pocketkit.ToolUi;
import java.net.URI;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * D03 密钥生成与链接净化（100% 离线隐私工具）：
 * <ol>
 *   <li>基于 {@link SecureRandom} 生成高强度口令（可配长度/字符集/排易混字 + 信息熵评估）、UUID v4/v7、随机 Hex/Base64 密钥；</li>
 *   <li>跨平台分享链接离线提取并剥离追踪参数（utm_*、spm、vd_source、xsec_token、si、fbclid 等），支持剪贴板一键净化写回。</li>
 * </ol>
 */
public final class KeyCleanTool implements LocalTool {

    private static final SecureRandom RNG = new SecureRandom();
    private static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
    private static final String DIGITS = "0123456789";
    private static final String SYMBOLS = "!@#$%^&*()-_=+[]{}?";
    private static final String AMBIGUOUS = "0O1lI|`'\"";

    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s\\u3000\"'<>）)】》]+");

    private static final Set<String> TRACKING_EXACT = new HashSet<>(Arrays.asList(
            "spm", "spm_id_from", "from_spmid", "vd_source", "buvid", "is_story_h5",
            "mid", "plat_id", "share_from", "share_medium", "share_plat", "share_session_id",
            "share_source", "share_tag", "share_times", "share_token", "timestamp", "unique_k",
            "up_id", "bbid", "ts", "xsec_token", "xsec_source", "app_platform", "app_version",
            "share_from_user_hidden", "author_share", "xhsshare", "apptime", "shareRedId",
            "fbclid", "gclid", "dclid", "msclkid", "yclid", "mc_cid", "mc_eid", "igshid",
            "igsh", "si", "feature", "pp", "s", "t_id", "ref", "ref_src", "ref_url",
            "from", "isappinstalled", "scene", "clicktime", "enterid", "pass_ticket",
            "wx_header", "chksm", "mpshare", "srcid", "sharer_shareinfo", "sharer_shareinfo_first",
            "ad_od", "gx", "cu", "utm", "_wv", "_wwv", "source", "sourceType", "suid",
            "ut_sk", "un", "share_crt_v", "sp_tk", "cpp", "shareurl", "short_name", "bxsign",
            "sm", "app", "tk", "price", "bc_fl_src", "u_id", "sec_uid", "previous_page",
            "enter_from", "enter_method", "tt_from", "u_code", "did", "iid", "with_sec_did"
    ));

    private static final String[] TRACKING_PREFIXES = {
            "utm_", "spm_", "share_", "fb_", "mc_", "yclid", "oly_", "vero_", "_hs", "hsa_", "mtm_", "pk_"
    };

    @Override public String[] ids() { return new String[]{"D03"}; }

    @Override public Map<String, String> limitations() {
        return Collections.singletonMap("D03", "口令与密钥由系统加密级 SecureRandom 离线生成，链接净化在本地纯字符串处理，绝不联网上报。");
    }

    @Override public void install(LocalToolsActivity host) {
        // ---- 模块 1：分享链接离线净化器 ----
        section(host, "1. 分享链接离线净化（剔除追踪参数）");
        host.uiNote("粘贴包含 B站 / 小红书 / 抖音 / 淘宝 / 微信 / YouTube 等追踪参数的整段分享文案，自动提取链接并剥离追踪尾巴。");

        EditText linkInput = host.uiField("分享文案或原始链接", "粘贴整段分享文字或带 utm_/vd_source/spm 的链接");
        linkInput.setMinLines(3);

        host.uiButton("一键读取剪贴板 → 净化 → 写回剪贴板", () -> {
            ClipboardManager cm = (ClipboardManager) host.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip().getItemCount() == 0) {
                host.uiFail(new IllegalStateException("剪贴板为空，请先复制需要净化的链接"));
                return;
            }
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(host);
            String raw = text == null ? "" : text.toString();
            linkInput.setText(raw);
            CleanResult result = cleanTextLinks(raw);
            if (result.cleanedUrls.isEmpty()) {
                host.uiShow("剪贴板文本中未识别到 http/https 链接。");
                return;
            }
            String joined = String.join("\n", result.cleanedUrls);
            cm.setPrimaryClip(ClipData.newPlainText("净化链接", joined));
            Toast.makeText(host, "已净化并写回剪贴板（剔除 " + result.removedParams.size() + " 项追踪参数）", Toast.LENGTH_SHORT).show();
            host.uiShow(result.formatReport() + "\n\n✅ 干净链接已自动写回剪贴板。");
        });

        host.uiButton("净化上方输入框中的链接", () -> {
            String raw = linkInput.getText().toString().trim();
            if (raw.isEmpty()) {
                host.uiFail(new IllegalArgumentException("请先输入或粘贴包含链接的文本"));
                return;
            }
            CleanResult result = cleanTextLinks(raw);
            if (result.cleanedUrls.isEmpty()) {
                host.uiShow("未在文本中找到 http:// 或 https:// 链接。");
                return;
            }
            host.uiShow(result.formatReport());
        });

        // ---- 模块 2：高强度密码与密钥工厂 ----
        host.uiGap();
        section(host, "2. 高强度密码与开发密钥生成");

        EditText lenField = host.uiField("口令长度（8 ~ 64）", "16");
        lenField.setText("16");

        LinearLayout checks = host.uiContainer();
        checks.setPadding(host.uiDp(12), host.uiDp(8), host.uiDp(12), host.uiDp(8));
        checks.setBackground(ToolUi.fill(host.uiSurface(), host.uiDp(14), Color.argb(40, 128, 145, 175), host.uiDp(1)));
        CheckBox cbUpper = addCheck(host, checks, "大写字母 (A-Z)", true);
        CheckBox cbLower = addCheck(host, checks, "小写字母 (a-z)", true);
        CheckBox cbDigits = addCheck(host, checks, "数字 (0-9)", true);
        CheckBox cbSymbols = addCheck(host, checks, "常用符号 (!@#...)", true);
        CheckBox cbNoAmbiguous = addCheck(host, checks, "排除易混淆字符 (0/O/1/l/I)", true);

        host.uiButton("生成 5 组高强度随机密码（含信息熵评估）", () -> {
            int len = parseInt(lenField.getText().toString(), 16);
            if (len < 8 || len > 64) {
                host.uiFail(new IllegalArgumentException("长度需在 8 到 64 之间"));
                return;
            }
            String pool = buildCharset(cbUpper.isChecked(), cbLower.isChecked(), cbDigits.isChecked(),
                    cbSymbols.isChecked(), cbNoAmbiguous.isChecked());
            if (pool.isEmpty()) {
                host.uiFail(new IllegalArgumentException("请至少勾选一种字符集"));
                return;
            }
            double entropy = len * (Math.log(pool.length()) / Math.log(2.0));
            String level = entropy >= 100 ? "极强（抗离线暴力破解）"
                    : entropy >= 75 ? "强"
                    : entropy >= 55 ? "中等" : "偏弱（建议增加长度或字符种类）";
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.US, "字符池：%d 种 · 长度：%d · 信息熵：%.1f bits（%s）\n\n",
                    pool.length(), len, entropy, level));
            String first = "";
            for (int i = 1; i <= 5; i++) {
                String pwd = generatePassword(len, pool, cbUpper.isChecked(), cbLower.isChecked(),
                        cbDigits.isChecked(), cbSymbols.isChecked(), cbNoAmbiguous.isChecked());
                if (i == 1) first = pwd;
                sb.append(i).append(". ").append(pwd).append('\n');
            }
            ClipboardManager cm = (ClipboardManager) host.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && !first.isEmpty()) {
                cm.setPrimaryClip(ClipData.newPlainText("随机密码", first));
                sb.append("\n✅ 已自动复制第 1 组密码到剪贴板。");
            }
            host.uiShow(sb.toString());
        });

        host.uiButton("生成开发密钥包（UUID v4 / v7 + Hex256 + Base64URL）", () -> {
            String uuidV4 = UUID.randomUUID().toString();
            String uuidV7 = generateUuidV7();
            byte[] k16 = new byte[16];
            byte[] k32 = new byte[32];
            RNG.nextBytes(k16);
            RNG.nextBytes(k32);
            String hex128 = toHex(k16);
            String hex256 = toHex(k32);
            String b64Token = Base64.getUrlEncoder().withoutPadding().encodeToString(k32);
            String out = "UUID v4（随机）：\n" + uuidV4
                    + "\n\nUUID v7（毫秒时间有序，RFC 9562）：\n" + uuidV7
                    + "\n\n128-bit Hex 密钥：\n" + hex128
                    + "\n\n256-bit Hex 密钥：\n" + hex256
                    + "\n\n256-bit Base64URL Token：\n" + b64Token;
            host.uiShow(out);
        });
    }

    // ---------------- 净化逻辑（公开静态便于单元测试） ----------------

    public static final class CleanResult {
        public final List<String> cleanedUrls;
        public final List<String> removedParams;

        CleanResult(List<String> cleanedUrls, List<String> removedParams) {
            this.cleanedUrls = cleanedUrls;
            this.removedParams = removedParams;
        }

        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            sb.append("【净化后的干净链接】\n");
            for (String u : cleanedUrls) sb.append(u).append('\n');
            sb.append("\n共提取 ").append(cleanedUrls.size()).append(" 条链接，剥离 ")
                    .append(removedParams.size()).append(" 个追踪参数");
            if (!removedParams.isEmpty()) {
                sb.append("：\n").append(String.join(", ", removedParams));
            }
            return sb.toString().trim();
        }
    }

    public static CleanResult cleanTextLinks(String text) {
        List<String> urls = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        if (text == null || text.isEmpty()) return new CleanResult(urls, removed);
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            String raw = trimTrailingPunct(m.group());
            String cleaned = cleanSingleUrl(raw, removed);
            if (!urls.contains(cleaned)) urls.add(cleaned);
        }
        return new CleanResult(urls, removed);
    }

    public static String cleanSingleUrl(String rawUrl, List<String> removedOut) {
        try {
            URI uri = URI.create(rawUrl);
            String rawQuery = uri.getRawQuery();
            if (rawQuery == null || rawQuery.isEmpty()) return rawUrl;
            List<String> kept = new ArrayList<>();
            for (String pair : rawQuery.split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                String key = eq >= 0 ? pair.substring(0, eq) : pair;
                if (isTrackingParam(key)) {
                    if (removedOut != null && !removedOut.contains(key)) removedOut.add(key);
                } else {
                    kept.add(pair);
                }
            }
            StringBuilder rebuilt = new StringBuilder();
            if (uri.getScheme() != null) rebuilt.append(uri.getScheme()).append("://");
            if (uri.getRawAuthority() != null) rebuilt.append(uri.getRawAuthority());
            if (uri.getRawPath() != null) rebuilt.append(uri.getRawPath());
            if (!kept.isEmpty()) rebuilt.append('?').append(String.join("&", kept));
            if (uri.getRawFragment() != null && !uri.getRawFragment().isEmpty()) {
                rebuilt.append('#').append(uri.getRawFragment());
            }
            return rebuilt.toString();
        } catch (Exception ignored) {
            return rawUrl;
        }
    }

    public static boolean isTrackingParam(String key) {
        if (key == null || key.isEmpty()) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        if (TRACKING_EXACT.contains(lower) || TRACKING_EXACT.contains(key)) return true;
        for (String prefix : TRACKING_PREFIXES) {
            if (lower.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String trimTrailingPunct(String url) {
        int end = url.length();
        while (end > 0) {
            char c = url.charAt(end - 1);
            if (c == '.' || c == ',' || c == ';' || c == '!' || c == '。' || c == '，' || c == '！') end--;
            else break;
        }
        return url.substring(0, end);
    }

    // ---------------- 密码与 UUID v7 生成 ----------------

    private static String buildCharset(boolean u, boolean l, boolean d, boolean s, boolean noAmb) {
        StringBuilder raw = new StringBuilder();
        if (u) raw.append(UPPER);
        if (l) raw.append(LOWER);
        if (d) raw.append(DIGITS);
        if (s) raw.append(SYMBOLS);
        if (!noAmb) return raw.toString();
        StringBuilder filtered = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (AMBIGUOUS.indexOf(c) < 0) filtered.append(c);
        }
        return filtered.toString();
    }

    private static String generatePassword(int len, String pool, boolean u, boolean l, boolean d, boolean s, boolean noAmb) {
        List<Character> chars = new ArrayList<>(len);
        addOneRequired(chars, u ? UPPER : "", noAmb);
        addOneRequired(chars, l ? LOWER : "", noAmb);
        addOneRequired(chars, d ? DIGITS : "", noAmb);
        addOneRequired(chars, s ? SYMBOLS : "", noAmb);
        while (chars.size() < len) {
            chars.add(pool.charAt(RNG.nextInt(pool.length())));
        }
        Collections.shuffle(chars, RNG);
        StringBuilder sb = new StringBuilder(len);
        for (char c : chars) sb.append(c);
        return sb.toString();
    }

    private static void addOneRequired(List<Character> out, String group, boolean noAmb) {
        if (group.isEmpty()) return;
        StringBuilder valid = new StringBuilder();
        for (int i = 0; i < group.length(); i++) {
            char c = group.charAt(i);
            if (!noAmb || AMBIGUOUS.indexOf(c) < 0) valid.append(c);
        }
        if (valid.length() > 0) out.add(valid.charAt(RNG.nextInt(valid.length())));
    }

    /** RFC 9562 标准 UUID v7：高 48 位为 Unix 毫秒时间戳 + version 7 + variant 10 + 74 位加密随机。 */
    public static String generateUuidV7() {
        long ms = System.currentTimeMillis();
        byte[] rand = new byte[10];
        RNG.nextBytes(rand);
        long msb = (ms << 16)
                | (0x7000L)
                | (((rand[0] & 0x0FL) << 8) | (rand[1] & 0xFFL));
        long lsb = 0x8000000000000000L;
        long lowRand = 0L;
        for (int i = 2; i < 10; i++) {
            lowRand = (lowRand << 8) | (rand[i] & 0xFFL);
        }
        lsb |= (lowRand & 0x3FFFFFFFFFFFFFFFL);
        return new UUID(msb, lsb).toString();
    }

    private static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static int parseInt(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception ignored) { return fallback; }
    }

    private static void section(LocalToolsActivity host, String title) {
        TextView tv = new TextView(host);
        tv.setText(title);
        ToolUi.text(tv, host.uiInk(), 16);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(0, host.uiDp(8), 0, host.uiDp(4));
        host.uiAdd(tv);
    }

    private static CheckBox addCheck(LocalToolsActivity host, LinearLayout parent, String text, boolean checked) {
        CheckBox cb = new CheckBox(host);
        cb.setText(text);
        cb.setChecked(checked);
        ToolUi.text(cb, host.uiInk(), 14);
        parent.addView(cb);
        return cb;
    }
}
