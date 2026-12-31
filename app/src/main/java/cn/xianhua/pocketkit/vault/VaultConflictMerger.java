package cn.xianhua.pocketkit.vault;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Non-destructive entry-level merger for resolving concurrent vault edits across devices.
 *
 * <p>Guarantees that no entry from either local or remote vault is silently deleted:
 * <ul>
 *   <li>Entries present only locally or only remotely are kept.</li>
 *   <li>Entries with the same {@code id} and identical content are deduplicated.</li>
 *   <li>Entries with the same {@code id} and divergent content keep the newer version (by
 *       {@code updatedAtEpochMs}, breaking ties by higher {@code revision}) and preserve the
 *       divergent version as a separate conflict-copy entry with a new UUID.</li>
 * </ul>
 */
public final class VaultConflictMerger {

    public static final String CONFLICT_COPY_SUFFIX = " (Conflict Copy)";

    private VaultConflictMerger() {
    }

    public static final class MergeResult {
        private final VaultDocument mergedDocument;
        private final int localOnlyCount;
        private final int remoteOnlyCount;
        private final int identicalCount;
        private final List<VaultEntry> preservedConflictCopies;

        MergeResult(
                VaultDocument mergedDocument,
                int localOnlyCount,
                int remoteOnlyCount,
                int identicalCount,
                List<VaultEntry> preservedConflictCopies) {
            this.mergedDocument = mergedDocument;
            this.localOnlyCount = localOnlyCount;
            this.remoteOnlyCount = remoteOnlyCount;
            this.identicalCount = identicalCount;
            this.preservedConflictCopies = Collections.unmodifiableList(
                    new ArrayList<>(preservedConflictCopies));
        }

        public VaultDocument getMergedDocument() {
            return mergedDocument;
        }

        public int getLocalOnlyCount() {
            return localOnlyCount;
        }

        public int getRemoteOnlyCount() {
            return remoteOnlyCount;
        }

        public int getIdenticalCount() {
            return identicalCount;
        }

        public List<VaultEntry> getPreservedConflictCopies() {
            return preservedConflictCopies;
        }
    }

    public static MergeResult merge(VaultDocument local, VaultDocument remote) {
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(remote, "remote");

        Map<String, VaultEntry> localById = new LinkedHashMap<>();
        for (VaultEntry entry : local.getEntries()) {
            localById.put(entry.getId(), entry);
        }
        Map<String, VaultEntry> remoteById = new LinkedHashMap<>();
        for (VaultEntry entry : remote.getEntries()) {
            remoteById.put(entry.getId(), entry);
        }

        List<VaultEntry> merged = new ArrayList<>();
        List<VaultEntry> conflictCopies = new ArrayList<>();
        int localOnly = 0;
        int remoteOnly = 0;
        int identical = 0;

        for (Map.Entry<String, VaultEntry> item : localById.entrySet()) {
            String id = item.getKey();
            VaultEntry localEntry = item.getValue();
            VaultEntry remoteEntry = remoteById.get(id);
            if (remoteEntry == null) {
                merged.add(localEntry);
                localOnly++;
            } else if (sameContent(localEntry, remoteEntry)) {
                merged.add(pickNewer(localEntry, remoteEntry));
                identical++;
            } else {
                VaultEntry winner = pickNewer(localEntry, remoteEntry);
                VaultEntry loser = (winner == localEntry) ? remoteEntry : localEntry;
                merged.add(winner);
                VaultEntry conflictCopy = loser.toBuilder()
                        .id(UUID.randomUUID().toString())
                        .title(appendConflictSuffix(loser.getTitle()))
                        .build();
                merged.add(conflictCopy);
                conflictCopies.add(conflictCopy);
            }
        }

        for (Map.Entry<String, VaultEntry> item : remoteById.entrySet()) {
            if (!localById.containsKey(item.getKey())) {
                merged.add(item.getValue());
                remoteOnly++;
            }
        }

        long nextRevision = Math.max(local.getRevision(), remote.getRevision()) + 1L;
        VaultDocument mergedDoc = local.withEntries(merged)
                .withRevision(nextRevision, System.currentTimeMillis());
        return new MergeResult(mergedDoc, localOnly, remoteOnly, identical, conflictCopies);
    }

    private static VaultEntry pickNewer(VaultEntry a, VaultEntry b) {
        if (a.getUpdatedAtEpochMs() != b.getUpdatedAtEpochMs()) {
            return a.getUpdatedAtEpochMs() >= b.getUpdatedAtEpochMs() ? a : b;
        }
        return a.getRevision() >= b.getRevision() ? a : b;
    }

    static boolean sameContent(VaultEntry a, VaultEntry b) {
        return a.getType() == b.getType()
                && Objects.equals(a.getTitle(), b.getTitle())
                && Objects.equals(a.getUsername(), b.getUsername())
                && Objects.equals(a.getPassword(), b.getPassword())
                && Objects.equals(a.getUrl(), b.getUrl())
                && Objects.equals(a.getCategory(), b.getCategory())
                && Objects.equals(a.getNotes(), b.getNotes())
                && Objects.equals(a.getIssuer(), b.getIssuer())
                && Objects.equals(a.getAccount(), b.getAccount())
                && Objects.equals(a.getTotp(), b.getTotp())
                && a.isDeleted() == b.isDeleted()
                && Objects.equals(a.getCustomFields(), b.getCustomFields());
    }

    private static String appendConflictSuffix(String title) {
        String base = title == null ? "" : title;
        return base.endsWith(CONFLICT_COPY_SUFFIX) ? base : base + CONFLICT_COPY_SUFFIX;
    }
}
