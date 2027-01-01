package cn.xianhua.pocketkit.llm;

import cn.xianhua.pocketkit.vault.VaultKeyDerivation;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Model representing an LLM API endpoint profile stored in the encrypted {@code PKV1} vault
 * or held ephemerally in memory for a session-only connectivity check.
 *
 * <p>{@link #toString()} and {@link Builder#toString()} intentionally omit API keys,
 * custom header values, and notes so secrets are never emitted to logs or exception messages.
 * Calling {@link #wipeSecret()} immediately zeroizes the internal API key {@code char[]}
 * buffer and clears custom header values.
 */
public final class LlmProfile {

    public static final String DEFAULT_PROVIDER = "openai_compatible";
    public static final int DEFAULT_TIMEOUT_MS = 30_000;

    private final String id;
    private final String name;
    private final String provider;
    private final String baseUrl;
    private final String model;
    private final char[] apiKeyChars;
    private final String organization;
    private final String apiVersion;
    private final int timeoutMs;
    private final Map<String, String> extraHeaders;
    private final String notes;
    private final boolean ephemeral;
    private final long createdAtEpochMs;
    private final long updatedAtEpochMs;
    private final long revision;
    private final boolean deleted;
    private boolean wiped;

    private LlmProfile(Builder builder) {
        this.id = builder.id;
        this.name = builder.name;
        this.provider = builder.provider;
        this.baseUrl = builder.baseUrl;
        this.model = builder.model;
        this.apiKeyChars = Arrays.copyOf(builder.apiKeyChars, builder.apiKeyChars.length);
        this.organization = builder.organization;
        this.apiVersion = builder.apiVersion;
        this.timeoutMs = builder.timeoutMs;
        this.extraHeaders = new LinkedHashMap<>(builder.extraHeaders);
        this.notes = builder.notes;
        this.ephemeral = builder.ephemeral;
        this.createdAtEpochMs = builder.createdAtEpochMs;
        this.updatedAtEpochMs = builder.updatedAtEpochMs;
        this.revision = builder.revision;
        this.deleted = builder.deleted;
        this.wiped = false;
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    /**
     * Creates a temporary session-only profile for quick API connectivity checks while the
     * vault is locked. Ephemeral profiles are rejected by {@link LlmProfileMapper} if a caller
     * attempts to persist them to disk.
     */
    public static LlmProfile ephemeral(String baseUrl, String model, char[] apiKey) {
        return new Builder("Temporary Session")
                .baseUrl(baseUrl)
                .model(model)
                .apiKey(apiKey)
                .ephemeral(true)
                .build();
    }

    public synchronized Builder toBuilder() {
        Builder b = new Builder(name);
        b.id = id;
        b.provider = provider;
        b.baseUrl = baseUrl;
        b.model = model;
        b.apiKey(wiped ? new char[0] : apiKeyChars);
        b.organization = organization;
        b.apiVersion = apiVersion;
        b.timeoutMs = timeoutMs;
        if (!wiped) {
            b.extraHeaders.putAll(extraHeaders);
        }
        b.notes = notes;
        b.ephemeral = ephemeral;
        b.createdAtEpochMs = createdAtEpochMs;
        b.updatedAtEpochMs = updatedAtEpochMs;
        b.revision = revision;
        b.deleted = deleted;
        return b;
    }

    public LlmProfile markDeleted(long deletedAtEpochMs) {
        return toBuilder()
                .deleted(true)
                .updatedAtEpochMs(deletedAtEpochMs)
                .revision(revision + 1L)
                .build();
    }

    /**
     * Zeroizes the internal API key {@code char[]} buffer and clears any custom headers
     * held by this profile instance.
     */
    public synchronized void wipeSecret() {
        if (!wiped) {
            VaultKeyDerivation.wipe(apiKeyChars);
            extraHeaders.clear();
            wiped = true;
        }
    }

    public synchronized boolean isWiped() {
        return wiped;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getProvider() {
        return provider;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getModel() {
        return model;
    }

    /**
     * Returns the API key as a String, or {@code ""} if no key is set or {@link #wipeSecret()}
     * has been called.
     */
    public synchronized String getApiKey() {
        if (wiped || apiKeyChars.length == 0) {
            return "";
        }
        return new String(apiKeyChars);
    }

    /**
     * Returns a defensive copy of the API key {@code char[]} buffer. Callers should wipe
     * the returned array via {@link VaultKeyDerivation#wipe(char[])} after use.
     */
    public synchronized char[] copyApiKeyChars() {
        if (wiped || apiKeyChars.length == 0) {
            return new char[0];
        }
        return Arrays.copyOf(apiKeyChars, apiKeyChars.length);
    }

    public synchronized boolean hasApiKey() {
        return !wiped && apiKeyChars.length > 0;
    }

    public String getOrganization() {
        return organization;
    }

    public String getApiVersion() {
        return apiVersion;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public synchronized Map<String, String> getExtraHeaders() {
        if (wiped || extraHeaders.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(extraHeaders));
    }

    public String getNotes() {
        return notes;
    }

    public boolean isEphemeral() {
        return ephemeral;
    }

    public long getCreatedAtEpochMs() {
        return createdAtEpochMs;
    }

    public long getUpdatedAtEpochMs() {
        return updatedAtEpochMs;
    }

    public long getRevision() {
        return revision;
    }

    public boolean isDeleted() {
        return deleted;
    }

    /** Package-private for unit test verification of memory zeroization. */
    synchronized char[] internalApiKeyBufferForTest() {
        return apiKeyChars;
    }

    @Override
    public synchronized boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof LlmProfile)) return false;
        LlmProfile that = (LlmProfile) o;
        synchronized (that) {
            return timeoutMs == that.timeoutMs
                    && ephemeral == that.ephemeral
                    && createdAtEpochMs == that.createdAtEpochMs
                    && updatedAtEpochMs == that.updatedAtEpochMs
                    && revision == that.revision
                    && deleted == that.deleted
                    && wiped == that.wiped
                    && Objects.equals(id, that.id)
                    && Objects.equals(name, that.name)
                    && Objects.equals(provider, that.provider)
                    && Objects.equals(baseUrl, that.baseUrl)
                    && Objects.equals(model, that.model)
                    && Arrays.equals(apiKeyChars, that.apiKeyChars)
                    && Objects.equals(organization, that.organization)
                    && Objects.equals(apiVersion, that.apiVersion)
                    && Objects.equals(extraHeaders, that.extraHeaders)
                    && Objects.equals(notes, that.notes);
        }
    }

    @Override
    public synchronized int hashCode() {
        int result = Objects.hash(id, name, provider, baseUrl, model, organization, apiVersion,
                timeoutMs, extraHeaders, notes, ephemeral, createdAtEpochMs, updatedAtEpochMs,
                revision, deleted, wiped);
        return 31 * result + Arrays.hashCode(apiKeyChars);
    }

    @Override
    public synchronized String toString() {
        return "LlmProfile{id='" + id + "', name='" + name + "', provider='" + provider
                + "', model='" + model + "', hasApiKey=" + (!wiped && apiKeyChars.length > 0)
                + ", extraHeaderCount=" + (wiped ? 0 : extraHeaders.size())
                + ", ephemeral=" + ephemeral + ", revision=" + revision
                + ", deleted=" + deleted + ", wiped=" + wiped + ", redacted=true}";
    }

    public static final class Builder {
        private String id = UUID.randomUUID().toString();
        private String name;
        private String provider = DEFAULT_PROVIDER;
        private String baseUrl = "";
        private String model = "";
        private char[] apiKeyChars = new char[0];
        private String organization = "";
        private String apiVersion = "";
        private int timeoutMs = DEFAULT_TIMEOUT_MS;
        private final Map<String, String> extraHeaders = new LinkedHashMap<>();
        private String notes = "";
        private boolean ephemeral = false;
        private long createdAtEpochMs;
        private long updatedAtEpochMs;
        private long revision = 1L;
        private boolean deleted = false;

        private Builder(String name) {
            this.name = name == null ? "" : name;
            long now = System.currentTimeMillis();
            this.createdAtEpochMs = now;
            this.updatedAtEpochMs = now;
        }

        public Builder id(String id) {
            if (id != null && !id.isEmpty()) {
                this.id = id;
            }
            return this;
        }

        public Builder name(String name) {
            this.name = name == null ? "" : name;
            return this;
        }

        public Builder provider(String provider) {
            this.provider = (provider == null || provider.trim().isEmpty())
                    ? DEFAULT_PROVIDER
                    : provider.trim();
            return this;
        }

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
            return this;
        }

        public Builder model(String model) {
            this.model = model == null ? "" : model.trim();
            return this;
        }

        public Builder apiKey(String apiKey) {
            VaultKeyDerivation.wipe(this.apiKeyChars);
            this.apiKeyChars = (apiKey == null || apiKey.isEmpty())
                    ? new char[0]
                    : apiKey.toCharArray();
            return this;
        }

        public Builder apiKey(char[] apiKey) {
            VaultKeyDerivation.wipe(this.apiKeyChars);
            this.apiKeyChars = (apiKey == null || apiKey.length == 0)
                    ? new char[0]
                    : Arrays.copyOf(apiKey, apiKey.length);
            return this;
        }

        public Builder organization(String organization) {
            this.organization = organization == null ? "" : organization.trim();
            return this;
        }

        public Builder apiVersion(String apiVersion) {
            this.apiVersion = apiVersion == null ? "" : apiVersion.trim();
            return this;
        }

        public Builder timeoutMs(int timeoutMs) {
            this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
            return this;
        }

        public Builder extraHeader(String headerName, String headerValue) {
            if (headerName != null && !headerName.trim().isEmpty()) {
                this.extraHeaders.put(headerName.trim(), headerValue == null ? "" : headerValue);
            }
            return this;
        }

        public Builder extraHeaders(Map<String, String> headers) {
            this.extraHeaders.clear();
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    extraHeader(entry.getKey(), entry.getValue());
                }
            }
            return this;
        }

        public Builder notes(String notes) {
            this.notes = notes == null ? "" : notes;
            return this;
        }

        public Builder ephemeral(boolean ephemeral) {
            this.ephemeral = ephemeral;
            return this;
        }

        public Builder createdAtEpochMs(long createdAtEpochMs) {
            this.createdAtEpochMs = createdAtEpochMs;
            return this;
        }

        public Builder updatedAtEpochMs(long updatedAtEpochMs) {
            this.updatedAtEpochMs = updatedAtEpochMs;
            return this;
        }

        public Builder revision(long revision) {
            this.revision = Math.max(1L, revision);
            return this;
        }

        public Builder deleted(boolean deleted) {
            this.deleted = deleted;
            return this;
        }

        public LlmProfile build() {
            return new LlmProfile(this);
        }

        @Override
        public String toString() {
            return "LlmProfile.Builder{id='" + id + "', name='" + name + "', provider='" + provider
                    + "', model='" + model + "', hasApiKey=" + (apiKeyChars.length > 0)
                    + ", extraHeaderCount=" + extraHeaders.size()
                    + ", ephemeral=" + ephemeral + ", redacted=true}";
        }
    }
}
