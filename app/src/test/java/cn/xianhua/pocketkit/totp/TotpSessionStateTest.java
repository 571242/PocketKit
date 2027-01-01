package cn.xianhua.pocketkit.totp;

import cn.xianhua.pocketkit.TestPaths;
import cn.xianhua.pocketkit.vault.TotpConfig;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultStore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies {@link TotpSessionState} memory zeroization via {@code Arrays.fill},
 * {@code onStop()} immediate/grace-period locking, and encrypted {@link VaultStore} round-trip.
 */
public class TotpSessionStateTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void lockZeroesMasterKeyPasswordAndAllTotpSecretBuffers() {
        TotpSessionState session = new TotpSessionState();
        byte[] masterKey = new byte[32];
        Arrays.fill(masterKey, (byte) 0x5A);
        char[] masterPassword = "VaultMasterPassword!2026".toCharArray();
        byte[] secret1 = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        byte[] secret2 = "ABCDEFGHIJKLMNOPQRST".getBytes(StandardCharsets.US_ASCII);

        TotpAccount acc1 = new TotpAccount("id-1", "GitHub", "alice", secret1, 6, 30, TotpGenerator.Algorithm.SHA1);
        TotpAccount acc2 = new TotpAccount("id-2", "Cloudflare", "bob", secret2, 6, 30, TotpGenerator.Algorithm.SHA1);

        session.unlock(masterKey, masterPassword, VaultDocument.createEmpty(), Arrays.asList(acc1, acc2));
        assertTrue(session.isUnlocked());
        assertEquals("287082", acc1.generateCode(59L));

        // Explicit lock wipes every sensitive array in place.
        session.lock();

        assertFalse(session.isUnlocked());
        assertNull(session.copyMasterPassword());
        assertTrue(session.getAccounts().isEmpty());
        assertArrayEquals(new byte[32], masterKey);
        assertArrayEquals(new char[masterPassword.length], masterPassword);
        assertArrayEquals(new byte[secret1.length], acc1.secretBufferForTest());
        assertArrayEquals(new byte[secret2.length], acc2.secretBufferForTest());
        assertTrue(acc1.isWiped());
        assertTrue(acc2.isWiped());

