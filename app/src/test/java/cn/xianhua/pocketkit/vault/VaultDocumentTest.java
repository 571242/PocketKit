package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class VaultDocumentTest {

    @Test
    public void structuredCredentialsAndSecureNotesRoundTripWithUnicodeAndCustomFields() throws Exception {
        VaultEntry cred = VaultEntry.newCredential("银行账户 · Bank 🏦")
                .username("alice_中文@example.com")
                .password("P@ssw0rd!🔑测试\nline2")
                .url("https://bank.example.com/login?lang=zh-CN")
                .category("金融 / Finance")
                .notes("主密码提示：不要泄露给任何人\nLine 2 — مرحبا")
                .customField("PIN码", "8848")
                .customField("安全问题 ❓", "第一只宠物 🐱")
                .revision(3L)
                .build();

        VaultEntry note = VaultEntry.newSecureNote("SSH 恢复备忘 🔐")
                .category("基础设施")
                .notes("Host: 10.0.0.1\nFingerprint: SHA256:abc123\n日本語テスト")
                .customField("机房", "东京-A")
                .revision(2L)
                .build();

        VaultDocument original = VaultDocument.of(Arrays.asList(cred, note)).withRevision(7L, 1735689600000L);
        byte[] jsonBytes = original.toJsonBytes();
        VaultDocument restored = VaultDocument.fromJsonBytes(jsonBytes);

        assertEquals(original, restored);
        assertEquals(VaultDocument.SCHEMA_VERSION, restored.getSchemaVersion());
        assertEquals(7L, restored.getRevision());
        assertEquals(2, restored.getEntries().size());

        VaultEntry restoredCred = restored.getEntries().get(0);
        assertEquals(VaultEntry.Type.CREDENTIAL, restoredCred.getType());
        assertEquals("银行账户 · Bank 🏦", restoredCred.getTitle());
        assertEquals("alice_中文@example.com", restoredCred.getUsername());
        assertEquals("P@ssw0rd!🔑测试\nline2", restoredCred.getPassword());
        assertEquals("8848", restoredCred.getCustomFields().get("PIN码"));
        assertEquals("第一只宠物 🐱", restoredCred.getCustomFields().get("安全问题 ❓"));

        VaultEntry restoredNote = restored.getEntries().get(1);
        assertEquals(VaultEntry.Type.SECURE_NOTE, restoredNote.getType());
        assertEquals("SSH 恢复备忘 🔐", restoredNote.getTitle());
        assertEquals("东京-A", restoredNote.getCustomFields().get("机房"));
    }

    @Test
    public void toStringNeverLeaksSecrets() {
        VaultEntry entry = VaultEntry.newCredential("Prod DB")
                .username("admin")
                .password("UltraSecretDbPassword!777")
                .notes("PrivateRecoveryNote!888")
                .customField("api_token", "tok_live_secret_999")
                .build();
        VaultDocument doc = VaultDocument.of(Arrays.asList(entry));

        String entryStr = entry.toString();
        String docStr = doc.toString();
        assertFalse(entryStr.contains("UltraSecretDbPassword!777"));
        assertFalse(entryStr.contains("PrivateRecoveryNote!888"));
        assertFalse(entryStr.contains("tok_live_secret_999"));
        assertFalse(docStr.contains("UltraSecretDbPassword!777"));
    }

    @Test
    public void totpEntryCreationWithCategoryAndUpdatePreserveMetadataAndIncrementRevision() throws Exception {
        TotpConfig initialTotp = TotpConfig.ofDefault("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        VaultDocument doc = VaultDocument.createEmpty()
                .withAddedTotpEntry("GitHub", "alice@example.com", "开发", initialTotp);

        VaultEntry added = doc.getEntries().get(0);
        assertEquals(VaultEntry.Type.TOTP, added.getType());
        assertEquals("开发", added.getCategory());
        assertEquals("开发", doc.listAuthenticatorItems().get(0).getCategory());

        VaultEntry withCustom = added.toBuilder()
                .createdAtEpochMs(1_600_000_000_000L)
                .customField("env", "production")
                .build();
        VaultDocument withCustomDoc = VaultDocument.of(Arrays.asList(withCustom));

        TotpConfig rotatedTotp = new TotpConfig(
                "JBSWY3DPEHPK3PXP",
                TotpConfig.Algorithm.SHA256,
                8,
                60);
        long updateTs = 1_700_000_000_000L;
        VaultDocument updated = withCustomDoc.withUpdatedTotpEntry(
                withCustom.getId(),
                "GitHub Enterprise",
                "alice-prod@example.com",
                "运维",
                "已轮换密钥",
                rotatedTotp,
                updateTs);

        VaultEntry edited = updated.findEntryById(withCustom.getId());
        assertEquals(withCustom.getId(), edited.getId());
        assertEquals(1_600_000_000_000L, edited.getCreatedAtEpochMs());
        assertEquals(updateTs, edited.getUpdatedAtEpochMs());
        assertEquals(withCustom.getRevision() + 1L, edited.getRevision());
        assertEquals("GitHub Enterprise", edited.getTitle());
        assertEquals("GitHub Enterprise", edited.getIssuer());
        assertEquals("alice-prod@example.com", edited.getAccount());
        assertEquals("运维", edited.getCategory());
        assertEquals("已轮换密钥", edited.getNotes());
        assertEquals("production", edited.getCustomFields().get("env"));
        assertEquals(rotatedTotp, edited.getTotp());

        // Round-trip through JSON wire format preserves category and updated TOTP fields
        VaultDocument roundTripped = VaultDocument.fromJsonBytes(updated.toJsonBytes());
        assertEquals(updated, roundTripped);
        assertEquals("运维", roundTripped.listAuthenticatorItems().get(0).getCategory());
    }
}
