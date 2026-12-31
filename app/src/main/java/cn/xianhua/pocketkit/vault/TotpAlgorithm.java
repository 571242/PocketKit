package cn.xianhua.pocketkit.vault;

import java.util.Locale;

/**
 * Supported HMAC algorithms for RFC 6238 TOTP accounts stored in the encrypted vault.
 */
public enum TotpAlgorithm {
    SHA1("SHA1", "HmacSHA1"),
    SHA256("SHA256", "HmacSHA256"),
    SHA512("SHA512", "HmacSHA512");

    private final String wireValue;
    private final String hmacAlgorithm;

    TotpAlgorithm(String wireValue, String hmacAlgorithm) {
        this.wireValue = wireValue;
        this.hmacAlgorithm = hmacAlgorithm;
    }

    public String getWireValue() {
        return wireValue;
    }

    public String getHmacAlgorithm() {
        return hmacAlgorithm;
    }

    /**
     * Parses an {@code otpauth://totp/} {@code algorithm} query value or UI selection.
     * Blank or {@code null} defaults to {@link #SHA1} per the Key Uri Format specification.
     */
    public static TotpAlgorithm fromParam(String raw) throws TotpParseException {
        if (raw == null) {
            return SHA1;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace("-", "");
        if (normalized.isEmpty() || "SHA1".equals(normalized)) {
            return SHA1;
        }
        if ("SHA256".equals(normalized)) {
            return SHA256;
        }
        if ("SHA512".equals(normalized)) {
            return SHA512;
        }
        throw new TotpParseException(
                TotpParseException.ErrorKind.INVALID_ALGORITHM,
                "不支持的 TOTP 算法：" + raw.trim() + "（仅支持 SHA1、SHA256、SHA512）");
    }
}
