package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Pure-Java 17 unit tests for {@link TrafficAlertMonitor} volatile settings cache
 * and monotonic elapsedRealtime cooldown behavior.
 */
public final class TrafficAlertMonitorTest {

    private static final long MB = 1024L * 1024L;
    private static final long COOLDOWN_MS = 15L * 60L * 1000L;

    @Before
    @After
    public void resetCache() {
        TrafficAlertMonitor.resetCacheForTest();
    }

    @Test
    public void cachedSettingsFieldIsVolatileAndServesWithoutContext() throws Exception {
        assertTrue("cachedSettings must be volatile for cross-thread visibility",
                Modifier.isVolatile(TrafficAlertMonitor.class.getDeclaredField("cachedSettings").getModifiers()));

        TrafficAlertMonitor.Settings seeded = new TrafficAlertMonitor.Settings(true, 3, 5, 200, 4);
        TrafficAlertMonitor.saveSettings(null, seeded);
        assertSame("loadSettings should return cached instance without SharedPreferences I/O",
                seeded, TrafficAlertMonitor.loadSettings(null));
        assertTrue("isEnabled should read from cached settings", TrafficAlertMonitor.isEnabled(null));

        TrafficAlertMonitor.setEnabled(null, false);
        assertFalse("setEnabled should update cached settings immediately", TrafficAlertMonitor.isEnabled(null));
        TrafficAlertMonitor.Settings updated = TrafficAlertMonitor.loadSettings(null);
        assertEquals(3, updated.upThresholdMbPerSec);
        assertEquals(5, updated.downThresholdMbPerSec);
        assertEquals(200, updated.sessionLimitMb);
        assertEquals(4, updated.sustainSeconds);
    }

    @Test
    public void firstAlertFiresShortlyAfterBootAndHonorsElapsedCooldown() {
        TrafficAlertMonitor monitor = new TrafficAlertMonitor();
        TrafficAlertMonitor.Settings settings = new TrafficAlertMonitor.Settings(true, 2, 0, 0, 3);
        List<Integer> emittedKinds = new ArrayList<>();
        TrafficAlertMonitor.AlertEmitter emitter = (kind, title, detail) -> emittedKinds.add(kind);

        // First alert fires even when monotonic uptime (10s) is well below the 15-minute cooldown.
        monitor.onSampleWithSettings(settings, 10_000L, 3 * MB, 0L, 0L, 0L, emitter);
        monitor.onSampleWithSettings(settings, 11_000L, 3 * MB, 0L, 0L, 0L, emitter);
        assertEquals(0, emittedKinds.size());
        monitor.onSampleWithSettings(settings, 12_000L, 3 * MB, 0L, 0L, 0L, emitter);
        assertEquals(1, emittedKinds.size());
        assertEquals(Integer.valueOf(1), emittedKinds.get(0));

        // Sustained traffic inside the 15-minute cooldown window must not re-fire.
        long insideCooldown = 12_000L + COOLDOWN_MS - 1_000L;
        monitor.onSampleWithSettings(settings, insideCooldown - 2_000L, 3 * MB, 0L, 0L, 0L, emitter);
        monitor.onSampleWithSettings(settings, insideCooldown - 1_000L, 3 * MB, 0L, 0L, 0L, emitter);
        monitor.onSampleWithSettings(settings, insideCooldown, 3 * MB, 0L, 0L, 0L, emitter);
        assertEquals(1, emittedKinds.size());

        // Once monotonic elapsed time reaches cooldown, alert fires again.
        long afterCooldown = 12_000L + COOLDOWN_MS;
        monitor.onSampleWithSettings(settings, afterCooldown, 3 * MB, 0L, 0L, 0L, emitter);
        assertEquals(2, emittedKinds.size());
    }

    @Test
    public void sessionLimitFiresOncePerSessionAndResetsOnResetSession() {
        TrafficAlertMonitor monitor = new TrafficAlertMonitor();
        TrafficAlertMonitor.Settings settings = new TrafficAlertMonitor.Settings(true, 0, 0, 10, 2);
        List<Integer> emittedKinds = new ArrayList<>();
        TrafficAlertMonitor.AlertEmitter emitter = (kind, title, detail) -> emittedKinds.add(kind);

        // Baseline at 100 MB; +5 MB does not trigger.
        monitor.onSampleWithSettings(settings, 1_000L, 0L, 0L, 100 * MB, 0L, emitter);
        monitor.onSampleWithSettings(settings, 2_000L, 0L, 0L, 105 * MB, 0L, emitter);
        assertEquals(0, emittedKinds.size());

        // +10 MB triggers once.
        monitor.onSampleWithSettings(settings, 3_000L, 0L, 0L, 110 * MB, 0L, emitter);
        monitor.onSampleWithSettings(settings, 4_000L, 0L, 0L, 120 * MB, 0L, emitter);
        assertEquals(1, emittedKinds.size());
        assertEquals(Integer.valueOf(3), emittedKinds.get(0));

        // After resetSession(), baseline re-anchors and can fire once in the new session.
        monitor.resetSession();
        monitor.onSampleWithSettings(settings, 5_000L, 0L, 0L, 120 * MB, 0L, emitter);
        monitor.onSampleWithSettings(settings, 6_000L, 0L, 0L, 130 * MB, 0L, emitter);
        assertEquals(2, emittedKinds.size());
    }

    @Test
    public void disabledSettingsSuppressAlertsAndResetStreaks() {
        TrafficAlertMonitor monitor = new TrafficAlertMonitor();
        TrafficAlertMonitor.Settings enabled = new TrafficAlertMonitor.Settings(true, 2, 0, 0, 3);
        TrafficAlertMonitor.Settings disabled = new TrafficAlertMonitor.Settings(false, 2, 0, 0, 3);
        List<Integer> emittedKinds = new ArrayList<>();
        TrafficAlertMonitor.AlertEmitter emitter = (kind, title, detail) -> emittedKinds.add(kind);

        monitor.onSampleWithSettings(enabled, 1_000L, 3 * MB, 0L, 0L, 0L, emitter);
        monitor.onSampleWithSettings(enabled, 2_000L, 3 * MB, 0L, 0L, 0L, emitter);
        monitor.onSampleWithSettings(disabled, 3_000L, 3 * MB, 0L, 0L, 0L, emitter);
        // Streak was cleared when disabled, so 2 more samples should not fire yet.
        monitor.onSampleWithSettings(enabled, 4_000L, 3 * MB, 0L, 0L, 0L, emitter);
        monitor.onSampleWithSettings(enabled, 5_000L, 3 * MB, 0L, 0L, 0L, emitter);
        assertEquals(0, emittedKinds.size());
    }
}
