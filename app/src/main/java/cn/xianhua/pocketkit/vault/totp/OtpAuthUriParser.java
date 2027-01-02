package cn.xianhua.pocketkit.vault.totp;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java parser and validator for {@code otpauth://totp/} URIs.
 *
 * <p>Does not depend on {@code android.net.Uri} so behavior is identical on the host JVM and
 * Android API 26+. Exception messages never echo the raw URI or secret value.
 */
public final class OtpAuthUriParser {

    private static final String SCHEME_OTPAUTH = "otpauth";
    private static final String HOST_TOTP = "totp";

    private OtpAuthUriParser() {
    }

    /**
     * Parses and validates an {@code otpauth://totp/} URI into an immutable {@link TotpSpec}.
     *
     * <p>Defaults applied when optional parameters are omitted:
     * {@code algorithm=SHA1}, {@code digits=6}, {@code period=30}.
     * When both a label prefix issuer ({@code Issuer:account}) and an {@code issuer} query
     * parameter are present and differ, the explicit {@code issuer} query parameter takes
     * precedence.
     *
     * @throws IllegalArgumentException if the URI is malformed or violates TOTP constraints
     */
    public static TotpSpec parse(String uri) {
        if (uri == null || uri.trim().isEmpty()) {
            throw new IllegalArgumentException("otpauth URI must not be empty");
        }

        String trimmed = uri.trim();
        if (trimmed.indexOf('#') >= 0) {
            throw new IllegalArgumentException("Fragments are not supported in otpauth URIs");
        }

        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd <= 0) {
            throw new IllegalArgumentException("Invalid otpauth URI: missing scheme");
        }

        String scheme = trimmed.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!SCHEME_OTPAUTH.equals(scheme)) {
            throw new IllegalArgumentException("Unsupported URI scheme: expected otpauth");
        }

        String afterScheme = trimmed.substring(schemeEnd + 3);
        int queryIndex = afterScheme.indexOf('?');
        String authorityAndPath = queryIndex >= 0 ? afterScheme.substring(0, queryIndex) : afterScheme;
        String rawQuery = queryIndex >= 0 ? afterScheme.substring(queryIndex + 1) : "";

        int pathStart = authorityAndPath.indexOf('/');
        String host = (pathStart >= 0 ? authorityAndPath.substring(0, pathStart) : authorityAndPath)
                .toLowerCase(Locale.ROOT);
        if (!HOST_TOTP.equals(host)) {
            throw new IllegalArgumentException("Unsupported otpauth type: only totp is supported");
        }

        if (pathStart < 0 || pathStart + 1 >= authorityAndPath.length()) {
            throw new IllegalArgumentException("Missing account label in otpauth URI");
        }
        String rawLabel = authorityAndPath.substring(pathStart + 1);
        String decodedLabel = percentDecode(rawLabel, "label");

        String pathIssuer = "";
        String accountName;
        int colonIndex = decodedLabel.indexOf(':');
        if (colonIndex >= 0) {
            pathIssuer = decodedLabel.substring(0, colonIndex).trim();
            accountName = decodedLabel.substring(colonIndex + 1).trim();
        } else {
            accountName = decodedLabel.trim();
        }

        if (accountName.isEmpty()) {
            throw new IllegalArgumentException("Missing account name in otpauth URI");
        }

        if (rawQuery.isEmpty()) {
            throw new IllegalArgumentException("Missing query parameters in otpauth URI");
        }

        Map<String, String> params = parseQuery(rawQuery);

        String rawSecret = params.get("secret");
        if (rawSecret == null || rawSecret.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing required 'secret' parameter");
        }
        byte[] secretBytes = Base32Codec.decode(rawSecret);

        try {
            TotpAlgorithm algorithm = TotpSpec.DEFAULT_ALGORITHM;
            String rawAlgorithm = params.get("algorithm");
            if (rawAlgorithm != null) {
                if (rawAlgorithm.trim().isEmpty()) {
                    throw new IllegalArgumentException("TOTP algorithm parameter must not be empty");
                }
                algorithm = TotpAlgorithm.fromUriName(rawAlgorithm);
            }

            int digits = TotpSpec.DEFAULT_DIGITS;
            String rawDigits = params.get("digits");
            if (rawDigits != null) {
                digits = parseDigits(rawDigits);
            }

            int period = TotpSpec.DEFAULT_PERIOD_SECONDS;
            String rawPeriod = params.get("period");
            if (rawPeriod != null) {
                period = parsePeriod(rawPeriod);
            }

            String queryIssuer = params.get("issuer");
            String resolvedIssuer = resolveIssuer(pathIssuer, queryIssuer);

            return new TotpSpec(resolvedIssuer, accountName, secretBytes, algorithm, digits, period);
        } finally {
            Base32Codec.wipe(secretBytes);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new HashMap<>();
        String[] pairs = rawQuery.split("&", -1);
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("Malformed query parameter in otpauth URI");
            }
            String rawKey = pair.substring(0, eq);
            String rawVal = pair.substring(eq + 1);
            String key = percentDecode(rawKey, "query key").toLowerCase(Locale.ROOT);
            String valueInput = "secret".equals(key) ? rawVal : rawVal.replace('+', ' ');
            String value = percentDecode(valueInput, "secret".equals(key) ? "secret parameter" : "query value");
            if (params.containsKey(key) && isCriticalParam(key)) {
                throw new IllegalArgumentException("Duplicate '" + key + "' parameter in otpauth URI");
            }
            params.put(key, value);
        }
        return params;
    }

    private static boolean isCriticalParam(String key) {
        return "secret".equals(key)
                || "algorithm".equals(key)
                || "digits".equals(key)
                || "period".equals(key)
                || "issuer".equals(key);
    }

    private static int parseDigits(String rawDigits) {
        int digits;
        try {
            digits = Integer.parseInt(rawDigits.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid 'digits' parameter: must be 6 or 8");
        }
        if (digits != 6 && digits != 8) {
            throw new IllegalArgumentException("Unsupported TOTP digit count: " + digits + " (supported: 6, 8)");
        }
        return digits;
    }

    private static int parsePeriod(String rawPeriod) {
        int period;
        try {
            period = Integer.parseInt(rawPeriod.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(
                    "Invalid 'period' parameter: must be an integer between "
                            + TotpSpec.MIN_PERIOD_SECONDS + " and " + TotpSpec.MAX_PERIOD_SECONDS);
        }
        if (period < TotpSpec.MIN_PERIOD_SECONDS || period > TotpSpec.MAX_PERIOD_SECONDS) {
            throw new IllegalArgumentException(
                    "TOTP period must be between "
                            + TotpSpec.MIN_PERIOD_SECONDS + " and " + TotpSpec.MAX_PERIOD_SECONDS + " seconds");
        }
        return period;
    }

    /**
     * Resolves the issuer when present in the path prefix, query parameter, or both.
     * Explicit {@code issuer} query parameter takes precedence over the path prefix on conflict.
     */
    private static String resolveIssuer(String pathIssuer, String queryIssuer) {
        String normalizedQuery = queryIssuer == null ? "" : queryIssuer.trim();
        if (!normalizedQuery.isEmpty()) {
            return normalizedQuery;
        }
        return pathIssuer == null ? "" : pathIssuer.trim();
    }

    /**
     * Strict RFC 3986 UTF-8 percent-decoding. Preserves literal {@code +} characters.
     */
    public static String percentDecode(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return percentDecode(input, "URI");
    }

    /**
     * Strict RFC 3986 UTF-8 percent-decoding. Preserves literal {@code +} characters.
     */
    private static String percentDecode(String input, String context) {
        int len = input.length();
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%') {
                if (i + 2 >= len) {
                    throw new IllegalArgumentException("Invalid percent-encoding in otpauth " + context);
                }
                int hi = hexDigit(input.charAt(i + 1));
                int lo = hexDigit(input.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    throw new IllegalArgumentException("Invalid percent-encoding in otpauth " + context);
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c < 0x80) {
                out.write(c);
            } else {
                int codePoint = input.codePointAt(i);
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
}
