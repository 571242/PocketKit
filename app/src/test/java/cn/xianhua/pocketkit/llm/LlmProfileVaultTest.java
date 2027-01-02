package cn.xianhua.pocketkit.llm;

import cn.xianhua.pocketkit.vault.Pkv1Envelope;
import cn.xianhua.pocketkit.vault.Pkv1Header;
import cn.xianhua.pocketkit.vault.TotpConfig;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultSession;
import cn.xianhua.pocketkit.vault.VaultStore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class LlmProfileVaultTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void roundTripThroughDefaultVaultStoreForDirectoryWithZeroPlaintextOnDisk() throws Exception {
        File dir = tempFolder.newFolder("llm-roundtrip");
        VaultStore store = VaultLlmProfileStore.forDirectory(dir);
        char[] masterPassword = "MasterPassword-LLM-2026!".toCharArray();

        String openAiKey = "sk-proj-OpenAiSuperSecretKey9876543210";
        String anthropicKey = "sk-ant-api03-AnthropicSecretKey1234567890";
        String customHeaderSecret = "hdr-secret-value-xyz-999";

        LlmProfile openAi = LlmProfile.builder("OpenAI Primary")
                .id("llm-openai")
                .provider("openai")
                .baseUrl("https://api.openai.com/v1")
                .model("gpt-4.1")
                .apiKey(openAiKey)
                .organization("org-pocketkit")
                .timeoutMs(45_000)
                .extraHeader("X-Proxy-Token", customHeaderSecret)
                .notes("Primary coding endpoint")
                .build();

        LlmProfile anthropic = LlmProfile.builder("Claude Sonnet")
                .id("llm-claude")
                .provider("anthropic")
                .baseUrl("https://api.anthropic.com/v1")
                .model("claude-sonnet-4-20250514")
                .apiKey(anthropicKey)
                .apiVersion("2023-06-01")
                .timeoutMs(60_000)
                .build();

        byte[] rawAfterFirstSave;
        byte[] rawAfterSecondSave;
        try (VaultLlmProfileStore llmStore = VaultLlmProfileStore.createAndUnlock(store, masterPassword)) {
            LlmProfile saved1 = llmStore.saveProfile(openAi);
            assertEquals("llm-openai", saved1.getId());
            rawAfterFirstSave = Files.readAllBytes(store.getVaultFile().toPath());

            LlmProfile saved2 = llmStore.saveProfile(anthropic);
            assertEquals("llm-claude", saved2.getId());
            rawAfterSecondSave = Files.readAllBytes(store.getVaultFile().toPath());
        }

        // Verify PKV1 default Argon2id parameters (64 MiB, 3 iterations, 1 lane), salt preservation, and fresh nonce.
        Pkv1Header header1 = Pkv1Envelope.inspectHeader(rawAfterFirstSave);
        Pkv1Header header2 = Pkv1Envelope.inspectHeader(rawAfterSecondSave);
        assertEquals(Pkv1Header.DEFAULT_MEMORY_KIB, header1.getMemoryKiB());
        assertEquals(Pkv1Header.DEFAULT_ITERATIONS, header1.getIterations());
        assertEquals(Pkv1Header.DEFAULT_PARALLELISM, header1.getParallelism());
        assertEquals(Pkv1Header.DEFAULT_MEMORY_KIB, header2.getMemoryKiB());
        assertEquals(Pkv1Header.DEFAULT_ITERATIONS, header2.getIterations());
        assertEquals(Pkv1Header.DEFAULT_PARALLELISM, header2.getParallelism());
        assertArrayEquals("Consecutive session save must preserve the 32-byte salt",
                header1.getSalt(), header2.getSalt());
        assertFalse("Consecutive save must use a fresh 12-byte nonce",
                Arrays.equals(header1.getNonce(), header2.getNonce()));

        // Verify zero plaintext leakage on disk.
        String rawLatin = new String(rawAfterSecondSave, StandardCharsets.ISO_8859_1);
        assertFalse(rawLatin.contains(openAiKey));
        assertFalse(rawLatin.contains(anthropicKey));
        assertFalse(rawLatin.contains(customHeaderSecret));
        assertFalse(rawLatin.contains("api.openai.com"));
        assertFalse(rawLatin.contains("api.anthropic.com"));

        // Re-unlock from disk and verify lossless round-trip.
        try (VaultLlmProfileStore reopened = VaultLlmProfileStore.unlock(store, masterPassword)) {
            List<LlmProfile> profiles = reopened.listProfiles();
            assertEquals(2, profiles.size());

            LlmProfile restoredOpenAi = reopened.findProfileById("llm-openai");
            assertNotNull(restoredOpenAi);
            assertEquals("OpenAI Primary", restoredOpenAi.getName());
            assertEquals("openai", restoredOpenAi.getProvider());
            assertEquals("https://api.openai.com/v1", restoredOpenAi.getBaseUrl());
            assertEquals("gpt-4.1", restoredOpenAi.getModel());
            assertEquals(openAiKey, restoredOpenAi.getApiKey());
            assertEquals("org-pocketkit", restoredOpenAi.getOrganization());
            assertEquals(45_000, restoredOpenAi.getTimeoutMs());
            assertEquals(customHeaderSecret, restoredOpenAi.getExtraHeaders().get("X-Proxy-Token"));
            assertEquals("Primary coding endpoint", restoredOpenAi.getNotes());

            LlmProfile restoredAnthropic = reopened.findProfileById("llm-claude");
            assertNotNull(restoredAnthropic);
            assertEquals("anthropic", restoredAnthropic.getProvider());
            assertEquals(anthropicKey, restoredAnthropic.getApiKey());
            assertEquals("2023-06-01", restoredAnthropic.getApiVersion());
            assertEquals(60_000, restoredAnthropic.getTimeoutMs());
        } finally {
            VaultKeyDerivation.wipe(masterPassword);
        }
    }

    @Test
    public void coexistsWithExistingVaultEntriesAndMergesAcrossEncryptedBackups() throws Exception {
        File deviceADir = tempFolder.newFolder("backup-device-a");
        File deviceBDir = tempFolder.newFolder("backup-device-b");
        VaultStore storeA = VaultStore.forDirectory(deviceADir);
        VaultStore storeB = VaultStore.forDirectory(deviceBDir);
        char[] password = "UnifiedBackupMasterPassword#2026".toCharArray();

        VaultEntry credential = VaultEntry.newCredential("GitHub")
                .id("cred-github")
                .username("owner")
                .password("ghp_ExistingCredentialSecret")
                .url("https://github.com")
                .createdAtEpochMs(1700000000000L)
                .updatedAtEpochMs(1700000001000L)
                .build();
        VaultEntry secureNote = VaultEntry.newSecureNote("Recovery Codes")
                .id("note-recovery")
                .notes("CODE-1111-2222")
                .createdAtEpochMs(1700000002000L)
                .updatedAtEpochMs(1700000003000L)
                .build();
        VaultEntry totpEntry = VaultEntry.newTotp("Cloudflare", "ops@example.com",
                        TotpConfig.ofDefault("JBSWY3DPEHPK3PXP"))
                .id("totp-cf")
                .createdAtEpochMs(1700000004000L)
                .updatedAtEpochMs(1700000005000L)
                .build();

        LlmProfile llmOnA = LlmProfile.builder("OpenAI Shared")
                .id("llm-shared")
                .provider("openai")
                .baseUrl("https://api.openai.com/v1")
                .model("gpt-4o-mini")
                .apiKey("sk-shared-key-v1-111111")
                .createdAtEpochMs(1700000006000L)
                .updatedAtEpochMs(1700000007000L)
                .revision(1L)
                .build();

        try (VaultSession sessionA = VaultSession.createAndUnlock(
                storeA,
                VaultDocument.of(Arrays.asList(credential, secureNote, totpEntry)),
                password)) {
            VaultLlmProfileStore llmStoreA = VaultLlmProfileStore.open(sessionA);
            llmStoreA.saveProfile(llmOnA);

            // Regular credential, note, and TOTP must not be misclassified as LLM profiles.
            assertEquals(1, llmStoreA.listProfiles().size());
            assertEquals(4, sessionA.getDocument().getActiveEntries().size());
            assertEquals(1, sessionA.getDocument().listAuthenticatorItems().size());
            assertFalse(LlmProfileMapper.isLlmProfileEntry(credential));
            assertFalse(LlmProfileMapper.isLlmProfileEntry(secureNote));
            assertFalse(LlmProfileMapper.isLlmProfileEntry(totpEntry));
        }

        // Export encrypted backup from Device A and import into Device B.
        byte[] backupFromA = storeA.exportBackupBytes(password);
        String backupRaw = new String(backupFromA, StandardCharsets.ISO_8859_1);
        assertFalse(backupRaw.contains("sk-shared-key-v1-111111"));
        assertFalse(backupRaw.contains("ghp_ExistingCredentialSecret"));
        storeB.importBackupBytes(backupFromA, password);

        // Concurrently: Device B updates llm-shared (newer timestamp) and adds llm-local-b;
        // Device A adds llm-local-a.
        try (VaultLlmProfileStore llmStoreB = VaultLlmProfileStore.unlock(storeB, password)) {
            LlmProfile updatedOnB = llmStoreB.findProfileById("llm-shared").toBuilder()
                    .model("gpt-4.1")
                    .apiKey("sk-shared-key-v2-222222")
                    .updatedAtEpochMs(1700000020000L)
                    .revision(2L)
                    .build();
            llmStoreB.saveProfile(updatedOnB);

            llmStoreB.saveProfile(LlmProfile.builder("DeepSeek")
                    .id("llm-deepseek")
                    .provider("openai_compatible")
                    .baseUrl("https://api.deepseek.com/v1")
                    .model("deepseek-chat")
                    .apiKey("sk-deepseek-secret-333333")
                    .createdAtEpochMs(1700000021000L)
                    .updatedAtEpochMs(1700000022000L)
                    .build());
        }

        try (VaultLlmProfileStore llmStoreA = VaultLlmProfileStore.unlock(storeA, password)) {
            llmStoreA.saveProfile(LlmProfile.builder("Local Ollama")
                    .id("llm-ollama")
                    .provider("openai_compatible")
                    .baseUrl("http://127.0.0.1:11434/v1")
                    .model("qwen2.5-coder")
                    .apiKey("sk-local-ollama-444444")
                    .createdAtEpochMs(1700000010000L)
                    .updatedAtEpochMs(1700000011000L)
                    .build());
        }

        // Merge Device B backup into Device A using VaultStore.importAndMergeBackupBytes().
        byte[] backupFromB = storeB.exportBackupBytes(password);
        VaultDocument merged = storeA.importAndMergeBackupBytes(backupFromB, password);
        assertEquals(VaultDocument.SCHEMA_VERSION, merged.getSchemaVersion());
        assertEquals(6, merged.getActiveEntries().size());
        assertEquals(1, merged.listAuthenticatorItems().size());

        try (VaultSession mergedSession = VaultSession.unlock(storeA, password)) {
            VaultLlmProfileStore mergedLlm = VaultLlmProfileStore.open(mergedSession);
            assertEquals(3, mergedLlm.listProfiles().size());

            LlmProfile mergedShared = mergedLlm.findProfileById("llm-shared");
            assertNotNull(mergedShared);
            assertEquals("gpt-4.1", mergedShared.getModel());
            assertEquals("sk-shared-key-v2-222222", mergedShared.getApiKey());
            assertNotNull(mergedLlm.findProfileById("llm-deepseek"));
            assertNotNull(mergedLlm.findProfileById("llm-ollama"));

            // Existing non-LLM entries remain readable and intact.
            VaultDocument doc = mergedSession.getDocument();
            assertTrue(doc.getEntries().stream().anyMatch(e -> "cred-github".equals(e.getId()) && !e.isDeleted()));
            assertTrue(doc.getEntries().stream().anyMatch(e -> "note-recovery".equals(e.getId()) && !e.isDeleted()));
            assertTrue(doc.getEntries().stream().anyMatch(e -> "totp-cf".equals(e.getId()) && !e.isDeleted()));
        } finally {
            VaultKeyDerivation.wipe(password);
        }
    }

    @Test
    public void lockClearsDecryptedProfilesAndBlocksReadsUntilUnlockedAgain() throws Exception {
        File dir = tempFolder.newFolder("llm-lock");
        VaultStore store = VaultStore.forDirectory(dir);
        char[] password = "LockZeroizeMasterPassword!2026".toCharArray();

        VaultSession session = VaultSession.createAndUnlock(store, VaultDocument.createEmpty(), password);
        VaultLlmProfileStore llmStore = VaultLlmProfileStore.open(session);

        LlmProfile saved = llmStore.saveProfile(LlmProfile.builder("Prod LLM")
                .id("llm-prod")
                .provider("openai")
                .baseUrl("https://api.openai.com/v1")
                .model("gpt-4.1")
                .apiKey("sk-prod-lock-secret-555555")
                .extraHeader("X-Secret-Header", "secret-hdr-555")
                .build());

        LlmProfile loaded = llmStore.findProfileById("llm-prod");
        assertNotNull(loaded);
        assertEquals("sk-prod-lock-secret-555555", loaded.getApiKey());
        assertFalse(loaded.isWiped());
        char[] loadedKeyBuf = loaded.internalApiKeyBufferForTest();
        char[] savedKeyBuf = saved.internalApiKeyBufferForTest();

        // Locking VaultSession directly must zeroize decrypted LlmProfile buffers and block reads.
        session.lock();
        assertTrue(session.isLocked());
        assertTrue(llmStore.isLocked());
        assertTrue(loaded.isWiped());
        assertTrue(saved.isWiped());
        assertEquals("", loaded.getApiKey());
        assertArrayEquals(new char[0], loaded.copyApiKeyChars());
        assertTrue(loaded.getExtraHeaders().isEmpty());
        for (char c : loadedKeyBuf) {
            assertEquals("Loaded profile API key char[] must be zeroized on lock()", '\0', c);
        }
        for (char c : savedKeyBuf) {
            assertEquals("Saved profile API key char[] must be zeroized on lock()", '\0', c);
        }

        try {
            llmStore.listProfiles();
            fail("Locked session must reject profile reads");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }

        try {
            llmStore.findProfileById("llm-prod");
            fail("Locked session must reject profile lookup");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }

        try {
            llmStore.saveProfile(LlmProfile.builder("Blocked").apiKey("sk-blocked-1234").build());
            fail("Locked session must reject profile writes");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }

        // Unlocking again with the master password restores access.
        try (VaultLlmProfileStore unlockedAgain = VaultLlmProfileStore.unlock(store, password)) {
            LlmProfile reloaded = unlockedAgain.findProfileById("llm-prod");
            assertNotNull(reloaded);
            assertEquals("sk-prod-lock-secret-555555", reloaded.getApiKey());
        } finally {
            VaultKeyDerivation.wipe(password);
        }
    }

    @Test
    public void ephemeralProfileCannotBePersistedAndNonLlmEntriesCannotBeOverwritten() throws Exception {
        File dir = tempFolder.newFolder("llm-guards");
        VaultStore store = VaultStore.forDirectory(dir);
        char[] password = "GuardTestPassword#2026".toCharArray();

        char[] tempKey = "sk-ephemeral-session-only-9999".toCharArray();
        LlmProfile ephemeral = LlmProfile.ephemeral("https://api.openai.com/v1", "gpt-4o-mini", tempKey);
        VaultKeyDerivation.wipe(tempKey);
        assertTrue(ephemeral.isEphemeral());
        assertEquals("sk-ephemeral-session-only-9999", ephemeral.getApiKey());

        VaultEntry existingCred = VaultEntry.newCredential("Bank")
                .id("shared-id-1")
                .username("alice")
                .password("BankSecret!1")
                .build();

        try (VaultSession session = VaultSession.createAndUnlock(
                store, VaultDocument.of(Arrays.asList(existingCred)), password)) {
            VaultLlmProfileStore llmStore = VaultLlmProfileStore.open(session);

            // Ephemeral profile must be rejected before writing to the vault.
            try {
                llmStore.saveProfile(ephemeral);
                fail("Ephemeral LLM profile must not be persisted");
            } catch (VaultException ex) {
                assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
            }

            // Colliding with a non-LLM VaultEntry ID must fail closed.
            try {
                llmStore.saveProfile(LlmProfile.builder("Collision")
                        .id("shared-id-1")
                        .apiKey("sk-collision-123456")
                        .build());
                fail("Saving over a non-LLM entry ID must be rejected");
            } catch (VaultException ex) {
                assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
            }

            try {
                llmStore.deleteProfile("shared-id-1", System.currentTimeMillis());
                fail("Deleting a non-LLM entry ID through LLM store must be rejected");
            } catch (VaultException ex) {
                assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
            }

            // Soft-delete an LLM profile and verify it is excluded from active list.
            llmStore.saveProfile(LlmProfile.builder("Temp Saved")
                    .id("llm-to-delete")
                    .apiKey("sk-delete-me-123456")
                    .build());
            assertNotNull(llmStore.findProfileById("llm-to-delete"));
            llmStore.deleteProfile("llm-to-delete", System.currentTimeMillis() + 1000L);
            assertNull(llmStore.findProfileById("llm-to-delete"));
            assertTrue(llmStore.listProfiles().isEmpty());
            assertEquals(1, llmStore.listAllProfilesIncludingDeleted().size());
        } finally {
            ephemeral.wipeSecret();
            VaultKeyDerivation.wipe(password);
        }
    }

    @Test
    public void toStringNeverEmitsApiKeysOrSecretHeaders() throws Exception {
        String apiKey = "sk-proj-NeverEmitThisKey1234567890";
        String headerSecret = "Bearer secret-header-token-0000";
        String privateNote = "PrivateBillingAccountNote999";

        LlmProfile.Builder builder = LlmProfile.builder("Redaction Test")
                .id("llm-redact-1")
                .provider("openai")
                .baseUrl("https://api.openai.com/v1")
                .model("gpt-4.1")
                .apiKey(apiKey)
                .extraHeader("Authorization", headerSecret)
                .notes(privateNote);

        LlmProfile profile = builder.build();
        VaultEntry entry = LlmProfileMapper.toVaultEntry(profile);

        String builderStr = builder.toString();
        String profileStr = profile.toString();
        String entryStr = entry.toString();

        assertFalse(builderStr.contains(apiKey));
        assertFalse(builderStr.contains(headerSecret));
        assertFalse(builderStr.contains(privateNote));
        assertTrue(builderStr.contains("redacted=true"));

        assertFalse(profileStr.contains(apiKey));
        assertFalse(profileStr.contains(headerSecret));
        assertFalse(profileStr.contains(privateNote));
        assertTrue(profileStr.contains("redacted=true"));

        assertFalse(entryStr.contains(apiKey));
        assertFalse(entryStr.contains(headerSecret));
        assertFalse(entryStr.contains(privateNote));
        assertTrue(entryStr.contains("redacted=true"));
    }
}
