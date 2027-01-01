package cn.xianhua.pocketkit.vault;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Checked exception for encrypted vault GitHub synchronization operations.
 *
 * <p>Messages are sanitized so fine-grained PATs, {@code Authorization} headers,
 * master passwords, and decrypted vault content are never exposed in exception messages or logs.
 */
public final class VaultSyncException extends IOException {

    public enum ErrorCode {
        INVALID_CONFIG,
        PUBLIC_REPOSITORY_REJECTED,
        INVALID_CIPHERTEXT,
        UNAUTHORIZED,
        NOT_FOUND,
        REDIRECT_BLOCKED,
        PAYLOAD_TOO_LARGE,
        RATE_LIMITED,
        API_ERROR,
        NETWORK_ERROR
    }

    private static final Pattern BEARER_PATTERN =
            Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern GITHUB_TOKEN_PATTERN =
            Pattern.compile("(?:github_pat|ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9_]+");

    private final ErrorCode errorCode;
    private final int httpStatus;

    public VaultSyncException(ErrorCode errorCode, String message) {
        this(errorCode, -1, message, null);
    }

    public VaultSyncException(ErrorCode errorCode, int httpStatus, String message) {
        this(errorCode, httpStatus, message, null);
    }

    public VaultSyncException(ErrorCode errorCode, int httpStatus, String message, Throwable cause) {
        super(sanitizeMessage(message, null), cause);
        this.errorCode = errorCode;
        this.httpStatus = httpStatus;
    }

    public static VaultSyncException sanitized(
            ErrorCode errorCode,
            int httpStatus,
            String message,
            String secretToRedact) {
        return new VaultSyncException(errorCode, httpStatus, sanitizeMessage(message, secretToRedact), null);
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    static String sanitizeMessage(String raw, String secretToRedact) {
        if (raw == null || raw.isEmpty()) {
            return "Vault GitHub sync error";
        }
        String sanitized = raw;
        if (secretToRedact != null && !secretToRedact.isEmpty()) {
            sanitized = sanitized.replace(secretToRedact, "[REDACTED]");
        }
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("Bearer [REDACTED]");
        sanitized = GITHUB_TOKEN_PATTERN.matcher(sanitized).replaceAll("[REDACTED_TOKEN]");
        return sanitized;
    }
}
