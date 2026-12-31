package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 regression tests for {@link ProxyConfig} unified DNS rule ordering.
 */
public final class ProxyConfigTest {

    private static final String SAMPLE_OUTBOUND =
            "{\"type\":\"trojan\",\"server\":\"127.0.0.1\",\"server_port\":443,\"password\":\"secret\"}";

    @Test
    public void unifiedConfigRoutesGeositePrivateBeforeClashModeDirect() throws Exception {
        Map<String, String> outbounds = Collections.singletonMap("node_0", SAMPLE_OUTBOUND);
        Map<String, File> srs = new LinkedHashMap<>();
        srs.put(ProxyRules.TAG_GEOSITE_PRIVATE, new File("/tmp/geosite-private.srs"));
        srs.put(ProxyRules.TAG_GEOSITE_CN, new File("/tmp/geosite-cn.srs"));
        srs.put(ProxyRules.TAG_GEOSITE_GEOLOCATION_NOT_CN, new File("/tmp/geosite-not-cn.srs"));
        srs.put(ProxyRules.TAG_GEOIP_PRIVATE, new File("/tmp/geoip-private.srs"));
        srs.put(ProxyRules.TAG_GEOIP_CN, new File("/tmp/geoip-cn.srs"));
        ProxyRules rules = ProxyRules.fromSrsFiles(srs, "v1", true, "test");

        String json = ProxyConfig.buildUnifiedRuntimeConfig(
                outbounds, "node_0", "Direct", "secret", rules, 19090, ProxyRules.DnsFilterOptions.DISABLED);
        JSONArray dnsRules = new JSONObject(json).getJSONObject("dns").getJSONArray("rules");

        int localSuffixIdx = -1;
        int geositePrivateIdx = -1;
        int clashDirectIdx = -1;
        int clashGlobalIdx = -1;
        int geositeCnIdx = -1;

        for (int i = 0; i < dnsRules.length(); i++) {
            JSONObject r = dnsRules.getJSONObject(i);
            if ("local-dns".equals(r.optString("server")) && r.has("domain_suffix")) {
                localSuffixIdx = i;
            }
            if ("local-dns".equals(r.optString("server")) && containsRuleSet(r, ProxyRules.TAG_GEOSITE_PRIVATE)) {
                geositePrivateIdx = i;
            }
            if ("Direct".equals(r.optString("clash_mode")) && "direct-dns".equals(r.optString("server"))) {
                clashDirectIdx = i;
            }
            if ("Global".equals(r.optString("clash_mode")) && clashGlobalIdx < 0) {
                clashGlobalIdx = i;
            }
            if ("direct-dns".equals(r.optString("server")) && containsRuleSet(r, ProxyRules.TAG_GEOSITE_CN)) {
                geositeCnIdx = i;
            }
        }

        assertTrue("LOCAL_DNS_SUFFIXES -> local-dns rule must exist", localSuffixIdx >= 0);
        assertTrue("geosite-private -> local-dns rule must exist", geositePrivateIdx >= 0);
        assertTrue("clash_mode Direct -> direct-dns rule must exist", clashDirectIdx >= 0);
        assertTrue("clash_mode Global rules must exist", clashGlobalIdx >= 0);
        assertTrue("geosite-cn -> direct-dns rule must exist", geositeCnIdx >= 0);

        assertTrue("geosite-private -> local-dns must precede clash_mode Direct -> direct-dns",
                geositePrivateIdx < clashDirectIdx);
        assertTrue("clash_mode Direct must precede clash_mode Global",
                clashDirectIdx < clashGlobalIdx);
        assertTrue("clash_mode Global must precede geosite-cn -> direct-dns",
                clashGlobalIdx < geositeCnIdx);
    }

