package cn.xianhua.pocketkit.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

import cn.xianhua.pocketkit.device.ScreenTestLogic.ColorStep;
import cn.xianhua.pocketkit.device.ScreenTestLogic.GamepadState;
import cn.xianhua.pocketkit.device.ScreenTestLogic.InputEventEntry;
import cn.xianhua.pocketkit.device.ScreenTestLogic.InputEventLog;
import cn.xianhua.pocketkit.device.ScreenTestLogic.InputSourceKind;
import cn.xianhua.pocketkit.device.ScreenTestLogic.KeyboardState;
import cn.xianhua.pocketkit.device.ScreenTestLogic.MouseState;
import cn.xianhua.pocketkit.device.ScreenTestLogic.MultiTouchTracker;
import cn.xianhua.pocketkit.device.ScreenTestLogic.PointerState;
import cn.xianhua.pocketkit.device.ScreenTestLogic.TestMode;
import cn.xianhua.pocketkit.device.ScreenTestLogic.TouchGrid;

/**
 * Pure JVM JUnit 4 tests for ScreenTestLogic (display colors, grayscale ramps,
 * touch-grid coverage, multi-touch trails, and physical/external input state).
 */
public final class ScreenTestLogicTest {

    @Test
    public void solidColorCycleCoversAllSixColorsAndWraps() {
        assertEquals(6, ScreenTestLogic.colorCount());
        int[] expectedArgb = {
                0xFFFF0000, // Pure Red
                0xFF00FF00, // Pure Green
                0xFF0000FF, // Pure Blue
                0xFFFFFFFF, // White
                0xFF000000, // Black
                0xFF808080  // 50% Gray
        };
        int idx = 0;
        for (int i = 0; i < expectedArgb.length; i++) {
            ColorStep step = ScreenTestLogic.colorAt(idx);
            assertEquals("Color step " + i, expectedArgb[i], step.argb);
            idx = ScreenTestLogic.nextColorIndex(idx);
        }
        assertEquals("Should wrap back to 0", 0, idx);
        assertEquals("Previous from 0 wraps to last", 5, ScreenTestLogic.prevColorIndex(0));
        assertEquals("Negative index normalizes cleanly", 0xFF808080, ScreenTestLogic.colorAt(-1).argb);
    }

    @Test
    public void grayscaleRampBoundsAndMonotonicity() {
        assertEquals(0xFF000000, ScreenTestLogic.grayscaleColor(0, 16));
        assertEquals(0xFFFFFFFF, ScreenTestLogic.grayscaleColor(15, 16));
        int prevLuma = -1;
        for (int i = 0; i < 32; i++) {
            int argb = ScreenTestLogic.grayscaleColor(i, 32);
            int r = (argb >> 16) & 0xFF;
            int g = (argb >> 8) & 0xFF;
            int b = argb & 0xFF;
            assertEquals(r, g);
            assertEquals(g, b);
            assertTrue("Luminance must be non-decreasing", r >= prevLuma);
            prevLuma = r;
        }
    }

    @Test
    public void touchGridMappingCoverageResetAndSerialization() {
        TouchGrid grid = new TouchGrid(4, 5);
        assertEquals(20, grid.totalCells());
        assertEquals(0, grid.touchedCount());
        assertEquals(0.0, grid.coveragePercent(), 0.001);
        assertFalse(grid.isComplete());

        // Mark top-left corner and verify idempotency.
        assertTrue(grid.markPoint(0f, 0f, 400f, 500f));
        assertFalse(grid.markPoint(10f, 10f, 400f, 500f));
        assertTrue(grid.isTouched(0, 0));
        assertEquals(1, grid.touchedCount());
        assertEquals(5.0, grid.coveragePercent(), 0.001);

        // Out-of-bounds coordinates clamp to valid edge cells.
        assertTrue(grid.markPoint(9999f, 9999f, 400f, 500f));
        assertTrue(grid.isTouched(4, 3));
        assertEquals(2, grid.touchedCount());

        // Zero-size view is safely ignored.
        assertFalse(grid.markPoint(10f, 10f, 0f, 500f));

        // Segment sweep marks intermediate cells across the entire first row.
        int newly = grid.markSegment(10f, 50f, 390f, 50f, 400f, 500f);
        assertEquals(3, newly); // (0,0) was already marked; (0,1),(0,2),(0,3) newly marked.
        for (int c = 0; c < 4; c++) {
            assertTrue(grid.isTouched(0, c));
        }

        // Serialization round-trip preserves exact state across rotation.
        byte[] saved = grid.toByteArray();
        TouchGrid restored = new TouchGrid(4, 5);
        restored.restoreFromByteArray(saved);
        assertEquals(grid.touchedCount(), restored.touchedCount());
        assertEquals(grid.coveragePercent(), restored.coveragePercent(), 0.001);
        for (int r = 0; r < 5; r++) {
            for (int c = 0; c < 4; c++) {
                assertEquals(grid.isTouched(r, c), restored.isTouched(r, c));
            }
        }

        // Fill all cells -> 100% coverage.
        for (int r = 0; r < 5; r++) {
            for (int c = 0; c < 4; c++) {
                grid.markCell(r, c);
            }
        }
        assertTrue(grid.isComplete());
        assertEquals(100.0, grid.coveragePercent(), 0.001);

        // Reset clears back to 0%.
        grid.reset();
        assertEquals(0, grid.touchedCount());
        assertEquals(0.0, grid.coveragePercent(), 0.001);
        assertFalse(grid.isComplete());
    }

