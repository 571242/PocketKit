package cn.xianhua.pocketkit.proxy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.json.JSONArray;
import org.json.JSONException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Subscription payloads -> sing-box 1.14 outbound JSON, plus runtime config assembly.
 *
 * <p>Pure Java (SnakeYAML + org.json) so tools/proxy-selftest can run off-device.
 * Config objects are built as plain {@code Map}/{@code List} and serialized once, because Android's
 * org.json throws checked exceptions on every mutation accessor.
 * Unsupported options are rejected with a readable reason instead of being silently dropped.
 */
public final class ProxyConfig {
    /** 自动选优（sing-box 原生 urltest）出站标签与 UI 展示名。 */
    public static final String AUTO_SELECT_TAG = "auto";
    public static final String AUTO_SELECT_NAME = "自动选优";

    /** 局域网与 Captive Portal 探测域名：必须经底层物理网络的本地解析器解析，不能发往公共 DNS。 */
    private static final List<Object> LOCAL_DNS_SUFFIXES = Collections.unmodifiableList(Arrays.asList(
            ".lan", ".local",
            "msftconnecttest.com", "msftncsi.com", "captive.apple.com"));

    /** 不适合返回 Fake-IP 的时间同步与微信/腾讯核心后缀，统一走直连真实解析。 */
    private static final List<Object> DIRECT_DNS_BYPASS_SUFFIXES = Collections.unmodifiableList(Arrays.asList(
            ".ntp.org",
            "time.apple.com", "time.windows.com", "time.cloudflare.com",
            "weixin.qq.com", "wechat.com", "qpic.cn", "servicewechat.com"));

    /** TUN 排除的局域网/保留段（特意保留 172.16.0.0/12 不排除，避免误绕过 172.19.0.1/30 与 172.19.0.2 TUN DNS）。 */
    private static final List<Object> TUN_ROUTE_EXCLUDE_IPV4 = Collections.unmodifiableList(Arrays.asList(
            "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8",
            "169.254.0.0/16", "192.168.0.0/16", "224.0.0.0/4", "255.255.255.255/32"));

    /** Types we can translate to a complete sing-box outbound. */
    private static final Set<String> TYPES =
            new HashSet<>(Arrays.asList("vless", "vmess", "trojan", "shadowsocks", "hysteria2"));

    private static final Set<String> FINGERPRINTS = new HashSet<>(Arrays.asList(
            "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized",
            "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle", "chrome_pq", "chrome_pq_psk"));

    private static final Pattern CONFIG_MARKER =
            Pattern.compile("(?m)^\\s*[\"']?(proxies|Proxy|outbounds)[\"']?\\s*:");

