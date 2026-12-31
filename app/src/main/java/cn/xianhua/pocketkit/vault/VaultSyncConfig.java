package cn.xianhua.pocketkit.vault;

import cn.xianhua.pocketkit.remote.RemoteSession;

import java.util.Locale;

/**
 * Configuration and sync state for WebDAV vault synchronization.
 *
 * <p>Requires HTTPS by default ({@code allowCleartextHttp = false}). Passwords are never stored in
 * this object; they are sealed separately via {@link VaultSyncConfigStore}.
 */
public final class VaultSyncConfig {

    public static final int DEFAULT_BACKUP_RETENTION = 10;
    public static final String DEFAULT_VAULT_PATH = "/vault.pkv";
    public static final String CLEARTEXT_WARNING =
            "Cleartext HTTP is enabled for local LAN testing. Vault contents remain end-to-end "
                    + "encrypted, but WebDAV Basic credentials and metadata are sent without TLS.";

    private final String host;
    private final int port;
    private final String basePath;
    private final String vaultPath;
    private final String username;
    private final boolean allowCleartextHttp;
    private final int backupRetentionCount;
    private final String lastSyncedEtag;
    private final String lastSyncedSha256;
    private final boolean weakConflictDetectionActive;

    private VaultSyncConfig(Builder builder) {
        this.host = builder.host == null ? "" : builder.host.trim();
        this.port = builder.port;
        this.basePath = builder.basePath == null ? "" : builder.basePath.trim();
        this.vaultPath = normalizeVaultPath(builder.vaultPath);
        this.username = builder.username == null ? "" : builder.username;
        this.allowCleartextHttp = builder.allowCleartextHttp;
        this.backupRetentionCount = Math.max(0, builder.backupRetentionCount);
        this.lastSyncedEtag = emptyToNull(builder.lastSyncedEtag);
        this.lastSyncedSha256 = emptyToNull(builder.lastSyncedSha256);
        this.weakConflictDetectionActive = builder.weakConflictDetectionActive;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder()
                .host(host)
                .port(port)
                .basePath(basePath)
                .vaultPath(vaultPath)
                .username(username)
                .allowCleartextHttp(allowCleartextHttp)
                .backupRetentionCount(backupRetentionCount)
                .lastSyncedEtag(lastSyncedEtag)
                .lastSyncedSha256(lastSyncedSha256)
                .weakConflictDetectionActive(weakConflictDetectionActive);
    }

    public RemoteSession toRemoteSession() {
        RemoteSession session = new RemoteSession();
        session.protocol = RemoteSession.Protocol.WEBDAV;
        session.host = host;
        session.port = port;
        session.basePath = basePath;
        session.username = username;
        session.secure = !isCleartextHost(host) && !allowCleartextHttp;
        if (host.toLowerCase(Locale.ROOT).startsWith("https://")) {
            session.secure = true;
        } else if (host.toLowerCase(Locale.ROOT).startsWith("http://")) {
            session.secure = false;
        }
        return session;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public String getBasePath() {
        return basePath;
    }

    public String getVaultPath() {
        return vaultPath;
    }

    public String getUsername() {
        return username;
    }

    public boolean isAllowCleartextHttp() {
        return allowCleartextHttp;
    }

    public int getBackupRetentionCount() {
        return backupRetentionCount;
    }

    public String getLastSyncedEtag() {
        return lastSyncedEtag;
    }

    public String getLastSyncedSha256() {
        return lastSyncedSha256;
    }

    public boolean isWeakConflictDetectionActive() {
        return weakConflictDetectionActive;
    }

    /** Returns an explicit warning string if cleartext HTTP is active, or {@code null} for HTTPS. */
    public String getSecurityWarning() {
        if (isCleartextHost(host) || allowCleartextHttp && !host.toLowerCase(Locale.ROOT).startsWith("https://")) {
            return CLEARTEXT_WARNING;
        }
        return null;
    }

    public VaultSyncConfig withSyncState(String etag, String sha256, boolean weakConflictDetection) {
        return toBuilder()
                .lastSyncedEtag(etag)
                .lastSyncedSha256(sha256)
                .weakConflictDetectionActive(weakConflictDetection)
                .build();
    }

    private static boolean isCleartextHost(String host) {
        return host != null && host.toLowerCase(Locale.ROOT).startsWith("http://");
    }

    private static String normalizeVaultPath(String path) {
        if (path == null || path.trim().isEmpty()) {
            return DEFAULT_VAULT_PATH;
        }
        String trimmed = path.trim();
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }

    private static String emptyToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @Override
    public String toString() {
        return "VaultSyncConfig{host='" + host + "', port=" + port + ", vaultPath='" + vaultPath
                + "', allowCleartextHttp=" + allowCleartextHttp
                + ", backupRetentionCount=" + backupRetentionCount
                + ", weakConflictDetectionActive=" + weakConflictDetectionActive + "}";
    }

    public static final class Builder {
        private String host = "";
        private int port = 443;
        private String basePath = "";
        private String vaultPath = DEFAULT_VAULT_PATH;
        private String username = "";
        private boolean allowCleartextHttp = false;
        private int backupRetentionCount = DEFAULT_BACKUP_RETENTION;
        private String lastSyncedEtag;
        private String lastSyncedSha256;
        private boolean weakConflictDetectionActive;

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder basePath(String basePath) {
            this.basePath = basePath;
            return this;
        }

        public Builder vaultPath(String vaultPath) {
            this.vaultPath = vaultPath;
            return this;
        }

        public Builder username(String username) {
            this.username = username;
            return this;
        }

        public Builder allowCleartextHttp(boolean allowCleartextHttp) {
            this.allowCleartextHttp = allowCleartextHttp;
            return this;
        }

        public Builder backupRetentionCount(int backupRetentionCount) {
            this.backupRetentionCount = backupRetentionCount;
            return this;
        }

        public Builder lastSyncedEtag(String lastSyncedEtag) {
            this.lastSyncedEtag = lastSyncedEtag;
            return this;
        }

        public Builder lastSyncedSha256(String lastSyncedSha256) {
            this.lastSyncedSha256 = lastSyncedSha256;
            return this;
        }

        public Builder weakConflictDetectionActive(boolean weakConflictDetectionActive) {
            this.weakConflictDetectionActive = weakConflictDetectionActive;
            return this;
        }

        public VaultSyncConfig build() {
            return new VaultSyncConfig(this);
        }
    }
}
