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
        return issuer;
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

        public VaultEntry build() {
            return new VaultEntry(this);
        }
    }
}
