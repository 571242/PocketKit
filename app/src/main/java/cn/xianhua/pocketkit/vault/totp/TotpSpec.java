package cn.xianhua.pocketkit.vault.totp;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable, validated TOTP account specification parsed from an {@code otpauth://totp/} URI
 * or constructed from manual user input.
 *
 * <p>The raw secret byte array is defensively copied on construction and on every call to
 * {@link #getSecret()}. {@link #toString()} always redacts the secret.
 */
public final class TotpSpec {

    public static final TotpAlgorithm DEFAULT_ALGORITHM = TotpAlgorithm.SHA1;
    public static final int DEFAULT_DIGITS = 6;
    public static final int DEFAULT_PERIOD_SECONDS = 30;
    public static final int MIN_PERIOD_SECONDS = 1;
    public static final int MAX_PERIOD_SECONDS = 300;

    private final String issuer;
    private final String accountName;
    private final byte[] secret;
    private final TotpAlgorithm algorithm;
    private final int digits;
    private final int periodSeconds;

    public TotpSpec(
            String issuer,
            String accountName,
            byte[] secret,
            TotpAlgorithm algorithm,
            int digits,
            int periodSeconds) {
        if (accountName == null || accountName.trim().isEmpty()) {
            throw new IllegalArgumentException("TOTP account name must not be empty");
        }
        if (secret == null || secret.length == 0) {
            throw new IllegalArgumentException("TOTP secret must not be empty");
        }
        if (algorithm == null) {
            throw new IllegalArgumentException("TOTP algorithm must not be null");
        }
        if (digits != 6 && digits != 8) {
            throw new IllegalArgumentException("Unsupported TOTP digit count: " + digits + " (supported: 6, 8)");
        }
        if (periodSeconds < MIN_PERIOD_SECONDS || periodSeconds > MAX_PERIOD_SECONDS) {
            throw new IllegalArgumentException(
                    "TOTP period must be between " + MIN_PERIOD_SECONDS + " and " + MAX_PERIOD_SECONDS + " seconds");
        }
        this.issuer = issuer == null ? "" : issuer.trim();
        this.accountName = accountName.trim();
        this.secret = Arrays.copyOf(secret, secret.length);
        this.algorithm = algorithm;
        this.digits = digits;
        this.periodSeconds = periodSeconds;
    }

    public String getIssuer() {
        return issuer;
    }

    public String getAccountName() {
        return accountName;
    }

    /**
     * Returns a defensive copy of the decoded secret key bytes.
     * Caller should wipe the returned array via {@link Base32Codec#wipe(byte[])} after use.
     */
    public byte[] getSecret() {
        return Arrays.copyOf(secret, secret.length);
    }

    public int getSecretLength() {
        return secret.length;
    }

    public TotpAlgorithm getAlgorithm() {
        return algorithm;
    }

    public int getDigits() {
        return digits;
    }

    public int getPeriodSeconds() {
        return periodSeconds;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TotpSpec)) {
            return false;
        }
        TotpSpec that = (TotpSpec) o;
        return digits == that.digits
                && periodSeconds == that.periodSeconds
                && Objects.equals(issuer, that.issuer)
                && Objects.equals(accountName, that.accountName)
                && algorithm == that.algorithm
                && MessageDigest.isEqual(secret, that.secret);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(issuer, accountName, algorithm, digits, periodSeconds);
        result = 31 * result + Arrays.hashCode(secret);
        return result;
    }

    @Override
    public String toString() {
        return "TotpSpec{issuer='" + issuer
                + "', accountName='" + accountName
                + "', algorithm=" + algorithm
                + ", digits=" + digits
                + ", periodSeconds=" + periodSeconds
                + ", secret=[REDACTED]}";
    }
}
