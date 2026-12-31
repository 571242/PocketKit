package cn.xianhua.pocketkit.totp;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * Verifies RFC 6238 TOTP vectors, Base32 decoding, and {@code otpauth://totp/...} URI parsing.
 */
public class TotpGeneratorTest {

    // RFC 6238 Appendix B test secrets.
    private static final byte[] RFC_SECRET_SHA1 =
            "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RFC_SECRET_SHA256 =
            "12345678901234567890123456789012".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RFC_SECRET_SHA512 =
            "1234567890123456789012345678901234567890123456789012345678901234"
                    .getBytes(StandardCharsets.US_ASCII);

    @Test
    public void rfc6238Sha1VectorsMatch() {
        assertEquals("94287082", TotpGenerator.generate(RFC_SECRET_SHA1, 59L, 30, 8, TotpGenerator.Algorithm.SHA1));
        assertEquals("07081804", TotpGenerator.generate(RFC_SECRET_SHA1, 1111111109L, 30, 8, TotpGenerator.Algorithm.SHA1));
        assertEquals("14050471", TotpGenerator.generate(RFC_SECRET_SHA1, 1111111111L, 30, 8, TotpGenerator.Algorithm.SHA1));
        assertEquals("89005924", TotpGenerator.generate(RFC_SECRET_SHA1, 1234567890L, 30, 8, TotpGenerator.Algorithm.SHA1));
        assertEquals("69279037", TotpGenerator.generate(RFC_SECRET_SHA1, 2000000000L, 30, 8, TotpGenerator.Algorithm.SHA1));
        // 6-digit truncation matches last 6 digits of 8-digit vector
        assertEquals("287082", TotpGenerator.generate(RFC_SECRET_SHA1, 59L, 30, 6, TotpGenerator.Algorithm.SHA1));
    }

    @Test
    public void rfc6238Sha256AndSha512VectorsMatch() {
        assertEquals("46119246", TotpGenerator.generate(RFC_SECRET_SHA256, 59L, 30, 8, TotpGenerator.Algorithm.SHA256));
        assertEquals("68084774", TotpGenerator.generate(RFC_SECRET_SHA256, 1111111109L, 30, 8, TotpGenerator.Algorithm.SHA256));
        assertEquals("90693936", TotpGenerator.generate(RFC_SECRET_SHA512, 59L, 30, 8, TotpGenerator.Algorithm.SHA512));
        assertEquals("25091201", TotpGenerator.generate(RFC_SECRET_SHA512, 1111111109L, 30, 8, TotpGenerator.Algorithm.SHA512));
    }

    @Test
    public void base32DecodingHandlesCaseSpacesHyphensAndPadding() {
        byte[] decoded = TotpGenerator.decodeBase32("gezd-gnbv gy3t qojq====");
        assertArrayEquals("1234567890".getBytes(StandardCharsets.US_ASCII), decoded);
    }

    @Test
    public void base32RejectsInvalidCharacters() {
        try {
            TotpGenerator.decodeBase32("INVALID0189!");
            fail("Expected IllegalArgumentException for invalid Base32 characters");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void parseOtpAuthUriExtractsIssuerAccountAndParameters() {
        TotpGenerator.ParsedUri parsed = TotpGenerator.parseOtpAuthUri(
                "otpauth://totp/GitHub:alice%40example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=GitHub&algorithm=SHA256&digits=8&period=60");
        assertEquals("GitHub", parsed.getIssuer());
        assertEquals("alice@example.com", parsed.getAccountName());
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", parsed.getBase32Secret());
        assertEquals(TotpGenerator.Algorithm.SHA256, parsed.getAlgorithm());
        assertEquals(8, parsed.getDigits());
        assertEquals(60, parsed.getPeriodSeconds());
    }

    @Test
    public void parseOtpAuthUriPreservesLiteralPlusAndDecodesUtf8InLabel() {
        TotpGenerator.ParsedUri plusEmail = TotpGenerator.parseOtpAuthUri(
                "otpauth://totp/GitHub:alice+work@example.com?secret=GEZDGNBVGY3TQOJQ&issuer=GitHub");
        assertEquals("GitHub", plusEmail.getIssuer());
        assertEquals("alice+work@example.com", plusEmail.getAccountName());

        TotpGenerator.ParsedUri utf8AndPlus = TotpGenerator.parseOtpAuthUri(
                "otpauth://totp/My%20Corp:%E5%BC%A0%E4%B8%89+ops%40example.com?secret=GEZDGNBVGY3TQOJQ&issuer=My+Corp");
        assertEquals("My Corp", utf8AndPlus.getIssuer());
        assertEquals("\u5f20\u4e09+ops@example.com", utf8AndPlus.getAccountName());
    }

    @Test
    public void parseOtpAuthUriRejectsMalformedPercentEncoding() {
        try {
            TotpGenerator.parseOtpAuthUri("otpauth://totp/GitHub:alice%2?secret=GEZDGNBVGY3TQOJQ");
            fail("Expected malformed percent escape to be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            TotpGenerator.parseOtpAuthUri("otpauth://totp/GitHub:alice%ZZ@example.com?secret=GEZDGNBVGY3TQOJQ");
            fail("Expected invalid hex percent escape to be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void parseOtpAuthUriRejectsHotpAndMissingSecret() {
        try {
            TotpGenerator.parseOtpAuthUri("otpauth://hotp/Test:user?secret=GEZDGNBVGY3TQOJQ");
            fail("Expected HOTP URI to be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            TotpGenerator.parseOtpAuthUri("otpauth://totp/Test:user?issuer=Test");
            fail("Expected missing secret to be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void parseOtpAuthUriPreservesLiteralPlusAndDecodesUtf8PercentEncoding() {
        TotpGenerator.ParsedUri parsed = TotpGenerator.parseOtpAuthUri(
                "otpauth://totp/My%20Corp%20%E4%B8%AD%E6%96%87:alice+work%40example.com"
                        + "?secret=GEZDGNBVGY3TQOJQ&issuer=My%20Corp%20%E4%B8%AD%E6%96%87");
        assertEquals("My Corp 中文", parsed.getIssuer());
        assertEquals("alice+work@example.com", parsed.getAccountName());

        TotpGenerator.ParsedUri plusIssuer = TotpGenerator.parseOtpAuthUri(
                "otpauth://totp/C%2B%2B+Lab:dev+ops@example.com?secret=GEZDGNBVGY3TQOJQ");
        assertEquals("C+++Lab", plusIssuer.getIssuer());
        assertEquals("dev+ops@example.com", plusIssuer.getAccountName());

        TotpGenerator.ParsedUri fromQuery = TotpGenerator.parseOtpAuthUri(
                "otpauth://totp/Acme%20Inc:alice+ops%2B1%40example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Acme%2BInc");
        assertEquals("Acme+Inc", fromQuery.getIssuer());
        assertEquals("alice+ops+1@example.com", fromQuery.getAccountName());
    }

    @Test
    public void urlDecodeRejectsMalformedPercentSequences() {
        String[] malformed = {"abc%", "abc%2", "abc%ZZ", "%G0", "otpauth://totp/Test:bad%2G?secret=GEZDGNBVGY3TQOJQ"};
        for (String input : malformed) {
            try {
                TotpGenerator.urlDecode(input);
                fail("Expected IllegalArgumentException for malformed percent sequence: " + input);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
        try {
            TotpGenerator.parseOtpAuthUri("otpauth://totp/Test:bad%ZZ?secret=GEZDGNBVGY3TQOJQ");
            fail("Expected IllegalArgumentException for malformed otpauth URI");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void remainingSecondsCalculatesWindowCountdown() {
        assertEquals(30, TotpGenerator.remainingSeconds(0L, 30));
        assertEquals(1, TotpGenerator.remainingSeconds(29L, 30));
        assertEquals(30, TotpGenerator.remainingSeconds(30L, 30));
        assertEquals(15, TotpGenerator.remainingSeconds(45L, 30));
    }
}
