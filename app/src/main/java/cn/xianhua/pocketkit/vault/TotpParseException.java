package cn.xianhua.pocketkit.vault;

/**
 * Checked exception describing why a scanned QR payload, pasted URI, or manual TOTP entry
 * could not be enrolled.
 */
public final class TotpParseException extends Exception {

    public enum ErrorKind {
        EMPTY,
        NOT_OTPAUTH,
        UNSUPPORTED_HOTP,
        MALFORMED_URI,
        INVALID_SECRET,
        INVALID_ALGORITHM,
        INVALID_DIGITS,
        INVALID_PERIOD
    }

    private final ErrorKind kind;

    public TotpParseException(ErrorKind kind, String message) {
        super(message);
        this.kind = kind == null ? ErrorKind.MALFORMED_URI : kind;
    }

    public ErrorKind getKind() {
        return kind;
    }
}