        try {
            acc1.generateCode(59L);
            fail("Wiped TotpAccount must refuse code generation");
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    @Test
    public void onBackgroundedImmediateGraceLocksAndWipesImmediately() {
        TotpSessionState session = new TotpSessionState();
        session.setGracePeriodMs(TotpSessionState.GRACE_IMMEDIATE_MS);

        byte[] masterKey = new byte[]{1, 2, 3, 4};
        char[] password = "secret".toCharArray();
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        TotpAccount acc = new TotpAccount("id-1", "Example", "u", secret, 6, 30, TotpGenerator.Algorithm.SHA1);

        session.unlock(masterKey, password, VaultDocument.createEmpty(), Collections.singletonList(acc));
        assertTrue(session.onBackgrounded(1_000L));
        assertFalse(session.isUnlocked());
        assertArrayEquals(new byte[4], masterKey);
        assertArrayEquals(new char[6], password);
        assertArrayEquals(new byte[secret.length], secret);
    }

    @Test
    public void gracePeriodPreservesSessionWithinWindowAndLocksAfterTimeout() {
        TotpSessionState session = new TotpSessionState();
        session.setGracePeriodMs(TotpSessionState.GRACE_30_SECONDS_MS);

        byte[] masterKey = new byte[]{9, 8, 7, 6};
        char[] password = "pw".toCharArray();
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        TotpAccount acc = new TotpAccount("id-1", "Example", "u", secret, 6, 30, TotpGenerator.Algorithm.SHA1);

        session.unlock(masterKey, password, VaultDocument.createEmpty(), Collections.singletonList(acc));

        // Backgrounded at t=10_000ms, returned at t=39_999ms (29.999s < 30s): stays unlocked.
        assertFalse(session.onBackgrounded(10_000L));
        assertFalse(session.checkTimeoutOnForeground(39_999L));
        assertTrue(session.isUnlocked());

        // Backgrounded at t=50_000ms, returned at t=80_000ms (30s >= 30s): locks and wipes!
        assertFalse(session.onBackgrounded(50_000L));
        assertTrue(session.checkTimeoutOnForeground(80_000L));
        assertFalse(session.isUnlocked());
        assertArrayEquals(new byte[4], masterKey);
        assertArrayEquals(new char[2], password);
        assertArrayEquals(new byte[secret.length], secret);
    }

    @Test
    public void totpEntryRoundTripsInsideEncryptedPkv1VaultPreservingOtherEntries() throws Exception {
        File dir = tempFolder.newFolder("totp-vault");
        VaultStore store = VaultStore.forDirectory(dir);
        char[] password = "MasterPassword-TOTP-Test".toCharArray();

        VaultEntry existingNote = VaultEntry.newSecureNote("Wi-Fi").notes("Home").build();
        VaultEntry totpEntry = TotpAccount.toVaultEntry(
                "totp-1",
                "GitHub",
                "alice@example.com",
                "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                6,
                30,
                TotpGenerator.Algorithm.SHA1);

        VaultDocument doc = VaultDocument.of(Arrays.asList(existingNote, totpEntry));
        store.create(doc, password);

        VaultDocument unlocked = store.unlock(password);
        List<VaultEntry> entries = unlocked.getEntries();
        assertEquals(2, entries.size());
        assertFalse(TotpAccount.isTotpEntry(entries.get(0)));
        assertTrue(TotpAccount.isTotpEntry(entries.get(1)));

        TotpAccount restored = TotpAccount.fromVaultEntry(entries.get(1));
        assertEquals("GitHub", restored.getIssuer());
        assertEquals("alice@example.com", restored.getAccountName());
        assertEquals("287082", restored.generateCode(59L));
        restored.wipe();
        assertTrue(restored.isWiped());
    }

    @Test
    public void totpActivityDeletionPersistsTombstoneAndHidesDeletedAccount() throws Exception {
        File dir = tempFolder.newFolder("totp-tombstone");
        VaultStore store = VaultStore.forDirectory(dir);
        char[] password = "MasterPassword-Tombstone-Test".toCharArray();

        VaultEntry totp1 = TotpAccount.toVaultEntry(
                "totp-1", "GitHub", "alice@example.com",
                "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 6, 30, TotpGenerator.Algorithm.SHA1);
        VaultEntry totp2 = TotpAccount.toVaultEntry(
                "totp-2", "GitLab", "bob@example.com",
                "MFRGGZDFMZTWQ2LK", 6, 30, TotpGenerator.Algorithm.SHA1);

        VaultDocument initial = store.create(VaultDocument.of(Arrays.asList(totp1, totp2)), password);
        assertEquals(2, TotpActivity.extractTotpAccounts(initial).size());

        long deletedAt = 1_700_000_000_000L;
        VaultDocument deletedDoc = TotpActivity.markEntryDeleted(initial, "totp-1", deletedAt);
        VaultDocument saved = store.save(deletedDoc, password);

        // Tombstone remains in persisted entries with deleted=true, while active list hides it.
        assertEquals(2, saved.getEntries().size());
        VaultEntry tombstoned = saved.getEntries().get(0);
        assertEquals("totp-1", tombstoned.getId());
        assertTrue(tombstoned.isDeleted());
        assertEquals(deletedAt, tombstoned.getUpdatedAtEpochMs());
        assertEquals(initial.getEntries().get(0).getRevision() + 1L, tombstoned.getRevision());

        List<TotpAccount> activeAccounts = TotpActivity.extractTotpAccounts(saved);
        assertEquals(1, activeAccounts.size());
        assertEquals("totp-2", activeAccounts.get(0).getId());
        TotpSessionState.wipeAccounts(activeAccounts);
    }

    @Test
    public void unlockWithoutDuplicateMasterKeySucceedsAndWipesOnLock() throws Exception {
        File dir = tempFolder.newFolder("totp-single-kdf");
        VaultStore store = VaultStore.forDirectory(dir);
        char[] createPw = "MasterPassword-SingleKdf".toCharArray();

        VaultDocument created = TotpActivity.unlockOrCreateVault(store, true, createPw);
        assertEquals(0, created.getEntries().size());

        char[] unlockPw = "MasterPassword-SingleKdf".toCharArray();
        VaultDocument unlocked = TotpActivity.unlockOrCreateVault(store, false, unlockPw);
        assertEquals(created.getVaultId(), unlocked.getVaultId());

        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        TotpAccount acc = new TotpAccount("id-1", "GitHub", "alice", secret, 6, 30, TotpGenerator.Algorithm.SHA1);

        TotpSessionState session = new TotpSessionState();
        session.unlock(unlockPw, unlocked, Collections.singletonList(acc));
        assertTrue(session.isUnlocked());

        session.lock();
        assertFalse(session.isUnlocked());
        assertArrayEquals(new char[unlockPw.length], unlockPw);
        assertArrayEquals(new byte[secret.length], secret);
        assertTrue(acc.isWiped());
    }

    @Test
    public void totpActivityLifecycleAndSingleKdfContracts() throws Exception {
        // Host JVM <clinit> safety check (required by tools/release-coverage.py).
        assertTrue(TotpActivity.supports("T01"));

        String source = TestPaths.readRepoFile(
                "app/src/main/java/cn/xianhua/pocketkit/totp/TotpActivity.java");

        // Requirement 2: persistDeletedEntry uses markEntryDeleted -> VaultDocument.withDeletedEntry.
        assertTrue(source.contains("baseDoc.withDeletedEntry(entryId, deletedAtEpochMs)"));

        // Requirement 3: onDestroy does not wipe all messages / cancel app-scoped clipboard clear.
        assertFalse("onDestroy must not call removeCallbacksAndMessages(null)",
                source.contains("removeCallbacksAndMessages(null)"));
        assertTrue(source.contains("TotpClipboardClearScheduler.getInstance().scheduleClear("));

        // Requirement 4a: onStart clears sensitive views when grace period expires.
        int onStartIdx = source.indexOf("protected void onStart()");
        int onFocusIdx = source.indexOf("public void onWindowFocusChanged(");
        assertTrue(onStartIdx > 0 && onFocusIdx > onStartIdx);
        String onStartBody = source.substring(onStartIdx, onFocusIdx);
        assertTrue("onStart must call clearSensitiveViewsAndLockUi on timeout",
                onStartBody.contains("clearSensitiveViewsAndLockUi("));

        // Requirement 4b: TotpActivity must not call VaultKeyDerivation.deriveMasterKey directly.
        assertFalse("TotpActivity must not derive master key a second time on unlock",
                source.contains("VaultKeyDerivation.deriveMasterKey("));
    }

    @Test
    public void totpActivityIsDeclaredInManifestAndWiredInMainActivity() throws Exception {
        String manifest = TestPaths.readRepoFile("app/src/main/AndroidManifest.xml");
        assertTrue("AndroidManifest.xml must declare .totp.TotpActivity",
                manifest.contains("android:name=\".totp.TotpActivity\""));
        int totpIdx = manifest.indexOf("android:name=\".totp.TotpActivity\"");
        int tagEnd = manifest.indexOf('>', totpIdx);
        assertTrue(totpIdx > 0 && tagEnd > totpIdx);
        String activityTag = manifest.substring(totpIdx, tagEnd);
        assertTrue("TotpActivity must declare android:exported=\"false\"",
                activityTag.contains("android:exported=\"false\""));
        assertTrue("TotpActivity must declare android:windowSoftInputMode=\"adjustResize\"",
                activityTag.contains("android:windowSoftInputMode=\"adjustResize\""));

        String mainActivity = TestPaths.readRepoFile(
                "app/src/main/java/cn/xianhua/pocketkit/MainActivity.java");
        int secIdx = mainActivity.indexOf("private void renderSecurityTab(");
        int nextIdx = mainActivity.indexOf("private String previewNames(", secIdx);
        assertTrue(secIdx > 0 && nextIdx > secIdx);
        String renderSecurityBody = mainActivity.substring(secIdx, nextIdx);
        assertTrue("renderSecurityTab must wire PKV1 hub card to openSecurityHub",
                renderSecurityBody.contains("this::openSecurityHub"));
        assertFalse("renderSecurityTab must not show placeholder Toast",
                renderSecurityBody.contains("Toast.makeText("));

        int hubIdx = mainActivity.indexOf("private void openSecurityHub(");
        assertTrue("MainActivity must define openSecurityHub()", hubIdx > 0);
        int hubEnd = mainActivity.indexOf("private void openId(", hubIdx);
        assertTrue(hubEnd > hubIdx);
        String openSecurityHubBody = mainActivity.substring(hubIdx, hubEnd);
        assertTrue("openSecurityHub must show SecurityHubSheet launching T01 (TotpActivity)",
                openSecurityHubBody.contains("new SecurityHubSheet(")
                        && openSecurityHubBody.contains("openId(\"T01\")"));
    }

    @Test
    public void unlockFromDocumentProjectsAuthenticatorItemsAndZeroesSecretBuffersOnLock() throws Exception {
        VaultEntry standalone = VaultEntry.newTotp(
                        "GitHub",
                        "alice@example.com",
                        TotpConfig.ofDefault("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"))
                .id("totp-standalone")
                .build();
        VaultEntry credWith2fa = VaultEntry.newCredential("Cloudflare")
                .id("cred-with-2fa")
                .username("ops@example.com")
                .password("CfPass!2026")
                .totp(new TotpConfig(
                        "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA====",
                        TotpConfig.Algorithm.SHA256,
                        8,
                        30))
                .build();
        VaultDocument doc = VaultDocument.of(Arrays.asList(standalone, credWith2fa));

        char[] password = "UnifiedSessionPassword!2026".toCharArray();
        TotpSessionState session = new TotpSessionState();
        session.unlockFromDocument(password, doc);

        assertTrue(session.isUnlocked());
        List<TotpSessionState.SessionAuthenticatorItem> items = session.getAuthenticatorItems();
        assertEquals(2, items.size());
        TotpSessionState.SessionAuthenticatorItem item0 = items.get(0);
        TotpSessionState.SessionAuthenticatorItem item1 = items.get(1);
        assertEquals("287082", item0.generateCode(59L));
        assertTrue(item0.isStandaloneTotp());
        assertEquals("46119246", item1.generateCode(59L));
        assertFalse(item1.isStandaloneTotp());

        byte[] buf0 = item0.secretBufferForTest();
        byte[] buf1 = item1.secretBufferForTest();

        session.lock();

        assertFalse(session.isUnlocked());
        assertTrue(session.getAuthenticatorItems().isEmpty());
        assertArrayEquals(new char[password.length], password);
        assertArrayEquals(new byte[buf0.length], buf0);
        assertArrayEquals(new byte[buf1.length], buf1);
        assertTrue(item0.isWiped());
        assertTrue(item1.isWiped());
        try {
            item0.generateCode(59L);
            fail("Wiped SessionAuthenticatorItem must refuse code generation");
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    @Test
    public void totpActivityRemoveTotpEntryDetachesCredential2faAndTombstonesStandalone() throws Exception {
        VaultEntry standalone = VaultEntry.newTotp(
                        "GitHub",
                        "alice@example.com",
                        TotpConfig.ofDefault("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"))
                .id("standalone-1")
                .build();
        VaultEntry credWith2fa = VaultEntry.newCredential("Bank")
                .id("cred-1")
                .username("alice")
                .password("BankSecret!42")
                .totp(TotpConfig.ofDefault("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"))
                .build();
        VaultDocument initial = VaultDocument.of(Arrays.asList(standalone, credWith2fa));

        VaultDocument afterDetach = TotpActivity.removeTotpEntry(initial, "cred-1", 1_700_000_000_000L);
        VaultEntry preservedCred = afterDetach.getEntries().get(1);
        assertFalse(preservedCred.isDeleted());
        assertFalse(preservedCred.hasTotp());
        assertEquals("alice", preservedCred.getUsername());
        assertEquals("BankSecret!42", preservedCred.getPassword());
        assertEquals(1, afterDetach.listAuthenticatorItems().size());

        VaultDocument afterDelete = TotpActivity.removeTotpEntry(afterDetach, "standalone-1", 1_700_000_001_000L);
        assertTrue(afterDelete.getEntries().get(0).isDeleted());
        assertTrue(afterDelete.listAuthenticatorItems().isEmpty());
    }
}
