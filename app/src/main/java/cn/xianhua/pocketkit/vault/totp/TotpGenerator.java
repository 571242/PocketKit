package cn.xianhua.pocketkit.vault.totp;

import java.security.GeneralSecurityException;
import java.time.Clock;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java RFC 6238 TOTP generator backed by standard JCA {@link javax.crypto.Mac}.
 *
 * <p>Supports {@link TotpAlgorithm#SHA1} ({@code HmacSHA1}), {@link TotpAlgorithm#SHA256}
 * ({@code HmacSHA256}), and {@link TotpAlgorithm#SHA512} ({@code HmacSHA512}), 6-digit and
 * 8-digit dynamic truncation, configurable positive periods (default 30 seconds), and
 * deterministic time input via {@link Clock} or {@code long epochSeconds}.
 */
public final class TotpGenerator {

    public static final int DEFAULT_PERIOD_SECONDS = TotpSpec.DEFAULT_PERIOD_SECONDS;
    public static final int DEFAULT_DIGITS = TotpSpec.DEFAULT_DIGITS;

    private static final int MODULO_6_DIGITS = 1_000_000;
    private static final int MODULO_8_DIGITS = 100_000_000;

    private final Clock clock;

    public TotpGenerator() {
        this(Clock.systemUTC());
    }

    public TotpGenerator(Clock clock) {
        if (clock == null) {
            throw new IllegalArgumentException("Clock must not be null");
        }
        this.clock = clock;
    }

    public Clock getClock() {
        return clock;
    }

    public TotpCode generate(TotpSpec spec) {
        return generate(spec, clock);
    }

    public String generateCode(TotpSpec spec) {
        return generateCode(spec, clock);
    }

    public TotpCode generate(byte[] secret, TotpAlgorithm algorithm, int digits, int periodSeconds) {
        return generate(secret, clock, algorithm, digits, periodSeconds);
    }

    public String generateCode(byte[] secret, TotpAlgorithm algorithm, int digits, int periodSeconds) {
        return generateCode(secret, clock, algorithm, digits, periodSeconds);
    }

    public static TotpCode generate(TotpSpec spec, Clock clock) {
        if (clock == null) {
            throw new IllegalArgumentException("Clock must not be null");
        }
        return generate(spec, clock.instant().getEpochSecond());
    }

    public static TotpCode generate(TotpSpec spec, long epochSeconds) {
        if (spec == null) {
            throw new IllegalArgumentException("TOTP spec must not be null");
        }
        byte[] secret = spec.getSecret();
        try {
            return generate(
                    secret,
                    epochSeconds,
                    spec.getAlgorithm(),
                    spec.getDigits(),
                    spec.getPeriodSeconds());
        } finally {
            wipe(secret);
        }
    }

    public static TotpCode generate(
            byte[] secret,
            Clock clock,
            TotpAlgorithm algorithm,
            int digits,
            int periodSeconds) {
        if (clock == null) {
            throw new IllegalArgumentException("Clock must not be null");
        }
        return generate(secret, clock.instant().getEpochSecond(), algorithm, digits, periodSeconds);
    }

    /**
     * Computes both the formatted zero-padded TOTP code and the remaining seconds in the current
     * time step for the given Unix timestamp and period.
     */
    public static TotpCode generate(
            byte[] secret,
            long epochSeconds,
            TotpAlgorithm algorithm,
            int digits,
            int periodSeconds) {
        validateParameters(secret, algorithm, digits, periodSeconds);
        long step = timeStep(epochSeconds, periodSeconds);
        int remaining = remainingSeconds(epochSeconds, periodSeconds);
        String code = computeHotp(secret, step, algorithm, digits);
        return new TotpCode(code, remaining, periodSeconds, step);
    }

    public static String generateCode(TotpSpec spec, Clock clock) {
        return generate(spec, clock).getCode();
    }

    public static String generateCode(TotpSpec spec, long epochSeconds) {
        return generate(spec, epochSeconds).getCode();
    }

    public static String generateCode(
            byte[] secret,
            Clock clock,
            TotpAlgorithm algorithm,
            int digits,
            int periodSeconds) {
        return generate(secret, clock, algorithm, digits, periodSeconds).getCode();
    }

    public static String generateCode(
            byte[] secret,
            long epochSeconds,
            TotpAlgorithm algorithm,
            int digits,
            int periodSeconds) {
        return generate(secret, epochSeconds, algorithm, digits, periodSeconds).getCode();
    }

    /**
     * Generates a zero-padded RFC 4226 HOTP code for the given 64-bit counter.
     */
    public static String generateHotp(byte[] secret, long counter, TotpAlgorithm algorithm, int digits) {
        validateSecretAndDigits(secret, algorithm, digits);
        return computeHotp(secret, counter, algorithm, digits);
    }

    /**
     * Computes the RFC 6238 time-step counter {@code floor(epochSeconds / periodSeconds)} with T0 = 0.
     */
    public static long timeStep(long epochSeconds, int periodSeconds) {
        validatePeriod(periodSeconds);
        return Math.floorDiv(epochSeconds, (long) periodSeconds);
    }

    /**
     * Computes how many seconds remain in the current time step ({@code 1..periodSeconds}).
     */
    public static int remainingSeconds(long epochSeconds, int periodSeconds) {
        validatePeriod(periodSeconds);
        int elapsed = (int) Math.floorMod(epochSeconds, (long) periodSeconds);
        return periodSeconds - elapsed;
    }

    /**
     * Computes how many seconds remain in the current time step using the supplied {@link Clock}.
     */
    public static int remainingSeconds(Clock clock, int periodSeconds) {
        if (clock == null) {
            throw new IllegalArgumentException("Clock must not be null");
        }
        return remainingSeconds(clock.instant().getEpochSecond(), periodSeconds);
    }

    /**
     * Overwrites all bytes in {@code buffer} with zero. Safe to call with {@code null}.
     */
    public static void wipe(byte[] buffer) {
        Base32Codec.wipe(buffer);
    }

    /**
     * Overwrites all characters in {@code buffer} with NUL. Safe to call with {@code null}.
     */
    public static void wipe(char[] buffer) {
        Base32Codec.wipe(buffer);
    }

    private static String computeHotp(byte[] secret, long counter, TotpAlgorithm algorithm, int digits) {
        byte[] counterBytes = new byte[8];
        for (int i = 7; i >= 0; i--) {
            counterBytes[i] = (byte) (counter & 0xFFL);
            counter >>>= 8;
        }

        byte[] hmac = null;
        try {
            Mac mac = Mac.getInstance(algorithm.getJcaAlgorithm());
            mac.init(new SecretKeySpec(secret, algorithm.getJcaAlgorithm()));
            hmac = mac.doFinal(counterBytes);

            int offset = hmac[hmac.length - 1] & 0x0F;
            int binary = ((hmac[offset] & 0x7F) << 24)
                    | ((hmac[offset + 1] & 0xFF) << 16)
                    | ((hmac[offset + 2] & 0xFF) << 8)
                    | (hmac[offset + 3] & 0xFF);

            int modulo = digits == 6 ? MODULO_6_DIGITS : MODULO_8_DIGITS;
            int otp = binary % modulo;
            return formatZeroPadded(otp, digits);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("JCA Mac computation failed for " + algorithm.getJcaAlgorithm(), ex);
        } finally {
            wipe(hmac);
            wipe(counterBytes);
        }
    }

    private static String formatZeroPadded(int value, int digits) {
        char[] out = new char[digits];
        int remaining = value;
        for (int i = digits - 1; i >= 0; i--) {
            out[i] = (char) ('0' + (remaining % 10));
            remaining /= 10;
        }
        return new String(out);
    }

    private static void validateParameters(byte[] secret, TotpAlgorithm algorithm, int digits, int periodSeconds) {
        validateSecretAndDigits(secret, algorithm, digits);
        validatePeriod(periodSeconds);
    }

    private static void validateSecretAndDigits(byte[] secret, TotpAlgorithm algorithm, int digits) {
        if (secret == null || secret.length == 0) {
            throw new IllegalArgumentException("TOTP secret must not be empty");
        }
        if (algorithm == null) {
            throw new IllegalArgumentException("TOTP algorithm must not be null");
        }
        if (digits != 6 && digits != 8) {
            throw new IllegalArgumentException("Unsupported TOTP digit count: " + digits + " (supported: 6, 8)");
        }
    }

    private static void validatePeriod(int periodSeconds) {
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("TOTP period must be positive");
        }
    }
}
