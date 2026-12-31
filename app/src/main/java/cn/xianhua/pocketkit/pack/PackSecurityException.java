package cn.xianhua.pocketkit.pack;

import java.io.IOException;

/**
 * Typed security failure thrown during tool pack download, cryptographic verification,
 * metadata validation, atomic staging, or dynamic code loading.
 */
public final class PackSecurityException extends IOException {

    public enum Reason {
        INSECURE_SCHEME,
        HOST_NOT_ALLOWED,
        REPO_NOT_ALLOWED,
        REDIRECT_LIMIT,
        SIZE_MISMATCH,
        SHA256_MISMATCH,
        SIGNATURE_INVALID,
        CERTIFICATE_MISMATCH,
        METADATA_INVALID,
        API_VERSION_UNSUPPORTED,
        BASE_VERSION_TOO_OLD,
        VERSION_DOWNGRADE,
        STORAGE_ERROR,
        LOAD_ERROR
    }

    private final Reason reason;

    public PackSecurityException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public PackSecurityException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
