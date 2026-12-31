package cn.xianhua.pocketkit.vault.totp;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class Base32CodecTest {

    @Test
    public void rfc4648Section10VectorsDecodeAndEncode() {
        assertVector("f", "MY======", "MY");
        assertVector("fo", "MZXQ====", "MZXQ");
        assertVector("foo", "MZXW6===", "MZXW6");
        assertVector("foob", "MZXW6YQ=", "MZXW6YQ");
        assertVector("fooba", "MZXW6YTB", "MZXW6YTB");
        assertVector("foobar", "MZXW6YTBOI======", "MZXW6YTBOI");
    }

    @Test
    public void decodeNormalizesCaseStripsWhitespaceAndHyphensAndOptionalPadding() {
        byte[] expected = "foobar".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(expected, Base32Codec.decode("mzxw6ytboi"));
        assertArrayEquals(expected, Base32Codec.decode("  mzxw-6ytb-oi  "));
        assertArrayEquals(expected, Base32Codec.decode("MZXW 6YTB OI==" + "==" + "=="));
        assertArrayEquals(expected, Base32Codec.decode("\tmzxw\n6ytb\roi\n"));
        assertArrayEquals(expected, Base32Codec.decode("mZxW-6yTb-Oi====" + "=="));
    }

    @Test
    public void decodeRejectsNullEmptyAndWhitespaceOnly() {
        assertDecodeFails(null);
        assertDecodeFails("");
        assertDecodeFails("   \t\n  ");
        assertDecodeFails("----");
        assertDecodeFails("========");
    }

    @Test
    public void decodeRejectsInvalidCharactersWithoutLeakingSecret() {
        String[] invalidSecrets = {
                "JBSWY3DP0HPK3PXP", // '0' invalid in RFC 4648 Base32
                "JBSWY3DP1HPK3PXP", // '1' invalid
                "JBSWY3DP8HPK3PXP", // '8' invalid
                "JBSWY3DP9HPK3PXP", // '9' invalid
                "JBSWY3DP!HPK3PXP", // punctuation invalid
                "JBSWY3DP中文PK3PXP" // non-ASCII invalid
        };
        for (String bad : invalidSecrets) {
            try {
                Base32Codec.decode(bad);
                fail("Expected IllegalArgumentException for invalid Base32 secret");
            } catch (IllegalArgumentException ex) {
                assertFalse("Exception message must not leak secret", ex.getMessage().contains(bad));
                assertFalse("Exception message must not leak secret prefix", ex.getMessage().contains("JBSWY3DP"));
            }
        }
    }

    @Test
    public void decodeRejectsInvalidLengths() {
        // Remainder 1, 3, 6 mod 8 cannot represent valid octets
        assertDecodeFails("A");
        assertDecodeFails("AAA");
        assertDecodeFails("AAAAAA");
        assertDecodeFails("MZXW6YTBA");
        assertDecodeFails("MZXW6YTBAAA");
        assertDecodeFails("MZXW6YTBAAAAAA");
    }

    @Test
    public void decodeRejectsMalformedPadding() {
        assertDecodeFails("MY=");          // wrong pad count (needs 6)
        assertDecodeFails("MY=====");      // wrong pad count (needs 6)
        assertDecodeFails("MY=======");    // too much padding
        assertDecodeFails("MZXW6YTB=");    // padding when remainder is 0
        assertDecodeFails("MY==MY==");     // data after padding
        assertDecodeFails("=MZXW6YTB");    // leading padding
    }

    @Test
    public void decodeRejectsNonZeroTrailingBits() {
        // 2 chars -> 2 unused trailing bits. 'Y' = 24 (11000) ok, 'Z' = 25 (11001) non-zero
        assertArrayEquals("f".getBytes(StandardCharsets.US_ASCII), Base32Codec.decode("MY"));
        assertDecodeFails("MZ");
        assertDecodeFails("MZ======");

        // 4 chars -> 4 unused trailing bits. 'Q' = 16 (10000) ok, 'R' = 17 (10001) non-zero
        assertArrayEquals("fo".getBytes(StandardCharsets.US_ASCII), Base32Codec.decode("MZXQ"));
        assertDecodeFails("MZXR");
        assertDecodeFails("MZXR====");

        // 5 chars -> 1 unused trailing bit. '6' = 30 (11110) ok, '7' = 31 (11111) non-zero
        assertArrayEquals("foo".getBytes(StandardCharsets.US_ASCII), Base32Codec.decode("MZXW6"));
        assertDecodeFails("MZXW7");
        assertDecodeFails("MZXW7===");

        // 7 chars -> 3 unused trailing bits. 'Q' = 16 (10000) ok, 'R' = 17 (10001) non-zero
        assertArrayEquals("foob".getBytes(StandardCharsets.US_ASCII), Base32Codec.decode("MZXW6YQ"));
        assertDecodeFails("MZXW6YR");
        assertDecodeFails("MZXW6YR=");
    }

    @Test
    public void wipeClearsByteAndCharArraysAndHandlesNull() {
        byte[] secretBytes = "secret-bytes".getBytes(StandardCharsets.UTF_8);
        Base32Codec.wipe(secretBytes);
        for (byte b : secretBytes) {
            assertEquals(0, b);
        }

        char[] secretChars = "JBSWY3DPEHPK3PXP".toCharArray();
        Base32Codec.wipe(secretChars);
        for (char c : secretChars) {
            assertEquals('\0', c);
        }

        Base32Codec.wipe((byte[]) null);
        Base32Codec.wipe((char[]) null);
    }

    private static void assertVector(String ascii, String paddedBase32, String unpaddedBase32) {
        byte[] expected = ascii.getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(expected, Base32Codec.decode(paddedBase32));
        assertArrayEquals(expected, Base32Codec.decode(unpaddedBase32));
        assertEquals(paddedBase32, Base32Codec.encode(expected, true));
        assertEquals(unpaddedBase32, Base32Codec.encode(expected, false));
    }

    private static void assertDecodeFails(String input) {
        try {
            Base32Codec.decode(input);
            fail("Expected IllegalArgumentException for input");
        } catch (IllegalArgumentException expected) {
            if (input != null && input.length() >= 4) {
                assertFalse("Exception message must not leak input", expected.getMessage().contains(input));
            }
        }
    }
}