    @Test
    public void unifiedConfigWithDnsFilterKeepsRejectBeforeGeositePrivateAndDirect() throws Exception {
        Map<String, String> outbounds = Collections.singletonMap("node_0", SAMPLE_OUTBOUND);
        Map<String, File> srs = new LinkedHashMap<>();
        srs.put(ProxyRules.TAG_GEOSITE_PRIVATE, new File("/tmp/geosite-private.srs"));
        srs.put(ProxyRules.TAG_GEOSITE_CN, new File("/tmp/geosite-cn.srs"));
        ProxyRules rules = ProxyRules.fromSrsFiles(srs, "v1", true, "test");
        ProxyRules.DnsFilterOptions filter = new ProxyRules.DnsFilterOptions(
                true, Collections.singletonList("allowed.example.com"), "");

        String json = ProxyConfig.buildUnifiedRuntimeConfig(
                outbounds, "node_0", "Rule", "secret", rules, 19090, filter);
        JSONArray dnsRules = new JSONObject(json).getJSONObject("dns").getJSONArray("rules");

        int rejectIdx = -1;
        int geositePrivateIdx = -1;
        int clashDirectIdx = -1;
        for (int i = 0; i < dnsRules.length(); i++) {
            JSONObject r = dnsRules.getJSONObject(i);
            if ("reject".equals(r.optString("action")) && rejectIdx < 0) {
                rejectIdx = i;
            }
            if ("local-dns".equals(r.optString("server")) && containsRuleSet(r, ProxyRules.TAG_GEOSITE_PRIVATE)) {
                geositePrivateIdx = i;
            }
            if ("Direct".equals(r.optString("clash_mode")) && "direct-dns".equals(r.optString("server"))) {
                clashDirectIdx = i;
            }
        }

        assertTrue("DNS filter reject rule must exist", rejectIdx >= 0);
        assertTrue("geosite-private -> local-dns must exist", geositePrivateIdx >= 0);
        assertTrue("clash_mode Direct -> direct-dns must exist", clashDirectIdx >= 0);
        assertTrue("reject rule must precede geosite-private", rejectIdx < geositePrivateIdx);
        assertTrue("geosite-private must precede clash_mode Direct", geositePrivateIdx < clashDirectIdx);
    }

    @Test
    public void unifiedConfigWithoutGeositePrivateOrBinaryRulesPreservesLocalSuffixAndDirectOrder() throws Exception {
        Map<String, String> outbounds = Collections.singletonMap("node_0", SAMPLE_OUTBOUND);

        // Case 1: binaryRules = false (legacy fallback rules)
        ProxyRules legacyRules = ProxyRules.fallback();
        String legacyJson = ProxyConfig.buildUnifiedRuntimeConfig(
                outbounds, "node_0", "Direct", "secret", legacyRules, 19090);
        assertLocalSuffixPrecedesDirectWithoutGeositePrivate(legacyJson);

        // Case 2: binaryRules = true, but geosite-private is absent
        Map<String, File> partialSrs = Collections.singletonMap(
                ProxyRules.TAG_GEOSITE_CN, new File("/tmp/geosite-cn.srs"));
        ProxyRules partialRules = ProxyRules.fromSrsFiles(partialSrs, "v1", true, "test");
        String partialJson = ProxyConfig.buildUnifiedRuntimeConfig(
                outbounds, "node_0", "Direct", "secret", partialRules, 19090);
        assertLocalSuffixPrecedesDirectWithoutGeositePrivate(partialJson);
    }

    private static void assertLocalSuffixPrecedesDirectWithoutGeositePrivate(String configJson) throws Exception {
        JSONArray dnsRules = new JSONObject(configJson).getJSONObject("dns").getJSONArray("rules");
        int localSuffixIdx = -1;
        int clashDirectIdx = -1;
        int geositePrivateCount = 0;

        for (int i = 0; i < dnsRules.length(); i++) {
            JSONObject r = dnsRules.getJSONObject(i);
            if ("local-dns".equals(r.optString("server")) && r.has("domain_suffix")) {
                localSuffixIdx = i;
            }
            if (containsRuleSet(r, ProxyRules.TAG_GEOSITE_PRIVATE)) {
                geositePrivateCount++;
            }
            if ("Direct".equals(r.optString("clash_mode")) && "direct-dns".equals(r.optString("server"))) {
                clashDirectIdx = i;
            }
        }

        assertEquals("geosite-private must not be emitted when absent", 0, geositePrivateCount);
        assertTrue("LOCAL_DNS_SUFFIXES -> local-dns rule must exist", localSuffixIdx >= 0);
        assertTrue("clash_mode Direct -> direct-dns rule must exist", clashDirectIdx >= 0);
        assertTrue("LOCAL_DNS_SUFFIXES must precede clash_mode Direct", localSuffixIdx < clashDirectIdx);
    }

