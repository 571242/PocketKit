package cn.xianhua.pocketkit.browser;

import java.io.File;

/**
 * Pure Java 17 helper that waits bounded for Chromium's WebView cookie store
 * ({@code Default/Cookies} and {@code Default/Cookies-journal}) to stabilize after flush.
 */
public final class PrivateBrowserCookieSettler {
    static final long TIMEOUT_MS = 3000L;
    static final long STABLE_MS = 200L;
    static final long POLL_INTERVAL_MS = 100L;

    interface Clock {
        long nowMs();
        void sleep(long millis) throws InterruptedException;
    }

    private static final Clock SYSTEM_CLOCK = new Clock() {
        @Override public long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }

        @Override public void sleep(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }
    };

    private PrivateBrowserCookieSettler() { }

    /** @return true when the cookie store stopped changing; false on bounded timeout or interruption. */
    public static boolean settle(File profile) {
        return settle(profile, SYSTEM_CLOCK);
    }

    static boolean settle(File profile, Clock clock) {
        if (profile == null) return true;
        File cookies = new File(profile, "Default/Cookies");
        File journalFile = new File(profile, "Default/Cookies-journal");
        long last = -1L;
        long stableSince = 0L;
        boolean hasStableStart = false;
        long deadline = clock.nowMs() + TIMEOUT_MS;
        while (clock.nowMs() < deadline) {
            long now = clock.nowMs();
            long stamp = cookies.lastModified();
            boolean journal = journalFile.exists();
            if (stamp > 0L && stamp == last && !journal) {
                if (!hasStableStart) {
                    stableSince = now;
                    hasStableStart = true;
                }
                if (now - stableSince >= STABLE_MS) return true;
            } else {
                last = stamp;
                hasStableStart = false;
            }
            try {
                clock.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
