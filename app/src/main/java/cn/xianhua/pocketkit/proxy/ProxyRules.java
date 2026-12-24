package cn.xianhua.pocketkit.proxy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 代理分流规则载体与离线命中模拟引擎。
 *
 * <p>主分流通道已升级为基于 Mihomo 同源 Geo 数据的 sing-box 原生二进制规则集（{@code .srs}，
 * 仅核心五包：{@code geosite-private}、{@code geosite-cn}、{@code geosite-geolocation-!cn}、
 * {@code geoip-private}、{@code geoip-cn}）。同时保留旧版 {@code schemaVersion=1} JSON 解析与
 * 内存终极兜底能力，确保在磁盘完全不可读或桌面离线单测时依然可用。
 *
 * <p>本类保持纯 Java（仅依赖 JDK 与 org.json），不引入 Android / libbox 依赖，使
 * {@code tools/proxy-selftest} 可在桌面 JVM 中脱离设备直接运行。
 */
public final class ProxyRules {
    public static final int SCHEMA_VERSION = 1;
    public static final int SCHEMA_VERSION_V2 = 2;
    public static final int MAX_BYTES = 12 * 1024 * 1024;
    public static final int MAX_ENTRIES = 300_000;

    /** 五个核心 Mihomo Geo 二进制规则集 tag 常量。 */
    public static final String TAG_GEOSITE_PRIVATE = "geosite-private";
    public static final String TAG_GEOSITE_CN = "geosite-cn";
    public static final String TAG_GEOSITE_GEOLOCATION_NOT_CN = "geosite-geolocation-!cn";
    public static final String TAG_GEOIP_PRIVATE = "geoip-private";
    public static final String TAG_GEOIP_CN = "geoip-cn";
    /** 可选的云端广告/追踪增强规则集 tag（不属于核心五包，不影响 {@link #CORE_TAGS}）。 */
    public static final String TAG_GEOSITE_ADS = "geosite-category-ads-all";

    /** 内置保守广告/追踪域名基线（不含深链/登录/CDN，避免误杀正常 App 功能）。 */
    public static final List<String> DEFAULT_TRACKER_SUFFIXES = Collections.unmodifiableList(Arrays.asList(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "google-analytics.com",
            "adservice.google.com",
            "app-measurement.com",
            "scorecardresearch.com",
            "taboola.com",
            "outbrain.com",
            "adnxs.com",
            "criteo.com",
            "criteo.net",
            "pubmatic.com",
            "moatads.com",
            "ads.twitter.com",
            "analytics.twitter.com",
            "ads-api.tiktok.com",
            "analytics.tiktok.com",
            "cnzz.com",
            "51.la",
            "cpro.baidu.com",
            "pos.baidu.com",
            "hm.baidu.com",
            "admaster.com.cn",
            "miaozhen.com"));

    /** 本地 DNS 过滤与防追踪运行时参数（纯值对象，无 Android/SnakeYAML 依赖）。 */
    public static final class DnsFilterOptions {
        public static final DnsFilterOptions DISABLED = new DnsFilterOptions(false, Collections.emptyList(), "");

        public final boolean enabled;
        public final List<String> whitelist;
        /** 可选本地 {@code geosite-category-ads-all.srs} 文件路径；为空时仅启用内置基线域名列表。 */
        public final String blockRuleSetPath;

        public DnsFilterOptions(boolean enabled, List<String> whitelist, String blockRuleSetPath) {
            this.enabled = enabled;
            if (whitelist == null || whitelist.isEmpty()) {
                this.whitelist = Collections.emptyList();
            } else {
                List<String> clean = new ArrayList<>();
                for (String item : whitelist) {
                    String norm = normalizeFilterDomain(item);
                    if (!norm.isEmpty() && !clean.contains(norm)) clean.add(norm);
                }
                this.whitelist = Collections.unmodifiableList(clean);
            }
            this.blockRuleSetPath = blockRuleSetPath == null ? "" : blockRuleSetPath.trim();
        }

        public boolean hasRuleSet() {
            return !blockRuleSetPath.isEmpty();
        }
    }

