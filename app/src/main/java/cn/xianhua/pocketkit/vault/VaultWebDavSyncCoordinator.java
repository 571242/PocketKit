package cn.xianhua.pocketkit.vault;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Objects;

/**
 * Coordinates local {@link VaultStore} persistence with {@link VaultWebDavSyncClient}, surfacing
 * interactive three-way conflict resolution and encrypted snapshot recovery without silent data
 * loss.
 */
public final class VaultWebDavSyncCoordinator {

    /** User choice when a sync conflict is detected. */
    public enum ConflictResolutionChoice {
        /** Upload local vault and save the remote vault as an encrypted conflict copy. */
        KEEP_LOCAL_SAVE_REMOTE_COPY,
        /** Adopt remote vault locally and save the local vault as an encrypted conflict copy. */
        KEEP_REMOTE_SAVE_LOCAL_COPY,
        /** Decrypt both vaults with the master password, run non-destructive entry-level merge, and upload. */
        ENTRY_LEVEL_MERGE
    }

    /** Callback supplied by the UI to ask the user how to resolve a detected sync conflict. */
    public interface ConflictResolver {
        ConflictResolutionChoice resolve(VaultSyncConflictException conflict);
    }

    /** Summary of a completed vault sync or conflict resolution operation. */
    public static final class SyncOutcome {
        private final VaultSyncConfig updatedConfig;
        private final boolean conflictResolved;
        private final ConflictResolutionChoice resolutionChoice;
        private final String backupPath;
        private final String remoteConflictCopyPath;
        private final File localConflictCopyFile;
        private final VaultConflictMerger.MergeResult mergeResult;
        private final boolean weakConflictDetection;
        private final String securityWarning;

        SyncOutcome(
                VaultSyncConfig updatedConfig,
                boolean conflictResolved,
                ConflictResolutionChoice resolutionChoice,
                String backupPath,
                String remoteConflictCopyPath,
                File localConflictCopyFile,
                VaultConflictMerger.MergeResult mergeResult,
                boolean weakConflictDetection,
                String securityWarning) {
            this.updatedConfig = updatedConfig;
            this.conflictResolved = conflictResolved;
            this.resolutionChoice = resolutionChoice;
            this.backupPath = backupPath;
            this.remoteConflictCopyPath = remoteConflictCopyPath;
            this.localConflictCopyFile = localConflictCopyFile;
            this.mergeResult = mergeResult;
            this.weakConflictDetection = weakConflictDetection;
            this.securityWarning = securityWarning;
        }

        public VaultSyncConfig getUpdatedConfig() {
            return updatedConfig;
        }

        public boolean isConflictResolved() {
            return conflictResolved;
        }

        public ConflictResolutionChoice getResolutionChoice() {
            return resolutionChoice;
        }

        public String getBackupPath() {
            return backupPath;
        }

        public String getRemoteConflictCopyPath() {
            return remoteConflictCopyPath;
        }

        public File getLocalConflictCopyFile() {
            return localConflictCopyFile;
        }

        public VaultConflictMerger.MergeResult getMergeResult() {
            return mergeResult;
        }

        public boolean isWeakConflictDetection() {
            return weakConflictDetection;
        }

        public String getSecurityWarning() {
            return securityWarning;
        }
    }

    private VaultWebDavSyncCoordinator() {
    }

    /**
     * Pushes the local encrypted vault to WebDAV with conflict detection and backup rotation.
     *
     * <p>If a conflict is detected and {@code conflictResolver} is provided, invokes the resolver
     * and applies the user's chosen resolution without silently discarding either side's data. If
     * {@code conflictResolver} is {@code null}, rethrows {@link VaultSyncConflictException}.
     */
    public static SyncOutcome syncLocalToRemote(
            VaultStore localStore,
            VaultWebDavSyncClient client,
            VaultSyncConfig config,
            char[] masterPassword,
            File localConflictDir,
            ConflictResolver conflictResolver) throws IOException {
        Objects.requireNonNull(localStore, "localStore");
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(config, "config");

        byte[] localBytes = readLocalEncryptedVault(localStore);
        try {
            VaultWebDavSyncClient.UploadResult result = client.uploadWithBackupAndPruning(
                    config.getVaultPath(),
                    localBytes,
                    config.getLastSyncedEtag(),
                    config.getLastSyncedSha256(),
                    config.getBackupRetentionCount());
            VaultSyncConfig nextConfig = config.withSyncState(
                    result.getEtag(),
                    result.getContentSha256Hex(),
                    result.isWeakConflictDetection());
            return new SyncOutcome(
                    nextConfig,
                    false,
                    null,
                    result.getBackupPath(),
                    null,
                    null,
                    null,
                    result.isWeakConflictDetection(),
                    client.getSecurityWarning());
        } catch (VaultSyncConflictException conflict) {
            if (conflictResolver == null) {
                throw conflict;
            }
            ConflictResolutionChoice choice = conflictResolver.resolve(conflict);
            if (choice == null) {
                throw conflict;
            }
            return resolveConflict(
                    localStore,
                    client,
                    config,
                    masterPassword,
                    choice,
                    localConflictDir);
        }
    }

