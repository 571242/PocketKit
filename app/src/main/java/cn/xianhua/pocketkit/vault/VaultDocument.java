package cn.xianhua.pocketkit.vault;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Decrypted JSON payload model for a {@code PKV1} vault.
 *
 * <p>Carries a stable {@code vaultId}, schema version, and monotonic {@code revision}
 * for downstream cloud sync and conflict detection.
 */
public final class VaultDocument {

    public static final int SCHEMA_VERSION = 1;

    private static final String LEGACY_TOTP_CATEGORY = "totp";
    private static final String LEGACY_FIELD_SECRET = "totp_secret";
    private static final String LEGACY_FIELD_ISSUER = "totp_issuer";
    private static final String LEGACY_FIELD_DIGITS = "totp_digits";
    private static final String LEGACY_FIELD_PERIOD = "totp_period";
    private static final String LEGACY_FIELD_ALGORITHM = "totp_algorithm";

    private final int schemaVersion;
    private final String vaultId;
    private final long revision;
    private final long createdAtEpochMs;
    private final long updatedAtEpochMs;
    private final List<VaultEntry> entries;

    private VaultDocument(
            int schemaVersion,
            String vaultId,
            long revision,
            long createdAtEpochMs,
            long updatedAtEpochMs,
            List<VaultEntry> entries) {
        this.schemaVersion = schemaVersion;
        this.vaultId = vaultId;
        this.revision = revision;
        this.createdAtEpochMs = createdAtEpochMs;
        this.updatedAtEpochMs = updatedAtEpochMs;
        this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
    }

    public static VaultDocument createEmpty() {
        long now = System.currentTimeMillis();
        return new VaultDocument(
                SCHEMA_VERSION,
                UUID.randomUUID().toString(),
                1L,
                now,
                now,
                Collections.emptyList());
    }

    public static VaultDocument of(List<VaultEntry> entries) {
        long now = System.currentTimeMillis();
        return new VaultDocument(
                SCHEMA_VERSION,
                UUID.randomUUID().toString(),
                1L,
                now,
                now,
                entries == null ? Collections.emptyList() : entries);
    }

    public static VaultDocument create(
            String vaultId,
            long revision,
            long createdAtEpochMs,
            long updatedAtEpochMs,
            List<VaultEntry> entries) {
        String resolvedId = (vaultId == null || vaultId.isEmpty()) ? UUID.randomUUID().toString() : vaultId;
        return new VaultDocument(
                SCHEMA_VERSION,
                resolvedId,
                Math.max(1L, revision),
                createdAtEpochMs,
                updatedAtEpochMs,
                entries == null ? Collections.emptyList() : entries);
    }

    public VaultDocument withEntries(List<VaultEntry> updatedEntries) {
        return new VaultDocument(
                schemaVersion,
                vaultId,
                revision,
                createdAtEpochMs,
                System.currentTimeMillis(),
                updatedEntries == null ? Collections.emptyList() : updatedEntries);
    }

    public VaultDocument withAddedEntry(VaultEntry entry) {
        Objects.requireNonNull(entry, "entry");
        List<VaultEntry> next = new ArrayList<>(entries.size() + 1);
        next.addAll(entries);
        next.add(entry);
        return withEntries(next);
    }

    public VaultEntry findEntryById(String entryId) {
        if (entryId == null || entryId.isEmpty()) {
            return null;
        }
        for (VaultEntry entry : entries) {
            if (entryId.equals(entry.getId())) {
                return entry;
            }
        }
        return null;
    }

    public VaultDocument withUpsertedEntry(VaultEntry entry) {
        Objects.requireNonNull(entry, "entry");
        List<VaultEntry> next = new ArrayList<>(entries.size() + 1);
        boolean replaced = false;
        for (VaultEntry existing : entries) {
            if (existing.getId().equals(entry.getId())) {
                next.add(entry);
                replaced = true;
            } else {
                next.add(existing);
            }
        }
        if (!replaced) {
            next.add(entry);
        }
        return withEntries(next);
    }

