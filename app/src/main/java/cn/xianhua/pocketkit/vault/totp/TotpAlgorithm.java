package cn.xianhua.pocketkit.vault.totp;

import java.util.Locale;

/**
 * Supported RFC 6238 HMAC hash algorithms backed by standard JCA {@code javax.crypto.Mac}.
 */
public enum TotpAlgorithm {
    SHA1("SHA1", "HmacSHA1"),
    SHA256("SHA256", "HmacSHA256"),
    SHA512("SHA512", "HmacSHA512");

    private final String uriName;
    private final String jcaAlgorithm;

    TotpAlgorithm(String uriName, String jcaAlgorithm) {
        this.uriName = uriName;
        this.jcaAlgorithm = jcaAlgorithm;
    }

    /**
     * Returns the canonical {@code otpauth://} {@code algorithm} query parameter value.
     */
    public String getUriName() {
        return uriName;
    }

    /**
     * Returns the standard JCA {@link javax.crypto.Mac} algorithm identifier.
     */
    public String getJcaAlgorithm() {
        return jcaAlgorithm;
    }

    /**
     * Parses an {@code otpauth://} algorithm identifier (case-insensitive {@code SHA1},
     * {@code SHA256}, or {@code SHA512}, with optional {@code -} or {@code _} separators).
     *
     * @throws IllegalArgumentException if the value is null, empty, or unsupported
     */
    public static TotpAlgorithm fromUriName(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("TOTP algorithm must not be empty");
        }
        String normalized = value.trim()
                .toUpperCase(Locale.ROOT)
                .replace("-", "")
                .replace("_", "");
        switch (normalized) {
            case "SHA1":
                return SHA1;
            case "SHA256":
                return SHA256;
            case "SHA512":
                return SHA512;
            default:
                throw new IllegalArgumentException("Unsupported TOTP algorithm: " + value);
        }
    }
}
