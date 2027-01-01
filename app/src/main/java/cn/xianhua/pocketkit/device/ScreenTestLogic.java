package cn.xianhua.pocketkit.device;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure Java 17 state and logic for display diagnostics, multi-touch tracking,
 * touch-grid coverage, and physical/external input device testing.
 *
 * <p>Zero Android framework imports so all logic is deterministically testable
 * on the host JVM with JUnit 4.
 */
public final class ScreenTestLogic {

    private ScreenTestLogic() { }

    /* ---------------- Test Modes ---------------- */

    public enum TestMode {
        SOLID_COLOR("纯色"),
        GRAYSCALE("灰阶"),
        MULTI_TOUCH("多点"),
        TOUCH_GRID("网格"),
        INPUT_TEST("外设");

        public final String label;

        TestMode(String label) {
            this.label = label;
        }

        public static TestMode fromOrdinal(int ordinal) {
            TestMode[] all = values();
            if (ordinal < 0 || ordinal >= all.length) {
                return SOLID_COLOR;
            }
            return all[ordinal];
        }
    }

    /* ---------------- Solid Color Cycling ---------------- */

    public static final class ColorStep {
        public final String name;
        public final String hex;
        public final int argb;
        public final boolean lightSurface;

        public ColorStep(String name, String hex, int argb, boolean lightSurface) {
            this.name = name;
            this.hex = hex;
            this.argb = argb;
            this.lightSurface = lightSurface;
        }
    }

    public static final List<ColorStep> SOLID_COLORS = Collections.unmodifiableList(List.of(
            new ColorStep("纯红 Red", "#FF0000", 0xFFFF0000, false),
            new ColorStep("纯绿 Green", "#00FF00", 0xFF00FF00, true),
            new ColorStep("纯蓝 Blue", "#0000FF", 0xFF0000FF, false),
            new ColorStep("纯白 White", "#FFFFFF", 0xFFFFFFFF, true),
            new ColorStep("纯黑 Black", "#000000", 0xFF000000, false),
            new ColorStep("50% 灰 Gray", "#808080", 0xFF808080, false)
    ));

    public static int colorCount() {
        return SOLID_COLORS.size();
    }

    public static ColorStep colorAt(int index) {
        int n = SOLID_COLORS.size();
        int safe = ((index % n) + n) % n;
        return SOLID_COLORS.get(safe);
    }

    public static int nextColorIndex(int currentIndex) {
        int n = SOLID_COLORS.size();
        return (((currentIndex % n) + n) % n + 1) % n;
    }

    public static int prevColorIndex(int currentIndex) {
        int n = SOLID_COLORS.size();
        return (((currentIndex % n) + n) % n + n - 1) % n;
    }

    /* ---------------- Grayscale Ramp ---------------- */

    /**
     * Computes an opaque ARGB grayscale color for step {@code step} in {@code [0, totalSteps - 1]}.
     */
    public static int grayscaleColor(int step, int totalSteps) {
        if (totalSteps <= 1) {
            return 0xFF000000;
        }
        int clamped = Math.max(0, Math.min(totalSteps - 1, step));
        int v = Math.round((clamped * 255.0f) / (totalSteps - 1));
        return 0xFF000000 | (v << 16) | (v << 8) | v;
    }

    /* ---------------- Touch-Grid Coverage ---------------- */

    public static final class TouchGrid {
        public static final int DEFAULT_COLS = 10;
        public static final int DEFAULT_ROWS = 16;

        private final int cols;
        private final int rows;
        private final boolean[] cells;
        private int touchedCount;

        public TouchGrid() {
            this(DEFAULT_COLS, DEFAULT_ROWS);
        }

        public TouchGrid(int cols, int rows) {
            if (cols <= 0 || rows <= 0) {
                throw new IllegalArgumentException("Grid dimensions must be positive");
            }
            this.cols = cols;
            this.rows = rows;
            this.cells = new boolean[cols * rows];
            this.touchedCount = 0;
        }

        public int cols() {
            return cols;
        }

        public int rows() {
            return rows;
        }

        public int totalCells() {
            return cells.length;
        }

        public int touchedCount() {
            return touchedCount;
        }

        public boolean isTouched(int row, int col) {
            if (row < 0 || row >= rows || col < 0 || col >= cols) {
                return false;
            }
            return cells[row * cols + col];
        }

