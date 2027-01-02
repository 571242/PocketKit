package cn.xianhua.pocketkit.vault;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Pure-Java orchestration and UI-contract helper bridging {@link VaultGitHubSyncCoordinator},
 * {@link VaultGitHubCredentialStore}, {@link VaultWebDavSyncCoordinator},
 * {@link VaultSyncConfigStore}, and {@link VaultSessionManager}.
 *
 * <p>Designed with zero Android runtime static dependencies so all security invariants (fail-closed
 * credential sealing, mandatory GitHub private-repository verification, conflict prompt mapping,
 * and post-restore session synchronization) can be verified deterministically on the host JVM.
 */
public final class VaultSyncUiHelper {

    /** Outcome of an optional Keystore-sealed credential save attempt. */
    public enum CredentialSaveResult {
        /** User opted out of saving; credentials remain in memory for the current action only. */
        NOT_REQUESTED,
        /** Credentials were sealed via AndroidKeyStore AES/GCM and persisted. */
        SAVED,
        /** Keystore sealing or commit failed; nothing was written to disk (fail-closed). */
        SEAL_FAILED_IN_MEMORY_ONLY
    }

    private VaultSyncUiHelper() {
    }

    /**
     * Optionally seals and persists GitHub sync credentials via {@link VaultGitHubCredentialStore}.
     * Fails closed: if sealing fails, nothing is written to disk and
     * {@link CredentialSaveResult#SEAL_FAILED_IN_MEMORY_ONLY} is returned.
     */
    public static CredentialSaveResult saveGitHubCredentials(
            VaultGitHubCredentialStore store,
            VaultGitHubConfig config,
            String pat,
            boolean remember) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(config, "config");
        if (!remember) {
            return CredentialSaveResult.NOT_REQUESTED;
        }
        return store.save(config, pat)
                ? CredentialSaveResult.SAVED
                : CredentialSaveResult.SEAL_FAILED_IN_MEMORY_ONLY;
    }

    /**
     * Optionally seals and persists WebDAV sync configuration and password via
     * {@link VaultSyncConfigStore}. Fails closed on Keystore error.
     */
    public static CredentialSaveResult saveWebDavCredentials(
            VaultSyncConfigStore store,
            VaultSyncConfig config,
            String password,
            boolean remember) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(config, "config");
        if (!remember) {
            return CredentialSaveResult.NOT_REQUESTED;
        }
        return store.save(config, password)
                ? CredentialSaveResult.SAVED
                : CredentialSaveResult.SEAL_FAILED_IN_MEMORY_ONLY;
    }

    /**
     * Builds a {@link VaultSyncConfig} from dialog fields, preserving tracked ETag/SHA sync state
     * when the target server and vault path match the previously saved configuration.
     */
    public static VaultSyncConfig buildWebDavConfig(
            String host,
            int port,
            String basePath,
            String vaultPath,
            String username,
            boolean allowCleartextHttp,
            int backupRetentionCount,
            VaultSyncConfig previousConfig) {
        String trimmedHost = host == null ? "" : host.trim();
        if (trimmedHost.isEmpty()) {
            throw new IllegalArgumentException("请输入 WebDAV 服务器地址");
        }
        int effectivePort = port > 0 ? port : (allowCleartextHttp ? 80 : 443);
        int effectiveRetention = Math.max(0, backupRetentionCount);
        VaultSyncConfig candidate = VaultSyncConfig.builder()
                .host(trimmedHost)
                .port(effectivePort)
                .basePath(basePath == null ? "" : basePath.trim())
                .vaultPath(vaultPath == null || vaultPath.trim().isEmpty()
                        ? VaultSyncConfig.DEFAULT_VAULT_PATH
                        : vaultPath.trim())
                .username(username == null ? "" : username.trim())
                .allowCleartextHttp(allowCleartextHttp)
                .backupRetentionCount(effectiveRetention)
                .build();
        if (previousConfig != null && isSameWebDavTarget(previousConfig, candidate)) {
            return candidate.withSyncState(
                    previousConfig.getLastSyncedEtag(),
                    previousConfig.getLastSyncedSha256(),
                    previousConfig.isWeakConflictDetectionActive());
        }
        return candidate;
    }

    private static boolean isSameWebDavTarget(VaultSyncConfig a, VaultSyncConfig b) {
        return Objects.equals(a.getHost(), b.getHost())
                && a.getPort() == b.getPort()
                && Objects.equals(a.getBasePath(), b.getBasePath())
                && Objects.equals(a.getVaultPath(), b.getVaultPath());
    }

    /**
     * Pushes the local encrypted vault to GitHub. {@link VaultGitHubSyncClient#pushVault}
     * enforces {@code verifyPrivateRepository} before any {@code PUT}.
     */
    public static VaultGitHubSyncClient.SyncPushResult verifiedGitHubPush(
            VaultGitHubSyncCoordinator coordinator,
            VaultGitHubConfig config,
            String pat,
            String commitMessage) throws VaultException, VaultSyncException {
        Objects.requireNonNull(coordinator, "coordinator");
        return coordinator.pushLocalVault(config, pat, commitMessage);
    }

    /**
     * Verifies repository privacy, pulls the remote encrypted vault into {@link VaultStore},
     * and refreshes {@link VaultSessionManager} so all active listeners receive the new document.
     */
    public static VaultDocument verifiedGitHubPull(
            VaultGitHubSyncCoordinator coordinator,
            VaultSessionManager sessionManager,
            VaultGitHubConfig config,
            String pat,
            char[] masterPassword) throws VaultException, VaultSyncException {
        Objects.requireNonNull(coordinator, "coordinator");
        Objects.requireNonNull(sessionManager, "sessionManager");
        coordinator.verifyPrivateRepository(config, pat);
        coordinator.pullToLocalVault(config, pat, masterPassword);
        return sessionManager.reloadFromStore();
    }

    /**
     * Uploads a timestamped versioned backup snapshot under {@code backups/}.
     * {@link VaultGitHubSyncClient#uploadBackupSnapshot} enforces {@code verifyPrivateRepository}.
     */
    public static VaultGitHubSyncClient.SyncPushResult verifiedGitHubBackup(
            VaultGitHubSyncCoordinator coordinator,
            VaultGitHubConfig config,
            String pat,
            Instant timestamp) throws VaultException, VaultSyncException {
        Objects.requireNonNull(coordinator, "coordinator");
        return coordinator.uploadVersionedBackup(config, pat, timestamp);
    }

    /**
     * Verifies repository privacy before listing encrypted vault commit history.
     */
    public static List<VaultGitHubSyncClient.VaultCommitSummary> verifiedGitHubHistory(
            VaultGitHubSyncCoordinator coordinator,
            VaultGitHubConfig config,
            String pat,
            int perPage) throws VaultSyncException {
        Objects.requireNonNull(coordinator, "coordinator");
        coordinator.verifyPrivateRepository(config, pat);
        return coordinator.listHistory(config, pat, perPage);
    }

    /**
     * Verifies repository privacy before downloading and locally decrypting a historical commit
     * for preview without modifying the local vault on disk.
     */
    public static VaultDocument verifiedGitHubPreviewRollback(
            VaultGitHubSyncCoordinator coordinator,
            VaultGitHubConfig config,
            String pat,
            String commitSha,
            char[] masterPassword) throws VaultException, VaultSyncException {
        Objects.requireNonNull(coordinator, "coordinator");
        coordinator.verifyPrivateRepository(config, pat);
        return coordinator.previewRollback(config, pat, commitSha, masterPassword);
    }

    /**
     * Verifies repository privacy, restores the selected historical commit into
     * {@link VaultStore}, and refreshes {@link VaultSessionManager} so all listeners update.
     */
    public static VaultDocument verifiedGitHubRestoreFromCommit(
            VaultGitHubSyncCoordinator coordinator,
            VaultSessionManager sessionManager,
            VaultGitHubConfig config,
            String pat,
            String commitSha,
            char[] masterPassword) throws VaultException, VaultSyncException {
        Objects.requireNonNull(coordinator, "coordinator");
        Objects.requireNonNull(sessionManager, "sessionManager");
        coordinator.verifyPrivateRepository(config, pat);
        coordinator.restoreFromCommit(config, pat, commitSha, masterPassword);
        return sessionManager.reloadFromStore();
    }

    /**
     * Runs {@link VaultWebDavSyncCoordinator#syncLocalToRemote} and refreshes
     * {@link VaultSessionManager} whenever local vault state on disk was modified by conflict
     * resolution ({@code KEEP_REMOTE_SAVE_LOCAL_COPY} or {@code ENTRY_LEVEL_MERGE}).
     */
    public static VaultWebDavSyncCoordinator.SyncOutcome syncWebDavAndRefreshSession(
            VaultSessionManager sessionManager,
            VaultWebDavSyncClient client,
            VaultSyncConfig config,
            char[] masterPassword,
            File localConflictDir,
            VaultWebDavSyncCoordinator.ConflictResolver conflictResolver) throws IOException {
        Objects.requireNonNull(sessionManager, "sessionManager");
        VaultWebDavSyncCoordinator.SyncOutcome outcome = VaultWebDavSyncCoordinator.syncLocalToRemote(
                sessionManager.getStore(),
                client,
                config,
                masterPassword,
                localConflictDir,
                conflictResolver);
        if (didWebDavSyncModifyLocalVault(outcome)) {
            sessionManager.reloadFromStore();
        }
        return outcome;
    }

    /**
     * Restores a timestamped WebDAV backup via {@link VaultWebDavSyncCoordinator#restoreFromBackup}
     * and refreshes {@link VaultSessionManager} so all active listeners receive the restored document.
     */
    public static VaultDocument restoreWebDavBackupAndRefreshSession(
            VaultSessionManager sessionManager,
            VaultWebDavSyncClient client,
            String backupPath,
            char[] masterPassword) throws IOException {
        Objects.requireNonNull(sessionManager, "sessionManager");
        VaultWebDavSyncCoordinator.restoreFromBackup(
                sessionManager.getStore(),
                client,
                backupPath,
                masterPassword);
        return sessionManager.reloadFromStore();
    }

    /**
     * Returns {@code true} if the completed WebDAV sync wrote a new vault file to local disk.
     */
    public static boolean didWebDavSyncModifyLocalVault(VaultWebDavSyncCoordinator.SyncOutcome outcome) {
        if (outcome == null || !outcome.isConflictResolved()) {
            return false;
        }
        VaultWebDavSyncCoordinator.ConflictResolutionChoice choice = outcome.getResolutionChoice();
        return choice == VaultWebDavSyncCoordinator.ConflictResolutionChoice.KEEP_REMOTE_SAVE_LOCAL_COPY
                || choice == VaultWebDavSyncCoordinator.ConflictResolutionChoice.ENTRY_LEVEL_MERGE;
    }

    /**
     * Maps the three interactive conflict prompt options to {@link VaultWebDavSyncCoordinator.ConflictResolutionChoice}.
     * Returns {@code null} for cancel or out-of-range indices.
     */
    public static VaultWebDavSyncCoordinator.ConflictResolutionChoice conflictChoiceForIndex(int index) {
        switch (index) {
            case 0:
                return VaultWebDavSyncCoordinator.ConflictResolutionChoice.KEEP_LOCAL_SAVE_REMOTE_COPY;
            case 1:
                return VaultWebDavSyncCoordinator.ConflictResolutionChoice.KEEP_REMOTE_SAVE_LOCAL_COPY;
            case 2:
                return VaultWebDavSyncCoordinator.ConflictResolutionChoice.ENTRY_LEVEL_MERGE;
            default:
                return null;
        }
    }

    /** User-facing labels aligned 1:1 with {@link #conflictChoiceForIndex(int)}. */
    public static String[] conflictChoiceLabels() {
        return new String[]{
                "保留本地并上传（远端保存为冲突副本）",
                "保留远端并覆盖本地（本地保存为冲突副本）",
                "按条目无损合并双方记录并上传"
        };
    }

    /** Formats a user-facing summary of why a WebDAV sync conflict was detected. */
    public static String describeConflictReason(VaultSyncConflictException conflict) {
        if (conflict == null || conflict.getReason() == null) {
            return "检测到远端保险库存在并发修改，请选择冲突处理方式（不会静默丢弃数据）。";
        }
        switch (conflict.getReason()) {
            case REMOTE_ALREADY_EXISTS:
                return "远端已存在保险库文件，为避免覆盖现有数据，请选择处理方式：";
            case ETAG_MISMATCH:
                return "远端文件 ETag 与上次同步记录不一致，说明其他设备已更新，请选择处理方式：";
            case CONTENT_HASH_MISMATCH:
                return "远端密文 SHA-256 与上次同步记录不一致，说明其他设备已更新，请选择处理方式：";
            case HTTP_412_PRECONDITION_FAILED:
            default:
                return "服务器返回 HTTP 412 并发写入冲突，请选择处理方式（不会静默丢弃数据）：";
        }
    }

    /** Formats a clear, secret-free error message for {@link VaultSyncException}. */
    public static String describeGitHubSyncError(VaultSyncException ex) {
        if (ex == null || ex.getErrorCode() == null) {
            return "GitHub 同步失败，请稍后重试。";
        }
        switch (ex.getErrorCode()) {
            case PUBLIC_REPOSITORY_REJECTED:
                return "已阻止同步：目标 GitHub 仓库不是私有仓库（private != true），为防止密文泄露已拒绝上传和下载。";
            case UNAUTHORIZED:
                return "GitHub 认证或权限校验失败，请检查 Fine-grained PAT（需具备目标私有仓库 Contents 读写权限）。";
            case NOT_FOUND:
                return "未找到目标 GitHub 仓库、分支或密文文件，请检查仓库名、分支、路径与 PAT 权限。";
            case REDIRECT_BLOCKED:
                return "已拦截 GitHub API 重定向以保护令牌安全。";
            case INVALID_CIPHERTEXT:
                return "远端或本地文件不是有效的 PKV1 密文格式，已拒绝操作。";
            case PAYLOAD_TOO_LARGE:
                return "保险库密文超出 GitHub Contents API 单文件大小限制。";
            case RATE_LIMITED:
                return "GitHub API 触发频率限制，请稍后再试。";
            case INVALID_CONFIG:
                return "GitHub 同步配置无效：" + (ex.getMessage() == null ? "请检查仓库、分支与路径" : ex.getMessage());
            case NETWORK_ERROR:
                return "GitHub 网络请求失败，请检查网络连接后重试。";
            case API_ERROR:
            default:
                return "GitHub 同步接口返回异常，请稍后重试。";
        }
    }

    /** Formats a preview summary for a historical GitHub commit snapshot without modifying disk. */
    public static String formatRollbackPreview(
            VaultGitHubSyncClient.VaultCommitSummary commit,
            VaultDocument previewDoc) {
        Objects.requireNonNull(previewDoc, "previewDoc");
        List<VaultEntry> active = previewDoc.getActiveEntries();
        int credentials = 0;
        int notes = 0;
        int totpCount = 0;
        for (VaultEntry entry : active) {
            if (entry.getType() == VaultEntry.Type.SECURE_NOTE) {
                notes++;
            } else {
                credentials++;
            }
            if (entry.getTotp() != null) {
                totpCount++;
            }
        }
        String shortSha = (commit != null && commit.commitSha != null && commit.commitSha.length() > 7)
                ? commit.commitSha.substring(0, 7)
                : (commit != null && commit.commitSha != null ? commit.commitSha : "");
        String timestamp = (commit != null && commit.timestampIso != null && !commit.timestampIso.isEmpty())
                ? commit.timestampIso
                : "未知时间";
        String message = (commit != null && commit.message != null && !commit.message.isEmpty())
                ? commit.message
                : "(无提交说明)";
        return "提交：" + shortSha + "\n"
                + "时间：" + timestamp + "\n"
                + "说明：" + message + "\n"
                + "快照版本：#" + previewDoc.getRevision() + "\n"
                + "有效条目：" + active.size() + " 条（账号密码 " + credentials
                + " · 安全笔记 " + notes + " · 含 TOTP " + totpCount + "）\n\n"
                + "此预览未修改本地保险库。确认恢复后将原子替换本地保险库并刷新当前会话。";
    }
}
