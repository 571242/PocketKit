package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.OtpAuthUriParser;
import cn.xianhua.pocketkit.vault.totp.TotpAlgorithm;
import cn.xianhua.pocketkit.vault.totp.TotpSpec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pure JVM tests for RFC 6238 TOTP generation, Base32 decoding, otpauth:// URI parsing,
 * VaultEntry TOTP serialization/redaction, and VaultSession filtering + memory wiping.
 */
public class TotpEngineTest {

    // RFC 6238 Appendix B ASCII test secrets
    private static final byte[] RFC_SHA1_KEY =
            "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RFC_SHA256_KEY =
            "12345678901234567890123456789012".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RFC_SHA512_KEY =
            "1234567890123456789012345678901234567890123456789012345678901234"
                    .getBytes(StandardCharsets.US_ASCII);

    @Test
    public void rfc6238TestVectorsMatchExactly() {
        // T = 59s
        assertEquals("94287082", TotpEngine.generateCodeFromKey(RFC_SHA1_KEY, 59_000L, 30, 8, TotpEngine.Algorithm.SHA1));
        assertEquals("46119246", TotpEngine.generateCodeFromKey(RFC_SHA256_KEY, 59_000L, 30, 8, TotpEngine.Algorithm.SHA256));
        assertEquals("90693936", TotpEngine.generateCodeFromKey(RFC_SHA512_KEY, 59_000L, 30, 8, TotpEngine.Algorithm.SHA512));

        // T = 1111111109s
        assertEquals("07081804", TotpEngine.generateCodeFromKey(RFC_SHA1_KEY, 1_111_111_109_000L, 30, 8, TotpEngine.Algorithm.SHA1));
        assertEquals("68084774", TotpEngine.generateCodeFromKey(RFC_SHA256_KEY, 1_111_111_109_000L, 30, 8, TotpEngine.Algorithm.SHA256));
        assertEquals("25091201", TotpEngine.generateCodeFromKey(RFC_SHA512_KEY, 1_111_111_109_000L, 30, 8, TotpEngine.Algorithm.SHA512));

        // T = 1234567890s (both 8-digit and 6-digit)
        assertEquals("89005924", TotpEngine.generateCodeFromKey(RFC_SHA1_KEY, 1_234_567_890_000L, 30, 8, TotpEngine.Algorithm.SHA1));
        assertEquals("005924", TotpEngine.generateCodeFromKey(RFC_SHA1_KEY, 1_234_567_890_000L, 30, 6, TotpEngine.Algorithm.SHA1));
    }

    @Test
    public void base32DecodingAndFormattingHandleSpacesAndCase() {
        // "12345678901234567890" in Base32 is GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ
        String messy = " gezd-gnbv gy3t qojq gezd gnbv gy3t qojq==== ";
        assertEquals("94287082", TotpEngine.generateCode(messy, 59_000L, 30, 8, TotpEngine.Algorithm.SHA1));
        assertEquals("287082", TotpEngine.generateCode(messy, 59_000L, 30, 6, TotpEngine.Algorithm.SHA1));

        assertEquals("123 456", TotpEngine.formatGrouped("123456"));
        assertEquals("1234 5678", TotpEngine.formatGrouped("12345678"));
    }

    @Test
    public void periodBoundaryAndCountdownMathAreAccurate() {
        assertEquals(0L, TotpEngine.timeStep(29_999L, 30));
        assertEquals(1L, TotpEngine.timeStep(30_000L, 30));
        assertEquals(30, TotpEngine.remainingSeconds(30_000L, 30));
        assertEquals(1, TotpEngine.remainingSeconds(29_500L, 30));
        assertEquals(1.0f, TotpEngine.remainingFraction(30_000L, 30), 0.001f);
        assertEquals(0.5f, TotpEngine.remainingFraction(45_000L, 30), 0.001f);
    }

    @Test
    public void otpauthUriParserExtractsFieldsAndRejectsInvalidUris() {
        TotpSpec spec = OtpAuthUriParser.parse(
                "otpauth://totp/GitHub:alice%40example.com?secret=jbsw-y3dp-ehpk-3pxp&issuer=GitHub&algorithm=SHA256&digits=8&period=60");
        assertEquals("GitHub", spec.getIssuer());
        assertEquals("alice@example.com", spec.getAccountName());
        byte[] secretBytes = spec.getSecret();
        try {
            assertEquals("JBSWY3DPEHPK3PXP", Base32Codec.encode(secretBytes, false));
        } finally {
            Base32Codec.wipe(secretBytes);
        }
        assertEquals(8, spec.getDigits());
        assertEquals(60, spec.getPeriodSeconds());
        assertEquals(TotpAlgorithm.SHA256, spec.getAlgorithm());

        // Fallback issuer from label prefix when query issuer is absent
        TotpSpec fallback = OtpAuthUriParser.parse(
                "otpauth://totp/Cloudflare%3Abob%40corp.io?secret=JBSWY3DPEHPK3PXP");
        assertEquals("Cloudflare", fallback.getIssuer());
        assertEquals("bob@corp.io", fallback.getAccountName());
        assertEquals(6, fallback.getDigits());
        assertEquals(30, fallback.getPeriodSeconds());
        assertEquals(TotpAlgorithm.SHA1, fallback.getAlgorithm());

        assertInvalidUri("https://example.com");
        assertInvalidUri("otpauth://hotp/Test:user?secret=JBSWY3DPEHPK3PXP");
        assertInvalidUri("otpauth://totp/Test:user?secret=NOT*BASE32");
        assertInvalidUri("otpauth://totp/Test:user?secret=JBSWY3DPEHPK3PXP&digits=7");
    }