    public VaultDocument withUpdatedEntry(VaultEntry updated) {
        Objects.requireNonNull(updated, "updated");
        return withUpsertedEntry(updated);
    }

    public VaultDocument withRemovedEntry(String entryId) {
        if (entryId == null || entryId.isEmpty()) {
            return this;
        }
        List<VaultEntry> next = new ArrayList<>(entries.size());
        for (VaultEntry existing : entries) {
            if (!entryId.equals(existing.getId())) {
                next.add(existing);
            }
        }
        return withEntries(next);
    }

    public VaultDocument withDeletedEntry(String entryId, long deletedAtEpochMs) {
        Objects.requireNonNull(entryId, "entryId");
        List<VaultEntry> next = new ArrayList<>(entries.size());
        for (VaultEntry existing : entries) {
            if (existing.getId().equals(entryId)) {
                next.add(existing.markDeleted(deletedAtEpochMs));
            } else {
                next.add(existing);
            }
        }
        return withEntries(next);
    }

    /**
     * Adds a canonical standalone {@link VaultEntry.Type#TOTP} entry to this vault document.
     */
    public VaultDocument withAddedTotpEntry(String issuer, String account, TotpConfig totp) {
        return withAddedTotpEntry(issuer, account, "", totp);
    }

    /**
     * Adds a canonical standalone {@link VaultEntry.Type#TOTP} entry with an optional vault category.
     */
    public VaultDocument withAddedTotpEntry(String issuer, String account, String category, TotpConfig totp) {
        Objects.requireNonNull(totp, "totp");
        VaultEntry entry = VaultEntry.newTotp(issuer, account, totp)
                .category(category == null ? "" : category.trim())
                .build();
        return withAddedEntry(entry);
    }

    /**
     * Updates an active TOTP entry (standalone {@link VaultEntry.Type#TOTP} or a
     * {@link VaultEntry.Type#CREDENTIAL} with an attached {@link TotpConfig}) while preserving
     * entry ID, creation timestamp, and custom fields, and incrementing the entry {@code revision}.
     *
     * <p>Returns {@code this} unchanged if no active matching entry is found.
     */
    public VaultDocument withUpdatedTotpEntry(
            String entryId,
            String issuer,
            String account,
            String category,
            String notes,
            TotpConfig totp,
            long updatedAtEpochMs) {
        Objects.requireNonNull(entryId, "entryId");
        Objects.requireNonNull(totp, "totp");
        String safeIssuer = issuer == null ? "" : issuer.trim();
        String safeAccount = account == null ? "" : account.trim();
        String safeCategory = category == null ? "" : category.trim();
        List<VaultEntry> next = new ArrayList<>(entries.size());
        boolean changed = false;
        for (VaultEntry existing : entries) {
            if (existing.getId().equals(entryId) && !existing.isDeleted()) {
                if (existing.getType() == VaultEntry.Type.TOTP) {
                    String resolvedTitle = !safeIssuer.isEmpty()
                            ? safeIssuer
                            : (!safeAccount.isEmpty() ? safeAccount : existing.getTitle());
                    next.add(existing.toBuilder()
                            .title(resolvedTitle)
                            .issuer(safeIssuer)
                            .account(safeAccount)
                            .category(safeCategory)
                            .notes(notes == null ? existing.getNotes() : notes)
                            .totp(totp)
                            .updatedAtEpochMs(updatedAtEpochMs)
                            .revision(existing.getRevision() + 1L)
                            .build());
                    changed = true;
                    continue;
                }
                if (existing.getType() == VaultEntry.Type.CREDENTIAL && existing.hasTotp()) {
                    next.add(existing.toBuilder()
                            .issuer(safeIssuer)
                            .account(safeAccount)
                            .category(safeCategory)
                            .notes(notes == null ? existing.getNotes() : notes)
                            .totp(totp)
                            .updatedAtEpochMs(updatedAtEpochMs)
                            .revision(existing.getRevision() + 1L)
                            .build());
                    changed = true;
                    continue;
                }
            }
            next.add(existing);
        }
        return changed ? withEntries(next) : this;
    }

