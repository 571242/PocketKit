package cn.xianhua.pocketkit.local;

import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import cn.xianhua.pocketkit.LocalToolsActivity;
import cn.xianhua.pocketkit.ToolUi;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * D02 开发者编码工作台（100% 本机离线运行）：
 * <ol>
 *   <li>Unix 时间戳与多时区互转；</li>
 *   <li>JWT 离线拆解、过期校验与 HS256/384/512 验签；</li>
 *   <li>JSON 美化/压缩/转义 & URL 参数拆解编解码；</li>
 *   <li>正则表达式实时彩色高亮调试与多算法文本哈希/HMAC。</li>
 * </ol>
 */
public final class DevWorkbenchTool implements LocalTool {

    private static final String[] TABS = {"时间戳", "JWT 透视", "JSON/URL", "正则/哈希"};

    @Override public String[] ids() { return new String[]{"D02"}; }

    @Override public Map<String, String> limitations() {
        return Collections.singletonMap("D02", "全部解码、JSON 处理、JWT 验签与正则匹配均在本机离线完成，不会上传任何密钥或报文。");
    }

    @Override public void install(LocalToolsActivity host) {
        LinearLayout tabBar = new LinearLayout(host);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(host.uiDp(4), host.uiDp(4), host.uiDp(4), host.uiDp(4));
        tabBar.setBackground(ToolUi.fill(host.uiSurface(), host.uiDp(14), Color.TRANSPARENT, 0));
        host.uiAdd(tabBar);

        TextView[] buttons = new TextView[TABS.length];
        LinearLayout[] panels = new LinearLayout[TABS.length];
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            TextView tv = new TextView(host);
            tv.setText(TABS[i]);
            tv.setTextSize(12.5f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(host.uiDp(4), host.uiDp(9), host.uiDp(4), host.uiDp(9));
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            buttons[i] = tv;
            tabBar.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));

            LinearLayout panel = host.uiContainer();
            panel.setPadding(0, host.uiDp(10), 0, 0);
            panels[i] = panel;

