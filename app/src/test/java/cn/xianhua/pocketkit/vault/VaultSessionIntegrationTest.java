package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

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
        Pkv1Header headerInitial = store.inspectLocalHeader();
        byte[] saltInitial = headerInitial.getSalt();
        byte[] nonceInitial = headerInitial.getNonce();
        assertTrue(mgr.hasMasterPassword());

        // Edit via password-unlocked session preserves the 32-byte salt and rotates the 12-byte nonce
        mgr.upsertEntry(VaultEntry.newCredential("GitHub").username("alice").password("secret").build());
        Pkv1Header headerBefore = store.inspectLocalHeader();
        byte[] saltBefore = headerBefore.getSalt();
        assertArrayEquals(saltInitial, saltBefore);
        assertFalse(Arrays.equals(nonceInitial, headerBefore.getNonce()));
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

    private static final class InMemoryBiometricKeyProvider implements VaultBiometricKeyStore.KeyProvider {
        private final Map<String, SecretKey> keys = new HashMap<>();

        @Override
        public SecretKey getOrCreateKey(String alias) throws GeneralSecurityException {
            SecretKey existing = keys.get(alias);
            if (existing != null) {
                return existing;
            }
            KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(256, new SecureRandom());
            SecretKey created = gen.generateKey();
            keys.put(alias, created);
            return created;
        }

        @Override
        public SecretKey loadExistingKey(String alias) {
            return keys.get(alias);
        }

        @Override
        public void deleteKey(String alias) {
            keys.remove(alias);
        }

        @Override
        public boolean isKeyInvalidatedException(Throwable error) {
            return false;
        }
    }

    private VaultStore newFastStoreIn(File dir) {
        VaultFileBackend backend = VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME));
        return new VaultStore(
                backend,
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    private VaultDocument assertBiometricUnlockSucceeds(
            VaultSessionManager mgr,
            VaultStore store,
            VaultBiometricKeyStore bioStore) throws Exception {
        byte[] currentSalt = store.inspectLocalHeader().getSalt();
        VaultBiometricKeyStore.PrepareResult prepared = bioStore.prepareUnwrapCipher(currentSalt);
        assertEquals(VaultBiometricKeyStore.PrepareStatus.READY, prepared.status);
        assertNotNull(prepared.cipher);
        byte[] unwrappedKey = bioStore.finishUnwrap(prepared.cipher, prepared);
        try {
            mgr.unlockWithMasterKey(unwrappedKey);
            return mgr.getDocument();
        } finally {
            VaultKeyDerivation.wipe(unwrappedKey);
            VaultKeyDerivation.wipe(currentSalt);
        }
    }

    @Test
    public void biometricUnlockSurvivesPasswordEditsTotpMutationsSyncAndImportsButInvalidatesOnPasswordChange()
            throws Exception {
        File localDir = tmp.newFolder("bio-local");
        File remoteDir = tmp.newFolder("bio-remote");
        VaultStore store = newFastStoreIn(localDir);
        VaultStore remoteStore = newFastStoreIn(remoteDir);
        VaultSessionManager mgr = VaultSessionManager.createForTesting(
                store, (task, delayMs) -> () -> {}, () -> 0L);
        VaultBiometricKeyStore bioStore = new VaultBiometricKeyStore(
                VaultFileBackend.jvmAtomic(new File(localDir, VaultBiometricKeyStore.DEFAULT_WRAP_FILE_NAME)),
                new InMemoryBiometricKeyProvider(),
                VaultBiometricKeyStore.KEY_ALIAS);

        char[] pw = "Biometric-Preserve-2026!".toCharArray();
        char[] newPw = "Biometric-Rotated-2026!".toCharArray();
        try {
            mgr.createAndUnlock(VaultDocument.createEmpty(), pw);
            Pkv1Header initialHeader = store.inspectLocalHeader();
            byte[] initialSalt = initialHeader.getSalt();
            byte[] prevNonce = initialHeader.getNonce();

            // Enroll biometrics in the initial password-unlocked session.
            byte[] enrollKey = mgr.copyMasterKey();
            try {
                Cipher wrapCipher = bioStore.prepareWrapCipher();
                bioStore.finishWrap(wrapCipher, enrollKey, initialSalt);
            } finally {
                VaultKeyDerivation.wipe(enrollKey);
            }
            assertTrue(bioStore.isBiometricEnrolledForVault());

            // 1. Password-session credential edit preserves salt and rotates nonce.
            mgr.upsertEntry(VaultEntry.newCredential("GitHub")
                    .id("cred-1")
                    .username("alice")
                    .password("pw1")
                    .build());
            Pkv1Header afterEdit = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterEdit.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterEdit.getNonce()));
            prevNonce = afterEdit.getNonce();
            mgr.lock();

            VaultDocument bioDoc1 = assertBiometricUnlockSucceeds(mgr, store, bioStore);
            assertNotNull(bioDoc1.findEntryById("cred-1"));
            mgr.lock();

            // 2. Password-session TOTP mutations (as performed by TotpActivity) preserve salt.
            mgr.unlock(pw);
            VaultEntry totpEntry = VaultEntry.newTotp("Cloudflare", "ops@example.com",
                            TotpConfig.ofDefault("JBSWY3DPEHPK3PXP"))
                    .id("totp-1")
                    .build();
            mgr.mutate(doc -> doc.withUpsertedEntry(totpEntry));
            Pkv1Header afterTotpAdd = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterTotpAdd.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterTotpAdd.getNonce()));
            prevNonce = afterTotpAdd.getNonce();

            mgr.mutate(doc -> doc.withDeletedEntry("totp-1", System.currentTimeMillis()));
            Pkv1Header afterTotpDelete = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterTotpDelete.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterTotpDelete.getNonce()));
            prevNonce = afterTotpDelete.getNonce();
            mgr.lock();

            VaultDocument bioDoc2 = assertBiometricUnlockSucceeds(mgr, store, bioStore);
            assertEquals(1, bioDoc2.getActiveEntries().size());
            mgr.lock();

            // 3. Sync write pulling a remote entry preserves salt and keeps biometric unlock valid.
            VaultEntry remoteEntry = VaultEntry.newCredential("RemoteSvc")
                    .id("cred-remote")
                    .username("remote-user")
                    .password("remote-pw")
                    .build();
            remoteStore.create(VaultDocument.of(Collections.singletonList(remoteEntry)), pw);
            AtomicReference<byte[]> remoteBlob = new AtomicReference<>(remoteStore.readEncryptedEnvelopeBytes());
            VaultSyncTransport transport = new VaultSyncTransport() {
                @Override
                public RemoteSnapshot download() {
                    byte[] bytes = remoteBlob.get();
                    return bytes == null ? RemoteSnapshot.notFound() : RemoteSnapshot.of(bytes, "v1");
                }

                @Override
                public RemoteSnapshot upload(byte[] pkv1Bytes, String expectedVersionToken) {
                    remoteBlob.set(Arrays.copyOf(pkv1Bytes, pkv1Bytes.length));
                    return RemoteSnapshot.of(pkv1Bytes, "v2");
                }
            };

            mgr.unlock(pw);
            VaultSyncEngine.SyncResult syncResult = mgr.sync(transport);
            assertTrue(syncResult.isLocalUpdated());
            Pkv1Header afterSync = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterSync.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterSync.getNonce()));
            prevNonce = afterSync.getNonce();
            mgr.lock();

            VaultDocument bioDoc3 = assertBiometricUnlockSucceeds(mgr, store, bioStore);
            assertNotNull(bioDoc3.findEntryById("cred-remote"));
            mgr.lock();

            // 4. In-session merge imports (bytes & stream) and replace imports (bytes & stream) preserve salt.
            VaultEntry mergeEntry1 = VaultEntry.newSecureNote("MergeNote1").id("note-merge-1").notes("m1").build();
            remoteStore.save(remoteStore.unlock(pw).withUpsertedEntry(mergeEntry1), pw);
            byte[] mergeBackupBytes = remoteStore.exportBackupBytes(pw);

            mgr.unlock(pw);
            mgr.importAndMergeBackupBytes(mergeBackupBytes);
            Pkv1Header afterMergeBytes = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterMergeBytes.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterMergeBytes.getNonce()));
            prevNonce = afterMergeBytes.getNonce();

            VaultEntry mergeEntry2 = VaultEntry.newSecureNote("MergeNote2").id("note-merge-2").notes("m2").build();
            remoteStore.save(remoteStore.unlock(pw).withUpsertedEntry(mergeEntry2), pw);
            byte[] mergeBackupStreamBytes = remoteStore.exportBackupBytes(pw);
            mgr.importAndMergeBackup(new ByteArrayInputStream(mergeBackupStreamBytes));
            Pkv1Header afterMergeStream = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterMergeStream.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterMergeStream.getNonce()));
            prevNonce = afterMergeStream.getNonce();
            mgr.lock();

            VaultDocument bioDoc4 = assertBiometricUnlockSucceeds(mgr, store, bioStore);
            assertNotNull(bioDoc4.findEntryById("note-merge-1"));
            assertNotNull(bioDoc4.findEntryById("note-merge-2"));
            mgr.lock();

            mgr.unlock(pw);
            mgr.importBackupBytes(mergeBackupBytes);
            Pkv1Header afterReplaceBytes = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterReplaceBytes.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterReplaceBytes.getNonce()));
            prevNonce = afterReplaceBytes.getNonce();

            mgr.importBackup(new ByteArrayInputStream(mergeBackupStreamBytes));
            Pkv1Header afterReplaceStream = store.inspectLocalHeader();
            assertArrayEquals(initialSalt, afterReplaceStream.getSalt());
            assertFalse(Arrays.equals(prevNonce, afterReplaceStream.getNonce()));
            mgr.lock();

            VaultDocument bioDoc5 = assertBiometricUnlockSucceeds(mgr, store, bioStore);
            assertNotNull(bioDoc5.findEntryById("note-merge-2"));
            mgr.lock();

            // 5. Master-password rotation MUST rotate the salt and invalidate biometric unlock.
            mgr.unlock(pw);
            mgr.changeMasterPassword(newPw);
            byte[] rotatedSalt = store.inspectLocalHeader().getSalt();
            assertFalse(Arrays.equals(initialSalt, rotatedSalt));
            mgr.lock();

            VaultBiometricKeyStore.PrepareResult afterPasswordChange = bioStore.prepareUnwrapCipher(rotatedSalt);
            assertEquals(VaultBiometricKeyStore.PrepareStatus.SALT_MISMATCH, afterPasswordChange.status);
            assertFalse(bioStore.isBiometricEnrolledForVault());
        } finally {
            mgr.lock();
            VaultKeyDerivation.wipe(pw);
            VaultKeyDerivation.wipe(newPw);
        }
    }
}
