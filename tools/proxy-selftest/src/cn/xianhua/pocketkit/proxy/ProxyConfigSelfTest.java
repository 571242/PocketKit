package cn.xianhua.pocketkit.proxy;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * ProxyConfig 离线自测（纯 Java：仅依赖 org.json 与 SnakeYAML）。
 * 涵盖订阅协议解析、订阅兼容兜底、DoH 与 .srs 二进制 rule_set 运行时配置生成、以及动态端口测速池。
 */
public final class ProxyConfigSelfTest {
    private static int checks = 0;
    private static String root = ".";

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0] != null && !args[0].isEmpty()) {
            root = args[0];
        }
        clashYamlVlessWsTls();
        clashJsonProxies();
        rejectsUnsupportedOptions();
        uriVlessReality();
        uriTrojanSsVmess();
        uriHysteria2();
        hysteria2AuthBandwidthAndPortHopping();
        nativeOutboundSanitization();
        base64UriList();
        subscriptionCompatibilityEnhancements();
        runtimeConfigModes();
        runtimeConfigBinarySrs();
        runtimeConfigUnifiedHotSwitch();
        runtimeConfigPoolAndCustomPort();
        runtimeConfigDirect();
        runtimeConfigReverseMapping();
        System.out.println("ProxyConfig self-test passed (" + checks + " checks)");
    }

    /** 典型载荷形态：带 VLESS + WS + TLS 的 Clash YAML。 */
    private static void clashYamlVlessWsTls() throws Exception {
        String yaml = String.join("\n",
                "mixed-port: 7890",
                "allow-lan: false",
                "proxies:",
                "  - name: \"东京 01\"",
                "    type: vless",
                "    server: a.example.com",
                "    port: 443",
                "    uuid: 11111111-2222-3333-4444-555555555555",
                "    tls: true",
                "    servername: cdn.example.com",
                "    client-fingerprint: chrome",
                "    network: ws",
                "    ws-opts:",
                "      path: /ray?ed=2048",
                "      headers:",
                "        Host: cdn.example.com",
                "    udp: true",
                "proxy-groups:",
                "  - name: PROXY",
                "    type: select",
                "rules:",
                "  - DOMAIN-SUFFIX,cn,DIRECT",
                "");
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(yaml);
        check(entries.size() == 1, "yaml: one proxy, got " + entries.size());
        ProxyConfig.Entry e = entries.get(0);
        check("东京 01".equals(e.name), "yaml: name kept, got " + e.name);
        check(e.usable(), "yaml: usable, reason=" + e.rejectReason);
        check("a.example.com".equals(e.server) && e.port == 443, "yaml: server/port");

        JSONObject out = new JSONObject(e.outboundJson);
        check("vless".equals(out.getString("type")), "outbound type");
        check("a.example.com".equals(out.getString("server")), "outbound server");
        check(443 == out.getInt("server_port"), "outbound port");
        check("11111111-2222-3333-4444-555555555555".equals(out.getString("uuid")), "uuid persisted");

        JSONObject tls = out.getJSONObject("tls");
        check(tls.getBoolean("enabled"), "tls enabled");
        check("cdn.example.com".equals(tls.getString("server_name")), "sni");
        check("chrome".equals(tls.getJSONObject("utls").getString("fingerprint")), "utls fingerprint");

        JSONObject transport = out.getJSONObject("transport");
        check("ws".equals(transport.getString("type")), "ws transport");
        check("/ray".equals(transport.getString("path")), "ws path stripped of ?ed=");
        check("cdn.example.com".equals(transport.getJSONObject("headers").getString("Host")), "ws Host header");
        check(2048 == transport.getInt("max_early_data"), "ws early data");
    }

    private static void clashJsonProxies() throws Exception {
        String json = "{\"proxies\":[{\"name\":\"ss-1\",\"type\":\"shadowsocks\",\"server\":\"1.2.3.4\","
                + "\"port\":8388,\"cipher\":\"aes-128-gcm\",\"password\":\"p@ss:word\"},"
                + "{\"name\":\"hy2-1\",\"type\":\"hysteria2\",\"server\":\"h.example.com\",\"port\":8443,"
                + "\"password\":\"secret\",\"sni\":\"h.example.com\",\"skip-cert-verify\":true,"
                + "\"obfs\":\"salamander\",\"obfs-password\":\"ob\"}]}";
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(json);
        check(entries.size() == 2, "json clash: two entries, got " + entries.size());

        JSONObject ss = new JSONObject(entries.get(0).outboundJson);
        check("shadowsocks".equals(ss.getString("type")), "ss type");
        check("aes-128-gcm".equals(ss.getString("method")), "ss method");
        check("p@ss:word".equals(ss.getString("password")), "ss password with colon kept");

        JSONObject hy = new JSONObject(entries.get(1).outboundJson);
        check("hysteria2".equals(hy.getString("type")), "hy2 type");
        check(hy.getJSONObject("tls").getBoolean("insecure"), "hy2 skip-cert-verify");
        check("salamander".equals(hy.getJSONObject("obfs").getString("type")), "hy2 obfs");
    }

    private static void rejectsUnsupportedOptions() throws Exception {
        String yaml = String.join("\n",
                "proxies:",
                "  - {name: plug, type: ss, server: 1.1.1.1, port: 443, cipher: aes-128-gcm, password: x, plugin: obfs}",
                "  - {name: kcp, type: vless, server: 1.1.1.1, port: 443, uuid: u, network: kcp}",
                "  - {name: nope, type: socks5, server: 1.1.1.1, port: 1080}",
                "  - {name: ok, type: trojan, server: 1.1.1.1, port: 443, password: pw}",
                "");
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(yaml);
        check(entries.size() == 4, "reject: four entries, got " + entries.size());
        check(!entries.get(0).usable() && entries.get(0).rejectReason.contains("插件"),
                "ss plugin rejected: " + entries.get(0).rejectReason);
        check(!entries.get(1).usable() && entries.get(1).rejectReason.contains("传输"),
                "kcp rejected: " + entries.get(1).rejectReason);
        check(!entries.get(2).usable() && entries.get(2).rejectReason.contains("协议"),
                "socks5 rejected: " + entries.get(2).rejectReason);
        check(entries.get(3).usable(), "valid trojan still usable");
        check(new JSONObject(entries.get(3).outboundJson).getJSONObject("tls").getBoolean("enabled"),
                "trojan implies tls");
    }

    private static void uriVlessReality() throws Exception {
        String uri = "vless://11111111-2222-3333-4444-555555555555@r.example.com:443"
                + "?encryption=none&security=reality&sni=www.example.com&fp=chrome"
                + "&pbk=abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJ&sid=abcd&type=tcp&flow=xtls-rprx-vision"
                + "#%E9%A6%99%E6%B8%AF%2001";
        List<ProxyConfig.Entry> entries = ProxyConfig.parseUris(uri);
        check(entries.size() == 1, "vless uri: one entry");
        ProxyConfig.Entry e = entries.get(0);
        check("香港 01".equals(e.name), "vless uri: decoded name, got " + e.name);
        JSONObject out = new JSONObject(e.outboundJson);
        check("xtls-rprx-vision".equals(out.getString("flow")), "reality flow");
        check("xudp".equals(out.getString("packet_encoding")), "vless default xudp packet_encoding");
        JSONObject reality = out.getJSONObject("tls").getJSONObject("reality");
        check(reality.getBoolean("enabled"), "reality enabled");
        check("abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJ".equals(reality.getString("public_key")), "pbk");
        check("abcd".equals(reality.getString("short_id")), "sid");
        check("www.example.com".equals(out.getJSONObject("tls").getString("server_name")), "reality sni");
    }

    private static void uriTrojanSsVmess() throws Exception {
        String ss = "ss://YWVzLTEyOC1nY206cGFzcw==@1.2.3.4:8388#ss-node";
        List<ProxyConfig.Entry> ssEntries = ProxyConfig.parseUris(ss);
        check(ssEntries.size() == 1, "ss uri: one entry");
        JSONObject ssOut = new JSONObject(ssEntries.get(0).outboundJson);
        check("aes-128-gcm".equals(ssOut.getString("method")), "ss uri method, got " + ssOut.optString("method"));
        check("pass".equals(ssOut.getString("password")), "ss uri password");
        check("1.2.3.4".equals(ssOut.getString("server")) && 8388 == ssOut.getInt("server_port"), "ss uri host");

        String trojan = "trojan://my%40password@t.example.com:8443?sni=t.example.com&type=ws&path=%2Fws&host=t.example.com#tj";
        List<ProxyConfig.Entry> tjEntries = ProxyConfig.parseUris(trojan);
        ProxyConfig.Entry tj = tjEntries.get(0);
        check(tj.usable(), "trojan ws usable: " + tj.rejectReason);
        JSONObject tjOut = new JSONObject(tj.outboundJson);
        check("my@password".equals(tjOut.getString("password")), "trojan password decoded");
        check("/ws".equals(tjOut.getJSONObject("transport").getString("path")), "trojan ws path");
        check(tjOut.getJSONObject("tls").getBoolean("enabled"), "trojan tls");

        String vmessJson = "{\"v\":\"2\",\"ps\":\"vm-1\",\"add\":\"v.example.com\",\"port\":\"443\","
                + "\"id\":\"11111111-2222-3333-4444-555555555555\",\"aid\":\"0\",\"scy\":\"auto\","
                + "\"net\":\"ws\",\"host\":\"v.example.com\",\"path\":\"/vm\",\"tls\":\"tls\",\"sni\":\"v.example.com\"}";
        String vmess = "vmess://" + java.util.Base64.getEncoder().encodeToString(
                vmessJson.getBytes(StandardCharsets.UTF_8));
        List<ProxyConfig.Entry> vmEntries = ProxyConfig.parseUris(vmess);
        ProxyConfig.Entry vm = vmEntries.get(0);
        check(vm.usable(), "vmess usable: " + vm.rejectReason);
        JSONObject vmOut = new JSONObject(vm.outboundJson);
        check("vm-1".equals(vm.name), "vmess ps name, got " + vm.name);
        check("v.example.com".equals(vmOut.getString("server")), "vmess server");
        check("ws".equals(vmOut.getJSONObject("transport").getString("type")), "vmess ws transport");
        check(vmOut.getJSONObject("tls").getBoolean("enabled"), "vmess tls");
        check("auto".equals(vmOut.getString("security")), "vmess security");
    }

    private static void uriHysteria2() throws Exception {
        String uri = "hy2://password123@h.example.com:443?sni=h.example.com&obfs=salamander"
                + "&obfs-password=obfspw&insecure=1#hy2-node";
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(uri);
        check(entries.size() == 1, "hy2 uri: one entry");
        JSONObject out = new JSONObject(entries.get(0).outboundJson);
        check("hysteria2".equals(out.getString("type")), "hy2 type, got " + out.optString("type"));
        check("password123".equals(out.getString("password")), "hy2 password");
        check("salamander".equals(out.getJSONObject("obfs").getString("type")), "hy2 obfs type");
        check(out.getJSONObject("tls").getBoolean("insecure"), "hy2 insecure");
        check(out.getJSONObject("tls").getBoolean("enabled"), "hy2 always tls");
    }

    /** 验证 Hysteria2 完整 user:pass 凭据、Gbps/Mbps/Kbps 带宽换算与 mport/ports 端口跳跃。 */
    private static void hysteria2AuthBandwidthAndPortHopping() throws Exception {
        // 1. URI: user:pass 凭据与含多个冒号的密码不被截断；up/down 单位换算；mport 范围与单端口转换
        String uriUserPass = "hy2://alice:s3cr3t:extra@hy.example.com:443"
                + "?sni=hy.example.com&up=1%20Gbps&down=500%20Kbps&mport=20000-50000,443,60000:60010,50000-20000,0-10,70000#hy-hop";
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(uriUserPass);
        check(entries.size() == 1 && entries.get(0).usable(), "hy2 user:pass uri usable: " + entries.get(0).rejectReason);
        ProxyConfig.Entry entry = entries.get(0);
        check(entry.port == 443, "hy2 Entry.port kept for UI display when server_ports emitted");
        JSONObject out = new JSONObject(entry.outboundJson);
        check("alice:s3cr3t:extra".equals(out.getString("password")),
                "hy2 full user:pass with colons preserved, got " + out.optString("password"));
        check(1000 == out.getInt("up_mbps"), "hy2 1 Gbps -> 1000 Mbps, got " + out.optInt("up_mbps"));
        check(1 == out.getInt("down_mbps"), "hy2 500 Kbps clamped to 1 Mbps, got " + out.optInt("down_mbps"));
        check(!out.has("server_port"), "hy2 server_port omitted when server_ports emitted");
        JSONArray serverPorts = out.getJSONArray("server_ports");
        check(serverPorts.length() == 3, "hy2 server_ports filters invalid/inverted/out-of-range, got " + serverPorts);
        check("20000:50000".equals(serverPorts.getString(0)), "hy2 hyphen range converted to colon range");
        check("443:443".equals(serverPorts.getString(1)), "hy2 single port converted to start:end");
        check("60000:60010".equals(serverPorts.getString(2)), "hy2 colon range preserved");

        // 2. URI: ?auth=user:pass 兜底、ports 参数、decimal Gbps、2000 Kbps、0/非法带宽忽略、全非法 mport 回退 server_port
        String uriAuthFallback = "hysteria2://hy2.example.com:8443?auth=bob%3Apw123&upmbps=1.5%20Gbps&downmbps=2000%20Kbps&ports=30000-31000#hy-auth";
        List<ProxyConfig.Entry> authEntries = ProxyConfig.parse(uriAuthFallback);
        check(authEntries.size() == 1 && authEntries.get(0).usable(), "hy2 auth query usable");
        JSONObject authOut = new JSONObject(authEntries.get(0).outboundJson);
        check("bob:pw123".equals(authOut.getString("password")), "hy2 query auth preserved");
        check(1500 == authOut.getInt("up_mbps"), "hy2 1.5 Gbps -> 1500 Mbps");
        check(2 == authOut.getInt("down_mbps"), "hy2 2000 Kbps -> 2 Mbps");
        check(!authOut.has("server_port"), "hy2 ports query omits server_port");
        check("30000:31000".equals(authOut.getJSONArray("server_ports").getString(0)), "hy2 ports query mapped");

        String uriInvalidHop = "hy2://pw@hy3.example.com:443?up=0&down=invalid&mport=50000-20000,70000#hy-fallback";
        List<ProxyConfig.Entry> fallbackEntries = ProxyConfig.parse(uriInvalidHop);
        check(fallbackEntries.size() == 1 && fallbackEntries.get(0).usable(), "hy2 invalid mport falls back");
        JSONObject fallbackOut = new JSONObject(fallbackEntries.get(0).outboundJson);
        check(!fallbackOut.has("server_ports") && 443 == fallbackOut.getInt("server_port"),
                "hy2 falls back to server_port when all mport tokens invalid");
        check(!fallbackOut.has("up_mbps") && !fallbackOut.has("down_mbps"),
                "hy2 zero/non-numeric bandwidth omitted");

        // 3. Clash YAML: Gbps/Mbps/Kbps/plain 带宽单位与 ports 端口跳跃
        String clashYaml = String.join("\n",
                "proxies:",
                "  - name: hy2-clash-gbps",
                "    type: hysteria2",
                "    server: c.example.com",
                "    port: 443",
                "    password: \"user:clashpass\"",
                "    up: \"1 Gbps\"",
                "    down: \"250 Mbps\"",
                "    ports: \"20000-40000, 443\"",
                "  - name: hy2-clash-kbps",
                "    type: hy2",
                "    server: c2.example.com",
                "    port: 8443",
                "    auth: \"plainpw\"",
                "    up: \"500 Kbps\"",
                "    down: 100",
                "");
        List<ProxyConfig.Entry> clashEntries = ProxyConfig.parse(clashYaml);
        check(clashEntries.size() == 2 && clashEntries.get(0).usable() && clashEntries.get(1).usable(),
                "clash hy2 entries usable");
        ProxyConfig.Entry c0 = clashEntries.get(0);
        check(c0.port == 443, "clash hy2 Entry.port preserved");
        JSONObject c0Out = new JSONObject(c0.outboundJson);
        check("user:clashpass".equals(c0Out.getString("password")), "clash hy2 user:pass preserved");
        check(1000 == c0Out.getInt("up_mbps"), "clash hy2 1 Gbps -> 1000 Mbps");
        check(250 == c0Out.getInt("down_mbps"), "clash hy2 250 Mbps -> 250 Mbps");
        check(!c0Out.has("server_port"), "clash hy2 omits server_port when ports present");
        JSONArray c0Ports = c0Out.getJSONArray("server_ports");
        check(c0Ports.length() == 2 && "20000:40000".equals(c0Ports.getString(0))
                && "443:443".equals(c0Ports.getString(1)), "clash hy2 ports converted to server_ports");

        JSONObject c1Out = new JSONObject(clashEntries.get(1).outboundJson);
        check("hysteria2".equals(c1Out.getString("type")), "clash hy2 alias normalized");
        check(1 == c1Out.getInt("up_mbps"), "clash hy2 500 Kbps clamped to 1 Mbps");
        check(100 == c1Out.getInt("down_mbps"), "clash hy2 plain 100 -> 100 Mbps");
        check(8443 == c1Out.getInt("server_port") && !c1Out.has("server_ports"),
                "clash hy2 without ports keeps server_port");
    }

    /** 验证原生 sing-box 出站导入规范化 type/server_port 并剥离 domain_strategy / domain_resolver。 */
    private static void nativeOutboundSanitization() throws Exception {
        String nativeJson = "{\"outbounds\":["
                + "{\"tag\":\"hy2-native\",\"type\":\"hy2\",\"server\":\"h.example.com\",\"server_port\":\"8443\","
                + "\"password\":\"user:pass\",\"domain_strategy\":\"prefer_ipv4\",\"domain_resolver\":\"dns-remote\","
                + "\"tls\":{\"enabled\":true,\"server_name\":\"h.example.com\"}},"
                + "{\"tag\":\"vless-native\",\"type\":\"VLESS\",\"server\":\"v.example.com\",\"server_port\":\"443\","
                + "\"uuid\":\"11111111-2222-3333-4444-555555555555\",\"flow\":\"xtls-rprx-vision\","
                + "\"domain_strategy\":\"ipv4_only\",\"domain_resolver\":\"local\","
                + "\"multiplex\":{\"enabled\":true}},"
                + "{\"tag\":\"detour-node\",\"type\":\"trojan\",\"server\":\"d.example.com\",\"server_port\":443,"
                + "\"password\":\"pw\",\"detour\":\"relay\"}"
                + "]}";
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(nativeJson);
        check(entries.size() == 3, "native sanitize: three entries, got " + entries.size());

        check(entries.get(0).usable(), "native hy2 usable: " + entries.get(0).rejectReason);
        JSONObject hy = new JSONObject(entries.get(0).outboundJson);
        check("hysteria2".equals(hy.getString("type")), "native hy2 type normalized to hysteria2");
        check(hy.get("server_port") instanceof Integer && 8443 == hy.getInt("server_port"),
                "native string server_port normalized to integer");
        check(!hy.has("tag"), "native tag stripped");
        check(!hy.has("domain_strategy"), "native domain_strategy stripped");
        check(!hy.has("domain_resolver"), "native domain_resolver stripped");
        check("user:pass".equals(hy.getString("password")), "native password kept");

        check(entries.get(1).usable(), "native vless usable: " + entries.get(1).rejectReason);
        JSONObject vl = new JSONObject(entries.get(1).outboundJson);
        check("vless".equals(vl.getString("type")), "native VLESS type normalized to lowercase");
        check(vl.get("server_port") instanceof Integer && 443 == vl.getInt("server_port"),
                "native vless string server_port normalized to integer");
        check(!vl.has("domain_strategy") && !vl.has("domain_resolver"),
                "native vless strips domain_strategy and domain_resolver");
        check(!vl.has("multiplex"), "native vision vless still strips multiplex");
        check("xudp".equals(vl.getString("packet_encoding")), "native vless still defaults packet_encoding=xudp");

        check(!entries.get(2).usable() && entries.get(2).rejectReason.contains("detour"),
                "native detour still rejected: " + entries.get(2).rejectReason);
    }

    private static void base64UriList() throws Exception {
        String list = "vless://uuid-1@a.example.com:443?security=tls&sni=a.example.com#A\n"
                + "trojan://pw@b.example.com:443#B\n";
        String b64 = java.util.Base64.getEncoder().encodeToString(
                list.getBytes(StandardCharsets.UTF_8));
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(b64);
        check(entries.size() == 2, "base64 list: two entries, got " + entries.size());
        check(entries.get(0).usable() && "A".equals(entries.get(0).name), "base64 list: first node");
        check(entries.get(1).usable() && "B".equals(entries.get(1).name), "base64 list: second node");
    }

    /** 订阅兼容性强化验证：VMess allowInsecure/sni 回退、小写 host、未知 uTLS 回退、高 YAML 别名上限。 */
    private static void subscriptionCompatibilityEnhancements() throws Exception {
        // 1. VMess 省略 sni 时从 host 回退，且保留 allowInsecure
        String vmJson = "{\"v\":\"2\",\"ps\":\"vm-compat\",\"add\":\"vm.example.com\",\"port\":443,"
                + "\"id\":\"11111111-2222-3333-4444-555555555555\",\"net\":\"ws\","
                + "\"host\":\"cdn.vm.example,backup.vm.example\",\"path\":\"/ws\",\"tls\":\"tls\","
                + "\"allowInsecure\":true,\"fp\":\"chrome_120\"}";
        String vmUri = "vmess://" + java.util.Base64.getEncoder().encodeToString(vmJson.getBytes(StandardCharsets.UTF_8));
        List<ProxyConfig.Entry> vmEntries = ProxyConfig.parse(vmUri);
        check(vmEntries.size() == 1 && vmEntries.get(0).usable(), "vmess compat usable: " + vmEntries.get(0).rejectReason);
        JSONObject vmTls = new JSONObject(vmEntries.get(0).outboundJson).getJSONObject("tls");
        check(vmTls.getBoolean("insecure"), "vmess allowInsecure preserved");
        check("cdn.vm.example".equals(vmTls.getString("server_name")), "vmess sni falls back to first host");
        check("chrome".equals(vmTls.getJSONObject("utls").getString("fingerprint")), "unknown uTLS fp falls back to chrome");

        // 2. Clash YAML 小写 host 与未知指纹回退
        String clashYaml = String.join("\n",
                "proxies:",
                "  - name: ws-lower",
                "    type: vless",
                "    server: w.example.com",
                "    port: 443",
                "    uuid: 11111111-2222-3333-4444-555555555555",
                "    tls: true",
                "    client-fingerprint: custom_unknown_fp",
                "    network: ws",
                "    ws-opts:",
                "      path: /v2",
                "      headers:",
                "        host: edge.example.com",
                "  - name: reality-unknown-fp",
                "    type: vless",
                "    server: r.example.com",
                "    port: 443",
                "    uuid: 11111111-2222-3333-4444-555555555555",
                "    tls: true",
                "    client-fingerprint: not_in_list",
                "    reality-opts:",
                "      public-key: pk_12345",
                "      short-id: ab",
                "");
        List<ProxyConfig.Entry> clashEntries = ProxyConfig.parse(clashYaml);
        check(clashEntries.size() == 2 && clashEntries.get(0).usable() && clashEntries.get(1).usable(),
                "clash lower host and unknown fp accepted");
        JSONObject wsOut = new JSONObject(clashEntries.get(0).outboundJson);
        check("edge.example.com".equals(wsOut.getJSONObject("transport").getJSONObject("headers").getString("Host")),
                "lowercase host accepted in ws-opts.headers");
        check("chrome".equals(wsOut.getJSONObject("tls").getJSONObject("utls").getString("fingerprint")),
                "clash unknown fp falls back to chrome");
        JSONObject realityOut = new JSONObject(clashEntries.get(1).outboundJson);
        check("chrome".equals(realityOut.getJSONObject("tls").getJSONObject("utls").getString("fingerprint")),
                "reality unknown fp falls back to chrome");

        // 3. 超过 SnakeYAML 默认 50 上限的 YAML anchor/alias 订阅
        StringBuilder anchored = new StringBuilder();
        anchored.append("x-ws: &ws_tpl\n  path: /shared\n  headers:\n    host: shared.example.com\n");
        anchored.append("proxies:\n");
        for (int i = 0; i < 65; i++) {
            anchored.append("  - {name: \"anchor-").append(i)
                    .append("\", type: trojan, server: a").append(i)
                    .append(".example.com, port: 443, password: pw, network: ws, ws-opts: *ws_tpl}\n");
        }
        List<ProxyConfig.Entry> aliasEntries = ProxyConfig.parse(anchored.toString());
        check(aliasEntries.size() == 65 && aliasEntries.get(64).usable(),
                "yaml with >50 aliases parsed completely, got " + aliasEntries.size());

        // 4. 原生 sing-box VLESS+Vision 自动剥离冲突 multiplex 并补齐 xudp
        String nativeVisionMux = "{\"outbounds\":[{\"tag\":\"v-mux\",\"type\":\"vless\",\"server\":\"1.2.3.4\","
                + "\"server_port\":443,\"uuid\":\"11111111-2222-3333-4444-555555555555\","
                + "\"flow\":\"xtls-rprx-vision\",\"multiplex\":{\"enabled\":true,\"protocol\":\"smux\"}}]}";
        List<ProxyConfig.Entry> nativeEntries = ProxyConfig.parse(nativeVisionMux);
        check(nativeEntries.size() == 1 && nativeEntries.get(0).usable(), "native vision vless parsed");
        JSONObject nativeOut = new JSONObject(nativeEntries.get(0).outboundJson);
        check(!nativeOut.has("multiplex"), "vision vless strips conflicting multiplex");
        check("xudp".equals(nativeOut.getString("packet_encoding")), "native vless defaults packet_encoding=xudp");
    }

    private static void runtimeConfigModes() throws Exception {
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "pw")
                .put("tls", new JSONObject().put("enabled", true).put("server_name", "t.example.com"))
                .toString();

        for (String mode : new String[]{"Rule", "Global"}) {
            JSONObject root = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, mode, "s3cret"));
            JSONObject tun = root.getJSONArray("inbounds").getJSONObject(0);
            check("tun".equals(tun.getString("type")), mode + ": tun inbound");
            JSONArray address = tun.getJSONArray("address");
            check(address.length() == 1, mode + ": ipv4-only tun address");
            check("172.19.0.1/30".equals(address.getString(0)), mode + ": tun ipv4");
            check(9000 == tun.getInt("mtu"), mode + ": mtu 9000");
            check("mixed".equals(tun.getString("stack")), mode + ": stack mixed");
            check(tun.getBoolean("auto_route"), mode + ": auto_route");
            check(tun.getJSONArray("route_exclude_address").length() >= 5, mode + ": route_exclude_address");

            JSONObject mixed = root.getJSONArray("inbounds").getJSONObject(1);
            check("127.0.0.1".equals(mixed.getString("listen")), mode + ": mixed listen");
            check(2080 == mixed.getInt("listen_port"), mode + ": mixed port");

            JSONObject exp = root.getJSONObject("experimental");
            JSONObject clashApi = exp.getJSONObject("clash_api");
            check("127.0.0.1:9090".equals(clashApi.getString("external_controller")), mode + ": clash api");
            check("s3cret".equals(clashApi.getString("secret")), mode + ": clash secret");
            check(mode.equals(clashApi.getString("default_mode")), mode + ": clash default_mode");
            JSONObject cacheFile = exp.getJSONObject("cache_file");
            check(cacheFile.getBoolean("enabled") && cacheFile.getBoolean("store_fakeip"), mode + ": cache_file + store_fakeip");
            check(cacheFile.getBoolean("store_dns"), mode + ": cache_file.store_dns enabled");
            check(!cacheFile.has("store_rdrc"), mode + ": deprecated store_rdrc omitted for sing-box 1.14");

            JSONObject dns = root.getJSONObject("dns");
            check(dns.getBoolean("optimistic"), mode + ": dns.optimistic enabled");
            check(!dns.has("independent_cache"), mode + ": deprecated independent_cache omitted for sing-box 1.14");
            check("ipv4_only".equals(dns.getString("strategy")),
                    mode + ": do not give apps unreachable proxy IPv6 destinations");
            JSONArray servers = dns.getJSONArray("servers");
            check(servers.length() == 4, mode + ": proxy-dns + direct-dns + fakeip-dns + local-dns");
            check("https".equals(servers.getJSONObject(0).getString("type")), mode + ": proxy DNS uses DoH HTTPS");
            check("udp".equals(servers.getJSONObject(1).getString("type")), mode + ": direct DNS uses UDP");
            check("fakeip".equals(servers.getJSONObject(2).getString("type")), mode + ": fakeip server present");
            check("local".equals(servers.getJSONObject(3).getString("type"))
                    && "local-dns".equals(servers.getJSONObject(3).getString("tag")),
                    mode + ": local-dns server present");
            check("1.1.1.1".equals(servers.getJSONObject(0).getString("server")), mode + ": proxy dns address");
            check("proxy".equals(servers.getJSONObject(0).getString("detour")), mode + ": proxy dns detour");
            check("223.5.5.5".equals(servers.getJSONObject(1).getString("server")), mode + ": direct dns address");
            check(!servers.getJSONObject(1).has("detour"), mode + ": direct dns must omit empty direct detour");

            JSONArray dnsRules = dns.getJSONArray("rules");
            checkBypassDnsSplit(dnsRules, mode);
            checkTrailingHttpsNoErrorAndFakeIp(dnsRules, mode);

            JSONObject route = root.getJSONObject("route");
            check("direct-dns".equals(route.getString("default_domain_resolver")), mode + ": no DNS loop");
            check("proxy".equals(route.getString("final")), mode + ": rule/global final is proxy");

            JSONArray outbounds = root.getJSONArray("outbounds");
            check("direct".equals(outbounds.getJSONObject(0).getString("tag")), mode + ": direct tag");
            check("proxy".equals(outbounds.getJSONObject(1).getString("tag")), mode + ": proxy tag");
            check("trojan".equals(outbounds.getJSONObject(1).getString("type")), mode + ": node outbound kept");

            JSONArray rules = route.getJSONArray("rules");
            check(hasAction(rules, "hijack-dns"), mode + ": hijack-dns rule");
            check(hasAction(rules, "sniff"), mode + ": sniff rule");
            boolean foundQuicRejectNoDrop = false;
            for (int i = 0; i < rules.length(); i++) {
                JSONObject r = rules.getJSONObject(i);
                if ("quic".equals(r.optString("protocol")) && "reject".equals(r.optString("action"))) {
                    check(r.optBoolean("no_drop", false), mode + ": quic reject sets no_drop=true");
                    foundQuicRejectNoDrop = true;
                }
            }
            check(foundQuicRejectNoDrop, mode + ": local quic reject rule with no_drop=true");
            check(hasRoute(rules, "direct", "ip_is_private"), mode + ": private ip direct");
            boolean hasCn = hasRoute(rules, "direct", "domain_suffix");
            check(hasCn == "Rule".equals(mode), mode + ": .cn direct only in RULE mode");
        }
    }

    /** 验证使用五个随包核心 .srs 构建的 Rule 模式配置：rule_set 定义、路由顺序与 DNS 禁区隔离。 */
    private static void runtimeConfigBinarySrs() throws Exception {
        Path rulesDir = Path.of(root, "app/src/main/assets/rules");
        Map<String, File> srsMap = new LinkedHashMap<>();
        for (String tag : ProxyRules.CORE_TAGS) {
            srsMap.put(tag, rulesDir.resolve(tag + ".srs").toFile());
        }
        ProxyRules srsRules = ProxyRules.fromSrsFiles(srsMap, "a".repeat(64), true, "MetaCubeX/meta-rules-dat@sing");
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "pw")
                .put("tls", new JSONObject().put("enabled", true).put("server_name", "t.example.com"))
                .toString();

        JSONObject cfg = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Rule", "sec", srsRules));
        JSONObject route = cfg.getJSONObject("route");
        JSONArray ruleSets = route.getJSONArray("rule_set");
        check(ruleSets.length() == 5, "binary srs emits 5 local rule_set entries");
        for (int i = 0; i < ruleSets.length(); i++) {
            JSONObject rs = ruleSets.getJSONObject(i);
            check("local".equals(rs.getString("type")), "rule_set type=local");
            check("binary".equals(rs.getString("format")), "rule_set format=binary");
            check(rs.getString("path").endsWith(".srs"), "rule_set path ends with .srs");
        }

        JSONArray rules = route.getJSONArray("rules");
        check("sniff".equals(rules.getJSONObject(0).getString("action")), "srs route[0]=sniff");
        check("hijack-dns".equals(rules.getJSONObject(1).getString("action")), "srs route[1]=hijack-dns");
        check(rules.getJSONObject(2).optBoolean("ip_is_private", false), "srs route[2]=ip_is_private");
        check(containsTag(rules.getJSONObject(3).getJSONArray("rule_set"), ProxyRules.TAG_GEOSITE_PRIVATE)
                && containsTag(rules.getJSONObject(3).getJSONArray("rule_set"), ProxyRules.TAG_GEOIP_PRIVATE),
                "srs route[3]=private direct");
        check(containsTag(rules.getJSONObject(4).getJSONArray("rule_set"), ProxyRules.TAG_GEOSITE_CN)
                && "direct".equals(rules.getJSONObject(4).getString("outbound")),
                "srs route[4]=geosite-cn direct");
        check(containsTag(rules.getJSONObject(5).getJSONArray("rule_set"), ProxyRules.TAG_GEOIP_CN)
                && "direct".equals(rules.getJSONObject(5).getString("outbound")),
                "srs route[5]=geoip-cn direct before quic reject");
        check("quic".equals(rules.getJSONObject(6).optString("protocol"))
                && "reject".equals(rules.getJSONObject(6).getString("action"))
                && rules.getJSONObject(6).optBoolean("no_drop", false),
                "srs route[6]=quic reject with no_drop=true after geoip-cn");
        check(containsTag(rules.getJSONObject(7).getJSONArray("rule_set"), ProxyRules.TAG_GEOSITE_GEOLOCATION_NOT_CN)
                && "proxy".equals(rules.getJSONObject(7).getString("outbound")),
                "srs route[7]=geosite-geolocation-!cn proxy after quic reject");

        JSONArray dnsRules = cfg.getJSONObject("dns").getJSONArray("rules");
        check(dnsRules.length() >= 6, "srs dns.rules has local bypass + direct bypass + private + cn + HTTPS/SVCB + fakeip rules");
        checkBypassDnsSplit(dnsRules, "srs-rule");
        boolean foundPrivateLocal = false;
        boolean foundCnDirect = false;
        for (int i = 0; i < dnsRules.length(); i++) {
            JSONObject dr = dnsRules.getJSONObject(i);
            JSONArray rs = dr.optJSONArray("rule_set");
            if (rs == null) continue;
            if (containsTag(rs, ProxyRules.TAG_GEOSITE_PRIVATE)) {
                check("local-dns".equals(dr.optString("server")), "geosite-private routes to local-dns");
                foundPrivateLocal = true;
            }
            if (containsTag(rs, ProxyRules.TAG_GEOSITE_CN)) {
                check("direct-dns".equals(dr.optString("server")), "geosite-cn routes to direct-dns");
                foundCnDirect = true;
            }
            for (int j = 0; j < rs.length(); j++) {
                check(!rs.getString(j).startsWith("geoip-"), "dns.rules never references geoip-*");
            }
        }
        check(foundPrivateLocal, "srs dns.rules routes geosite-private to local-dns");
        check(foundCnDirect, "srs dns.rules routes geosite-cn to direct-dns");
        checkTrailingHttpsNoErrorAndFakeIp(dnsRules, "srs-rule");

        // Global 模式绝不挂载任何 rule_set，但仍保留 Fake-IP 与 HTTPS/SVCB NOERROR 加速 DNS
        JSONObject globalCfg = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Global", "sec", srsRules));
        check(!globalCfg.getJSONObject("route").has("rule_set"), "global ignores rule_set");
        checkTrailingHttpsNoErrorAndFakeIp(globalCfg.getJSONObject("dns").getJSONArray("rules"), "srs-global");
    }

    /** 验证统一热切换配置：selector("proxy") + urltest("auto") + clash_mode 路由与 DNS 分流。 */
    private static void runtimeConfigUnifiedHotSwitch() throws Exception {
        Map<String, String> pool = new LinkedHashMap<>();
        pool.put("node_0", new JSONObject().put("type", "trojan").put("server", "a.example.com")
                .put("server_port", 443).put("password", "p0").toString());
        pool.put("node_1", new JSONObject().put("type", "trojan").put("server", "b.example.com")
                .put("server_port", 443).put("password", "p1").toString());
        JSONObject unified = new JSONObject(ProxyConfig.buildUnifiedRuntimeConfig(
                pool, ProxyConfig.AUTO_SELECT_TAG, "Rule", "sec", null, 19092));
        JSONArray outs = unified.getJSONArray("outbounds");
        check("direct".equals(outs.getJSONObject(0).getString("tag")), "unified[0]=direct");
        check("selector".equals(outs.getJSONObject(1).getString("type"))
                && "proxy".equals(outs.getJSONObject(1).getString("tag"))
                && ProxyConfig.AUTO_SELECT_TAG.equals(outs.getJSONObject(1).getString("default")),
                "unified[1]=selector proxy defaulting to auto");
        check("urltest".equals(outs.getJSONObject(2).getString("type"))
                && ProxyConfig.AUTO_SELECT_TAG.equals(outs.getJSONObject(2).getString("tag"))
                && "http://www.gstatic.com/generate_204".equals(outs.getJSONObject(2).getString("url"))
                && "15m".equals(outs.getJSONObject(2).getString("idle_timeout")),
                "unified[2]=urltest auto using http 204 with 15m idle_timeout");
        check("127.0.0.1:19092".equals(unified.getJSONObject("experimental")
                .getJSONObject("clash_api").getString("external_controller")), "unified port 19092");
        JSONArray routeRules = unified.getJSONObject("route").getJSONArray("rules");
        check(hasRoute(routeRules, "direct", "clash_mode"), "unified route has clash_mode Direct");
        check(hasRoute(routeRules, "proxy", "clash_mode"), "unified route has clash_mode Global");
        int directIdx = -1, globalQuicRejectIdx = -1, globalIdx = -1, cnIdx = -1, ruleQuicRejectIdx = -1;
        for (int i = 0; i < routeRules.length(); i++) {
            JSONObject r = routeRules.getJSONObject(i);
            if ("Direct".equals(r.optString("clash_mode")) && "direct".equals(r.optString("outbound"))) directIdx = i;
            if ("logical".equals(r.optString("type")) && "reject".equals(r.optString("action"))
                    && r.toString().contains("\"Global\"") && r.toString().contains("\"quic\"")) {
                check(r.optBoolean("no_drop", false), "unified Global quic reject sets no_drop=true");
                globalQuicRejectIdx = i;
            }
            if ("Global".equals(r.optString("clash_mode")) && "proxy".equals(r.optString("outbound"))) globalIdx = i;
            if (r.has("domain_suffix") && "direct".equals(r.optString("outbound"))) cnIdx = i;
            if ("quic".equals(r.optString("protocol")) && "reject".equals(r.optString("action"))) {
                check(r.optBoolean("no_drop", false), "unified fallback quic reject sets no_drop=true");
                ruleQuicRejectIdx = i;
            }
        }
        check(directIdx >= 0 && globalQuicRejectIdx > directIdx && globalIdx > globalQuicRejectIdx,
                "unified keeps Direct bypassing QUIC reject and Global rejecting QUIC");
        check(cnIdx > globalIdx && ruleQuicRejectIdx > cnIdx,
                "unified fallback rejects QUIC only after .cn direct rule");

        // 验证 unifiedSelector 的 fallback / binary / legacy 三条分支均按顺序输出 Global DNS 兜底链
        checkUnifiedGlobalDnsOrder(unified.getJSONObject("dns").getJSONArray("rules"), "unified-fallback", ".cn");

        Path rulesDir = Path.of(root, "app/src/main/assets/rules");
        Map<String, File> srsMap = new LinkedHashMap<>();
        for (String tag : ProxyRules.CORE_TAGS) {
            srsMap.put(tag, rulesDir.resolve(tag + ".srs").toFile());
        }
        ProxyRules srsRules = ProxyRules.fromSrsFiles(srsMap, "a".repeat(64), true, "MetaCubeX/meta-rules-dat@sing");
        JSONObject unifiedBinary = new JSONObject(ProxyConfig.buildUnifiedRuntimeConfig(
                pool, ProxyConfig.AUTO_SELECT_TAG, "Global", "sec", srsRules, 19093));
        checkUnifiedGlobalDnsOrder(unifiedBinary.getJSONObject("dns").getJSONArray("rules"), "unified-binary", ProxyRules.TAG_GEOSITE_CN);
        JSONArray unifiedBinaryRoute = unifiedBinary.getJSONObject("route").getJSONArray("rules");
        int uBinGeoipCn = -1, uBinQuicReject = -1, uBinNotCn = -1;
        for (int i = 0; i < unifiedBinaryRoute.length(); i++) {
            JSONObject r = unifiedBinaryRoute.getJSONObject(i);
            if ("reject".equals(r.optString("action")) && r.toString().contains("\"quic\"")) {
                check(r.optBoolean("no_drop", false), "unified-binary quic reject sets no_drop=true");
            }
            JSONArray rs = r.optJSONArray("rule_set");
            if (rs != null && containsTag(rs, ProxyRules.TAG_GEOIP_CN)) uBinGeoipCn = i;
            if ("quic".equals(r.optString("protocol")) && "reject".equals(r.optString("action"))) uBinQuicReject = i;
            if (rs != null && containsTag(rs, ProxyRules.TAG_GEOSITE_GEOLOCATION_NOT_CN)) uBinNotCn = i;
        }
        check(uBinGeoipCn >= 0 && uBinQuicReject > uBinGeoipCn && uBinNotCn > uBinQuicReject,
                "unified-binary orders geoip-cn < quic reject < geosite-geolocation-!cn");

        ProxyRules legacyRules = ProxyRules.parse("{\"schemaVersion\":1,\"rules\":{"
                + "\"direct\":{\"domain\":[\"probe.douyin.com\"],\"domain_suffix\":[\".qq.com\"]},"
                + "\"proxy\":{\"domain\":[\"openai.com\"]}}}");
        JSONObject unifiedLegacy = new JSONObject(ProxyConfig.buildUnifiedRuntimeConfig(
                pool, "node_0", "Rule", "sec", legacyRules, 19094));
        checkUnifiedGlobalDnsOrder(unifiedLegacy.getJSONObject("dns").getJSONArray("rules"), "unified-legacy", "probe.douyin.com");
        JSONArray unifiedLegacyRoute = unifiedLegacy.getJSONObject("route").getJSONArray("rules");
        int uLegacyQuicCount = 0;
        for (int i = 0; i < unifiedLegacyRoute.length(); i++) {
            JSONObject r = unifiedLegacyRoute.getJSONObject(i);
            if ("reject".equals(r.optString("action")) && r.toString().contains("\"quic\"")) {
                check(r.optBoolean("no_drop", false), "unified-legacy quic reject sets no_drop=true");
                uLegacyQuicCount++;
            }
        }
        check(uLegacyQuicCount == 2, "unified-legacy emits 2 quic reject rules with no_drop=true");
    }

    /** 验证六参 buildRuntimeConfigWithPool：自定义 Clash API 端口、端口回退与坏候选节点容错。 */
    private static void runtimeConfigPoolAndCustomPort() throws Exception {
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "pw").toString();
        Map<String, String> pool = new LinkedHashMap<>();
        pool.put("node_1", new JSONObject().put("type", "trojan").put("server", "c1.example.com")
                .put("server_port", 443).put("password", "p1").toString());
        pool.put("bad_node", "{not-valid-json");
        pool.put("proxy", "{\"type\":\"trojan\"}");

        JSONObject customPort = new JSONObject(ProxyConfig.buildRuntimeConfigWithPool(
                outbound, pool, "Rule", "s", null, 19091));
        check("127.0.0.1:19091".equals(customPort.getJSONObject("experimental")
                .getJSONObject("clash_api").getString("external_controller")), "custom clash api port 19091");
        JSONArray outbounds = customPort.getJSONArray("outbounds");
        check(outbounds.length() == 3, "direct + proxy + valid pool node_1 (bad_node & reserved tag skipped)");
        check("node_1".equals(outbounds.getJSONObject(2).getString("tag")), "pool candidate tag kept");

        JSONObject fallbackPort = new JSONObject(ProxyConfig.buildRuntimeConfigWithPool(
                outbound, null, "Rule", "s", null, 0));
        check("127.0.0.1:9090".equals(fallbackPort.getJSONObject("experimental")
                .getJSONObject("clash_api").getString("external_controller")), "port<=0 falls back to 9090");
    }

    private static void runtimeConfigDirect() throws Exception {
        JSONObject root = new JSONObject(ProxyConfig.buildRuntimeConfig(null, "Direct", null));
        check("direct".equals(root.getJSONObject("route").getString("final")), "direct: final direct");
        JSONObject dns = root.getJSONObject("dns");
        check("prefer_ipv4".equals(dns.getString("strategy")), "direct: native IPv6 remains available");
        check(dns.getBoolean("optimistic"), "direct: dns.optimistic enabled");
        check(!dns.has("independent_cache"), "direct: deprecated independent_cache omitted");
        JSONArray servers = dns.getJSONArray("servers");
        check(servers.length() == 2, "direct: direct-dns + local-dns");
        check("udp".equals(servers.getJSONObject(0).getString("type"))
                && "direct-dns".equals(servers.getJSONObject(0).getString("tag")), "direct: direct-dns present");
        check("local".equals(servers.getJSONObject(1).getString("type"))
                && "local-dns".equals(servers.getJSONObject(1).getString("tag")), "direct: local-dns present");
        JSONArray dnsRules = dns.getJSONArray("rules");
        check(dnsRules.length() >= 1 && "local-dns".equals(dnsRules.getJSONObject(0).optString("server")),
                "direct: local suffixes route to local-dns");
        check(containsTag(dnsRules.getJSONObject(0).getJSONArray("domain_suffix"), ".lan")
                && containsTag(dnsRules.getJSONObject(0).getJSONArray("domain_suffix"), ".local")
                && containsTag(dnsRules.getJSONObject(0).getJSONArray("domain_suffix"), "captive.apple.com"),
                "direct: .lan/.local/captive.apple.com routed to local-dns");
        JSONObject cacheFile = root.getJSONObject("experimental").getJSONObject("cache_file");
        check(cacheFile.getBoolean("enabled") && cacheFile.getBoolean("store_dns"),
                "direct: cache_file + store_dns enabled");
        check(!cacheFile.has("store_rdrc"), "direct: deprecated store_rdrc omitted");
        check(root.getJSONArray("outbounds").length() == 1, "direct: no proxy outbound");
        check(root.getJSONObject("route").getJSONArray("rules").length() == 2, "direct: only sniff+hijack");
        check(root.getJSONObject("experimental").getJSONObject("clash_api").getString("secret").isEmpty(),
                "direct: empty secret allowed");

        boolean threw = false;
        try {
            ProxyConfig.buildRuntimeConfig(null, "Rule", null);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "rule mode without outbound must be refused");
    }

    private static void runtimeConfigReverseMapping() throws Exception {
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "fixture.example.com").put("server_port", 443)
                .put("password", "fixture-only")
                .put("tls", new JSONObject().put("enabled", true).put("server_name", "fixture.example.com"))
                .toString();
        ProxyRules full = ProxyRules.parse("{\"schemaVersion\":1,\"rules\":{"
                + "\"direct\":{\"domain\":[\"probe.douyin.com\"]},\"proxy\":{}}}");
        ProxyRules empty = ProxyRules.parse("{\"schemaVersion\":1,\"rules\":{\"direct\":{},\"proxy\":{}}}");

        for (String mode : new String[]{"Global", "Direct"}) {
            String node = "Direct".equals(mode) ? null : outbound;
            JSONObject legacyDns = new JSONObject(ProxyConfig.buildRuntimeConfig(node, mode, null)).getJSONObject("dns");
            JSONObject cloudDns = new JSONObject(ProxyConfig.buildRuntimeConfig(node, mode, null, full)).getJSONObject("dns");
            check(!legacyDns.has("reverse_mapping"), mode + ": legacy DNS unchanged");
            check(!cloudDns.has("reverse_mapping"), mode + ": cloud DNS unchanged");
        }

        JSONObject legacy = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Rule", null));
        JSONObject noCloud = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Rule", null, null));
        JSONObject fullCloud = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "RULE", null, full));
        JSONObject emptyCloud = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, " rule ", null, empty));
        check(!legacy.getJSONObject("dns").optBoolean("reverse_mapping", false),
                "Rule: three-argument DNS reverse_mapping remains disabled");
        check(!noCloud.getJSONObject("dns").optBoolean("reverse_mapping", false),
                "Rule: null cloud DNS reverse_mapping remains disabled");
        check(!fullCloud.getJSONObject("dns").optBoolean("reverse_mapping", false),
                "Rule: populated cloud DNS reverse_mapping remains disabled");
        check(!emptyCloud.getJSONObject("dns").optBoolean("reverse_mapping", false),
                "Rule: empty cloud DNS reverse_mapping remains disabled");
    }

    private static void checkBypassDnsSplit(JSONArray dnsRules, String label) {
        check(dnsRules.length() >= 2, label + ": at least two bypass DNS rules");
        JSONObject localRule = dnsRules.getJSONObject(0);
        check("local-dns".equals(localRule.optString("server")), label + ": first DNS rule routes to local-dns");
        JSONArray localSuffixes = localRule.getJSONArray("domain_suffix");
        for (String expected : new String[]{".lan", ".local", "msftconnecttest.com", "msftncsi.com", "captive.apple.com"}) {
            check(containsTag(localSuffixes, expected), label + ": local-dns includes " + expected);
        }
        JSONObject directRule = dnsRules.getJSONObject(1);
        check("direct-dns".equals(directRule.optString("server")), label + ": second DNS rule routes to direct-dns");
        JSONArray directSuffixes = directRule.getJSONArray("domain_suffix");
        for (String expected : new String[]{".ntp.org", "time.apple.com", "time.windows.com", "time.cloudflare.com",
                "weixin.qq.com", "wechat.com", "qpic.cn", "servicewechat.com"}) {
            check(containsTag(directSuffixes, expected), label + ": direct-dns includes " + expected);
        }
    }

    private static void checkTrailingHttpsNoErrorAndFakeIp(JSONArray dnsRules, String label) {
        check(dnsRules.length() >= 2, label + ": enough DNS rules for trailing HTTPS/SVCB + fakeip");
        JSONObject httpsRule = dnsRules.getJSONObject(dnsRules.length() - 2);
        JSONArray httpsTypes = httpsRule.optJSONArray("query_type");
        check(httpsTypes != null && containsTag(httpsTypes, "HTTPS") && containsTag(httpsTypes, "SVCB"),
                label + ": penultimate DNS rule matches HTTPS and SVCB");
        check("predefined".equals(httpsRule.optString("action")) && "NOERROR".equals(httpsRule.optString("rcode")),
                label + ": penultimate DNS rule returns predefined NOERROR");
        JSONObject fakeipRule = dnsRules.getJSONObject(dnsRules.length() - 1);
        JSONArray fakeipTypes = fakeipRule.optJSONArray("query_type");
        check(fakeipTypes != null && containsTag(fakeipTypes, "A") && containsTag(fakeipTypes, "AAAA")
                        && "fakeip-dns".equals(fakeipRule.optString("server")),
                label + ": final DNS rule routes A/AAAA to fakeip-dns");
    }

    private static void checkUnifiedGlobalDnsOrder(JSONArray dnsRules, String label, String domesticMarker) {
        checkBypassDnsSplit(dnsRules, label);
        checkTrailingHttpsNoErrorAndFakeIp(dnsRules, label);
        int globalFakeipIdx = -1;
        int globalHttpsIdx = -1;
        int globalCatchAllIdx = -1;
        int domesticIdx = -1;
        for (int i = 0; i < dnsRules.length(); i++) {
            JSONObject r = dnsRules.getJSONObject(i);
            if ("Global".equals(r.optString("clash_mode"))) {
                JSONArray qt = r.optJSONArray("query_type");
                if (qt != null && containsTag(qt, "A") && containsTag(qt, "AAAA")
                        && "fakeip-dns".equals(r.optString("server"))) {
                    globalFakeipIdx = i;
                } else if (qt != null && containsTag(qt, "HTTPS") && containsTag(qt, "SVCB")
                        && "predefined".equals(r.optString("action")) && "NOERROR".equals(r.optString("rcode"))) {
                    globalHttpsIdx = i;
                } else if (qt == null && "route".equals(r.optString("action"))
                        && "proxy-dns".equals(r.optString("server"))) {
                    globalCatchAllIdx = i;
                }
            }
            if (domesticIdx < 0 && "direct-dns".equals(r.optString("server"))) {
                JSONArray rs = r.optJSONArray("rule_set");
                JSONArray ds = r.optJSONArray("domain_suffix");
                JSONArray dom = r.optJSONArray("domain");
                if ((rs != null && containsTag(rs, domesticMarker))
                        || (ds != null && containsTag(ds, domesticMarker))
                        || (dom != null && containsTag(dom, domesticMarker))) {
                    domesticIdx = i;
                }
            }
        }
        check(globalFakeipIdx >= 0 && globalHttpsIdx == globalFakeipIdx + 1 && globalCatchAllIdx == globalHttpsIdx + 1,
                label + ": Global DNS rules ordered fakeip -> HTTPS/SVCB NOERROR -> proxy-dns catch-all");
        check(domesticIdx > globalCatchAllIdx,
                label + ": Global catch-all precedes domestic rule (" + domesticMarker + ")");
    }

    private static boolean containsTag(JSONArray arr, String tag) {
        for (int i = 0; i < arr.length(); i++) {
            if (tag.equals(arr.optString(i))) return true;
        }
        return false;
    }

    private static boolean hasAction(JSONArray rules, String action) {
        for (int i = 0; i < rules.length(); i++) {
            if (action.equals(rules.getJSONObject(i).optString("action"))) return true;
        }
        return false;
    }

    private static boolean hasRoute(JSONArray rules, String outbound, String matchField) {
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if ("route".equals(rule.optString("action"))
                    && outbound.equals(rule.optString("outbound"))
                    && rule.has(matchField)) {
                return true;
            }
        }
        return false;
    }

    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) {
            System.err.println("FAIL: " + label);
            System.exit(1);
        }
    }
}
