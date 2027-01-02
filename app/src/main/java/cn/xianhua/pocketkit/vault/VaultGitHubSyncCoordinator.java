package cn.xianhua.pocketkit.vault;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Offline-first coordinator binding the local {@link VaultStore}, {@link VaultGitHubSyncClient},
 * and {@link VaultGitHubCredentialStore} for encrypted sync, conflict copies, backups, and rollback.
 *
 * <p>The local vault remains fully usable offline; GitHub sync is strictly opt-in.
 * On HTTP 409/422 conflicts or failed rollback decryptions, neither the remote file nor the local
 * vault is overwritten.
 */
public final class VaultGitHubSyncCoordinator {

    private final VaultStore vaultStore;
    private final VaultGitHubSyncClient syncClient;
    private final VaultGitHubCredentialStore credentialStore;

    public VaultGitHubSyncCoordinator(
            VaultStore vaultStore,
            VaultGitHubSyncClient syncClient,
            VaultGitHubCredentialStore credentialStore) {
        this.vaultStore = Objects.requireNonNull(vaultStore, "vaultStore");
        this.syncClient = Objects.requireNonNull(syncClient, "syncClient");
        this.credentialStore = Objects.requireNonNull(credentialStore, "credentialStore");
    }

    /**
     * Verifies that the configured GitHub repository is strictly private before any upload,
     * download, history listing, or rollback executes.
     */
    public VaultGitHubSyncClient.RepositoryStatus verifyPrivateRepository(
            VaultGitHubConfig config,
            String pat) throws VaultSyncException {
        Objects.requireNonNull(config, "config");
        return syncClient.verifyPrivateRepository(config, pat);
    }

    /**
     * Pushes the local encrypted {@code PKV1} vault to GitHub using the last tracked remote blob SHA.
     *
     * <p>If GitHub returns HTTP 409 or 422, returns a conflict {@link VaultGitHubSyncClient.SyncPushResult}
     * without modifying the tracked SHA or local vault.
     */
    public VaultGitHubSyncClient.SyncPushResult pushLocalVault(
            VaultGitHubConfig config,
            String pat,
            String commitMessage) throws VaultException, VaultSyncException {
        Objects.requireNonNull(config, "config");
        byte[] encryptedBytes = vaultStore.readEncryptedEnvelopeBytes();
        String expectedSha = credentialStore.getTrackedBlobSha(config);

        VaultGitHubSyncClient.SyncPushResult result = syncClient.pushVault(
                config,
                pat,
                encryptedBytes,
                expectedSha,
                commitMessage);
        if (result.isSuccess() && !result.blobSha.isEmpty()) {
            credentialStore.setTrackedBlobSha(config, result.blobSha);
        }
        return result;
    }

    /**
     * Pulls the remote encrypted vault, verifies decryption with the user's master password,
     * atomically imports it into {@link VaultStore}, and updates the tracked remote blob SHA.
     */
    public VaultDocument pullToLocalVault(
            VaultGitHubConfig config,
            String pat,
            char[] masterPassword) throws VaultException, VaultSyncException {
        Objects.requireNonNull(config, "config");
        VaultGitHubSyncClient.RemoteVaultFile remote = syncClient.pullVault(config, pat);
        VaultDocument imported = vaultStore.importBackupBytes(remote.getCiphertext(), masterPassword);
        if (!remote.blobSha.isEmpty()) {
            credentialStore.setTrackedBlobSha(config, remote.blobSha);
        }
        return imported;
    }

    /**
     * Uploads a separate versioned backup/conflict snapshot of the local encrypted vault under
     * {@code backups/vault-<timestamp>.pkv} without modifying the live sync file or tracked SHA.
     */
    public VaultGitHubSyncClient.SyncPushResult uploadVersionedBackup(
            VaultGitHubConfig config,
            String pat,
            Instant timestamp) throws VaultException, VaultSyncException {
        Objects.requireNonNull(config, "config");
        byte[] encryptedBytes = vaultStore.readEncryptedEnvelopeBytes();
        return syncClient.uploadBackupSnapshot(config, pat, encryptedBytes, timestamp);
    }

    /** Lists prior encrypted vault commits from GitHub. */
    public List<VaultGitHubSyncClient.VaultCommitSummary> listHistory(
            VaultGitHubConfig config,
            String pat,
            int perPage) throws VaultSyncException {
        return syncClient.listCommits(config, pat, perPage);
    }

    /**
     * Downloads and locally decrypts a historical commit snapshot for preview without modifying
     * the local vault file.
     */
    public VaultDocument previewRollback(
            VaultGitHubConfig config,
            String pat,
            String commitSha,
            char[] masterPassword) throws VaultException, VaultSyncException {
        Objects.requireNonNull(config, "config");
        VaultGitHubSyncClient.RemoteVaultFile snapshot =
                syncClient.fetchSnapshotAtCommit(config, pat, commitSha);
        byte[] plaintext = null;
        try {
            plaintext = Pkv1Envelope.decrypt(snapshot.getCiphertext(), masterPassword);
            return VaultDocument.fromJsonBytes(plaintext);
        } finally {
            VaultKeyDerivation.wipe(plaintext);
        }
    }

    /**
     * Downloads a historical encrypted vault snapshot at {@code commitSha}, verifies local
     * decryption with {@code masterPassword}, and atomically restores it to {@link VaultStore}.
     *
     * <p>If decryption or payload validation fails, the existing local vault is left untouched.
     */
    public VaultDocument restoreFromCommit(
            VaultGitHubConfig config,
            String pat,
            String commitSha,
            char[] masterPassword) throws VaultException, VaultSyncException {
        Objects.requireNonNull(config, "config");
        VaultGitHubSyncClient.RemoteVaultFile snapshot =
                syncClient.fetchSnapshotAtCommit(config, pat, commitSha);
        return vaultStore.importBackupBytes(snapshot.getCiphertext(), masterPassword);
    }
}
