package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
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

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import cn.xianhua.pocketkit.media.GallerySaver;
import cn.xianhua.pocketkit.uvc.UacAudioPassthrough;
import cn.xianhua.pocketkit.uvc.UvcCaptureController;
import cn.xianhua.pocketkit.uvc.UvcVideoMode;
import cn.xianhua.pocketkit.uvc.ViewportTransform;

/**
 * 便携显示屏（UVC 监视器 + 声音透传）：横屏沉浸全屏 {@link TextureView}、
 * {@link Matrix} 画面变换、自动隐藏悬浮控制条与一键相册截屏。
 */
public final class UvcMonitorActivity extends Activity implements UvcCaptureController.Listener {

    public static final String TOOL_ID = "D04";
    public static final long HUD_AUTO_HIDE_MS = 4000L;

    public static boolean supports(String id) {
        return TOOL_ID.equals(id);
    }

    public static String limitation(String id) {
        return TOOL_ID.equals(id)
                ? "需要支持 USB OTG 的手机与 UVC/UAC 视频采集卡；无音频设备时自动静默降级。"
                : "";
    }

    private static final int HUD_BG_COLOR = 0xE6000000;
    private static final int BTN_IDLE_BG = 0x33FFFFFF;
    private static final int BTN_ACTIVE_BG = 0xFF2264DC;
    private static final int BTN_STROKE = 0x55FFFFFF;

    private final Handler hudHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService screenshotExecutor = Executors.newSingleThreadExecutor();
    private final List<UvcVideoMode> modes = UvcVideoMode.DEFAULTS;

    private FrameLayout root;
    private TextureView textureView;
    private TextView statusBanner;
    private FrameLayout hudContainer;
    private Button btnMode;
    private Button btnScale;
    private Button btnRotate;
    private Button btnMirrorH;
    private Button btnMirrorV;
    private Button btnMute;
    private Button btnScreenshot;

    private Surface videoSurface;
    private UvcCaptureController captureController;
    private UacAudioPassthrough audioPassthrough;

    private int modeIndex = 1; // 1920x1080 @ 30fps
    private int videoWidth = 1920;
    private int videoHeight = 1080;
    private ViewportTransform.State transformState = ViewportTransform.State.initial();
    private boolean hudVisible = false;
    private volatile boolean captureInFlight = false;

    private final Runnable hideHudRunnable = () -> setHudVisible(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        captureController = new UvcCaptureController(this, this);
        audioPassthrough = new UacAudioPassthrough(this);

        buildUi();

        setContentView(root);
        // 必须在 setContentView 创建 DecorView 之后再获取 WindowInsetsController，并在最后请求应用边距
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            applyLegacyImmersiveFlags();
        }
        root.requestApplyInsets();