    @Test
    public void multiTouchTrackerTracksTrailsPressureSizeAndPeak() {
        MultiTouchTracker tracker = new MultiTouchTracker();
        tracker.beginFrame();
        tracker.updatePointer(0, 100f, 200f, 0.75f, 0.15f, 42f);
        tracker.updatePointer(1, 300f, 400f, 0.50f, 0.10f, 30f);
        assertEquals(2, tracker.activeCount());
        assertEquals(2, tracker.peakCount());

        // Move pointer 0 far enough to append a trail point.
        tracker.beginFrame();
        tracker.updatePointer(0, 120f, 220f, 0.80f, 0.16f, 44f);
        assertEquals(1, tracker.activeCount());
        assertEquals(2, tracker.peakCount());

        List<PointerState> snap = tracker.pointersSnapshot();
        assertEquals(2, snap.size());
        assertEquals(2, snap.get(0).trail.size());
        String metrics = MultiTouchTracker.formatPointerMetrics(snap.get(0));
        assertTrue(metrics.contains("ID:0"));
        assertTrue(metrics.contains("P:0.80"));
        assertTrue(metrics.contains("S:0.16"));

        tracker.clearAll();
        assertEquals(0, tracker.activeCount());
        assertEquals(0, tracker.peakCount());
        assertTrue(tracker.pointersSnapshot().isEmpty());
    }

    @Test
    public void inputSourceClassificationCoversAllDeviceTypes() {
        assertEquals(InputSourceKind.TOUCH,
                ScreenTestLogic.classifySource(ScreenTestLogic.SOURCE_TOUCHSCREEN, false, false));
        assertEquals(InputSourceKind.STYLUS,
                ScreenTestLogic.classifySource(ScreenTestLogic.SOURCE_STYLUS, false, false));
        assertEquals(InputSourceKind.MOUSE,
                ScreenTestLogic.classifySource(ScreenTestLogic.SOURCE_MOUSE, false, false));
        assertEquals(InputSourceKind.GAMEPAD,
                ScreenTestLogic.classifySource(ScreenTestLogic.SOURCE_GAMEPAD, false, true));
        assertEquals(InputSourceKind.GAMEPAD,
                ScreenTestLogic.classifySource(ScreenTestLogic.SOURCE_JOYSTICK, false, false));
        assertEquals(InputSourceKind.EXT_KEYBOARD,
                ScreenTestLogic.classifySource(ScreenTestLogic.SOURCE_KEYBOARD, true, true));
        assertEquals(InputSourceKind.PHYSICAL_KEY,
                ScreenTestLogic.classifySource(ScreenTestLogic.SOURCE_KEYBOARD, false, true));
    }

    @Test
    public void mouseGamepadKeyboardAndEventLogStates() {
        MouseState mouse = new MouseState();
        mouse.onMove(100f, 200f, ScreenTestLogic.BUTTON_PRIMARY | ScreenTestLogic.BUTTON_SECONDARY);
        mouse.onMove(115f, 190f, ScreenTestLogic.BUTTON_PRIMARY);
        assertEquals(15f, mouse.dx, 0.001f);
        assertEquals(-10f, mouse.dy, 0.001f);
        assertEquals("左键", mouse.buttonsSummary());
        mouse.onScroll(1.0f, -0.5f);
        mouse.onScroll(2.0f, 0.5f);
        assertEquals(3.0f, mouse.totalVScroll, 0.001f);
        assertEquals(0.0f, mouse.totalHScroll, 0.001f);

        GamepadState pad = new GamepadState();
        pad.updateAxes(0.03f, -0.85f, 0.5f, 0.01f, -1f, 0f, 0.6f, 1.5f);
        assertEquals(0f, pad.leftX, 0.001f); // within deadzone
        assertEquals(-0.85f, pad.leftY, 0.001f);
        assertEquals(0.6f, pad.leftTrigger, 0.001f);
        assertEquals(1.0f, pad.rightTrigger, 0.001f); // clamped
        pad.onButtonDown("BUTTON_A");
        assertTrue(pad.pressedButtons.contains("BUTTON_A"));
        pad.onButtonUp("BUTTON_A");
        assertFalse(pad.pressedButtons.contains("BUTTON_A"));

        KeyboardState kb = new KeyboardState();
        kb.onKeyDown("A", 29, 30, "Shift");
        assertTrue(kb.activeKeys.contains("A"));
        assertEquals(29, kb.lastKeyCode);
        kb.onKeyUp("A");
        assertFalse(kb.activeKeys.contains("A"));
        assertEquals(2, kb.totalKeyEvents);

        InputEventLog log = new InputEventLog(3);
        log.append("10:00:00.001", InputSourceKind.PHYSICAL_KEY, "gpio-keys", "VOLUME_UP");
        log.append("10:00:00.002", InputSourceKind.MOUSE, "Logitech", "Scroll +1");
        log.append("10:00:00.003", InputSourceKind.GAMEPAD, "Xbox", "BUTTON_A");
        log.append("10:00:00.004", InputSourceKind.EXT_KEYBOARD, "HID KB", "KEYCODE_ENTER");
        assertEquals(3, log.size());
        List<InputEventEntry> items = log.snapshot();
        // Newest entry first, oldest evicted.
        assertEquals(InputSourceKind.EXT_KEYBOARD, items.get(0).source);
        assertEquals(InputSourceKind.MOUSE, items.get(2).source);
        assertTrue(items.get(0).formatLine().contains("外接键盘"));
        assertTrue(items.get(0).formatLine().contains("HID KB"));

        assertEquals(TestMode.SOLID_COLOR, TestMode.fromOrdinal(-1));
        assertEquals(TestMode.INPUT_TEST, TestMode.fromOrdinal(4));
    }
}