            tv.setOnClickListener(v -> selectTab(host, buttons, panels, idx));
        }

        buildTimestampPanel(host, panels[0]);
        buildJwtPanel(host, panels[1]);
        buildJsonUrlPanel(host, panels[2]);
        buildRegexHashPanel(host, panels[3]);

        selectTab(host, buttons, panels, 0);
    }

    private static void selectTab(LocalToolsActivity host, TextView[] buttons, LinearLayout[] panels, int active) {
        for (int i = 0; i < buttons.length; i++) {
            boolean on = (i == active);
            buttons[i].setTextColor(on ? Color.WHITE : host.uiMuted());
            buttons[i].setBackground(on ? ToolUi.fill(host.uiAccent(), host.uiDp(10), Color.TRANSPARENT, 0) : null);
            panels[i].setVisibility(on ? View.VISIBLE : View.GONE);
        }
    }

    // ---------------- Tab 0: 时间戳与多时区 ----------------

    private static void buildTimestampPanel(LocalToolsActivity host, LinearLayout panel) {
        TextView nowView = makeCardText(host, "");
        panel.addView(nowView);
        Runnable refreshNow = () -> {
            long ms = System.currentTimeMillis();
            nowView.setText("当前秒级时间戳：" + (ms / 1000L)
                    + "\n当前毫秒时间戳：" + ms
                    + "\n本地时间：" + formatTime(ms, TimeZone.getDefault())
                    + "\nUTC 时间：" + formatTime(ms, TimeZone.getTimeZone("UTC")));
        };
        refreshNow.run();

        EditText input = makeField(host, panel, "输入时间戳（10位秒 / 13位毫秒）或日期时间", "如 1735689600 或 2026-01-01 08:00:00");
        addPanelButton(host, panel, "刷新当前时间", () -> {
            refreshNow.run();
            host.uiShow(nowView.getText().toString());
        });
        addPanelButton(host, panel, "智能互转（时间戳 ⇄ 日期多时区）", () -> {
            String raw = input.getText().toString().trim();
            if (raw.isEmpty()) {
                refreshNow.run();
                host.uiShow(nowView.getText().toString());
                return;
            }
            if (raw.matches("-?\\d{9,16}")) {
                long num = Long.parseLong(raw);
                long ms = Math.abs(num) < 100_000_000_000L ? num * 1000L : num;
                String res = "识别为：" + (Math.abs(num) < 100_000_000_000L ? "秒级 (s)" : "毫秒级 (ms)")
                        + "\n秒级：" + (ms / 1000L)
                        + "\n毫秒级：" + ms
                        + "\n\n北京时间 (UTC+8)：" + formatTime(ms, TimeZone.getTimeZone("Asia/Shanghai"))
                        + "\nUTC 标准时间：" + formatTime(ms, TimeZone.getTimeZone("UTC"))
                        + "\n东京时间 (UTC+9)：" + formatTime(ms, TimeZone.getTimeZone("Asia/Tokyo"))
                        + "\n纽约时间 (US/East)：" + formatTime(ms, TimeZone.getTimeZone("America/New_York"));
                host.uiShow(res);
                return;
            }
            Date parsed = parseFlexibleDate(raw);
            if (parsed == null) {
                host.uiFail(new IllegalArgumentException("无法识别日期格式，支持 yyyy-MM-dd HH:mm:ss 或 yyyy-MM-dd"));
                return;
            }
            long ms = parsed.getTime();
            host.uiShow("解析时间：" + formatTime(ms, TimeZone.getDefault())
                    + "\nUnix 秒级：" + (ms / 1000L)
                    + "\nUnix 毫秒：" + ms
                    + "\nISO-8601 (UTC)：" + formatIsoUtc(ms));
        });
    }

    // ---------------- Tab 1: JWT 离线拆解与验签 ----------------

    private static void buildJwtPanel(LocalToolsActivity host, LinearLayout panel) {
        EditText jwtInput = makeField(host, panel, "JWT Token（自动忽略 Bearer 前缀）", "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...");
        jwtInput.setMinLines(3);
        EditText secretInput = makeField(host, panel, "可选 HMAC 验签密钥（支持 HS256 / HS384 / HS512）", "留空则仅解码不验签");

        addPanelButton(host, panel, "拆解 JWT 并校验有效期 / 签名", () -> {
            String raw = jwtInput.getText().toString().trim();
            if (raw.regionMatches(true, 0, "Bearer ", 0, 7)) raw = raw.substring(7).trim();
            String[] parts = raw.split("\\.");
            if (parts.length < 2 || parts.length > 3) {
                host.uiFail(new IllegalArgumentException("不是合法的 JWT 结构（应包含 2 或 3 段点分隔 Base64URL）"));
                return;
            }
            String headerJson = decodeBase64Url(parts[0]);
            String payloadJson = decodeBase64Url(parts[1]);
            JSONObject header = new JSONObject(headerJson);
            JSONObject payload = new JSONObject(payloadJson);

            StringBuilder sb = new StringBuilder();
            String alg = header.optString("alg", "未知");
            sb.append("【签名与有效期结论】\n");
            sb.append("算法 alg：").append(alg).append(" · 类型 typ：").append(header.optString("typ", "JWT")).append('\n');

            long nowSec = System.currentTimeMillis() / 1000L;
            if (payload.has("exp")) {
                long exp = payload.optLong("exp", 0L);
                long diff = exp - nowSec;
                sb.append("过期时间 exp：").append(formatTime(exp * 1000L, TimeZone.getDefault()));
                if (diff < 0) sb.append("  ❌ 已过期（").append(humanDuration(-diff)).append("前）\n");
                else sb.append("  ✅ 有效（剩余 ").append(humanDuration(diff)).append("）\n");
            }
            if (payload.has("iat")) {
                sb.append("签发时间 iat：").append(formatTime(payload.optLong("iat", 0L) * 1000L, TimeZone.getDefault())).append('\n');
            }
            if (payload.has("nbf")) {
                long nbf = payload.optLong("nbf", 0L);
                sb.append("生效时间 nbf：").append(formatTime(nbf * 1000L, TimeZone.getDefault()))
                        .append(nowSec < nbf ? "（尚未生效）" : "（已生效）").append('\n');
            }

            String secret = secretInput.getText().toString();
            if (!secret.isEmpty() && parts.length == 3) {
                String verify = verifyJwtHmac(alg, parts[0] + "." + parts[1], parts[2], secret);
                sb.append("HMAC 验签：").append(verify).append('\n');
            }
            sb.append("\n【Header】\n").append(header.toString(2));
            sb.append("\n\n【Payload】\n").append(payload.toString(2));
            host.uiShow(sb.toString());
        });
    }

    // ---------------- Tab 2: JSON & URL ----------------

    private static void buildJsonUrlPanel(LocalToolsActivity host, LinearLayout panel) {
        EditText input = makeField(host, panel, "JSON 文本或完整 URL", "输入 JSON 或 https://example.com/path?a=1&b=%E4%B8%AD%E6%96%87");
        input.setMinLines(4);

        addPanelButton(host, panel, "JSON 格式化美化（2 空格缩进）", () -> {
            String raw = input.getText().toString().trim();
            Object parsed = new JSONTokener(raw).nextValue();
            if (parsed instanceof JSONObject) {
                String pretty = ((JSONObject) parsed).toString(2);
                input.setText(pretty);
                host.uiShow(pretty);
            } else if (parsed instanceof JSONArray) {
                String pretty = ((JSONArray) parsed).toString(2);
                input.setText(pretty);
                host.uiShow(pretty);
            } else {
                host.uiFail(new IllegalArgumentException("输入内容不是 JSON 对象或数组"));
            }
        });

        addPanelButton(host, panel, "JSON 压缩单行 / 去转义", () -> {
            String raw = input.getText().toString().trim();
            if (raw.startsWith("\"") && raw.endsWith("\"")) {
                Object unescaped = new JSONTokener(raw).nextValue();
                if (unescaped instanceof String) raw = (String) unescaped;
            }
            Object parsed = new JSONTokener(raw).nextValue();
            String compact = parsed instanceof JSONObject ? ((JSONObject) parsed).toString()
                    : parsed instanceof JSONArray ? ((JSONArray) parsed).toString() : raw;
            input.setText(compact);
            host.uiShow(compact);
        });

        addPanelButton(host, panel, "URL 拆解参数表（自动解码 Query）", () -> {
            String raw = input.getText().toString().trim();
            URI uri = URI.create(raw);
            StringBuilder sb = new StringBuilder();
            sb.append("协议：").append(nullDash(uri.getScheme())).append('\n');
            sb.append("主机：").append(nullDash(uri.getHost())).append('\n');
            if (uri.getPort() > 0) sb.append("端口：").append(uri.getPort()).append('\n');
            sb.append("路径：").append(nullDash(uri.getRawPath())).append('\n');
            if (uri.getRawFragment() != null) sb.append("锚点 #：").append(urlDecode(uri.getRawFragment())).append('\n');
            sb.append("\n【Query 参数】\n");
            String q = uri.getRawQuery();
            if (q == null || q.isEmpty()) {
                sb.append("（无查询参数）");
            } else {
                int idx = 1;
                for (String pair : q.split("&")) {
                    int eq = pair.indexOf('=');
                    String k = eq >= 0 ? urlDecode(pair.substring(0, eq)) : urlDecode(pair);
                    String v = eq >= 0 ? urlDecode(pair.substring(eq + 1)) : "";
                    sb.append(idx++).append(". ").append(k).append(" = ").append(v).append('\n');
                }
            }
            host.uiShow(sb.toString().trim());
        });

        addPanelButton(host, panel, "URL 编码（UTF-8）", () -> {
            String encoded = URLEncoder.encode(input.getText().toString(), StandardCharsets.UTF_8.name());
            host.uiShow(encoded);
        });

        addPanelButton(host, panel, "URL 解码（UTF-8）", () -> {
            host.uiShow(urlDecode(input.getText().toString()));
        });
    }

    // ---------------- Tab 3: 正则实时调试 & 文本哈希 ----------------

    private static void buildRegexHashPanel(LocalToolsActivity host, LinearLayout panel) {
        EditText patternField = makeField(host, panel, "正则表达式（正则调试用）", "例如 ([a-zA-Z0-9._%+-]+)@([a-zA-Z0-9.-]+\\.[a-zA-Z]{2,})");
        EditText textField = makeField(host, panel, "待匹配文本 / 待算哈希原文", "粘贴需要正则测试或计算哈希的文本");
        textField.setMinLines(4);
        EditText hmacKeyField = makeField(host, panel, "可选 HMAC-SHA256 密钥", "留空仅算常规摘要");

        TextView preview = makeCardText(host, "输入正则与文本后自动实时高亮匹配结果…");
        panel.addView(preview);

        Runnable runRegex = () -> {
            String pat = patternField.getText().toString();
            String text = textField.getText().toString();
            if (pat.isEmpty() || text.isEmpty()) {
                preview.setText("输入正则表达式与测试文本后将实时高亮命中区域。");
                return;
            }
            try {
                Pattern compiled = Pattern.compile(pat, Pattern.MULTILINE);
                Matcher m = compiled.matcher(text);
                SpannableStringBuilder ssb = new SpannableStringBuilder(text);
                StringBuilder groups = new StringBuilder();
                int count = 0;
                int bg = Color.argb(90, 245, 158, 11);
                int fg = host.uiInk();
                while (m.find()) {
                    count++;
                    if (m.start() < m.end()) {
                        ssb.setSpan(new BackgroundColorSpan(bg), m.start(), m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        ssb.setSpan(new ForegroundColorSpan(fg), m.start(), m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    if (count <= 20) {
                        groups.append("\n#").append(count).append(" [").append(m.start()).append("..").append(m.end()).append("] ")
                                .append(m.group(0));
                        for (int g = 1; g <= m.groupCount(); g++) {
                            groups.append("  $").append(g).append("=").append(m.group(g));
                        }
                    }
                    if (m.start() == m.end() && m.end() < text.length()) {
                        // 防止零宽匹配死循环
                        if (count > 200) break;
                    }
                }
                SpannableStringBuilder out = new SpannableStringBuilder();
                out.append("共匹配 ").append(String.valueOf(count)).append(" 处：\n\n");
                out.append(ssb);
                if (groups.length() > 0) out.append("\n\n捕获组详情：").append(groups);
                preview.setText(out);
            } catch (Exception ex) {
                preview.setText("正则语法错误：" + ex.getMessage());
            }
        };

        TextWatcher watcher = new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) { runRegex.run(); }
            public void afterTextChanged(Editable s) {}
        };
        patternField.addTextChangedListener(watcher);
        textField.addTextChangedListener(watcher);

        addPanelButton(host, panel, "计算文本全量哈希（MD5 / SHA / CRC32 / HMAC）", () -> {
            byte[] data = textField.getText().toString().getBytes(StandardCharsets.UTF_8);
            CRC32 crc = new CRC32();
            crc.update(data);
            StringBuilder sb = new StringBuilder();
            sb.append("UTF-8 字节长度：").append(data.length).append(" B\n\n");
            sb.append("CRC32：\n").append(String.format(Locale.ROOT, "%08x", crc.getValue())).append("\n\n");
            sb.append("MD5：\n").append(digestHex("MD5", data)).append("\n\n");
            sb.append("SHA-1：\n").append(digestHex("SHA-1", data)).append("\n\n");
            sb.append("SHA-256：\n").append(digestHex("SHA-256", data)).append("\n\n");
            sb.append("SHA-512：\n").append(digestHex("SHA-512", data));
            String key = hmacKeyField.getText().toString();
            if (!key.isEmpty()) {
                sb.append("\n\nHMAC-SHA256：\n").append(hmacHex("HmacSHA256", key.getBytes(StandardCharsets.UTF_8), data));
            }
            host.uiShow(sb.toString());
        });
    }

    // ---------------- 工具辅助 ----------------

    private static EditText makeField(LocalToolsActivity host, LinearLayout parent, String label, String hint) {
        TextView lbl = new TextView(host);
        lbl.setText(label);
        ToolUi.text(lbl, host.uiMuted(), 13);
        lbl.setPadding(0, host.uiDp(8), 0, host.uiDp(4));
        parent.addView(lbl);

        EditText et = new EditText(host);
        et.setHint(hint);
        et.setHintTextColor(host.uiMuted());
        ToolUi.text(et, host.uiInk(), 14.5f);
        et.setMinHeight(host.uiDp(48));
        et.setPadding(host.uiDp(12), host.uiDp(10), host.uiDp(12), host.uiDp(10));
        et.setBackground(ToolUi.fill(host.uiSurface(), host.uiDp(14), Color.argb(55, 128, 145, 175), host.uiDp(1)));
        parent.addView(et, new LinearLayout.LayoutParams(-1, -2));
        return et;
    }

    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void addPanelButton(LocalToolsActivity host, LinearLayout parent, String label, ThrowingAction action) {
        android.widget.Button b = new android.widget.Button(host);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, host.uiSurface(), 14.5f);
        b.setMinHeight(host.uiDp(46));
        b.setBackground(ToolUi.ripple(host, host.uiAccent(), host.uiDp(13), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> {
            try { action.run(); } catch (Exception ex) { host.uiFail(ex); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = host.uiDp(8);
        parent.addView(b, lp);
    }

    private static TextView makeCardText(LocalToolsActivity host, String init) {
        TextView tv = new TextView(host);
        tv.setText(init);
        tv.setTextIsSelectable(true);
        ToolUi.text(tv, host.uiInk(), 13.5f);
        tv.setPadding(host.uiDp(12), host.uiDp(12), host.uiDp(12), host.uiDp(12));
        tv.setBackground(ToolUi.fill(host.uiSurface(), host.uiDp(14), Color.argb(40, 128, 145, 175), host.uiDp(1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = host.uiDp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static String formatTime(long ms, TimeZone tz) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        fmt.setTimeZone(tz);
        return fmt.format(new Date(ms));
    }

    private static String formatIsoUtc(long ms) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(ms));
    }

    private static Date parseFlexibleDate(String raw) {
        String[] patterns = {
                "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss",
                "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd"
        };
        for (String p : patterns) {
            try {
                SimpleDateFormat fmt = new SimpleDateFormat(p, Locale.US);
                fmt.setLenient(false);
                return fmt.parse(raw);
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static String decodeBase64Url(String part) {
        byte[] bytes = Base64.getUrlDecoder().decode(part);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String verifyJwtHmac(String alg, String signingInput, String signatureB64, String secret) {
        String jcaAlg;
        if ("HS256".equalsIgnoreCase(alg)) jcaAlg = "HmacSHA256";
        else if ("HS384".equalsIgnoreCase(alg)) jcaAlg = "HmacSHA384";
        else if ("HS512".equalsIgnoreCase(alg)) jcaAlg = "HmacSHA512";
        else return "非对称或非 HS 算法（" + alg + "），仅支持 HS256/384/512 密钥验签";
        try {
            Mac mac = Mac.getInstance(jcaAlg);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), jcaAlg));
            byte[] expected = mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
            String expectedB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(expected);
            return MessageDigest.isEqual(expectedB64.getBytes(StandardCharsets.UTF_8),
                    signatureB64.getBytes(StandardCharsets.UTF_8))
                    ? "✅ 签名匹配有效" : "❌ 签名不匹配（密钥错误或报文被篡改）";
        } catch (Exception ex) {
            return "验签异常：" + ex.getMessage();
        }
    }

    private static String humanDuration(long sec) {
        long days = sec / 86400L;
        long hrs = (sec % 86400L) / 3600L;
        long mins = (sec % 3600L) / 60L;
        if (days > 0) return days + " 天 " + hrs + " 小时";
        if (hrs > 0) return hrs + " 小时 " + mins + " 分钟";
        return Math.max(1L, mins) + " 分钟";
    }

    private static String urlDecode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
        } catch (Exception ex) {
            return value;
        }
    }

    private static String nullDash(String s) {
        return (s == null || s.isEmpty()) ? "（无）" : s;
    }

    private static String digestHex(String alg, byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance(alg).digest(data);
        return toHex(digest);
    }

    private static String hmacHex(String alg, byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance(alg);
        mac.init(new SecretKeySpec(key, alg));
        return toHex(mac.doFinal(data));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }
}
