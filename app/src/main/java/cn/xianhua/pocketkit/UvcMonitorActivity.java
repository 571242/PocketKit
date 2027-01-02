package cn.xianhua.pocketkit;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import cn.xianhua.pocketkit.uvc.UacAudioPassthrough;
import cn.xianhua.pocketkit.uvc.UvcCameraBridge;
import cn.xianhua.pocketkit.uvc.UvcModeNegotiator;
import cn.xianhua.pocketkit.uvc.UvcUsbHelper;

/**
 * USB 采集卡便携显示屏（UVC 视频监视器 + UAC 声音透传）。
 *
 * <p>纯 Java 17 Android Views 实现：不加载任何原生库于类初始化阶段，仅在检测到 UVC 采集卡
 * 并获得用户 USB 授权后才懒加载 {@link UvcCameraBridge}。
 */
public final class UvcMonitorActivity extends Activity {

    public static boolean supports(String id) {
        return "U01".equals(id);
    }

    public static String limitation(String id) {
        return "U01".equals(id)
                ? "需要支持 USB Host (OTG) 的设备及 UVC 采集卡（如 MS2109/MS2130）；音频透传需要录音权限。"
                : "";
    }

    private static final int REQ_RECORD_AUDIO = 7801;
    private static final long HUD_AUTO_HIDE_MS = 4500L;
    private static final float MIN_ZOOM = 0.5f;
    private static final float MAX_ZOOM = 4.0f;
    private static final float ZOOM_STEP = 0.25f;
    private static final int STATUS_CARD_MAX_WIDTH_DP = 420;

    public static int clampStatusCardWidth(int availableWidthPx, int maxWidthPx) {
        if (availableWidthPx <= 0 || maxWidthPx <= 0) {
            return 0;
        }
        return Math.min(availableWidthPx, maxWidthPx);
    }

    private enum ScaleMode {
        FIT("自适应"),
        FILL("铺满"),
        RATIO_16_9("16:9");

