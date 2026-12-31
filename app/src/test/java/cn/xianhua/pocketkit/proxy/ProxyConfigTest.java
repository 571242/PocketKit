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
}