        public double coveragePercent() {
            if (cells.length == 0) {
                return 0.0;
            }
            return (touchedCount * 100.0) / cells.length;
        }

        public boolean isComplete() {
            return touchedCount >= cells.length;
        }

        public boolean markCell(int row, int col) {
            if (row < 0 || row >= rows || col < 0 || col >= cols) {
                return false;
            }
            int idx = row * cols + col;
            if (!cells[idx]) {
                cells[idx] = true;
                touchedCount++;
                return true;
            }
            return false;
        }

        public int colForX(float x, float width) {
            if (width <= 0f) {
                return -1;
            }
            float clamped = Math.max(0f, Math.min(width - 0.001f, x));
            int col = (int) ((clamped / width) * cols);
            return Math.max(0, Math.min(cols - 1, col));
        }

        public int rowForY(float y, float height) {
            if (height <= 0f) {
                return -1;
            }
            float clamped = Math.max(0f, Math.min(height - 0.001f, y));
            int row = (int) ((clamped / height) * rows);
            return Math.max(0, Math.min(rows - 1, row));
        }

        public boolean markPoint(float x, float y, float width, float height) {
            int col = colForX(x, width);
            int row = rowForY(y, height);
            if (col < 0 || row < 0) {
                return false;
            }
            return markCell(row, col);
        }

        /**
         * Marks all grid cells intersected by the segment from (x0, y0) to (x1, y1)
         * so fast swipes do not skip intermediate cells.
         */
        public int markSegment(float x0, float y0, float x1, float y1, float width, float height) {
            if (width <= 0f || height <= 0f) {
                return 0;
            }
            float dx = x1 - x0;
            float dy = y1 - y0;
            float dist = (float) Math.hypot(dx, dy);
            float cellSize = Math.min(width / cols, height / rows);
            int steps = Math.max(1, (int) Math.ceil(dist / Math.max(1f, cellSize * 0.35f)));
            int newlyMarked = 0;
            for (int i = 0; i <= steps; i++) {
                float t = i / (float) steps;
                if (markPoint(x0 + dx * t, y0 + dy * t, width, height)) {
                    newlyMarked++;
                }
            }
            return newlyMarked;
        }

        public void reset() {
            for (int i = 0; i < cells.length; i++) {
                cells[i] = false;
            }
            touchedCount = 0;
        }

        public byte[] toByteArray() {
            byte[] out = new byte[cells.length];
            for (int i = 0; i < cells.length; i++) {
                out[i] = (byte) (cells[i] ? 1 : 0);
            }
            return out;
        }

        public void restoreFromByteArray(byte[] data) {
            reset();
            if (data == null) {
                return;
            }
            int limit = Math.min(cells.length, data.length);
            for (int i = 0; i < limit; i++) {
                if (data[i] != 0) {
                    cells[i] = true;
                    touchedCount++;
                }
            }
        }
    }

    /* ---------------- Multi-Touch Tracking & Trails ---------------- */

    public static final int[] POINTER_PALETTE = {
            0xFFFF5252, // Coral Red
            0xFF40C4FF, // Sky Blue
            0xFF69F0AE, // Mint Green
            0xFFFFD740, // Amber
            0xFFE040FB, // Purple
            0xFFFF6E40, // Deep Orange
            0xFF18FFFF, // Cyan
            0xFFEEFF41, // Lime
            0xFFFF4081, // Pink
            0xFF7C4DFF  // Indigo
    };

    public static int pointerColor(int pointerId) {
        int idx = Math.abs(pointerId) % POINTER_PALETTE.length;
        return POINTER_PALETTE[idx];
    }

    public static final class TrailPoint {
        public final float x;
        public final float y;
        public final float pressure;
        public final float size;

        public TrailPoint(float x, float y, float pressure, float size) {
            this.x = x;
            this.y = y;
            this.pressure = pressure;
            this.size = size;
        }
    }

    public static final class PointerState {
        public final int pointerId;
        public final int color;
        public float x;
        public float y;
        public float pressure;
        public float size;
        public float touchMajor;
        public boolean active;
        public final Deque<TrailPoint> trail = new ArrayDeque<>();

        public PointerState(int pointerId) {
            this.pointerId = pointerId;
            this.color = pointerColor(pointerId);
        }
    }

    public static final class MultiTouchTracker {
        public static final int MAX_TRAIL_POINTS = 160;
        public static final int MAX_RETAINED_TRAILS = 16;