    /**
     * Safely removes TOTP from the entry matching {@code entryId}:
     * <ul>
     *   <li>Standalone {@link VaultEntry.Type#TOTP} entries are tombstoned via
     *       {@link VaultEntry#markDeleted(long)}.</li>
     *   <li>{@link VaultEntry.Type#CREDENTIAL} entries with an attached {@link TotpConfig}
     *       have only {@code totp} cleared while preserving username, password, and other fields,
     *       updating {@code updatedAtEpochMs} and incrementing the entry {@code revision}.</li>
     * </ul>
     * Returns {@code this} unchanged if no matching entry has TOTP to remove.
     */
    public VaultDocument withRemovedTotp(String entryId, long updatedAtEpochMs) {
        Objects.requireNonNull(entryId, "entryId");
        List<VaultEntry> next = new ArrayList<>(entries.size());
        boolean changed = false;
        for (VaultEntry existing : entries) {
            if (existing.getId().equals(entryId) && !existing.isDeleted()) {
                if (existing.getType() == VaultEntry.Type.TOTP) {
                    next.add(existing.markDeleted(updatedAtEpochMs));
                    changed = true;
                    continue;
                }
                if (existing.getType() == VaultEntry.Type.CREDENTIAL && existing.hasTotp()) {
                    next.add(existing.toBuilder()
                            .totp(null)
                            .updatedAtEpochMs(updatedAtEpochMs)
                            .revision(existing.getRevision() + 1L)
                            .build());
                    changed = true;
                    continue;
                }
            }
            next.add(existing);
        }
        return changed ? withEntries(next) : this;
    }

    /**
     * Idempotently normalizes legacy {@code category="totp"} custom-field {@link VaultEntry.Type#CREDENTIAL}
     * entries into canonical {@link VaultEntry.Type#TOTP} entries.
     *
     * <p>Returns {@code this} unchanged when no legacy TOTP entries require migration so callers
     * can guard persistence and avoid unnecessary disk writes or revision increments.
     */
    public VaultDocument normalizeLegacyTotpEntries() {
        return normalizeLegacyTotpEntries(System.currentTimeMillis());
    }

    /**
     * Idempotently normalizes legacy {@code category="totp"} custom-field {@link VaultEntry.Type#CREDENTIAL}
     * entries into canonical {@link VaultEntry.Type#TOTP} entries using the provided timestamp.
     *
     * <p>Preserves each migrated entry's {@code id} and {@code createdAtEpochMs}, increments its
     * {@code revision}, and bumps the document {@code revision} when at least one entry is converted.
     * Returns {@code this} unchanged when no legacy entries are present.
     */
    public VaultDocument normalizeLegacyTotpEntries(long migrationEpochMs) {
        List<VaultEntry> next = null;
        for (int i = 0; i < entries.size(); i++) {
            VaultEntry existing = entries.get(i);
            VaultEntry migrated = tryMigrateLegacyTotpEntry(existing, migrationEpochMs);
            if (migrated != null) {
                if (next == null) {
                    next = new ArrayList<>(entries.size());
                    for (int j = 0; j < i; j++) {
                        next.add(entries.get(j));
                    }
                }
                next.add(migrated);
            } else if (next != null) {
                next.add(existing);
            }
        }
        if (next == null) {
            return this;
        }
        return new VaultDocument(
                schemaVersion,
                vaultId,
                revision + 1L,
                createdAtEpochMs,
                Math.max(migrationEpochMs, updatedAtEpochMs),
                next);
    }

