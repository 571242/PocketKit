package cn.xianhua.pocketkit.llm;

import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps {@link LlmProfile} records to and from {@link VaultEntry} items inside a
 * {@link VaultDocument} without altering {@link VaultDocument#SCHEMA_VERSION} or
 * existing {@code CREDENTIAL}, {@code SECURE_NOTE}, and {@code TOTP} entry schemas.
 *
 * <p>LLM profiles are stored as {@link VaultEntry.Type#CREDENTIAL} entries tagged with
 * {@link #FIELD_KIND} = {@link #ENTRY_KIND} inside {@code customFields}, with the API key
 * stored in {@link VaultEntry#getPassword()} so {@link VaultEntry#toString()} never emits secrets.
 */
public final class LlmProfileMapper {

    public static final String VAULT_CATEGORY = "llm_profile";
    public static final String ENTRY_KIND = "llm_profile";
    public static final String SCHEMA_VERSION = "1";

    public static final String FIELD_KIND = "pk.kind";
    public static final String FIELD_SCHEMA_VERSION = "pk.llm.schema";
    public static final String FIELD_PROVIDER = "pk.llm.provider";
    public static final String FIELD_MODEL = "pk.llm.model";
    public static final String FIELD_ORGANIZATION = "pk.llm.organization";
    public static final String FIELD_API_VERSION = "pk.llm.apiVersion";
    public static final String FIELD_TIMEOUT_MS = "pk.llm.timeoutMs";
    public static final String FIELD_EXTRA_HEADERS = "pk.llm.extraHeaders";

    private LlmProfileMapper() {
    }

    /**
     * Returns {@code true} if {@code entry} is an LLM profile record created by this mapper.
     * Regular {@code CREDENTIAL}, {@code SECURE_NOTE}, and {@code TOTP} entries return {@code false}.
     */
    public static boolean isLlmProfileEntry(VaultEntry entry) {
        if (entry == null || entry.getType() != VaultEntry.Type.CREDENTIAL) {
            return false;
        }
        return ENTRY_KIND.equals(entry.getCustomFields().get(FIELD_KIND));
    }

    /**
     * Serializes an {@link LlmProfile} into a {@link VaultEntry}.
     *
     * @throws VaultException if {@code profile} is null, ephemeral, wiped, or cannot be serialized
     */
    public static VaultEntry toVaultEntry(LlmProfile profile) throws VaultException {
        if (profile == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "LLM profile must not be null");
        }
        if (profile.isEphemeral()) {
            throw new VaultException(
                    VaultException.ErrorCode.INVALID_FORMAT,
                    "Ephemeral LLM profiles cannot be persisted to the vault");
        }
        if (profile.isWiped()) {
            throw new VaultException(
                    VaultException.ErrorCode.AUTHENTICATION_FAILED,
                    "LLM profile secret has been cleared");
        }

        char[] apiKeyChars = profile.copyApiKeyChars();
        try {
            String apiKey = apiKeyChars.length == 0 ? "" : new String(apiKeyChars);
            String usernameSummary = !profile.getModel().isEmpty()
                    ? profile.getModel()
                    : profile.getProvider();

            VaultEntry.Builder builder = VaultEntry.newCredential(profile.getName())
                    .id(profile.getId())
                    .username(usernameSummary)
                    .password(apiKey)
                    .url(profile.getBaseUrl())
                    .category(VAULT_CATEGORY)
                    .notes(profile.getNotes())
                    .customField(FIELD_KIND, ENTRY_KIND)
                    .customField(FIELD_SCHEMA_VERSION, SCHEMA_VERSION)
                    .customField(FIELD_PROVIDER, profile.getProvider())
                    .customField(FIELD_MODEL, profile.getModel())
                    .customField(FIELD_TIMEOUT_MS, Integer.toString(profile.getTimeoutMs()))
                    .createdAtEpochMs(profile.getCreatedAtEpochMs())
                    .updatedAtEpochMs(profile.getUpdatedAtEpochMs())
                    .revision(profile.getRevision())
                    .deleted(profile.isDeleted());

            if (!profile.getOrganization().isEmpty()) {
                builder.customField(FIELD_ORGANIZATION, profile.getOrganization());
            }
            if (!profile.getApiVersion().isEmpty()) {
                builder.customField(FIELD_API_VERSION, profile.getApiVersion());
            }

            Map<String, String> headers = profile.getExtraHeaders();
            if (!headers.isEmpty()) {
                JSONObject headersJson = new JSONObject();
                try {
                    for (Map.Entry<String, String> header : headers.entrySet()) {
                        headersJson.put(header.getKey(), header.getValue());
                    }
                } catch (JSONException ex) {
                    throw new VaultException(
                            VaultException.ErrorCode.IO_ERROR,
                            "Failed to serialize LLM profile headers");
                }
                builder.customField(FIELD_EXTRA_HEADERS, headersJson.toString());
            }

            return builder.build();
        } finally {
            VaultKeyDerivation.wipe(apiKeyChars);
        }
    }

    /**
     * Deserializes a {@link VaultEntry} tagged as an LLM profile into an {@link LlmProfile}.
     */
    public static LlmProfile fromVaultEntry(VaultEntry entry) throws VaultException {
        if (!isLlmProfileEntry(entry)) {
            throw new VaultException(
                    VaultException.ErrorCode.CORRUPT_PAYLOAD,
                    "Vault entry is not an LLM profile");
        }
        Map<String, String> fields = entry.getCustomFields();
        String schema = fields.get(FIELD_SCHEMA_VERSION);
        if (!SCHEMA_VERSION.equals(schema)) {
            throw new VaultException(
                    VaultException.ErrorCode.UNSUPPORTED_VERSION,
                    "Unsupported LLM profile schema version");
        }

        int timeoutMs = parseTimeoutMs(fields.get(FIELD_TIMEOUT_MS));
        Map<String, String> extraHeaders = parseExtraHeaders(fields.get(FIELD_EXTRA_HEADERS));

        return LlmProfile.builder(entry.getTitle())
                .id(entry.getId())
                .provider(fields.get(FIELD_PROVIDER))
                .baseUrl(entry.getUrl())
                .model(fields.get(FIELD_MODEL))
                .apiKey(entry.getPassword())
                .organization(fields.get(FIELD_ORGANIZATION))
                .apiVersion(fields.get(FIELD_API_VERSION))
                .timeoutMs(timeoutMs)
                .extraHeaders(extraHeaders)
                .notes(entry.getNotes())
                .ephemeral(false)
                .createdAtEpochMs(entry.getCreatedAtEpochMs())
                .updatedAtEpochMs(entry.getUpdatedAtEpochMs())
                .revision(entry.getRevision())
                .deleted(entry.isDeleted())
                .build();
    }

    /**
     * Extracts all LLM profile records from {@code document}, leaving non-LLM entries untouched.
     */
    public static List<LlmProfile> extractProfiles(VaultDocument document, boolean includeDeleted)
            throws VaultException {
        if (document == null) {
            return Collections.emptyList();
        }
        List<LlmProfile> profiles = new ArrayList<>();
        for (VaultEntry entry : document.getEntries()) {
            if (!isLlmProfileEntry(entry)) {
                continue;
            }
            if (!includeDeleted && entry.isDeleted()) {
                continue;
            }
            profiles.add(fromVaultEntry(entry));
        }
        return Collections.unmodifiableList(profiles);
    }

    private static int parseTimeoutMs(String raw) throws VaultException {
        if (raw == null || raw.isEmpty()) {
            return LlmProfile.DEFAULT_TIMEOUT_MS;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed <= 0) {
                throw new VaultException(
                        VaultException.ErrorCode.CORRUPT_PAYLOAD,
                        "Invalid LLM profile timeout value");
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new VaultException(
                    VaultException.ErrorCode.CORRUPT_PAYLOAD,
                    "Malformed LLM profile timeout value");
        }
    }

    private static Map<String, String> parseExtraHeaders(String rawJson) throws VaultException {
        if (rawJson == null || rawJson.isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            JSONObject obj = new JSONObject(rawJson);
            Map<String, String> headers = new LinkedHashMap<>();
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (key != null && !key.trim().isEmpty()) {
                    headers.put(key.trim(), obj.optString(key, ""));
                }
            }
            return headers;
        } catch (JSONException ex) {
            throw new VaultException(
                    VaultException.ErrorCode.CORRUPT_PAYLOAD,
                    "Malformed LLM profile headers JSON");
        }
    }
}
