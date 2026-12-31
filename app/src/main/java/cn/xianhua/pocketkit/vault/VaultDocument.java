package cn.xianhua.pocketkit.vault;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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

    public VaultDocument withUpdatedEntry(VaultEntry updated) {
        Objects.requireNonNull(updated, "updated");
        List<VaultEntry> next = new ArrayList<>(entries.size());
        boolean replaced = false;
        for (VaultEntry existing : entries) {
            if (existing.getId().equals(updated.getId())) {
                next.add(updated);
                replaced = true;
            } else {
                next.add(existing);
            }
        }
        if (!replaced) {
            next.add(updated);
        }
        return withEntries(next);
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
