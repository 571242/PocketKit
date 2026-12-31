package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.security.InvalidKeyException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class VaultBiometricKeyStoreTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class InMemoryKeyProvider implements VaultBiometricKeyStore.KeyProvider {
        final Map<String, SecretKey> keys = new HashMap<>();
        boolean simulateInvalidated;

        @Override
        public SecretKey getOrCreateKey(String alias) throws java.security.GeneralSecurityException {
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
        public SecretKey loadExistingKey(String alias) throws java.security.GeneralSecurityException {
            if (simulateInvalidated) {
                throw new SimulatedKeyPermanentlyInvalidatedException();
            }
            return keys.get(alias);
        }

        @Override
        public void deleteKey(String alias) {
            keys.remove(alias);
        }

        @Override
        public boolean isKeyInvalidatedException(Throwable error) {
            return error instanceof SimulatedKeyPermanentlyInvalidatedException;
        }
    }

    private static final class SimulatedKeyPermanentlyInvalidatedException extends InvalidKeyException {
        SimulatedKeyPermanentlyInvalidatedException() {
            super("Simulated biometric enrollment invalidation");
        }
    }

    @Test
    public void apiLevelGatingMatchesAndroid9Requirement() {
        assertFalse(VaultBiometricPrompt.isApiSupported(26));
        assertFalse(VaultBiometricPrompt.isApiSupported(27));
        assertTrue(VaultBiometricPrompt.isApiSupported(28));
        assertTrue(VaultBiometricPrompt.isApiSupported(36));

        assertFalse(VaultBiometricPrompt.apiLimitationNotice(26).isEmpty());
        assertFalse(VaultBiometricPrompt.apiLimitationNotice(27).isEmpty());
        assertEquals("", VaultBiometricPrompt.apiLimitationNotice(28));
    }

    @Test
    public void wrapAndUnwrapMasterKeyRoundTripWithVaultStore() throws Exception {
        File dir = tempFolder.newFolder("bio-roundtrip");
        VaultStore store = new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);

        char[] password = "MasterPassword-Bio-2026!".toCharArray();
        VaultEntry entry = VaultEntry.newCredential("Bank")
                .username("user@example.com")
                .password("BankSecret#9988")
                .build();
        VaultStore.UnlockedVault created = store.createWithKey(
                VaultDocument.of(Collections.singletonList(entry)), password);

        InMemoryKeyProvider keyProvider = new InMemoryKeyProvider();
        VaultBiometricKeyStore bioStore = new VaultBiometricKeyStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultBiometricKeyStore.DEFAULT_WRAP_FILE_NAME)),
                keyProvider,
                VaultBiometricKeyStore.KEY_ALIAS);

        byte[] salt = store.inspectLocalHeader().getSalt();
        Cipher wrapCipher = bioStore.prepareWrapCipher();
        bioStore.finishWrap(wrapCipher, created.masterKey, salt);
        assertTrue(bioStore.isBiometricEnrolledForVault());

        // Later visit: unwrap via biometric cipher and unlock + save vault without master password.
        VaultBiometricKeyStore.PrepareResult prepared = bioStore.prepareUnwrapCipher(salt);
        assertEquals(VaultBiometricKeyStore.PrepareStatus.READY, prepared.status);
        assertNotNull(prepared.cipher);

        byte[] unwrappedKey = bioStore.finishUnwrap(prepared.cipher, prepared);
        assertArrayEquals(created.masterKey, unwrappedKey);

        VaultDocument unlockedDoc = store.unlockWithMasterKey(unwrappedKey);
        assertEquals(created.document, unlockedDoc);

        VaultEntry second = VaultEntry.newSecureNote("Recovery")
                .notes("Offline note only")
                .build();
        VaultDocument savedDoc = store.saveWithMasterKey(unlockedDoc.withAddedEntry(second), unwrappedKey);
        assertEquals(2L, savedDoc.getRevision());
        assertEquals(savedDoc, store.unlock(password));

        created.wipeKey();
        VaultKeyDerivation.wipe(unwrappedKey);
        VaultKeyDerivation.wipe(password);
        VaultKeyDerivation.wipe(salt);
    }

    @Test
    public void saltRotationOrKeyInvalidationClearsEnrollmentAndForcesPasswordFallback() throws Exception {
        File dir = tempFolder.newFolder("bio-invalidate");
        InMemoryKeyProvider keyProvider = new InMemoryKeyProvider();
        VaultBiometricKeyStore bioStore = new VaultBiometricKeyStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultBiometricKeyStore.DEFAULT_WRAP_FILE_NAME)),
                keyProvider,
                VaultBiometricKeyStore.KEY_ALIAS);

        byte[] masterKey = new byte[VaultKeyDerivation.KEY_BYTES];
        Arrays.fill(masterKey, (byte) 0x5A);
        byte[] salt1 = Pkv1Envelope.generateSalt();
        byte[] salt2 = Pkv1Envelope.generateSalt();

        // Wrap with salt1, then simulate salt rotation (master password change).
        bioStore.finishWrap(bioStore.prepareWrapCipher(), masterKey, salt1);
        assertTrue(bioStore.isBiometricEnrolledForVault());

        VaultBiometricKeyStore.PrepareResult mismatch = bioStore.prepareUnwrapCipher(salt2);
        assertEquals(VaultBiometricKeyStore.PrepareStatus.SALT_MISMATCH, mismatch.status);
        assertFalse("Stale wrapped blob must be deleted on salt mismatch",
                bioStore.isBiometricEnrolledForVault());

        // Re-wrap, then simulate KeyPermanentlyInvalidatedException (new biometrics enrolled).
        bioStore.finishWrap(bioStore.prepareWrapCipher(), masterKey, salt2);
        assertTrue(bioStore.isBiometricEnrolledForVault());

        keyProvider.simulateInvalidated = true;
        VaultBiometricKeyStore.PrepareResult invalidated = bioStore.prepareUnwrapCipher(salt2);
        assertEquals(VaultBiometricKeyStore.PrepareStatus.KEY_INVALIDATED, invalidated.status);
        assertFalse("Invalidated wrapped blob must be deleted",
                bioStore.isBiometricEnrolledForVault());
    }

    @Test
    public void vaultModelsAndExceptionsNeverLeakPlaintextSecrets() {
        String secretPwd = "NeverLogThisPassword#987654";
        String secretNote = "TopSecretNoteBody#123456";
        VaultEntry entry = VaultEntry.newCredential("Prod")
                .username("admin")
                .password(secretPwd)
                .notes(secretNote)
                .customField("pin", "432198")
                .build();
        VaultDocument doc = VaultDocument.of(Collections.singletonList(entry));
        VaultStore.UnlockedVault unlocked = new VaultStore.UnlockedVault(doc, new byte[32]);

        assertFalse(entry.toString().contains(secretPwd));
        assertFalse(entry.toString().contains(secretNote));
        assertFalse(entry.toString().contains("432198"));
        assertFalse(doc.toString().contains(secretPwd));
        assertFalse(unlocked.toString().contains(secretPwd));
    }
}
