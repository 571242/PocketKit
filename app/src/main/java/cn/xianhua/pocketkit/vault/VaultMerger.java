package cn.xianhua.pocketkit.vault;

import org.json.JSONException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic, commutative, and idempotent merger for concurrent {@link VaultDocument} edits.
 *
 * <p>Entries are matched by {@link VaultEntry#getId()} and resolved by:
 * <ol>
 *   <li>Higher {@link VaultEntry#getUpdatedAtEpochMs()} wins (applies uniformly to edits and {@code deleted} tombstones).</li>
 *   <li>Higher {@link VaultEntry#getRevision()} wins if timestamps are equal.</li>
 *   <li>{@code deleted == true} tombstone wins if timestamps and revisions are equal.</li>
 *   <li>Lexicographically greater canonical JSON representation breaks any remaining tie deterministically.</li>
 * </ol>
 */
public final class VaultMerger {

    private static final Comparator<VaultEntry> DETERMINISTIC_ORDER = (a, b) -> {
        int cmp = Long.compare(a.getCreatedAtEpochMs(), b.getCreatedAtEpochMs());
        if (cmp != 0) {
            return cmp;
        }
        return a.getId().compareTo(b.getId());
    };

    private VaultMerger() {
    }

    public static VaultDocument merge(VaultDocument local, VaultDocument remote) throws VaultException {
        if (local == null && remote == null) {
            return VaultDocument.createEmpty();
        }
        if (local == null) {
            return remote;
        }
        if (remote == null) {
            return local;
        }

        Map<String, VaultEntry> mergedById = new LinkedHashMap<>();
        for (VaultEntry entry : local.getEntries()) {
            VaultEntry existing = mergedById.get(entry.getId());
            mergedById.put(entry.getId(), existing == null ? entry : resolveConflict(existing, entry));
        }
        for (VaultEntry entry : remote.getEntries()) {
            VaultEntry existing = mergedById.get(entry.getId());
            mergedById.put(entry.getId(), existing == null ? entry : resolveConflict(existing, entry));
        }

        List<VaultEntry> sortedEntries = new ArrayList<>(mergedById.values());
        Collections.sort(sortedEntries, DETERMINISTIC_ORDER);

        String vaultId = pickDeterministicVaultId(local.getVaultId(), remote.getVaultId());
        long createdAt = minPositive(local.getCreatedAtEpochMs(), remote.getCreatedAtEpochMs());
        long updatedAt = Math.max(local.getUpdatedAtEpochMs(), remote.getUpdatedAtEpochMs());
        long maxRevision = Math.max(local.getRevision(), remote.getRevision());

        boolean localDiffers = !sortedEntries.equals(sortedCopy(local.getEntries()));
        boolean remoteDiffers = !sortedEntries.equals(sortedCopy(remote.getEntries()));
        long nextRevision = (localDiffers || remoteDiffers) ? maxRevision + 1L : maxRevision;

        return VaultDocument.create(vaultId, nextRevision, createdAt, updatedAt, sortedEntries);
    }

    static VaultEntry resolveConflict(VaultEntry a, VaultEntry b) throws VaultException {
        if (Objects.equals(a, b)) {
            return a;
        }
        if (a.getUpdatedAtEpochMs() != b.getUpdatedAtEpochMs()) {
            return a.getUpdatedAtEpochMs() > b.getUpdatedAtEpochMs() ? a : b;
        }
        if (a.getRevision() != b.getRevision()) {
            return a.getRevision() > b.getRevision() ? a : b;
        }
        if (a.isDeleted() != b.isDeleted()) {
            return a.isDeleted() ? a : b;
        }
        // Final deterministic tie-breaker so merge(a, b) == merge(b, a) in all cases.
        byte[] aBytes = null;
        byte[] bBytes = null;
        try {
            aBytes = a.toJson().toString().getBytes(StandardCharsets.UTF_8);
            bBytes = b.toJson().toString().getBytes(StandardCharsets.UTF_8);
            return compareUnsigned(aBytes, bBytes) >= 0 ? a : b;
        } catch (JSONException ex) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Failed to compare conflicting vault entries");
        } finally {
            VaultKeyDerivation.wipe(aBytes);
            VaultKeyDerivation.wipe(bBytes);
        }
    }

    private static List<VaultEntry> sortedCopy(List<VaultEntry> entries) {
        List<VaultEntry> copy = new ArrayList<>(entries);
        Collections.sort(copy, DETERMINISTIC_ORDER);
        return copy;
    }

    private static String pickDeterministicVaultId(String a, String b) {
        if (a == null || a.isEmpty()) {
            return b;
        }
        if (b == null || b.isEmpty()) {
            return a;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static long minPositive(long a, long b) {
        if (a <= 0L) return b;
        if (b <= 0L) return a;
        return Math.min(a, b);
    }

    private static int compareUnsigned(byte[] a, byte[] b) {
        int minLen = Math.min(a.length, b.length);
        for (int i = 0; i < minLen; i++) {
            int diff = (a[i] & 0xFF) - (b[i] & 0xFF);
            if (diff != 0) {
                return diff;
            }
        }
        return Integer.compare(a.length, b.length);
    }
}
