package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class VaultGitHubCredentialStoreTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    /** Real AES/GCM/NoPadding (128-bit auth tag) sealer for JVM tests mirroring AndroidKeyStoreSealer. */
    private static final class JvmAesGcmSealer implements VaultGitHubCredentialStore.SecretSealer {
        private final SecretKey key;
        private final SecureRandom random = new SecureRandom();

        JvmAesGcmSealer() throws Exception {
            KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(256);
            this.key = gen.generateKey();
        }

        @Override
        public String seal(String plaintext) throws Exception {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(VaultGitHubCredentialStore.GCM_TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return VaultGitHubCredentialStore.encodeSealed(iv, ciphertext);
        }

        @Override
        public String open(String sealed) throws Exception {
            byte[][] parts = VaultGitHubCredentialStore.decodeSealed(sealed);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(VaultGitHubCredentialStore.GCM_TAG_BITS, parts[0]));
            return new String(cipher.doFinal(parts[1]), StandardCharsets.UTF_8);
        }
    }

    /** File-backed key-value store to inspect exact serialized preferences on disk. */
    private static final class FileKeyValueBackend implements VaultGitHubCredentialStore.KeyValueBackend {
        private final File file;
        private final Map<String, String> values = new HashMap<>();

        FileKeyValueBackend(File file) {
            this.file = file;
        }

        @Override
        public String getString(String key, String defaultValue) {
            return values.getOrDefault(key, defaultValue);
        }

        @Override
        public boolean putBatch(String repository, String branch, String vaultPath, String sealedPat) {
            values.put(VaultGitHubCredentialStore.KEY_REPOSITORY, repository);
            values.put(VaultGitHubCredentialStore.KEY_BRANCH, branch);
            values.put(VaultGitHubCredentialStore.KEY_VAULT_PATH, vaultPath);
            values.put(VaultGitHubCredentialStore.KEY_SEALED_PAT, sealedPat);
            return flush();
        }

        @Override
        public boolean putString(String key, String value) {
            values.put(key, value);
            return flush();
        }

        @Override
        public boolean clearAll() {
            values.clear();
            return flush();
        }

        private boolean flush() {
            Properties props = new Properties();
            props.putAll(values);
            try {
                try (var out = Files.newOutputStream(file.toPath())) {
                    props.store(out, "prefs");
                }
                return true;
            } catch (Exception ex) {
                return false;
            }
        }
    }

    @Test
    public void savesOnlyIvAndAesGcmCiphertextOnDiskAndRoundTripsPat() throws Exception {
        File prefsFile = tempFolder.newFile("vault_github_prefs.properties");
        FileKeyValueBackend backend = new FileKeyValueBackend(prefsFile);
        VaultGitHubCredentialStore store = new VaultGitHubCredentialStore(backend, new JvmAesGcmSealer());

        VaultGitHubConfig config = new VaultGitHubConfig("alice/private-vault", "main", "vault.pkv1");
        String secretPat = "github_pat_11ABCDEF0123456789_SecretVaultTokenXYZ";

        assertTrue(store.save(config, secretPat));

        // Inspect preferences file on disk: must NEVER contain plaintext PAT
        String diskContents = new String(Files.readAllBytes(prefsFile.toPath()), StandardCharsets.UTF_8);
        assertFalse("Plaintext PAT must never be stored on disk", diskContents.contains(secretPat));
        assertFalse("Token prefix must never be stored on disk", diskContents.contains("github_pat_"));

        // Verify stored format is <base64-iv>:<base64-ciphertext>
        String sealedValue = backend.getString(VaultGitHubCredentialStore.KEY_SEALED_PAT, "");
        int colon = sealedValue.indexOf(':');
        assertTrue("Sealed PAT must be stored as iv:ciphertext", colon > 0 && colon < sealedValue.length() - 1);
        byte[] iv = Base64.getDecoder().decode(sealedValue.substring(0, colon));
        byte[] ct = Base64.getDecoder().decode(sealedValue.substring(colon + 1));
        assertEquals(12, iv.length);
        assertTrue("Ciphertext must include 16-byte GCM authentication tag",
                ct.length == secretPat.getBytes(StandardCharsets.UTF_8).length + 16);

        VaultGitHubCredentialStore.SavedCredentials loaded = store.load();
        assertNotNull(loaded);
        assertEquals(config, loaded.config);
        assertEquals(secretPat, loaded.pat);
        assertFalse("toString() must redact PAT", loaded.toString().contains(secretPat));
    }

    @Test
    public void refusesToSaveWhenKeystoreIsUnavailable() throws Exception {
        File prefsFile = tempFolder.newFile("vault_github_prefs_fail.properties");
        FileKeyValueBackend backend = new FileKeyValueBackend(prefsFile);

        VaultGitHubCredentialStore.SecretSealer unavailableKeystore = new VaultGitHubCredentialStore.SecretSealer() {
            @Override
            public String seal(String plaintext) throws Exception {
                throw new GeneralSecurityException("AndroidKeyStore unavailable");
            }

            @Override
            public String open(String sealed) throws Exception {
                throw new GeneralSecurityException("AndroidKeyStore unavailable");
            }
        };

        VaultGitHubCredentialStore store = new VaultGitHubCredentialStore(backend, unavailableKeystore);
        VaultGitHubConfig config = new VaultGitHubConfig("alice/private-vault", "main", "vault.pkv1");
        String secretPat = "github_pat_11UNAVAILABLE_KEYSTORE_TEST";

        assertFalse("Credential save must return false when keystore fails", store.save(config, secretPat));
        assertNull("Nothing should be written when keystore fails", store.load());
        String diskContents = new String(Files.readAllBytes(prefsFile.toPath()), StandardCharsets.UTF_8);
        assertFalse(diskContents.contains(secretPat));
        assertEquals("", backend.getString(VaultGitHubCredentialStore.KEY_SEALED_PAT, ""));
    }

    @Test
    public void productionAndroidKeyStoreSealerFailsClosedOnHostJvmWithoutPlaintextFallback() throws Exception {
        File prefsFile = tempFolder.newFile("vault_github_prefs_android_sealer.properties");
        FileKeyValueBackend backend = new FileKeyValueBackend(prefsFile);
        VaultGitHubCredentialStore store = new VaultGitHubCredentialStore(
                backend,
                new VaultGitHubCredentialStore.AndroidKeyStoreSealer());

        VaultGitHubConfig config = new VaultGitHubConfig("alice/private-vault", "main", "vault.pkv1");
        String secretPat = "github_pat_11HOST_JVM_FAIL_CLOSED";

        assertFalse("AndroidKeyStore is unavailable on host JVM so save must fail closed",
                store.save(config, secretPat));
        assertNull(store.load());
    }

    @Test
    public void tracksRemoteBlobShaPerSyncedVaultFile() throws Exception {
        File prefsFile = tempFolder.newFile("vault_github_shas.properties");
        VaultGitHubCredentialStore store = new VaultGitHubCredentialStore(
                new FileKeyValueBackend(prefsFile),
                new JvmAesGcmSealer());

        VaultGitHubConfig mainVault = new VaultGitHubConfig("alice/vault", "main", "vault.pkv1");
        VaultGitHubConfig workVault = new VaultGitHubConfig("alice/vault", "main", "work/vault.pkv1");

        assertEquals("", store.getTrackedBlobSha(mainVault));
        assertTrue(store.setTrackedBlobSha(mainVault, "aaa1111111111111111111111111111111111111"));
        assertTrue(store.setTrackedBlobSha(workVault, "bbb2222222222222222222222222222222222222"));

        assertEquals("aaa1111111111111111111111111111111111111", store.getTrackedBlobSha(mainVault));
        assertEquals("bbb2222222222222222222222222222222222222", store.getTrackedBlobSha(workVault));

        assertTrue(store.setTrackedBlobSha(mainVault, ""));
        assertEquals("", store.getTrackedBlobSha(mainVault));
        assertEquals("bbb2222222222222222222222222222222222222", store.getTrackedBlobSha(workVault));
    }
}
