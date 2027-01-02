package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import cn.xianhua.pocketkit.device.ScreenTestLogic;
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
import cn.xianhua.pocketkit.device.ScreenTestLogic.TrailPoint;

/**
 * Dedicated full-screen display, multi-touch, touch-grid, and full-function input
 * (physical keys, mouse, gamepad/controller, external keyboard) diagnostic Activity.
 *
 * <p>Pure Java 17 Android Views with zero additional permissions and no static
 * Android/native initializers (safe for host-JVM reflection coverage checks).
 */
public final class ScreenTestActivity extends Activity {

    public static boolean supports(String id) {
        return "D04".equals(id);
    }

    public static String limitation(String id) {
        return "D04".equals(id)
                ? "完全离线运行；部分设备不上报压感或接触面积，手柄与键鼠需连接蓝牙或 USB OTG 外设。"
                : "";
    }

    private static final String STATE_MODE = "mode";
    private static final String STATE_COLOR_INDEX = "color_index";
    private static final String STATE_GRID = "grid_cells";
    private static final String STATE_PEAK_TOUCH = "peak_touch";
    private static final String STATE_HUD_VISIBLE = "hud_visible";

    private TestMode currentMode = TestMode.SOLID_COLOR;
    private int colorIndex = 0;
    private final TouchGrid touchGrid = new TouchGrid();
    private final MultiTouchTracker multiTouchTracker = new MultiTouchTracker();
    private final MouseState mouseState = new MouseState();
    private final GamepadState gamepadState = new GamepadState();
    private final KeyboardState keyboardState = new KeyboardState();
    private final InputEventLog eventLog = new InputEventLog();
    private final SparseArray<float[]> lastGridPoints = new SparseArray<>();
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private boolean hudVisible = true;
    private boolean captureBackKey = false;
    private long lastAxisLogTimeMs = 0L;
    private long lastMouseMoveLogTimeMs = 0L;
    private int safeTopInset = 0;
    private int safeBottomInset = 0;
    private int safeLeftInset = 0;
    private int safeRightInset = 0;