    /** 将用户输入的多行/逗号分隔白名单规范化为安全域名后缀列表（剔除协议头、路径、非法字符与空白）。 */
    public static List<String> normalizeWhitelist(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String token : raw.split("[\\s,;，；]+")) {
            String domain = normalizeFilterDomain(token);
            if (!domain.isEmpty() && !out.contains(domain)) {
                out.add(domain);
            }
        }
        return out;
    }

    private static String normalizeFilterDomain(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        while (s.startsWith(".") || s.startsWith("*")) s = s.substring(1);
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty() || s.length() > 253 || s.indexOf('.') < 0) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.';
            if (!ok) return "";
        }
        if (s.contains("..") || s.startsWith("-") || s.endsWith("-")) return "";
        return s;
    }

    public static final List<String> CORE_TAGS = Collections.unmodifiableList(Arrays.asList(
            TAG_GEOSITE_PRIVATE,
            TAG_GEOSITE_CN,
            TAG_GEOSITE_GEOLOCATION_NOT_CN,
            TAG_GEOIP_PRIVATE,
            TAG_GEOIP_CN));

    private static final int MAX_DOMAIN_LENGTH = 253;
    /** 精确域名：至少两个标签，不允许通配符。 */
    private static final Pattern DOMAIN = Pattern.compile(
            "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+");
    /** 后缀：允许单标签顶级域及可选前导点号。 */
    private static final Pattern SUFFIX = Pattern.compile(
            "\\.?[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*");

    public final List<String> directDomain, directSuffix, directCidr, proxyDomain, proxySuffix;
    /** 规则集合的内容哈希或版本标识（64 位小写 hex）；若不可用则为空串。 */
    public String sha256 = "";

    private final Map<String, File> srsFiles;
    private final boolean builtIn;
    private final String sourceSummary;
    private final Map<String, SrsRuleSet> parsedSrsCache = new ConcurrentHashMap<>();
    private final Set<String> failedSrsTags = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile int cachedSrsEntries = -1;

    private ProxyRules(List<String> directDomain, List<String> directSuffix, List<String> directCidr,
                       List<String> proxyDomain, List<String> proxySuffix) {
        this.directDomain = directDomain;
        this.directSuffix = directSuffix;
        this.directCidr = directCidr;
        this.proxyDomain = proxyDomain;
        this.proxySuffix = proxySuffix;
        this.srsFiles = Collections.emptyMap();
        this.builtIn = false;
        this.sourceSummary = "";
    }

    private ProxyRules(Map<String, File> srsFiles, String versionId, boolean builtIn,
                       String sourceSummary, int knownEntries) {
        this.directDomain = Collections.emptyList();
        this.directSuffix = Collections.emptyList();
        this.directCidr = Collections.emptyList();
        this.proxyDomain = Collections.emptyList();
        this.proxySuffix = Collections.emptyList();
        this.srsFiles = Collections.unmodifiableMap(new LinkedHashMap<>(srsFiles));
        this.sha256 = versionId == null ? "" : versionId.trim();
        this.builtIn = builtIn;
        this.sourceSummary = sourceSummary == null ? "" : sourceSummary;
        this.cachedSrsEntries = knownEntries > 0 ? knownEntries : -1;
    }

    /**
     * 基于本地 {@code .srs} 二进制规则集文件映射构造规则对象（懒加载解析，支持纯结构导出与零阻塞创建）。
     *
     * @param srsFiles      tag 到本地 {@code .srs} 文件的有序映射
     * @param versionId     版本或清单摘要（如 64 位 SHA-256 hex）
     * @param builtIn       是否为随包内置兜底核心包
     * @param sourceSummary 可读来源摘要（如 "MetaCubeX/meta-rules-dat@sing"）
     */
    public static ProxyRules fromSrsFiles(Map<String, File> srsFiles, String versionId,
                                          boolean builtIn, String sourceSummary) {
        return fromSrsFiles(srsFiles, versionId, builtIn, sourceSummary, -1);
    }

    static ProxyRules fromSrsFiles(Map<String, File> srsFiles, String versionId,
                                   boolean builtIn, String sourceSummary, int knownEntries) {
        Map<String, File> clean = new LinkedHashMap<>();
        if (srsFiles != null) {
            for (String tag : CORE_TAGS) {
                File f = srsFiles.get(tag);
                if (f != null) clean.put(tag, f);
            }
            for (Map.Entry<String, File> entry : srsFiles.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isEmpty() && entry.getValue() != null
                        && !clean.containsKey(entry.getKey())) {
                    clean.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return new ProxyRules(clean, versionId, builtIn, sourceSummary, knownEntries);
    }

    /**
     * 极端情况下的第 3 层内存终极兜底规则（仅当内置 {@code .srs} 释放完全失败时启用）：
     * 私网保留段 + {@code .cn} 直连。
     */
    public static ProxyRules fallback() {
        try {
            return parse("{\"schemaVersion\":1,\"rules\":{"
                    + "\"direct\":{\"domain_suffix\":[\".cn\"],"
                    + "\"ip_cidr\":[\"10.0.0.0/8\",\"172.16.0.0/12\",\"192.168.0.0/16\","
                    + "\"127.0.0.0/8\",\"169.254.0.0/16\",\"100.64.0.0/10\",\"fc00::/7\",\"fe80::/10\"]},"
                    + "\"proxy\":{\"domain\":[],\"domain_suffix\":[]}}}");
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** 解析旧版 {@code schemaVersion=1} JSON 规则包（向后兼容旧单测与内存兜底）。 */
    public static ProxyRules parse(String json) throws IOException {
        if (json == null || json.trim().isEmpty()) throw new IOException("规则内容为空");
        if (json.length() > MAX_BYTES || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IOException("规则体积超过上限");
        }
        JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Exception error) {
            throw new IOException("规则不是合法 JSON");
        }
        rejectUnknown(root, "schemaVersion", "rules");
        Object schema = root.opt("schemaVersion");
        if (!(schema instanceof Number) || ((Number) schema).doubleValue() != SCHEMA_VERSION) {
            throw new IOException("不支持的规则 schemaVersion");
        }
        JSONObject groups = root.optJSONObject("rules");
        if (groups == null) throw new IOException("规则缺少 rules 分组");
        rejectUnknown(groups, "direct", "proxy");
        JSONObject direct = groups.optJSONObject("direct");
        JSONObject proxy = groups.optJSONObject("proxy");
        if (direct == null || proxy == null) throw new IOException("规则缺少 direct 或 proxy 分组");
        rejectUnknown(direct, "domain", "domain_suffix", "ip_cidr");
        rejectUnknown(proxy, "domain", "domain_suffix");

        int[] budget = {MAX_ENTRIES};
        return new ProxyRules(
                domains(direct, "domain", budget, true),
                domains(direct, "domain_suffix", budget, false),
                cidrs(direct, "ip_cidr", budget),
                domains(proxy, "domain", budget, true),
                domains(proxy, "domain_suffix", budget, false));
    }

    public boolean hasBinaryRuleSets() {
        return !srsFiles.isEmpty();
    }

    public boolean isBuiltIn() {
        return builtIn;
    }

    public String sourceSummary() {
        return sourceSummary;
    }

    public int packageCount() {
        return srsFiles.size();
    }

    /** 返回 tag 到本地路径字符串（保持插入顺序）的不可变视图。 */
    public Map<String, String> ruleSetPaths() {
        if (srsFiles.isEmpty()) return Collections.emptyMap();
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, File> entry : srsFiles.entrySet()) {
            out.put(entry.getKey(), entry.getValue().getPath());
        }
        return Collections.unmodifiableMap(out);
    }

    public File ruleSetFile(String tag) {
        return tag == null ? null : srsFiles.get(tag);
    }

    /** 懒加载并缓存指定 tag 对应的二进制 {@link SrsRuleSet}；文件缺失或损坏时返回 null。 */
    public SrsRuleSet ruleSet(String tag) {
        if (tag == null || !srsFiles.containsKey(tag)) return null;
        SrsRuleSet cached = parsedSrsCache.get(tag);
        if (cached != null) return cached;
        if (failedSrsTags.contains(tag)) return null;
        File file = srsFiles.get(tag);
        if (file == null || !file.isFile()) return null;
        synchronized (this) {
            cached = parsedSrsCache.get(tag);
            if (cached != null) return cached;
            if (failedSrsTags.contains(tag)) return null;
            try {
                SrsRuleSet parsed = SrsRuleSet.parseFile(file);
                parsedSrsCache.put(tag, parsed);
                return parsed;
            } catch (IOException error) {
                failedSrsTags.add(tag);
                return null;
            }
        }
    }

    public boolean isEmpty() {
        if (hasBinaryRuleSets()) {
            for (String tag : srsFiles.keySet()) {
                File f = srsFiles.get(tag);
                if (f != null && f.isFile() && f.length() > 4) return false;
            }
            return true;
        }
        return directDomain.isEmpty() && directSuffix.isEmpty() && directCidr.isEmpty()
                && proxyDomain.isEmpty() && proxySuffix.isEmpty();
    }

    public int entryCount() {
        if (hasBinaryRuleSets()) {
            int cached = cachedSrsEntries;
            if (cached >= 0) return cached;
            int sum = 0;
            for (String tag : srsFiles.keySet()) {
                SrsRuleSet set = ruleSet(tag);
                if (set != null) sum += set.entryCount();
            }
            cachedSrsEntries = sum;
            return sum;
        }
        return directDomain.size() + directSuffix.size() + directCidr.size()
                + proxyDomain.size() + proxySuffix.size();
    }

    // ---------------------------------------------------------------- 哈希与原子持久化

    public static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            return out.toString();
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    /** 64 位小写十六进制 SHA-256 格式检查。 */
    public static boolean isSha256Hex(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return false;
        }
        return true;
    }

    /** 校验声明的 version 与 sha256 是否自洽。 */
    public static boolean versionsAgree(String rulesVersion, String rulesSha256) {
        String announced = rulesSha256 == null ? "" : rulesSha256.trim();
        String version = rulesVersion == null ? "" : rulesVersion.trim();
        String effective = announced.isEmpty() ? version : announced;
        if (!isSha256Hex(effective)) return false;
        return version.isEmpty() || announced.isEmpty() || version.equals(announced);
    }

    /** 读取并校验旧版 JSON 规则包（供旧契约兼容校验）。 */
    public static ProxyRules verifyFile(File file, String sha256) {
        if (file == null || !isSha256Hex(sha256) || !file.isFile()) return null;
        if (file.length() <= 0 || file.length() > MAX_BYTES) return null;
        try {
            byte[] data = Files.readAllBytes(file.toPath());
            if (!sha256.equals(sha256Hex(data))) return null;
            ProxyRules rules = parse(new String(data, StandardCharsets.UTF_8));
            rules.sha256 = sha256;
            return rules;
        } catch (Exception error) {
            return null;
        }
    }

    /** 校验磁盘 {@code .srs} 文件 SHA-256 并用纯 Java 解析器核验其结构合法性。 */
    public static boolean verifySrsFile(File file, String expectedSha256) {
        if (file == null || !isSha256Hex(expectedSha256) || !file.isFile()) return false;
        if (file.length() < 4 || file.length() > MAX_BYTES) return false;
        try {
            byte[] data = Files.readAllBytes(file.toPath());
            if (!expectedSha256.equals(sha256Hex(data))) return false;
            SrsRuleSet.parse(data);
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    /** 同目录临时文件 + fsync + ATOMIC_MOVE 原子写入，保证异常崩溃不产生半截文件。 */
    public static boolean writeAtomic(File file, byte[] data) {
        if (file == null || data == null || data.length == 0 || data.length > MAX_BYTES) return false;
        File dir = file.getParentFile();
        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) return false;
        File temp = new File(dir, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(data);
            out.flush();
            out.getFD().sync();
        } catch (Exception error) {
            temp.delete();
            return false;
        }
        try {
            Files.move(temp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (Exception atomicFailed) {
            temp.delete();
            return false;
        }
    }

    // ---------------------------------------------------------------- 旧 JSON 格式校验

    private static List<String> domains(JSONObject group, String key, int[] budget, boolean exact)
            throws IOException {
        Set<String> out = new LinkedHashSet<>();
        JSONArray array = array(group, key);
        for (int i = 0; i < array.length(); i++) {
            Object raw = array.opt(i);
            if (!(raw instanceof String)) throw new IOException(key + " 含非字符串条目");
            String value = ((String) raw).trim().toLowerCase(Locale.ROOT);
            boolean valid = value.length() <= MAX_DOMAIN_LENGTH
                    && (exact ? DOMAIN : SUFFIX).matcher(value).matches();
            if (!valid) throw new IOException(key + " 含非法域名: " + preview(value));
            spend(budget);
            out.add(value);
        }
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    private static List<String> cidrs(JSONObject group, String key, int[] budget) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        JSONArray array = array(group, key);
        for (int i = 0; i < array.length(); i++) {
            Object raw = array.opt(i);
            if (!(raw instanceof String)) throw new IOException(key + " 含非字符串条目");
            String value = ((String) raw).trim().toLowerCase(Locale.ROOT);
            if (!isIpOrCidr(value)) throw new IOException(key + " 含非法网段: " + preview(value));
            spend(budget);
            out.add(value);
        }
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    private static boolean isIpOrCidr(String value) {
        int slash = value.indexOf('/');
        String address = slash < 0 ? value : value.substring(0, slash);
        if (address.isEmpty()) return false;
        if (slash >= 0 && slash != value.lastIndexOf('/')) return false;
        boolean v6 = address.indexOf(':') >= 0;
        int maxBits = v6 ? 128 : 32;
        if (slash >= 0) {
            String prefix = value.substring(slash + 1);
            if (prefix.isEmpty() || prefix.length() > 3) return false;
            for (int i = 0; i < prefix.length(); i++) if (!Character.isDigit(prefix.charAt(i))) return false;
            if (Integer.parseInt(prefix) > maxBits) return false;
        }
        return v6 ? isIpv6(address) : isIpv4(address);
    }

    private static boolean isIpv4(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++) if (!Character.isDigit(part.charAt(i))) return false;
            if (Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    private static boolean isIpv6(String value) {
        if (value.indexOf(':') < 0) return false;
        int elision = value.indexOf("::");
        if (elision != value.lastIndexOf("::")) return false;
        String head = elision < 0 ? value : value.substring(0, elision);
        String tail = elision < 0 ? "" : value.substring(elision + 2);
        int groups = 0;
        for (String side : elision < 0 ? new String[]{value} : new String[]{head, tail}) {
            if (side.isEmpty()) continue;
            String[] parts = side.split(":", -1);
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                boolean last = i == parts.length - 1;
                boolean lastOfValue = last && (side == tail || elision < 0);
                if (lastOfValue && part.indexOf('.') >= 0) {
                    if (!isIpv4(part)) return false;
                    groups += 2;
                    continue;
                }
                if (part.isEmpty() || part.length() > 4) return false;
                for (int c = 0; c < part.length(); c++) {
                    char ch = part.charAt(c);
                    boolean hex = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
                    if (!hex) return false;
                }
                groups++;
            }
        }
        if (elision < 0) return groups == 8;
        return groups <= 7;
    }

    private static JSONArray array(JSONObject group, String key) throws IOException {
        if (!group.has(key)) return new JSONArray();
        JSONArray array = group.optJSONArray(key);
        if (array == null) throw new IOException(key + " 必须是字符串数组");
        return array;
    }

    private static void rejectUnknown(JSONObject object, String... allowed) throws IOException {
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean known = false;
            for (String candidate : allowed) if (candidate.equals(key)) known = true;
            if (!known) throw new IOException("规则含未知字段: " + preview(key));
        }
    }

    private static void spend(int[] budget) throws IOException {
        if (--budget[0] < 0) throw new IOException("规则条目超过 " + MAX_ENTRIES + " 上限");
    }

    static String preview(String value) {
        if (value == null) return "(null)";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length() && out.length() < 40; i++) {
            char c = value.charAt(i);
            out.append(c < 0x20 || c == 0x7F ? '?' : c);
        }
        return out.length() < value.length() ? out + "…" : out.toString();
    }

    // ---------------------------------------------------------------- 分流命中模拟（离线、纯 Java）

    /**
     * 一次分流模拟的结论。决策顺序与 {@link ProxyConfig#buildRuntimeConfig} 生成的路由规则逐级对应。
     */
    public static final class Decision {
        public final String host;
        public final boolean ipLiteral;
        public final String outbound;
        public final String dns;
        public final String rule;
        public final boolean needsResolve;
        public final List<String> steps;

        Decision(String host, boolean ipLiteral, String outbound, String dns, String rule,
                 boolean needsResolve, List<String> steps) {
            this.host = host;
            this.ipLiteral = ipLiteral;
            this.outbound = outbound;
            this.dns = dns;
            this.rule = rule;
            this.needsResolve = needsResolve;
            this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
        }

        public boolean proxied() {
            return "proxy".equals(outbound);
        }

        public String outboundLabel() {
            return proxied() ? "代理" : "直连";
        }

        public String dnsLabel() {
            if (dns.isEmpty()) return "无需解析（目标已是 IP）";
            if ("fakeip-dns".equals(dns)) {
                return "fakeip-dns · 198.18.0.0/15（本地 0ms 秒回，远端节点解析）";
            }
            return "proxy-dns".equals(dns)
                    ? "proxy-dns · 1.1.1.1（DoH HTTPS，经代理）"
                    : "direct-dns · 223.5.5.5（DoH HTTPS，直连）";
        }
    }

    /** 旧版 JSON 规则用的内存哈希/CIDR 索引（二进制 .srs 模式直接走 SrsRuleSet）。 */
    private static final class Index {
        final Set<String> proxyDomain = new HashSet<>();
        final Set<String> directDomain = new HashSet<>();
        final Set<String> proxySuffix = new HashSet<>();
        final Set<String> directSuffix = new HashSet<>();
        final List<byte[]> cidrNet = new ArrayList<>();
        final List<Integer> cidrBits = new ArrayList<>();
        final List<String> cidrText = new ArrayList<>();
    }

    private volatile Index index;

    private Index index() {
        Index current = index;
        if (current != null) return current;
        synchronized (this) {
            if (index != null) return index;
            Index built = new Index();
            built.proxyDomain.addAll(proxyDomain);
            built.directDomain.addAll(directDomain);
            built.proxySuffix.addAll(proxySuffix);
            built.directSuffix.addAll(directSuffix);
            built.directSuffix.add(".cn");
            for (String cidr : directCidr) {
                int slash = cidr.indexOf('/');
                byte[] net = parseIpLiteral(slash < 0 ? cidr : cidr.substring(0, slash));
                if (net == null) continue;
                int bits = slash < 0 ? net.length * 8 : Integer.parseInt(cidr.substring(slash + 1));
                built.cidrNet.add(net);
                built.cidrBits.add(bits);
                built.cidrText.add(cidr);
            }
            index = built;
            return built;
        }
    }

    public static Decision simulate(ProxyRules rules, String input, String mode) {
        return simulate(rules, input, mode, null);
    }

    /**
     * 离线模拟目标域名/网址/IP 在指定模式下的完整 DNS 与路由分流过程。
     */
    public static Decision simulate(ProxyRules rules, String input, String mode, String resolvedIp) {
        String host = normalizeHost(input);
        if (host.isEmpty()) throw new IllegalArgumentException("请输入域名、网址或 IP");
        byte[] literal = parseIpLiteral(host);
        boolean isIp = literal != null;
        if (!isIp && !SUFFIX.matcher(host).matches()) throw new IllegalArgumentException("无法识别的域名：" + preview(host));
        byte[] resolved = isIp ? literal : parseIpLiteral(resolvedIp);
        String normalized = mode == null ? "" : mode.trim();
        boolean direct = "direct".equalsIgnoreCase(normalized);
        boolean global = "global".equalsIgnoreCase(normalized);
        List<String> steps = new ArrayList<>();

        if (direct) {
            steps.add("直连模式：路由仅保留协议嗅探与 DNS 劫持，final = direct");
            return new Decision(host, isIp, "direct", isIp ? "" : "direct-dns",
                    "直连模式（全部直连，不读取分流规则）", false, steps);
        }

        boolean binaryMode = rules != null && rules.hasBinaryRuleSets();
        if (binaryMode && !global) {
            return simulateBinary(rules, host, isIp, resolved, resolvedIp, steps);
        }

        String[] domainHit = isIp || global ? null : domainMatchLegacy(rules, host);
        String dns = isIp ? "" : global ? "proxy-dns" : domainHit == null ? "proxy-dns" : domainHit[0] + "-dns";
        steps.add("① 嗅探协议，劫持 DNS 请求（" + (isIp ? "目标为 IP，无需解析" : "DNS 走 " + dns) + "）");
        if (resolved != null && isPrivate(resolved)) {
            steps.add("② 目标 IP 属于私网/保留地址 → 直连（ip_is_private）");
            return new Decision(host, isIp, "direct", dns, "私网/保留地址直连", false, steps);
        }
        steps.add("② 非私网地址" + (resolved == null ? "（未提供解析结果，按公网处理）" : ""));
        if (global) {
            steps.add("③ 全局模式不读取分流规则 → final = proxy");
            return new Decision(host, isIp, "proxy", dns, "全局模式（除私网外全部代理）", false, steps);
        }
        if (isIp) {
            steps.add("③ 目标为 IP，不参与域名规则集");
        } else if (domainHit != null) {
            steps.add("③ 命中" + domainHit[1] + " → " + ("proxy".equals(domainHit[0]) ? "代理" : "直连"));
            return new Decision(host, false, domainHit[0], dns, domainHit[1], false, steps);
        } else {
            steps.add("③ 未命中任何域名规则");
        }
        if (rules == null || rules.directCidr.isEmpty()) {
            steps.add("④ 未加载 CN 网段规则 → final = proxy");
            return new Decision(host, isIp, "proxy", dns, "兜底规则 final（代理）", false, steps);
        }
        if (resolved == null) {
            steps.add("④ 需用 direct-dns 解析后匹配 CN 网段：落入则直连，否则 final = proxy");
            return new Decision(host, false, "proxy", dns, "待定：取决于国内 DNS 解析出的 IP 是否属于 CN 网段", true, steps);
        }
        String cidr = cidrMatchLegacy(rules.index(), resolved);
        if (cidr != null) {
            steps.add("④ " + (isIp ? "目标 IP" : "国内 DNS 解析结果 " + preview(resolvedIp)) + " 命中 CN 网段 " + cidr + " → 直连");
            return new Decision(host, isIp, "direct", dns, "CN 网段 " + cidr, false, steps);
        }
        steps.add("④ " + (isIp ? "目标 IP" : "解析结果 " + preview(resolvedIp)) + " 不属于 CN 网段 → final = proxy");
        return new Decision(host, isIp, "proxy", dns, "兜底规则 final（代理）", false, steps);
    }

    /** 与 {@link ProxyConfig} 生成的 Mihomo Geo {@code .srs} 路由/DNS 规则顺序逐级对齐的模拟实现。 */
    private static Decision simulateBinary(ProxyRules rules, String host, boolean isIp,
                                           byte[] resolved, String resolvedIp, List<String> steps) {
        String domainSide = null;
        String domainTag = null;
        String domainDetail = null;
        if (!isIp) {
            SrsRuleSet privSite = rules.ruleSet(TAG_GEOSITE_PRIVATE);
            SrsRuleSet cnSite = rules.ruleSet(TAG_GEOSITE_CN);
            SrsRuleSet notCnSite = rules.ruleSet(TAG_GEOSITE_GEOLOCATION_NOT_CN);
            String hit;
            if (privSite != null && (hit = privSite.explainDomainMatch(host)) != null) {
                domainSide = "direct";
                domainTag = TAG_GEOSITE_PRIVATE;
                domainDetail = "私有域名规则集 geosite-private（" + hit + "）";
            } else if (cnSite != null && (hit = cnSite.explainDomainMatch(host)) != null) {
                domainSide = "direct";
                domainTag = TAG_GEOSITE_CN;
                domainDetail = "国内规则集 geosite-cn（" + hit + "）";
            } else if (notCnSite != null && (hit = notCnSite.explainDomainMatch(host)) != null) {
                domainSide = "proxy";
                domainTag = TAG_GEOSITE_GEOLOCATION_NOT_CN;
                domainDetail = "海外代理规则集 geosite-geolocation-!cn（" + hit + "）";
            }
        }

        String dns = isIp ? "" : ("direct".equals(domainSide) ? "direct-dns" : "fakeip-dns");
        steps.add("① 嗅探协议，劫持 DNS（" + (isIp ? "目标为 IP，无需解析" : "DNS 走 " + dns) + "），本地拦截 QUIC");

        if (resolved != null) {
            boolean sysPriv = isPrivate(resolved);
            SrsRuleSet privIp = rules.ruleSet(TAG_GEOIP_PRIVATE);
            String privIpHit = privIp == null ? null : privIp.explainIpMatch(resolved);
            if (sysPriv || privIpHit != null) {
                String label = sysPriv && privIpHit != null ? "ip_is_private + geoip-private（" + privIpHit + "）"
                        : sysPriv ? "ip_is_private" : "geoip-private（" + privIpHit + "）";
                steps.add("② 目标 IP 属于私网/保留地址 → 直连（" + label + "）");
                return new Decision(host, isIp, "direct", dns, "私网/保留地址直连（" + label + "）", false, steps);
            }
        }
        steps.add("② 非私网地址" + (resolved == null ? "（未提供解析结果，按公网处理）" : ""));

        if (isIp) {
            steps.add("③ 目标为 IP，跳过 geosite-* 域名规则集");
        } else if (domainSide != null) {
            steps.add("③ 命中 " + domainTag + "（" + domainDetail + "）→ " + ("proxy".equals(domainSide) ? "代理" : "直连"));
            return new Decision(host, false, domainSide, dns, domainDetail, false, steps);
        } else {
            steps.add("③ 未命中 geosite-private / geosite-cn / geosite-geolocation-!cn");
        }

        SrsRuleSet cnIp = rules.ruleSet(TAG_GEOIP_CN);
        if (cnIp == null || cnIp.isEmpty()) {
            steps.add("④ 未加载 geoip-cn 规则集 → final = proxy");
            return new Decision(host, isIp, "proxy", dns, "兜底规则 final（代理）", false, steps);
        }
        if (resolved == null) {
            steps.add("④ 未命中域名规则且无 IP 字面量 → 跳过国内 DNS 阻塞解析，直接 final = proxy（远端解析）");
            return new Decision(host, false, "proxy", dns, "兜底规则 final（代理 · Fake-IP 远端解析）", false, steps);
        }
        String ipHit = cnIp.explainIpMatch(resolved);
        if (ipHit != null) {
            steps.add("④ " + (isIp ? "目标 IP" : "解析结果 " + preview(resolvedIp)) + " 命中 geoip-cn（" + ipHit + "）→ 直连");
            return new Decision(host, isIp, "direct", dns, "国内 IP 规则集 geoip-cn（" + ipHit + "）", false, steps);
        }
        steps.add("④ " + (isIp ? "目标 IP" : "解析结果 " + preview(resolvedIp)) + " 不属于 geoip-cn → final = proxy");
        return new Decision(host, isIp, "proxy", dns, "兜底规则 final（代理）", false, steps);
    }

    private static String[] domainMatchLegacy(ProxyRules rules, String host) {
        if (rules == null) {
            return (host.equals("cn") || host.endsWith(".cn"))
                    ? new String[]{"direct", "内置后缀 .cn（未加载云规则）"}
                    : null;
        }
        Index idx = rules.index();
        if (idx.proxyDomain.contains(host)) return new String[]{"proxy", "精确代理域名 " + host};
        if (idx.directDomain.contains(host)) return new String[]{"direct", "精确直连域名 " + host};
        String bestRule = null;
        String bestSide = null;
        int bestDepth = 0;
        for (int dot = -1; dot < host.length(); dot = host.indexOf('.', dot + 1)) {
            String plain = host.substring(dot + 1);
            String dotted = dot >= 0 ? host.substring(dot) : null;
            for (String candidate : new String[]{plain, dotted}) {
                if (candidate == null || candidate.isEmpty() || ".".equals(candidate)) continue;
                int depth = suffixDepth(candidate);
                if (idx.proxySuffix.contains(candidate) && depth > bestDepth
                        || idx.proxySuffix.contains(candidate) && depth == bestDepth && !"proxy".equals(bestSide)) {
                    bestRule = candidate;
                    bestSide = "proxy";
                    bestDepth = depth;
                }
                if (idx.directSuffix.contains(candidate) && depth > bestDepth) {
                    bestRule = candidate;
                    bestSide = "direct";
                    bestDepth = depth;
                }
            }
            if (dot < 0 && host.indexOf('.') < 0) break;
            if (host.indexOf('.', dot + 1) < 0) break;
        }
        if (bestRule == null) return null;
        String label = ("proxy".equals(bestSide) ? "代理后缀 " : "直连后缀 ") + bestRule + "（层级 " + bestDepth + "）";
        return new String[]{bestSide, label};
    }

    private static int suffixDepth(String suffix) {
        int depth = 1;
        for (int i = 1; i < suffix.length(); i++) if (suffix.charAt(i) == '.') depth++;
        return depth;
    }

    private static String cidrMatchLegacy(Index idx, byte[] address) {
        for (int i = 0; i < idx.cidrNet.size(); i++) {
            byte[] net = idx.cidrNet.get(i);
            if (net.length == address.length && prefixMatches(address, net, idx.cidrBits.get(i))) return idx.cidrText.get(i);
        }
        return null;
    }

    private static boolean prefixMatches(byte[] address, byte[] net, int bits) {
        int full = bits / 8;
        for (int i = 0; i < full; i++) if (address[i] != net[i]) return false;
        int rest = bits % 8;
        if (rest == 0) return true;
        int mask = (0xFF << (8 - rest)) & 0xFF;
        return (address[full] & mask) == (net[full] & mask);
    }

    /** sing-box ip_is_private 覆盖的非公网地址。 */
    static boolean isPrivate(byte[] a) {
        if (a.length == 4) {
            int b0 = a[0] & 0xFF, b1 = a[1] & 0xFF;
            boolean zero = b0 == 0 && b1 == 0 && a[2] == 0 && a[3] == 0;
            boolean broadcast = b0 == 255 && b1 == 255 && (a[2] & 0xFF) == 255 && (a[3] & 0xFF) == 255;
            return zero || broadcast || b0 == 10 || b0 == 127 || (b0 == 172 && (b1 & 0xF0) == 16)
                    || (b0 == 192 && b1 == 168) || (b0 == 169 && b1 == 254)
                    || (b0 == 100 && (b1 & 0xC0) == 64) || (b0 & 0xF0) == 224;
        }
        boolean mapped = true;
        for (int i = 0; i < 10; i++) if (a[i] != 0) mapped = false;
        if (mapped && (a[10] & 0xFF) == 0xFF && (a[11] & 0xFF) == 0xFF) {
            return isPrivate(new byte[]{a[12], a[13], a[14], a[15]});
        }
        boolean zero = true;
        for (int i = 0; i < 15; i++) if (a[i] != 0) zero = false;
        if (zero && (a[15] == 0 || a[15] == 1)) return true;
        int b0 = a[0] & 0xFF, b1 = a[1] & 0xFF;
        return (b0 & 0xFE) == 0xFC || (b0 == 0xFE && (b1 & 0xC0) == 0x80) || b0 == 0xFF;
    }

    /** 从网址、host:port、[IPv6]:port 等形式中取出主机名；国际化域名转为 ASCII。 */
    public static String normalizeHost(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        for (char cut : new char[]{'/', '?', '#'}) {
            int at = s.indexOf(cut);
            if (at >= 0) s = s.substring(0, at);
        }
        int user = s.lastIndexOf('@');
        if (user >= 0) s = s.substring(user + 1);
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 0) s = s.substring(1, close);
        } else if (s.indexOf(':') > 0 && s.indexOf(':') == s.lastIndexOf(':')) {
            s = s.substring(0, s.indexOf(':'));
        }
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        s = s.trim().toLowerCase(Locale.ROOT);
        if (!s.isEmpty() && parseIpLiteral(s) == null) {
            try {
                s = java.net.IDN.toASCII(s, java.net.IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return s;
    }

    static byte[] parseIpLiteral(String raw) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[") && value.endsWith("]")) value = value.substring(1, value.length() - 1);
        int zone = value.indexOf('%');
        if (zone >= 0) value = value.substring(0, zone);
        if (value.isEmpty()) return null;
        if (value.indexOf(':') < 0) {
            if (!isIpv4(value)) return null;
            String[] parts = value.split("\\.");
            byte[] out = new byte[4];
            for (int i = 0; i < 4; i++) out[i] = (byte) Integer.parseInt(parts[i]);
            return out;
        }
        if (!isIpv6(value)) return null;
        int elision = value.indexOf("::");
        List<Integer> head = ipv6Groups(elision < 0 ? value : value.substring(0, elision));
        List<Integer> tail = elision < 0 ? new ArrayList<>() : ipv6Groups(value.substring(elision + 2));
        int missing = 8 - head.size() - tail.size();
        if (missing < 0 || (elision < 0 && missing != 0)) return null;
        byte[] out = new byte[16];
        int group = 0;
        for (int v : head) {
            out[group * 2] = (byte) (v >> 8);
            out[group * 2 + 1] = (byte) v;
            group++;
        }
        group += missing;
        for (int v : tail) {
            out[group * 2] = (byte) (v >> 8);
            out[group * 2 + 1] = (byte) v;
            group++;
        }
        return out;
    }

    private static List<Integer> ipv6Groups(String side) {
        List<Integer> out = new ArrayList<>();
        if (side.isEmpty()) return out;
        for (String part : side.split(":", -1)) {
            if (part.indexOf('.') >= 0) {
                String[] quad = part.split("\\.");
                out.add((Integer.parseInt(quad[0]) << 8) | Integer.parseInt(quad[1]));
                out.add((Integer.parseInt(quad[2]) << 8) | Integer.parseInt(quad[3]));
            } else {
                out.add(Integer.parseInt(part, 16));
            }
        }
        return out;
    }
}