    private static boolean containsRuleSet(JSONObject rule, String tag) {
        JSONArray arr = rule.optJSONArray("rule_set");
        if (arr == null) return false;
        for (int i = 0; i < arr.length(); i++) {
            if (tag.equals(arr.optString(i))) return true;
        }
        return false;
    }

    @Test
    public void runtimeConfigModesConfigureOutboundsDnsAndRoutes() throws Exception {
        // RULE mode
        JSONObject ruleCfg = new JSONObject(ProxyConfig.buildRuntimeConfig(SAMPLE_OUTBOUND, "RULE", "sec"));
        assertEquals("Rule", ruleCfg.getJSONObject("experimental").getJSONObject("clash_api").getString("default_mode"));
        assertEquals("proxy", ruleCfg.getJSONObject("route").getString("final"));
        assertEquals("proxy-dns", ruleCfg.getJSONObject("dns").getString("final"));
        assertEquals("ipv4_only", ruleCfg.getJSONObject("dns").getString("strategy"));
        assertEquals(2, ruleCfg.getJSONArray("outbounds").length());

        // GLOBAL mode
        JSONObject globalCfg = new JSONObject(ProxyConfig.buildRuntimeConfig(SAMPLE_OUTBOUND, "global", "sec"));
        assertEquals("Global", globalCfg.getJSONObject("experimental").getJSONObject("clash_api").getString("default_mode"));
        assertEquals("proxy", globalCfg.getJSONObject("route").getString("final"));
        JSONArray globalRouteRules = globalCfg.getJSONObject("route").getJSONArray("rules");
        boolean hasCnDirect = false;
        boolean hasQuicReject = false;
        for (int i = 0; i < globalRouteRules.length(); i++) {
            JSONObject r = globalRouteRules.getJSONObject(i);
            if ("direct".equals(r.optString("outbound")) && r.has("domain_suffix")) hasCnDirect = true;
            if ("quic".equals(r.optString("protocol")) && "reject".equals(r.optString("action"))) hasQuicReject = true;
        }
        assertTrue("GLOBAL mode rejects QUIC", hasQuicReject);
        assertEquals("GLOBAL mode omits .cn direct split rule", false, hasCnDirect);

        // DIRECT mode
        JSONObject directCfg = new JSONObject(ProxyConfig.buildRuntimeConfig(null, "Direct", null));
        assertEquals("Direct", directCfg.getJSONObject("experimental").getJSONObject("clash_api").getString("default_mode"));
        assertEquals("direct", directCfg.getJSONObject("route").getString("final"));
        assertEquals("direct-dns", directCfg.getJSONObject("dns").getString("final"));
        assertEquals("prefer_ipv4", directCfg.getJSONObject("dns").getString("strategy"));
        assertEquals(1, directCfg.getJSONArray("outbounds").length());
        assertEquals(2, directCfg.getJSONObject("route").getJSONArray("rules").length());
    }

    @Test(expected = IllegalArgumentException.class)
    public void ruleModeRequiresValidOutbound() {
        ProxyConfig.buildRuntimeConfig(null, "Rule", "sec");
    }

    @Test
    public void routeFilterRejectRuleExemptsBypassSuffixesWithEmptyWhitelist() throws Exception {
        ProxyRules.DnsFilterOptions filter = new ProxyRules.DnsFilterOptions(
                true, Collections.emptyList(), "");

        for (String mode : new String[]{"Rule", "Global", "Direct"}) {
            String outbound = "Direct".equals(mode) ? null : SAMPLE_OUTBOUND;
            JSONObject root = new JSONObject(ProxyConfig.buildRuntimeConfigWithPool(
                    outbound, null, mode, "sec", null, 19090, filter));
            JSONArray routeRules = root.getJSONObject("route").getJSONArray("rules");

            // Route rule[2] must be the logical AND filter reject rule with inverted bypass suffixes
            JSONObject reject = routeRules.getJSONObject(2);
            assertEquals(mode + ": route reject action", "reject", reject.getString("action"));
            assertTrue(mode + ": route reject sets no_drop=true", reject.getBoolean("no_drop"));
            assertEquals(mode + ": route reject must be logical", "logical", reject.getString("type"));
            assertEquals(mode + ": route reject must use mode=and", "and", reject.getString("mode"));

            JSONArray subRules = reject.getJSONArray("rules");
            assertEquals(mode + ": logical reject has match + invert clauses", 2, subRules.length());
            JSONObject invertClause = subRules.getJSONObject(1);
            assertTrue(mode + ": second clause is inverted", invertClause.getBoolean("invert"));
            JSONArray exempted = invertClause.getJSONArray("domain_suffix");
            for (String expected : new String[]{
                    ".ntp.org", "time.apple.com", "time.windows.com", "time.cloudflare.com",
                    "weixin.qq.com", "wechat.com", "qpic.cn", "servicewechat.com"}) {
                assertTrue(mode + ": route reject must exempt " + expected, containsString(exempted, expected));
            }

            // Ensure no hardcoded direct outbound route rule was injected for bypass suffixes
            for (int i = 0; i < routeRules.length(); i++) {
                JSONObject r = routeRules.getJSONObject(i);
                if ("route".equals(r.optString("action")) && r.has("domain_suffix")) {
                    assertEquals(mode + ": bypass suffixes must not override outbound routing",
                            false, containsString(r.getJSONArray("domain_suffix"), "wechat.com"));
                }
            }
        }
    }