        private final Map<Integer, PointerState> pointers = new LinkedHashMap<>();
        private int activeCount;
        private int peakCount;

        public void beginFrame() {
            for (PointerState state : pointers.values()) {
                state.active = false;
            }
            activeCount = 0;
        }

        public void updatePointer(int pointerId, float x, float y, float pressure, float size, float touchMajor) {
            PointerState state = pointers.get(pointerId);
            if (state == null) {
                state = new PointerState(pointerId);
                pointers.put(pointerId, state);
                trimRetainedTrails();
            }
            state.x = x;
            state.y = y;
            state.pressure = pressure;
            state.size = size;
            state.touchMajor = touchMajor;
            state.active = true;
            TrailPoint last = state.trail.peekLast();
            if (last == null || Math.hypot(x - last.x, y - last.y) >= 2.0) {
                if (state.trail.size() >= MAX_TRAIL_POINTS) {
                    state.trail.removeFirst();
                }
                state.trail.addLast(new TrailPoint(x, y, pressure, size));
            }
            activeCount++;
            if (activeCount > peakCount) {
                peakCount = activeCount;
            }
        }

        public void markPointerUp(int pointerId) {
            PointerState state = pointers.get(pointerId);
            if (state != null && state.active) {
                state.active = false;
                activeCount = Math.max(0, activeCount - 1);
            }
        }

        public void clearActive() {
            for (PointerState state : pointers.values()) {
                state.active = false;
            }
            activeCount = 0;
        }

        public void clearAll() {
            pointers.clear();
            activeCount = 0;
            peakCount = 0;
        }

        public void clearTrailsOnly() {
            pointers.values().removeIf(p -> !p.active);
            for (PointerState state : pointers.values()) {
                state.trail.clear();
            }
        }

        public int activeCount() {
            return activeCount;
        }

        public int peakCount() {
            return peakCount;
        }

        public void setPeakCount(int peak) {
            this.peakCount = Math.max(0, peak);
        }

        public List<PointerState> pointersSnapshot() {
            return new ArrayList<>(pointers.values());
        }

        private void trimRetainedTrails() {
            if (pointers.size() <= MAX_RETAINED_TRAILS) {
                return;
            }
            List<Integer> toRemove = new ArrayList<>();
            for (PointerState p : pointers.values()) {
                if (!p.active && pointers.size() - toRemove.size() > MAX_RETAINED_TRAILS) {
                    toRemove.add(p.pointerId);
                }
            }
            for (Integer id : toRemove) {
                pointers.remove(id);
            }
        }