    /**
     * Executes one of the three interactive conflict resolution strategies without silent data
     * loss.
     */
    public static SyncOutcome resolveConflict(
            VaultStore localStore,
            VaultWebDavSyncClient client,
            VaultSyncConfig config,
            char[] masterPassword,
            ConflictResolutionChoice choice,
            File localConflictDir) throws IOException {
        Objects.requireNonNull(localStore, "localStore");
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(choice, "choice");

        String vaultPath = config.getVaultPath();
        byte[] localBytes = readLocalEncryptedVault(localStore);
        VaultWebDavSyncClient.DownloadedVaultBytes remote = client.downloadBytes(vaultPath);
        long now = System.currentTimeMillis();

        switch (choice) {
            case KEEP_LOCAL_SAVE_REMOTE_COPY: {
                String remoteCopyPath = client.writeBackupSnapshot(
                        vaultPath, remote.getBytes(), "vault-conflict-remote", now);
                File localCopyFile = writeLocalConflictCopy(
                        localConflictDir, "vault-conflict-remote", now, remote.getBytes());
                String backupPath = client.writeBackupSnapshot(
                        vaultPath, remote.getBytes(), "vault", now + 1L);
                VaultWebDavSyncClient.UploadResult uploaded = client.putConditional(
                        vaultPath,
                        localBytes,
                        remote.getEtag(),
                        false);
                client.pruneBackups(vaultPath, config.getBackupRetentionCount());
                VaultSyncConfig nextConfig = config.withSyncState(
                        uploaded.getEtag(),
                        uploaded.getContentSha256Hex(),
                        uploaded.isWeakConflictDetection());
                return new SyncOutcome(
                        nextConfig,
                        true,
                        choice,
                        backupPath,
                        remoteCopyPath,
                        localCopyFile,
                        null,
                        uploaded.isWeakConflictDetection(),
                        client.getSecurityWarning());
            }

            case KEEP_REMOTE_SAVE_LOCAL_COPY: {
                String remoteCopyPath = client.writeBackupSnapshot(
                        vaultPath, localBytes, "vault-conflict-local", now);
                File localCopyFile = writeLocalConflictCopy(
                        localConflictDir, "vault-conflict-local", now, localBytes);
                // Verify master password & decrypt/re-import remote vault atomically into localStore.
                localStore.importBackupBytes(remote.getBytes(), masterPassword);
                VaultSyncConfig nextConfig = config.withSyncState(
                        remote.getEtag(),
                        remote.getSha256Hex(),
                        remote.getEtag() == null);
                return new SyncOutcome(
                        nextConfig,
                        true,
                        choice,
                        null,
                        remoteCopyPath,
                        localCopyFile,
                        null,
                        remote.getEtag() == null,
                        client.getSecurityWarning());
            }

            case ENTRY_LEVEL_MERGE: {
                VaultDocument localDoc = localStore.unlock(masterPassword);
                VaultDocument remoteDoc = decryptDocument(remote.getBytes(), masterPassword);
                VaultConflictMerger.MergeResult mergeResult = VaultConflictMerger.merge(localDoc, remoteDoc);
                localStore.save(mergeResult.getMergedDocument(), masterPassword);
                byte[] mergedBytes = readLocalEncryptedVault(localStore);
                String backupPath = client.writeBackupSnapshot(vaultPath, remote.getBytes(), "vault", now);
                VaultWebDavSyncClient.UploadResult uploaded = client.putConditional(
                        vaultPath,
                        mergedBytes,
                        remote.getEtag(),
                        false);
                client.pruneBackups(vaultPath, config.getBackupRetentionCount());
                VaultSyncConfig nextConfig = config.withSyncState(
                        uploaded.getEtag(),
                        uploaded.getContentSha256Hex(),
                        uploaded.isWeakConflictDetection());
                return new SyncOutcome(
                        nextConfig,
                        true,
                        choice,
                        backupPath,
                        null,
                        null,
                        mergeResult,
                        uploaded.isWeakConflictDetection(),
                        client.getSecurityWarning());
            }

            default:
                throw new IllegalArgumentException("Unsupported conflict resolution choice: " + choice);
        }
    }

    /**
     * Downloads a timestamped encrypted snapshot from {@code backups/} and restores it locally
     * after verifying the master password via {@link VaultStore#importBackupBytes(byte[], char[])}.
     */
    public static VaultDocument restoreFromBackup(
            VaultStore localStore,
            VaultWebDavSyncClient client,
            String backupPath,
            char[] masterPassword) throws IOException {
        Objects.requireNonNull(localStore, "localStore");
        Objects.requireNonNull(client, "client");
        VaultWebDavSyncClient.DownloadedVaultBytes snapshot = client.downloadBytes(backupPath);
        return localStore.importBackupBytes(snapshot.getBytes(), masterPassword);
    }

    private static VaultDocument decryptDocument(byte[] encryptedBytes, char[] masterPassword)
            throws VaultException {
        byte[] plaintext = null;
        try {
            plaintext = Pkv1Envelope.decrypt(encryptedBytes, masterPassword);
            return VaultDocument.fromJsonBytes(plaintext);
        } finally {
            VaultKeyDerivation.wipe(plaintext);
        }
    }

    private static byte[] readLocalEncryptedVault(VaultStore localStore) throws IOException {
        File file = localStore.getVaultFile();
        if (!localStore.exists() || !file.isFile()) {
            throw new VaultException(VaultException.ErrorCode.VAULT_NOT_FOUND, "Local vault file does not exist");
        }
        return Files.readAllBytes(file.toPath());
    }

    private static File writeLocalConflictCopy(
            File localConflictDir,
            String prefix,
            long timestampEpochMs,
            byte[] encryptedBytes) throws IOException {
        if (localConflictDir == null) {
            return null;
        }
        String fileName = VaultWebDavSyncClient.formatSnapshotFileName(prefix, timestampEpochMs, encryptedBytes);
        File target = new File(localConflictDir, fileName);
        VaultFileBackend.jvmAtomic(target).write(encryptedBytes);
        return target;
    }
}
