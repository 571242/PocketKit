package android.os;

public final class SystemClock {
    private static final long BASE_NANOS = System.nanoTime();

    public static long elapsedRealtime() {
        return (System.nanoTime() - BASE_NANOS) / 1_000_000L + 10_000L;
    }

    public static long uptimeMillis() {
        return (System.nanoTime() - BASE_NANOS) / 1_000_000L + 10_000L;
    }
}
