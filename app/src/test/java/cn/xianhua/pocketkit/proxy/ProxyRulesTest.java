package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link ProxyRules} whitelist normalization, fallback simulation,
 * legacy JSON schema validation, and SHA-256 helpers.
 */
public final class ProxyRulesTest {

    @Test
    public void normalizeWhitelistStripsSchemesPathsWildcardsAndDeduplicates() {
        List<String> normalized = ProxyRules.normalizeWhitelist(
                "https://WWW.Google-Analytics.com:443/collect?v=1#frag\n"
                        + "*.cnzz.com, .doubleclick.net.; sub.example.org；bad host! , singlelabel , -bad.com , a..b.com , www.google-analytics.com");

        assertEquals(
                Arrays.asList("www.google-analytics.com", "cnzz.com", "doubleclick.net", "sub.example.org"),
                normalized);
    }

    @Test
    public void normalizeWhitelistHandlesNullAndBlank() {
        assertTrue(ProxyRules.normalizeWhitelist(null).isEmpty());
        assertTrue(ProxyRules.normalizeWhitelist("   \n\t,; ").isEmpty());
    }

    @Test
    public void dnsFilterOptionsNormalizesWhitelistAndRuleSetPath() {
        ProxyRules.DnsFilterOptions opts = new ProxyRules.DnsFilterOptions(
                true,
                Arrays.asList("https://Ads.Example.com/path", "*.ads.example.com", "invalid"),
                "  /tmp/geosite-category-ads-all.srs  ");

        assertTrue(opts.enabled);
        assertEquals(Collections.singletonList("ads.example.com"), opts.whitelist);
        assertTrue(opts.hasRuleSet());
        assertEquals("/tmp/geosite-category-ads-all.srs", opts.blockRuleSetPath);

        assertFalse(ProxyRules.DnsFilterOptions.DISABLED.enabled);
        assertFalse(ProxyRules.DnsFilterOptions.DISABLED.hasRuleSet());
        assertTrue(ProxyRules.DnsFilterOptions.DISABLED.whitelist.isEmpty());
    }

    @Test
    public void fallbackRulesSimulateDirectGlobalAndRuleModes() {
        ProxyRules fallback = ProxyRules.fallback();
        assertFalse(fallback.hasBinaryRuleSets());
        assertFalse(fallback.isEmpty());
        assertTrue(fallback.entryCount() > 0);

        // Rule mode: .cn suffix -> direct
        ProxyRules.Decision cn = ProxyRules.simulate(fallback, "https://www.baidu.cn/index.html", "Rule");
        assertEquals("direct", cn.outbound);
        assertEquals("direct-dns", cn.dns);
        assertFalse(cn.proxied());

        // Rule mode: private IP literal -> direct
        ProxyRules.Decision lan = ProxyRules.simulate(fallback, "192.168.1.10", "Rule");
        assertEquals("direct", lan.outbound);
        assertTrue(lan.ipLiteral);
        assertEquals("", lan.dns);

        // Rule mode: non-CN domain with public non-CN IP -> proxy
        ProxyRules.Decision overseas = ProxyRules.simulate(fallback, "example.com", "Rule", "93.184.216.34");
        assertEquals("proxy", overseas.outbound);
        assertTrue(overseas.proxied());

        // Global mode: .cn domain still proxied, private IP still direct
        ProxyRules.Decision globalCn = ProxyRules.simulate(fallback, "www.baidu.cn", "Global");
        assertEquals("proxy", globalCn.outbound);
        ProxyRules.Decision globalLan = ProxyRules.simulate(fallback, "10.0.0.5", "Global");
        assertEquals("direct", globalLan.outbound);

        // Direct mode: everything direct
        ProxyRules.Decision directForeign = ProxyRules.simulate(fallback, "example.com", "Direct");
        assertEquals("direct", directForeign.outbound);
        assertEquals("direct-dns", directForeign.dns);
    }

    @Test
    public void parseValidatesSchemaAndAppliesSpecificityPrecedence() throws Exception {
        String json = "{"
                + "\"schemaVersion\":1,"
                + "\"rules\":{"
                + "  \"direct\":{\"domain\":[\"cn.example.com\"],\"domain_suffix\":[\".example.com\"],\"ip_cidr\":[\"114.114.114.0/24\"]},"
                + "  \"proxy\":{\"domain\":[\"api.example.com\"],\"domain_suffix\":[\".sub.example.com\"]}"
                + "}}";
        ProxyRules rules = ProxyRules.parse(json);

        assertEquals("direct", ProxyRules.simulate(rules, "cn.example.com", "Rule").outbound);
        assertEquals("proxy", ProxyRules.simulate(rules, "api.example.com", "Rule").outbound);
        assertEquals("proxy", ProxyRules.simulate(rules, "a.sub.example.com", "Rule").outbound);
        assertEquals("direct", ProxyRules.simulate(rules, "other.example.com", "Rule").outbound);
        assertEquals("direct", ProxyRules.simulate(rules, "114.114.114.114", "Rule").outbound);
    }

    @Test(expected = IOException.class)
    public void parseRejectsUnknownTopLevelField() throws Exception {
        ProxyRules.parse("{\"schemaVersion\":1,\"extra\":true,\"rules\":{\"direct\":{},\"proxy\":{}}}");
    }

    @Test(expected = IOException.class)
    public void parseRejectsInvalidCidr() throws Exception {
        ProxyRules.parse("{\"schemaVersion\":1,\"rules\":{\"direct\":{\"ip_cidr\":[\"999.0.0.1/33\"]},\"proxy\":{}}}");
    }

    @Test
    public void sha256HelpersValidateFormatAndAgreement() {
        String hash = ProxyRules.sha256Hex("pocketkit".getBytes(StandardCharsets.UTF_8));
        assertTrue(ProxyRules.isSha256Hex(hash));
        assertFalse(ProxyRules.isSha256Hex(hash.toUpperCase()));
        assertFalse(ProxyRules.isSha256Hex("short"));
        assertTrue(ProxyRules.versionsAgree(hash, hash));
        assertTrue(ProxyRules.versionsAgree("", hash));
        assertFalse(ProxyRules.versionsAgree(hash, "0".repeat(64)));
    }
}