    private static final Pattern BANDWIDTH_PATTERN =
            Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)\\s*([a-zA-Z/]*)$");

    /** One parsed proxy: either a complete outbound JSON, or a rejection reason. */
    public static final class Entry {
        public final String name;
        public final String type;
        public final String server;
        public final int port;
        /** sing-box outbound JSON (no tag), null when rejected. */
        public final String outboundJson;
        /** Why this entry cannot be used, null when usable. */
        public final String rejectReason;

        Entry(String name, String type, String server, int port, String outboundJson, String rejectReason) {
            this.name = name;
            this.type = type;
            this.server = server;
            this.port = port;
            this.outboundJson = outboundJson;
            this.rejectReason = rejectReason;
        }

        public boolean usable() {
            return outboundJson != null;
        }
    }

    private ProxyConfig() {}

    // ---------------------------------------------------------------- entry points

    /** Auto-detect Clash or sing-box JSON/YAML, base64-wrapped or plain URI lists. */
    public static List<Entry> parse(String content) {
        List<Entry> out = new ArrayList<>();
        if (content == null) return out;
        String text = content.trim();
        if (text.startsWith("\uFEFF")) text = text.substring(1).trim();
        if (text.isEmpty()) return out;

        String decoded = decodeBase64Text(text);
        if (decoded != null) text = decoded;
        if (text.startsWith("{") || text.startsWith("[") || CONFIG_MARKER.matcher(text).find()) {
            List<Entry> config = parseClash(text);
            if (!config.isEmpty()) return config;
        }
        return parseUris(text);
    }

    /** Clash / Clash.Meta proxies or sing-box outbounds (JSON is valid YAML). */
    static List<Entry> parseClash(String text) {
        List<Entry> out = new ArrayList<>();
        Object root;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(true);
            options.setCodePointLimit(9_000_000);
            // 放宽 YAML 别名引用上限，避免含大量锚点的订阅解析出 0 节点
            options.setMaxAliasesForCollections(512);
            root = new Yaml(new SafeConstructor(options)).load(text);
        } catch (Throwable t) {
            return out;
        }
        if (!(root instanceof Map)) return out;
        Map<?, ?> map = (Map<?, ?>) root;
        Object proxies = map.get("proxies");
        if (proxies == null) proxies = map.get("Proxy");
        boolean nativeOutbounds = false;
        if (!(proxies instanceof List)) {
            proxies = map.get("outbounds");
            nativeOutbounds = true;
        }
        if (!(proxies instanceof List)) return out;
        for (Object item : (List<?>) proxies) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> proxy = (Map<?, ?>) item;
            if (!nativeOutbounds) out.add(entryFromClash(proxy));
            else if (proxy.containsKey("server")) out.add(entryFromNative(proxy));
        }
        return out;
    }

    private static Entry entryFromNative(Map<?, ?> proxy) {
        String type = normalizeType(str(proxy.get("type")));
        String server = str(proxy.get("server"));
        int port = parseInt(str(proxy.get("server_port")), 0);
        String name = firstNonEmpty(str(proxy.get("tag")), server + ":" + port);
        try {
            if (!TYPES.contains(type)) throw new Reject("不支持的协议: " + type);
            if (server.isEmpty() || port <= 0 || port > 65535) throw new Reject("缺少有效 server/port");
            if (!str(proxy.get("detour")).isEmpty()) throw new Reject("节点依赖其他出站 (detour)");
            if ("vless".equals(type) || "vmess".equals(type)) require(str(proxy.get("uuid")), "缺少 uuid");
            if ("trojan".equals(type) || "shadowsocks".equals(type) || "hysteria2".equals(type)) {
                require(str(proxy.get("password")), "缺少 password");
            }
            if ("shadowsocks".equals(type)) require(str(proxy.get("method")), "缺少加密方式");
            Map<String, Object> outbound = new LinkedHashMap<>();
            boolean visionVless = "vless".equals(type) && "xtls-rprx-vision".equals(str(proxy.get("flow")));
            for (Map.Entry<?, ?> field : proxy.entrySet()) {
                if (!(field.getKey() instanceof String)) throw new Reject("出站字段名无效");
                String key = (String) field.getKey();
                if ("tag".equals(key)) continue;
                // sing-box 1.14 移除了出站级 domain_strategy，外部配置的 domain_resolver 在本机运行配置中不存在
                if ("domain_strategy".equals(key) || "domain_resolver".equals(key)) continue;
                // XTLS-Vision 与 sing-mux 冲突会导致频繁 EOF 断流，导入时主动剥离 multiplex
                if (visionVless && "multiplex".equals(key)) continue;
                outbound.put(key, field.getValue());
            }
            outbound.put("type", type);
            outbound.put("server", server);
            outbound.put("server_port", port);
            if ("vless".equals(type) && !outbound.containsKey("packet_encoding")) {
                outbound.put("packet_encoding", "xudp");
            }
            return new Entry(name, type, server, port, json(outbound), null);
        } catch (Reject | RuntimeException error) {
            return rejected(name, type, server, port, error instanceof Reject ? error.getMessage() : "出站配置无效");
        }
    }

    /** One proxy URI per line; unknown lines are ignored. */
    public static List<Entry> parseUris(String text) {
        List<Entry> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.split("[\\r\\n]+")) {
            String raw = line.trim();
            if (raw.isEmpty() || raw.startsWith("//")) continue;
            if (raw.indexOf("://") <= 0) continue;
            Entry entry = parseUri(raw);
            if (entry != null) out.add(entry);
        }
        return out;
    }

    /** Never throws: failures come back as a rejected entry. */
    public static Entry parseUri(String raw) {
        if (raw == null) return null;
        String uri = raw.trim();
        String name = "";
        int hash = uri.indexOf('#');
        if (hash >= 0) {
            name = urlDecode(uri.substring(hash + 1)).trim();
            uri = uri.substring(0, hash);
        }
        int schemeEnd = uri.indexOf("://");
        if (schemeEnd <= 0) return null;
        String scheme = uri.substring(0, schemeEnd).toLowerCase(Locale.ROOT);

        String query = "";
        String body = uri.substring(schemeEnd + 3);
        int q = body.indexOf('?');
        if (q >= 0) {
            query = body.substring(q + 1);
            body = body.substring(0, q);
        }
        body = body.trim();
        Map<String, String> params = parseQuery(query);
        String type = normalizeType(scheme);

        try {
            if ("vmess".equals(type)) return entryFromVmess(body, name, params);
            if (!TYPES.contains(type)) {
                return rejected(name, type, "", 0, "不支持的协议: " + scheme);
            }

            String user = null;
            String hostPart = body;
            int at = body.lastIndexOf('@');
            if (at >= 0) {
                user = urlDecode(body.substring(0, at));
                hostPart = body.substring(at + 1);
            }
            if ("shadowsocks".equals(type)) {
                if (at < 0) {
                    // Legacy form: ss://base64(method:password@host:port)
                    String decoded = decodeText(b64(body));
                    if (decoded == null) return rejected(name, type, "", 0, "ss 链接缺少可解析的凭据");
                    int inner = decoded.lastIndexOf('@');
                    if (inner < 0) return rejected(name, type, "", 0, "ss 链接缺少服务器地址");
                    user = decoded.substring(0, inner);
                    hostPart = decoded.substring(inner + 1);
                } else if (user.indexOf(':') < 0) {
                    // SIP002 form: userinfo is base64(method:password)
                    String decoded = decodeText(b64(user));
                    if (decoded != null && decoded.indexOf(':') > 0) user = decoded;
                }
            }
            String[] hostPort = splitHostPort(hostPart);
            String server = hostPort[0];
            int port = parseInt(hostPort[1], 0);
            if (name.isEmpty()) name = server.isEmpty() ? "未命名节点" : server + ":" + port;
            if (server.isEmpty() || port <= 0) return rejected(name, type, server, port, "缺少 server/port");

            Svc svc = svcFromUri(type, server, port, user == null ? "" : user, params);
            applyWsPathEd(svc);
            return new Entry(name, type, server, port, json(buildOutbound(svc)), null);
        } catch (Reject reject) {
            String[] hostPort = splitHostPort(body.substring(body.lastIndexOf('@') + 1));
            return rejected(name.isEmpty() ? type + " 节点" : name, type, hostPort[0],
                    parseInt(hostPort[1], 0), reject.getMessage());
        } catch (Exception e) {
            return rejected(name.isEmpty() ? type + " 节点" : name, type, "", 0, "链接无法解析");
        }
    }

    /** Clash and share links disagree on some names (ss/shadowsocks, hy2/hysteria2). */
    private static String normalizeType(String raw) {
        String type = lower(raw);
        if ("ss".equals(type) || "shadowsocks".equals(type)) return "shadowsocks";
        if ("hy2".equals(type) || "hysteria2".equals(type)) return "hysteria2";
        return type;
    }

    /**
     * Runtime config: TUN + mixed + clash-api + DNS split routing.
     *
     * @param outboundJson sing-box outbound JSON of the selected node (tag assigned here), null only for DIRECT
     * @param mode         "rule" / "global" / "direct" (any case)
     * @param secret       clash_api secret; null/empty disables it
     */
    public static String buildRuntimeConfig(String outboundJson, String mode, String secret) {
        return buildRuntimeConfig(outboundJson, mode, secret, null);
    }

    /**
     * Same as the three-argument form plus cloud routing rules. {@code rules == null} means "no cloud
     * rules": RULE mode then only splits on private IPs and .cn, exactly like before the rules feature.
     *
     * <p>RULE order: sniff, DNS hijack, private IP direct, exact proxy/direct hosts, suffixes from
     * most to least specific (proxy first at equal depth), CN CIDRs direct, final proxy.
     * GLOBAL and DIRECT ignore the bundle entirely.
     */
    public static String buildRuntimeConfig(String outboundJson, String mode, String secret, ProxyRules rules) {
        return buildRuntimeConfigWithPool(outboundJson, null, mode, secret, rules);
    }

    /**
     * 构建完整运行时配置，并可选地将候选节点池以独立 tag 注册到 outbounds（不挂载路由，仅供本机
     * Clash API 并发发起 HTTP 204 真连接测速）。当 {@code extraOutbounds} 为空时，输出与原四参方法完全一致。
     */
    public static String buildRuntimeConfigWithPool(String outboundJson, Map<String, String> extraOutbounds,
                                                    String mode, String secret, ProxyRules rules) {
        return buildRuntimeConfigWithPool(outboundJson, extraOutbounds, mode, secret, rules, 9090);
    }

    /**
     * 构建完整运行时配置，支持指定本机 Clash API 监听端口（{@code <= 0} 或越界时回退 9090）。
     */
    public static String buildRuntimeConfigWithPool(String outboundJson, Map<String, String> extraOutbounds,
                                                    String mode, String secret, ProxyRules rules, int clashApiPort) {
        return buildRuntimeConfigInternal(outboundJson, extraOutbounds, null, false, mode, secret, rules, clashApiPort,
                ProxyRules.DnsFilterOptions.DISABLED);
    }

    /** 构建带可选本地 DNS 过滤与防追踪参数的运行时配置（兼容单节点/直连模式）。 */
    public static String buildRuntimeConfigWithPool(String outboundJson, Map<String, String> extraOutbounds,
                                                    String mode, String secret, ProxyRules rules, int clashApiPort,
                                                    ProxyRules.DnsFilterOptions dnsFilter) {
        return buildRuntimeConfigInternal(outboundJson, extraOutbounds, null, false, mode, secret, rules, clashApiPort,
                dnsFilter == null ? ProxyRules.DnsFilterOptions.DISABLED : dnsFilter);
    }

    /**
     * 构建面向毫秒级热切换的统一运行时配置：将全部可用节点注册为独立出站，挂载 {@code selector("proxy")}
     * 与原生 {@code urltest("auto")} 自动故障切换组，并通过 {@code clash_mode} 实现规则/全局/直连无感瞬切。
     *
     * @param nodeOutbounds tag -> outbound JSON 有序映射（至少 1 个可用节点）
     * @param selectedTag   初始选中的节点 tag 或 {@link #AUTO_SELECT_TAG}
     */
    public static String buildUnifiedRuntimeConfig(Map<String, String> nodeOutbounds, String selectedTag,
                                                   String mode, String secret, ProxyRules rules, int clashApiPort) {
        return buildUnifiedRuntimeConfig(nodeOutbounds, selectedTag, mode, secret, rules, clashApiPort,
                ProxyRules.DnsFilterOptions.DISABLED);
    }

    /** 构建带可选本地 DNS 过滤与防追踪参数的统一热切换运行时配置。 */
    public static String buildUnifiedRuntimeConfig(Map<String, String> nodeOutbounds, String selectedTag,
                                                   String mode, String secret, ProxyRules rules, int clashApiPort,
                                                   ProxyRules.DnsFilterOptions dnsFilter) {
        if (nodeOutbounds == null || nodeOutbounds.isEmpty()) {
            throw new IllegalArgumentException("统一运行时配置至少需要一个有效节点");
        }
        return buildRuntimeConfigInternal(null, nodeOutbounds, selectedTag, true, mode, secret, rules, clashApiPort,
                dnsFilter == null ? ProxyRules.DnsFilterOptions.DISABLED : dnsFilter);
    }

    private static String canonicalClashMode(String mode) {
        String normalized = mode == null ? "" : mode.trim();
        if ("direct".equalsIgnoreCase(normalized)) return "Direct";
        if ("global".equalsIgnoreCase(normalized)) return "Global";
        return "Rule";
    }

    private static String buildRuntimeConfigInternal(String outboundJson, Map<String, String> extraOutbounds,
                                                     String selectedTag, boolean unifiedSelector,
                                                     String mode, String secret, ProxyRules rules, int clashApiPort,
                                                     ProxyRules.DnsFilterOptions dnsFilter) {
        ProxyRules.DnsFilterOptions filter = dnsFilter == null ? ProxyRules.DnsFilterOptions.DISABLED : dnsFilter;
        boolean filterEnabled = filter.enabled;
        boolean filterHasRuleSet = filterEnabled && filter.hasRuleSet();
        String canonicalMode = canonicalClashMode(mode);
        boolean directOnly = !unifiedSelector && "Direct".equals(canonicalMode);
        boolean globalOnly = !unifiedSelector && "Global".equals(canonicalMode);
        String finalOut = directOnly ? "direct" : "proxy";
        int apiPort = (clashApiPort > 0 && clashApiPort <= 65535) ? clashApiPort : 9090;

        List<Object> outbounds = new ArrayList<>();
        outbounds.add(map("type", "direct", "tag", "direct"));
        if (unifiedSelector) {
            List<Map<String, Object>> validNodes = new ArrayList<>();
            List<Object> validNodeTags = new ArrayList<>();
            if (extraOutbounds != null) {
                for (Map.Entry<String, String> item : extraOutbounds.entrySet()) {
                    String tag = item.getKey();
                    String raw = item.getValue();
                    if (tag == null || tag.isEmpty() || "direct".equals(tag)
                            || "proxy".equals(tag) || AUTO_SELECT_TAG.equals(tag)) continue;
                    if (raw == null || raw.trim().isEmpty()) continue;
                    try {
                        Map<String, Object> candidate = new LinkedHashMap<>(readFlatJson(raw));
                        candidate.put("tag", tag);
                        validNodes.add(candidate);
                        validNodeTags.add(tag);
                    } catch (RuntimeException ignored) {
                        // 单个坏候选节点绝不能阻断主隧道启动
                    }
                }
            }
            if (validNodes.isEmpty()) {
                throw new IllegalArgumentException("当前模式需要有效节点，但未提供可用 outbound 配置");
            }
            List<Object> selectorMembers = new ArrayList<>(validNodeTags.size() + 1);
            selectorMembers.add(AUTO_SELECT_TAG);
            selectorMembers.addAll(validNodeTags);

            String defaultChoice = AUTO_SELECT_TAG.equals(selectedTag)
                    ? AUTO_SELECT_TAG
                    : (selectedTag != null && validNodeTags.contains(selectedTag)
                            ? selectedTag : String.valueOf(validNodeTags.get(0)));

            Map<String, Object> selector = new LinkedHashMap<>();
            selector.put("type", "selector");
            selector.put("tag", "proxy");
            selector.put("outbounds", selectorMembers);
            selector.put("default", defaultChoice);
            // 手动切节点时仅打断旧代理连接，国内直连完全不受影响
            selector.put("interrupt_exist_connections", true);
            outbounds.add(selector);

            Map<String, Object> urltest = new LinkedHashMap<>();
            urltest.put("type", "urltest");
            urltest.put("tag", AUTO_SELECT_TAG);
            urltest.put("outbounds", validNodeTags);
            urltest.put("url", "http://www.gstatic.com/generate_204");
            urltest.put("interval", "5m");
            urltest.put("tolerance", 50);
            urltest.put("idle_timeout", "15m");
            urltest.put("interrupt_exist_connections", false);
            outbounds.add(urltest);

            outbounds.addAll(validNodes);
        } else {
            if (!directOnly) {
                if (outboundJson == null || outboundJson.trim().isEmpty()) {
                    throw new IllegalArgumentException("当前模式需要有效节点，但未提供 outbound 配置");
                }
                Map<String, Object> proxy = new LinkedHashMap<>(readFlatJson(outboundJson));
                proxy.put("tag", "proxy");
                outbounds.add(proxy);
            }
            if (extraOutbounds != null && !extraOutbounds.isEmpty()) {
                for (Map.Entry<String, String> item : extraOutbounds.entrySet()) {
                    String tag = item.getKey();
                    String raw = item.getValue();
                    if (tag == null || tag.isEmpty() || "direct".equals(tag) || "proxy".equals(tag)) continue;
                    if (raw == null || raw.trim().isEmpty()) continue;
                    try {
                        Map<String, Object> candidate = new LinkedHashMap<>(readFlatJson(raw));
                        candidate.put("tag", tag);
                        outbounds.add(candidate);
                    } catch (RuntimeException ignored) {
                        // 单个坏候选节点绝不能阻断主隧道启动
                    }
                }
            }
        }

        List<Object> servers = new ArrayList<>();
        if (!directOnly) {
            servers.add(dnsServer("proxy-dns", "https", "1.1.1.1", "proxy"));
        }
        // 直连 DNS 使用轻量无状态的 UDP 223.5.5.5，避免弱网/NAT 超时时单点 DoH HTTP/2 TLS 半死拖垮国内与节点域名解析
        servers.add(dnsServer("direct-dns", "udp", "223.5.5.5", "direct"));
        if (!directOnly) {
            Map<String, Object> fakeip = new LinkedHashMap<>();
            fakeip.put("type", "fakeip");
            fakeip.put("tag", "fakeip-dns");
            fakeip.put("inet4_range", "198.18.0.0/15");
            servers.add(fakeip);
        }
        // 平台本地解析器（走底层物理网络），用于局域网主机名与 Captive Portal 探测
        servers.add(map("type", "local", "tag", "local-dns"));

        boolean attachSplitRules = !directOnly && !globalOnly;
        boolean binaryRules = attachSplitRules && rules != null && rules.hasBinaryRuleSets();
        boolean legacyRules = attachSplitRules && rules != null && !binaryRules;
        List<Object> routeSuffixRules = new ArrayList<>();
        List<Object> dnsSuffixRules = new ArrayList<>();
        if (legacyRules) addSuffixRules(routeSuffixRules, dnsSuffixRules, rules);
        List<Object> routeRuleSets = new ArrayList<>();
        if (filterHasRuleSet) {
            routeRuleSets.add(map(
                    "type", "local",
                    "tag", ProxyRules.TAG_GEOSITE_ADS,
                    "format", "binary",
                    "path", filter.blockRuleSetPath));
        }
        List<Object> routeRules = new ArrayList<>();
        routeRules.add(map("action", "sniff"));
        routeRules.add(map("protocol", "dns", "action", "hijack-dns"));
        if (filterEnabled) {
            // 路由层兜底拦截广告/追踪域名的直连或 SNI 流量；直连绕过后缀与白名单通过 logical invert 跳过
            routeRules.add(buildFilterRejectRule(filter, true));
        }
        if (!directOnly) {
            if (unifiedSelector) {
                routeRules.add(map("clash_mode", "Direct", "action", "route", "outbound", "direct"));
            }
            routeRules.add(map("ip_is_private", true, "action", "route", "outbound", "direct"));
            if (unifiedSelector) {
                // 统一配置下 Global 分流先于 rule_set，必须在此显式保留 Global 模式拦截 QUIC
                routeRules.add(map("type", "logical", "mode", "and",
                        "rules", list(map("clash_mode", "Global"), map("protocol", "quic")),
                        "action", "reject", "no_drop", true));
                routeRules.add(map("clash_mode", "Global", "action", "route", "outbound", "proxy"));
            } else if (globalOnly) {
                routeRules.add(map("protocol", "quic", "action", "reject", "no_drop", true));
            }
            if (binaryRules) {
                Map<String, String> paths = rules.ruleSetPaths();
                for (Map.Entry<String, String> entry : paths.entrySet()) {
                    routeRuleSets.add(map(
                            "type", "local",
                            "tag", entry.getKey(),
                            "format", "binary",
                            "path", entry.getValue()));
                }
                List<String> privateTags = new ArrayList<>();
                if (paths.containsKey(ProxyRules.TAG_GEOSITE_PRIVATE)) privateTags.add(ProxyRules.TAG_GEOSITE_PRIVATE);
                if (paths.containsKey(ProxyRules.TAG_GEOIP_PRIVATE)) privateTags.add(ProxyRules.TAG_GEOIP_PRIVATE);
                if (!privateTags.isEmpty()) {
                    routeRules.add(map("rule_set", privateTags, "action", "route", "outbound", "direct"));
                }
                if (paths.containsKey(ProxyRules.TAG_GEOSITE_CN)) {
                    routeRules.add(map("rule_set", list(ProxyRules.TAG_GEOSITE_CN), "action", "route", "outbound", "direct"));
                }
                if (paths.containsKey(ProxyRules.TAG_GEOIP_CN)) {
                    // 仅直接匹配 IP 字面量，不再对未知海外域名强行同步查国内 DNS，彻底消除解析阻塞与 DNS 污染拖慢
                    routeRules.add(map("rule_set", list(ProxyRules.TAG_GEOIP_CN), "action", "route", "outbound", "direct"));
                }
                // 直连域名与国内 IP 放行后再拦截剩余 QUIC，避免误杀国内与微信 UDP 443，同时促使海外站点快速回退 TCP
                routeRules.add(map("protocol", "quic", "action", "reject", "no_drop", true));
                if (paths.containsKey(ProxyRules.TAG_GEOSITE_GEOLOCATION_NOT_CN)) {
                    routeRules.add(map("rule_set", list(ProxyRules.TAG_GEOSITE_GEOLOCATION_NOT_CN), "action", "route", "outbound", "proxy"));
                }
            } else if (legacyRules) {
                // Exact hosts precede suffixes: preserve Chinese Apple service exceptions.
                // Within each specificity tier an explicit proxy match wins.
                addDomainRule(routeRules, rules.proxyDomain, Collections.emptyList(), "proxy");
                addDomainRule(routeRules, rules.directDomain, Collections.emptyList(), "direct");
                routeRules.addAll(routeSuffixRules);
                if (!rules.directCidr.isEmpty()) {
                    routeRules.add(map("ip_cidr", new ArrayList<Object>(rules.directCidr),
                            "action", "route", "outbound", "direct"));
                }
                routeRules.add(map("protocol", "quic", "action", "reject", "no_drop", true));
            } else if (!globalOnly) {
                // No cloud rules yet: keep the original .cn-only split.
                routeRules.add(map("domain_suffix", list(".cn"), "action", "route", "outbound", "direct"));
                routeRules.add(map("protocol", "quic", "action", "reject", "no_drop", true));
            }
        }

        Map<String, Object> tun = new LinkedHashMap<>();
        tun.put("type", "tun");
        tun.put("tag", "tun-in");
        // 默认仅开启 IPv4 TUN，规避无 IPv6 出口时的 Happy Eyeballs 黑洞等待
        tun.put("address", list("172.19.0.1/30"));
        // Android 本地 TUN 通道采用 9000 MTU（SFA 默认值），大幅降低大文件下载时的内核态/用户态拷贝次数
        tun.put("mtu", 9000);
        tun.put("stack", "mixed");
        tun.put("auto_route", true);
        tun.put("strict_route", false);
        tun.put("route_exclude_address", new ArrayList<>(TUN_ROUTE_EXCLUDE_IPV4));

        Map<String, Object> mixed = new LinkedHashMap<>();
        mixed.put("type", "mixed");
        mixed.put("tag", "mixed-in");
        mixed.put("listen", "127.0.0.1");
        mixed.put("listen_port", 2080);

        Map<String, Object> route = new LinkedHashMap<>();
        if (!routeRuleSets.isEmpty()) route.put("rule_set", routeRuleSets);
        route.put("rules", routeRules);
        route.put("final", finalOut);
        route.put("auto_detect_interface", true);
        // 代理服务器域名靠国内 DNS 解析，避免经代理 DNS 造成的解析回环。
        route.put("default_domain_resolver", "direct-dns");

        Map<String, Object> dns = new LinkedHashMap<>();
        dns.put("servers", servers);
        dns.put("final", directOnly ? "direct-dns" : "proxy-dns");
        // Some node exits return AAAA records but cannot complete IPv6 TLS; preference is not a filter.
        dns.put("strategy", directOnly ? "prefer_ipv4" : "ipv4_only");
        dns.put("optimistic", true);
        if (!directOnly) {
            List<Object> dnsRules = new ArrayList<>();
            // 局域网与 Captive Portal 探测走底层物理网络的本地解析器，避免公共 DNS 无法解析内网名
            dnsRules.add(map("domain_suffix", new ArrayList<>(LOCAL_DNS_SUFFIXES),
                    "action", "route", "server", "local-dns"));
            // 时间同步与微信/腾讯核心后缀走直连真实解析，避免 Fake-IP 影响系统授时与直连服务
            dnsRules.add(map("domain_suffix", new ArrayList<>(DIRECT_DNS_BYPASS_SUFFIXES),
                    "action", "route", "server", "direct-dns"));
            if (filterEnabled) {
                // 必须在 fakeip-dns 和 clash_mode Direct/Global 之前拦截，避免广告域名被 Fake-IP 秒回或漏拦
                dnsRules.add(buildFilterRejectRule(filter, false));
            }
            if (binaryRules) {
                Map<String, String> paths = rules.ruleSetPaths();
                if (paths.containsKey(ProxyRules.TAG_GEOSITE_PRIVATE)) {
                    // 必须在 clash_mode Direct 之前路由至 local-dns，避免直连模式下内网域名发往公共 direct-dns (223.5.5.5)
                    dnsRules.add(map("rule_set", list(ProxyRules.TAG_GEOSITE_PRIVATE), "action", "route", "server", "local-dns"));
                }
            }
            if (unifiedSelector) {
                dnsRules.add(map("clash_mode", "Direct", "action", "route", "server", "direct-dns"));
            }
            if (binaryRules) {
                Map<String, String> paths = rules.ruleSetPaths();
                if (unifiedSelector) {
                    addUnifiedGlobalDnsRules(dnsRules);
                }
                if (paths.containsKey(ProxyRules.TAG_GEOSITE_CN)) {
                    dnsRules.add(map("rule_set", list(ProxyRules.TAG_GEOSITE_CN), "action", "route", "server", "direct-dns"));
                }
            } else if (legacyRules) {
                if (unifiedSelector) {
                    addUnifiedGlobalDnsRules(dnsRules);
                }
                addDnsRule(dnsRules, rules.proxyDomain, Collections.emptyList(), "proxy-dns");
                addDnsRule(dnsRules, rules.directDomain, Collections.emptyList(), "direct-dns");
                dnsRules.addAll(dnsSuffixRules);
            } else if (!globalOnly) {
                if (unifiedSelector) {
                    addUnifiedGlobalDnsRules(dnsRules);
                }
                dnsRules.add(map("domain_suffix", list(".cn"), "action", "route", "server", "direct-dns"));
            }
            // 代理与未知域名的 HTTPS/SVCB 查询直接返回空 NOERROR，消除跨国 DoH 往返与 h3/QUIC 回退卡顿
            dnsRules.add(map("query_type", list("HTTPS", "SVCB"), "action", "predefined", "rcode", "NOERROR"));
            // 所有海外/未知域名的 A/AAAA 查询直接由本地 Fake-IP 0ms 秒回，省去整轮跨国 DNS RTT；非 A/AAAA 回退 proxy-dns
            dnsRules.add(map("query_type", list("A", "AAAA"), "action", "route", "server", "fakeip-dns"));
            dns.put("rules", dnsRules);
        } else {
            List<Object> dnsRules = new ArrayList<>();
            dnsRules.add(map("domain_suffix", new ArrayList<>(LOCAL_DNS_SUFFIXES),
                    "action", "route", "server", "local-dns"));
            if (filterEnabled) {
                // 纯直连模式下仍支持本地 DNS 防追踪与广告拦截
                dnsRules.add(map("domain_suffix", new ArrayList<>(DIRECT_DNS_BYPASS_SUFFIXES),
                        "action", "route", "server", "direct-dns"));
                dnsRules.add(buildFilterRejectRule(filter, false));
            }
            dns.put("rules", dnsRules);
        }

        Map<String, Object> clashApi = new LinkedHashMap<>();
        clashApi.put("external_controller", "127.0.0.1:" + apiPort);
        clashApi.put("secret", secret == null ? "" : secret);
        clashApi.put("default_mode", canonicalMode);

        Map<String, Object> cacheFile = new LinkedHashMap<>();
        cacheFile.put("enabled", true);
        cacheFile.put("path", "cache.db");
        cacheFile.put("store_dns", true);
        if (!directOnly) {
            cacheFile.put("store_fakeip", true);
        }

        Map<String, Object> experimental = new LinkedHashMap<>();
        experimental.put("cache_file", cacheFile);
        experimental.put("clash_api", clashApi);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("log", map("level", "warn", "timestamp", true));
        root.put("dns", dns);
        root.put("inbounds", list(tun, mixed));
        root.put("outbounds", outbounds);
        root.put("route", route);
        root.put("experimental", experimental);
        return json(root);
    }

    /**
     * 构建无 TUN、无代理入站的纯本机环回 URL-Test 测速配置（供 VPN 未连接时按需并发测各节点真实 HTTP 204 握手，测完即关）。
     */
    public static String buildUrlTestConfig(Map<String, String> nodeOutbounds, int controllerPort, String secret) {
        if (controllerPort <= 0 || controllerPort > 65535) {
            throw new IllegalArgumentException("无效的本地控制端口");
        }
        List<Object> outbounds = new ArrayList<>();
        outbounds.add(map("type", "direct", "tag", "direct"));
        if (nodeOutbounds != null) {
            for (Map.Entry<String, String> item : nodeOutbounds.entrySet()) {
                String tag = item.getKey();
                String raw = item.getValue();
                if (tag == null || tag.isEmpty() || "direct".equals(tag) || raw == null || raw.trim().isEmpty()) continue;
                Map<String, Object> candidate = new LinkedHashMap<>(readFlatJson(raw));
                candidate.put("tag", tag);
                outbounds.add(candidate);
            }
        }
        Map<String, Object> dns = new LinkedHashMap<>();
        dns.put("servers", list(map("type", "udp", "tag", "direct-dns", "server", "223.5.5.5")));
        dns.put("final", "direct-dns");
        dns.put("strategy", "prefer_ipv4");

        Map<String, Object> route = new LinkedHashMap<>();
        route.put("final", "direct");
        route.put("auto_detect_interface", true);
        route.put("default_domain_resolver", "direct-dns");

        Map<String, Object> clashApi = new LinkedHashMap<>();
        clashApi.put("external_controller", "127.0.0.1:" + controllerPort);
        clashApi.put("secret", secret == null ? "" : secret);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("log", map("level", "error", "timestamp", false));
        root.put("dns", dns);
        root.put("inbounds", Collections.emptyList());
        root.put("outbounds", outbounds);
        root.put("route", route);
        root.put("experimental", map("clash_api", clashApi));
        return json(root);
    }

    /**
     * 提取节点的脱敏传输层特征摘要（严格剔除密码、UUID、私钥等敏感凭据）。
     */
    public static String describeOutbound(String outboundJson) {
        if (outboundJson == null || outboundJson.trim().isEmpty()) return "未知协议";
        try {
            Map<String, Object> out = readFlatJson(outboundJson);
            String type = str(out.get("type")).toUpperCase(Locale.ROOT);
            if ("HYSTERIA2".equals(type)) type = "HY2";
            else if ("SHADOWSOCKS".equals(type)) type = "SS";
            List<String> tags = new ArrayList<>();
            if (!type.isEmpty()) tags.add(type);

            Map<?, ?> transport = mapOf(out.get("transport"));
            String net = transport != null ? str(transport.get("type")).toUpperCase(Locale.ROOT)
                    : ("HY2".equals(type) ? "QUIC" : "TCP");
            if (!net.isEmpty()) tags.add(net);

            Map<?, ?> tls = mapOf(out.get("tls"));
            if (tls != null && bool(tls.get("enabled"))) {
                Map<?, ?> reality = mapOf(tls.get("reality"));
                if (reality != null && bool(reality.get("enabled"))) tags.add("Reality");
                else tags.add("TLS");
                String sni = str(tls.get("server_name"));
                if (!sni.isEmpty()) tags.add("SNI:" + sni);
            }
            String flow = str(out.get("flow"));
            if (!flow.isEmpty()) tags.add(flow);
            String method = str(out.get("method"));
            if (!method.isEmpty() && "SS".equals(type)) tags.add(method);
            Map<?, ?> obfs = mapOf(out.get("obfs"));
            if (obfs != null && !str(obfs.get("type")).isEmpty()) tags.add("obfs:" + str(obfs.get("type")));
            return String.join(" · ", tags);
        } catch (RuntimeException ignored) {
            return "未知协议";
        }
    }

    private static Map<String, Object> buildFilterRejectRule(ProxyRules.DnsFilterOptions filter,
                                                             boolean exemptBypassSuffixes) {
        Map<String, Object> match;
        List<Object> suffixes = new ArrayList<>(ProxyRules.DEFAULT_TRACKER_SUFFIXES);
        if (filter.hasRuleSet()) {
            match = new LinkedHashMap<>();
            match.put("type", "logical");
            match.put("mode", "or");
            match.put("rules", list(
                    map("domain_suffix", suffixes),
                    map("rule_set", list(ProxyRules.TAG_GEOSITE_ADS))));
        } else {
            match = map("domain_suffix", suffixes);
        }
        Set<Object> excluded = new LinkedHashSet<>();
        if (exemptBypassSuffixes) {
            excluded.addAll(DIRECT_DNS_BYPASS_SUFFIXES);
        }
        excluded.addAll(filter.whitelist);
        Map<String, Object> rule;
        if (!excluded.isEmpty()) {
            // 豁免后缀与白名单用 logical AND + invert 跳过拦截，让放行域名无缝继续走原有规则/全局/直连分流
            rule = new LinkedHashMap<>();
            rule.put("type", "logical");
            rule.put("mode", "and");
            rule.put("rules", list(
                    match,
                    map("domain_suffix", new ArrayList<>(excluded), "invert", true)));
        } else {
            rule = match;
        }
        // no_drop: 立即返回 REFUSED/RST，防止部分 App 等待 DNS 超时卡死并反复重试耗电
        rule.put("action", "reject");
        rule.put("no_drop", true);
        return rule;
    }

    /**
     * 统一热切换模式下 Global 模式的完整 DNS 兜底链：
     * A/AAAA 走 Fake-IP，HTTPS/SVCB 直接返回空 NOERROR，其余记录类型（TXT/SRV/MX 等）在进入国内规则前全部收口到 proxy-dns。
     */
    private static void addUnifiedGlobalDnsRules(List<Object> dnsRules) {
        dnsRules.add(map("clash_mode", "Global", "query_type", list("A", "AAAA"),
                "action", "route", "server", "fakeip-dns"));
        dnsRules.add(map("clash_mode", "Global", "query_type", list("HTTPS", "SVCB"),
                "action", "predefined", "rcode", "NOERROR"));
        dnsRules.add(map("clash_mode", "Global", "action", "route", "server", "proxy-dns"));
    }

    private static Map<String, Object> dnsServer(String tag, String type, String address, String detour) {
        Map<String, Object> server = new LinkedHashMap<>();
        // proxy-dns 经代理走 DoH 加密查询；direct-dns 走直连 UDP，规避弱网下 HTTP/2 TLS 半死断流
        server.put("type", type);
        server.put("tag", tag);
        server.put("server", address);
        // A bare direct outbound cannot be used as a DNS detour in sing-box 1.14.
        if (!"direct".equals(detour)) server.put("detour", detour);
        return server;
    }

    /** More labels are more specific; equal-depth explicit proxy rules retain priority. */
    private static void addSuffixRules(List<Object> route, List<Object> dns, ProxyRules rules) {
        List<List<String>> proxy = suffixesByDepth(rules.proxySuffix);
        List<String> directSuffix = new ArrayList<>(rules.directSuffix);
        directSuffix.add(".cn");
        List<List<String>> direct = suffixesByDepth(directSuffix);
        for (int depth = Math.max(proxy.size(), direct.size()) - 1; depth >= 0; depth--) {
            for (int side = 0; side < 2; side++) {
                List<List<String>> groups = side == 0 ? proxy : direct;
                if (depth >= groups.size()) continue;
                List<String> suffixes = groups.get(depth);
                String target = side == 0 ? "proxy" : "direct";
                addDomainRule(route, Collections.emptyList(), suffixes, target);
                addDnsRule(dns, Collections.emptyList(), suffixes, target + "-dns");
            }
        }
    }

    private static List<List<String>> suffixesByDepth(List<String> suffixes) {
        List<List<String>> groups = new ArrayList<>();
        for (String suffix : suffixes) {
            int depth = 1;
            for (int i = 1; i < suffix.length(); i++) if (suffix.charAt(i) == '.') depth++;
            while (groups.size() <= depth) groups.add(new ArrayList<>());
            groups.get(depth).add(suffix);
        }
        return groups;
    }

    /** One route rule per destination; empty categories emit nothing at all. */
    private static void addDomainRule(List<Object> targets, List<String> domains, List<String> suffixes,
                                      String outbound) {
        Map<String, Object> rule = new LinkedHashMap<>();
        if (!domains.isEmpty()) rule.put("domain", new ArrayList<Object>(domains));
        if (!suffixes.isEmpty()) rule.put("domain_suffix", new ArrayList<Object>(suffixes));
        if (rule.isEmpty()) return;
        rule.put("action", "route");
        rule.put("outbound", outbound);
        targets.add(rule);
    }

    private static void addDnsRule(List<Object> targets, List<String> domains, List<String> suffixes,
                                   String server) {
        Map<String, Object> rule = new LinkedHashMap<>();
        if (!domains.isEmpty()) rule.put("domain", new ArrayList<Object>(domains));
        if (!suffixes.isEmpty()) rule.put("domain_suffix", new ArrayList<Object>(suffixes));
        if (rule.isEmpty()) return;
        rule.put("action", "route");
        rule.put("server", server);
        targets.add(rule);
    }

    // ---------------------------------------------------------------- clash → outbound

    private static Entry entryFromClash(Map<?, ?> proxy) {
        String type = normalizeType(str(proxy.get("type")));
        String server = str(proxy.get("server"));
        int port = parseInt(str(proxy.get("port")), 0);
        String name = str(proxy.get("name"));
        if (name.isEmpty()) name = server.isEmpty() ? "未命名节点" : server + ":" + port;
        try {
            if (server.isEmpty() || port <= 0) throw new Reject("缺少 server/port");
            Svc svc = svcFromClash(type, server, port, proxy);
            return new Entry(name, type, server, port, json(buildOutbound(svc)), null);
        } catch (Reject reject) {
            return new Entry(name, type, server, port, null, reject.getMessage());
        }
    }

    private static Svc svcFromClash(String type, String server, int port, Map<?, ?> p) throws Reject {
        Svc s = new Svc(type, server, port);
        s.tls = bool(p.get("tls")) || p.get("reality-opts") != null;
        s.sni = firstNonEmpty(str(p.get("servername")), str(p.get("sni")), str(p.get("peer")));
        s.insecure = bool(p.get("skip-cert-verify"));
        s.fingerprint = firstNonEmpty(str(p.get("client-fingerprint")), str(p.get("fingerprint")));
        s.alpn = listOf(p.get("alpn"));

        Map<?, ?> reality = mapOf(p.get("reality-opts"));
        if (reality != null) {
            s.reality = true;
            s.publicKey = str(reality.get("public-key"));
            s.shortId = str(reality.get("short-id"));
        }

        String network = lower(str(p.get("network")));
        s.net = network.isEmpty() ? "tcp" : network;
        Map<?, ?> ws = mapOf(p.get("ws-opts"));
        if (ws != null) {
            s.path = str(ws.get("path"));
            Map<?, ?> headers = mapOf(ws.get("headers"));
            if (headers != null) s.host = headerIgnoreCase(headers, "Host");
            s.maxEarlyData = parseInt(str(ws.get("max-early-data")), 0);
            s.earlyDataHeader = str(ws.get("early-data-header-name"));
        }
        if (s.path == null || s.path.isEmpty()) s.path = str(p.get("ws-path"));
        Map<?, ?> wsHeaders = mapOf(p.get("ws-headers"));
        if (wsHeaders != null && (s.host == null || s.host.isEmpty())) s.host = headerIgnoreCase(wsHeaders, "Host");

        Map<?, ?> grpc = mapOf(p.get("grpc-opts"));
        if (grpc != null) s.serviceName = str(grpc.get("grpc-service-name"));
        Map<?, ?> h2 = mapOf(p.get("h2-opts"));
        if (h2 != null) {
            s.path = firstNonEmpty(str(h2.get("path")), s.path);
            s.host = firstNonEmpty(listOf(h2.get("host")), s.host);
        }
        Map<?, ?> httpOpts = mapOf(p.get("http-opts"));
        if (httpOpts != null) {
            s.path = firstNonEmpty(firstValue(httpOpts.get("path")), s.path);
            Map<?, ?> httpHeaders = mapOf(httpOpts.get("headers"));
            if (httpHeaders != null && (s.host == null || s.host.isEmpty())) {
                s.host = headerIgnoreCase(httpHeaders, "Host");
            }
        }

        switch (type) {
            case "vless":
                s.uuid = str(p.get("uuid"));
                s.flow = str(p.get("flow"));
                break;
            case "vmess":
                s.uuid = str(p.get("uuid"));
                s.alterId = parseInt(firstNonEmpty(str(p.get("alterId")), str(p.get("aid"))), 0);
                s.method = firstNonEmpty(str(p.get("cipher")), str(p.get("security")));
                break;
            case "trojan":
                s.password = str(p.get("password"));
                s.tls = true;
                break;
            case "shadowsocks":
                s.method = firstNonEmpty(str(p.get("cipher")), str(p.get("method")));
                s.password = str(p.get("password"));
                if (!str(p.get("plugin")).isEmpty()) {
                    throw new Reject("ss 插件不受支持: " + str(p.get("plugin")));
                }
                break;
            case "hysteria2":
                s.password = firstNonEmpty(str(p.get("password")), str(p.get("auth")));
                s.obfs = str(p.get("obfs"));
                s.obfsPassword = str(p.get("obfs-password"));
                s.upMbps = parseBandwidthMbps(str(p.get("up")));
                s.downMbps = parseBandwidthMbps(str(p.get("down")));
                s.serverPorts = parseServerPorts(firstNonEmpty(listOf(p.get("ports")), listOf(p.get("mport"))));
                break;
            default:
                throw new Reject("不支持的协议: " + (type.isEmpty() ? "(缺少 type)" : type));
        }
        applyWsPathEd(s);
        return s;
    }

    // ---------------------------------------------------------------- uri → outbound

    private static Svc svcFromUri(String type, String server, int port, String user, Map<String, String> q)
            throws Reject {
        Svc s = new Svc(type, server, port);
        String security = lower(param(q, "security"));
        s.net = firstNonEmpty(lower(param(q, "type")), lower(param(q, "network")), "tcp");
        if ("none".equals(s.net)) s.net = "tcp";
        String sni = firstNonEmpty(param(q, "sni"), param(q, "peer"), param(q, "servername"));
        s.insecure = truthy(param(q, "allowinsecure")) || truthy(param(q, "insecure"))
                || truthy(param(q, "skip-cert-verify"));
        s.fingerprint = firstNonEmpty(param(q, "fp"), param(q, "fingerprint"));
        s.alpn = param(q, "alpn");
        s.path = param(q, "path");
        s.host = param(q, "host");
        s.serviceName = param(q, "servicename");

        switch (type) {
            case "vless":
                s.uuid = user;
                s.flow = param(q, "flow");
                s.publicKey = param(q, "pbk");
                s.shortId = param(q, "sid");
                s.reality = "reality".equals(security);
                s.tls = s.reality || "tls".equals(security);
                if ("xtls".equals(security)) throw new Reject("不支持的传输安全: xtls");
                String encryption = lower(param(q, "encryption"));
                if (!encryption.isEmpty() && !"none".equals(encryption)) {
                    throw new Reject("不支持的 VLESS encryption: " + encryption);
                }
                if (!param(q, "headertype").isEmpty() && !"none".equals(lower(param(q, "headertype")))) {
                    throw new Reject("不支持的 VLESS headerType: " + param(q, "headertype"));
                }
                break;
            case "vmess":
                s.net = "tcp";  // vmess:// keeps transport inside the base64 JSON
                break;
            case "trojan":
                s.password = user;
                s.reality = "reality".equals(security);
                s.tls = s.reality || !"none".equals(security);
                s.publicKey = param(q, "pbk");
                s.shortId = param(q, "sid");
                break;
            case "shadowsocks": {
                String plugin = param(q, "plugin");
                if (!plugin.isEmpty()) throw new Reject("ss 插件不受支持: " + plugin);
                int split = user.indexOf(':');
                if (split > 0) {
                    s.method = user.substring(0, split);
                    s.password = user.substring(split + 1);
                } else {
                    throw new Reject("ss 链接缺少 method:password");
                }
                break;
            }
            case "hysteria2": {
                String auth = user.isEmpty() ? param(q, "auth") : user;
                s.password = auth;
                s.obfs = param(q, "obfs");
                s.obfsPassword = firstNonEmpty(param(q, "obfs-password"), param(q, "obfs_password"));
                s.upMbps = parseBandwidthMbps(firstNonEmpty(param(q, "upmbps"), param(q, "up")));
                s.downMbps = parseBandwidthMbps(firstNonEmpty(param(q, "downmbps"), param(q, "down")));
                s.serverPorts = parseServerPorts(firstNonEmpty(param(q, "mport"), param(q, "ports")));
                if (!param(q, "pinsha256").isEmpty() || !param(q, "pin").isEmpty()) {
                    throw new Reject("不支持证书固定 (pinSHA256)");
                }
                break;
            }
            default:
                throw new Reject("不支持的协议: " + type);
        }
        if (s.sni == null || s.sni.isEmpty()) s.sni = sni;
        return s;
    }

    private static Entry entryFromVmess(String body, String name, Map<String, String> params) throws Reject {
        String json = decodeText(b64(body));
        if (json == null) {
            return rejected(name.isEmpty() ? "VMess 节点" : name, "vmess", "", 0, "vmess 链接不是有效的 base64");
        }
        Map<?, ?> v;
        try {
            Object parsed = readJson(json);
            if (!(parsed instanceof Map)) throw new IllegalArgumentException("not an object");
            v = (Map<?, ?>) parsed;
        } catch (Exception e) {
            return rejected(name.isEmpty() ? "VMess 节点" : name, "vmess", "", 0, "vmess 链接内容不是 JSON");
        }
        String server = str(v.get("add"));
        int port = parseInt(str(v.get("port")), 0);
        String nodeName = name.isEmpty() ? str(v.get("ps")) : name;
        if (nodeName.isEmpty()) nodeName = server.isEmpty() ? "VMess 节点" : server + ":" + port;
        try {
            if (server.isEmpty() || port <= 0) throw new Reject("缺少 server/port");
            Svc s = new Svc("vmess", server, port);
            s.uuid = str(v.get("id"));
            s.alterId = parseInt(str(v.get("aid")), 0);
            s.method = str(v.get("scy"));
            String net = lower(str(v.get("net")));
            s.net = net.isEmpty() ? "tcp" : net;
            s.path = str(v.get("path"));
            s.host = str(v.get("host"));
            s.serviceName = firstNonEmpty(str(v.get("path")), s.host);
            s.tls = "tls".equals(lower(str(v.get("tls"))));
            s.insecure = bool(v.get("allowInsecure")) || bool(v.get("insecure"))
                    || bool(v.get("skip-cert-verify")) || bool(v.get("allow_insecure"));
            s.sni = str(v.get("sni"));
            // 部分 VMess 分享链接省略 sni 仅填写伪装 host，未显式提供 sni 时从 host 回退
            if (s.sni.isEmpty() && !s.host.isEmpty()) {
                s.sni = firstCsvItem(s.host);
            }
            s.alpn = str(v.get("alpn"));
            s.fingerprint = str(v.get("fp"));
            applyWsPathEd(s);
            return new Entry(nodeName, "vmess", server, port, json(buildOutbound(s)), null);
        } catch (Reject reject) {
            return new Entry(nodeName, "vmess", server, port, null, reject.getMessage());
        }
    }


    // ---------------------------------------------------------------- outbound assembly

    private static Map<String, Object> buildOutbound(Svc s) throws Reject {
        if (!TYPES.contains(s.type)) throw new Reject("不支持的协议: " + s.type);
        if (s.server == null || s.server.isEmpty() || s.port <= 0) throw new Reject("缺少 server/port");

        boolean useServerPorts = "hysteria2".equals(s.type) && s.serverPorts != null && !s.serverPorts.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", s.type);
        out.put("server", s.server);
        if (useServerPorts) {
            out.put("server_ports", new ArrayList<>(s.serverPorts));
        } else {
            out.put("server_port", s.port);
        }

        switch (s.type) {
            case "vless":
                require(s.uuid, "缺少 uuid");
                out.put("uuid", s.uuid);
                out.put("packet_encoding", "xudp");
                if (s.flow != null && !s.flow.isEmpty()) {
                    if (!"xtls-rprx-vision".equals(s.flow)) throw new Reject("不支持的 VLESS flow: " + s.flow);
                    out.put("flow", s.flow);
                }
                break;
            case "vmess": {
                require(s.uuid, "缺少 uuid");
                String security = (s.method == null || s.method.isEmpty()) ? "auto" : s.method.toLowerCase(Locale.ROOT);
                if (!Arrays.asList("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305").contains(security)) {
                    throw new Reject("不支持的 VMess 加密: " + s.method);
                }
                out.put("uuid", s.uuid);
                out.put("security", security);
                if (s.alterId > 0) out.put("alter_id", s.alterId);
                break;
            }
            case "trojan":
                require(s.password, "缺少 password");
                out.put("password", s.password);
                break;
            case "shadowsocks":
                require(s.method, "缺少加密方式");
                require(s.password, "缺少 password");
                out.put("method", s.method);
                out.put("password", s.password);
                break;
            case "hysteria2":
                require(s.password, "缺少 password");
                out.put("password", s.password);
                if (s.obfs != null && !s.obfs.isEmpty()) {
                    if (!"salamander".equals(lower(s.obfs))) throw new Reject("不支持的 hysteria2 obfs: " + s.obfs);
                    if (s.obfsPassword == null || s.obfsPassword.isEmpty()) throw new Reject("hysteria2 obfs 缺少密码");
                    out.put("obfs", map("type", "salamander", "password", s.obfsPassword));
                }
                if (s.upMbps > 0) out.put("up_mbps", s.upMbps);
                if (s.downMbps > 0) out.put("down_mbps", s.downMbps);
                break;
            default:
                throw new Reject("不支持的协议: " + s.type);
        }

        if ("hysteria2".equals(s.type) || s.tls || s.reality) out.put("tls", buildTls(s));
        if (s.net != null && !s.net.isEmpty() && !"tcp".equals(s.net)) out.put("transport", buildTransport(s));
        return out;
    }

    private static Map<String, Object> buildTls(Svc s) throws Reject {
        Map<String, Object> tls = new LinkedHashMap<>();
        tls.put("enabled", true);
        if (s.sni != null && !s.sni.isEmpty()) tls.put("server_name", s.sni);
        if (s.insecure) tls.put("insecure", true);
        List<Object> alpn = csvList(s.alpn);
        if (!alpn.isEmpty()) tls.put("alpn", alpn);
        if (s.reality) {
            if (s.publicKey == null || s.publicKey.isEmpty()) throw new Reject("Reality 缺少 public-key");
            tls.put("reality", map("enabled", true, "public_key", s.publicKey,
                    "short_id", s.shortId == null ? "" : s.shortId));
            tls.put("utls", utls(firstNonEmpty(s.fingerprint, "chrome")));
        } else if (s.fingerprint != null && !s.fingerprint.isEmpty()) {
            tls.put("utls", utls(s.fingerprint));
        }
        return tls;
    }

    private static Map<String, Object> utls(String fingerprint) {
        String fp = lower(fingerprint);
        // 遇到非标准 uTLS 指纹时安全回退为 chrome，避免整条可用节点被误拒
        if (!FINGERPRINTS.contains(fp)) fp = "chrome";
        return map("enabled", true, "fingerprint", fp);
    }

    private static Map<String, Object> buildTransport(Svc s) throws Reject {
        String net = lower(s.net);
        Map<String, Object> transport = new LinkedHashMap<>();
        switch (net) {
            case "ws":
                transport.put("type", "ws");
                transport.put("path", nonEmpty(s.path, "/"));
                if (s.host != null && !s.host.isEmpty()) transport.put("headers", map("Host", s.host));
                if (s.maxEarlyData > 0) {
                    transport.put("max_early_data", s.maxEarlyData);
                    transport.put("early_data_header_name",
                            nonEmpty(s.earlyDataHeader, "Sec-WebSocket-Protocol"));
                }
                return transport;
            case "grpc":
                transport.put("type", "grpc");
                if (s.serviceName != null && !s.serviceName.isEmpty()) {
                    transport.put("service_name", s.serviceName);
                }
                return transport;
            case "h2":
            case "http":
                transport.put("type", "http");
                transport.put("path", nonEmpty(s.path, "/"));
                List<Object> hosts = csvList(s.host);
                if (!hosts.isEmpty()) transport.put("host", hosts);
                return transport;
            case "httpupgrade":
                transport.put("type", "httpupgrade");
                transport.put("path", nonEmpty(s.path, "/"));
                if (s.host != null && !s.host.isEmpty()) transport.put("host", s.host);
                return transport;
            default:
                throw new Reject("不支持的传输网络: " + net);
        }
    }

    /** ws paths often carry "?ed=2048" early-data hints; sing-box takes them as separate fields. */
    private static void applyWsPathEd(Svc s) {
        if (s.path == null) return;
        int idx = s.path.indexOf("?ed=");
        if (idx <= 0) return;
        String rest = s.path.substring(idx + 4);
        int amp = rest.indexOf('&');
        if (amp >= 0) rest = rest.substring(0, amp);
        int ed = parseInt(rest, 0);
        if (ed > 0) s.maxEarlyData = ed;
        s.path = s.path.substring(0, idx);
    }

    // ---------------------------------------------------------------- JSON conversion

    static String json(Object value) {
        if (value instanceof Map) return new JSONObject((Map<?, ?>) value).toString();
        if (value instanceof List) return new JSONArray((List<?>) value).toString();
        throw new IllegalArgumentException("JSON root must be an object or array");
    }

    private static Object readJson(String text) {
        try {
            JSONTokener tokener = new JSONTokener(text);
            Object value = tokener.nextValue();
            if (tokener.nextClean() != 0) throw new JSONException("Trailing JSON data");
            return unwrapJson(value);
        } catch (JSONException error) {
            throw new IllegalArgumentException("Invalid node JSON", error);
        }
    }

    private static Object unwrapJson(Object value) throws JSONException {
        if (value == JSONObject.NULL) return null;
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            Map<String, Object> result = new LinkedHashMap<>();
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                result.put(key, unwrapJson(object.get(key)));
            }
            return result;
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            List<Object> result = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) result.add(unwrapJson(array.get(i)));
            return result;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readFlatJson(String text) {
        Object parsed = readJson(text);
        if (!(parsed instanceof Map)) throw new IllegalArgumentException("Node JSON must be an object");
        return (Map<String, Object>) parsed;
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return map;
    }

    private static List<Object> list(Object... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    // ---------------------------------------------------------------- helpers

    private static final class Svc {
        final String type;
        final String server;
        final int port;
        String uuid;
        String password;
        String method;
        String flow;
        String sni;
        String fingerprint;
        String alpn;
        String publicKey;
        String shortId;
        String net = "tcp";
        String path;
        String host;
        String serviceName;
        String obfs;
        String obfsPassword;
        String earlyDataHeader;
        int alterId;
        int maxEarlyData;
        int upMbps;
        int downMbps;
        List<String> serverPorts;
        boolean tls;
        boolean insecure;
        boolean reality;

        Svc(String type, String server, int port) {
            this.type = type;
            this.server = server;
            this.port = port;
        }
    }

    private static final class Reject extends Exception {
        Reject(String message) {
            super(message);
        }
    }

    private static Entry rejected(String name, String type, String server, int port, String reason) {
        return new Entry(name.isEmpty() ? "未命名节点" : name, type, server, port, null, reason);
    }

    private static void require(String value, String reason) throws Reject {
        if (value == null || value.isEmpty()) throw new Reject(reason);
    }

    static String[] splitHostPort(String authority) {
        String host = authority;
        String port = "";
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            if (close > 0) {
                port = close + 1 < host.length() && host.charAt(close + 1) == ':'
                        ? host.substring(close + 2) : "";
                host = host.substring(1, close);
            }
        } else {
            int colon = host.lastIndexOf(':');
            if (colon > 0) {
                port = host.substring(colon + 1);
                host = host.substring(0, colon);
            }
        }
        if (port.indexOf('/') >= 0) port = port.substring(0, port.indexOf('/'));
        return new String[]{host.trim(), port.trim()};
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            String k = urlDecode(key).trim().toLowerCase(Locale.ROOT);
            if (!k.isEmpty() && !map.containsKey(k)) map.put(k, urlDecode(value).trim());
        }
        return map;
    }

    private static String param(Map<String, String> query, String key) {
        String v = query.get(key);
        return v == null ? "" : v;
    }

    /** Percent-decoding that leaves '+' alone (base64 in userinfo would otherwise be mangled). */
    static String urlDecode(String value) {
        if (value == null || value.indexOf('%') < 0) return value == null ? "" : value;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(bytes, 0, bytes.length);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static byte[] b64(String value) {
        if (value == null) return null;
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '-') sb.append('+');
            else if (c == '_') sb.append('/');
            else if (!Character.isWhitespace(c)) sb.append(c);
        }
        int mod = sb.length() % 4;
        for (int i = 0; i < (4 - mod) % 4; i++) sb.append('=');
        try {
            return Base64.getDecoder().decode(sb.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private static String decodeText(byte[] data) {
        if (data == null || data.length == 0) return null;
        String text = new String(data, StandardCharsets.UTF_8).trim();
        if (text.startsWith("\uFEFF")) text = text.substring(1).trim();
        return text.isEmpty() ? null : text;
    }

    /** Only decode when the payload really wraps a proxy list or a supported configuration. */
    static String decodeBase64Text(String text) {
        String compact = text.replaceAll("\\s+", "");
        if (compact.length() < 16 || compact.indexOf(':') >= 0) return null;
        String decoded = decodeText(b64(compact));
        if (decoded == null) return null;
        return decoded.indexOf("://") >= 0 || CONFIG_MARKER.matcher(decoded).find()
                || decoded.startsWith("{") ? decoded : null;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean bool(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        String text = lower(str(value));
        return "true".equals(text) || "1".equals(text) || "yes".equals(text);
    }

    private static boolean truthy(String value) {
        String text = lower(value);
        return "1".equals(text) || "true".equals(text) || "yes".equals(text);
    }

    private static int parseInt(String value, int fallback) {
        if (value == null) return fallback;
        String digits = value.trim();
        int end = 0;
        while (end < digits.length() && Character.isDigit(digits.charAt(end))) end++;
        if (end == 0) return fallback;
        try {
            return Integer.parseInt(digits.substring(0, end));
        } catch (Exception e) {
            return fallback;
        }
    }

    /**
     * 解析带宽字符串为整数 Mbps（支持 Gbps / Mbps / Kbps / bps 与纯数字，正值不足 1 Mbps 时钳位到 1）。
     */
    private static int parseBandwidthMbps(String value) {
        if (value == null) return 0;
        String text = value.trim();
        if (text.isEmpty()) return 0;
        Matcher matcher = BANDWIDTH_PATTERN.matcher(text);
        if (!matcher.matches()) return 0;
        double amount;
        try {
            amount = Double.parseDouble(matcher.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
        if (!Double.isFinite(amount) || amount <= 0.0) return 0;
        String unit = matcher.group(2).toLowerCase(Locale.ROOT);
        double factor;
        switch (unit) {
            case "":
            case "mbps":
            case "m":
            case "mb/s":
            case "mbit":
            case "mbits":
                factor = 1.0;
                break;
            case "gbps":
            case "g":
            case "gb/s":
            case "gbit":
            case "gbits":
                factor = 1000.0;
                break;
            case "kbps":
            case "k":
            case "kb/s":
            case "kbit":
            case "kbits":
                factor = 0.001;
                break;
            case "bps":
            case "b":
            case "b/s":
            case "bit":
            case "bits":
                factor = 0.000001;
                break;
            default:
                return 0;
        }
        double mbps = amount * factor;
        if (!Double.isFinite(mbps) || mbps <= 0.0) return 0;
        if (mbps < 1.0) return 1;
        if (mbps >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) Math.round(mbps);
    }

    /**
     * 解析 Hysteria2 端口跳跃规格（逗号或斜杠分隔的单端口或范围），输出 sing-box {@code start:end} 列表。
     */
    private static List<String> parseServerPorts(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        Set<String> seen = new LinkedHashSet<>();
        for (String token : raw.split("[,/]")) {
            String item = token.trim();
            if (item.isEmpty()) continue;
            int dash = item.indexOf('-');
            int colon = item.indexOf(':');
            if (dash >= 0 && colon >= 0) continue;
            int sep = dash >= 0 ? dash : colon;
            if (sep < 0) {
                int port = parsePortStrict(item);
                if (port > 0) seen.add(port + ":" + port);
            } else {
                String left = item.substring(0, sep).trim();
                String right = item.substring(sep + 1).trim();
                int start = parsePortStrict(left);
                int end = parsePortStrict(right);
                if (start > 0 && end > 0 && start <= end) {
                    seen.add(start + ":" + end);
                }
            }
        }
        out.addAll(seen);
        return out;
    }

    private static int parsePortStrict(String text) {
        if (text == null || text.isEmpty() || text.length() > 5) return 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') return 0;
        }
        int port = Integer.parseInt(text);
        return (port >= 1 && port <= 65535) ? port : 0;
    }

    private static Map<?, ?> mapOf(Object value) {
        return value instanceof Map ? (Map<?, ?>) value : null;
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return "";
    }

    private static String nonEmpty(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    /** Clash values may be a string, a list, or null. */
    private static String listOf(Object value) {
        if (value instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object item : (List<?>) value) {
                if (sb.length() > 0) sb.append(',');
                sb.append(str(item));
            }
            return sb.toString();
        }
        return str(value);
    }

    private static List<Object> csvList(String csv) {
        List<Object> items = new ArrayList<>();
        if (csv == null) return items;
        for (String item : csv.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) items.add(trimmed);
        }
        return items;
    }

    /** 大小写无关读取 HTTP Header 值（兼容 Host / host）。 */
    private static String headerIgnoreCase(Map<?, ?> headers, String key) {
        if (headers == null || key == null) return "";
        Object exact = headers.get(key);
        if (exact != null) {
            String value = listOf(exact);
            if (!value.isEmpty()) return value;
        }
        for (Map.Entry<?, ?> entry : headers.entrySet()) {
            if (entry.getKey() instanceof String
                    && key.equalsIgnoreCase(((String) entry.getKey()).trim())) {
                String value = listOf(entry.getValue());
                if (!value.isEmpty()) return value;
            }
        }
        return "";
    }

    /** 读取单值或列表首元素（兼容 Clash http-opts.path 为数组或字符串）。 */
    private static String firstValue(Object value) {
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            return list.isEmpty() ? "" : str(list.get(0));
        }
        return str(value);
    }

    private static String firstCsvItem(String csv) {
        if (csv == null) return "";
        int comma = csv.indexOf(',');
        return (comma >= 0 ? csv.substring(0, comma) : csv).trim();
    }

}
