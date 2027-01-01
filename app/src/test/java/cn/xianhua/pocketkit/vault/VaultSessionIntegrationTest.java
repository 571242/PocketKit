package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests biometric master-key unlock, key zeroization, salt preservation across edits,
 * and atomic secure-note staging + line-by-line credential extraction on {@link VaultSessionManager}.
 */
public class VaultSessionIntegrationTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private VaultStore newFastStore() {
        VaultFileBackend backend = VaultFileBackend.jvmAtomic(new java.io.File(tmp.getRoot(), "vault.pkv1"));
        return new VaultStore(
                backend,
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    @Test
    public void biometricMasterKeyUnlock_preservesSaltAndZeroizesOnLock() throws Exception {
        VaultStore store = newFastStore();
        VaultSessionManager mgr = VaultSessionManager.createForTesting(
                store, (task, delayMs) -> () -> {}, () -> 0L);

        char[] pw = "Master-Pass-2026!".toCharArray();
        VaultSession initial = mgr.createAndUnlock(VaultDocument.createEmpty(), pw);
        byte[] saltInitial = store.inspectLocalHeader().getSalt();
        assertTrue(mgr.hasMasterPassword());

        // Edit via password-unlocked session rotates the 32-byte salt and refreshes derived key
        mgr.upsertEntry(VaultEntry.newCredential("GitHub").username("alice").password("secret").build());
        byte[] saltBefore = store.inspectLocalHeader().getSalt();
        assertFalse(Arrays.equals(saltInitial, saltBefore));
        byte[] derivedKey = mgr.copyMasterKey();

        byte[] internalKeyBeforeLock = initial.internalMasterKeyBufferForTest();
        mgr.lock();
        assertTrue(initial.isLocked());
        for (byte b : internalKeyBeforeLock) {
            assertEquals("Master key buffer must be zeroized on lock", 0, b);
        }

        // Re-unlock with the derived master key only (biometric path)
        VaultSession bioSession = mgr.unlockWithMasterKey(derivedKey);
        assertFalse(mgr.hasMasterPassword());
        assertEquals(1, mgr.getDocument().getActiveEntries().size());

        // Mutations still work when unlocked via master key
        mgr.upsertEntry(VaultEntry.newSecureNote("Staging").notes("line1\nline2").build());
        assertEquals(2, mgr.getDocument().getActiveEntries().size());
        assertArrayEquals(saltBefore, store.inspectLocalHeader().getSalt());

        // Export backup still works when unlocked via master key
        byte[] exported = mgr.exportBackupBytes();
        assertTrue(exported.length > 0);

        // Sync requires master password when unlocked via biometrics only
        try {
            mgr.sync(new VaultSyncTransport() {
                @Override
                public RemoteSnapshot download() {
                    return RemoteSnapshot.notFound();
                }

                @Override
                public RemoteSnapshot upload(byte[] pkv1Bytes, String expectedVersionToken) {
                    return RemoteSnapshot.of(pkv1Bytes, "1");
                }
            });
            fail("Expected AUTHENTICATION_FAILED when syncing without master password");
        } catch (VaultException expected) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, expected.getErrorCode());
        }

        // Attaching master password enables password-protected operations
        mgr.attachMasterPassword(pw);
        assertTrue(mgr.hasMasterPassword());

        // Rotating master password rotates salt and updates internal master key
        char[] newPw = "Rotated-Pass-2026!".toCharArray();
        mgr.changeMasterPassword(newPw);
        byte[] saltAfterRotate = store.inspectLocalHeader().getSalt();
        assertFalse(Arrays.equals(saltBefore, saltAfterRotate));

        // Subsequent edits with the rotated session continue to succeed
        mgr.upsertEntry(VaultEntry.newCredential("AfterRotate").username("bob").password("p2").build());
        assertEquals(3, mgr.getDocument().getActiveEntries().size());

        byte[] bioKeyBuf = bioSession.internalMasterKeyBufferForTest();
        mgr.lock();
        for (byte b : bioKeyBuf) {
            assertEquals(0, b);
        }
        VaultKeyDerivation.wipe(derivedKey);
        VaultKeyDerivation.wipe(pw);
        VaultKeyDerivation.wipe(newPw);
    }

    @Test
    public void stageSecureNote_andConfirmExtractCredential_areAtomic() throws Exception {
        VaultStore store = newFastStore();
        VaultSessionManager mgr = VaultSessionManager.createForTesting(
                store, (task, delayMs) -> () -> {}, () -> 0L);

        char[] pw = "Stage-Test-Pass!".toCharArray();
        mgr.createAndUnlock(VaultDocument.createEmpty(), pw);

        VaultDocument staged = mgr.stageSecureNote(
                "accounts.txt",
                "待整理文档",
                "GitHub: https://github.com\nuser: alice\npass: s3cr3t\nkeep this line",
                "txt");
        assertEquals(1, staged.getActiveEntries().size());
        VaultEntry sourceNote = staged.getActiveEntries().get(0);
        assertEquals(VaultEntry.Type.SECURE_NOTE, sourceNote.getType());

        VaultEntry extracted = VaultEntry.newCredential("GitHub")
                .url("https://github.com")
                .username("alice")
                .password("s3cr3t")
                .build();
        Set<Integer> selectedLines = new HashSet<>(Arrays.asList(0, 1, 2));

        VaultDocument afterExtract = mgr.confirmExtractCredential(
                sourceNote.getId(),
                selectedLines,
                extracted,
                SecureNoteLineEditor.PostExtractAction.MARK_EXTRACTED);

        assertEquals(2, afterExtract.getActiveEntries().size());
        VaultEntry updatedNote = afterExtract.findEntryById(sourceNote.getId());
        assertNotNull(updatedNote);
        assertTrue(updatedNote.getNotes().contains("[已提取]"));
        assertTrue(updatedNote.getNotes().contains("keep this line"));

        // Removing extracted lines also works
        VaultEntry secondCred = VaultEntry.newCredential("Second").username("u2").password("p2").build();
        VaultDocument afterRemove = mgr.confirmExtractCredential(
                sourceNote.getId(),
                Collections.singleton(3),
                secondCred,
                SecureNoteLineEditor.PostExtractAction.REMOVE_LINES);
        assertEquals(3, afterRemove.getActiveEntries().size());
        VaultEntry prunedNote = afterRemove.findEntryById(sourceNote.getId());
        assertFalse(prunedNote.getNotes().contains("keep this line"));

        mgr.lock();
        VaultKeyDerivation.wipe(pw);
    }
}
