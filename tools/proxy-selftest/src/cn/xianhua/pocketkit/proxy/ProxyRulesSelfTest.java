package cn.xianhua.pocketkit.proxy;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * SrsRuleSet 二进制解析器、随包五个核心 .srs 资产、离线分流模拟、原子落盘与 URL 安全边界自测。
 * 纯 Java（仅依赖 org.json 与 Android Context 类型定义），可在桌面 JVM 无设备运行。
 */
public final class ProxyRulesSelfTest {
    private static int checks = 0;
    private static String root = ".";

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0] != null && !args[0].isEmpty()) root = args[0];
        parsesBundledSrsAssetsAndSimulates();
        srsParserEdgeAndSynthesisTests();
        parsesLegacyJsonAndCidr();
        rejectsMalformedBundles();
        hashesAndVerifiesFiles();
        writesAtomically();
        validatesRulesUrlAndSrsUrl();
        upstreamStatus();
        suffixPriorityLegacy();
        ruleModeOrderingLegacy();
        globalAndDirectIgnoreRules();
        legacyThreeArgSignature();
        System.out.println("ProxyRules self-test passed (" + checks + " checks)");
    }

    private static final String VALID = "{\"schemaVersion\":1,\"rules\":{"
            + "\"direct\":{\"domain\":[\"Example.COM\"],\"domain_suffix\":[\".cn\",\"gov.cn\"],"
            + "\"ip_cidr\":[\"10.0.0.0/8\",\"fc00::/7\"]},"
            + "\"proxy\":{\"domain\":[\"openai.com\"],\"domain_suffix\":[\"google.com\"]}}}";

    /** 加载并验证随包 app/src/main/assets/rules/ 的真实五包 .srs 及其分流模拟行为。 */
    private static void parsesBundledSrsAssetsAndSimulates() throws Exception {
        Path rulesDir = Path.of(root, "app/src/main/assets/rules");
        Path manifestPath = rulesDir.resolve("manifest.json");
        check(Files.isRegularFile(manifestPath), "随包 assets/rules/manifest.json 存在");
        JSONObject manifest = new JSONObject(Files.readString(manifestPath, StandardCharsets.UTF_8));
        check(manifest.getInt("schemaVersion") == 2, "manifest schemaVersion == 2");
        JSONArray files = manifest.getJSONArray("files");
        check(files.length() == 5, "manifest 包含 5 个核心 .srs 文件");

        Map<String, File> srsFiles = new LinkedHashMap<>();
        long actualTotalBytes = 0;
        int actualTotalEntries = 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject item = files.getJSONObject(i);
            String tag = item.getString("tag");
            String fileName = item.getString("file");
            String expectedSha = item.getString("sha256");
            long expectedBytes = item.getLong("bytes");
            int expectedEntries = item.getInt("entries");

            File f = rulesDir.resolve(fileName).toFile();
            check(f.isFile(), "核心规则文件存在: " + fileName);
            byte[] raw = Files.readAllBytes(f.toPath());
            check(raw.length == expectedBytes, fileName + " 字节数与 manifest 一致");
            check(expectedSha.equals(ProxyRules.sha256Hex(raw)), fileName + " SHA-256 与 manifest 一致");
            check(ProxyRules.verifySrsFile(f, expectedSha), "verifySrsFile 校验通过: " + fileName);

            SrsRuleSet parsed = SrsRuleSet.parse(raw);
            check(parsed.version() == 2, fileName + " 为 SRS v2 格式");
            check(parsed.entryCount() == expectedEntries,
                    fileName + " 条目数=" + parsed.entryCount() + " 应为 " + expectedEntries);

            actualTotalBytes += raw.length;
            actualTotalEntries += parsed.entryCount();
            srsFiles.put(tag, f);
        }
        check(actualTotalBytes == manifest.getLong("totalBytes"), "总字节数与 manifest 一致");
        check(actualTotalEntries == manifest.getInt("totalEntries"), "总条目数与 manifest 一致");

        ProxyRules builtIn = ProxyRules.fromSrsFiles(
                srsFiles, "a".repeat(64), true, "MetaCubeX/meta-rules-dat@sing");
        check(builtIn.hasBinaryRuleSets() && builtIn.isBuiltIn(), "fromSrsFiles 标志位正确");
        check(builtIn.packageCount() == 5, "packageCount == 5");
        check(builtIn.entryCount() == actualTotalEntries, "entryCount 与实际总条目一致");
        check(!builtIn.isEmpty(), "内置规则集非空");

        // 验证 Rule 模式离线模拟：private -> cn -> geolocation-!cn -> geoip-cn -> final
        ProxyRules.Decision localHost = ProxyRules.simulate(builtIn, "localhost", "Rule");
        check(!localHost.proxied() && "direct-dns".equals(localHost.dns), "localhost 直连且走 direct-dns");

        ProxyRules.Decision privIp = ProxyRules.simulate(builtIn, "192.168.1.10", "Rule");
        check(!privIp.proxied() && privIp.dns.isEmpty(), "私网 IP 直连且无需 DNS");

        ProxyRules.Decision baidu = ProxyRules.simulate(builtIn, "https://www.baidu.com/s?wd=1", "Rule");
        check(!baidu.proxied() && baidu.rule.contains("geosite-cn"), "baidu.com 命中 geosite-cn 直连");
        check(baidu.dnsLabel().contains("223.5.5.5（UDP，直连）"), "直连域名 DNS 标签反映 UDP 直连");

        ProxyRules.Decision google = ProxyRules.simulate(builtIn, "www.google.com", "Rule");
        check(google.proxied() && google.rule.contains("geosite-geolocation-!cn"), "google.com 命中 !cn 代理");
        check(google.dnsLabel().contains("1.1.1.1（DoH HTTPS，经代理）"), "代理域名 DNS 标签反映 DoH HTTPS");

        ProxyRules.Decision cnIp = ProxyRules.simulate(builtIn, "1.2.4.8", "Rule");
        check(!cnIp.proxied() && cnIp.rule.contains("geoip-cn"), "CN IPv4 1.2.4.8 命中 geoip-cn 直连");

        ProxyRules.Decision foreignIp = ProxyRules.simulate(builtIn, "8.8.8.8", "Rule");
        check(foreignIp.proxied() && foreignIp.rule.contains("final"), "海外 IP 8.8.8.8 走兜底 final 代理");

        ProxyRules.Decision privExample = ProxyRules.simulate(builtIn, "unlisted-domain.example", "Rule");
        check(!privExample.proxied() && privExample.rule.contains("geosite-private"),
                "RFC6761 保留后缀 .example 命中 geosite-private 直连");

        ProxyRules.Decision unknownNeedResolve = ProxyRules.simulate(builtIn, "not-in-any-list.zztest", "Rule");
        check(unknownNeedResolve.needsResolve && unknownNeedResolve.proxied(), "未命中域名且无解析 IP 时标记待定并默认代理");

        ProxyRules.Decision unknownWithCnIp = ProxyRules.simulate(builtIn, "not-in-any-list.zztest", "Rule", "223.5.5.5");
        check(!unknownWithCnIp.proxied() && unknownWithCnIp.rule.contains("geoip-cn"), "未知域名解析出 CN IP 后回退直连");

        ProxyRules.Decision unknownWithForeignIp = ProxyRules.simulate(builtIn, "not-in-any-list.zztest", "Rule", "8.8.8.8");
        check(unknownWithForeignIp.proxied(), "未知域名解析出海外 IP 后走代理");

        // Global / Direct / 终极 fallback() 验证
        check(ProxyRules.simulate(builtIn, "www.baidu.com", "Global").proxied(), "Global 模式忽略规则走代理");
        check(!ProxyRules.simulate(builtIn, "www.google.com", "Direct").proxied(), "Direct 模式全部直连");
        ProxyRules memFallback = ProxyRules.fallback();
        check(!memFallback.hasBinaryRuleSets(), "fallback() 为纯内存兜底");
        check(!ProxyRules.simulate(memFallback, "gov.cn", "Rule").proxied(), "fallback() 保留 .cn 直连兜底");
        check(ProxyRules.simulate(memFallback, "www.google.com", "Rule").proxied(), "fallback() 海外域名走代理");
    }

    /** SrsRuleSet 二进制边界拦截与合成 v1/v3/logical/invert 测试。 */
    private static void srsParserEdgeAndSynthesisTests() throws Exception {
        rejectSrs(null, "null 数据");
        rejectSrs(new byte[]{1, 2, 3}, "过短字节");
        rejectSrs("BAD\u0002".getBytes(StandardCharsets.US_ASCII), "错误魔数");
        rejectSrs(new byte[]{'S', 'R', 'S', 0, 0x78, (byte) 0x9c}, "版本 0 非法");
        rejectSrs(new byte[]{'S', 'R', 'S', 99, 0x78, (byte) 0x9c}, "超出最高支持版本");
        rejectSrs(new byte[]{'S', 'R', 'S', 2, 1, 2, 3}, "损坏 zlib 流");

        // 构造一个合法 v3 规则集：DefaultRule(domain_keyword=["adtest"], invert=true)
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(1); // ruleCount = 1
        payload.write(0); // RULE_TYPE_DEFAULT
        payload.write(3); // ITEM_DOMAIN_KEYWORD
        payload.write(1); // list len = 1
        payload.write(6); // string len = 6
        payload.write("adtest".getBytes(StandardCharsets.UTF_8));
        payload.write(0xFF); // ITEM_FINAL
        payload.write(1); // invert = true

        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        compressed.write('S');
        compressed.write('R');
        compressed.write('S');
        compressed.write(3); // v3
        try (DeflaterOutputStream def = new DeflaterOutputStream(compressed)) {
            def.write(payload.toByteArray());
        }
        SrsRuleSet synth = SrsRuleSet.parse(compressed.toByteArray());
        check(synth.version() == 3 && synth.entryCount() == 1, "合成 v3 规则集解析通过");
        check(!synth.matchesDomain("my.adtest.com"), "invert=true 时命中关键词反而取反为 false");
        check(synth.matchesDomain("clean.example.com"), "invert=true 时未命中关键词取反为 true");
    }

    private static void rejectSrs(byte[] raw, String label) {
        try {
            SrsRuleSet.parse(raw);
            check(false, "应当拒绝畸形 .srs: " + label);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void parsesLegacyJsonAndCidr() throws Exception {
        ProxyRules rules = ProxyRules.parse(VALID);
        check(rules.directDomain.size() == 1, "direct domain count");
        check("example.com".equals(rules.directDomain.get(0)), "domain lowercased");
        check(rules.directSuffix.size() == 2, "suffix count");
        check(rules.directCidr.size() == 2, "cidr count");
        check("openai.com".equals(rules.proxyDomain.get(0)), "proxy domain kept");
        check("google.com".equals(rules.proxySuffix.get(0)), "proxy suffix kept");
        check(!rules.isEmpty() && rules.entryCount() == 7, "entry count, got " + rules.entryCount());
        acceptsCidrLiterals();
    }

    /** 严格以字面量校验 CIDR，防止解析过程触发 DNS。 */
    private static void acceptsCidrLiterals() throws Exception {
        for (String good : new String[]{"1.2.3.4/32", "0.0.0.0/0", "255.255.255.255/32",
                "2001:db8::/32", "::/0", "::1/128", "fe80::/10", "240e::/20",
                "2001:db8:0:0:0:0:0:1/128", "::ffff:192.168.0.0/112",
                "192.168.0.1", "2001:db8::1"}) {
            cidrAccepted(good, true);
        }
        for (String bad : new String[]{"1.2.3/24", "1.2.3.4.5/24", "256.1.1.1/24",
                "1.2.3.4/-1", "1.2.3.4/33", "2001:db8::/129", "2001:db8::1/129",
                "hostname.local/24", "hostname.local", "1.2.3.4/", "/24", "1.2.3.4/8/8", "",
                ":::1/128", "2001:db8::g/32", "2001:db8::1::2/64"}) {
            cidrAccepted(bad, false);
        }
        cidrAccepted(" ::FFFF:192.168.0.0/112 ", true);
        String normalised = ProxyRules.parse("{\"schemaVersion\":1,\"rules\":{\"direct\":{\"ip_cidr\":"
                + "[\"::FFFF:192.168.0.0/112\"]},\"proxy\":{}}}").directCidr.get(0);
        check("::ffff:192.168.0.0/112".equals(normalised), "uppercase hex normalised, got " + normalised);
    }

    private static void cidrAccepted(String cidr, boolean expected) {
        String json = "{\"schemaVersion\":1,\"rules\":{\"direct\":{\"ip_cidr\":[\""
                + cidr + "\"]},\"proxy\":{}}}";
        boolean parsed;
        try {
            ProxyRules.parse(json);
            parsed = true;
        } catch (Exception rejected) {
            parsed = false;
        }
        check(parsed == expected, "cidr '" + cidr + "' accepted=" + parsed + ", expected " + expected);
    }

    private static void rejectsMalformedBundles() {
        rejects(VALID.replace("\"schemaVersion\":1", "\"schemaVersion\":2"), "wrong schemaVersion");
        rejects(VALID.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"nodes\":[]"), "extra root field");
        rejects(VALID.replace("\"proxy\":{", "\"proxy\":{\"ip_cidr\":[\"1.1.1.0/24\"],"),
                "proxy.ip_cidr is not in the contract");
        rejects(VALID.replace("\"rules\":{", "\"rules\":{\"block\":{\"domain\":[]},"), "unknown group");
        rejects(VALID.replace("\"domain\":[\"Example.COM\"]", "\"domain\":[\"bad domain\"]"), "space in domain");
        rejects(VALID.replace("\"domain\":[\"Example.COM\"]", "\"domain\":[\"*.example.com\"]"), "wildcard");
        rejects(VALID.replace("\"domain\":[\"Example.COM\"]", "\"domain\":[\"localhost\"]"), "single-label exact");
        rejects(VALID.replace("\"ip_cidr\":[\"10.0.0.0/8\",\"fc00::/7\"]", "\"ip_cidr\":[\"10.0.0.0/33\"]"),
                "ipv4 prefix too long");
        rejects(VALID.replace("\"ip_cidr\":[\"10.0.0.0/8\",\"fc00::/7\"]", "\"ip_cidr\":[\"example.com/8\"]"),
                "hostname instead of literal");
        rejects(VALID.replace("\"domain\":[\"Example.COM\"]", "\"domain\":\"example.com\""),
                "domain not an array");
        rejects("{}", "no rules group");
        rejects("not json", "not json");
        rejects("", "empty body");
        rejects(VALID.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""), "string schema version");
        rejects(VALID.replace("\"schemaVersion\":1", "\"schemaVersion\":1.2"), "fractional schema version");
        rejects(" ".repeat(ProxyRules.MAX_BYTES) + VALID, "oversized otherwise valid JSON");
        rejects("{\"schemaVersion\":1,\"rules\":{\"direct\":{\"domain\":[\"a.com\""
                + ",\"a.com\"".repeat(ProxyRules.MAX_ENTRIES) + "]},\"proxy\":{}}}", "raw entry budget before deduplication");
    }

    private static void rejects(String json, String label) {
        try {
            ProxyRules.parse(json);
            check(false, "expected rejection: " + label);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void hashesAndVerifiesFiles() throws Exception {
        check("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
                .equals(ProxyRules.sha256Hex("abc".getBytes(StandardCharsets.UTF_8))), "sha256 known vector");
        check(ProxyRules.isSha256Hex("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
                "accepts a lowercase hash");
        check(!ProxyRules.isSha256Hex("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"),
                "rejects uppercase hash");
        check(!ProxyRules.isSha256Hex("ba7816bf"), "rejects a short version");
        check(!ProxyRules.isSha256Hex(null), "rejects null version");

        String h = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        check(ProxyRules.versionsAgree(h, h), "matching version and sha accepted");
        check(ProxyRules.versionsAgree(h, ""), "rulesVersion alone is enough");
        check(ProxyRules.versionsAgree("", h), "rulesSha256 alone is enough");
        check(!ProxyRules.versionsAgree(h, "0".repeat(64)), "disagreeing pair rejected");
        check(!ProxyRules.versionsAgree("", ""), "both empty rejected");
        check(!ProxyRules.versionsAgree("v3", "v3"), "non-hash version rejected");

        File dir = Files.createTempDirectory("rules-test").toFile();
        File file = new File(dir, "rules.json");
        byte[] bytes = VALID.getBytes(StandardCharsets.UTF_8);
        String sha = ProxyRules.sha256Hex(bytes);
        check(ProxyRules.writeAtomic(file, bytes), "atomic write");
        check(file.length() == bytes.length, "file length matches");
        check(!new File(dir, "rules.json.tmp").exists(), "temp file cleaned up");

        ProxyRules verified = ProxyRules.verifyFile(file, sha);
        check(verified != null, "verified rules load");
        check(sha.equals(verified.sha256), "verified rules carry their hash");
        check(ProxyRules.verifyFile(file, "0".repeat(64)) == null, "wrong hash rejects the file");
        check(ProxyRules.verifyFile(file, "") == null, "missing hash rejects the file");
        check(ProxyRules.verifyFile(new File(dir, "absent.json"), sha) == null, "absent file");

        Files.write(file.toPath(), "{\"schemaVersion\":1".getBytes(StandardCharsets.UTF_8));
        check(ProxyRules.verifyFile(file, sha) == null, "corrupted file rejects even with matching version");

        byte[] other = VALID.replace("\"gov.cn\"", "\"other.cn\"").getBytes(StandardCharsets.UTF_8);
        check(!java.util.Arrays.equals(bytes, other), "replacement fixture really differs");
        check(ProxyRules.writeAtomic(file, other), "second atomic write replaces the file");
        check(ProxyRules.verifyFile(file, sha) == null, "old hash no longer matches replaced file");
        check(ProxyRules.verifyFile(file, ProxyRules.sha256Hex(other)) != null, "new hash matches replaced file");
    }

    private static void writesAtomically() throws Exception {
        File dir = Files.createTempDirectory("rules-atomic").toFile();
        File nested = new File(new File(dir, "rules"), "rules.json");
        check(ProxyRules.writeAtomic(nested, "{}".getBytes(StandardCharsets.UTF_8)), "creates parent directory");
        check(nested.isFile(), "file exists after write");
        byte[] tooBig = new byte[ProxyRules.MAX_BYTES + 1];
        check(ProxyRules.MAX_BYTES == 12 * 1024 * 1024, "byte cap is 12 MiB");
        check(ProxyRules.MAX_ENTRIES == 300_000, "entry cap is 300k");
        check(tooBig.length > ProxyRules.MAX_BYTES, "oversize fixture is larger than the cap");
        check(!ProxyRules.writeAtomic(nested, tooBig), "oversize write is refused");
        check("{}".equals(Files.readString(nested.toPath())), "failed write retains existing bytes");
        byte[] good = VALID.getBytes(StandardCharsets.UTF_8);
        String sha = ProxyRules.sha256Hex(good);
        File previous = new File(dir, sha + ".json");
        check(ProxyRules.writeAtomic(previous, good), "immutable old artifact created");
        byte[] next = VALID.replace("gov.cn", "other.cn").getBytes(StandardCharsets.UTF_8);
        File candidate = new File(dir, ProxyRules.sha256Hex(next) + ".json");
        check(new File(dir, candidate.getName() + ".tmp").mkdir(), "force candidate I/O failure");
        check(!ProxyRules.writeAtomic(candidate, next), "candidate write fails safely");
        check(ProxyRules.verifyFile(previous, sha) != null, "old hash-named artifact survives candidate failure");
    }

    private static void validatesRulesUrlAndSrsUrl() throws Exception {
        String hub = "https://hub.example.com/api/check-update";
        String ok = ProxyRulesStore.sameOriginRulesUrl(hub, "https://hub.example.com/rules/" + "a".repeat(64) + ".json");
        check(ok.contains("/rules/"), "same-origin rules url accepted");
        rejectsUrl(hub, "http://hub.example.com/rules/x.json", "plain http");
        rejectsUrl(hub, "https://evil.example.com/rules/x.json", "other host");
        rejectsUrl(hub, "https://hub.example.com:8443/rules/x.json", "other port");
        rejectsUrl(hub, "https://hub.example.com/other/x.json", "wrong path");
        rejectsUrl(hub, "https://user:pw@hub.example.com/rules/x.json", "embedded credentials");
        rejectsUrl("http://hub.example.com/api/check-update", "http://hub.example.com/rules/x.json",
                "http hub is not https");
        rejectsUrl(hub, "", "empty url");
        rejectsUrl(hub, "https://hub.example.com/rules/x.json", "non-hash filename");
        rejectsUrl(hub, "https://hub.example.com/rules/../api/check-update", "path traversal");
        rejectsUrl(hub, ok + "?file=other", "unexpected query");
        rejectsUrl(hub, ok + "#fragment", "unexpected fragment");

        String okSrs = ProxyRulesStore.sameOriginSrsUrl(hub, "https://hub.example.com/rules-srs/" + "b".repeat(64) + ".srs");
        check(okSrs.contains("/rules-srs/"), "same-origin V2 srs url accepted");
        rejectsSrsUrl(hub, "https://hub.example.com/rules/" + "b".repeat(64) + ".json", "V2 拒绝旧 .json 路径");
        rejectsSrsUrl(hub, "https://evil.example.com/rules-srs/" + "b".repeat(64) + ".srs", "V2 拒绝跨源");
        rejectsSrsUrl(hub, "https://hub.example.com/rules-srs/short.srs", "V2 拒绝非 64 位哈希文件名");
        rejectsSrsUrl(hub, okSrs + "?x=1", "V2 拒绝带参数查询");
    }

    private static void rejectsUrl(String hub, String rules, String label) {
        try {
            ProxyRulesStore.sameOriginRulesUrl(hub, rules);
            check(false, "expected url rejection: " + label);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void rejectsSrsUrl(String hub, String srsUrl, String label) {
        try {
            ProxyRulesStore.sameOriginSrsUrl(hub, srsUrl);
            check(false, "expected srs url rejection: " + label);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void upstreamStatus() {
        JSONObject payload = new JSONObject("{\"upstreamReleases\":{\"flclash\":{\"tag\":\"v0.9.2\"},"
                + "\"mihomo\":{\"tag\":\"v1.19.33\"},\"singbox\":{\"tag\":\"v1.14.4\"}}}");
        String summary = ProxyRulesStore.upstreamSummary(payload);
        check(summary.contains("FlClash v0.9.2"), "FlClash observed version visible");
        check(summary.contains("Mihomo v1.19.33"), "Mihomo observed version visible");
        check(summary.contains("sing-box v1.14.4"), "sing-box observed version visible");
        check(summary.contains("协议变更需升级 APK"), "observation never claims native hot install");
        JSONObject bad = new JSONObject().put("upstreamReleases", new JSONObject()
                .put("flclash", new JSONObject().put("tag", "v1\nunsafe")));
        check(ProxyRulesStore.upstreamSummary(bad).isEmpty(), "unsafe release text rejected");
    }

    /** 保留对内存兜底/旧 V1 JSON 后缀去遮蔽逻辑的回归校验。 */
    private static void suffixPriorityLegacy() throws Exception {
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "pw").toString();

        ProxyRules nested = ProxyRules.parse("{\"schemaVersion\":1,\"rules\":{"
                + "\"direct\":{\"domain\":[\"exact.proxy.parent.test\",\"equal.test\"],"
                + "\"domain_suffix\":[\"parent.test\",\"direct.proxy.parent.test\","
                + "\"same.test\",\".dotted.test\",\"plain.test\",\"scope.cn\"]},"
                + "\"proxy\":{\"domain\":[\"equal.test\",\"exact.parent.test\"],"
                + "\"domain_suffix\":[\"proxy.parent.test\",\"sub.direct.proxy.parent.test\","
                + "\"same.test\",\"dotted.test\",\".plain.test\",\"cn\"]}}}");
        JSONObject config = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Rule", "s", nested));
        decision(config, "parent.test", "direct");
        decision(config, "child.parent.test", "direct");
        decision(config, "notproxy.parent.test", "direct");
        decision(config, "proxy.parent.test", "proxy");
        decision(config, "x.proxy.parent.test", "proxy");
        decision(config, "direct.proxy.parent.test", "direct");
        decision(config, "x.direct.proxy.parent.test", "direct");
        decision(config, "sub.direct.proxy.parent.test", "proxy");
        decision(config, "x.sub.direct.proxy.parent.test", "proxy");
        decision(config, "same.test", "proxy");
        decision(config, "x.same.test", "proxy");
        decision(config, "dotted.test", "proxy");
        decision(config, "x.dotted.test", "proxy");
        decision(config, "plain.test", "direct");
        decision(config, "x.plain.test", "proxy");
        decision(config, "scope.cn", "direct");
        decision(config, "x.scope.cn", "direct");
        decision(config, "other.cn", "proxy");
        decision(config, "exact.proxy.parent.test", "direct");
        decision(config, "exact.parent.test", "proxy");
        decision(config, "equal.test", "proxy");
    }

    private static void decision(JSONObject config, String host, String expected) {
        String route = domainDecision(config.getJSONObject("route").getJSONArray("rules"), host, "outbound");
        String dns = domainDecision(config.getJSONObject("dns").getJSONArray("rules"), host, "server");
        check(expected.equals(route), host + " route expected " + expected + ", got " + route);
        check((expected + "-dns").equals(dns), host + " DNS expected " + expected + "-dns, got " + dns);
    }

    private static void ruleModeOrderingLegacy() throws Exception {
        ProxyRules rules = ProxyRules.parse(VALID);
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "pw").toString();
        JSONObject root = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Rule", "s", rules));
        JSONArray route = root.getJSONObject("route").getJSONArray("rules");

        int sniff = indexOfAction(route, "sniff");
        int hijack = indexOfAction(route, "hijack-dns");
        int privateIp = indexOfRoute(route, "direct", "ip_is_private");
        int proxyDomains = indexOfRoute(route, "proxy", "domain");
        int exactDirect = indexOfRoute(route, "direct", "domain");
        int proxySuffix = indexOfRoute(route, "proxy", "domain_suffix");
        int chinaDomains = indexOfRoute(route, "direct", "domain_suffix");
        int cnCidr = indexOfRoute(route, "direct", "ip_cidr");
        check(sniff == 0, "sniff first, got " + sniff);
        check(hijack == 1, "dns hijack second, got " + hijack);
        check(privateIp == 2, "private ip third, got " + privateIp);
        check(proxyDomains == 3, "explicit proxy domains before China direct, got " + proxyDomains);
        check(exactDirect > proxyDomains, "proxy exact precedes direct exact");
        check(proxySuffix > exactDirect, "exact direct exceptions precede broad proxy suffixes");
        check(chinaDomains > exactDirect, "suffixes follow exact domains");
        int lastSuffix = lastIndexOfField(route, "domain_suffix");
        check(cnCidr > lastSuffix, "CN cidr after all domain suffixes");
        int resolve = indexOfAction(route, "resolve");
        check(resolve > lastSuffix && resolve < cnCidr, "resolve only after explicit domain policy and before CN CIDR");
        check("direct-dns".equals(route.getJSONObject(resolve).getString("server")), "CN fallback resolution uses direct DNS");
        check("ipv4_only".equals(route.getJSONObject(resolve).getString("strategy")), "CN fallback resolution preserves IPv4 compatibility");
        check("proxy".equals(root.getJSONObject("route").getString("final")), "final is proxy");

        JSONArray dnsRules = root.getJSONObject("dns").getJSONArray("rules");
        check("proxy-dns".equals(dnsRules.getJSONObject(0).getString("server")), "DNS proxy exact first");
        check("openai.com".equals(dnsRules.getJSONObject(0).getJSONArray("domain").getString(0)),
                "DNS exact proxy domain preserved");
        check("direct-dns".equals(dnsRules.getJSONObject(1).getString("server")), "DNS direct exact second");
        check("proxy-dns".equals(root.getJSONObject("dns").getString("final")), "DNS final stays proxy-dns");
    }

    private static void globalAndDirectIgnoreRules() throws Exception {
        ProxyRules rules = ProxyRules.parse(VALID);
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "pw").toString();

        JSONObject global = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Global", "s", rules));
        JSONArray globalRules = global.getJSONObject("route").getJSONArray("rules");
        check(indexOfRoute(globalRules, "proxy", "domain") < 0, "global has no proxy-domain rule");
        check(indexOfRoute(globalRules, "direct", "domain_suffix") < 0, "global has no China rule");
        check(!global.getJSONObject("dns").has("rules"), "global has no dns rules");

        JSONObject direct = new JSONObject(ProxyConfig.buildRuntimeConfig(null, "Direct", null, rules));
        check(direct.getJSONObject("route").getJSONArray("rules").length() == 2,
                "direct keeps only sniff+hijack");
        check("direct".equals(direct.getJSONObject("route").getString("final")), "direct final direct");

        JSONObject minimal = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Rule", "s",
                ProxyRules.parse("{\"schemaVersion\":1,\"rules\":{"
                        + "\"direct\":{\"domain\":[],\"domain_suffix\":[],\"ip_cidr\":[]},"
                        + "\"proxy\":{\"domain\":[],\"domain_suffix\":[]}}}")));
        JSONArray minimalRules = minimal.getJSONObject("route").getJSONArray("rules");
        check(minimalRules.length() == 4, "empty bundle keeps sniff+hijack+private+.cn, got " + minimalRules.length());
        check(minimalRules.getJSONObject(2).has("ip_is_private"), "private ip rule survives");
        JSONArray minimalDns = minimal.getJSONObject("dns").getJSONArray("rules");
        check(minimalDns.length() == 1, "empty bundle keeps the .cn dns rule only, got " + minimalDns.length());
        check("direct-dns".equals(minimalDns.getJSONObject(0).getString("server")), "dns direct-dns rule");
    }

    private static void legacyThreeArgSignature() throws Exception {
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "pw").toString();
        JSONObject root = new JSONObject(ProxyConfig.buildRuntimeConfig(outbound, "Rule", "s"));
        JSONArray rules = root.getJSONObject("route").getJSONArray("rules");
        check(indexOfRoute(rules, "direct", "domain_suffix") >= 0, "three-arg form keeps .cn direct");
        check(rules.getJSONObject(indexOfRoute(rules, "direct", "domain_suffix"))
                .getJSONArray("domain_suffix").length() == 1, "three-arg form has only .cn");
        check(root.getJSONObject("dns").getJSONArray("rules").length() == 1, "three-arg dns rule preserved");
    }

    private static String domainDecision(JSONArray rules, String host, String target) {
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            JSONArray exact = rule.optJSONArray("domain");
            boolean match = exact != null && contains(exact, host);
            JSONArray suffixes = rule.optJSONArray("domain_suffix");
            if (suffixes != null) for (int j = 0; j < suffixes.length(); j++) {
                String suffix = suffixes.getString(j);
                match |= suffix.startsWith(".") ? host.endsWith(suffix)
                        : host.equals(suffix) || host.endsWith("." + suffix);
            }
            if (match) return rule.getString(target);
        }
        return "<final>";
    }

    private static int lastIndexOfField(JSONArray rules, String field) {
        for (int i = rules.length() - 1; i >= 0; i--) {
            if (rules.getJSONObject(i).has(field)) return i;
        }
        return -1;
    }

    private static int indexOfAction(JSONArray rules, String action) {
        for (int i = 0; i < rules.length(); i++) {
            if (action.equals(rules.getJSONObject(i).optString("action"))) return i;
        }
        return -1;
    }

    private static int indexOfRoute(JSONArray rules, String outbound, String matchField) {
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if ("route".equals(rule.optString("action"))
                    && outbound.equals(rule.optString("outbound"))
                    && rule.has(matchField)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean contains(JSONArray array, String value) {
        for (int i = 0; i < array.length(); i++) if (value.equals(array.optString(i))) return true;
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