    @Test
    public void routeFilterRejectRuleMergesBypassSuffixesAndWhitelistWithRuleSet() throws Exception {
        ProxyRules.DnsFilterOptions filter = new ProxyRules.DnsFilterOptions(
                true,
                java.util.Arrays.asList("allowed.example.com", "wechat.com", "https://sub.ok.test/path"),
                "/tmp/geosite-category-ads-all.srs");

        JSONObject root = new JSONObject(ProxyConfig.buildRuntimeConfigWithPool(
                SAMPLE_OUTBOUND, null, "Rule", "sec", null, 19090, filter));

        // Verify route-layer reject rule merges bypass suffixes + normalized whitelist without duplicates
        JSONObject routeReject = root.getJSONObject("route").getJSONArray("rules").getJSONObject(2);
        assertEquals("logical", routeReject.getString("type"));
        assertEquals("and", routeReject.getString("mode"));
        assertEquals("reject", routeReject.getString("action"));
        assertTrue(routeReject.getBoolean("no_drop"));

        JSONArray subRules = routeReject.getJSONArray("rules");
        JSONObject matchClause = subRules.getJSONObject(0);
        assertEquals("logical", matchClause.getString("type"));
        assertEquals("or", matchClause.getString("mode"));
        assertEquals(2, matchClause.getJSONArray("rules").length());

        JSONObject invertClause = subRules.getJSONObject(1);
        assertTrue(invertClause.getBoolean("invert"));
        JSONArray exempted = invertClause.getJSONArray("domain_suffix");
        assertTrue(containsString(exempted, "weixin.qq.com"));
        assertTrue(containsString(exempted, "allowed.example.com"));
        assertTrue(containsString(exempted, "sub.ok.test"));
        assertEquals("duplicate wechat.com should appear only once", 1, countOccurrences(exempted, "wechat.com"));

        // Verify DNS-layer reject rule still uses whitelist inversion and sits after DIRECT_DNS_BYPASS_SUFFIXES
        JSONArray dnsRules = root.getJSONObject("dns").getJSONArray("rules");
        JSONObject dnsBypass = dnsRules.getJSONObject(1);
        assertEquals("direct-dns", dnsBypass.getString("server"));
        assertTrue(containsString(dnsBypass.getJSONArray("domain_suffix"), "wechat.com"));

        JSONObject dnsReject = dnsRules.getJSONObject(2);
        assertEquals("reject", dnsReject.getString("action"));
        assertEquals("logical", dnsReject.getString("type"));
        assertEquals("and", dnsReject.getString("mode"));
        JSONObject dnsInvert = dnsReject.getJSONArray("rules").getJSONObject(1);
        assertTrue(dnsInvert.getBoolean("invert"));
        assertTrue(containsString(dnsInvert.getJSONArray("domain_suffix"), "allowed.example.com"));
    }

    private static boolean containsString(JSONArray arr, String expected) {
        if (arr == null) return false;
        for (int i = 0; i < arr.length(); i++) {
            if (expected.equals(arr.optString(i))) return true;
        }
        return false;
    }

    private static int countOccurrences(JSONArray arr, String expected) {
        int count = 0;
        for (int i = 0; i < arr.length(); i++) {
            if (expected.equals(arr.optString(i))) count++;
        }
        return count;
    }
}