        public static String formatPointerMetrics(PointerState p) {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.US, "ID:%d (%.0f, %.0f)", p.pointerId, p.x, p.y));
            if (p.pressure > 0f) {
                sb.append(String.format(Locale.US, " P:%.2f", p.pressure));
            }
            if (p.size > 0f) {
                sb.append(String.format(Locale.US, " S:%.2f", p.size));
            } else if (p.touchMajor > 0f) {
                sb.append(String.format(Locale.US, " R:%.0fpx", p.touchMajor));
            }
            return sb.toString();
        }
    }

    /* ---------------- Input & Peripheral Diagnostics ---------------- */

    // Mirror of Android InputDevice.SOURCE_* constants for pure-JVM testability.
    public static final int SOURCE_KEYBOARD = 0x00000101;
    public static final int SOURCE_DPAD = 0x00000201;
    public static final int SOURCE_GAMEPAD = 0x00000401;
    public static final int SOURCE_TOUCHSCREEN = 0x00001002;
    public static final int SOURCE_MOUSE = 0x00002002;
    public static final int SOURCE_STYLUS = 0x00004002;
    public static final int SOURCE_BLUETOOTH_STYLUS = 0x0000c002;
    public static final int SOURCE_TRACKBALL = 0x00010004;
    public static final int SOURCE_MOUSE_RELATIVE = 0x00020004;
    public static final int SOURCE_TOUCHPAD = 0x00100008;
    public static final int SOURCE_JOYSTICK = 0x01000010;

    // Mirror of Android MotionEvent.BUTTON_* constants.
    public static final int BUTTON_PRIMARY = 1;
    public static final int BUTTON_SECONDARY = 1 << 1;
    public static final int BUTTON_TERTIARY = 1 << 2;
    public static final int BUTTON_BACK = 1 << 3;
    public static final int BUTTON_FORWARD = 1 << 4;

    public enum InputSourceKind {
        TOUCH("触屏"),
        STYLUS("手写笔"),
        MOUSE("鼠标"),
        GAMEPAD("手柄"),
        EXT_KEYBOARD("外接键盘"),
        PHYSICAL_KEY("实体按键"),
        OTHER("其他外设");

        public final String label;

        InputSourceKind(String label) {
            this.label = label;
        }
    }

    /**
     * Classifies an Android {@code InputDevice} source bitmask into a human-friendly source category.
     */
    public static InputSourceKind classifySource(int sourceMask, boolean isExternalKeyboard, boolean isKeyEvent) {
        if ((sourceMask & SOURCE_GAMEPAD) == SOURCE_GAMEPAD
                || (sourceMask & SOURCE_JOYSTICK) == SOURCE_JOYSTICK) {
            return InputSourceKind.GAMEPAD;
        }
        if ((sourceMask & SOURCE_MOUSE) == SOURCE_MOUSE
                || (sourceMask & SOURCE_MOUSE_RELATIVE) == SOURCE_MOUSE_RELATIVE
                || (sourceMask & SOURCE_TRACKBALL) == SOURCE_TRACKBALL) {
            return InputSourceKind.MOUSE;
        }
        if ((sourceMask & SOURCE_STYLUS) == SOURCE_STYLUS
                || (sourceMask & SOURCE_BLUETOOTH_STYLUS) == SOURCE_BLUETOOTH_STYLUS) {
            return InputSourceKind.STYLUS;
        }
        if ((sourceMask & SOURCE_TOUCHSCREEN) == SOURCE_TOUCHSCREEN
                || (sourceMask & SOURCE_TOUCHPAD) == SOURCE_TOUCHPAD) {
            return InputSourceKind.TOUCH;
        }
        if (isKeyEvent) {
            if ((sourceMask & SOURCE_DPAD) == SOURCE_DPAD && !isExternalKeyboard) {
                return InputSourceKind.GAMEPAD;
            }
            if (isExternalKeyboard) {
                return InputSourceKind.EXT_KEYBOARD;
            }
            return InputSourceKind.PHYSICAL_KEY;
        }
        if ((sourceMask & SOURCE_KEYBOARD) == SOURCE_KEYBOARD) {
            return isExternalKeyboard ? InputSourceKind.EXT_KEYBOARD : InputSourceKind.PHYSICAL_KEY;
        }
        return InputSourceKind.OTHER;
    }

    public static final class MouseState {
        public float x;
        public float y;
        public float dx;
        public float dy;
        public boolean hasPosition;
        public int buttonMask;
        public float lastVScroll;
        public float lastHScroll;
        public float totalVScroll;
        public float totalHScroll;

        public void onMove(float newX, float newY, int buttons) {
            if (hasPosition) {
                this.dx = newX - this.x;
                this.dy = newY - this.y;
            } else {
                this.dx = 0f;
                this.dy = 0f;
            }
            this.x = newX;
            this.y = newY;
            this.hasPosition = true;
            this.buttonMask = buttons;
        }

        public void onScroll(float vScroll, float hScroll) {
            this.lastVScroll = vScroll;
            this.lastHScroll = hScroll;
            this.totalVScroll += vScroll;
            this.totalHScroll += hScroll;
        }

        public String buttonsSummary() {
            if (buttonMask == 0) {
                return "无";
            }
            List<String> names = new ArrayList<>();
            if ((buttonMask & BUTTON_PRIMARY) != 0) names.add("左键");
            if ((buttonMask & BUTTON_SECONDARY) != 0) names.add("右键");
            if ((buttonMask & BUTTON_TERTIARY) != 0) names.add("中键");
            if ((buttonMask & BUTTON_BACK) != 0) names.add("侧键后退");
            if ((buttonMask & BUTTON_FORWARD) != 0) names.add("侧键前进");
            return names.isEmpty() ? ("0x" + Integer.toHexString(buttonMask)) : String.join("+", names);
        }

        public void reset() {
            x = y = dx = dy = 0f;
            hasPosition = false;
            buttonMask = 0;
            lastVScroll = lastHScroll = totalVScroll = totalHScroll = 0f;
        }
    }

    public static final class GamepadState {
        public static final float DEFAULT_DEADZONE = 0.08f;

        public float leftX;
        public float leftY;
        public float rightX;
        public float rightY;
        public float hatX;
        public float hatY;
        public float leftTrigger;
        public float rightTrigger;
        public final Set<String> pressedButtons = new LinkedHashSet<>();

        public static float applyDeadzone(float value, float deadzone) {
            if (Math.abs(value) < deadzone) {
                return 0f;
            }
            return Math.max(-1f, Math.min(1f, value));
        }

        public void updateAxes(float lx, float ly, float rx, float ry,
                               float hx, float hy, float lt, float rt) {
            this.leftX = applyDeadzone(lx, DEFAULT_DEADZONE);
            this.leftY = applyDeadzone(ly, DEFAULT_DEADZONE);
            this.rightX = applyDeadzone(rx, DEFAULT_DEADZONE);
            this.rightY = applyDeadzone(ry, DEFAULT_DEADZONE);
            this.hatX = applyDeadzone(hx, DEFAULT_DEADZONE);
            this.hatY = applyDeadzone(hy, DEFAULT_DEADZONE);
            this.leftTrigger = Math.max(0f, Math.min(1f, lt));
            this.rightTrigger = Math.max(0f, Math.min(1f, rt));
        }

        public void onButtonDown(String label) {
            if (label != null && !label.isEmpty()) {
                pressedButtons.add(label);
            }
        }

        public void onButtonUp(String label) {
            if (label != null) {
                pressedButtons.remove(label);
            }
        }

        public void reset() {
            leftX = leftY = rightX = rightY = hatX = hatY = leftTrigger = rightTrigger = 0f;
            pressedButtons.clear();
        }
    }

    public static final class KeyboardState {
        public final Set<String> activeKeys = new LinkedHashSet<>();
        public String lastKeyLabel = "—";
        public int lastKeyCode;
        public int lastScanCode;
        public String lastModifiers = "";
        public int totalKeyEvents;

        public void onKeyDown(String label, int keyCode, int scanCode, String modifiers) {
            if (label != null && !label.isEmpty()) {
                activeKeys.add(label);
                lastKeyLabel = label;
            }
            lastKeyCode = keyCode;
            lastScanCode = scanCode;
            lastModifiers = modifiers == null ? "" : modifiers;
            totalKeyEvents++;
        }

        public void onKeyUp(String label) {
            if (label != null) {
                activeKeys.remove(label);
            }
            totalKeyEvents++;
        }

        public void reset() {
            activeKeys.clear();
            lastKeyLabel = "—";
            lastKeyCode = 0;
            lastScanCode = 0;
            lastModifiers = "";
            totalKeyEvents = 0;
        }
    }

    public static final class InputEventEntry {
        public final long seq;
        public final String timeLabel;
        public final InputSourceKind source;
        public final String deviceName;
        public final String detail;

        public InputEventEntry(long seq, String timeLabel, InputSourceKind source, String deviceName, String detail) {
            this.seq = seq;
            this.timeLabel = timeLabel;
            this.source = source;
            this.deviceName = deviceName == null || deviceName.isEmpty() ? "Unknown" : deviceName;
            this.detail = detail == null ? "" : detail;
        }

        public String formatLine() {
            return String.format(Locale.US, "[%s] [%s · %s] %s",
                    timeLabel, source.label, deviceName, detail);
        }
    }

    public static final class InputEventLog {
        public static final int DEFAULT_CAPACITY = 80;

        private final int capacity;
        private final Deque<InputEventEntry> entries = new ArrayDeque<>();
        private long nextSeq = 1L;

        public InputEventLog() {
            this(DEFAULT_CAPACITY);
        }

        public InputEventLog(int capacity) {
            if (capacity <= 0) {
                throw new IllegalArgumentException("Log capacity must be positive");
            }
            this.capacity = capacity;
        }

        public InputEventEntry append(String timeLabel, InputSourceKind source, String deviceName, String detail) {
            InputEventEntry entry = new InputEventEntry(nextSeq++, timeLabel, source, deviceName, detail);
            if (entries.size() >= capacity) {
                entries.removeLast();
            }
            entries.addFirst(entry);
            return entry;
        }

        public List<InputEventEntry> snapshot() {
            return new ArrayList<>(entries);
        }

        public int size() {
            return entries.size();
        }

        public void clear() {
            entries.clear();
        }
    }
}
