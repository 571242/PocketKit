package cn.xianhua.pocketkit.vault;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TotpVaultTest {

    // RFC 6238 Appendix B test secrets in Base32:
    // "12345678901234567890" (20 bytes)
    private static final String RFC6238_SHA1_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    // "12345678901234567890123456789012" (32 bytes)
    private static final String RFC6238_SHA256_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA====";
    // "1234567890123456789012345678901234567890123456789012345678901234" (64 bytes)
    private static final String RFC6238_SHA512_SECRET =
            "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNA=";

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private VaultStore newFastStore(File dir) {
        return new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    @Test
    public void rfc6238AppendixBTestVectors() throws Exception {
        TotpConfig sha1 = new TotpConfig(RFC6238_SHA1_SECRET, TotpConfig.Algorithm.SHA1, 8, 30);
        TotpConfig sha256 = new TotpConfig(RFC6238_SHA256_SECRET, TotpConfig.Algorithm.SHA256, 8, 30);
        TotpConfig sha512 = new TotpConfig(RFC6238_SHA512_SECRET, TotpConfig.Algorithm.SHA512, 8, 30);

        assertEquals("94287082", TotpGenerator.generateCode(sha1, 59L));
        assertEquals("46119246", TotpGenerator.generateCode(sha256, 59L));
        assertEquals("90693936", TotpGenerator.generateCode(sha512, 59L));

        assertEquals("07081804", TotpGenerator.generateCode(sha1, 1111111109L));
        assertEquals("68084774", TotpGenerator.generateCode(sha256, 1111111109L));
        assertEquals("25091201", TotpGenerator.generateCode(sha512, 1111111109L));

        assertEquals("89005924", TotpGenerator.generateCode(sha1, 1234567890L));
        assertEquals("91819424", TotpGenerator.generateCode(sha256, 1234567890L));
        assertEquals("93441116", TotpGenerator.generateCode(sha512, 1234567890L));

        assertEquals(1, TotpGenerator.remainingSeconds(sha1, 59L));
        assertEquals(30, TotpGenerator.remainingSeconds(sha1, 60L));
    }

    @Test
    public void totpConfigNormalizationValidationAndRedaction() throws Exception {
        TotpConfig normalized = new TotpConfig(" jbsw-y3dp ehpk 3pxp ", TotpConfig.Algorithm.SHA1, 6, 30);
        assertEquals("JBSWY3DPEHPK3PXP", normalized.getSecret());
        assertFalse(normalized.toString().contains("JBSWY3DPEHPK3PXP"));

        try {
            TotpConfig.ofDefault("INVALID!SECRET!");
            fail("Expected invalid Base32 secret to be rejected");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
        }

        try {
            new TotpConfig("JBSWY3DPEHPK3PXP", TotpConfig.Algorithm.SHA1, 7, 30);
            fail("Expected unsupported digits=7 to be rejected");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
        }

        try {
            new TotpConfig("JBSWY3DPEHPK3PXP", TotpConfig.Algorithm.SHA1, 6, 0);
            fail("Expected period=0 to be rejected");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
        }
    }

    @Test
    public void standaloneTotpAndPasswordAttachedTotpRoundTripInUnifiedPkv1Vault() throws Exception {
        TotpConfig standaloneConfig = new TotpConfig(RFC6238_SHA1_SECRET, TotpConfig.Algorithm.SHA1, 6, 30);
        VaultEntry standaloneTotp = VaultEntry.newTotp("GitHub", "alice@example.com", standaloneConfig)
                .id("totp-1")
                .createdAtEpochMs(1700000000000L)
                .updatedAtEpochMs(1700000005000L)
                .build();

        TotpConfig attachedConfig = new TotpConfig(RFC6238_SHA256_SECRET, TotpConfig.Algorithm.SHA256, 8, 30);
        VaultEntry loginWithTotp = VaultEntry.newCredential("Cloudflare")
                .id("cred-1")
                .username("ops@example.com")
                .password("CfSuperSecret!2026")
                .url("https://dash.cloudflare.com")
                .totp(attachedConfig)
                .createdAtEpochMs(1700000010000L)
                .updatedAtEpochMs(1700000015000L)
                .build();

        VaultEntry deletedTotp = VaultEntry.newTotp("OldService", "old@example.com", TotpConfig.ofDefault("JBSWY3DPEHPK3PXP"))
                .id("totp-deleted")
                .deleted(true)
                .createdAtEpochMs(1700000020000L)
                .updatedAtEpochMs(1700000025000L)
                .build();

        VaultDocument doc = VaultDocument.of(Arrays.asList(standaloneTotp, loginWithTotp, deletedTotp));

        // Verify exact JSON schema for standalone type="totp" and password-attached totp sub-object.
        byte[] jsonBytes = doc.toJsonBytes();
        JSONObject root = new JSONObject(new String(jsonBytes, StandardCharsets.UTF_8));
        JSONArray entries = root.getJSONArray("entries");
        JSONObject totpJson = entries.getJSONObject(0);
        assertEquals("totp-1", totpJson.getString("id"));
        assertEquals("totp", totpJson.getString("type"));
        assertEquals("GitHub", totpJson.getString("issuer"));
        assertEquals("alice@example.com", totpJson.getString("account"));
        assertEquals(RFC6238_SHA1_SECRET, totpJson.getString("secret"));
        assertEquals("SHA1", totpJson.getString("algorithm"));
        assertEquals(6, totpJson.getInt("digits"));
        assertEquals(30, totpJson.getInt("period"));
        assertEquals(1700000000000L, totpJson.getLong("createdAt"));
        assertEquals(1700000005000L, totpJson.getLong("updatedAt"));
        assertFalse(totpJson.getBoolean("deleted"));

        JSONObject credJson = entries.getJSONObject(1);
        assertEquals("credential", credJson.getString("type"));
        assertNotNull(credJson.optJSONObject("totp"));
        assertEquals("SHA256", credJson.getJSONObject("totp").getString("algorithm"));
        assertEquals(8, credJson.getJSONObject("totp").getInt("digits"));

        // Encrypt into a PKV1 vault on Device A, export encrypted backup, import on Device B.
        File deviceADir = tempFolder.newFolder("totp-device-a");
        File deviceBDir = tempFolder.newFolder("totp-device-b");
        File backupFile = new File(tempFolder.newFolder("totp-backup"), "vault.pkv1");
        char[] masterPassword = "UnifiedVaultMasterPassword!2026".toCharArray();

        VaultStore storeA = newFastStore(deviceADir);
        VaultDocument createdA = storeA.create(doc, masterPassword);

        // Verify zero plaintext leakage in encrypted file on disk.
        byte[] encryptedOnDisk = Files.readAllBytes(storeA.getVaultFile().toPath());
        String rawText = new String(encryptedOnDisk, StandardCharsets.ISO_8859_1);
        assertFalse(rawText.contains(RFC6238_SHA1_SECRET));
        assertFalse(rawText.contains("CfSuperSecret!2026"));

        storeA.exportBackup(masterPassword, backupFile);
        VaultStore storeB = newFastStore(deviceBDir);
        VaultDocument importedB = storeB.importBackup(backupFile, masterPassword);
        assertEquals(createdA, importedB);

        // Unified authenticator view lists both standalone type="totp" and password-attached totp, excluding deleted.
        List<VaultAuthenticatorItem> authItems = importedB.listAuthenticatorItems();
        assertEquals(2, authItems.size());
        assertEquals("totp-1", authItems.get(0).getEntryId());
        assertTrue(authItems.get(0).isStandaloneTotp());
        assertEquals("GitHub", authItems.get(0).getIssuer());
        assertEquals("alice@example.com", authItems.get(0).getAccount());
        assertEquals("287082", authItems.get(0).generateCode(59L));

        assertEquals("cred-1", authItems.get(1).getEntryId());
        assertFalse(authItems.get(1).isStandaloneTotp());
        assertEquals("Cloudflare", authItems.get(1).getIssuer());
        assertEquals("ops@example.com", authItems.get(1).getAccount());
        assertEquals("46119246", authItems.get(1).generateCode(59L));

        // Verify toString() never leaks secrets.
        assertFalse(standaloneTotp.toString().contains(RFC6238_SHA1_SECRET));
        assertFalse(loginWithTotp.toString().contains("CfSuperSecret!2026"));
        assertFalse(loginWithTotp.toString().contains(RFC6238_SHA256_SECRET));
        assertFalse(authItems.get(0).toString().contains(RFC6238_SHA1_SECRET));
    }

    @Test
    public void vaultSessionZeroizesMasterPasswordOnLock() throws Exception {
        File dir = tempFolder.newFolder("session-zeroize");
        VaultStore store = newFastStore(dir);
        char[] callerPassword = "SessionZeroizePassword#123".toCharArray();

        VaultEntry totpEntry = VaultEntry.newTotp("GitLab", "dev@example.com", TotpConfig.ofDefault("JBSWY3DPEHPK3PXP"))
                .build();
        VaultSession session = VaultSession.createAndUnlock(store, VaultDocument.of(Arrays.asList(totpEntry)), callerPassword);
        // Caller can wipe its own array immediately after creating session.
        VaultKeyDerivation.wipe(callerPassword);

        char[] heldBuffer = session.internalPasswordBufferForTest();
        assertNotNull(heldBuffer);
        assertFalse(session.isLocked());
        assertEquals(1, session.getDocument().listAuthenticatorItems().size());

        session.lock();
        assertTrue(session.isLocked());
        for (char c : heldBuffer) {
            assertEquals("Held password buffer must be zeroized on lock()", '\0', c);
        }

        try {
            session.getDocument();
            fail("Locked session must reject document access");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }
    }

    @Test
    public void safExportFileNameAlwaysEnforcesEncryptedPkv1Extension() {
        assertEquals("pocketkit-vault.pkv1", VaultSafTransfer.normalizeExportFileName(null));
        assertEquals("pocketkit-vault.pkv1", VaultSafTransfer.normalizeExportFileName("   "));
        assertEquals("my-backup.pkv1", VaultSafTransfer.normalizeExportFileName("my-backup"));
        assertEquals("my-backup.pkv1", VaultSafTransfer.normalizeExportFileName("my-backup.pkv1"));
        assertEquals("backup.json.pkv1", VaultSafTransfer.normalizeExportFileName("backup.json"));
        assertFalse(VaultSafTransfer.normalizeExportFileName("../evil/vault").contains("/"));
        assertFalse(VaultSafTransfer.normalizeExportFileName("../evil/vault").contains(".."));
    }
}
