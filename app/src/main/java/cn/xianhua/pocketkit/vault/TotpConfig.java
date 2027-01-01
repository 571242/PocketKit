package cn.xianhua.pocketkit.vault;

import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.TotpAlgorithm;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;
import java.util.Objects;

/**
 * Immutable RFC 6238 TOTP configuration stored inside a {@link VaultEntry}
 * (either as a standalone {@code type: "totp"} entry or as an optional {@code totp}
 * sub-object attached to a password credential entry).
 *
 * <p>{@link #toString()} intentionally omits {@link #secret} so TOTP secrets are never
 * leaked into logs or exception messages.
 */
public final class TotpConfig {

    public static final int DEFAULT_DIGITS = 6;
    public static final int DEFAULT_PERIOD_SECONDS = 30;
    public static final int MIN_PERIOD_SECONDS = 1;
    public static final int MAX_PERIOD_SECONDS = 300;

    public enum Algorithm {
        SHA1("SHA1", "HmacSHA1"),
        SHA256("SHA256", "HmacSHA256"),
        SHA512("SHA512", "HmacSHA512");

        private final String wireValue;
        private final String jcaName;

        Algorithm(String wireValue, String jcaName) {
            this.wireValue = wireValue;
            this.jcaName = jcaName;
        }

        public String getWireValue() {
            return wireValue;
        }

        public String getJcaName() {
            return jcaName;
        }

        public TotpAlgorithm toTotpAlgorithm() {
            switch (this) {
                case SHA256:
                    return TotpAlgorithm.SHA256;
                case SHA512:
                    return TotpAlgorithm.SHA512;
                case SHA1:
                default:
                    return TotpAlgorithm.SHA1;
            }
        }

        public static Algorithm fromTotpAlgorithm(TotpAlgorithm algorithm) {
            if (algorithm == null) {
                return SHA1;
            }
            switch (algorithm) {
                case SHA256:
                    return SHA256;
                case SHA512:
                    return SHA512;
                case SHA1:
                default:
                    return SHA1;
            }
        }

        public static Algorithm fromWireValue(String value) throws VaultException {
            if (value == null || value.trim().isEmpty()) {
                return SHA1;
            }
            String normalized = value.trim().toUpperCase(Locale.US)
                    .replace("-", "")
                    .replace("_", "");
            if ("SHA1".equals(normalized) || "HMACSHA1".equals(normalized)) {
                return SHA1;
            }
            if ("SHA256".equals(normalized) || "HMACSHA256".equals(normalized)) {
                return SHA256;
            }
            if ("SHA512".equals(normalized) || "HMACSHA512".equals(normalized)) {
                return SHA512;
            }
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Unsupported TOTP algorithm");
        }
    }

    private final String secret;
    private final Algorithm algorithm;
    private final int digits;
    private final int period;

    public TotpConfig(String secret, Algorithm algorithm, int digits, int period) throws VaultException {
        this.secret = normalizeAndValidateSecret(secret);
        this.algorithm = algorithm == null ? Algorithm.SHA1 : algorithm;
        if (digits != 6 && digits != 8) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "TOTP digits must be 6 or 8");
        }
        if (period < MIN_PERIOD_SECONDS || period > MAX_PERIOD_SECONDS) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "TOTP period out of valid range");
        }
        this.digits = digits;
        this.period = period;
    }

    public static TotpConfig ofDefault(String secret) throws VaultException {
        return new TotpConfig(secret, Algorithm.SHA1, DEFAULT_DIGITS, DEFAULT_PERIOD_SECONDS);
    }

    public static String normalizeAndValidateSecret(String rawSecret) throws VaultException {
        if (rawSecret == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "TOTP secret must not be null");
        }
        StringBuilder cleaned = new StringBuilder(rawSecret.length());
        for (int i = 0; i < rawSecret.length(); i++) {
            char ch = rawSecret.charAt(i);
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '-') {
                continue;
            }
            cleaned.append(Character.toUpperCase(ch));
        }
        String normalized = cleaned.toString();
        if (normalized.isEmpty()) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "TOTP secret must not be empty");
        }
        // Validate Base32 decoding eagerly so invalid secrets are rejected before persisting.
        byte[] decoded = null;
        try {
            decoded = Base32Codec.decode(normalized);
            if (decoded.length == 0) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "TOTP secret decodes to zero bytes");
            }
        } catch (IllegalArgumentException ex) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, ex.getMessage());
        } finally {
            VaultKeyDerivation.wipe(decoded);
        }
        return normalized;
    }

    public String getSecret() {
        return secret;
    }

    public Algorithm getAlgorithm() {
        return algorithm;
    }

    public int getDigits() {
        return digits;
    }

    public int getPeriod() {
        return period;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("secret", secret);
        obj.put("algorithm", algorithm.getWireValue());
        obj.put("digits", digits);
        obj.put("period", period);
        return obj;
    }

    public static TotpConfig fromJson(JSONObject obj) throws VaultException {
        if (obj == null) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Null TOTP configuration");
        }
        String secret = obj.optString("secret", "");
        Algorithm algorithm = Algorithm.fromWireValue(obj.optString("algorithm", Algorithm.SHA1.getWireValue()));
        int digits = obj.optInt("digits", DEFAULT_DIGITS);
        int period = obj.optInt("period", DEFAULT_PERIOD_SECONDS);
        return new TotpConfig(secret, algorithm, digits, period);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TotpConfig)) return false;
        TotpConfig that = (TotpConfig) o;
        return digits == that.digits
                && period == that.period
                && Objects.equals(secret, that.secret)
                && algorithm == that.algorithm;
    }

    @Override
    public int hashCode() {
        return Objects.hash(secret, algorithm, digits, period);
    }

    @Override
    public String toString() {
        return "TotpConfig{algorithm=" + algorithm.getWireValue()
                + ", digits=" + digits + ", period=" + period + ", secret=REDACTED}";
    }
}
