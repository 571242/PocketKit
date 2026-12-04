package cn.xianhua.pocketkit.proxy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Cloud routing rules: {@code {schemaVersion:1, rules:{direct:{...}, proxy:{...}}}}.
 *
 * <p>This payload is untrusted: unknown fields, unknown groups, malformed domains and malformed
 * CIDRs are rejected instead of being dropped, and the whole bundle is bounded in size and entry
 * count. Only four routing fields exist on purpose — the bundle can never carry nodes, code or an
 * arbitrary route/action. Pure Java (org.json + java.io) so tools/proxy-selftest runs off-device.
 */
public final class ProxyRules {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_BYTES = 12 * 1024 * 1024;
    public static final int MAX_ENTRIES = 300_000;

    private static final int MAX_DOMAIN_LENGTH = 253;
    /** Exact host: at least two labels, no wildcards. */
    private static final Pattern DOMAIN = Pattern.compile(
            "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+");
    /** Suffix: same as a domain but a single label (a TLD) and an optional leading dot are allowed. */
    private static final Pattern SUFFIX = Pattern.compile(
            "\\.?[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*");

    public final List<String> directDomain, directSuffix, directCidr, proxyDomain, proxySuffix;
    /** Lowercase hex SHA-256 of the exact bytes these rules were parsed from; "" for built-ins. */
    public String sha256 = "";

    private ProxyRules(List<String> directDomain, List<String> directSuffix, List<String> directCidr,
                       List<String> proxyDomain, List<String> proxySuffix) {
        this.directDomain = directDomain;
        this.directSuffix = directSuffix;
        this.directCidr = directCidr;
        this.proxyDomain = proxyDomain;
        this.proxySuffix = proxySuffix;
    }

    /**
     * Last-resort fallback used only if the packaged default asset cannot be read: private ranges,
     * which the runtime config already blocks before any rule runs. The real built-in list ships as
     * assets/proxy-rules-default.json and is read by {@link ProxyRulesStore#load()}.
     */
    public static ProxyRules fallback() {
        try {
            return parse("{\"schemaVersion\":1,\"rules\":{"
                    + "\"direct\":{\"ip_cidr\":[\"10.0.0.0/8\",\"172.16.0.0/12\",\"192.168.0.0/16\","
                    + "\"127.0.0.0/8\",\"169.254.0.0/16\",\"100.64.0.0/10\",\"fc00::/7\",\"fe80::/10\"]},"
                    + "\"proxy\":{\"domain\":[],\"domain_suffix\":[]}}}");
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** @throws IOException with a user-safe reason (never echoes a URL or credentials). */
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
        // proxy.ip_cidr would silently send traffic out through the proxy; the contract has no such field.
        rejectUnknown(proxy, "domain", "domain_suffix");

        int[] budget = {MAX_ENTRIES};
        return new ProxyRules(
                domains(direct, "domain", budget, true),
                domains(direct, "domain_suffix", budget, false),
                cidrs(direct, "ip_cidr", budget),
                domains(proxy, "domain", budget, true),
                domains(proxy, "domain_suffix", budget, false));
    }

    public boolean isEmpty() {
        return directDomain.isEmpty() && directSuffix.isEmpty() && directCidr.isEmpty()
                && proxyDomain.isEmpty() && proxySuffix.isEmpty();
    }

    public int entryCount() {
        return directDomain.size() + directSuffix.size() + directCidr.size()
                + proxyDomain.size() + proxySuffix.size();
    }

    // ---------------------------------------------------------------- hashing / persistence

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

    /** The wire form of a rules version: 64 lowercase hex characters, nothing else. */
    public static boolean isSha256Hex(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return false;
        }
        return true;
    }

    /**
     * The hub publishes the same hash twice (rulesVersion and rulesSha256). Either field alone is
     * accepted, but a pair that disagrees makes the payload inconsistent, so it is refused.
     */
    public static boolean versionsAgree(String rulesVersion, String rulesSha256) {
        String announced = rulesSha256 == null ? "" : rulesSha256.trim();
        String version = rulesVersion == null ? "" : rulesVersion.trim();
        String effective = announced.isEmpty() ? version : announced;
        if (!isSha256Hex(effective)) return false;
        return version.isEmpty() || announced.isEmpty() || version.equals(announced);
    }

