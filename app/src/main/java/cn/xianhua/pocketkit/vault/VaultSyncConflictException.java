package cn.xianhua.pocketkit.vault;

import java.io.IOException;

/**
 * Typed conflict exception thrown when a conditional WebDAV vault sync detects concurrent remote
 * modifications (HTTP 412 Precondition Failed, ETag mismatch, or SHA-256 content mismatch).
 *
 * <p>Messages intentionally omit credentials and decrypted vault data.
 */
public final class VaultSyncConflictException extends IOException {

    public enum ConflictReason {
        /** Server rejected conditional PUT ({@code If-Match} / {@code If-None-Match}) with HTTP 412. */
        HTTP_412_PRECONDITION_FAILED,
        /** Remote {@code ETag} from {@code PROPFIND}/{@code HEAD} differs from last synced {@code ETag}. */
        ETAG_MISMATCH,
        /** Server omitted {@code ETag} and downloaded remote SHA-256 differs from last synced hash. */
        CONTENT_HASH_MISMATCH,
        /** Initial upload attempted with {@code If-None-Match: *} while a remote vault already exists. */
        REMOTE_ALREADY_EXISTS
    }

    private final ConflictReason reason;
    private final String remotePath;
    private final String expectedEtag;
    private final String actualRemoteEtag;
    private final String expectedSha256;
    private final String actualRemoteSha256;
    private final int httpStatus;
    private final boolean weakConflictDetection;

    public VaultSyncConflictException(
            ConflictReason reason,
            String message,
            String remotePath,
            String expectedEtag,
            String actualRemoteEtag,
            String expectedSha256,
            String actualRemoteSha256,
            int httpStatus,
            boolean weakConflictDetection) {
        super(message);
        this.reason = reason;
        this.remotePath = remotePath;
        this.expectedEtag = expectedEtag;
        this.actualRemoteEtag = actualRemoteEtag;
        this.expectedSha256 = expectedSha256;
        this.actualRemoteSha256 = actualRemoteSha256;
        this.httpStatus = httpStatus;
        this.weakConflictDetection = weakConflictDetection;
    }

    public ConflictReason getReason() {
        return reason;
    }

    public String getRemotePath() {
        return remotePath;
    }

    public String getExpectedEtag() {
        return expectedEtag;
    }

    public String getActualRemoteEtag() {
        return actualRemoteEtag;
    }

    public String getExpectedSha256() {
        return expectedSha256;
    }

    public String getActualRemoteSha256() {
        return actualRemoteSha256;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public boolean isWeakConflictDetection() {
        return weakConflictDetection;
    }
}
