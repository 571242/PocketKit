package cn.xianhua.pocketkit.totp;

import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.OtpAuthUriParser;
import cn.xianhua.pocketkit.vault.totp.TotpAlgorithm;
import cn.xianhua.pocketkit.vault.totp.TotpSpec;

import java.util.Locale;

/**
 * Deprecated delegating wrapper over {@link cn.xianhua.pocketkit.vault.totp.TotpGenerator},
 * {@link Base32Codec}, and {@link OtpAuthUriParser}.
 *
 * @deprecated Use {@link cn.xianhua.pocketkit.vault.totp.TotpGenerator},
 * {@link Base32Codec}, and {@link OtpAuthUriParser} directly.
 */
@Deprecated
public final class TotpGenerator {

    public static final int DEFAULT_DIGITS = cn.xianhua.pocketkit.vault.totp.TotpGenerator.DEFAULT_DIGITS;
    public static final int DEFAULT_PERIOD_SECONDS = cn.xianhua.pocketkit.vault.totp.TotpGenerator.DEFAULT_PERIOD_SECONDS;
    public static final int MIN_DIGITS = 6;
    public static final int MAX_DIGITS = 8;

    public enum Algorithm {
        SHA1("SHA1", "HmacSHA1", TotpAlgorithm.SHA1),
        SHA256("SHA256", "HmacSHA256", TotpAlgorithm.SHA256),
        SHA512("SHA512", "HmacSHA512", TotpAlgorithm.SHA512);

        private final String wireName;
        private final String jcaName;
        private final TotpAlgorithm canonical;

        Algorithm(String wireName, String jcaName, TotpAlgorithm canonical) {
            this.wireName = wireName;
            this.jcaName = jcaName;
            this.canonical = canonical;
        }

        public String getWireName() {
            return wireName;
        }

        public String getJcaName() {
            return jcaName;
        }

        TotpAlgorithm toCanonical() {
            return canonical;
        }

        static Algorithm fromCanonical(TotpAlgorithm alg) {
            if (alg == null) {
                return SHA1;
            }
            switch (alg) {
                case SHA256:
                    return SHA256;
                case SHA512:
                    return SHA512;
                case SHA1:
                default:
                    return SHA1;
            }
        }

        public static Algorithm parse(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return SHA1;
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT).replace("-", "");
            switch (normalized) {
                case "SHA1":
                case "HMACSHA1":
                    return SHA1;
                case "SHA256":
                case "HMACSHA256":
                    return SHA256;
                case "SHA512":
                case "HMACSHA512":
                    return SHA512;
                default:
                    throw new IllegalArgumentException("Unsupported TOTP algorithm: " + raw);
            }
        }
    }

    /** Parsed {@code otpauth://totp/...} provisioning parameters. */
    public static final class ParsedUri {
        private final String issuer;
        private final String accountName;
        private final String base32Secret;
        private final Algorithm algorithm;
        private final int digits;
        private final int periodSeconds;

        public ParsedUri(
                String issuer,
                String accountName,
                String base32Secret,
                Algorithm algorithm,
                int digits,
                int periodSeconds) {
            this.issuer = issuer == null ? "" : issuer;
            this.accountName = accountName == null ? "" : accountName;
            this.base32Secret = base32Secret;
            this.algorithm = algorithm == null ? Algorithm.SHA1 : algorithm;
            this.digits = digits;
            this.periodSeconds = periodSeconds;
        }

        public String getIssuer() {
            return issuer;
        }

        public String getAccountName() {
            return accountName;
        }

        public String getBase32Secret() {
            return base32Secret;
        }

        public Algorithm getAlgorithm() {
            return algorithm;
        }

        public int getDigits() {
            return digits;
        }

        public int getPeriodSeconds() {
            return periodSeconds;
        }
    }

    private TotpGenerator() {
    }

    /**
     * Generates a zero-padded RFC 6238 TOTP code for the given secret bytes and UNIX timestamp.
     */
    public static String generate(
            byte[] secretBytes,
            long epochSeconds,
            int periodSeconds,
            int digits,
            Algorithm algorithm) {
        Algorithm alg = algorithm == null ? Algorithm.SHA1 : algorithm;
        return cn.xianhua.pocketkit.vault.totp.TotpGenerator.generateCode(
                secretBytes,
                epochSeconds,
                alg.toCanonical(),
                digits,
                periodSeconds);
    }

    /**
     * Generates an RFC 4226 HOTP code for the given 64-bit counter.
     */
    public static String generateHotp(
            byte[] secretBytes,
            long counter,
            int digits,
            Algorithm algorithm) {
        Algorithm alg = algorithm == null ? Algorithm.SHA1 : algorithm;
        return cn.xianhua.pocketkit.vault.totp.TotpGenerator.generateHotp(
                secretBytes,
                counter,
                alg.toCanonical(),
                digits);
    }

    /**
     * Returns the number of seconds remaining in the current TOTP window ({@code 1..periodSeconds}).
     */
    public static int remainingSeconds(long epochSeconds, int periodSeconds) {
        return cn.xianhua.pocketkit.vault.totp.TotpGenerator.remainingSeconds(epochSeconds, periodSeconds);
    }

    /**
     * Normalizes a Base32 string by removing whitespace/hyphens/padding and uppercasing.
     */
    public static String normalizeBase32(String input) {
        if (input == null) {
            throw new IllegalArgumentException("Base32 secret must not be null");
        }
        StringBuilder cleaned = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (Character.isWhitespace(c) || c == '-' || c == '=') {
                continue;
            }
            cleaned.append(Character.toUpperCase(c));
        }
        if (cleaned.length() == 0) {
            throw new IllegalArgumentException("Base32 secret must not be empty");
        }
        return cleaned.toString();
    }

    /**
     * Decodes an RFC 4648 Base32 secret string into raw key bytes.
     * Caller is responsible for wiping the returned array with {@link Base32Codec#wipe(byte[])}.
     */
    public static byte[] decodeBase32(String base32) {
        return Base32Codec.decode(normalizeBase32(base32));
    }

    /**
     * Parses a standard {@code otpauth://totp/...} URI by delegating to {@link OtpAuthUriParser}.
     */
    public static ParsedUri parseOtpAuthUri(String rawUri) {
        TotpSpec spec = OtpAuthUriParser.parse(rawUri);
        if (spec.getPeriodSeconds() > 3600) {
            throw new IllegalArgumentException("Unsupported TOTP period: " + spec.getPeriodSeconds());
        }
        byte[] secretBytes = spec.getSecret();
        try {
            String base32Secret = Base32Codec.encode(secretBytes, false);
            return new ParsedUri(
                    spec.getIssuer(),
                    spec.getAccountName(),
                    base32Secret,
                    Algorithm.fromCanonical(spec.getAlgorithm()),
                    spec.getDigits(),
                    spec.getPeriodSeconds());
        } finally {
            Base32Codec.wipe(secretBytes);
        }
    }

    static String urlDecode(String value) {
        return OtpAuthUriParser.percentDecode(value);
    }
}
