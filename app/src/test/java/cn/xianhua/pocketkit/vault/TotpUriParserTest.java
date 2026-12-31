package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class TotpUriParserTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void parsesStandardOtpAuthTotpUriWithDefaults() throws Exception {
        String uri = "otpauth://totp/GitHub:alice@example.com?secret=jbsw%20y3dp-ehpk3pxp==&issuer=GitHub";
        TotpEnrollmentData data = TotpUriParser.parseOtpAuthUri(uri);

        assertEquals("GitHub", data.getIssuer());
        assertEquals("alice@example.com", data.getAccountLabel());
        assertEquals("JBSWY3DPEHPK3PXP", data.getSecret());
        assertEquals(TotpAlgorithm.SHA1, data.getAlgorithm());
        assertEquals(6, data.getDigits());
        assertEquals(30, data.getPeriod());
        assertEquals("GitHub (alice@example.com)", data.getDisplayTitle());
    }

    @Test
    public void parsesCustomAlgorithmDigitsPeriodAndEncodedUtf8WithPlusSign() throws Exception {
        String uri = "otpauth://totp/%E9%93%B6%E8%A1%8C%20Vault:alice+work@example.com"
                + "?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
                + "&algorithm=SHA-256&digits=8&period=60";
        TotpEnrollmentData data = TotpUriParser.parseOtpAuthUri(uri);

        assertEquals("银行 Vault", data.getIssuer());
        assertEquals("alice+work@example.com", data.getAccountLabel());
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", data.getSecret());
        assertEquals(TotpAlgorithm.SHA256, data.getAlgorithm());
        assertEquals(8, data.getDigits());
        assertEquals(60, data.getPeriod());
    }

    @Test
    public void parsesSha512AndQueryIssuerFallbackWhenPathHasNoIssuer() throws Exception {
        String uri = "otpauth://totp/bob@corp.org?secret=MFRGGZDFMZTWQ2LK&issuer=Corp%20SSO&algorithm=sha512&digits=6&period=30";
        TotpEnrollmentData data = TotpUriParser.parseOtpAuthUri(uri);

        assertEquals("Corp SSO", data.getIssuer());
        assertEquals("bob@corp.org", data.getAccountLabel());
        assertEquals(TotpAlgorithm.SHA512, data.getAlgorithm());
    }

    @Test
    public void rejectsHotpAndNonOtpAuthPayloads() {
        assertParseError("otpauth://hotp/Example:user?secret=JBSWY3DPEHPK3PXP&counter=1",
                TotpParseException.ErrorKind.UNSUPPORTED_HOTP);
        assertParseError("https://example.com/login", TotpParseException.ErrorKind.NOT_OTPAUTH);
        assertParseError("WIFI:S:HomeNet;T:WPA;P:SecretPass;;", TotpParseException.ErrorKind.NOT_OTPAUTH);
        assertParseError("   ", TotpParseException.ErrorKind.EMPTY);
        assertParseError(null, TotpParseException.ErrorKind.EMPTY);
    }

    @Test
    public void rejectsInvalidSecretAlgorithmDigitsAndPeriod() {
        assertParseError("otpauth://totp/Test:user", TotpParseException.ErrorKind.INVALID_SECRET);
        assertParseError("otpauth://totp/Test:user?secret=INVALID_CHAR_0189", TotpParseException.ErrorKind.INVALID_SECRET);
        assertParseError("otpauth://totp/Test:user?secret=ABC", TotpParseException.ErrorKind.INVALID_SECRET);
        assertParseError("otpauth://totp/Test:user?secret=JBSWY3DPEHPK3PXP&algorithm=MD5",
                TotpParseException.ErrorKind.INVALID_ALGORITHM);
        assertParseError("otpauth://totp/Test:user?secret=JBSWY3DPEHPK3PXP&digits=7",
                TotpParseException.ErrorKind.INVALID_DIGITS);
        assertParseError("otpauth://totp/Test:user?secret=JBSWY3DPEHPK3PXP&digits=5",
                TotpParseException.ErrorKind.INVALID_DIGITS);
        assertParseError("otpauth://totp/Test:user?secret=JBSWY3DPEHPK3PXP&period=0",
                TotpParseException.ErrorKind.INVALID_PERIOD);
        assertParseError("otpauth://totp/Test:user?secret=JBSWY3DPEHPK3PXP&period=-30",
                TotpParseException.ErrorKind.INVALID_PERIOD);
        assertParseError("otpauth://totp/Test:user?secret=JBSWY3DPEHPK3PXP&period=999",
                TotpParseException.ErrorKind.INVALID_PERIOD);
    }

    @Test
    public void manualEntrySharesSameValidatorAsUriParser() throws Exception {
        TotpEnrollmentData manual = TotpUriParser.parseManualEntry(
                "Cloudflare",
                "ops@example.com",
                "jbsw y3dp-ehpk 3pxp==",
                "SHA256",
                "8",
                "45");
        assertEquals("Cloudflare", manual.getIssuer());
        assertEquals("ops@example.com", manual.getAccountLabel());
        assertEquals("JBSWY3DPEHPK3PXP", manual.getSecret());
        assertEquals(TotpAlgorithm.SHA256, manual.getAlgorithm());
        assertEquals(8, manual.getDigits());
        assertEquals(45, manual.getPeriod());

        try {
            TotpUriParser.parseManualEntry("Cloudflare", "ops@example.com", "NOT-BASE32-0189", "SHA1", "6", "30");
            fail("Expected invalid manual Base32 secret to be rejected");
        } catch (TotpParseException ex) {
            assertEquals(TotpParseException.ErrorKind.INVALID_SECRET, ex.getKind());
        }
    }

    @Test
    public void totpEntryRoundTripsThroughEncryptedVaultWithoutPlaintextLeakage() throws Exception {
        TotpEnrollmentData enrolled = TotpUriParser.parseOtpAuthUri(
                "otpauth://totp/GitHub:dev@example.com?secret=JBSWY3DPEHPK3PXP&issuer=GitHub&algorithm=SHA256&digits=8&period=30");
        assertFalse(enrolled.toString().contains("JBSWY3DPEHPK3PXP"));

        VaultEntry entry = enrolled.toVaultEntry();
        assertEquals(VaultEntry.Type.TOTP, entry.getType());
        assertFalse(entry.toString().contains("JBSWY3DPEHPK3PXP"));

        File dir = tempFolder.newFolder("totp-vault");
        VaultStore store = new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);

        char[] masterPassword = "VaultMasterPassword!2026".toCharArray();
        store.create(VaultDocument.of(Collections.singletonList(entry)), masterPassword);

        byte[] onDisk = Files.readAllBytes(store.getVaultFile().toPath());
        String rawLatin = new String(onDisk, StandardCharsets.ISO_8859_1);
        assertFalse("Encrypted vault must never leak TOTP secret in plaintext", rawLatin.contains("JBSWY3DPEHPK3PXP"));
        assertFalse("Encrypted vault must never leak account label in plaintext", rawLatin.contains("dev@example.com"));

        VaultDocument unlocked = store.unlock(masterPassword);
        assertEquals(1, unlocked.getEntries().size());
        TotpEnrollmentData restored = TotpEnrollmentData.fromVaultEntry(unlocked.getEntries().get(0));
        assertEquals(enrolled, restored);
        assertTrue(store.exists());
    }

    private static void assertParseError(String raw, TotpParseException.ErrorKind expectedKind) {
        try {
            TotpUriParser.parseOtpAuthUri(raw);
            fail("Expected TotpParseException(" + expectedKind + ") for input: " + raw);
        } catch (TotpParseException ex) {
            assertEquals(expectedKind, ex.getKind());
        }
    }
}
