package cn.xianhua.pocketkit.vault;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java parser and validator for {@code otpauth://totp/} URIs and manual Base32 secrets.
 *
 * <p>Shared by live camera QR scanning, static QR image import, {@code otpauth://} URI paste,
 * and manual Base32 secret entry so all four enrollment paths enforce identical rules.
 */
public final class TotpUriParser {

    private static final String SCHEME_PREFIX = "otpauth://";

    private TotpUriParser() {
    }

    /**
     * Parses and validates an {@code otpauth://totp/} URI string.
     */
    public static TotpEnrollmentData parseOtpAuthUri(String rawUri) throws TotpParseException {
        if (rawUri == null) {
            throw new TotpParseException(TotpParseException.ErrorKind.EMPTY, "内容为空，请扫描或输入 otpauth://totp/ 二维码");
        }
        String trimmed = rawUri.trim();
        if (trimmed.isEmpty()) {
            throw new TotpParseException(TotpParseException.ErrorKind.EMPTY, "内容为空，请扫描或输入 otpauth://totp/ 二维码");
        }
        if (trimmed.length() < SCHEME_PREFIX.length()
                || !trimmed.regionMatches(true, 0, SCHEME_PREFIX, 0, SCHEME_PREFIX.length())) {
            throw new TotpParseException(
                    TotpParseException.ErrorKind.NOT_OTPAUTH,
                    "仅支持 otpauth://totp/ 格式的两步验证二维码，请重新扫描或改用手动输入");
        }

        String remainder = trimmed.substring(SCHEME_PREFIX.length());
        int slashIdx = remainder.indexOf('/');
        int queryIdx = remainder.indexOf('?');
        int typeEnd;
        if (slashIdx >= 0 && (queryIdx < 0 || slashIdx < queryIdx)) {
            typeEnd = slashIdx;
        } else if (queryIdx >= 0) {
            typeEnd = queryIdx;
        } else {
            typeEnd = remainder.length();
        }

        String otpType = remainder.substring(0, typeEnd).toLowerCase(Locale.ROOT);
        if ("hotp".equals(otpType)) {
            throw new TotpParseException(
                    TotpParseException.ErrorKind.UNSUPPORTED_HOTP,
                    "暂不支持计数器型 otpauth://hotp/ 二维码，仅支持基于时间的 otpauth://totp/ 验证器");
        }
        if (!"totp".equals(otpType)) {
            throw new TotpParseException(
                    TotpParseException.ErrorKind.NOT_OTPAUTH,
                    "仅支持 otpauth://totp/ 格式的两步验证二维码，不支持的类型：" + otpType);
        }

        String rawLabel = "";
        String rawQuery = "";
        if (queryIdx >= 0) {
            if (slashIdx >= 0 && slashIdx < queryIdx) {
                rawLabel = remainder.substring(slashIdx + 1, queryIdx);
            }
            rawQuery = remainder.substring(queryIdx + 1);
            int fragmentIdx = rawQuery.indexOf('#');
            if (fragmentIdx >= 0) {
                rawQuery = rawQuery.substring(0, fragmentIdx);
            }
        } else if (slashIdx >= 0) {
            rawLabel = remainder.substring(slashIdx + 1);
            int fragmentIdx = rawLabel.indexOf('#');
            if (fragmentIdx >= 0) {
                rawLabel = rawLabel.substring(0, fragmentIdx);
            }
        }

        String decodedLabel = percentDecode(rawLabel);
        String labelIssuer = "";
        String accountLabel = decodedLabel.trim();
        int colonIdx = decodedLabel.indexOf(':');
        if (colonIdx >= 0) {
            labelIssuer = decodedLabel.substring(0, colonIdx).trim();
            accountLabel = decodedLabel.substring(colonIdx + 1).trim();
        }

        Map<String, String> params = parseQuery(rawQuery);
        String queryIssuer = params.get("issuer");
        String issuer = (queryIssuer != null && !queryIssuer.trim().isEmpty())
                ? queryIssuer.trim()
                : labelIssuer;

        String secret = normalizeAndValidateBase32(params.get("secret"));
        TotpAlgorithm algorithm = TotpAlgorithm.fromParam(params.get("algorithm"));
        int digits = parseDigits(params.get("digits"));
        int period = parsePeriod(params.get("period"));

        return new TotpEnrollmentData(issuer, accountLabel, secret, algorithm, digits, period);
    }

    /**
     * Validates manual Base32 entry fields through the exact same rules as URI parsing.
     */
    public static TotpEnrollmentData parseManualEntry(
            String issuer,
            String accountLabel,
            String rawSecret,
            String algorithmParam,
            String digitsParam,
            String periodParam) throws TotpParseException {
        String normalizedSecret = normalizeAndValidateBase32(rawSecret);
        TotpAlgorithm algorithm = TotpAlgorithm.fromParam(algorithmParam);
        int digits = parseDigits(digitsParam);
        int period = parsePeriod(periodParam);
        String cleanIssuer = issuer == null ? "" : issuer.trim();
        String cleanAccount = accountLabel == null ? "" : accountLabel.trim();
        return new TotpEnrollmentData(cleanIssuer, cleanAccount, normalizedSecret, algorithm, digits, period);
    }

    /**
     * Normalizes a Base32 secret (removes whitespace/hyphens, uppercases, strips trailing '=')
     * and verifies it is valid RFC 4648 Base32 decoding to at least 1 byte.
     */
    public static String normalizeAndValidateBase32(String rawSecret) throws TotpParseException {
        if (rawSecret == null) {
            throw new TotpParseException(TotpParseException.ErrorKind.INVALID_SECRET, "缺少 Base32 密钥（secret）");
        }
        StringBuilder cleaned = new StringBuilder(rawSecret.length());
        for (int i = 0; i < rawSecret.length(); i++) {
            char c = rawSecret.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '-') {
                continue;
            }
            cleaned.append(Character.toUpperCase(c));
        }
        // Strip trailing '=' padding only.
        int end = cleaned.length();
        while (end > 0 && cleaned.charAt(end - 1) == '=') {
            end--;
        }
        String normalized = cleaned.substring(0, end);
        if (normalized.isEmpty()) {
            throw new TotpParseException(TotpParseException.ErrorKind.INVALID_SECRET, "Base32 密钥不能为空");
        }
        int mod = normalized.length() % 8;
        if (mod == 1 || mod == 3 || mod == 6) {
            throw new TotpParseException(TotpParseException.ErrorKind.INVALID_SECRET, "Base32 密钥长度无效，请检查是否缺少字符");
        }
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= '2' && c <= '7'))) {
                throw new TotpParseException(
                        TotpParseException.ErrorKind.INVALID_SECRET,
                        "Base32 密钥包含非法字符（仅允许 A-Z 与 2-7）");
            }
        }
        byte[] decoded = decodeBase32(normalized);
        try {
            if (decoded.length == 0) {
                throw new TotpParseException(TotpParseException.ErrorKind.INVALID_SECRET, "Base32 密钥无效");
            }
        } finally {
            wipe(decoded);
        }
        return normalized;
    }

    /**
     * Decodes a normalized RFC 4648 Base32 string (uppercase, without padding) into raw bytes.
     * Caller is responsible for wiping the returned byte array in a {@code finally} block.
     */
    public static byte[] decodeBase32(String normalizedSecret) throws TotpParseException {
        if (normalizedSecret == null || normalizedSecret.isEmpty()) {
            throw new TotpParseException(TotpParseException.ErrorKind.INVALID_SECRET, "Base32 密钥不能为空");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((normalizedSecret.length() * 5) / 8);
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < normalizedSecret.length(); i++) {
            char c = normalizedSecret.charAt(i);
            int val;
            if (c >= 'A' && c <= 'Z') {
                val = c - 'A';
            } else if (c >= '2' && c <= '7') {
                val = 26 + (c - '2');
            } else {
                throw new TotpParseException(
                        TotpParseException.ErrorKind.INVALID_SECRET,
                        "Base32 密钥包含非法字符（仅允许 A-Z 与 2-7）");
            }
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out.write((buffer >> bitsLeft) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    public static int parseDigits(String rawDigits) throws TotpParseException {
        if (rawDigits == null || rawDigits.trim().isEmpty()) {
            return TotpEnrollmentData.DEFAULT_DIGITS;
        }
        int digits;
        try {
            digits = Integer.parseInt(rawDigits.trim());
        } catch (NumberFormatException ex) {
            throw new TotpParseException(TotpParseException.ErrorKind.INVALID_DIGITS, "验证码位数无效（仅支持 6 或 8 位）");
        }
        if (digits != 6 && digits != 8) {
            throw new TotpParseException(TotpParseException.ErrorKind.INVALID_DIGITS, "验证码位数仅支持 6 或 8 位，收到：" + digits);
        }
        return digits;
    }

    public static int parsePeriod(String rawPeriod) throws TotpParseException {
        if (rawPeriod == null || rawPeriod.trim().isEmpty()) {
            return TotpEnrollmentData.DEFAULT_PERIOD;
        }
        int period;
        try {
            period = Integer.parseInt(rawPeriod.trim());
        } catch (NumberFormatException ex) {
            throw new TotpParseException(TotpParseException.ErrorKind.INVALID_PERIOD, "刷新周期必须为正整数秒数");
        }
        if (period < TotpEnrollmentData.MIN_PERIOD || period > TotpEnrollmentData.MAX_PERIOD) {
            throw new TotpParseException(
                    TotpParseException.ErrorKind.INVALID_PERIOD,
                    "刷新周期需在 " + TotpEnrollmentData.MIN_PERIOD + "–" + TotpEnrollmentData.MAX_PERIOD + " 秒之间");
        }
        return period;
    }

    public static void wipe(byte[] data) {
        if (data != null) {
            Arrays.fill(data, (byte) 0);
        }
    }

    public static void wipe(char[] data) {
        if (data != null) {
            Arrays.fill(data, '\0');
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) throws TotpParseException {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return params;
        }
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key;
            String value;
            if (eq >= 0) {
                key = percentDecode(pair.substring(0, eq)).toLowerCase(Locale.ROOT);
                value = percentDecode(pair.substring(eq + 1));
            } else {
                key = percentDecode(pair).toLowerCase(Locale.ROOT);
                value = "";
            }
            if (!key.isEmpty() && !params.containsKey(key)) {
                params.put(key, value);
            }
        }
        return params;
    }

    static String percentDecode(String input) throws TotpParseException {
        if (input == null || input.isEmpty()) {
            return "";
        }
        if (input.indexOf('%') < 0) {
            return input;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '%') {
                if (i + 2 >= input.length()) {
                    throw new TotpParseException(TotpParseException.ErrorKind.MALFORMED_URI, "URI 百分号编码不完整");
                }
                int hi = hexDigit(input.charAt(i + 1));
                int lo = hexDigit(input.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    throw new TotpParseException(TotpParseException.ErrorKind.MALFORMED_URI, "URI 包含无效的百分号编码");
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
        if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
        return -1;
    }
}
