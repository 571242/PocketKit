package cn.xianhua.pocketkit.totp;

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
}
