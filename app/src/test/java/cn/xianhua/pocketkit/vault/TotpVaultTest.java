package cn.xianhua.pocketkit.vault;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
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

    @Test
    public void unlockMigratesLegacyTotpCustomFieldEntriesAndIsIdempotentOnSecondUnlock() throws Exception {
        File dir = tempFolder.newFolder("legacy-totp-migration");
        File vaultFile = new File(dir, VaultStore.DEFAULT_FILE_NAME);
        VaultFileBackend delegate = VaultFileBackend.jvmAtomic(vaultFile);
        AtomicInteger writeCount = new AtomicInteger(0);
        VaultFileBackend countingBackend = new VaultFileBackend() {
            @Override
            public File targetFile() {
                return delegate.targetFile();
            }

            @Override
            public boolean exists() {
                return delegate.exists();
            }

            @Override
            public byte[] read() throws IOException {
                return delegate.read();
            }

            @Override
            public void write(byte[] data) throws IOException {
                writeCount.incrementAndGet();
                delegate.write(data);
            }

            @Override
            public void delete() throws IOException {
                delegate.delete();
            }
        };
        VaultStore store = new VaultStore(
                countingBackend,
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);

        char[] password = "LegacyMigrationPassword!2026".toCharArray();
        VaultEntry legacyTotp = VaultEntry.newCredential("GitHub Legacy")
                .id("legacy-totp-id-1")
                .username("alice@example.com")
                .category("totp")
                .customField("totp_secret", RFC6238_SHA1_SECRET)
                .customField("totp_issuer", "GitHub")
                .customField("totp_digits", "6")
                .customField("totp_period", "30")
                .customField("totp_algorithm", "SHA1")
                .customField("env", "prod")
                .createdAtEpochMs(1_600_000_000_000L)
                .updatedAtEpochMs(1_600_000_001_000L)
                .revision(2L)
                .build();
        VaultEntry regularCred = VaultEntry.newCredential("Email")
                .id("cred-regular-1")
                .username("bob@example.com")
                .password("RegularPass!1")
                .category("Personal")
                .build();

        VaultDocument created = store.create(VaultDocument.of(Arrays.asList(legacyTotp, regularCred)), password);
        assertEquals(1, writeCount.get());
        assertTrue("Legacy custom-field entry is invisible to listAuthenticatorItems before migration",
                created.listAuthenticatorItems().isEmpty());

        // First unlock detects legacy entry, upgrades to Type.TOTP, and persists atomically.
        VaultDocument unlockedOnce = store.unlock(password);
        assertEquals("First unlock with legacy entry must persist upgraded document once", 2, writeCount.get());
        assertTrue("Document revision must advance on migration", unlockedOnce.getRevision() > created.getRevision());

        VaultEntry migrated = unlockedOnce.getEntries().get(0);
        assertEquals("legacy-totp-id-1", migrated.getId());
        assertEquals(VaultEntry.Type.TOTP, migrated.getType());
        assertEquals(1_600_000_000_000L, migrated.getCreatedAtEpochMs());
        assertEquals(3L, migrated.getRevision());
        assertTrue(migrated.hasTotp());
        assertEquals("GitHub", migrated.getIssuer());
        assertEquals("alice@example.com", migrated.getAccount());
        assertEquals("prod", migrated.getCustomFields().get("env"));
        assertFalse(migrated.getCustomFields().containsKey("totp_secret"));

        List<VaultAuthenticatorItem> items = unlockedOnce.listAuthenticatorItems();
        assertEquals(1, items.size());
        assertEquals("legacy-totp-id-1", items.get(0).getEntryId());
        assertEquals("287082", items.get(0).generateCode(59L));

        // Regular credential remains untouched.
        assertEquals(regularCred, unlockedOnce.getEntries().get(1));

        // Second unlock performs zero disk writes and leaves revision & bytes untouched.
        byte[] bytesAfterMigration = Files.readAllBytes(vaultFile.toPath());
        VaultDocument unlockedTwice = store.unlock(password);
        assertEquals("Second unlock of migrated vault must perform zero disk writes", 2, writeCount.get());
        assertEquals(unlockedOnce.getRevision(), unlockedTwice.getRevision());
        assertArrayEquals(bytesAfterMigration, Files.readAllBytes(vaultFile.toPath()));
        assertSame(unlockedTwice, unlockedTwice.normalizeLegacyTotpEntries());
    }

    @Test
    public void unlockCanonicalOnlyVaultPerformsZeroDiskWritesAndKeepsRevision() throws Exception {
        File dir = tempFolder.newFolder("canonical-only-unlock");
        File vaultFile = new File(dir, VaultStore.DEFAULT_FILE_NAME);
        VaultFileBackend delegate = VaultFileBackend.jvmAtomic(vaultFile);
        AtomicInteger writeCount = new AtomicInteger(0);
        VaultFileBackend countingBackend = new VaultFileBackend() {
            @Override
            public File targetFile() {
                return delegate.targetFile();
            }

            @Override
            public boolean exists() {
                return delegate.exists();
            }

            @Override
            public byte[] read() throws IOException {
                return delegate.read();
            }

            @Override
            public void write(byte[] data) throws IOException {
                writeCount.incrementAndGet();
                delegate.write(data);
            }

            @Override
            public void delete() throws IOException {
                delegate.delete();
            }
        };
        VaultStore store = new VaultStore(
                countingBackend,
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);

        char[] password = "CanonicalOnlyPassword!2026".toCharArray();
        VaultEntry canonicalTotp = VaultEntry.newTotp("GitLab", "dev@example.com", TotpConfig.ofDefault(RFC6238_SHA1_SECRET))
                .id("canonical-totp-1")
                .build();
        VaultDocument created = store.create(VaultDocument.of(Arrays.asList(canonicalTotp)), password);
        assertEquals(1, writeCount.get());
        byte[] bytesAfterCreate = Files.readAllBytes(vaultFile.toPath());

        VaultDocument unlocked = store.unlock(password);
        assertEquals("Unlocking canonical-only vault must perform zero disk writes", 1, writeCount.get());
        assertEquals(created.getRevision(), unlocked.getRevision());
        assertArrayEquals(bytesAfterCreate, Files.readAllBytes(vaultFile.toPath()));
    }

    @Test
    public void withAddedTotpEntryAndWithRemovedTotpSafelyHandlesStandaloneAndCredential2fa() throws Exception {
        TotpConfig totpA = TotpConfig.ofDefault(RFC6238_SHA1_SECRET);
        TotpConfig totpB = new TotpConfig(RFC6238_SHA256_SECRET, TotpConfig.Algorithm.SHA256, 8, 30);

        VaultEntry credentialWith2fa = VaultEntry.newCredential("Cloudflare")
                .id("cred-2fa-1")
                .username("ops@example.com")
                .password("SuperSecretPass!99")
                .totp(totpB)
                .revision(1L)
                .build();

        VaultDocument doc = VaultDocument.of(Arrays.asList(credentialWith2fa))
                .withAddedTotpEntry("GitHub", "alice@example.com", totpA);
        assertEquals(2, doc.listAuthenticatorItems().size());
        String standaloneId = doc.getEntries().get(1).getId();
        assertEquals(VaultEntry.Type.TOTP, doc.getEntries().get(1).getType());

        // Removing TOTP from credential detaches only totp and preserves username & password.
        long detachTime = 1_700_000_000_000L;
        VaultDocument afterDetach = doc.withRemovedTotp("cred-2fa-1", detachTime);
        VaultEntry updatedCred = afterDetach.getEntries().get(0);
        assertFalse(updatedCred.isDeleted());
        assertFalse(updatedCred.hasTotp());
        assertNull(updatedCred.getTotp());
        assertEquals("ops@example.com", updatedCred.getUsername());
        assertEquals("SuperSecretPass!99", updatedCred.getPassword());
        assertEquals(2L, updatedCred.getRevision());
        assertEquals(detachTime, updatedCred.getUpdatedAtEpochMs());
        assertEquals(1, afterDetach.listAuthenticatorItems().size());

        // Removing standalone TOTP marks it deleted with incremented revision.
        long deleteTime = 1_700_000_005_000L;
        VaultDocument afterDelete = afterDetach.withRemovedTotp(standaloneId, deleteTime);
        VaultEntry deletedStandalone = afterDelete.getEntries().get(1);
        assertTrue(deletedStandalone.isDeleted());
        assertEquals(2L, deletedStandalone.getRevision());
        assertEquals(deleteTime, deletedStandalone.getUpdatedAtEpochMs());
        assertTrue(afterDelete.listAuthenticatorItems().isEmpty());
    }

    @Test
    public void authenticatorItemCategoryPropagationAndCredentialTotpUpdate() throws Exception {
        TotpConfig totpA = TotpConfig.ofDefault(RFC6238_SHA1_SECRET);
        TotpConfig totpB = new TotpConfig(RFC6238_SHA256_SECRET, TotpConfig.Algorithm.SHA256, 8, 30);

        // 5-arg constructor defaults category to empty string; 6-arg constructor preserves category.
        VaultAuthenticatorItem fiveArg = new VaultAuthenticatorItem(
                "id-1", VaultEntry.Type.TOTP, "GitHub", "alice", totpA);
        VaultAuthenticatorItem sixArg = new VaultAuthenticatorItem(
                "id-1", VaultEntry.Type.TOTP, "GitHub", "alice", totpA, "开发");
        assertEquals("", fiveArg.getCategory());
        assertEquals("开发", sixArg.getCategory());

        // Updating a credential-attached TOTP preserves username, password, and custom fields.
        VaultEntry credWith2fa = VaultEntry.newCredential("Cloudflare")
                .id("cred-2fa-edit")
                .username("ops@example.com")
                .password("KeepMyPass!42")
                .category("基础设施")
                .customField("region", "global")
                .totp(totpA)
                .createdAtEpochMs(1_600_000_000_000L)
                .revision(2L)
                .build();
        VaultDocument doc = VaultDocument.of(Arrays.asList(credWith2fa));
        assertEquals("基础设施", doc.listAuthenticatorItems().get(0).getCategory());

        VaultDocument updated = doc.withUpdatedTotpEntry(
                "cred-2fa-edit",
                "Cloudflare Zero Trust",
                "ops-new@example.com",
                "云安全",
                "updated 2fa",
                totpB,
                1_700_000_000_000L);
        VaultEntry editedCred = updated.findEntryById("cred-2fa-edit");
        assertEquals("ops@example.com", editedCred.getUsername());
        assertEquals("KeepMyPass!42", editedCred.getPassword());
        assertEquals("global", editedCred.getCustomFields().get("region"));
        assertEquals(1_600_000_000_000L, editedCred.getCreatedAtEpochMs());
        assertEquals(3L, editedCred.getRevision());
        assertEquals("云安全", editedCred.getCategory());
        assertEquals("Cloudflare Zero Trust", editedCred.getIssuer());
        assertEquals("ops-new@example.com", editedCred.getAccount());
        assertEquals(totpB, editedCred.getTotp());
        assertEquals("云安全", updated.listAuthenticatorItems().get(0).getCategory());

        // Unknown ID returns same document instance unchanged.
        assertSame(updated, updated.withUpdatedTotpEntry(
                "missing-id", "X", "Y", "Z", "", totpA, 1_700_000_001_000L));
    }
}