    @Test
    public void vaultEntryTotpRoundTripAndRedaction() throws Exception {
        VaultEntry totp = VaultEntry.newTotp("GitHub")
                .username("alice@example.com")
                .totpSecret("JBSWY3DPEHPK3PXP")
                .totpDigits(8)
                .totpPeriodSeconds(60)
                .totpAlgorithm(TotpEngine.Algorithm.SHA256)
                .category("开发")
                .tags("2FA, 代码")
                .notes("主账号动态口令")
                .build();

        VaultDocument doc = VaultDocument.of(Arrays.asList(totp));
        byte[] json = doc.toJsonBytes();
        VaultDocument restored = VaultDocument.fromJsonBytes(json);

        assertEquals(1, restored.getEntries().size());
        VaultEntry restoredTotp = restored.getEntries().get(0);
        assertEquals(VaultEntry.Type.TOTP, restoredTotp.getType());
        assertEquals("GitHub", restoredTotp.getIssuer());
        assertEquals("alice@example.com", restoredTotp.getAccountName());
        assertEquals("JBSWY3DPEHPK3PXP", restoredTotp.getTotpSecret());
        assertEquals(8, restoredTotp.getTotpDigits());
        assertEquals(60, restoredTotp.getTotpPeriodSeconds());
        assertEquals(TotpEngine.Algorithm.SHA256, restoredTotp.getTotpAlgorithm());
        assertEquals("开发", restoredTotp.getCategory());
        assertEquals("2FA, 代码", restoredTotp.getTags());

        String summary = restoredTotp.toString();
        assertFalse(summary.contains("JBSWY3DPEHPK3PXP"));
        assertFalse(summary.contains("主账号动态口令"));
    }

    @Test
    public void vaultSessionFiltersSharedWorkspaceAndWipesOnLock() {
        VaultEntry cred = VaultEntry.newCredential("GitHub 登录")
                .username("alice@example.com")
                .password("Sup3rS3cret!")
                .category("开发")
                .tags("代码, 工作")
                .build();
        VaultEntry totp = VaultEntry.newTotp("GitHub")
                .username("alice@example.com")
                .totpSecret("JBSWY3DPEHPK3PXP")
                .category("开发")
                .tags("2FA, 工作")
                .build();
        VaultEntry bankTotp = VaultEntry.newTotp("招行")
                .username("6225****1234")
                .totpSecret("JBSWY3DPEHPK3PXP")
                .category("金融")
                .tags("银行")
                .build();

        List<VaultEntry> all = Arrays.asList(cred, totp, bankTotp);
        assertEquals(2, VaultWorkspaceSession.filterEntries(all, VaultWorkspaceSession.TabMode.TOTP, "", "").size());
        assertEquals(1, VaultWorkspaceSession.filterEntries(all, VaultWorkspaceSession.TabMode.CREDENTIALS, "", "").size());
        assertEquals(2, VaultWorkspaceSession.filterEntries(all, VaultWorkspaceSession.TabMode.ALL, "开发", "github").size());
        assertEquals(1, VaultWorkspaceSession.filterEntries(all, VaultWorkspaceSession.TabMode.TOTP, "开发", "2fa").size());
        assertEquals(Arrays.asList("开发", "金融"), VaultWorkspaceSession.collectCategories(all));
        assertEquals(2, VaultFilter.filter(all, VaultFilter.Scope.TOTP, "", "").size());
        assertEquals(1, VaultFilter.filter(all, VaultFilter.Scope.TOTP, "", "2fa").size());
        assertTrue(cn.xianhua.pocketkit.VaultActivity.supports("D06"));
        assertTrue(cn.xianhua.pocketkit.VaultActivity.supports("S02"));
        assertFalse(cn.xianhua.pocketkit.VaultActivity.limitation("S02").isEmpty());

        VaultWorkspaceSession session = new VaultWorkspaceSession();
        char[] pwd = "master-pass".toCharArray();
        session.open(VaultDocument.of(all), pwd);
        assertTrue(session.isUnlocked());
        char[] copied = session.copyMasterPassword();
        assertEquals("master-pass", new String(copied));
        VaultKeyDerivation.wipe(copied);

        session.lock();
        assertFalse(session.isUnlocked());
        assertNull(session.getDocument());
        assertNull(session.copyMasterPassword());
    }

    private static void assertInvalidUri(String uri) {
        try {
            OtpAuthUriParser.parse(uri);
            fail("Expected IllegalArgumentException for: " + uri);
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
