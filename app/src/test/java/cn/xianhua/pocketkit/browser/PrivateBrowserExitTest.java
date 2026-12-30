package cn.xianhua.pocketkit.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Pure Java 17 unit tests for {@link PrivateBrowserCookieSettler}, covering stable cookies,
 * active journal waits, modification resets, bounded timeouts, and thread interruption.
 */
public final class PrivateBrowserExitTest {

    private Path tempDir;

    private static final class FakeClock implements PrivateBrowserCookieSettler.Clock {
        long now;
        int sleeps;
        SleepHook onSleep;

        @FunctionalInterface
        interface SleepHook {
            void beforeAdvance(int sleepCount, long currentNow) throws InterruptedException;
        }

        @Override public long nowMs() {
            return now;
        }

        @Override public void sleep(long millis) throws InterruptedException {
            sleeps++;
            if (onSleep != null) {
                onSleep.beforeAdvance(sleeps, now);
            }
            now += millis;
        }
    }

    @Before public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("private-browser-exit-test");
    }

    @After public void tearDown() throws IOException {
        Thread.interrupted();
        if (tempDir != null && Files.exists(tempDir)) {
            try (Stream<Path> walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (IOException ignored) { }
                });
            }
        }
    }

    @Test public void nullProfileReturnsTrueImmediately() {
        FakeClock clock = new FakeClock();
        assertTrue(PrivateBrowserCookieSettler.settle(null, clock));
        assertEquals(0, clock.sleeps);
        assertEquals(0L, clock.now);
    }

    @Test public void stableCookiesSettleAfterStableWindow() throws IOException {
        File profile = tempDir.toFile();
        File cookies = createFile(profile, "Default/Cookies", 1_700_000_000_000L);
        assertTrue(cookies.exists());

        FakeClock clock = new FakeClock();
        assertTrue(PrivateBrowserCookieSettler.settle(profile, clock));
        // Poll 1 observes initial stamp (t=0), Poll 2 starts stability window (t=100),
        // Poll 3 checks t=200 (100ms elapsed), Poll 4 checks t=300 (200ms elapsed -> settled).
        assertEquals(3, clock.sleeps);
        assertEquals(300L, clock.now);
    }

    @Test public void waitsForActiveJournalToClearBeforeSettling() throws IOException {
        File profile = tempDir.toFile();
        createFile(profile, "Default/Cookies", 1_700_000_000_000L);
        File journal = createFile(profile, "Default/Cookies-journal", 1_700_000_000_000L);

        FakeClock clock = new FakeClock();
        clock.onSleep = (sleepCount, currentNow) -> {
            if (sleepCount == 4) {
                assertTrue(journal.delete());
            }
        };

        assertTrue(PrivateBrowserCookieSettler.settle(profile, clock));
        assertFalse(journal.exists());
        // Journal removed during sleep #4 (t=400). Stability window starts at t=400, settles at t=600.
        assertEquals(6, clock.sleeps);
        assertEquals(600L, clock.now);
    }

    @Test public void resetsStabilityWindowWhenCookiesChange() throws IOException {
        File profile = tempDir.toFile();
        File cookies = createFile(profile, "Default/Cookies", 1_700_000_000_000L);

        FakeClock clock = new FakeClock();
        clock.onSleep = (sleepCount, currentNow) -> {
            if (sleepCount == 2) {
                assertTrue(cookies.setLastModified(1_700_000_005_000L));
            }
        };

        assertTrue(PrivateBrowserCookieSettler.settle(profile, clock));
        // t=0: first stamp; t=100: stableSince=100; sleep #2 updates stamp;
        // t=200: stamp changed -> reset; t=300: stableSince=300; t=400: 100ms; t=500: 200ms -> settled.
        assertEquals(5, clock.sleeps);
        assertEquals(500L, clock.now);
    }

    @Test public void returnsFalseOnBoundedTimeoutWhenCookiesMissing() {
        File profile = tempDir.toFile();
        FakeClock clock = new FakeClock();

        assertFalse(PrivateBrowserCookieSettler.settle(profile, clock));
        assertEquals(30, clock.sleeps);
        assertEquals(PrivateBrowserCookieSettler.TIMEOUT_MS, clock.now);
    }

    @Test public void returnsFalseOnBoundedTimeoutWhenJournalPersists() throws IOException {
        File profile = tempDir.toFile();
        createFile(profile, "Default/Cookies", 1_700_000_000_000L);
        createFile(profile, "Default/Cookies-journal", 1_700_000_000_000L);
        FakeClock clock = new FakeClock();

        assertFalse(PrivateBrowserCookieSettler.settle(profile, clock));
        assertEquals(30, clock.sleeps);
        assertEquals(PrivateBrowserCookieSettler.TIMEOUT_MS, clock.now);
    }

    @Test public void returnsFalseAndRestoresInterruptFlagOnInterruption() throws IOException {
        File profile = tempDir.toFile();
        createFile(profile, "Default/Cookies", 1_700_000_000_000L);

        FakeClock clock = new FakeClock();
        clock.onSleep = (sleepCount, currentNow) -> {
            throw new InterruptedException("shutdownNow");
        };

        assertFalse(PrivateBrowserCookieSettler.settle(profile, clock));
        assertEquals(1, clock.sleeps);
        assertTrue("Expected interrupt flag to be restored", Thread.currentThread().isInterrupted());
        assertTrue(Thread.interrupted());
    }

    private static File createFile(File profile, String relativePath, long lastModified) throws IOException {
        File target = new File(profile, relativePath);
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            assertTrue(parent.mkdirs());
        }
        assertTrue(target.createNewFile());
        assertTrue(target.setLastModified(lastModified));
        return target;
    }
}
