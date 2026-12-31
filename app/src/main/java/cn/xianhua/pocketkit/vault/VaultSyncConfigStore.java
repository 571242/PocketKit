package cn.xianhua.pocketkit.vault;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Base64;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Stores WebDAV vault sync configuration with passwords sealed via {@code AndroidKeyStore}
 * AES/GCM, matching the fail-closed credential sealing pattern in
 * {@link cn.xianhua.pocketkit.remote.RemoteStore}.
 *
 * <p>When the keystore is unavailable or sealing fails, {@link #save(VaultSyncConfig, String)}
 * refuses to write anything rather than falling back to plaintext.
 */
public final class VaultSyncConfigStore {

    private static final String PREFS = "pocketkit_vault_sync";
    private static final String KEY_CONFIG = "webdav_config";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS = "pocketkit_vault_sync_credentials";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int TAG_BITS = 128;

    /** Saved vault sync configuration together with its unsealed WebDAV password. */
    public static final class SavedConfig {
        public final VaultSyncConfig config;
        public final String password;

        public SavedConfig(VaultSyncConfig config, String password) {
            this.config = Objects.requireNonNull(config, "config");
            this.password = password == null ? "" : password;
        }
    }

    /** Abstraction over AES/GCM sealing so host JVM tests can verify fail-closed behavior. */
    interface SecretSealer {
        /** Returns sealed ciphertext ({@code base64(iv):base64(ct)}) or empty string on failure. */
        String seal(String plaintext);

        /** Unseals ciphertext back to plaintext, or returns empty string on failure. */
        String open(String sealed);
    }

    /** Abstraction over preference persistence for host JVM unit tests. */
    interface KeyValueStore {
        String getString(String key, String defaultValue);

        boolean putStringCommit(String key, String value);

        boolean removeCommit(String key);
    }

    private final KeyValueStore storage;
    private final SecretSealer sealer;

    public VaultSyncConfigStore(Context context) {
        this(new SharedPrefsKeyValueStore(context.getApplicationContext()),
                new AndroidKeyStoreSealer());
    }

    VaultSyncConfigStore(KeyValueStore storage, SecretSealer sealer) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
    }

    public SavedConfig load() {
        String raw = storage.getString(KEY_CONFIG, "");
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(raw);
            VaultSyncConfig config = VaultSyncConfig.builder()
                    .host(obj.optString("host", ""))
                    .port(obj.optInt("port", 443))
                    .basePath(obj.optString("basePath", ""))
                    .vaultPath(obj.optString("vaultPath", VaultSyncConfig.DEFAULT_VAULT_PATH))
                    .username(obj.optString("username", ""))
                    .allowCleartextHttp(obj.optBoolean("allowCleartextHttp", false))
                    .backupRetentionCount(obj.optInt("backupRetentionCount",
                            VaultSyncConfig.DEFAULT_BACKUP_RETENTION))
                    .lastSyncedEtag(obj.optString("lastSyncedEtag", ""))
                    .lastSyncedSha256(obj.optString("lastSyncedSha256", ""))
                    .weakConflictDetectionActive(obj.optBoolean("weakConflictDetectionActive", false))
                    .build();
            String sealedPassword = obj.optString("password", "");
            return new SavedConfig(config, sealer.open(sealedPassword));
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Persists the WebDAV sync config and seals {@code password} via {@code AndroidKeyStore}
     * AES/GCM.
     *
     * @return {@code false} if a non-empty password could not be sealed (fail-closed: nothing is
     * written).
     */
    public boolean save(VaultSyncConfig config, String password) {
        if (config == null) {
            return false;
        }
        try {
            String sealed = "";
            if (password != null && !password.isEmpty()) {
                sealed = sealer.seal(password);
                if (sealed == null || sealed.isEmpty()) {
                    // Fail closed: refuse to save rather than falling back to plaintext.
                    return false;
                }
            }
            JSONObject obj = new JSONObject()
                    .put("host", config.getHost())
                    .put("port", config.getPort())
                    .put("basePath", config.getBasePath())
                    .put("vaultPath", config.getVaultPath())
                    .put("username", config.getUsername())
                    .put("allowCleartextHttp", config.isAllowCleartextHttp())
                    .put("backupRetentionCount", config.getBackupRetentionCount())
                    .put("lastSyncedEtag", config.getLastSyncedEtag() == null ? "" : config.getLastSyncedEtag())
                    .put("lastSyncedSha256", config.getLastSyncedSha256() == null ? "" : config.getLastSyncedSha256())
                    .put("weakConflictDetectionActive", config.isWeakConflictDetectionActive())
                    .put("password", sealed);
            return storage.putStringCommit(KEY_CONFIG, obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public boolean clear() {
        return storage.removeCommit(KEY_CONFIG);
    }

    static String aesGcmSeal(SecretKey key, String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) return "";
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(cipher.getIV()) + ":"
                    + Base64.getEncoder().encodeToString(encrypted);
        } catch (Exception e) {
            return "";
        }
    }

    static String aesGcmOpen(SecretKey key, String sealed) {
        if (sealed == null || sealed.isEmpty()) return "";
        int split = sealed.indexOf(':');
        if (split <= 0) return "";
        try {
            byte[] iv = Base64.getDecoder().decode(sealed.substring(0, split));
            byte[] data = Base64.getDecoder().decode(sealed.substring(split + 1));
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static final class SharedPrefsKeyValueStore implements KeyValueStore {
        private final Context appContext;

        SharedPrefsKeyValueStore(Context appContext) {
            this.appContext = appContext;
        }

        private SharedPreferences prefs() {
            return appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        }

        @Override
        public String getString(String key, String defaultValue) {
            return prefs().getString(key, defaultValue);
        }

        @Override
        public boolean putStringCommit(String key, String value) {
            return prefs().edit().putString(key, value).commit();
        }

        @Override
        public boolean removeCommit(String key) {
            return prefs().edit().remove(key).commit();
        }
    }

    private static final class AndroidKeyStoreSealer implements SecretSealer {
        private SecretKey key() throws Exception {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            java.security.Key existing = store.getKey(ALIAS, null);
            if (existing instanceof SecretKey) {
                return (SecretKey) existing;
            }
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false)
                    .build());
            return generator.generateKey();
        }

        @Override
        public String seal(String plaintext) {
            if (plaintext == null || plaintext.isEmpty()) return "";
            try {
                return aesGcmSeal(key(), plaintext);
            } catch (Exception e) {
                return "";
            }
        }

        @Override
        public String open(String sealed) {
            if (sealed == null || sealed.isEmpty()) return "";
            try {
                return aesGcmOpen(key(), sealed);
            } catch (Exception e) {
                return "";
            }
        }
    }
}
