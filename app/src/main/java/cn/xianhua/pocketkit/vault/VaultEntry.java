package cn.xianhua.pocketkit.vault;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A structured credential or secure-note entry inside a decrypted {@link VaultDocument}.
 *
 * <p>{@link #toString()} intentionally omits passwords, notes, and custom field values
 * so secrets are never leaked into logs or exception messages.
 */
public final class VaultEntry {

    public static final String FIELD_TOTP_DIGITS = "totp_digits";
    public static final String FIELD_TOTP_PERIOD = "totp_period";
    public static final String FIELD_TOTP_ALGORITHM = "totp_algorithm";
    public static final String FIELD_TAGS = "tags";

    public enum Type {
        CREDENTIAL("credential"),
        SECURE_NOTE("secure_note"),
        TOTP("totp");

        private final String wireValue;

        Type(String wireValue) {
            this.wireValue = wireValue;
        }

        public String getWireValue() {
            return wireValue;
        }

        public static Type fromWireValue(String value) throws VaultException {
            if ("credential".equals(value)) {
                return CREDENTIAL;
            }
            if ("secure_note".equals(value)) {
                return SECURE_NOTE;
            }
            if ("totp".equals(value)) {
                return TOTP;
            }
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Unknown vault entry type");
        }
    }

    private final String id;
    private final Type type;
    private final String title;
    private final String username;
    private final String password;
    private final String url;
    private final String category;
    private final String notes;
    private final String issuer;
    private final String account;
    private final TotpConfig totp;
    private final Map<String, String> customFields;
    private final long createdAtEpochMs;
    private final long updatedAtEpochMs;
    private final long revision;
    private final boolean deleted;

    private VaultEntry(Builder builder) {
        this.id = builder.id;
        this.type = builder.type;
        this.title = builder.title;
        this.username = builder.username;
        this.password = builder.password;
        this.url = builder.url;
        this.category = builder.category;
        this.notes = builder.notes;
        this.issuer = builder.issuer;
        this.account = builder.account;
        this.totp = builder.totp;
        this.customFields = Collections.unmodifiableMap(new LinkedHashMap<>(builder.customFields));
        this.createdAtEpochMs = builder.createdAtEpochMs;
        this.updatedAtEpochMs = builder.updatedAtEpochMs;
        this.revision = builder.revision;
        this.deleted = builder.deleted;
    }

    public static Builder newCredential(String title) {
        return new Builder(Type.CREDENTIAL, title);
    }

    public static Builder newSecureNote(String title) {
        return new Builder(Type.SECURE_NOTE, title);
    }

    public static Builder newTotp(String issuer) {
        String safeIssuer = issuer == null ? "" : issuer;
        return new Builder(Type.TOTP, safeIssuer)
                .issuer(safeIssuer)
                .totpDigits(TotpEngine.DEFAULT_DIGITS)
                .totpPeriodSeconds(TotpEngine.DEFAULT_PERIOD_SECONDS)
                .totpAlgorithm(TotpEngine.Algorithm.SHA1);
    }

    public static Builder newTotp(String issuer, String account, TotpConfig totp) {
        Objects.requireNonNull(totp, "totp");
        String safeIssuer = issuer == null ? "" : issuer;
        String safeAccount = account == null ? "" : account;
        String fallbackTitle = !safeIssuer.isEmpty() ? safeIssuer : safeAccount;
        return new Builder(Type.TOTP, fallbackTitle)
                .issuer(safeIssuer)
                .account(safeAccount)
                .totp(totp);
    }

    public Builder toBuilder() {
        Builder b = new Builder(type, title);
        b.id = id;
        b.username = username;
        b.password = password;
        b.url = url;
        b.category = category;
        b.notes = notes;
        b.issuer = issuer;
        b.account = account;
        b.totp = totp;
        b.customFields.putAll(customFields);
        b.createdAtEpochMs = createdAtEpochMs;
        b.updatedAtEpochMs = updatedAtEpochMs;
        b.revision = revision;
        b.deleted = deleted;
        return b;
    }

    public VaultEntry markDeleted(long deletedAtEpochMs) {
        return toBuilder()
                .deleted(true)
                .updatedAtEpochMs(deletedAtEpochMs)
                .revision(revision + 1L)
                .build();
    }

    public String getId() {
        return id;
    }

    public Type getType() {
        return type;
    }

    public String getTitle() {
        return title;
    }

    public String getUsername() {
        return username;
    }

    public String getPassword() {
        return password;
    }

    public String getUrl() {
        return url;
    }

    public String getCategory() {
        return category;
    }

    public String getNotes() {
        return notes;
    }

    public String getIssuer() {
        if (!issuer.isEmpty()) {
            return issuer;
        }
        return type == Type.TOTP ? title : "";
    }

    public String getAccount() {
        return account;
    }

    public TotpConfig getTotp() {
        return totp;
    }

    public boolean hasTotp() {
        return totp != null;
    }

    public Map<String, String> getCustomFields() {
        return customFields;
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

    public String getAccountName() {
        return !account.isEmpty() ? account : username;
    }

    public String getTotpSecret() {
        return totp != null ? totp.getSecret() : password;
    }

    public int getTotpDigits() {
        if (totp != null) {
            return totp.getDigits();
        }
        String raw = customFields.get(FIELD_TOTP_DIGITS);
        if (raw == null || raw.isEmpty()) {
            return TotpEngine.DEFAULT_DIGITS;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return (parsed == 6 || parsed == 8) ? parsed : TotpEngine.DEFAULT_DIGITS;
        } catch (NumberFormatException ex) {
            return TotpEngine.DEFAULT_DIGITS;
        }
    }

    public int getTotpPeriodSeconds() {
        if (totp != null) {
            return totp.getPeriod();
        }
        String raw = customFields.get(FIELD_TOTP_PERIOD);
        if (raw == null || raw.isEmpty()) {
            return TotpEngine.DEFAULT_PERIOD_SECONDS;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : TotpEngine.DEFAULT_PERIOD_SECONDS;
        } catch (NumberFormatException ex) {
            return TotpEngine.DEFAULT_PERIOD_SECONDS;
        }
    }

    public TotpEngine.Algorithm getTotpAlgorithm() {
        if (totp != null) {
            switch (totp.getAlgorithm()) {
                case SHA256:
                    return TotpEngine.Algorithm.SHA256;
                case SHA512:
                    return TotpEngine.Algorithm.SHA512;
                case SHA1:
                default:
                    return TotpEngine.Algorithm.SHA1;
            }
        }
        return TotpEngine.Algorithm.fromNameOrDefault(customFields.get(FIELD_TOTP_ALGORITHM));
    }

    public String getTags() {
        String raw = customFields.get(FIELD_TAGS);
        return raw == null ? "" : raw;
    }

    JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", id);
        obj.put("type", type.getWireValue());
        if (type == Type.TOTP) {
            obj.put("issuer", issuer);
            obj.put("account", account);
            if (totp != null) {
                obj.put("secret", totp.getSecret());
                obj.put("algorithm", totp.getAlgorithm().getWireValue());
                obj.put("digits", totp.getDigits());
                obj.put("period", totp.getPeriod());
            }
            if (!title.isEmpty()) {
                obj.put("title", title);
            }
            if (!category.isEmpty()) {
                obj.put("category", category);
            }
            if (!notes.isEmpty()) {
                obj.put("notes", notes);
            }
            if (!customFields.isEmpty()) {
                JSONObject fields = new JSONObject();
                for (Map.Entry<String, String> entry : customFields.entrySet()) {
                    fields.put(entry.getKey(), entry.getValue());
                }
                obj.put("customFields", fields);
            }
            obj.put("createdAt", createdAtEpochMs);
            obj.put("updatedAt", updatedAtEpochMs);
            obj.put("createdAtEpochMs", createdAtEpochMs);
            obj.put("updatedAtEpochMs", updatedAtEpochMs);
            obj.put("revision", revision);
            obj.put("deleted", deleted);
            return obj;
        }
        obj.put("title", title);
        obj.put("username", username);
        obj.put("password", password);
        obj.put("url", url);
        obj.put("category", category);
        obj.put("notes", notes);
        if (!issuer.isEmpty()) {
            obj.put("issuer", issuer);
        }
        if (!account.isEmpty()) {
            obj.put("account", account);
        }
        if (totp != null) {
            obj.put("totp", totp.toJson());
        }
        JSONObject fields = new JSONObject();
        for (Map.Entry<String, String> entry : customFields.entrySet()) {
            fields.put(entry.getKey(), entry.getValue());
        }
        obj.put("customFields", fields);
        obj.put("createdAtEpochMs", createdAtEpochMs);
        obj.put("updatedAtEpochMs", updatedAtEpochMs);
        obj.put("revision", revision);
        obj.put("deleted", deleted);
        return obj;
    }

    static VaultEntry fromJson(JSONObject obj) throws VaultException {
        if (obj == null) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Null vault entry");
        }
        try {
            String id = requireNonEmptyString(obj, "id");
            Type type = Type.fromWireValue(requireNonEmptyString(obj, "type"));
            String issuer = obj.optString("issuer", "");
            String account = obj.optString("account", "");
            String title = obj.optString("title", type == Type.TOTP ? (!issuer.isEmpty() ? issuer : account) : "");
            long createdAt = obj.has("createdAtEpochMs")
                    ? obj.optLong("createdAtEpochMs", 0L)
                    : obj.optLong("createdAt", 0L);
            long updatedAt = obj.has("updatedAtEpochMs")
                    ? obj.optLong("updatedAtEpochMs", 0L)
                    : obj.optLong("updatedAt", 0L);
            Builder builder = new Builder(type, title)
                    .id(id)
                    .username(obj.optString("username", ""))
                    .password(obj.optString("password", ""))
                    .url(obj.optString("url", ""))
                    .category(obj.optString("category", ""))
                    .notes(obj.optString("notes", ""))
                    .issuer(issuer)
                    .account(account)
                    .createdAtEpochMs(createdAt)
                    .updatedAtEpochMs(updatedAt)
                    .revision(obj.optLong("revision", 1L))
                    .deleted(obj.optBoolean("deleted", false));

            if (type == Type.TOTP) {
                JSONObject nestedTotp = obj.optJSONObject("totp");
                if (nestedTotp != null) {
                    builder.totp(TotpConfig.fromJson(nestedTotp));
                } else {
                    builder.totp(TotpConfig.fromJson(obj));
                }
            } else {
                JSONObject nestedTotp = obj.optJSONObject("totp");
                if (nestedTotp != null) {
                    builder.totp(TotpConfig.fromJson(nestedTotp));
                }
            }

            JSONObject fields = obj.optJSONObject("customFields");
            if (fields != null) {
                Iterator<String> keys = fields.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    builder.customField(key, fields.optString(key, ""));
                }
            }
            return builder.build();
        } catch (VaultException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Malformed vault entry JSON");
        }
    }

    private static String requireNonEmptyString(JSONObject obj, String key) throws VaultException {
        String value = obj.optString(key, "");
        if (value.isEmpty()) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Missing required vault entry field");
        }
        return value;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VaultEntry)) return false;
        VaultEntry that = (VaultEntry) o;
        return createdAtEpochMs == that.createdAtEpochMs
                && updatedAtEpochMs == that.updatedAtEpochMs
                && revision == that.revision
                && deleted == that.deleted
                && Objects.equals(id, that.id)
                && type == that.type
                && Objects.equals(title, that.title)
                && Objects.equals(username, that.username)
                && Objects.equals(password, that.password)
                && Objects.equals(url, that.url)
                && Objects.equals(category, that.category)
                && Objects.equals(notes, that.notes)
                && Objects.equals(issuer, that.issuer)
                && Objects.equals(account, that.account)
                && Objects.equals(totp, that.totp)
                && Objects.equals(customFields, that.customFields);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, type, title, username, password, url, category, notes,
                issuer, account, totp, customFields, createdAtEpochMs, updatedAtEpochMs, revision, deleted);
    }

    @Override
    public String toString() {
        return "VaultEntry{id='" + id + "', type=" + type + ", revision=" + revision
                + ", deleted=" + deleted + ", hasTotp=" + (totp != null) + ", redacted=true}";
    }

    public static final class Builder {
        private String id = UUID.randomUUID().toString();
        private final Type type;
        private String title;
        private String username = "";
        private String password = "";
        private String url = "";
        private String category = "";
        private String notes = "";
        private String issuer = "";
        private String account = "";
        private TotpConfig totp;
        private boolean totpFieldsModified = false;
        private final Map<String, String> customFields = new LinkedHashMap<>();
        private long createdAtEpochMs;
        private long updatedAtEpochMs;
        private long revision = 1L;
        private boolean deleted = false;

        private Builder(Type type, String title) {
            this.type = Objects.requireNonNull(type, "type");
            this.title = title == null ? "" : title;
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

        public Builder title(String title) {
            this.title = title == null ? "" : title;
            return this;
        }

        public Builder username(String username) {
            this.username = username == null ? "" : username;
            return this;
        }

        public Builder password(String password) {
            this.password = password == null ? "" : password;
            return this;
        }

        public Builder url(String url) {
            this.url = url == null ? "" : url;
            return this;
        }

        public Builder category(String category) {
            this.category = category == null ? "" : category;
            return this;
        }

        public Builder notes(String notes) {
            this.notes = notes == null ? "" : notes;
            return this;
        }

        public Builder issuer(String issuer) {
            this.issuer = issuer == null ? "" : issuer;
            return this;
        }

        public Builder account(String account) {
            this.account = account == null ? "" : account;
            return this;
        }

        public Builder totp(TotpConfig totp) {
            this.totp = totp;
            this.totpFieldsModified = false;
            return this;
        }

        public Builder deleted(boolean deleted) {
            this.deleted = deleted;
            return this;
        }

        public Builder customField(String key, String value) {
            if (key != null && !key.isEmpty()) {
                this.customFields.put(key, value == null ? "" : value);
            }
            return this;
        }

        public Builder customFields(Map<String, String> fields) {
            this.customFields.clear();
            if (fields != null) {
                for (Map.Entry<String, String> entry : fields.entrySet()) {
                    customField(entry.getKey(), entry.getValue());
                }
            }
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

        public Builder totpSecret(String base32Secret) {
            this.totpFieldsModified = true;
            return password(base32Secret);
        }

        public Builder totpDigits(int digits) {
            this.totpFieldsModified = true;
            int normalized = (digits == 8) ? 8 : TotpEngine.DEFAULT_DIGITS;
            return customField(FIELD_TOTP_DIGITS, Integer.toString(normalized));
        }

        public Builder totpPeriodSeconds(int periodSeconds) {
            this.totpFieldsModified = true;
            int normalized = periodSeconds > 0 ? periodSeconds : TotpEngine.DEFAULT_PERIOD_SECONDS;
            return customField(FIELD_TOTP_PERIOD, Integer.toString(normalized));
        }

        public Builder totpAlgorithm(TotpEngine.Algorithm algorithm) {
            this.totpFieldsModified = true;
            TotpEngine.Algorithm resolved = algorithm == null ? TotpEngine.Algorithm.SHA1 : algorithm;
            return customField(FIELD_TOTP_ALGORITHM, resolved.name());
        }

        public Builder tags(String tags) {
            if (tags == null || tags.trim().isEmpty()) {
                this.customFields.remove(FIELD_TAGS);
            } else {
                this.customFields.put(FIELD_TAGS, tags.trim());
            }
            return this;
        }

        public VaultEntry build() {
            if (type == Type.TOTP) {
                if (issuer.isEmpty() && !title.isEmpty()) {
                    issuer = title;
                }
                if (account.isEmpty() && !username.isEmpty()) {
                    account = username;
                }
                if (totp == null || totpFieldsModified) {
                    String candidateSecret = !password.isEmpty()
                            ? password
                            : (totp != null ? totp.getSecret() : "");
                    if (!candidateSecret.isEmpty()) {
                        int resolvedDigits = parseDigitsOrDefault(
                                customFields.get(FIELD_TOTP_DIGITS),
                                totp != null ? totp.getDigits() : TotpEngine.DEFAULT_DIGITS);
                        int resolvedPeriod = parsePeriodOrDefault(
                                customFields.get(FIELD_TOTP_PERIOD),
                                totp != null ? totp.getPeriod() : TotpEngine.DEFAULT_PERIOD_SECONDS);
                        TotpConfig.Algorithm resolvedAlg = resolveConfigAlgorithm(
                                customFields.get(FIELD_TOTP_ALGORITHM),
                                totp != null ? totp.getAlgorithm() : TotpConfig.Algorithm.SHA1);
                        try {
                            this.totp = new TotpConfig(candidateSecret, resolvedAlg, resolvedDigits, resolvedPeriod);
                        } catch (VaultException ignored) {
                            // Keep existing totp/password fallback if secret is not yet valid Base32.
                        }
                    }
                }
            }
            return new VaultEntry(this);
        }

        private static int parseDigitsOrDefault(String raw, int fallback) {
            if (raw == null || raw.trim().isEmpty()) {
                return fallback;
            }
            try {
                int parsed = Integer.parseInt(raw.trim());
                return (parsed == 6 || parsed == 8) ? parsed : fallback;
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }

        private static int parsePeriodOrDefault(String raw, int fallback) {
            if (raw == null || raw.trim().isEmpty()) {
                return fallback;
            }
            try {
                int parsed = Integer.parseInt(raw.trim());
                return (parsed >= TotpConfig.MIN_PERIOD_SECONDS && parsed <= TotpConfig.MAX_PERIOD_SECONDS)
                        ? parsed
                        : fallback;
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }

        private static TotpConfig.Algorithm resolveConfigAlgorithm(String raw, TotpConfig.Algorithm fallback) {
            if (raw == null || raw.trim().isEmpty()) {
                return fallback;
            }
            try {
                return TotpConfig.Algorithm.fromWireValue(raw);
            } catch (VaultException ex) {
                return fallback;
            }
        }
    }
}
