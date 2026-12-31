package cn.xianhua.pocketkit.vault;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java 17 RFC 6238 / RFC 4226 TOTP generator and RFC 4648 Base32 decoder.
 *
 * <p>Contains zero Android runtime dependencies so it executes identically on Android and host JVM.
 */
public final class TotpEngine {

    public static final int DEFAULT_DIGITS = 6;
    public static final int DEFAULT_PERIOD_SECONDS = 30;

    public enum Algorithm {
        SHA1("HmacSHA1"),
        SHA256("HmacSHA256"),
        SHA512("HmacSHA512");

        private final String jcaName;

        Algorithm(String jcaName) {
            this.jcaName = jcaName;
        }

        public String getJcaName() {
            return jcaName;
        }

        public static Algorithm fromName(String raw) {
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
                    throw new IllegalArgumentException("不支持的 TOTP 算法：" + raw);
            }
        }

        public static Algorithm fromNameOrDefault(String raw) {
            try {
                return fromName(raw);
            } catch (IllegalArgumentException ex) {
                return SHA1;
            }
        }
    }

    private TotpEngine() {
    }

    /**
     * Normalizes a user-entered Base32 secret by stripping spaces, hyphens, and trailing padding,
     * uppercasing, and validating every character against the RFC 4648 alphabet.
     */
    public static String normalizeBase32Secret(String input) {
        if (input == null) {
            throw new IllegalArgumentException("TOTP 密钥不能为空");
        }
        StringBuilder cleaned = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (ch == ' ' || ch == '-' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '=') {
                continue;
            }
            char upper = Character.toUpperCase(ch);
            if ((upper >= 'A' && upper <= 'Z') || (upper >= '2' && upper <= '7')) {
                cleaned.append(upper);
            } else {
                throw new IllegalArgumentException("无效的 Base32 密钥字符：" + ch);
            }
        }
        if (cleaned.length() == 0) {
            throw new IllegalArgumentException("TOTP 密钥不能为空");
        }
        return cleaned.toString();
    }

    /**
     * Decodes an RFC 4648 Base32 secret string into raw key bytes.
     * Caller should wipe the returned byte array when done.
     */
    public static byte[] decodeBase32(String base32) {
        String normalized = normalizeBase32Secret(base32);
        int outLength = (normalized.length() * 5) / 8;
        if (outLength == 0) {
            throw new IllegalArgumentException("TOTP 密钥长度过短");
        }
        byte[] out = new byte[outLength];
        int buffer = 0;
        int bitsLeft = 0;
        int index = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            int val = (c >= 'A' && c <= 'Z') ? (c - 'A') : (c - '2' + 26);
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out[index++] = (byte) ((buffer >> bitsLeft) & 0xFF);
            }
        }
        return out;
    }

    /**
     * Generates a zero-padded TOTP code for a Base32-encoded secret at the given epoch timestamp.
     */
    public static String generateCode(
            String base32Secret,
            long epochMillis,
            int periodSeconds,
            int digits,
            Algorithm algorithm) {
        byte[] key = decodeBase32(base32Secret);
        try {
            return generateCodeFromKey(key, epochMillis, periodSeconds, digits, algorithm);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /**
     * Generates a zero-padded TOTP code from raw secret bytes at the given epoch timestamp.
     */
    public static String generateCodeFromKey(
            byte[] secretKey,
            long epochMillis,
            int periodSeconds,
            int digits,
            Algorithm algorithm) {
        if (secretKey == null || secretKey.length == 0) {
            throw new IllegalArgumentException("TOTP 密钥不能为空");
        }
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("TOTP 周期必须大于 0 秒");
        }
        if (digits != 6 && digits != 8) {
            throw new IllegalArgumentException("TOTP 位数仅支持 6 位或 8 位");
        }
        Algorithm alg = algorithm == null ? Algorithm.SHA1 : algorithm;
        long counter = timeStep(epochMillis, periodSeconds);
        byte[] counterBytes = ByteBuffer.allocate(8).putLong(counter).array();
        try {
            Mac mac = Mac.getInstance(alg.getJcaName());
            mac.init(new SecretKeySpec(secretKey, alg.getJcaName()));
            byte[] hash = mac.doFinal(counterBytes);
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                    | ((hash[offset + 1] & 0xFF) << 16)
                    | ((hash[offset + 2] & 0xFF) << 8)
                    | (hash[offset + 3] & 0xFF);
            int mod = (digits == 8) ? 100_000_000 : 1_000_000;
            int otp = binary % mod;
            Arrays.fill(hash, (byte) 0);
            return String.format(Locale.ROOT, "%0" + digits + "d", otp);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法初始化 TOTP HMAC 算法：" + alg.getJcaName(), ex);
        }
    }

    /**
     * Formats a raw 6-digit or 8-digit TOTP code into grouped display form
     * (e.g. {@code 123 456} or {@code 1234 5678}).
     */
    public static String formatGrouped(String rawCode) {
        if (rawCode == null) {
            return "";
        }
        int len = rawCode.length();
        if (len == 6) {
            return rawCode.substring(0, 3) + " " + rawCode.substring(3);
        }
        if (len == 8) {
            return rawCode.substring(0, 4) + " " + rawCode.substring(4);
        }
        return rawCode;
    }

    public static long timeStep(long epochMillis, int periodSeconds) {
        int period = periodSeconds > 0 ? periodSeconds : DEFAULT_PERIOD_SECONDS;
        return Math.floorDiv(epochMillis, period * 1000L);
    }

    /**
     * Returns remaining whole seconds in the current TOTP period, in {@code [1, periodSeconds]}.
     */
    public static int remainingSeconds(long epochMillis, int periodSeconds) {
        int period = periodSeconds > 0 ? periodSeconds : DEFAULT_PERIOD_SECONDS;
        long periodMs = period * 1000L;
        long elapsedMs = Math.floorMod(epochMillis, periodMs);
        long remainingMs = periodMs - elapsedMs;
        int sec = (int) ((remainingMs + 999L) / 1000L);
        return Math.max(1, Math.min(period, sec));
    }

    /**
     * Returns remaining smooth fraction in the current TOTP period, in {@code (0.0f, 1.0f]}.
     */
    public static float remainingFraction(long epochMillis, int periodSeconds) {
        int period = periodSeconds > 0 ? periodSeconds : DEFAULT_PERIOD_SECONDS;
        long periodMs = period * 1000L;
        long elapsedMs = Math.floorMod(epochMillis, periodMs);
        long remainingMs = periodMs - elapsedMs;
        return Math.max(0f, Math.min(1f, remainingMs / (float) periodMs));
    }
}