    private FrameLayout root;
    private ScreenCanvasView canvasView;
    private LinearLayout topBar;
    private LinearLayout inputLogContainer;
    private TextView eventLogText;
    private TextView inputSummaryText;
    private Button restoreHudPill;
    private Button actionBtn;
    private Button backCaptureBtn;
    private Button hideHudBtn;
    private final List<Button> modeButtons = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams attrs = getWindow().getAttributes();
            attrs.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(attrs);
        }

        if (savedInstanceState != null) {
            currentMode = TestMode.fromOrdinal(savedInstanceState.getInt(STATE_MODE, 0));
            colorIndex = savedInstanceState.getInt(STATE_COLOR_INDEX, 0);
            touchGrid.restoreFromByteArray(savedInstanceState.getByteArray(STATE_GRID));
            multiTouchTracker.setPeakCount(savedInstanceState.getInt(STATE_PEAK_TOUCH, 0));
            hudVisible = savedInstanceState.getBoolean(STATE_HUD_VISIBLE, true);
        }

        buildUi();
        setContentView(root);
        applyImmersiveMode();
        root.requestApplyInsets();

        updateModeUi();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_MODE, currentMode.ordinal());
        outState.putInt(STATE_COLOR_INDEX, colorIndex);
        outState.putByteArray(STATE_GRID, touchGrid.toByteArray());
        outState.putInt(STATE_PEAK_TOUCH, multiTouchTracker.peakCount());
        outState.putBoolean(STATE_HUD_VISIBLE, hudVisible);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveMode();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveMode();
        if (canvasView != null) {
            canvasView.invalidate();
        }
    }

    /* ---------------- UI Construction ---------------- */

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        canvasView = new ScreenCanvasView(this);
        canvasView.setFocusable(true);
        canvasView.setFocusableInTouchMode(true);
        root.addView(canvasView, new FrameLayout.LayoutParams(-1, -1));

        // Bottom live event log panel (visible in INPUT_TEST mode).
        inputLogContainer = new LinearLayout(this);
        inputLogContainer.setOrientation(LinearLayout.VERTICAL);
        inputLogContainer.setBackground(ToolUi.fill(
                Color.parseColor("#E60D131F"), dp(14), Color.parseColor("#38FFFFFF"), dp(1)));
        inputLogContainer.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);

        TextView logTitle = new TextView(this);
        ToolUi.text(logTitle, Color.parseColor("#93C5FD"), 13f);
        logTitle.setTypeface(Typeface.DEFAULT_BOLD);
        logTitle.setText("实时输入事件日志（含设备来源）");
        logHeader.addView(logTitle, new LinearLayout.LayoutParams(0, -2, 1f));

        inputSummaryText = new TextView(this);
        ToolUi.text(inputSummaryText, Color.parseColor("#94A3B8"), 11.5f);
        inputSummaryText.setText("等待输入事件…");
        logHeader.addView(inputSummaryText, new LinearLayout.LayoutParams(-2, -2));

        inputLogContainer.addView(logHeader, new LinearLayout.LayoutParams(-1, -2));

        ScrollView logScroll = new ScrollView(this);
        logScroll.setFillViewport(true);
        eventLogText = new TextView(this);
        eventLogText.setTypeface(Typeface.MONOSPACE);
        ToolUi.text(eventLogText, Color.parseColor("#E2E8F0"), 11.5f);
        eventLogText.setLineSpacing(dp(2), 1f);
        eventLogText.setPadding(0, dp(6), 0, dp(4));
        eventLogText.setText("按实体键（音量/媒体等）、移动或点击鼠标、拨动手柄摇杆/扳机，或连接外接键盘按键即可在此查看实时日志。");
        logScroll.addView(eventLogText, new ScrollView.LayoutParams(-1, -2));

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, dp(165));
        inputLogContainer.addView(logScroll, scrollLp);

        FrameLayout.LayoutParams logLp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        logLp.setMargins(dp(10), 0, dp(10), dp(10));
        root.addView(inputLogContainer, logLp);

        // Top HUD bar with mode switcher, context action, hide HUD, and Exit.
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#B80B101B"));
        topBar.setPadding(dp(10), dp(8), dp(10), dp(8));

        HorizontalScrollView barScroll = new HorizontalScrollView(this);
        barScroll.setHorizontalScrollBarEnabled(false);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        Button exitBtn = hudButton("退出", Color.parseColor("#66EF4444"), Color.parseColor("#99FCA5A5"));
        exitBtn.setContentDescription("退出屏幕与输入测试");
        exitBtn.setOnClickListener(v -> finish());
        row.addView(exitBtn, chipParams());

        modeButtons.clear();
        for (TestMode mode : TestMode.values()) {
            Button b = hudButton(mode.label, Color.parseColor("#2AFFFFFF"), Color.parseColor("#44FFFFFF"));
            b.setTag(mode);
            b.setOnClickListener(v -> switchMode(mode));
            modeButtons.add(b);
            row.addView(b, chipParams());
        }

        actionBtn = hudButton("重置", Color.parseColor("#332563EB"), Color.parseColor("#6693C5FD"));
        actionBtn.setOnClickListener(v -> handleContextAction());
        row.addView(actionBtn, chipParams());

        backCaptureBtn = hudButton("拦截返回键: 关", Color.parseColor("#2AFFFFFF"), Color.parseColor("#44FFFFFF"));
        backCaptureBtn.setOnClickListener(v -> {
            captureBackKey = !captureBackKey;
            backCaptureBtn.setText(captureBackKey ? "拦截返回键: 开" : "拦截返回键: 关");
            backCaptureBtn.setBackground(ToolUi.ripple(
                    this,
                    captureBackKey ? Color.parseColor("#66D97706") : Color.parseColor("#2AFFFFFF"),
                    dp(10),
                    captureBackKey ? Color.parseColor("#99FCD34D") : Color.parseColor("#44FFFFFF"),
                    dp(1)));
        });
        row.addView(backCaptureBtn, chipParams());

        hideHudBtn = hudButton("隐藏栏", Color.parseColor("#2AFFFFFF"), Color.parseColor("#44FFFFFF"));
        hideHudBtn.setOnClickListener(v -> setHudVisible(false));
        row.addView(hideHudBtn, chipParams());

        for (ToolCatalog.TabSpec tab : ToolCatalog.tabsFor("D04")) {
            if ("D04".equals(tab.id)) continue;
            Button siblingBtn = hudButton(tab.label, Color.parseColor("#2AFFFFFF"), Color.parseColor("#44FFFFFF"));
            siblingBtn.setContentDescription("切换到" + tab.label);
            siblingBtn.setOnClickListener(v -> WorkbenchTabBar.switchTo(this, "D04", tab));
            row.addView(siblingBtn, chipParams());
        }

        barScroll.addView(row, new FrameLayout.LayoutParams(-2, -2));
        topBar.addView(barScroll, new LinearLayout.LayoutParams(-1, -2));

        root.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // Unobtrusive floating pill to restore HUD when hidden.
        restoreHudPill = hudButton("菜单", Color.parseColor("#88000000"), Color.parseColor("#66FFFFFF"));
        restoreHudPill.setContentDescription("显示顶部模式切换栏");
        restoreHudPill.setOnClickListener(v -> setHudVisible(true));
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(-2, dp(48), Gravity.TOP | Gravity.END);
        pillLp.setMargins(dp(12), dp(12), dp(12), dp(12));
        root.addView(restoreHudPill, pillLp);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                safeLeftInset = bars.left;
                safeTopInset = bars.top;
                safeRightInset = bars.right;
                safeBottomInset = bars.bottom;
            } else {
                safeLeftInset = insets.getSystemWindowInsetLeft();
                safeTopInset = insets.getSystemWindowInsetTop();
                safeRightInset = insets.getSystemWindowInsetRight();
                safeBottomInset = insets.getSystemWindowInsetBottom();
            }
            topBar.setPadding(dp(10) + safeLeftInset, dp(8) + safeTopInset,
                    dp(10) + safeRightInset, dp(8));
            FrameLayout.LayoutParams pLp = (FrameLayout.LayoutParams) restoreHudPill.getLayoutParams();
            pLp.setMargins(dp(12) + safeLeftInset, dp(10) + safeTopInset,
                    dp(12) + safeRightInset, dp(12));
            restoreHudPill.setLayoutParams(pLp);

            FrameLayout.LayoutParams lLp = (FrameLayout.LayoutParams) inputLogContainer.getLayoutParams();
            lLp.setMargins(dp(10) + safeLeftInset, 0,
                    dp(10) + safeRightInset, dp(10) + safeBottomInset);
            inputLogContainer.setLayoutParams(lLp);
            canvasView.invalidate();
            return insets;
        });
    }

    private void switchMode(TestMode mode) {
        if (mode == null) {
            return;
        }
        currentMode = mode;
        lastGridPoints.clear();
        if (mode != TestMode.INPUT_TEST) {
            captureBackKey = false;
        }
        updateModeUi();
        canvasView.requestFocus();
        canvasView.invalidate();
    }

    private void handleContextAction() {
        switch (currentMode) {
            case SOLID_COLOR:
                colorIndex = ScreenTestLogic.nextColorIndex(colorIndex);
                break;
            case MULTI_TOUCH:
                multiTouchTracker.clearAll();
                break;
            case TOUCH_GRID:
                touchGrid.reset();
                lastGridPoints.clear();
                break;
            case INPUT_TEST:
                eventLog.clear();
                mouseState.reset();
                gamepadState.reset();
                keyboardState.reset();
                refreshEventLogView();
                break;
            case GRAYSCALE:
            default:
                break;
        }
        canvasView.invalidate();
    }

    private void setHudVisible(boolean visible) {
        hudVisible = visible;
        topBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        restoreHudPill.setVisibility(visible ? View.GONE : View.VISIBLE);
        canvasView.invalidate();
    }

    private void updateModeUi() {
        for (Button b : modeButtons) {
            TestMode m = (TestMode) b.getTag();
            boolean selected = (m == currentMode);
            b.setBackground(ToolUi.ripple(
                    this,
                    selected ? Color.parseColor("#CC2563EB") : Color.parseColor("#2AFFFFFF"),
                    dp(10),
                    selected ? Color.parseColor("#FF93C5FD") : Color.parseColor("#44FFFFFF"),
                    dp(1)));
        }

        switch (currentMode) {
            case SOLID_COLOR:
                actionBtn.setVisibility(View.VISIBLE);
                actionBtn.setText("下一色");
                break;
            case GRAYSCALE:
                actionBtn.setVisibility(View.GONE);
                break;
            case MULTI_TOUCH:
                actionBtn.setVisibility(View.VISIBLE);
                actionBtn.setText("清轨迹");
                break;
            case TOUCH_GRID:
                actionBtn.setVisibility(View.VISIBLE);
                actionBtn.setText("重置网格");
                break;
            case INPUT_TEST:
                actionBtn.setVisibility(View.VISIBLE);
                actionBtn.setText("清日志");
                break;
        }

        boolean isInput = (currentMode == TestMode.INPUT_TEST);
        inputLogContainer.setVisibility(isInput ? View.VISIBLE : View.GONE);
        backCaptureBtn.setVisibility(isInput ? View.VISIBLE : View.GONE);
        backCaptureBtn.setText(captureBackKey ? "拦截返回键: 开" : "拦截返回键: 关");
        hideHudBtn.setVisibility(isInput ? View.GONE : View.VISIBLE);
        if (isInput) {
            setHudVisible(true);
            refreshEventLogView();
        } else {
            setHudVisible(hudVisible);
        }
    }

    /* ---------------- Input Event Dispatch (Keys, Mouse, Gamepad) ---------------- */

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event == null) {
            return super.dispatchKeyEvent(event);
        }
        int keyCode = event.getKeyCode();
        int action = event.getAction();

        // Allow clean Back exit unless explicitly locked in INPUT_TEST mode.
        if (keyCode == KeyEvent.KEYCODE_BACK && !(currentMode == TestMode.INPUT_TEST && captureBackKey)) {
            if (action == KeyEvent.ACTION_UP) {
                finish();
            }
            return true;
        }

        if (currentMode == TestMode.INPUT_TEST) {
            handleInputKeyEvent(event);
            return true;
        }

        // In display modes, volume/arrow/space keys can also cycle colors conveniently.
        if (currentMode == TestMode.SOLID_COLOR && action == KeyEvent.ACTION_DOWN) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    || keyCode == KeyEvent.KEYCODE_SPACE) {
                colorIndex = ScreenTestLogic.nextColorIndex(colorIndex);
                canvasView.invalidate();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                colorIndex = ScreenTestLogic.prevColorIndex(colorIndex);
                canvasView.invalidate();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (event != null && currentMode == TestMode.INPUT_TEST) {
            if (handleGenericPeripheralMotion(event)) {
                return true;
            }
        }
        return super.onGenericMotionEvent(event);
    }

    private void handleInputKeyEvent(KeyEvent event) {
        InputDevice device = event.getDevice();
        String deviceName = describeDevice(device, event.getDeviceId());
        int sourceMask = event.getSource();
        boolean isExternalKb = isExternalKeyboard(device);
        boolean isGamepadKey = KeyEvent.isGamepadButton(event.getKeyCode())
                || (sourceMask & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
        InputSourceKind kind = isGamepadKey
                ? InputSourceKind.GAMEPAD
                : ScreenTestLogic.classifySource(sourceMask, isExternalKb, true);

        String keyName = KeyEvent.keyCodeToString(event.getKeyCode());
        String shortName = keyName.startsWith("KEYCODE_") ? keyName.substring(8) : keyName;
        String modifiers = formatModifiers(event.getMetaState());
        int unicode = event.getUnicodeChar();
        String charPart = (unicode >= 32 && unicode != 127)
                ? (" '" + (char) unicode + "'") : "";
        String modPart = modifiers.isEmpty() ? "" : (" [" + modifiers + "]");

        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (kind == InputSourceKind.GAMEPAD) {
                gamepadState.onButtonDown(shortName);
            } else {
                keyboardState.onKeyDown(shortName, event.getKeyCode(), event.getScanCode(), modifiers);
            }
            String rep = event.getRepeatCount() > 0 ? (" x" + (event.getRepeatCount() + 1)) : "";
            appendEvent(kind, deviceName,
                    "按下 " + shortName + " (code=" + event.getKeyCode()
                            + ", scan=" + event.getScanCode() + ")" + charPart + modPart + rep);
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            if (kind == InputSourceKind.GAMEPAD) {
                gamepadState.onButtonUp(shortName);
            } else {
                keyboardState.onKeyUp(shortName);
            }
            appendEvent(kind, deviceName,
                    "抬起 " + shortName + " (code=" + event.getKeyCode() + ")" + modPart);
        }
        canvasView.invalidate();
    }

    private boolean handleGenericPeripheralMotion(MotionEvent event) {
        int source = event.getSource();
        int action = event.getActionMasked();
        InputDevice device = event.getDevice();
        String deviceName = describeDevice(device, event.getDeviceId());

        // Gamepad / Joystick axes & triggers
        if ((source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) {
            if (action == MotionEvent.ACTION_MOVE) {
                float lx = event.getAxisValue(MotionEvent.AXIS_X);
                float ly = event.getAxisValue(MotionEvent.AXIS_Y);
                float rx = event.getAxisValue(MotionEvent.AXIS_Z);
                float ry = event.getAxisValue(MotionEvent.AXIS_RZ);
                float hx = event.getAxisValue(MotionEvent.AXIS_HAT_X);
                float hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
                float lt = Math.max(
                        event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                        event.getAxisValue(MotionEvent.AXIS_BRAKE));
                float rt = Math.max(
                        event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                        event.getAxisValue(MotionEvent.AXIS_GAS));
                gamepadState.updateAxes(lx, ly, rx, ry, hx, hy, lt, rt);
                long now = System.currentTimeMillis();
                if (now - lastAxisLogTimeMs >= 140L) {
                    lastAxisLogTimeMs = now;
                    appendEvent(InputSourceKind.GAMEPAD, deviceName,
                            String.format(Locale.US,
                                    "轴 L(%.2f,%.2f) R(%.2f,%.2f) Hat(%.0f,%.0f) LT:%.2f RT:%.2f",
                                    gamepadState.leftX, gamepadState.leftY,
                                    gamepadState.rightX, gamepadState.rightY,
                                    gamepadState.hatX, gamepadState.hatY,
                                    gamepadState.leftTrigger, gamepadState.rightTrigger));
                }
                canvasView.invalidate();
                return true;
            }
        }

        // Mouse scroll, hover, and button events
        boolean isMouse = (source & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                || (source & InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
                || event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE;
        if (isMouse || action == MotionEvent.ACTION_SCROLL || action == MotionEvent.ACTION_HOVER_MOVE) {
            InputSourceKind kind = isMouse
                    ? InputSourceKind.MOUSE
                    : ScreenTestLogic.classifySource(source, false, false);
            if (action == MotionEvent.ACTION_SCROLL) {
                float vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                float hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                mouseState.onScroll(vScroll, hScroll);
                appendEvent(kind, deviceName,
                        String.format(Locale.US, "滚轮 V:%+.1f H:%+.1f (累计 V:%.1f H:%.1f)",
                                vScroll, hScroll, mouseState.totalVScroll, mouseState.totalHScroll));
                canvasView.invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_HOVER_MOVE) {
                mouseState.onMove(event.getX(), event.getY(), event.getButtonState());
                long now = System.currentTimeMillis();
                if (now - lastMouseMoveLogTimeMs >= 160L) {
                    lastMouseMoveLogTimeMs = now;
                    appendEvent(kind, deviceName,
                            String.format(Locale.US, "悬停移动 (%.0f, %.0f) d(%.0f, %.0f)",
                                    mouseState.x, mouseState.y, mouseState.dx, mouseState.dy));
                }
                canvasView.invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
                mouseState.onMove(event.getX(), event.getY(), event.getButtonState());
                String verb = (action == MotionEvent.ACTION_BUTTON_PRESS) ? "按键按下" : "按键释放";
                appendEvent(kind, deviceName,
                        String.format(Locale.US, "%s [%s] (%.0f, %.0f)",
                                verb, mouseState.buttonsSummary(), mouseState.x, mouseState.y));
                canvasView.invalidate();
                return true;
            }
        }
        return false;
    }

    private void appendEvent(InputSourceKind source, String deviceName, String detail) {
        String ts = timeFmt.format(new Date());
        eventLog.append(ts, source, deviceName, detail);
        refreshEventLogView();
    }

    private void refreshEventLogView() {
        if (eventLogText == null || inputSummaryText == null) {
            return;
        }
        List<InputEventEntry> items = eventLog.snapshot();
        inputSummaryText.setText("共 " + items.size() + " 条");
        if (items.isEmpty()) {
            eventLogText.setText("按实体键（音量/媒体等）、移动或点击鼠标、拨动手柄摇杆/扳机，或连接外接键盘按键即可在此查看实时日志。");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(items.get(i).formatLine());
        }
        eventLogText.setText(sb.toString());
    }

    private static String describeDevice(InputDevice device, int deviceId) {
        if (device == null) {
            return "Dev#" + deviceId;
        }
        String name = device.getName();
        if (name == null || name.trim().isEmpty()) {
            return "Dev#" + deviceId;
        }
        return name.trim();
    }

    private static boolean isExternalKeyboard(InputDevice device) {
        if (device == null) {
            return false;
        }
        if (device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            return device.isExternal() && (device.getSources() & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD;
        }
        return !device.isVirtual()
                && (device.getSources() & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
                && device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_NONE;
    }

    private static String formatModifiers(int metaState) {
        List<String> mods = new ArrayList<>();
        if ((metaState & KeyEvent.META_CTRL_ON) != 0) mods.add("Ctrl");
        if ((metaState & KeyEvent.META_ALT_ON) != 0) mods.add("Alt");
        if ((metaState & KeyEvent.META_SHIFT_ON) != 0) mods.add("Shift");
        if ((metaState & KeyEvent.META_META_ON) != 0) mods.add("Meta");
        return String.join("+", mods);
    }

    /* ---------------- Full-Screen Canvas View ---------------- */

    private final class ScreenCanvasView extends View {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path trailPath = new Path();
        private final RectF tmpRect = new RectF();

        ScreenCanvasView(Context context) {
            super(context);
            strokePaint.setStyle(Paint.Style.STROKE);
            textPaint.setTypeface(Typeface.MONOSPACE);
            badgePaint.setStyle(Paint.Style.FILL);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event == null) {
                return false;
            }
            int action = event.getActionMasked();
            switch (currentMode) {
                case SOLID_COLOR:
                    if (action == MotionEvent.ACTION_UP) {
                        colorIndex = ScreenTestLogic.nextColorIndex(colorIndex);
                        invalidate();
                    }
                    return true;
                case GRAYSCALE:
                    if (action == MotionEvent.ACTION_UP) {
                        setHudVisible(!hudVisible);
                    }
                    return true;
                case MULTI_TOUCH:
                    handleMultiTouchEvent(event);
                    return true;
                case TOUCH_GRID:
                    handleTouchGridEvent(event);
                    return true;
                case INPUT_TEST:
                    handleInputTouchOrMouseEvent(event);
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override
        public boolean onGenericMotionEvent(MotionEvent event) {
            if (event != null && currentMode == TestMode.INPUT_TEST) {
                if (handleGenericPeripheralMotion(event)) {
                    return true;
                }
            }
            return super.onGenericMotionEvent(event);
        }

        private void handleMultiTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            int actionIndex = event.getActionIndex();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                multiTouchTracker.clearActive();
                invalidate();
                return;
            }
            multiTouchTracker.beginFrame();
            int count = event.getPointerCount();
            for (int i = 0; i < count; i++) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == actionIndex) {
                    continue;
                }
                int id = event.getPointerId(i);
                multiTouchTracker.updatePointer(
                        id,
                        event.getX(i),
                        event.getY(i),
                        event.getPressure(i),
                        event.getSize(i),
                        event.getTouchMajor(i));
            }
            invalidate();
        }

        private void handleTouchGridEvent(MotionEvent event) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            int action = event.getActionMasked();
            int actionIndex = event.getActionIndex();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                lastGridPoints.clear();
                invalidate();
                return;
            }
            if (action == MotionEvent.ACTION_POINTER_UP) {
                lastGridPoints.remove(event.getPointerId(actionIndex));
            }
            int count = event.getPointerCount();
            for (int i = 0; i < count; i++) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == actionIndex) {
                    continue;
                }
                int id = event.getPointerId(i);
                float x = event.getX(i);
                float y = event.getY(i);
                float[] prev = lastGridPoints.get(id);
                if (prev != null) {
                    touchGrid.markSegment(prev[0], prev[1], x, y, w, h);
                    prev[0] = x;
                    prev[1] = y;
                } else {
                    touchGrid.markPoint(x, y, w, h);
                    lastGridPoints.put(id, new float[]{x, y});
                }
            }
            invalidate();
        }

        private void handleInputTouchOrMouseEvent(MotionEvent event) {
            int action = event.getActionMasked();
            int source = event.getSource();
            boolean isMouse = (source & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                    || event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE;
            String deviceName = describeDevice(event.getDevice(), event.getDeviceId());

            if (isMouse) {
                mouseState.onMove(event.getX(), event.getY(), event.getButtonState());
                if (action == MotionEvent.ACTION_DOWN) {
                    appendEvent(InputSourceKind.MOUSE, deviceName,
                            String.format(Locale.US, "点击按下 [%s] (%.0f, %.0f)",
                                    mouseState.buttonsSummary(), mouseState.x, mouseState.y));
                } else if (action == MotionEvent.ACTION_UP) {
                    appendEvent(InputSourceKind.MOUSE, deviceName,
                            String.format(Locale.US, "点击释放 (%.0f, %.0f)", mouseState.x, mouseState.y));
                } else if (action == MotionEvent.ACTION_MOVE) {
                    long now = System.currentTimeMillis();
                    if (now - lastMouseMoveLogTimeMs >= 160L) {
                        lastMouseMoveLogTimeMs = now;
                        appendEvent(InputSourceKind.MOUSE, deviceName,
                                String.format(Locale.US, "拖拽 [%s] (%.0f, %.0f)",
                                        mouseState.buttonsSummary(), mouseState.x, mouseState.y));
                    }
                }
            } else {
                InputSourceKind kind = ScreenTestLogic.classifySource(source, false, false);
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                    int idx = event.getActionIndex();
                    appendEvent(kind, deviceName,
                            String.format(Locale.US, "按下 ID:%d (%.0f, %.0f) P:%.2f S:%.2f",
                                    event.getPointerId(idx), event.getX(idx), event.getY(idx),
                                    event.getPressure(idx), event.getSize(idx)));
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                    int idx = event.getActionIndex();
                    appendEvent(kind, deviceName,
                            String.format(Locale.US, "抬起 ID:%d (%.0f, %.0f)",
                                    event.getPointerId(idx), event.getX(idx), event.getY(idx)));
                }
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            switch (currentMode) {
                case SOLID_COLOR:
                    drawSolidColor(canvas, w, h);
                    break;
                case GRAYSCALE:
                    drawGrayscale(canvas, w, h);
                    break;
                case MULTI_TOUCH:
                    drawMultiTouch(canvas, w, h);
                    break;
                case TOUCH_GRID:
                    drawTouchGrid(canvas, w, h);
                    break;
                case INPUT_TEST:
                    drawInputDashboard(canvas, w, h);
                    break;
            }
        }

        private void drawSolidColor(Canvas canvas, int w, int h) {
            ColorStep step = ScreenTestLogic.colorAt(colorIndex);
            canvas.drawColor(step.argb);
            if (!hudVisible) {
                return;
            }
            String title = step.name + "  " + step.hex + "  (" + (colorIndex + 1) + "/" + ScreenTestLogic.colorCount() + ")";
            String hint = "点击屏幕切换纯色 · 点右上「隐藏栏」进入无遮挡坏点检测";
            drawCenterPill(canvas, w, h * 0.84f, title, hint);
        }

        private void drawGrayscale(Canvas canvas, int w, int h) {
            canvas.drawColor(Color.BLACK);
            float y1 = h * 0.34f;
            float y2 = h * 0.67f;

            // Band 1: Continuous smooth luminance gradient.
            fillPaint.setShader(new LinearGradient(0f, 0f, w, 0f, Color.BLACK, Color.WHITE, Shader.TileMode.CLAMP));
            canvas.drawRect(0f, 0f, w, y1, fillPaint);
            fillPaint.setShader(null);

            // Band 2: 16-step grayscale bars.
            int steps16 = 16;
            float barW16 = w / (float) steps16;
            for (int i = 0; i < steps16; i++) {
                fillPaint.setColor(ScreenTestLogic.grayscaleColor(i, steps16));
                canvas.drawRect(i * barW16, y1, (i + 1) * barW16 + 0.5f, y2, fillPaint);
            }

            // Band 3: 32-step fine grayscale bars.
            int steps32 = 32;
            float barW32 = w / (float) steps32;
            for (int i = 0; i < steps32; i++) {
                fillPaint.setColor(ScreenTestLogic.grayscaleColor(i, steps32));
                canvas.drawRect(i * barW32, y2, (i + 1) * barW32 + 0.5f, h, fillPaint);
            }

            // Subtle band labels.
            textPaint.setTextSize(dp(12));
            drawTag(canvas, dp(12) + safeLeftInset, y1 - dp(12), "连续灰阶渐变 (0% - 100%)");
            drawTag(canvas, dp(12) + safeLeftInset, y2 - dp(12), "16 级阶梯灰阶");
            drawTag(canvas, dp(12) + safeLeftInset, h - dp(16) - safeBottomInset, "32 级精细灰阶（观察色带断层）");
        }

        private void drawMultiTouch(Canvas canvas, int w, int h) {
            canvas.drawColor(Color.parseColor("#0E1117"));

            // Subtle background reference grid.
            strokePaint.setColor(Color.parseColor("#1AFFFFFF"));
            strokePaint.setStrokeWidth(1f);
            int step = dp(40);
            for (int x = step; x < w; x += step) {
                canvas.drawLine(x, 0, x, h, strokePaint);
            }
            for (int y = step; y < h; y += step) {
                canvas.drawLine(0, y, w, y, strokePaint);
            }

            List<PointerState> snapshot = multiTouchTracker.pointersSnapshot();

            // Draw trails first.
            for (PointerState p : snapshot) {
                if (p.trail.size() < 2) {
                    continue;
                }
                trailPath.reset();
                boolean first = true;
                for (TrailPoint pt : p.trail) {
                    if (first) {
                        trailPath.moveTo(pt.x, pt.y);
                        first = false;
                    } else {
                        trailPath.lineTo(pt.x, pt.y);
                    }
                }
                strokePaint.setColor(p.active ? p.color : applyAlpha(p.color, 110));
                strokePaint.setStrokeWidth(p.active ? dp(3.5f) : dp(2f));
                canvas.drawPath(trailPath, strokePaint);
            }

            // Draw active crosshairs, pressure/size rings, and coordinate labels.
            textPaint.setTextSize(dp(12));
            for (PointerState p : snapshot) {
                if (!p.active) {
                    continue;
                }
                strokePaint.setColor(applyAlpha(p.color, 150));
                strokePaint.setStrokeWidth(dp(1.2f));
                canvas.drawLine(0, p.y, w, p.y, strokePaint);
                canvas.drawLine(p.x, 0, p.x, h, strokePaint);

                float baseRadius = dp(32);
                if (p.touchMajor > 8f) {
                    baseRadius = Math.max(dp(22), Math.min(dp(72), p.touchMajor * 0.5f));
                } else if (p.pressure > 0f) {
                    baseRadius = Math.max(dp(22), Math.min(dp(64), dp(24) + p.pressure * dp(28)));
                }
                fillPaint.setColor(applyAlpha(p.color, 55));
                canvas.drawCircle(p.x, p.y, baseRadius, fillPaint);

                strokePaint.setColor(p.color);
                strokePaint.setStrokeWidth(dp(2.5f));
                canvas.drawCircle(p.x, p.y, baseRadius, strokePaint);

                fillPaint.setColor(p.color);
                canvas.drawCircle(p.x, p.y, dp(4), fillPaint);

                String info = MultiTouchTracker.formatPointerMetrics(p);
                float labelX = Math.max(dp(10), Math.min(w - dp(210), p.x + dp(14)));
                float labelY = p.y - baseRadius - dp(10);
                if (labelY < safeTopInset + dp(70)) {
                    labelY = p.y + baseRadius + dp(22);
                }
                drawTag(canvas, labelX, labelY, info);
            }

            String summary = String.format(Locale.US,
                    "当前触点: %d  |  最大同时触点: %d",
                    multiTouchTracker.activeCount(), multiTouchTracker.peakCount());
            String sub = "多指同时按压拖动以测试触点、轨迹、压感 (P) 与接触面积 (S)";
            drawCenterPill(canvas, w, h - dp(44) - safeBottomInset, summary, sub);
        }

        private void drawTouchGrid(Canvas canvas, int w, int h) {
            canvas.drawColor(Color.parseColor("#0B0F17"));
            int cols = touchGrid.cols();
            int rows = touchGrid.rows();
            float cellW = w / (float) cols;
            float cellH = h / (float) rows;

            for (int r = 0; r < rows; r++) {
                float top = r * cellH;
                float bottom = (r + 1) * cellH;
                for (int c = 0; c < cols; c++) {
                    float left = c * cellW;
                    float right = (c + 1) * cellW;
                    boolean touched = touchGrid.isTouched(r, c);
                    fillPaint.setColor(touched ? Color.parseColor("#16A34A") : Color.parseColor("#151B26"));
                    canvas.drawRect(left + 1f, top + 1f, right - 1f, bottom - 1f, fillPaint);

                    strokePaint.setColor(touched ? Color.parseColor("#4ADE80") : Color.parseColor("#2B3548"));
                    strokePaint.setStrokeWidth(1.2f);
                    canvas.drawRect(left + 1f, top + 1f, right - 1f, bottom - 1f, strokePaint);
                }
            }

            double pct = touchGrid.coveragePercent();
            String title = touchGrid.isComplete()
                    ? "100.0% 触控全覆盖 ✓"
                    : String.format(Locale.US, "覆盖率: %.1f%% (%d/%d)",
                    pct, touchGrid.touchedCount(), touchGrid.totalCells());
            String sub = "滑遍屏幕四边与四角检测断触盲区 · 旋转屏幕保留进度";
            drawCenterPill(canvas, w, h * 0.5f, title, sub);
        }

        private void drawInputDashboard(Canvas canvas, int w, int h) {
            canvas.drawColor(Color.parseColor("#0A0F1A"));

            float topOffset = safeTopInset + dp(68);
            float bottomLimit = Math.max(topOffset + dp(180), h - safeBottomInset - dp(220));
            float availH = Math.max(dp(160), bottomLimit - topOffset);
            float pad = dp(10);
            float left = safeLeftInset + pad;
            float right = w - safeRightInset - pad;
            float cardW = Math.max(dp(200), right - left);

            // Split available space into 3 diagnostic cards:
            // 1) Gamepad / Controller (sticks + triggers + buttons)
            // 2) Mouse (cursor, delta, buttons, wheel)
            // 3) Physical Keys & External Keyboard
            float gap = dp(8);
            float gamepadH = availH * 0.44f;
            float mouseH = availH * 0.28f;
            float kbH = Math.max(dp(64), availH - gamepadH - mouseH - gap * 2f);

            float y = topOffset;
            drawGamepadCard(canvas, left, y, cardW, gamepadH);
            y += gamepadH + gap;
            drawMouseCard(canvas, left, y, cardW, mouseH);
            y += mouseH + gap;
            drawKeyboardCard(canvas, left, y, cardW, kbH);
        }

        private void drawGamepadCard(Canvas canvas, float x, float y, float w, float h) {
            drawCardFrame(canvas, x, y, w, h, "手柄 / 控制器 (Gamepad: 摇杆 · 扳机 · 按键)");

            float contentTop = y + dp(28);
            float contentH = Math.max(dp(48), h - dp(36));
            float stickRadius = Math.max(dp(18), Math.min(contentH * 0.36f, w * 0.12f));
            float cy = contentTop + contentH * 0.52f;
            float leftStickCx = x + dp(16) + stickRadius;
            float rightStickCx = leftStickCx + stickRadius * 2.5f;

            drawStickPad(canvas, leftStickCx, cy, stickRadius, gamepadState.leftX, gamepadState.leftY, "L");
            drawStickPad(canvas, rightStickCx, cy, stickRadius, gamepadState.rightX, gamepadState.rightY, "R");

            float infoX = rightStickCx + stickRadius + dp(16);
            float infoW = Math.max(dp(80), (x + w - dp(12)) - infoX);

            // Trigger bars (LT / RT)
            float barH = dp(10);
            drawProgressBar(canvas, infoX, contentTop + dp(4), infoW, barH,
                    gamepadState.leftTrigger, String.format(Locale.US, "LT %.2f", gamepadState.leftTrigger));
            drawProgressBar(canvas, infoX, contentTop + dp(26), infoW, barH,
                    gamepadState.rightTrigger, String.format(Locale.US, "RT %.2f", gamepadState.rightTrigger));

            textPaint.setColor(Color.parseColor("#CBD5E1"));
            textPaint.setTextSize(dp(11.5f));
            String hatStr = String.format(Locale.US, "Hat: (%.0f, %.0f)", gamepadState.hatX, gamepadState.hatY);
            canvas.drawText(hatStr, infoX, contentTop + dp(56), textPaint);

            String btns = gamepadState.pressedButtons.isEmpty()
                    ? "按键: 无"
                    : "按键: " + String.join(" ", gamepadState.pressedButtons);
            textPaint.setColor(gamepadState.pressedButtons.isEmpty()
                    ? Color.parseColor("#94A3B8") : Color.parseColor("#4ADE80"));
            canvas.drawText(btns, infoX, contentTop + dp(74), textPaint);
        }

        private void drawStickPad(Canvas canvas, float cx, float cy, float r, float ax, float ay, String label) {
            fillPaint.setColor(Color.parseColor("#141E30"));
            canvas.drawCircle(cx, cy, r, fillPaint);

            strokePaint.setColor(Color.parseColor("#334155"));
            strokePaint.setStrokeWidth(dp(1.2f));
            canvas.drawCircle(cx, cy, r, strokePaint);
            canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint);
            canvas.drawLine(cx, cy - r, cx, cy + r, strokePaint);

            float dotX = cx + ax * (r - dp(5));
            float dotY = cy + ay * (r - dp(5));
            fillPaint.setColor(Color.parseColor("#38BDF8"));
            canvas.drawCircle(dotX, dotY, dp(5), fillPaint);

            textPaint.setColor(Color.parseColor("#94A3B8"));
            textPaint.setTextSize(dp(10.5f));
            canvas.drawText(label + String.format(Locale.US, "(%.1f,%.1f)", ax, ay),
                    cx - r, cy + r + dp(12), textPaint);
        }

        private void drawProgressBar(Canvas canvas, float x, float y, float w, float h, float val, String label) {
            fillPaint.setColor(Color.parseColor("#1E293B"));
            tmpRect.set(x, y, x + w, y + h);
            canvas.drawRoundRect(tmpRect, dp(4), dp(4), fillPaint);

            fillPaint.setColor(Color.parseColor("#3B82F6"));
            tmpRect.set(x, y, x + w * Math.max(0f, Math.min(1f, val)), y + h);
            canvas.drawRoundRect(tmpRect, dp(4), dp(4), fillPaint);

            textPaint.setColor(Color.parseColor("#E2E8F0"));
            textPaint.setTextSize(dp(10.5f));
            canvas.drawText(label, x + dp(4), y + h - dp(1.5f), textPaint);
        }

        private void drawMouseCard(Canvas canvas, float x, float y, float w, float h) {
            drawCardFrame(canvas, x, y, w, h, "鼠标 (Mouse: 移动 · 按键 · 滚轮)");
            textPaint.setTextSize(dp(12));
            float line1Y = y + dp(44);
            float line2Y = y + dp(64);
            textPaint.setColor(Color.parseColor("#E2E8F0"));
            String pos = mouseState.hasPosition
                    ? String.format(Locale.US, "坐标: (%.0f, %.0f)  位移: (%+.0f, %+.0f)",
                    mouseState.x, mouseState.y, mouseState.dx, mouseState.dy)
                    : "坐标: 等待鼠标移动或点击";
            canvas.drawText(pos, x + dp(12), line1Y, textPaint);

            String btnWheel = String.format(Locale.US, "按键: %s  |  滚轮 V:%+.1f(累计%.1f) H:%+.1f",
                    mouseState.buttonsSummary(),
                    mouseState.lastVScroll, mouseState.totalVScroll, mouseState.lastHScroll);
            textPaint.setColor(mouseState.buttonMask != 0
                    ? Color.parseColor("#4ADE80") : Color.parseColor("#94A3B8"));
            canvas.drawText(btnWheel, x + dp(12), line2Y, textPaint);
        }

        private void drawKeyboardCard(Canvas canvas, float x, float y, float w, float h) {
            drawCardFrame(canvas, x, y, w, h, "实体按键 & 外接键盘 (Key Codes)");
            textPaint.setTextSize(dp(12));
            float line1Y = y + dp(42);
            float line2Y = y + dp(62);
            textPaint.setColor(Color.parseColor("#E2E8F0"));
            String last = String.format(Locale.US, "最近按键: %s (code=%d, scan=%d)%s",
                    keyboardState.lastKeyLabel, keyboardState.lastKeyCode, keyboardState.lastScanCode,
                    keyboardState.lastModifiers.isEmpty() ? "" : (" [" + keyboardState.lastModifiers + "]"));
            canvas.drawText(last, x + dp(12), line1Y, textPaint);

            String active = keyboardState.activeKeys.isEmpty()
                    ? "当前按住: 无  |  累计按键事件: " + keyboardState.totalKeyEvents
                    : "当前按住: " + String.join(" + ", keyboardState.activeKeys);
            textPaint.setColor(keyboardState.activeKeys.isEmpty()
                    ? Color.parseColor("#94A3B8") : Color.parseColor("#FACC15"));
            canvas.drawText(active, x + dp(12), line2Y, textPaint);
        }

        private void drawCardFrame(Canvas canvas, float x, float y, float w, float h, String title) {
            fillPaint.setColor(Color.parseColor("#CC111827"));
            tmpRect.set(x, y, x + w, y + h);
            canvas.drawRoundRect(tmpRect, dp(12), dp(12), fillPaint);

            strokePaint.setColor(Color.parseColor("#334155"));
            strokePaint.setStrokeWidth(dp(1));
            canvas.drawRoundRect(tmpRect, dp(12), dp(12), strokePaint);

            textPaint.setColor(Color.parseColor("#93C5FD"));
            textPaint.setTextSize(dp(12));
            canvas.drawText(title, x + dp(12), y + dp(20), textPaint);
        }

        private void drawTag(Canvas canvas, float x, float y, String text) {
            float tw = textPaint.measureText(text);
            badgePaint.setColor(Color.parseColor("#B8000000"));
            tmpRect.set(x - dp(6), y - dp(13), x + tw + dp(6), y + dp(5));
            canvas.drawRoundRect(tmpRect, dp(6), dp(6), badgePaint);
            textPaint.setColor(Color.WHITE);
            canvas.drawText(text, x, y, textPaint);
        }

        private void drawCenterPill(Canvas canvas, int w, float cy, String title, String subtitle) {
            textPaint.setTextSize(dp(14));
            float tw1 = textPaint.measureText(title);
            textPaint.setTextSize(dp(11.5f));
            float tw2 = textPaint.measureText(subtitle);
            float boxW = Math.min(w - dp(24), Math.max(tw1, tw2) + dp(28));
            float boxH = dp(52);
            float left = (w - boxW) * 0.5f;
            float top = cy - boxH * 0.5f;

            badgePaint.setColor(Color.parseColor("#CC0B101B"));
            tmpRect.set(left, top, left + boxW, top + boxH);
            canvas.drawRoundRect(tmpRect, dp(14), dp(14), badgePaint);

            strokePaint.setColor(Color.parseColor("#44FFFFFF"));
            strokePaint.setStrokeWidth(dp(1));
            canvas.drawRoundRect(tmpRect, dp(14), dp(14), strokePaint);

            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(dp(14));
            textPaint.setColor(Color.WHITE);
            canvas.drawText(title, w * 0.5f, top + dp(22), textPaint);

            textPaint.setTextSize(dp(11.5f));
            textPaint.setColor(Color.parseColor("#CBD5E1"));
            canvas.drawText(subtitle, w * 0.5f, top + dp(41), textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
        }

        private int applyAlpha(int color, int alpha) {
            return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
        }
    }

    /* ---------------- Immersive Mode & Helpers ---------------- */

    @SuppressWarnings("deprecation")
    private void applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    private Button hudButton(String label, int fillColor, int borderColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, Color.WHITE, 12.5f);
        b.setPadding(dp(11), dp(4), dp(11), dp(4));
        b.setMinWidth(dp(48));
        b.setMinHeight(dp(48));
        b.setBackground(ToolUi.ripple(this, fillColor, dp(10), borderColor, dp(1)));
        return b;
    }

    private LinearLayout.LayoutParams chipParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(48));
        lp.setMargins(dp(3), 0, dp(3), 0);
        return lp;
    }

    private int dp(float v) {
        return ToolUi.dp(this, v);
    }
}