        refreshControlLabels();
    }

    @SuppressWarnings("deprecation")
    private void applyLegacyImmersiveFlags() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        textureView = new TextureView(this);
        textureView.setSurfaceTextureListener(surfaceTextureListener);
        textureView.setOnClickListener(v -> toggleHud());
        root.addView(textureView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        statusBanner = new TextView(this);
        ToolUi.text(statusBanner, Color.WHITE, 14f);
        statusBanner.setGravity(Gravity.CENTER);
        statusBanner.setPadding(dp(16), dp(10), dp(16), dp(10));
        statusBanner.setBackground(ToolUi.fill(HUD_BG_COLOR, dp(12), BTN_STROKE, dp(1)));
        statusBanner.setText("正在检测 USB 采集卡（点击画面显示控制栏）");
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        statusLp.setMargins(dp(24), dp(16), dp(24), dp(16));
        root.addView(statusBanner, statusLp);

        hudContainer = new FrameLayout(this);
        hudContainer.setBackground(ToolUi.fill(HUD_BG_COLOR, dp(16), BTN_STROKE, dp(1)));
        hudContainer.setPadding(dp(10), dp(8), dp(10), dp(8));
        hudContainer.setVisibility(View.GONE);
        hudContainer.setClickable(true);
        hudContainer.setOnClickListener(v -> resetHudAutoHideTimer());

        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.setHorizontalScrollBarEnabled(false);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        Button btnBack = createHudButton("返回", v -> finish());
        btnMode = createHudButton("1080p@30", v -> cycleVideoMode());
        btnScale = createHudButton("自适应", v -> cycleScaleMode());
        btnRotate = createHudButton("旋转 0°", v -> cycleRotation());
        btnMirrorH = createHudButton("水平镜像", v -> toggleMirrorHorizontal());
        btnMirrorV = createHudButton("垂直镜像", v -> toggleMirrorVertical());
        btnMute = createHudButton("声音开", v -> toggleMute());
        btnScreenshot = createHudButton("截屏", v -> captureScreenshot());

        addHudButton(bar, btnBack);
        addHudButton(bar, btnMode);
        addHudButton(bar, btnScale);
        addHudButton(bar, btnRotate);
        addHudButton(bar, btnMirrorH);
        addHudButton(bar, btnMirrorV);
        addHudButton(bar, btnMute);
        addHudButton(bar, btnScreenshot);

        scroller.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        hudContainer.addView(scroller, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL));

        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hudLp.setMargins(dp(16), dp(8), dp(16), dp(20));
        root.addView(hudContainer, hudLp);
    }

    private Button createHudButton(String label, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, Color.WHITE, 13f);
        ToolUi.touch(b, dp(48));
        b.setMinWidth(dp(64));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, BTN_IDLE_BG, dp(12), BTN_STROKE, dp(1)));
        b.setOnClickListener(v -> {
            resetHudAutoHideTimer();
            action.onClick(v);
        });
        return b;
    }

    private void addHudButton(LinearLayout bar, Button button) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(48));
        lp.setMargins(dp(4), 0, dp(4), 0);
        bar.addView(button, lp);
    }

    private final TextureView.SurfaceTextureListener surfaceTextureListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
            releaseVideoSurface();
            videoSurface = new Surface(surfaceTexture);
            applyViewportTransform();
            captureController.attachSurface(videoSurface);
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {
            applyViewportTransform();
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
            captureController.detachSurface();
            releaseVideoSurface();
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {
            // No-op: frames render directly onto TextureView.
        }
    };

    /** Exposes the current {@link TextureView} {@link Surface} for UVC stream consumers. */
    public Surface getVideoSurface() {
        return videoSurface;
    }

    /** Exposes the capture controller so an external UVC stream provider can bind to the {@link Surface}. */
    public UvcCaptureController getCaptureController() {
        return captureController;
    }

    private void applyViewportTransform() {
        if (textureView == null) return;
        int viewW = textureView.getWidth();
        int viewH = textureView.getHeight();
        if (viewW <= 0 || viewH <= 0) return;
        Matrix matrix = ViewportTransform.toAndroidMatrix(viewW, viewH, videoWidth, videoHeight, transformState);
        textureView.setTransform(matrix);
        textureView.invalidate();
    }

    private void toggleHud() {
        setHudVisible(!hudVisible);
    }

    private void setHudVisible(boolean visible) {
        hudVisible = visible;
        hudHandler.removeCallbacks(hideHudRunnable);
        if (hudContainer != null) {
            hudContainer.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
        if (visible) {
            hudHandler.postDelayed(hideHudRunnable, HUD_AUTO_HIDE_MS);
        }
    }

    private void resetHudAutoHideTimer() {
        hudHandler.removeCallbacks(hideHudRunnable);
        if (hudVisible) {
            hudHandler.postDelayed(hideHudRunnable, HUD_AUTO_HIDE_MS);
        }
    }

    private void cycleVideoMode() {
        modeIndex = (modeIndex + 1) % modes.size();
        UvcVideoMode mode = modes.get(modeIndex);
        videoWidth = mode.width;
        videoHeight = mode.height;
        captureController.setVideoMode(mode);
        applyViewportTransform();
        refreshControlLabels();
        Toast.makeText(this, "已切换分辨率：" + mode.detailLabel(), Toast.LENGTH_SHORT).show();
    }

    private void cycleScaleMode() {
        transformState = transformState.withNextScaleMode();
        applyViewportTransform();
        refreshControlLabels();
    }

    private void cycleRotation() {
        transformState = transformState.withNextRotation();
        applyViewportTransform();
        refreshControlLabels();
    }

    private void toggleMirrorHorizontal() {
        transformState = transformState.withToggledMirrorHorizontal();
        applyViewportTransform();
        refreshControlLabels();
    }

    private void toggleMirrorVertical() {
        transformState = transformState.withToggledMirrorVertical();
        applyViewportTransform();
        refreshControlLabels();
    }

    private void toggleMute() {
        boolean nextMuted = !audioPassthrough.isMuted();
        audioPassthrough.setMuted(nextMuted);
        refreshControlLabels();
    }

    private void captureScreenshot() {
        if (captureInFlight) {
            return;
        }
        if (textureView == null || !textureView.isAvailable()) {
            Toast.makeText(this, "画面尚未就绪，无法截屏", Toast.LENGTH_SHORT).show();
            return;
        }
        final Bitmap rawBitmap = textureView.getBitmap();
        if (rawBitmap == null) {
            Toast.makeText(this, "无法读取当前视频帧", Toast.LENGTH_SHORT).show();
            return;
        }
        final ViewportTransform.State snapshotState = transformState;
        final int snapshotVideoW = videoWidth;
        final int snapshotVideoH = videoHeight;
        captureInFlight = true;
        screenshotExecutor.execute(() -> {
            Bitmap transformed = null;
            try {
                transformed = ViewportTransform.applyToBitmap(rawBitmap, snapshotVideoW, snapshotVideoH, snapshotState);
                GallerySaver.SaveResult result = GallerySaver.savePng(this, transformed, "PocketKit_UVC");
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, "截图已保存：" + result.displayPath, Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception ex) {
                final String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, "截屏失败：" + msg, Toast.LENGTH_SHORT).show();
                    }
                });
            } finally {
                if (transformed != null && transformed != rawBitmap && !transformed.isRecycled()) {
                    transformed.recycle();
                }
                if (!rawBitmap.isRecycled()) {
                    rawBitmap.recycle();
                }
                captureInFlight = false;
            }
        });
    }

    private void refreshControlLabels() {
        UvcVideoMode mode = modes.get(modeIndex);
        btnMode.setText(mode.shortLabel());
        btnScale.setText(transformState.scaleMode.label);
        btnRotate.setText("旋转 " + transformState.rotationDegrees + "°");
        styleToggle(btnMirrorH, transformState.mirrorHorizontal);
        styleToggle(btnMirrorV, transformState.mirrorVertical);
        boolean muted = audioPassthrough != null && audioPassthrough.isMuted();
        btnMute.setText(muted ? "已静音" : "声音开");
        styleToggle(btnMute, muted);
    }

    private void styleToggle(Button button, boolean active) {
        button.setBackground(ToolUi.ripple(this, active ? BTN_ACTIVE_BG : BTN_IDLE_BG, dp(12), BTN_STROKE, dp(1)));
    }

    @Override
    public void onStatusChanged(String statusText, boolean streaming) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || statusBanner == null) return;
            if (streaming || statusText == null || statusText.trim().isEmpty()) {
                statusBanner.setVisibility(View.GONE);
            } else {
                statusBanner.setText(statusText);
                statusBanner.setVisibility(View.VISIBLE);
            }
        });
    }

    @Override
    public void onVideoSizeChanged(int width, int height) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (width > 0 && height > 0) {
                videoWidth = width;
                videoHeight = height;
                applyViewportTransform();
            }
        });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && Build.VERSION.SDK_INT < 30) {
            applyLegacyImmersiveFlags();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (textureView != null) {
            textureView.post(this::applyViewportTransform);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (captureController != null) {
            captureController.start();
        }
        if (audioPassthrough != null) {
            audioPassthrough.startIfAvailable();
        }
    }

    @Override
    protected void onPause() {
        hudHandler.removeCallbacks(hideHudRunnable);
        if (audioPassthrough != null) {
            audioPassthrough.stop();
        }
        if (captureController != null) {
            captureController.stop();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        hudHandler.removeCallbacks(hideHudRunnable);
        if (audioPassthrough != null) {
            audioPassthrough.stop();
        }
        if (captureController != null) {
            captureController.detachSurface();
            captureController.stop();
        }
        releaseVideoSurface();
        screenshotExecutor.shutdown();
        super.onDestroy();
    }

    private void releaseVideoSurface() {
        Surface s = videoSurface;
        videoSurface = null;
        if (s != null) {
            try { s.release(); } catch (Exception ignored) { }
        }
    }

    private int dp(float value) {
        return ToolUi.dp(this, value);
    }
}