        final String label;
        ScaleMode(String label) { this.label = label; }
        ScaleMode next() {
            ScaleMode[] all = values();
            return all[(ordinal() + 1) % all.length];
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService cameraExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PocketKit-UVC-Camera");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PocketKit-UVC-IO");
        t.setDaemon(true);
        return t;
    });

    /* ---------------- 视图 ---------------- */
    private FrameLayout root;
    private TextureView previewView;
    private LinearLayout topBar;
    private HorizontalScrollView bottomBarScroll;
    private LinearLayout statusCard;
    private TextView deviceTitleView;
    private TextView streamBadgeView;
    private TextView statusTitleView;
    private TextView statusDetailView;
    private Button statusActionBtn;
    private Button btnMode;
    private Button btnAspect;
    private Button btnZoomLabel;
    private Button btnRotate;
    private Button btnMirror;
    private Button btnAudio;
    private Button btnShot;

    /* ---------------- USB / UVC / UAC ---------------- */
    private boolean usbHostSupported;
    private UvcUsbHelper usbHelper;
    private UvcCameraBridge cameraBridge;
    private UacAudioPassthrough audioPassthrough;

    private volatile Surface previewSurface;
    private volatile boolean surfaceAvailable;
    private volatile boolean streaming;
    private volatile boolean activityStarted;
    private volatile int sessionGen;
    private UsbDevice currentDevice;
    private UsbDevice pendingPermissionDevice;
    private UvcModeNegotiator.VideoMode preferredMode;
    private UvcModeNegotiator.VideoMode activeMode;
    private String supportedSizesJson = "";
    private String audioStatusText = "";

    /* ---------------- 显示变换与 HUD ---------------- */
    private ScaleMode scaleMode = ScaleMode.FIT;
    private float zoomFactor = 1.0f;
    private int rotationDegrees = 0;
    private boolean mirrored = false;
    private boolean hudVisible = true;
    private ToolUi.Palette palette;
    private int accentColor;
    private int lastNightMode;

    private ScaleGestureDetector scaleGestureDetector;
    private GestureDetector tapGestureDetector;

    private final Runnable hideHudTask = () -> {
        if (streaming) {
            setHudVisible(false);
        }
    };

    private final UvcUsbHelper.Listener usbListener = new UvcUsbHelper.Listener() {
        @Override
        public void onDeviceAttached(UsbDevice device) {
            mainHandler.post(() -> handleDeviceAttached(device));
        }

        @Override
        public void onDeviceDetached(UsbDevice device) {
            mainHandler.post(() -> handleDeviceDetached(device));
        }

        @Override
        public void onPermissionGranted(UsbDevice device) {
            mainHandler.post(() -> handlePermissionGranted(device));
        }

        @Override
        public void onPermissionDenied(UsbDevice device) {
            mainHandler.post(() -> handlePermissionDenied(device));
        }
    };

    private final TextureView.SurfaceTextureListener surfaceListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            surfaceAvailable = true;
            if (previewSurface != null) {
                previewSurface.release();
            }
            previewSurface = new Surface(surface);
            applyPreviewTransform();
            if (usbHostSupported && currentDevice != null && usbHelper != null && usbHelper.hasPermission(currentDevice)) {
                openCameraAsync(currentDevice);
            }
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
            applyPreviewTransform();
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
            surfaceAvailable = false;
            Surface dying = previewSurface;
            previewSurface = null;
            boolean stopped = stopAllStreamsSync();
            if (stopped && dying != null) {
                dying.release();
            }
            return stopped;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Configuration config = getResources().getConfiguration();
        lastNightMode = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        palette = ToolUi.Palette.from(config);
        accentColor = palette.accent;

        usbHostSupported = UvcUsbHelper.hasUsbHostSupport(this);
        if (usbHostSupported) {
            usbHelper = new UvcUsbHelper(this, usbListener);
        }
        audioPassthrough = new UacAudioPassthrough(this, new UacAudioPassthrough.Listener() {
            @Override
            public void onStateChanged(UacAudioPassthrough.State state, UacAudioPassthrough.PcmFormat activeFormat) {
                mainHandler.post(() -> onAudioStateChanged(state, activeFormat));
            }

            @Override
            public void onRoutingFallbackBlocked(int routedDeviceType) {
                mainHandler.post(() -> {
                    audioStatusText = "已拦截非 USB 音频";
                    updateAudioButton();
                    updateBadges();
                });
            }
        });

        buildUi();
        setupGestures();

        if (!usbHostSupported) {
            showStatusCard(
                    "当前设备不支持 USB Host (OTG)",
                    "本机缺少 android.hardware.usb.host 硬件能力，无法连接外接 USB 采集卡。其他工具不受影响。",
                    "返回",
                    v -> finish());
            setControlsEnabled(false);
        } else {
            showStatusCard(
                    "等待连接 USB 采集卡",
                    "请通过 USB-C / OTG 转接头连接 HDMI-to-USB 采集卡（如 MS2109 / MS2130）。插入后将自动申请 USB 权限并开启预览。",
                    "扫描 USB 设备",
                    v -> scanAndConnect(true));
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        applyImmersiveMode();
        if (usbHostSupported && usbHelper != null) {
            usbHelper.register();
            scanAndConnect(false);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        activityStarted = false;
        sessionGen++;
        mainHandler.removeCallbacksAndMessages(null);
        stopAllStreamsSync();
        if (usbHelper != null) {
            usbHelper.unregister();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        activityStarted = false;
        sessionGen++;
        mainHandler.removeCallbacksAndMessages(null);
        if (previewView != null) {
            previewView.setSurfaceTextureListener(null);
        }
        Surface dying = previewSurface;
        previewSurface = null;
        boolean stopped = stopAllStreamsSync();
        if (stopped && dying != null) {
            dying.release();
        }
        cameraExecutor.shutdownNow();
        ioExecutor.shutdown();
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
        if (newConfig != null) {
            int nightMode = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
            if (nightMode != lastNightMode) {
                lastNightMode = nightMode;
                palette = ToolUi.Palette.from(newConfig);
                accentColor = palette.accent;
                if (statusActionBtn != null) {
                    statusActionBtn.setTextColor(palette.onAccent);
                    statusActionBtn.setBackground(ToolUi.ripple(this, accentColor, dp(10), Color.TRANSPARENT, 0));
                }
            }
        }
        applyImmersiveMode();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                audioPassthrough.setMuted(false);
                if (streaming) {
                    audioPassthrough.start();
                }
                updateAudioButton();
            } else {
                audioPassthrough.setMuted(true);
                audioStatusText = "无录音权限";
                updateAudioButton();
                updateBadges();
                Toast.makeText(this, "未授予录音权限，已保持静音（视频预览不受影响）", Toast.LENGTH_SHORT).show();
            }
        }
    }

    /* ---------------- UI 构建 ---------------- */

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewView = new TextureView(this);
        previewView.setSurfaceTextureListener(surfaceListener);
        root.addView(previewView, new FrameLayout.LayoutParams(-1, -1));

        // 状态与引导卡片（无设备 / 无 USB Host / 等待授权 / 错误时居中显示）
        final int maxStatusCardWidthPx = dp(STATUS_CARD_MAX_WIDTH_DP);
        statusCard = new LinearLayout(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int widthMode = MeasureSpec.getMode(widthMeasureSpec);
                int widthSize = MeasureSpec.getSize(widthMeasureSpec);
                if (widthMode != MeasureSpec.UNSPECIFIED) {
                    int clamped = clampStatusCardWidth(widthSize, maxStatusCardWidthPx);
                    if (clamped != widthSize) {
                        widthMeasureSpec = MeasureSpec.makeMeasureSpec(clamped, widthMode);
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setGravity(Gravity.CENTER_HORIZONTAL);
        statusCard.setPadding(dp(24), dp(20), dp(24), dp(20));
        statusCard.setBackground(ToolUi.fill(Color.parseColor("#CC141923"), dp(16), Color.parseColor("#44FFFFFF"), dp(1)));

        statusTitleView = new TextView(this);
        ToolUi.text(statusTitleView, Color.WHITE, 18f);
        statusTitleView.setGravity(Gravity.CENTER);
        statusCard.addView(statusTitleView, new LinearLayout.LayoutParams(-1, -2));

        statusDetailView = new TextView(this);
        ToolUi.text(statusDetailView, Color.parseColor("#CBD5E1"), 13.5f);
        statusDetailView.setGravity(Gravity.CENTER);
        statusDetailView.setPadding(0, dp(10), 0, dp(16));
        statusDetailView.setLineSpacing(dp(3), 1f);
        statusCard.addView(statusDetailView, new LinearLayout.LayoutParams(-1, -2));

        statusActionBtn = new Button(this);
        statusActionBtn.setAllCaps(false);
        ToolUi.text(statusActionBtn, ToolUi.onAccentColor(accentColor), 14f);
        statusActionBtn.setBackground(ToolUi.ripple(this, accentColor, dp(10), Color.TRANSPARENT, 0));
        statusActionBtn.setPadding(dp(20), dp(8), dp(20), dp(8));
        ToolUi.touch(statusActionBtn, dp(48));
        statusCard.addView(statusActionBtn, new LinearLayout.LayoutParams(-2, dp(48)));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        cardLp.setMargins(dp(24), dp(24), dp(24), dp(24));
        root.addView(statusCard, cardLp);

        // 顶部悬浮栏
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#B3000000"));
        topBar.setPadding(dp(12), dp(8), dp(12), dp(8));

        Button btnBack = hudButton("返回");
        btnBack.setContentDescription("返回工具列表");
        btnBack.setOnClickListener(v -> finish());
        topBar.addView(btnBack, marginParams(-2, dp(40), 0, 0, dp(10), 0));

        LinearLayout titleColumn = new LinearLayout(this);
        titleColumn.setOrientation(LinearLayout.VERTICAL);

        deviceTitleView = new TextView(this);
        ToolUi.text(deviceTitleView, Color.WHITE, 15f);
        deviceTitleView.setSingleLine(true);
        deviceTitleView.setText("USB 采集卡显示屏");
        titleColumn.addView(deviceTitleView);

        streamBadgeView = new TextView(this);
        ToolUi.text(streamBadgeView, Color.parseColor("#94A3B8"), 12f);
        streamBadgeView.setSingleLine(true);
        streamBadgeView.setText("未连接");
        titleColumn.addView(streamBadgeView);

        topBar.addView(titleColumn, new LinearLayout.LayoutParams(0, -2, 1f));

        Button btnRefresh = hudButton("重连");
        btnRefresh.setOnClickListener(v -> {
            scheduleHudAutoHide();
            if (usbHostSupported) {
                scanAndConnect(true);
            }
        });
        topBar.addView(btnRefresh, marginParams(-2, dp(40), dp(8), 0, 0, 0));

        root.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // 底部悬浮控制条（水平可滚，适配各种横屏宽度）
        bottomBarScroll = new HorizontalScrollView(this);
        bottomBarScroll.setHorizontalScrollBarEnabled(false);
        bottomBarScroll.setFillViewport(true);
        bottomBarScroll.setBackgroundColor(Color.parseColor("#B3000000"));

        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow.setGravity(Gravity.CENTER);
        bottomRow.setPadding(dp(12), dp(8), dp(12), dp(8));

        btnMode = hudButton("分辨率");
        btnMode.setOnClickListener(v -> {
            scheduleHudAutoHide();
            showModePickerDialog();
        });
        bottomRow.addView(btnMode, chipParams());

        btnAspect = hudButton("比例: 自适应");
        btnAspect.setOnClickListener(v -> {
            scheduleHudAutoHide();
            scaleMode = scaleMode.next();
            btnAspect.setText("比例: " + scaleMode.label);
            applyPreviewTransform();
        });
        bottomRow.addView(btnAspect, chipParams());

        Button btnZoomOut = hudButton("−");
        btnZoomOut.setContentDescription("缩小画面");
        btnZoomOut.setOnClickListener(v -> {
            scheduleHudAutoHide();
            setZoomFactor(zoomFactor - ZOOM_STEP);
        });
        bottomRow.addView(btnZoomOut, chipParams());

        btnZoomLabel = hudButton("1.0x");
        btnZoomLabel.setContentDescription("重置缩放");
        btnZoomLabel.setOnClickListener(v -> {
            scheduleHudAutoHide();
            setZoomFactor(1.0f);
        });
        bottomRow.addView(btnZoomLabel, chipParams());

        Button btnZoomIn = hudButton("+");
        btnZoomIn.setContentDescription("放大画面");
        btnZoomIn.setOnClickListener(v -> {
            scheduleHudAutoHide();
            setZoomFactor(zoomFactor + ZOOM_STEP);
        });
        bottomRow.addView(btnZoomIn, chipParams());

        btnRotate = hudButton("旋转 0°");
        btnRotate.setOnClickListener(v -> {
            scheduleHudAutoHide();
            rotationDegrees = (rotationDegrees + 90) % 360;
            btnRotate.setText("旋转 " + rotationDegrees + "°");
            applyPreviewTransform();
        });
        bottomRow.addView(btnRotate, chipParams());

        btnMirror = hudButton("镜像: 关");
        btnMirror.setOnClickListener(v -> {
            scheduleHudAutoHide();
            mirrored = !mirrored;
            btnMirror.setText(mirrored ? "镜像: 开" : "镜像: 关");
            applyPreviewTransform();
        });
        bottomRow.addView(btnMirror, chipParams());

        btnAudio = hudButton("声音: 开");
        btnAudio.setOnClickListener(v -> {
            scheduleHudAutoHide();
            toggleAudioMute();
        });
        bottomRow.addView(btnAudio, chipParams());

        btnShot = hudButton("截屏");
        btnShot.setOnClickListener(v -> {
            scheduleHudAutoHide();
            captureScreenshot();
        });
        bottomRow.addView(btnShot, chipParams());

        bottomBarScroll.addView(bottomRow, new FrameLayout.LayoutParams(-2, -2));
        root.addView(bottomBarScroll, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets safe = WindowInsetsHelper.edgeInsetsIgnoringVisibility(insets);
            topBar.setPadding(dp(12) + safe.left, dp(8) + safe.top, dp(12) + safe.right, dp(8));
            bottomBarScroll.setPadding(safe.left, 0, safe.right, safe.bottom);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) statusCard.getLayoutParams();
            if (lp != null) {
                int baseMargin = dp(24);
                int leftMargin = baseMargin + safe.left;
                int topMargin = baseMargin + safe.top;
                int rightMargin = baseMargin + safe.right;
                int bottomMargin = baseMargin + safe.bottom;
                if (lp.leftMargin != leftMargin
                        || lp.topMargin != topMargin
                        || lp.rightMargin != rightMargin
                        || lp.bottomMargin != bottomMargin) {
                    lp.setMargins(leftMargin, topMargin, rightMargin, bottomMargin);
                    statusCard.setLayoutParams(lp);
                }
            }
            return insets;
        });

        setContentView(root);
        applyImmersiveMode();
        root.requestApplyInsets();
    }

    private void setupGestures() {
        scaleGestureDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                setZoomFactor(zoomFactor * detector.getScaleFactor());
                return true;
            }
        });
        tapGestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (streaming) {
                    setHudVisible(!hudVisible);
                    if (hudVisible) {
                        scheduleHudAutoHide();
                    }
                }
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (streaming) {
                    setZoomFactor(zoomFactor > 1.05f ? 1.0f : 2.0f);
                }
                return true;
            }
        });
        previewView.setOnTouchListener((v, event) -> {
            scaleGestureDetector.onTouchEvent(event);
            tapGestureDetector.onTouchEvent(event);
            return true;
        });
    }

    /* ---------------- USB / UVC 流程 ---------------- */

    private void scanAndConnect(boolean userInitiated) {
        if (!usbHostSupported || usbHelper == null) return;
        List<UsbDevice> devices = usbHelper.findUvcDevices();
        if (devices.isEmpty()) {
            currentDevice = null;
            pendingPermissionDevice = null;
            stopAllStreamsSync();
            deviceTitleView.setText("USB 采集卡显示屏");
            streamBadgeView.setText("未检测到采集卡");
            showStatusCard(
                    "未检测到 USB 采集卡",
                    "请检查 OTG 转接头与 HDMI-to-USB 采集卡是否插紧，部分手机需在系统设置中开启 OTG 供电。",
                    "重新扫描",
                    v -> scanAndConnect(true));
            if (userInitiated) {
                Toast.makeText(this, "未发现 UVC 视频采集设备", Toast.LENGTH_SHORT).show();
            }
            return;
        }

        UsbDevice target = devices.get(0);
        currentDevice = target;
        deviceTitleView.setText(UvcUsbHelper.describeDevice(target));

        if (usbHelper.hasPermission(target)) {
            pendingPermissionDevice = null;
            if (surfaceAvailable && previewSurface != null) {
                openCameraAsync(target);
            } else {
                showStatusCard("正在准备显示画面…", UvcUsbHelper.describeDevice(target), "重试", v -> scanAndConnect(true));
            }
        } else {
            if (userInitiated || !UvcUsbHelper.sameDevice(pendingPermissionDevice, target)) {
                pendingPermissionDevice = target;
                showStatusCard(
                        "需要 USB 设备访问权限",
                        "已发现 " + UvcUsbHelper.describeDevice(target) + "，请在系统弹窗中允许访问以启动画面预览。",
                        "申请 USB 权限",
                        v -> {
                            pendingPermissionDevice = target;
                            usbHelper.requestPermission(target);
                        });
                usbHelper.requestPermission(target);
            }
        }
    }

    private void handleDeviceAttached(UsbDevice device) {
        if (!usbHostSupported || usbHelper == null) return;
        if (streaming && UvcUsbHelper.sameDevice(currentDevice, device)) {
            return;
        }
        currentDevice = device;
        deviceTitleView.setText(UvcUsbHelper.describeDevice(device));
        if (usbHelper.hasPermission(device)) {
            if (surfaceAvailable && previewSurface != null) {
                openCameraAsync(device);
            }
        } else {
            pendingPermissionDevice = device;
            showStatusCard(
                    "已检测到新采集卡",
                    "请允许访问 " + UvcUsbHelper.describeDevice(device) + "。",
                    "申请 USB 权限",
                    v -> usbHelper.requestPermission(device));
            usbHelper.requestPermission(device);
        }
    }

    private void handleDeviceDetached(UsbDevice device) {
        boolean isCurrent = UvcUsbHelper.sameDevice(currentDevice, device)
                || UvcUsbHelper.sameDevice(pendingPermissionDevice, device);
        if (!isCurrent) return;

        currentDevice = null;
        pendingPermissionDevice = null;
        stopAllStreamsSync();
        deviceTitleView.setText("USB 采集卡显示屏");
        streamBadgeView.setText("设备已断开");
        setHudVisible(true);
        showStatusCard(
                "采集卡已拔出",
                "已安全停止视频与音频并释放 USB 连接。重新插入采集卡后将自动恢复。",
                "重新扫描",
                v -> scanAndConnect(true));
    }

    private void handlePermissionGranted(UsbDevice device) {
        pendingPermissionDevice = null;
        currentDevice = device;
        deviceTitleView.setText(UvcUsbHelper.describeDevice(device));
        if (surfaceAvailable && previewSurface != null) {
            openCameraAsync(device);
        }
    }

    private void handlePermissionDenied(UsbDevice device) {
        pendingPermissionDevice = null;
        stopAllStreamsSync();
        streamBadgeView.setText("USB 权限被拒绝");
        setHudVisible(true);
        showStatusCard(
                "未获得 USB 权限",
                "已拒绝访问 " + UvcUsbHelper.describeDevice(device) + "，无法读取采集卡画面。",
                "重新申请权限",
                v -> {
                    pendingPermissionDevice = device;
                    usbHelper.requestPermission(device);
                });
    }

    private void openCameraAsync(UsbDevice device) {
        if (usbHelper == null || device == null || !activityStarted) return;
        Surface surface = previewSurface;
        if (surface == null || !surface.isValid()) return;
        if (cameraExecutor.isShutdown()) return;

        final int gen = ++sessionGen;
        showStatusCard("正在启动 UVC 视频流…", "正在协商 1080p MJPEG（不支持时自动降级 720p / YUYV）", "重连", v -> scanAndConnect(true));

        try {
            cameraExecutor.execute(() -> {
                stopCameraAndUsbLocked();
                if (gen != sessionGen || !activityStarted || !surface.isValid()) {
                    return;
                }
                UsbDeviceConnection conn = usbHelper.openConnection(device);
                if (conn == null) {
                    mainHandler.post(() -> {
                        if (gen == sessionGen && activityStarted && !isFinishing() && !isDestroyed()) {
                            showOpenError("无法打开 USB 设备连接，请重新插拔采集卡。");
                        }
                    });
                    return;
                }
                if (gen != sessionGen || !activityStarted || !surface.isValid()) {
                    usbHelper.closeConnection();
                    return;
                }
                int fd = conn.getFileDescriptor();
                UvcUsbHelper.UsbPath path = UvcUsbHelper.parseUsbPath(device.getDeviceName());
                try {
                    // Lazy instantiation: native UVCCamera libraries load only here after permission.
                    if (cameraBridge == null) {
                        cameraBridge = new UvcCameraBridge();
                    }
                    UvcCameraBridge.OpenResult res = cameraBridge.openAndStart(
                            device.getVendorId(),
                            device.getProductId(),
                            fd,
                            path.busNum,
                            path.devNum,
                            path.usbfs,
                            surface,
                            preferredMode);
                    if (gen != sessionGen || !activityStarted) {
                        stopCameraAndUsbLocked();
                        return;
                    }
                    activeMode = res.activeMode;
                    supportedSizesJson = res.supportedSizesJson;
                    streaming = true;
                    mainHandler.post(() -> {
                        if (gen == sessionGen && activityStarted && !isFinishing() && !isDestroyed()) {
                            onStreamStarted(device, res.activeMode);
                        }
                    });
                } catch (Throwable err) {
                    stopCameraAndUsbLocked();
                    String msg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                    mainHandler.post(() -> {
                        if (gen == sessionGen && activityStarted && !isFinishing() && !isDestroyed()) {
                            showOpenError("启动预览失败：" + msg);
                        }
                    });
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Activity is shutting down.
        }
    }

    private void onStreamStarted(UsbDevice device, UvcModeNegotiator.VideoMode mode) {
        if (!activityStarted || isFinishing() || isDestroyed()) {
            return;
        }
        statusCard.setVisibility(View.GONE);
        setControlsEnabled(true);
        deviceTitleView.setText(UvcUsbHelper.describeDevice(device));
        btnMode.setText(mode.shortBadge());
        applyPreviewTransform();
        startAudioIfPermitted();
        updateBadges();
        scheduleHudAutoHide();
    }

    private void showOpenError(String message) {
        streaming = false;
        audioPassthrough.stop();
        streamBadgeView.setText("启动失败");
        setHudVisible(true);
        showStatusCard("无法开启画面", message, "重试连接", v -> scanAndConnect(true));
    }

    private boolean stopAllStreamsSync() {
        streaming = false;
        sessionGen++;
        if (audioPassthrough != null) {
            audioPassthrough.stop();
        }
        boolean completed = true;
        if (cameraExecutor.isShutdown()) {
            stopCameraAndUsbLocked();
        } else {
            try {
                Future<?> f = cameraExecutor.submit(this::stopCameraAndUsbLocked);
                f.get(1500, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ex) {
                stopCameraAndUsbLocked();
            } catch (Exception ex) {
                completed = false;
            }
        }
        activeMode = null;
        return completed;
    }

    private void stopCameraAndUsbLocked() {
        if (cameraBridge != null) {
            try {
                cameraBridge.close();
            } catch (Throwable ignored) {
            }
        }
        if (usbHelper != null) {
            usbHelper.closeConnection();
        }
    }

    /* ---------------- 音频透传 ---------------- */

    private boolean hasRecordAudioPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void startAudioIfPermitted() {
        if (audioPassthrough.isMuted()) {
            audioStatusText = "已静音";
            updateAudioButton();
            return;
        }
        if (!hasRecordAudioPermission()) {
            audioStatusText = "点声音授权";
            updateAudioButton();
            return;
        }
        audioPassthrough.start();
        updateAudioButton();
    }

    private void toggleAudioMute() {
        if (!hasRecordAudioPermission()) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            return;
        }
        if (audioPassthrough.isMuted()) {
            audioPassthrough.setMuted(false);
            if (streaming && !audioPassthrough.isStreaming()) {
                audioPassthrough.start();
            }
            onAudioStateChanged(audioPassthrough.getState(), audioPassthrough.getActiveFormat());
        } else {
            audioPassthrough.setMuted(true);
            audioStatusText = "已静音";
            updateAudioButton();
            updateBadges();
        }
    }

    private void onAudioStateChanged(UacAudioPassthrough.State state, UacAudioPassthrough.PcmFormat activeFormat) {
        if (audioPassthrough.isMuted()) {
            audioStatusText = "已静音";
        } else {
            switch (state) {
                case STREAMING:
                    if (activeFormat != null) {
                        String rateLabel = (activeFormat.sampleRate % 1000 == 0)
                                ? (activeFormat.sampleRate / 1000) + "kHz"
                                : String.format(Locale.US, "%.1fkHz", activeFormat.sampleRate / 1000.0);
                        String chLabel = activeFormat.channelCount == 2 ? "立体声" : "单声道";
                        audioStatusText = "音频 " + rateLabel + " " + chLabel;
                    } else {
                        audioStatusText = "音频透传中";
                    }
                    break;
                case PERMISSION_DENIED:
                    audioStatusText = "需录音权限";
                    break;
                case WAITING_FOR_USB_AUDIO:
                    audioStatusText = "无 USB 音频";
                    break;
                default:
                    audioStatusText = "";
                    break;
            }
        }
        updateAudioButton();
        updateBadges();
    }

    private void updateAudioButton() {
        if (btnAudio == null) return;
        btnAudio.setText(audioPassthrough.isMuted() ? "声音: 静音" : "声音: 开");
    }

    /* ---------------- 分辨率切换 / 缩放旋转镜像 / 截屏 ---------------- */

    private void showModePickerDialog() {
        if (!streaming || cameraBridge == null) {
            Toast.makeText(this, "请先连接 USB 采集卡", Toast.LENGTH_SHORT).show();
            return;
        }
        List<UvcModeNegotiator.VideoMode> modes = UvcModeNegotiator.buildSelectableModes(supportedSizesJson);
        String[] labels = new String[modes.size()];
        int checked = -1;
        for (int i = 0; i < modes.size(); i++) {
            UvcModeNegotiator.VideoMode m = modes.get(i);
            labels[i] = m.label();
            if (m.equals(activeMode)) {
                checked = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("选择分辨率与帧率")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    switchVideoMode(modes.get(which));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void switchVideoMode(UvcModeNegotiator.VideoMode target) {
        Surface surface = previewSurface;
        if (surface == null || !surface.isValid() || cameraBridge == null || cameraExecutor.isShutdown()) return;
        final int gen = sessionGen;
        preferredMode = target;
        try {
            cameraExecutor.execute(() -> {
                if (gen != sessionGen || !activityStarted || !surface.isValid()) return;
                try {
                    UvcModeNegotiator.VideoMode actual = cameraBridge.switchMode(target, surface);
                    if (gen != sessionGen || !activityStarted) {
                        stopCameraAndUsbLocked();
                        return;
                    }
                    activeMode = actual;
                    streaming = true;
                    mainHandler.post(() -> {
                        if (gen != sessionGen || !activityStarted || isFinishing() || isDestroyed()) return;
                        btnMode.setText(actual.shortBadge());
                        applyPreviewTransform();
                        updateBadges();
                        if (!actual.equals(target)) {
                            Toast.makeText(this, "采集卡不支持所选模式，已自动降级为 " + actual.shortBadge(), Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (Throwable err) {
                    streaming = false;
                    activeMode = null;
                    String msg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                    mainHandler.post(() -> {
                        if (gen != sessionGen || !activityStarted || isFinishing() || isDestroyed()) return;
                        if (audioPassthrough != null) {
                            audioPassthrough.stop();
                        }
                        streamBadgeView.setText("切换模式失败");
                        setHudVisible(true);
                        showStatusCard("无法切换分辨率/帧率", msg, "重试连接", v -> scanAndConnect(true));
                        Toast.makeText(this, "切换模式失败：" + msg, Toast.LENGTH_SHORT).show();
                    });
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void setZoomFactor(float value) {
        zoomFactor = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, value));
        if (btnZoomLabel != null) {
            btnZoomLabel.setText(String.format(Locale.US, "%.2fx", zoomFactor).replace(".00x", ".0x"));
        }
        applyPreviewTransform();
    }

    private void applyPreviewTransform() {
        if (previewView == null) return;
        int viewW = previewView.getWidth();
        int viewH = previewView.getHeight();
        if (viewW <= 0 || viewH <= 0) return;

        int srcW = activeMode != null ? activeMode.width : 1920;
        int srcH = activeMode != null ? activeMode.height : 1080;
        float contentAspect = (scaleMode == ScaleMode.RATIO_16_9)
                ? (16f / 9f)
                : ((float) srcW / (float) srcH);

        boolean quarterTurn = (rotationDegrees % 180) != 0;
        float effAspect = quarterTurn ? (1f / contentAspect) : contentAspect;
        float viewAspect = (float) viewW / (float) viewH;

        float scaleX = 1f;
        float scaleY = 1f;
        if (scaleMode == ScaleMode.FILL) {
            if (effAspect > viewAspect) {
                scaleX = effAspect / viewAspect;
            } else {
                scaleY = viewAspect / effAspect;
            }
        } else {
            if (effAspect > viewAspect) {
                scaleY = viewAspect / effAspect;
            } else {
                scaleX = effAspect / viewAspect;
            }
        }

        float cx = viewW / 2f;
        float cy = viewH / 2f;
        Matrix matrix = new Matrix();
        if (quarterTurn) {
            // Compensate for TextureView's non-square buffer after rotating 90/270 deg:
            // rotated X axis carries viewH and rotated Y axis carries viewW.
            float postScaleX = scaleX * zoomFactor * (mirrored ? -1f : 1f);
            float postScaleY = scaleY * zoomFactor;
            matrix.postRotate(rotationDegrees, cx, cy);
            matrix.postScale((float) viewW / viewH * postScaleX, (float) viewH / viewW * postScaleY, cx, cy);
        } else {
            float postScaleX = scaleX * zoomFactor * (mirrored ? -1f : 1f);
            float postScaleY = scaleY * zoomFactor;
            matrix.postRotate(rotationDegrees, cx, cy);
            matrix.postScale(postScaleX, postScaleY, cx, cy);
        }
        previewView.setTransform(matrix);
    }

    private void captureScreenshot() {
        if (!streaming || previewView == null || !previewView.isAvailable()) {
            Toast.makeText(this, "当前没有可截取的画面", Toast.LENGTH_SHORT).show();
            return;
        }
        Bitmap raw = previewView.getBitmap();
        if (raw == null) {
            Toast.makeText(this, "截屏失败：画面缓冲区不可用", Toast.LENGTH_SHORT).show();
            return;
        }
        int rot = rotationDegrees;
        boolean flip = mirrored;
        ioExecutor.execute(() -> {
            Bitmap finalBmp = raw;
            try {
                if (rot != 0 || flip) {
                    Matrix m = new Matrix();
                    if (rot != 0) m.postRotate(rot);
                    if (flip) m.postScale(-1f, 1f);
                    finalBmp = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
                }
                String savedPath = savePngToGallery(finalBmp);
                mainHandler.post(() -> Toast.makeText(this, "已保存截屏：" + savedPath, Toast.LENGTH_SHORT).show());
            } catch (IOException ex) {
                mainHandler.post(() -> Toast.makeText(this, "保存截屏失败：" + ex.getMessage(), Toast.LENGTH_SHORT).show());
            } finally {
                if (finalBmp != raw) {
                    finalBmp.recycle();
                }
                raw.recycle();
            }
        });
    }

    private String savePngToGallery(Bitmap bitmap) throws IOException {
        String name = "PocketKit_UVC_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                + ".png";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PocketKit");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            ContentResolver resolver = getContentResolver();
            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("无法创建相册条目");
            }
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null || !bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw new IOException("PNG 编码写入失败");
                }
            } catch (IOException ex) {
                resolver.delete(uri, null, null);
                throw ex;
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return "Pictures/PocketKit/" + name;
        }
        boolean canWritePublic = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        File baseDir = canWritePublic
                ? Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                : getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (baseDir == null) {
            throw new IOException("外部存储不可用");
        }
        File dir = new File(baseDir, "PocketKit");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建目录 " + dir.getAbsolutePath());
        }
        File file = new File(dir, name);
        try (OutputStream out = new FileOutputStream(file)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IOException("PNG 编码写入失败");
            }
        }
        MediaScannerConnection.scanFile(
                getApplicationContext(),
                new String[]{file.getAbsolutePath()},
                new String[]{"image/png"},
                null);
        return canWritePublic ? ("Pictures/PocketKit/" + name) : file.getAbsolutePath();
    }

    /* ---------------- HUD & 辅助方法 ---------------- */

    private void showStatusCard(String title, String detail, String actionText, View.OnClickListener action) {
        statusTitleView.setText(title);
        statusDetailView.setText(detail);
        statusActionBtn.setText(actionText);
        statusActionBtn.setOnClickListener(action);
        statusCard.setVisibility(View.VISIBLE);
    }

    private void setControlsEnabled(boolean enabled) {
        if (btnMode != null) btnMode.setEnabled(enabled);
        if (btnAspect != null) btnAspect.setEnabled(enabled);
        if (btnZoomLabel != null) btnZoomLabel.setEnabled(enabled);
        if (btnRotate != null) btnRotate.setEnabled(enabled);
        if (btnMirror != null) btnMirror.setEnabled(enabled);
        if (btnAudio != null) btnAudio.setEnabled(enabled);
        if (btnShot != null) btnShot.setEnabled(enabled);
    }

    private void setHudVisible(boolean visible) {
        hudVisible = visible;
        int vis = visible ? View.VISIBLE : View.GONE;
        if (topBar != null) topBar.setVisibility(vis);
        if (bottomBarScroll != null) bottomBarScroll.setVisibility(vis);
    }

    private void scheduleHudAutoHide() {
        mainHandler.removeCallbacks(hideHudTask);
        if (streaming) {
            mainHandler.postDelayed(hideHudTask, HUD_AUTO_HIDE_MS);
        }
    }

    private void updateBadges() {
        if (streamBadgeView == null) return;
        if (activeMode == null) {
            streamBadgeView.setText(usbHostSupported ? "未连接" : "无 USB Host 支持");
            return;
        }
        StringBuilder sb = new StringBuilder(activeMode.label());
        if (audioStatusText != null && !audioStatusText.isEmpty()) {
            sb.append("  ·  ").append(audioStatusText);
        }
        streamBadgeView.setText(sb.toString());
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                WindowInsetsHelper.applySystemBarAppearance(controller, false);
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

    private Button hudButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, Color.WHITE, 13f);
        b.setPadding(dp(12), dp(4), dp(12), dp(4));
        b.setMinWidth(dp(48));
        b.setMinHeight(dp(48));
        b.setBackground(ToolUi.ripple(this, Color.parseColor("#33FFFFFF"), dp(10), Color.parseColor("#4DFFFFFF"), dp(1)));
        return b;
    }

    private LinearLayout.LayoutParams chipParams() {
        return marginParams(-2, dp(40), dp(4), 0, dp(4), 0);
    }

    private LinearLayout.LayoutParams marginParams(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private int dp(float v) {
        return ToolUi.dp(this, v);
    }
}
