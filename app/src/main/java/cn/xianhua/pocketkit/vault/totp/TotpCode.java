package cn.xianhua.pocketkit.vault.totp;

import java.util.Objects;

/**
 * Immutable result of a TOTP generation containing the formatted zero-padded code and
 * remaining seconds in the current time step.
 *
 * <p>{@link #toString()} intentionally redacts the live code.
 */
public final class TotpCode {

    private final String code;
    private final int remainingSeconds;
    private final int periodSeconds;
    private final long timeStep;

    public TotpCode(String code, int remainingSeconds, int periodSeconds, long timeStep) {
        if (code == null || code.isEmpty()) {
            throw new IllegalArgumentException("TOTP code must not be empty");
        }
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("TOTP period must be positive");
        }
        if (remainingSeconds < 1 || remainingSeconds > periodSeconds) {
            throw new IllegalArgumentException("Remaining seconds out of bounds for period");
        }
        this.code = code;
        this.remainingSeconds = remainingSeconds;
        this.periodSeconds = periodSeconds;
        this.timeStep = timeStep;
    }

    /**
     * Returns the zero-padded 6-digit or 8-digit one-time code.
     */
    public String getCode() {
        return code;
    }

    /**
     * Returns the number of seconds remaining before the next time step ({@code 1..periodSeconds}).
     */
    public int getRemainingSeconds() {
        return remainingSeconds;
    }

    /**
     * Returns the configured time step period in seconds.
     */
    public int getPeriodSeconds() {
        return periodSeconds;
    }

    /**
     * Returns the RFC 6238 counter value {@code floor(epochSeconds / periodSeconds)}.
     */
    public long getTimeStep() {
        return timeStep;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TotpCode)) {
            return false;
        }
        TotpCode that = (TotpCode) o;
        return remainingSeconds == that.remainingSeconds
                && periodSeconds == that.periodSeconds
                && timeStep == that.timeStep
                && Objects.equals(code, that.code);
    }

    @Override
    public int hashCode() {
        return Objects.hash(code, remainingSeconds, periodSeconds, timeStep);
    }

    @Override
    public String toString() {
        return "TotpCode{code=[REDACTED], remainingSeconds=" + remainingSeconds
                + ", periodSeconds=" + periodSeconds
                + ", timeStep=" + timeStep + "}";
    }
}
