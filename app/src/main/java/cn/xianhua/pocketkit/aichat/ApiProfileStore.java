package cn.xianhua.pocketkit.aichat;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Persistent store for OpenAI-compatible API profiles with fail-closed {@code AndroidKeyStore}
 * AES/GCM credential sealing.
 *
 * <p>Matches the security contract of {@link cn.xianhua.pocketkit.vault.VaultSyncConfigStore}:
 * when a non-empty API key cannot be sealed, {@link #saveProfiles(List)} refuses to write
 * anything rather than falling back to plaintext.
 */
public final class ApiProfileStore {

    private static final String PREFS = "pocketkit_ai_api_profiles";
    private static final String KEY_PROFILES = "profiles_v1";
    private static final String KEY_SELECTED_ID = "selected_profile_id_v1";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS = "pocketkit_ai_api_credentials";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int TAG_BITS = 128;

    /** Abstraction over AES/GCM sealing so host JVM tests can verify fail-closed behavior. */
    public interface SecretSealer {
        String seal(String plaintext);

        String open(String sealed);
    }

    /** Abstraction over preference persistence for host JVM unit tests. */
    public interface KeyValueStore {
        String getString(String key, String defaultValue);

        boolean putStringCommit(String key, String value);

        boolean removeCommit(String key);
    }

    private final KeyValueStore storage;
    private final SecretSealer sealer;

    public ApiProfileStore(Context context) {
        this(new SharedPrefsKeyValueStore(context.getApplicationContext()),
                new AndroidKeyStoreSealer());
    }

    public ApiProfileStore(KeyValueStore storage, SecretSealer sealer) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
    }

    public List<ApiProfile> loadProfiles() {
        String raw = storage.getString(KEY_PROFILES, "");
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>();
        }
        List<ApiProfile> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) continue;
                String id = obj.optString("id", "");
                if (id.isEmpty()) id = newProfileId();
                String name = obj.optString("name", "");
                String baseUrl = obj.optString("baseUrl", "");
                String sealedKey = obj.optString("apiKey", "");
                String apiKey = sealedKey.isEmpty() ? "" : sealer.open(sealedKey);
                String defaultModel = obj.optString("defaultModel", ApiProfile.DEFAULT_MODEL);
                List<String> models = new ArrayList<>();
                JSONArray mArr = obj.optJSONArray("models");
                if (mArr != null) {
                    for (int j = 0; j < mArr.length(); j++) {
                        String m = mArr.optString(j, "").trim();
                        if (!m.isEmpty()) models.add(m);
                    }
                }
                if (!name.isEmpty() && !baseUrl.isEmpty()) {
                    out.add(new ApiProfile(id, name, baseUrl, apiKey, defaultModel, models));
                }
            }
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
        return out;
    }

    /**
     * Persists all profiles with API keys sealed via AES/GCM.
     *
     * @return {@code false} if any non-empty API key fails to seal (fail-closed: nothing written).
     */
    public boolean saveProfiles(List<ApiProfile> profiles) {
        if (profiles == null) {
            return false;
        }
        try {
            JSONArray array = new JSONArray();
            for (ApiProfile profile : profiles) {
                if (profile == null) continue;
                String sealed = "";
                if (!profile.apiKey.isEmpty()) {
                    sealed = sealer.seal(profile.apiKey);
                    if (sealed == null || sealed.isEmpty()) {
                        // Fail closed: refuse to persist rather than falling back to plaintext.
                        return false;
                    }
                }
                JSONArray modelsJson = new JSONArray();
                for (String m : profile.models) {
                    modelsJson.put(m);
                }
                JSONObject obj = new JSONObject()
                        .put("id", profile.id.isEmpty() ? newProfileId() : profile.id)
                        .put("name", profile.name)
                        .put("baseUrl", profile.baseUrl)
                        .put("apiKey", sealed)
                        .put("defaultModel", profile.defaultModel)
                        .put("models", modelsJson);
                array.put(obj);
            }
            return storage.putStringCommit(KEY_PROFILES, array.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public boolean upsertProfile(ApiProfile profile) {
        if (profile == null) return false;
        List<ApiProfile> current = loadProfiles();
        String targetId = profile.id.isEmpty() ? newProfileId() : profile.id;
        ApiProfile normalized = new ApiProfile(
                targetId, profile.name, profile.baseUrl, profile.apiKey, profile.defaultModel, profile.models);
        boolean replaced = false;
        for (int i = 0; i < current.size(); i++) {
            if (current.get(i).id.equals(targetId)) {
                current.set(i, normalized);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            current.add(normalized);
        }
        return saveProfiles(current);
    }

    public boolean deleteProfile(String profileId) {
        if (profileId == null || profileId.isEmpty()) return false;
        List<ApiProfile> current = loadProfiles();
        List<ApiProfile> kept = new ArrayList<>();
        boolean removed = false;
        for (ApiProfile p : current) {
            if (profileId.equals(p.id)) {
                removed = true;
            } else {
                kept.add(p);
            }
        }
        if (!removed) return false;
        return saveProfiles(kept);
    }

    public String getSelectedProfileId() {
        String id = storage.getString(KEY_SELECTED_ID, "");
        return id == null ? "" : id;
    }

    public void setSelectedProfileId(String profileId) {
        storage.putStringCommit(KEY_SELECTED_ID, profileId == null ? "" : profileId);
    }

    public static String newProfileId() {
        return "prof-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Starter templates offered when the user has not saved any profile yet. */
    public static List<ApiProfile> defaultTemplates() {
        List<ApiProfile> list = new ArrayList<>();
        list.add(new ApiProfile(
                "tpl-openai",
                "OpenAI 兼容默认（请先编辑填入 Key）",
                ApiProfile.DEFAULT_BASE_URL,
                "",
                ApiProfile.DEFAULT_MODEL,
                Collections.singletonList(ApiProfile.DEFAULT_MODEL)));
        list.add(new ApiProfile(
                "tpl-ollama",
                "本机 Ollama (127.0.0.1:11434)",
                "http://127.0.0.1:11434/v1",
                "",
                "qwen2.5:7b",
                Collections.singletonList("qwen2.5:7b")));
        return list;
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