    private static VaultEntry tryMigrateLegacyTotpEntry(VaultEntry existing, long migrationEpochMs) {
        if (existing == null || existing.isDeleted()) {
            return null;
        }
        if (existing.getType() != VaultEntry.Type.CREDENTIAL || existing.hasTotp()) {
            return null;
        }
        if (!LEGACY_TOTP_CATEGORY.equals(existing.getCategory())) {
            return null;
        }
        Map<String, String> fields = existing.getCustomFields();
        String rawSecret = fields.get(LEGACY_FIELD_SECRET);
        if (rawSecret == null || rawSecret.trim().isEmpty()) {
            return null;
        }
        // Strip legacy '=' padding characters so secrets accepted by the legacy decoder migrate cleanly.
        String strippedSecret = rawSecret.replace("=", "");
        int digits = parseLegacyDigits(fields.get(LEGACY_FIELD_DIGITS));
        int period = parseLegacyPeriod(fields.get(LEGACY_FIELD_PERIOD));
        TotpConfig totpConfig;
        try {
            TotpConfig.Algorithm algorithm = TotpConfig.Algorithm.fromWireValue(fields.get(LEGACY_FIELD_ALGORITHM));
            totpConfig = new TotpConfig(strippedSecret, algorithm, digits, period);
        } catch (VaultException ex) {
            return null;
        }
        String legacyIssuer = fields.get(LEGACY_FIELD_ISSUER);
        String issuer = (legacyIssuer != null && !legacyIssuer.trim().isEmpty())
                ? legacyIssuer.trim()
                : existing.getTitle();
        String account = existing.getUsername();

        VaultEntry.Builder builder = VaultEntry.newTotp(issuer, account, totpConfig)
                .id(existing.getId())
                .notes(existing.getNotes())
                .createdAtEpochMs(existing.getCreatedAtEpochMs())
                .updatedAtEpochMs(Math.max(migrationEpochMs, existing.getUpdatedAtEpochMs()))
                .revision(existing.getRevision() + 1L);
        for (Map.Entry<String, String> field : fields.entrySet()) {
            String key = field.getKey();
            if (!isLegacyTotpField(key)) {
                builder.customField(key, field.getValue());
            }
        }
        return builder.build();
    }

    private static boolean isLegacyTotpField(String key) {
        return LEGACY_FIELD_SECRET.equals(key)
                || LEGACY_FIELD_ISSUER.equals(key)
                || LEGACY_FIELD_DIGITS.equals(key)
                || LEGACY_FIELD_PERIOD.equals(key)
                || LEGACY_FIELD_ALGORITHM.equals(key);
    }