    /**
     * Reads a persisted bundle and re-checks it against the expected hash. A bad local file reports
     * as absent, so a stale version string can never make broken rules look active.
     */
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

    /** Writes {@code data} through a sibling temp file so a crash never leaves a half-written bundle. */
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
            // Never weaken the crash-safety guarantee on an unsupported filesystem.
            temp.delete();
            return false;
        }
    }

    // ---------------------------------------------------------------- validation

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
            // sing-box accepts uppercase hex and bare addresses; normalising keeps a legitimate
            // bundle from being rejected wholesale over presentation.
            String value = ((String) raw).trim().toLowerCase(Locale.ROOT);
            if (!isIpOrCidr(value)) throw new IOException(key + " 含非法网段: " + preview(value));
            spend(budget);
            out.add(value);
        }
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    /** A bare address means a single-host range, which is what sing-box does with it too. */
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
        // Literals are validated structurally, never handed to InetAddress: getByName would resolve a
        // hostname, so malformed remote data could cause a DNS lookup during parsing.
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

    /** RFC 4291 text form: 8 groups, or one "::" elision; the last group may be an embedded IPv4. */
    private static boolean isIpv6(String value) {
        if (value.indexOf(':') < 0) return false;
        int elision = value.indexOf("::");
        if (elision != value.lastIndexOf("::")) return false; // at most one "::"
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
        return groups <= 7; // "::" stands for at least one zero group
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

    /** Remote values end up in messages and logs: keep them short and single-line. */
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
     * 一次分流模拟的结论。决策顺序与 {@link ProxyConfig#buildRuntimeConfig} 生成的路由规则逐级对应：
     * 嗅探/DNS 劫持 → 私网直连 → 精确代理域名 → 精确直连域名 → 后缀（层级深者优先，同层代理优先）
     * → 国内 DNS 解析后匹配 CN 网段 → final 代理。全局与直连模式不读取云规则。
     */
    public static final class Decision {
        /** 规范化后的主机名或 IP。 */
        public final String host;
        public final boolean ipLiteral;
        /** "proxy" 或 "direct"。 */
        public final String outbound;
        /** "proxy-dns"、"direct-dns"；IP 目标无需解析时为空串。 */
        public final String dns;
        /** 命中规则的中文说明。 */
        public final String rule;
        /** 域名未命中任何域名规则，最终取决于国内 DNS 解析出的 IP 是否落入 CN 网段。 */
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
            return "proxy-dns".equals(dns) ? "proxy-dns · 1.1.1.1（TCP，经代理）" : "direct-dns · 223.5.5.5（UDP，直连）";
        }
    }

    /** 模拟专用的哈希索引：10 万级条目下一次查询只需枚举主机名的各级后缀。 */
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
            // 与 ProxyConfig.addSuffixRules 一致：直连后缀总是额外带上 .cn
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

    /**
     * 离线模拟一个目标在指定模式下的分流结果。
     *
     * @param rules      当前生效的规则；规则模式下为 null 表示未加载云规则（仅 .cn 直连）
     * @param input      域名、网址或 IP（会自动去掉协议、路径、端口与账户信息）
     * @param mode       "Rule" / "Global" / "Direct"（大小写不敏感）
     * @param resolvedIp 可选：国内 DNS 对该域名的解析结果，用于判定私网与 CN 网段；可为 null
     * @throws IllegalArgumentException 输入为空或无法识别
     */
    public static Decision simulate(ProxyRules rules, String input, String mode) {
        return simulate(rules, input, mode, null);
    }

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
            steps.add("直连模式：路由只保留协议嗅探与 DNS 劫持，final = direct");
            return new Decision(host, isIp, "direct", isIp ? "" : "direct-dns", "直连模式（全部直连，不读取云规则）", false, steps);
        }
        String[] domainHit = isIp || global ? null : domainMatch(rules, host);
        String dns = isIp ? "" : global ? "proxy-dns" : domainHit == null ? "proxy-dns" : domainHit[0] + "-dns";
        steps.add("① 嗅探协议，劫持 DNS 请求（" + (isIp ? "目标为 IP，无需解析" : "DNS 走 " + dns) + "）");
        if (resolved != null && isPrivate(resolved)) {
            steps.add("② 目标 IP 属于私网/保留地址 → 直连（ip_is_private）");
            return new Decision(host, isIp, "direct", dns, "私网/保留地址直连", false, steps);
        }
        steps.add("② 非私网地址" + (resolved == null ? "（未提供解析结果，按公网处理）" : ""));
        if (global) {
            steps.add("③ 全局模式不读取云规则 → final = proxy");
            return new Decision(host, isIp, "proxy", dns, "全局模式（除私网外全部代理）", false, steps);
        }
        if (isIp) {
            steps.add("③ 目标为 IP，不参与域名与后缀规则");
        } else if (domainHit != null) {
            steps.add("③ 命中" + domainHit[1] + " → " + ("proxy".equals(domainHit[0]) ? "代理" : "直连"));
            return new Decision(host, false, domainHit[0], dns, domainHit[1], false, steps);
        } else {
            steps.add("③ 未命中任何精确域名或后缀规则");
        }
        if (rules == null || rules.directCidr.isEmpty()) {
            steps.add("④ 未加载 CN 网段规则 → final = proxy");
            return new Decision(host, isIp, "proxy", dns, "兜底规则 final（代理）", false, steps);
        }
        if (resolved == null) {
            steps.add("④ 需用 direct-dns 解析后匹配 CN 网段：落入则直连，否则 final = proxy");
            return new Decision(host, false, "proxy", dns, "待定：取决于国内 DNS 解析出的 IP 是否属于 CN 网段", true, steps);
        }
        String cidr = cidrMatch(rules.index(), resolved);
        if (cidr != null) {
            steps.add("④ " + (isIp ? "目标 IP" : "国内 DNS 解析结果 " + preview(resolvedIp)) + " 命中 CN 网段 " + cidr + " → 直连");
            return new Decision(host, isIp, "direct", dns, "CN 网段 " + cidr, false, steps);
        }
        steps.add("④ " + (isIp ? "目标 IP" : "解析结果 " + preview(resolvedIp)) + " 不属于 CN 网段 → final = proxy");
        return new Decision(host, isIp, "proxy", dns, "兜底规则 final（代理）", false, steps);
    }

    /** 返回 {出站, 说明}；未命中返回 null。规则为 null 时退回内置 .cn 分流。 */
    private static String[] domainMatch(ProxyRules rules, String host) {
        if (rules == null) {
            return host.endsWith(".cn") ? new String[]{"direct", "内置后缀 .cn（未加载云规则）"} : null;
        }
        Index idx = rules.index();
        if (idx.proxyDomain.contains(host)) return new String[]{"proxy", "精确代理域名 " + host};
        if (idx.directDomain.contains(host)) return new String[]{"direct", "精确直连域名 " + host};
        String bestRule = null;
        String bestSide = null;
        int bestDepth = 0;
        // 枚举各级后缀：普通后缀匹配自身及子域名，带点后缀只匹配子域名。
        for (int dot = -1; dot < host.length(); dot = host.indexOf('.', dot + 1)) {
            String plain = host.substring(dot + 1);
            String dotted = dot >= 0 ? host.substring(dot) : null;
            for (String candidate : new String[]{plain, dotted}) {
                if (candidate == null || candidate.isEmpty() || ".".equals(candidate)) continue;
                int depth = suffixDepth(candidate);
                // 层级深者优先；同层时代理优先（与 addSuffixRules 的生成顺序一致）。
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

    /** 与 ProxyConfig.suffixesByDepth 相同的层级算法。 */
    private static int suffixDepth(String suffix) {
        int depth = 1;
        for (int i = 1; i < suffix.length(); i++) if (suffix.charAt(i) == '.') depth++;
        return depth;
    }

    private static String cidrMatch(Index idx, byte[] address) {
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

    /** sing-box ip_is_private 覆盖的非公网地址：私网、回环、链路本地、组播与未指定地址。 */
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
                // 保留原值，交给后续格式校验给出可读提示
            }
        }
        return s;
    }

    /** 结构化解析 IP 字面量（绝不触发 DNS），IPv4 返回 4 字节、IPv6 返回 16 字节，非法返回 null。 */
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
