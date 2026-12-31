package cn.xianhua.pocketkit.vault;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure Java 17 parser for {@code otpauth://totp/...} enrollment URIs.
 */
public final class TotpUriParser {

    public static final class Spec {
        public final String issuer;
        public final String accountName;
        public final String secret;
        public final int digits;
        public final int periodSeconds;
        public final TotpEngine.Algorithm algorithm;

        public Spec(
                String issuer,
                String accountName,
                String secret,
                int digits,
                int periodSeconds,
                TotpEngine.Algorithm algorithm) {
            this.issuer = issuer == null ? "" : issuer;
            this.accountName = accountName == null ? "" : accountName;
            this.secret = secret;
            this.digits = digits;
            this.periodSeconds = periodSeconds;
            this.algorithm = algorithm == null ? TotpEngine.Algorithm.SHA1 : algorithm;
        }
    }

    private TotpUriParser() {
    }

    public static Spec parse(String rawUri) {
        if (rawUri == null || rawUri.trim().isEmpty()) {
            throw new IllegalArgumentException("请输入有效的 otpauth:// 链接");
        }
        String trimmed = rawUri.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("otpauth 链接格式不正确");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !"otpauth".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("仅支持 otpauth:// 协议链接");
        }
        String host = uri.getHost();
        if (host == null || !"totp".equalsIgnoreCase(host)) {
            throw new IllegalArgumentException("当前仅支持 otpauth://totp/ 动态口令（不支持 HOTP）");
        }

        String rawPath = uri.getRawPath();
        String label = rawPath == null ? "" : decodeComponent(rawPath.startsWith("/") ? rawPath.substring(1) : rawPath).trim();
        String labelIssuer = "";
        String accountName = label;
        int colonIdx = label.indexOf(':');
        if (colonIdx >= 0) {
            labelIssuer = label.substring(0, colonIdx).trim();
            accountName = label.substring(colonIdx + 1).trim();
        }

        Map<String, String> params = parseQuery(uri.getRawQuery());
        String rawSecret = params.get("secret");
        String normalizedSecret = TotpEngine.normalizeBase32Secret(rawSecret);
        // Validate Base32 decodability up front.
        byte[] decoded = TotpEngine.decodeBase32(normalizedSecret);
        VaultKeyDerivation.wipe(decoded);

        String queryIssuer = params.get("issuer");
        String issuer = (queryIssuer != null && !queryIssuer.trim().isEmpty())
                ? queryIssuer.trim()
                : labelIssuer;
        if (issuer.isEmpty() && !accountName.isEmpty()) {
            issuer = accountName;
        }

        int digits = TotpEngine.DEFAULT_DIGITS;
        String rawDigits = params.get("digits");
        if (rawDigits != null && !rawDigits.trim().isEmpty()) {
            try {
                digits = Integer.parseInt(rawDigits.trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("TOTP 位数格式无效：" + rawDigits);
            }
            if (digits != 6 && digits != 8) {
                throw new IllegalArgumentException("TOTP 位数仅支持 6 位或 8 位");
            }
        }

        int period = TotpEngine.DEFAULT_PERIOD_SECONDS;
        String rawPeriod = params.get("period");
        if (rawPeriod != null && !rawPeriod.trim().isEmpty()) {
            try {
                period = Integer.parseInt(rawPeriod.trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("TOTP 周期格式无效：" + rawPeriod);
            }
            if (period <= 0 || period > 3600) {
                throw new IllegalArgumentException("TOTP 周期必须在 1 到 3600 秒之间");
            }
        }

        TotpEngine.Algorithm algorithm = TotpEngine.Algorithm.fromName(params.get("algorithm"));
        return new Spec(issuer, accountName, normalizedSecret, digits, period, algorithm);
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
            String key;
            String value;
            if (eq >= 0) {
                key = decodeComponent(pair.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
                value = decodeComponent(pair.substring(eq + 1));
            } else {
                key = decodeComponent(pair).trim().toLowerCase(Locale.ROOT);
                value = "";
            }
            if (!key.isEmpty()) {
                map.put(key, value);
            }
        }
        return map;
    }

    private static String decodeComponent(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        // Preserve literal '+' as space in query values or literal in paths safely.
        String safe = value.replace("+", "%2B");
        try {
            return URLDecoder.decode(safe, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException ex) {
            throw new IllegalStateException("UTF-8 unavailable", ex);
        }
    }
}
