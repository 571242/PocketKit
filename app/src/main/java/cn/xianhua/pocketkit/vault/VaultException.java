package cn.xianhua.pocketkit.vault;

import java.io.IOException;

/**
 * Checked exception for PKV1 vault operations.
 *
 * <p>Messages are intentionally generic and never include master passwords,
 * derived keys, salts, or decrypted vault content.
 */
public final class VaultException extends IOException {

    public enum ErrorCode {
        INVALID_FORMAT,
        UNSUPPORTED_VERSION,
        UNSUPPORTED_CIPHER,
        UNSUPPORTED_KDF,
        KDF_PARAMS_OUT_OF_BOUNDS,
        AUTHENTICATION_FAILED,
        CORRUPT_PAYLOAD,
        VAULT_NOT_FOUND,
        VAULT_ALREADY_EXISTS,
        SYNC_CONFLICT,
        SYNC_AUTH_FAILED,
        SYNC_NETWORK_ERROR,
        IO_ERROR
    }

    private final ErrorCode errorCode;

    public VaultException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public VaultException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
