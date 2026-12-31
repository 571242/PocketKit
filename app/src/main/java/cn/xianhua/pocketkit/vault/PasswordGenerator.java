package cn.xianhua.pocketkit.vault;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shared {@link SecureRandom}-backed password generator and entropy estimator.
 *
 * <p>Used by both {@code D03} ({@code KeyCleanTool}) and {@code D06} ({@code VaultActivity})
 * so password generation and strength feedback stay consistent across PocketKit.
 */
public final class PasswordGenerator {

    public static final int MIN_LENGTH = 8;
    public static final int MAX_LENGTH = 64;
    public static final int DEFAULT_LENGTH = 16;

    public static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    public static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
    public static final String DIGITS = "0123456789";
    public static final String SYMBOLS = "!@#$%^&*()-_=+[]{}?";
    public static final String AMBIGUOUS = "0O1lI|`'\"";

    private static final SecureRandom RNG = new SecureRandom();

    private PasswordGenerator() {
    }

    public static final class Options {
        public final int length;
        public final boolean upper;
        public final boolean lower;
        public final boolean digits;
        public final boolean symbols;
        public final boolean excludeAmbiguous;

        public Options(int length, boolean upper, boolean lower, boolean digits, boolean symbols, boolean excludeAmbiguous) {
            this.length = length;
            this.upper = upper;
            this.lower = lower;
            this.digits = digits;
            this.symbols = symbols;
            this.excludeAmbiguous = excludeAmbiguous;
        }

        public static Options defaults() {
            return new Options(DEFAULT_LENGTH, true, true, true, true, true);
        }
    }

    public static final class Result {
        public final String password;
        public final int poolSize;
        public final double entropyBits;
        public final String strengthLabel;

        public Result(String password, int poolSize, double entropyBits, String strengthLabel) {
            this.password = password;
            this.poolSize = poolSize;
            this.entropyBits = entropyBits;
            this.strengthLabel = strengthLabel;
        }
    }

    public static String buildCharset(boolean upper, boolean lower, boolean digits, boolean symbols, boolean excludeAmbiguous) {
        StringBuilder raw = new StringBuilder();
        if (upper) raw.append(UPPER);
        if (lower) raw.append(LOWER);
        if (digits) raw.append(DIGITS);
        if (symbols) raw.append(SYMBOLS);
        if (!excludeAmbiguous) {
            return raw.toString();
        }
        StringBuilder filtered = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (AMBIGUOUS.indexOf(c) < 0) {
                filtered.append(c);
            }
        }
        return filtered.toString();
    }

    public static double calculateEntropyBits(int length, int poolSize) {
        if (length <= 0 || poolSize <= 1) {
            return 0.0;
        }
        return length * (Math.log(poolSize) / Math.log(2.0));
    }

    public static String strengthLabel(double entropyBits) {
        if (entropyBits >= 100.0) {
            return "极强（抗离线暴力破解）";
        }
        if (entropyBits >= 75.0) {
            return "强";
        }
        if (entropyBits >= 55.0) {
            return "中等";
        }
        return "偏弱（建议增加长度或字符种类）";
    }

    public static Result generate(Options options) {
        if (options == null) {
            throw new IllegalArgumentException("Options must not be null");
        }
        if (options.length < MIN_LENGTH || options.length > MAX_LENGTH) {
            throw new IllegalArgumentException("长度需在 " + MIN_LENGTH + " 到 " + MAX_LENGTH + " 之间");
        }
        String pool = buildCharset(options.upper, options.lower, options.digits, options.symbols, options.excludeAmbiguous);
        if (pool.isEmpty()) {
            throw new IllegalArgumentException("请至少勾选一种字符集");
        }
        String password = generateFromPool(
                options.length,
                pool,
                options.upper,
                options.lower,
                options.digits,
                options.symbols,
                options.excludeAmbiguous);
        double entropy = calculateEntropyBits(options.length, pool.length());
        return new Result(password, pool.length(), entropy, strengthLabel(entropy));
    }

    public static String generateFromPool(
            int length,
            String pool,
            boolean upper,
            boolean lower,
            boolean digits,
            boolean symbols,
            boolean excludeAmbiguous) {
        if (length < MIN_LENGTH || length > MAX_LENGTH) {
            throw new IllegalArgumentException("长度需在 " + MIN_LENGTH + " 到 " + MAX_LENGTH + " 之间");
        }
        if (pool == null || pool.isEmpty()) {
            throw new IllegalArgumentException("请至少勾选一种字符集");
        }
        List<Character> chars = new ArrayList<>(length);
        addOneRequired(chars, upper ? UPPER : "", excludeAmbiguous);
        addOneRequired(chars, lower ? LOWER : "", excludeAmbiguous);
        addOneRequired(chars, digits ? DIGITS : "", excludeAmbiguous);
        addOneRequired(chars, symbols ? SYMBOLS : "", excludeAmbiguous);
        while (chars.size() < length) {
            chars.add(pool.charAt(RNG.nextInt(pool.length())));
        }
        Collections.shuffle(chars, RNG);
        StringBuilder sb = new StringBuilder(length);
        for (char c : chars) {
            sb.append(c);
        }
        return sb.toString();
    }

    public static void nextBytes(byte[] out) {
        RNG.nextBytes(out);
    }

    private static void addOneRequired(List<Character> out, String group, boolean excludeAmbiguous) {
        if (group.isEmpty()) {
            return;
        }
        StringBuilder valid = new StringBuilder(group.length());
        for (int i = 0; i < group.length(); i++) {
            char c = group.charAt(i);
            if (!excludeAmbiguous || AMBIGUOUS.indexOf(c) < 0) {
                valid.append(c);
            }
        }
        if (valid.length() > 0) {
            out.add(valid.charAt(RNG.nextInt(valid.length())));
        }
    }
}
