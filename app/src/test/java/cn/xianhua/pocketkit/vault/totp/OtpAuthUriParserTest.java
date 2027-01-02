package cn.xianhua.pocketkit.vault.totp;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class OtpAuthUriParserTest {

    // Base32("12345678901234567890")
    private static final String RFC_SHA1_SECRET_B32 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    public void parsesMinimalUriWithStandardDefaults() {
        TotpSpec spec = OtpAuthUriParser.parse(
                "otpauth://totp/Example:alice@example.com?secret=" + RFC_SHA1_SECRET_B32);

        assertEquals("Example", spec.getIssuer());
        assertEquals("alice@example.com", spec.getAccountName());
        assertEquals(TotpAlgorithm.SHA1, spec.getAlgorithm());
        assertEquals(6, spec.getDigits());
        assertEquals(30, spec.getPeriodSeconds());
        assertArrayEquals("12345678901234567890".getBytes(StandardCharsets.US_ASCII), spec.getSecret());
        assertEquals("287082", TotpGenerator.generateCode(spec, 59L));
    }

    @Test
    public void parsesExplicitParametersCaseInsensitively() {
        TotpSpec spec = OtpAuthUriParser.parse(
                "OTPAUTH://TOTP/ACME%20Co:john+2fa@example.com"
                        + "?SECRET=" + RFC_SHA1_SECRET_B32.toLowerCase()
                        + "&ISSUER=ACME%20Co"
                        + "&ALGORITHM=sha256"
                        + "&DIGITS=8"
                        + "&PERIOD=60");

        assertEquals("ACME Co", spec.getIssuer());
        assertEquals("john+2fa@example.com", spec.getAccountName());
        assertEquals(TotpAlgorithm.SHA256, spec.getAlgorithm());
        assertEquals(8, spec.getDigits());
        assertEquals(60, spec.getPeriodSeconds());
    }

    @Test
    public void percentDecodesLabelsWithEncodedColonAndUnicode() {
        TotpSpec spec = OtpAuthUriParser.parse(
                "otpauth://totp/%E9%93%B6%E8%A1%8C%3A%20alice%2Bwork%40example.com"
                        + "?secret=" + RFC_SHA1_SECRET_B32
                        + "&algorithm=SHA512");

        assertEquals("银行", spec.getIssuer());
        assertEquals("alice+work@example.com", spec.getAccountName());
        assertEquals(TotpAlgorithm.SHA512, spec.getAlgorithm());
    }

    @Test
    public void resolvesIssuerFromPathQueryOrConflict() {
        // Query issuer only (no path prefix)
        TotpSpec queryOnly = OtpAuthUriParser.parse(
                "otpauth://totp/alice@example.com?secret=" + RFC_SHA1_SECRET_B32 + "&issuer=GitHub");
        assertEquals("GitHub", queryOnly.getIssuer());
        assertEquals("alice@example.com", queryOnly.getAccountName());

        // Neither path prefix nor query issuer
        TotpSpec neither = OtpAuthUriParser.parse(
                "otpauth://totp/alice@example.com?secret=" + RFC_SHA1_SECRET_B32);
        assertEquals("", neither.getIssuer());
        assertEquals("alice@example.com", neither.getAccountName());

        // Conflicting issuers -> explicit query parameter wins
        TotpSpec conflict = OtpAuthUriParser.parse(
                "otpauth://totp/LegacyName:alice@example.com?secret=" + RFC_SHA1_SECRET_B32 + "&issuer=CanonicalName");
        assertEquals("CanonicalName", conflict.getIssuer());
        assertEquals("alice@example.com", conflict.getAccountName());
    }

    @Test
    public void rejectsNonOtpAuthSchemesAndNonTotpHosts() {
        assertParseFails(null, null);
        assertParseFails("", null);
        assertParseFails("   ", null);
        assertParseFails("https://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32, RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth-migration://offline?data=abc", "abc");
        assertParseFails("otpauth://hotp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&counter=1", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://unknown/Example:alice?secret=" + RFC_SHA1_SECRET_B32, RFC_SHA1_SECRET_B32);
    }

    @Test
    public void rejectsMalformedSecretsAlgorithmsDigitsPeriodsAndSyntax() {
        // Missing / empty / malformed secrets
        assertParseFails("otpauth://totp/Example:alice", null);
        assertParseFails("otpauth://totp/Example:alice?issuer=Example", null);
        assertParseFails("otpauth://totp/Example:alice?secret=", null);
        assertParseFails("otpauth://totp/Example:alice?secret=INVALID0189SECRET", "INVALID0189SECRET");
        assertParseFails("otpauth://totp/Example:alice?secret=MZ", "MZ");

        // Unsupported algorithms
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&algorithm=MD5", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&algorithm=SHA384", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&algorithm=", RFC_SHA1_SECRET_B32);

        // Invalid digit counts
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&digits=4", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&digits=7", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&digits=abc", RFC_SHA1_SECRET_B32);

        // Non-positive, out-of-range, or malformed periods
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&period=0", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&period=-30", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&period=301", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&period=600", RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&period=thirty", RFC_SHA1_SECRET_B32);

        // Missing label / malformed percent encoding / duplicate critical params / fragment
        assertParseFails("otpauth://totp/?secret=" + RFC_SHA1_SECRET_B32, RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Issuer:?secret=" + RFC_SHA1_SECRET_B32, RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Bad%ZZLabel?secret=" + RFC_SHA1_SECRET_B32, RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&secret=" + RFC_SHA1_SECRET_B32, RFC_SHA1_SECRET_B32);
        assertParseFails("otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "#frag", RFC_SHA1_SECRET_B32);
    }

    @Test
    public void acceptsHyphenatedAndUnderscoredAlgorithmsAndBoundaryPeriods() {
        TotpSpec sha1 = OtpAuthUriParser.parse(
                "otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&algorithm=SHA-1&period=1");
        assertEquals(TotpAlgorithm.SHA1, sha1.getAlgorithm());
        assertEquals(1, sha1.getPeriodSeconds());

        TotpSpec sha256 = OtpAuthUriParser.parse(
                "otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&algorithm=SHA-256&period=300");
        assertEquals(TotpAlgorithm.SHA256, sha256.getAlgorithm());
        assertEquals(300, sha256.getPeriodSeconds());

        TotpSpec sha512 = OtpAuthUriParser.parse(
                "otpauth://totp/Example:alice?secret=" + RFC_SHA1_SECRET_B32 + "&algorithm=SHA-512");
        assertEquals(TotpAlgorithm.SHA512, sha512.getAlgorithm());

        assertEquals(TotpAlgorithm.SHA256, TotpAlgorithm.fromUriName("sha_256"));
        assertEquals(TotpAlgorithm.SHA512, TotpAlgorithm.fromUriName("sha-512"));

        byte[] raw = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        try {
            new TotpSpec("Example", "alice", raw, TotpAlgorithm.SHA1, 6, 301);
            fail("Expected IllegalArgumentException for period above MAX_PERIOD_SECONDS");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void totpSpecIsImmutableAndRedactsSecretsInToString() {
        byte[] raw = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        byte[] callerCopy = Arrays.copyOf(raw, raw.length);
        TotpSpec spec = new TotpSpec("PocketKit", "alice@example.com", callerCopy, TotpAlgorithm.SHA1, 6, 30);

        // Mutating caller array after construction must not affect spec
        Base32Codec.wipe(callerCopy);
        assertArrayEquals(raw, spec.getSecret());

        // Mutating returned array must not affect spec
        byte[] returned = spec.getSecret();
        Base32Codec.wipe(returned);
        assertArrayEquals(raw, spec.getSecret());

        String summary = spec.toString();
        assertFalse("toString must not leak raw ASCII secret", summary.contains("12345678901234567890"));
        assertFalse("toString must not leak Base32 secret", summary.contains(RFC_SHA1_SECRET_B32));
    }

    private static void assertParseFails(String uri, String secretToCheckForLeakage) {
        try {
            OtpAuthUriParser.parse(uri);
            fail("Expected IllegalArgumentException for malformed otpauth URI");
        } catch (IllegalArgumentException ex) {
            if (secretToCheckForLeakage != null && secretToCheckForLeakage.length() >= 4) {
                assertFalse("Exception message must not leak secret", ex.getMessage().contains(secretToCheckForLeakage));
            }
        }
    }
}