    private static int parseLegacyDigits(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return TotpConfig.DEFAULT_DIGITS;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return (parsed == 6 || parsed == 8) ? parsed : TotpConfig.DEFAULT_DIGITS;
        } catch (NumberFormatException ex) {
            return TotpConfig.DEFAULT_DIGITS;
        }
    }

    private static int parseLegacyPeriod(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return TotpConfig.DEFAULT_PERIOD_SECONDS;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed >= TotpConfig.MIN_PERIOD_SECONDS && parsed <= TotpConfig.MAX_PERIOD_SECONDS) {
                return parsed;
            }
            return TotpConfig.DEFAULT_PERIOD_SECONDS;
        } catch (NumberFormatException ex) {
            return TotpConfig.DEFAULT_PERIOD_SECONDS;
        }
    }

    public VaultDocument withRevision(long nextRevision, long updatedAtEpochMs) {
        return new VaultDocument(
                schemaVersion,
                vaultId,
                Math.max(1L, nextRevision),
                createdAtEpochMs,
                updatedAtEpochMs,
                entries);
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public String getVaultId() {
        return vaultId;
    }

    public long getRevision() {
        return revision;
    }

    public long getCreatedAtEpochMs() {
        return createdAtEpochMs;
    }

    public long getUpdatedAtEpochMs() {
        return updatedAtEpochMs;
    }

    public List<VaultEntry> getEntries() {
        return entries;
    }

    /**
     * Returns all non-deleted entries in this vault document.
     */
    public List<VaultEntry> getActiveEntries() {
        List<VaultEntry> active = new ArrayList<>();
        for (VaultEntry entry : entries) {
            if (!entry.isDeleted()) {
                active.add(entry);
            }
        }
        return Collections.unmodifiableList(active);
    }

    /**
     * Returns a unified list of active authenticator items combining standalone
     * {@code type: "totp"} entries and password/credential entries with an attached
     * {@code totp} sub-object.
     */
    public List<VaultAuthenticatorItem> listAuthenticatorItems() {
        List<VaultAuthenticatorItem> items = new ArrayList<>();
        for (VaultEntry entry : entries) {
            if (entry.isDeleted() || !entry.hasTotp()) {
                continue;
            }
            String issuer = !entry.getIssuer().isEmpty() ? entry.getIssuer() : entry.getTitle();
            String account = !entry.getAccount().isEmpty() ? entry.getAccount() : entry.getUsername();
            items.add(new VaultAuthenticatorItem(
                    entry.getId(),
                    entry.getType(),
                    issuer,
                    account,
                    entry.getTotp(),
                    entry.getCategory()));
        }
        return Collections.unmodifiableList(items);
    }

    /**
     * Serializes the vault document to UTF-8 JSON bytes.
     * Caller is responsible for wiping the returned byte array in a {@code finally} block.
     */
    public byte[] toJsonBytes() throws VaultException {
        try {
            JSONObject root = new JSONObject();
            root.put("schemaVersion", schemaVersion);
            root.put("vaultId", vaultId);
            root.put("revision", revision);
            root.put("createdAtEpochMs", createdAtEpochMs);
            root.put("updatedAtEpochMs", updatedAtEpochMs);
            JSONArray array = new JSONArray();
            for (VaultEntry entry : entries) {
                array.put(entry.toJson());
            }
            root.put("entries", array);
            return root.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to serialize vault document");
        }
    }

    public static VaultDocument fromJsonBytes(byte[] utf8Bytes) throws VaultException {
        if (utf8Bytes == null || utf8Bytes.length == 0) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Empty vault JSON payload");
        }
        try {
            JSONObject root = new JSONObject(new String(utf8Bytes, StandardCharsets.UTF_8));
            int schemaVersion = root.optInt("schemaVersion", -1);
            if (schemaVersion != SCHEMA_VERSION) {
                throw new VaultException(VaultException.ErrorCode.UNSUPPORTED_VERSION, "Unsupported vault payload schema version");
            }
            String vaultId = root.optString("vaultId", "");
            if (vaultId.isEmpty()) {
                throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Missing vaultId in vault payload");
            }
            long revision = root.optLong("revision", -1L);
            if (revision < 1L) {
                throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Invalid vault revision");
            }
            long createdAt = root.optLong("createdAtEpochMs", 0L);
            long updatedAt = root.optLong("updatedAtEpochMs", 0L);
            JSONArray array = root.optJSONArray("entries");
            if (array == null) {
                throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Missing entries array in vault payload");
            }
            List<VaultEntry> entries = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                entries.add(VaultEntry.fromJson(array.optJSONObject(i)));
            }
            return new VaultDocument(schemaVersion, vaultId, revision, createdAt, updatedAt, entries);
        } catch (VaultException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Failed to parse vault JSON payload");
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VaultDocument)) return false;
        VaultDocument that = (VaultDocument) o;
        return schemaVersion == that.schemaVersion
                && revision == that.revision
                && createdAtEpochMs == that.createdAtEpochMs
                && updatedAtEpochMs == that.updatedAtEpochMs
                && Objects.equals(vaultId, that.vaultId)
                && Objects.equals(entries, that.entries);
    }

    @Override
    public int hashCode() {
        return Objects.hash(schemaVersion, vaultId, revision, createdAtEpochMs, updatedAtEpochMs, entries);
    }

    @Override
    public String toString() {
        return "VaultDocument{vaultId='" + vaultId + "', schemaVersion=" + schemaVersion
                + ", revision=" + revision + ", entries=" + entries.size() + "}";
    }
}
