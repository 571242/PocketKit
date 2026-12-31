package cn.xianhua.pocketkit.vault;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.util.Base64;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Stores GitHub vault sync configuration, per-file remote blob SHAs, and the sealed
 * fine-grained PAT in {@link SharedPreferences}.
 *
 * <p>Mirrors {@code cn.xianhua.pocketkit.remote.RemoteStore}: the PAT is sealed with a
 * non-exportable {@code AndroidKeyStore} {@code AES/GCM/NoPadding} key (128-bit auth tag),
 * and only {@code base64(iv) + ":" + base64(ciphertext)} is written to preferences.
 * When the keystore is unavailable, {@link #save} returns {@code false} and writes nothing.
 */
public final class VaultGitHubCredentialStore {

    public static final String PREFS_NAME = "pocketkit_vault_github_sync";
    static final String KEY_REPOSITORY = "repository";
    static final String KEY_BRANCH = "branch";
    static final String KEY_VAULT_PATH = "vault_path";
    static final String KEY_SEALED_PAT = "sealed_pat";
    static final String KEY_TRACKED_SHAS = "tracked_blob_shas";

    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEY_ALIAS = "pocketkit_vault_github_pat";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    static final int GCM_TAG_BITS = 128;

    /** Saved configuration plus unsealed fine-grained PAT. */
    public static final class SavedCredentials {
        public final VaultGitHubConfig config;
        public final String pat;

        public SavedCredentials(VaultGitHubConfig config, String pat) {
            this.config = Objects.requireNonNull(config, "config");
            this.pat = pat == null ? "" : pat;
        }

        @Override
        public String toString() {
            return "SavedCredentials{config=" + config + ", pat=[REDACTED]}";
        }
    }

    /** Minimal key-value storage abstraction for Android SharedPreferences and JVM unit tests. */
    interface KeyValueBackend {
        String getString(String key, String defaultValue);

        boolean putBatch(String repository, String branch, String vaultPath, String sealedPat);

        boolean putString(String key, String value);

        boolean clearAll();
    }

    /** Secret sealing abstraction backed by AndroidKeyStore in production. */
    interface SecretSealer {
        String seal(String plaintext) throws Exception;

        String open(String sealed) throws Exception;
    }

    private final KeyValueBackend backend;
    private final SecretSealer sealer;

    public VaultGitHubCredentialStore(Context context) {
        this(new SharedPrefsBackend(context.getApplicationContext()), new AndroidKeyStoreSealer());
    }

    VaultGitHubCredentialStore(KeyValueBackend backend, SecretSealer sealer) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
    }

    /**
     * Seals the fine-grained PAT and persists the GitHub sync configuration atomically.
     *
     * @return {@code false} if the PAT cannot be sealed by the keystore (nothing is written),
     *         or if committing to preferences fails.
     */
    public boolean save(VaultGitHubConfig config, String pat) {
        Objects.requireNonNull(config, "config");
        String trimmedPat = pat == null ? "" : pat.trim();
        String sealedPat;
        if (trimmedPat.isEmpty()) {
            sealedPat = "";
        } else {
            try {
                sealedPat = sealer.seal(trimmedPat);
            } catch (Exception ex) {
                return false;
            }
            if (sealedPat == null || sealedPat.isEmpty() || sealedPat.indexOf(':') <= 0) {
                return false;
            }
        }
        return backend.putBatch(
                config.getRepository(),
                config.getBranch(),
                config.getVaultPath(),
                sealedPat);
    }

    /**
     * Loads the saved GitHub sync configuration and unseals the stored PAT, or returns {@code null}
     * if no valid configuration is stored.
     */
    public SavedCredentials load() {
        String repo = backend.getString(KEY_REPOSITORY, "");
        if (repo == null || repo.trim().isEmpty()) {
            return null;
        }
        String branch = backend.getString(KEY_BRANCH, VaultGitHubConfig.DEFAULT_BRANCH);
        String vaultPath = backend.getString(KEY_VAULT_PATH, VaultGitHubConfig.DEFAULT_VAULT_PATH);
        VaultGitHubConfig config;
        try {
            config = new VaultGitHubConfig(repo, branch, vaultPath);
        } catch (IllegalArgumentException ex) {
            return null;
        }
        String sealedPat = backend.getString(KEY_SEALED_PAT, "");
        String unsealedPat = "";
        if (sealedPat != null && !sealedPat.isEmpty()) {
            try {
                String opened = sealer.open(sealedPat);
                unsealedPat = opened == null ? "" : opened;
            } catch (Exception ex) {
                unsealedPat = "";
            }
        }
        return new SavedCredentials(config, unsealedPat);
    }

    /** Clears all stored GitHub sync settings, sealed PAT, and tracked remote SHAs. */
    public boolean clear() {
        return backend.clearAll();
    }

    /** Returns the last known remote blob SHA for the configured vault file, or {@code ""} if none. */
    public String getTrackedBlobSha(VaultGitHubConfig config) {
        Objects.requireNonNull(config, "config");
        String raw = backend.getString(KEY_TRACKED_SHAS, "");
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        try {
            JSONObject map = new JSONObject(raw);
            return map.optString(config.fileTrackingKey(), "");
        } catch (Exception ex) {
            return "";
        }
    }

    /** Persists the last known remote blob SHA for the configured vault file. */
    public boolean setTrackedBlobSha(VaultGitHubConfig config, String blobSha) {
        Objects.requireNonNull(config, "config");
        JSONObject map;
        String raw = backend.getString(KEY_TRACKED_SHAS, "");
        try {
            map = (raw == null || raw.isEmpty()) ? new JSONObject() : new JSONObject(raw);
        } catch (Exception ex) {
            map = new JSONObject();
        }
        try {
            if (blobSha == null || blobSha.trim().isEmpty()) {
                map.remove(config.fileTrackingKey());
            } else {
                map.put(config.fileTrackingKey(), blobSha.trim());
            }
            return backend.putString(KEY_TRACKED_SHAS, map.toString());
        } catch (Exception ex) {
            return false;
        }
    }

    static String encodeSealed(byte[] iv, byte[] ciphertext) {
        Base64.Encoder encoder = Base64.getEncoder();
        return encoder.encodeToString(iv) + ":" + encoder.encodeToString(ciphertext);
    }

    static byte[][] decodeSealed(String sealed) throws GeneralSecurityException {
        if (sealed == null || sealed.isEmpty()) {
            throw new GeneralSecurityException("Empty sealed secret");
        }
        int split = sealed.indexOf(':');
        if (split <= 0 || split == sealed.length() - 1) {
            throw new GeneralSecurityException("Malformed sealed secret");
        }
        try {
            Base64.Decoder decoder = Base64.getDecoder();
            byte[] iv = decoder.decode(sealed.substring(0, split));
            byte[] ciphertext = decoder.decode(sealed.substring(split + 1));
            if (iv.length == 0 || ciphertext.length == 0) {
                throw new GeneralSecurityException("Empty IV or ciphertext");
            }
            return new byte[][]{iv, ciphertext};
        } catch (IllegalArgumentException ex) {
            throw new GeneralSecurityException("Invalid Base64 in sealed secret", ex);
        }
    }

    /** Production sealer backed by AndroidKeyStore AES/GCM/NoPadding (128-bit auth tag). */
    static final class AndroidKeyStoreSealer implements SecretSealer {

        private SecretKey key() throws Exception {
            KeyStore store = KeyStore.getInstance(KEYSTORE_PROVIDER);
            store.load(null);
            Key existing = store.getKey(KEY_ALIAS, null);
            if (existing instanceof SecretKey) {
                return (SecretKey) existing;
            }
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
            generator.init(new KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false)
                    .build());
            return generator.generateKey();
        }

        @Override
        public String seal(String plaintext) throws Exception {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return encodeSealed(cipher.getIV(), encrypted);
        }

        @Override
        public String open(String sealed) throws Exception {
            byte[][] parts = decodeSealed(sealed);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(GCM_TAG_BITS, parts[0]));
            return new String(cipher.doFinal(parts[1]), StandardCharsets.UTF_8);
        }
    }

    private static final class SharedPrefsBackend implements KeyValueBackend {
        private final Context appContext;

        SharedPrefsBackend(Context appContext) {
            this.appContext = appContext;
        }

        private SharedPreferences prefs() {
            return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }

        @Override
        public String getString(String key, String defaultValue) {
            return prefs().getString(key, defaultValue);
        }

        @Override
        public boolean putBatch(String repository, String branch, String vaultPath, String sealedPat) {
            return prefs().edit()
                    .putString(KEY_REPOSITORY, repository)
                    .putString(KEY_BRANCH, branch)
                    .putString(KEY_VAULT_PATH, vaultPath)
                    .putString(KEY_SEALED_PAT, sealedPat)
                    .commit();
        }

        @Override
        public boolean putString(String key, String value) {
            return prefs().edit().putString(key, value).commit();
        }

        @Override
        public boolean clearAll() {
            return prefs().edit().clear().commit();
        }
    }
}
