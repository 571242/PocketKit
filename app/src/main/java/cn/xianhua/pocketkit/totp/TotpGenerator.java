package cn.xianhua.pocketkit.totp;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java 17 RFC 6238 / RFC 4226 TOTP generator, RFC 4648 Base32 decoder, and
 * {@code otpauth://totp/...} URI parser.
 */
public final class TotpGenerator {

    public static final int DEFAULT_DIGITS = 6;
    public static final int DEFAULT_PERIOD_SECONDS = 30;
    public static final int MIN_DIGITS = 6;
    public static final int MAX_DIGITS = 8;

    public enum Algorithm {
        SHA1("SHA1", "HmacSHA1"),
        SHA256("SHA256", "HmacSHA256"),
        SHA512("SHA512", "HmacSHA512");

        private final String wireName;
        private final String jcaName;

        Algorithm(String wireName, String jcaName) {
            this.wireName = wireName;
            this.jcaName = jcaName;
        }

        public String getWireName() {
            return wireName;
        }

        public String getJcaName() {
            return jcaName;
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

    private static final int[] DIGITS_POWER = {
            1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000
    };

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
        if (secretBytes == null || secretBytes.length == 0) {
            throw new IllegalArgumentException("TOTP secret must not be empty");
        }
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("TOTP period must be positive");
        }
        if (digits < MIN_DIGITS || digits > MAX_DIGITS) {
            throw new IllegalArgumentException("TOTP digits must be between 6 and 8");
        }
        Algorithm alg = algorithm == null ? Algorithm.SHA1 : algorithm;
        long counter = Math.floorDiv(epochSeconds, periodSeconds);
        return generateHotp(secretBytes, counter, digits, alg);
    }

    /**
     * Generates an RFC 4226 HOTP code for the given 64-bit counter.
     */
    public static String generateHotp(
            byte[] secretBytes,
            long counter,
            int digits,
            Algorithm algorithm) {
        if (secretBytes == null || secretBytes.length == 0) {
            throw new IllegalArgumentException("HOTP secret must not be empty");
        }
        if (digits < MIN_DIGITS || digits > MAX_DIGITS) {
            throw new IllegalArgumentException("HOTP digits must be between 6 and 8");
        }
        Algorithm alg = algorithm == null ? Algorithm.SHA1 : algorithm;
        byte[] counterBytes = ByteBuffer.allocate(8).putLong(counter).array();
        byte[] hmac = null;
        try {
            Mac mac = Mac.getInstance(alg.getJcaName());
            mac.init(new SecretKeySpec(secretBytes, alg.getJcaName()));
            hmac = mac.doFinal(counterBytes);
            int offset = hmac[hmac.length - 1] & 0x0F;
            int binary = ((hmac[offset] & 0x7F) << 24)
                    | ((hmac[offset + 1] & 0xFF) << 16)
                    | ((hmac[offset + 2] & 0xFF) << 8)
                    | (hmac[offset + 3] & 0xFF);
            int otp = binary % DIGITS_POWER[digits];
            StringBuilder out = new StringBuilder(digits);
            String raw = Integer.toString(otp);
            for (int i = raw.length(); i < digits; i++) {
                out.append('0');
            }
            out.append(raw);
            return out.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC algorithm unavailable: " + alg.getJcaName(), ex);
        } finally {
            Arrays.fill(counterBytes, (byte) 0);
            if (hmac != null) {
                Arrays.fill(hmac, (byte) 0);
            }
        }
    }

    /**
     * Returns the number of seconds remaining in the current TOTP window ({@code 1..periodSeconds}).
     */
    public static int remainingSeconds(long epochSeconds, int periodSeconds) {
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("TOTP period must be positive");
        }
        long elapsedInWindow = Math.floorMod(epochSeconds, periodSeconds);
        return (int) (periodSeconds - elapsedInWindow);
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
     * Caller is responsible for wiping the returned array with {@link Arrays#fill(byte[], byte)}.
     */
    public static byte[] decodeBase32(String base32) {
        String normalized = normalizeBase32(base32);
        byte[] out = new byte[(normalized.length() * 5) / 8];
        int buffer = 0;
        int bitsLeft = 0;
        int outIndex = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            int val;
            if (c >= 'A' && c <= 'Z') {
                val = c - 'A';
            } else if (c >= '2' && c <= '7') {
                val = 26 + (c - '2');
            } else {
                Arrays.fill(out, (byte) 0);
                throw new IllegalArgumentException("Invalid Base32 character at index " + i);
            }
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out[outIndex++] = (byte) ((buffer >> bitsLeft) & 0xFF);
            }
        }
        if (outIndex == 0) {
            Arrays.fill(out, (byte) 0);
            throw new IllegalArgumentException("Base32 secret is too short");
        }
        if (outIndex == out.length) {
            return out;
        }
        byte[] trimmed = Arrays.copyOf(out, outIndex);
        Arrays.fill(out, (byte) 0);
        return trimmed;
    }

    /**
     * Parses a standard {@code otpauth://totp/...} URI.
     */
    public static ParsedUri parseOtpAuthUri(String rawUri) {
        if (rawUri == null || rawUri.trim().isEmpty()) {
            throw new IllegalArgumentException("otpauth URI must not be empty");
        }
        URI uri;
        try {
            uri = URI.create(rawUri.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Malformed otpauth URI", ex);
        }
        if (!"otpauth".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("URI scheme must be otpauth");
        }
        if (!"totp".equalsIgnoreCase(uri.getHost())) {
            throw new IllegalArgumentException("Only otpauth://totp URIs are supported");
        }

        String rawPath = uri.getRawPath();
        String label = rawPath == null ? "" : rawPath;
        if (label.startsWith("/")) {
            label = label.substring(1);
        }
        label = urlDecode(label);

        String labelIssuer = "";
        String accountName = label;
        int colon = label.indexOf(':');
        if (colon >= 0) {
            labelIssuer = label.substring(0, colon).trim();
            accountName = label.substring(colon + 1).trim();
        }

        Map<String, String> params = parseQuery(uri.getRawQuery());
        String secret = params.get("secret");
        if (secret == null || secret.trim().isEmpty()) {
            throw new IllegalArgumentException("otpauth URI missing secret parameter");
        }
        String normalizedSecret = normalizeBase32(secret);
        // Validate Base32 immediately and wipe the test-decoded bytes.
        byte[] probe = decodeBase32(normalizedSecret);
        Arrays.fill(probe, (byte) 0);

        String paramIssuer = params.get("issuer");
        String issuer = (paramIssuer != null && !paramIssuer.trim().isEmpty())
                ? paramIssuer.trim()
                : labelIssuer;
        Algorithm algorithm = Algorithm.parse(params.get("algorithm"));
        int digits = parsePositiveInt(params.get("digits"), DEFAULT_DIGITS, "digits");
        if (digits < MIN_DIGITS || digits > MAX_DIGITS) {
            throw new IllegalArgumentException("Unsupported TOTP digits: " + digits);
        }
        int period = parsePositiveInt(params.get("period"), DEFAULT_PERIOD_SECONDS, "period");
        if (period <= 0 || period > 3600) {
            throw new IllegalArgumentException("Unsupported TOTP period: " + period);
        }
        return new ParsedUri(issuer, accountName, normalizedSecret, algorithm, digits, period);
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return map;
        }
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? urlDecode(pair.substring(0, eq)) : urlDecode(pair);
            String value = eq >= 0 ? urlDecode(pair.substring(eq + 1)) : "";
            map.put(key.toLowerCase(Locale.ROOT), value);
        }
        return map;
    }

    /**
     * Strict RFC 3986 UTF-8 percent-decoding that preserves literal {@code +} characters.
     */
    static String urlDecode(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        int len = value.length();
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= len) {
                    throw new IllegalArgumentException("Invalid percent-encoding in otpauth URI");
                }
                int hi = hexDigit(value.charAt(i + 1));
                int lo = hexDigit(value.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    throw new IllegalArgumentException("Invalid percent-encoding in otpauth URI");
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c < 0x80) {
                out.write(c);
            } else {
                int codePoint = value.codePointAt(i);
                byte[] utf8 = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
                i += Character.charCount(codePoint) - 1;
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return -1;
    }

    private static int parsePositiveInt(String raw, int defaultValue, String fieldName) {
        if (raw == null || raw.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed <= 0) {
                throw new IllegalArgumentException("Invalid " + fieldName + ": " + raw);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid " + fieldName + ": " + raw, ex);
        }
    }
}
