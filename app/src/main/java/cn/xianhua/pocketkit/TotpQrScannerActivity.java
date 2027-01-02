package cn.xianhua.pocketkit;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.xianhua.pocketkit.vault.TotpConfig;
import cn.xianhua.pocketkit.vault.TotpQrDecoder;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultSessionManager;
import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.OtpAuthUriParser;
import cn.xianhua.pocketkit.vault.totp.TotpSpec;

/**
 * Dedicated offline ZXing live camera QR scanner for TOTP ({@code otpauth://totp/}) enrollment.
 *
 * <p>Uses Android platform {@link Camera} and {@link SurfaceView} with continuous autofocus,
 * single-flight NV21 preview buffer throttling on a single background worker thread,
 * {@link WindowManager.LayoutParams#FLAG_SECURE}, {@link VaultSessionManager} lock coordination,
 * immediate camera release on pause/destroy/match, and zero ML Kit usage.
 */
@SuppressWarnings("deprecation")
public final class TotpQrScannerActivity extends Activity {

    public static final String EXTRA_ISSUER = "totp_issuer";
    public static final String EXTRA_ACCOUNT = "totp_account";
    public static final String EXTRA_FALLBACK_ACTION = "totp_fallback_action";

    public static final String FALLBACK_IMPORT_IMAGE = "import_image";
    public static final String FALLBACK_PASTE_URI = "paste_uri";
    public static final String FALLBACK_MANUAL = "manual_entry";

    private static final int REQUEST_CAMERA_PERMISSION = 4101;
    private static final long INVALID_FEEDBACK_COOLDOWN_MS = 1200L;

    private final ExecutorService decodeWorker = Executors.newSingleThreadExecutor();
    private final TotpQrDecoder qrDecoder = new TotpQrDecoder();
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private final AtomicBoolean decodedOnce = new AtomicBoolean(false);
    private final Object bufferLock = new Object();

    private VaultSessionManager sessionManager;
    private SurfaceView surfaceView;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private LinearLayout blockedPanel;
    private TextView statusBanner;
    private TextView blockedMessage;
    private Button retryCameraBtn;

    private Camera camera;
    private int cameraId = -1;
    private int previewWidth = 0;
    private int previewHeight = 0;
    private byte[] previewBuffer;
    private byte[] workBuffer;
    private volatile boolean cameraActive = false;
    private boolean resumed = false;
    private boolean surfaceReady = false;
    private long lastInvalidFeedbackAtMs = 0L;

    private final VaultSessionManager.SessionListener sessionListener =
            new VaultSessionManager.SessionListener() {
                @Override
                public void onDocumentUpdated(VaultDocument document) {
                    // Scanner persists scanned entries directly into VaultSessionManager and returns status metadata.
                }

                @Override
                public void onVaultLocked(VaultSessionManager.LockReason reason) {
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) {
                            releaseCamera();
                            setResult(RESULT_CANCELED);
                            finish();
                        }
                    });
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        super.onCreate(null);
        sessionManager = VaultSessionManager.forContext(this);

        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(surfaceCallback);
        root.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1));

        ViewfinderOverlay overlay = new ViewfinderOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(0x990B1220);
        topBar.setPadding(dp(12), dp(10), dp(12), dp(10));

        Button backBtn = createActionButton("返回", 0x33FFFFFF, Color.WHITE);
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn, new LinearLayout.LayoutParams(-2, dp(48)));

        TextView titleView = new TextView(this);
        titleView.setText("离线扫描 TOTP 二维码");
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(17);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setPadding(dp(12), 0, dp(8), 0);
        topBar.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));

        root.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(0xCC0B1220);
        bottomBar.setPadding(dp(16), dp(12), dp(16), dp(14));

        statusBanner = new TextView(this);
        statusBanner.setText("将 otpauth://totp/ 二维码对准取景框。相机画面仅在本机离线解码，绝不保存或上传。");
        statusBanner.setTextColor(0xFFE7EEFC);
        statusBanner.setTextSize(14);
        statusBanner.setPadding(0, 0, 0, dp(10));
        bottomBar.addView(statusBanner, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);

        Button importImgBtn = createActionButton("导入二维码图片", 0xFF2264DC, Color.WHITE);
        importImgBtn.setOnClickListener(v -> finishWithFallback(FALLBACK_IMPORT_IMAGE));
        LinearLayout.LayoutParams lpLeft = new LinearLayout.LayoutParams(0, dp(48), 1);
        lpLeft.rightMargin = dp(8);
        quickRow.addView(importImgBtn, lpLeft);

        Button manualBtn = createActionButton("改用手动/链接", 0x33FFFFFF, Color.WHITE);
        manualBtn.setOnClickListener(v -> finishWithFallback(FALLBACK_MANUAL));
        quickRow.addView(manualBtn, new LinearLayout.LayoutParams(0, dp(48), 1));

        bottomBar.addView(quickRow, new LinearLayout.LayoutParams(-1, -2));
        root.addView(bottomBar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        blockedPanel = new LinearLayout(this);
        blockedPanel.setOrientation(LinearLayout.VERTICAL);
        blockedPanel.setGravity(Gravity.CENTER);
        blockedPanel.setBackgroundColor(0xF0101B2B);
        blockedPanel.setPadding(dp(24), dp(24), dp(24), dp(24));
        blockedPanel.setVisibility(View.GONE);

        TextView blockedTitle = new TextView(this);
        blockedTitle.setText("无法使用相机扫码");
        blockedTitle.setTextColor(0xFFE7EEFC);
        blockedTitle.setTextSize(20);
        blockedTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        blockedTitle.setGravity(Gravity.CENTER);
        blockedPanel.addView(blockedTitle, new LinearLayout.LayoutParams(-1, -2));

        blockedMessage = new TextView(this);
        blockedMessage.setTextColor(0xFFA8B8D1);
        blockedMessage.setTextSize(14);
        blockedMessage.setGravity(Gravity.CENTER);
        blockedMessage.setPadding(0, dp(10), 0, dp(18));
        blockedPanel.addView(blockedMessage, new LinearLayout.LayoutParams(-1, -2));

        retryCameraBtn = createActionButton("重试 / 授予相机权限", 0xFF2264DC, Color.WHITE);
        retryCameraBtn.setOnClickListener(v -> onRetryCameraClicked());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-1, dp(48));
        btnLp.bottomMargin = dp(10);
        blockedPanel.addView(retryCameraBtn, btnLp);

        Button fallbackImportBtn = createActionButton("导入二维码图片（相册/截图）", 0xFF1F3B68, Color.WHITE);
        fallbackImportBtn.setOnClickListener(v -> finishWithFallback(FALLBACK_IMPORT_IMAGE));
        LinearLayout.LayoutParams btnLp2 = new LinearLayout.LayoutParams(-1, dp(48));
        btnLp2.bottomMargin = dp(10);
        blockedPanel.addView(fallbackImportBtn, btnLp2);

        Button fallbackUriBtn = createActionButton("粘贴 otpauth:// 链接", 0xFF1B293E, 0xFFE7EEFC);
        fallbackUriBtn.setOnClickListener(v -> finishWithFallback(FALLBACK_PASTE_URI));
        LinearLayout.LayoutParams btnLp3 = new LinearLayout.LayoutParams(-1, dp(48));
        btnLp3.bottomMargin = dp(10);
        blockedPanel.addView(fallbackUriBtn, btnLp3);

        Button fallbackManualBtn = createActionButton("手动输入 Base32 密钥", 0xFF1B293E, 0xFFE7EEFC);
        fallbackManualBtn.setOnClickListener(v -> finishWithFallback(FALLBACK_MANUAL));
        blockedPanel.addView(fallbackManualBtn, new LinearLayout.LayoutParams(-1, dp(48)));

        root.addView(blockedPanel, new FrameLayout.LayoutParams(-1, -1));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets edge = WindowInsetsHelper.edgeInsets(insets, true);
            topBar.setPadding(dp(12) + edge.left, dp(10) + edge.top, dp(12) + edge.right, dp(10));
            bottomBar.setPadding(dp(16) + edge.left, dp(12), dp(16) + edge.right, dp(14) + edge.bottom);
            blockedPanel.setPadding(dp(24) + edge.left, dp(24) + edge.top, dp(24) + edge.right, dp(24) + edge.bottom);
            return insets;
        });

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), false);
        }
        root.requestApplyInsets();
    }

    @Override
    protected void onStart() {
        super.onStart();
        sessionManager.addListener(sessionListener);
        sessionManager.onForegroundActivityStarted(this);
        if (!sessionManager.isUnlocked()) {
            setResult(RESULT_CANCELED);
            finish();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (surfaceReady && !decodedOnce.get()) {
            startCamera(surfaceView.getHolder());
        } else {
            refreshBlockedState();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        releaseCamera();
        super.onPause();
    }

    @Override
    protected void onStop() {
        sessionManager.removeListener(sessionListener);
        sessionManager.onForegroundActivityStopped(this, isChangingConfigurations());
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (sessionManager != null) {
            sessionManager.endExternalFlow(this);
            sessionManager.removeListener(sessionListener);
        }
        releaseCamera();
        decodeWorker.shutdownNow();
        zeroBuffers();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CAMERA_PERMISSION) {
            if (sessionManager != null) {
                sessionManager.endExternalFlow(this);
                sessionManager.checkTimeoutOnForeground();
                if (!sessionManager.isUnlocked()) {
                    releaseCamera();
                    setResult(RESULT_CANCELED);
                    finish();
                    return;
                }
            }
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                hideBlocked();
                if (resumed && surfaceReady) {
                    startCamera(surfaceView.getHolder());
                }
            } else {
                showBlocked("未授予相机权限。您可以点击下方重试，或直接改用图片导入、粘贴 otpauth:// 链接或手动输入密钥。", true);
            }
        }
    }

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            surfaceReady = true;
            if (resumed && !decodedOnce.get()) {
                startCamera(holder);
            }
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (!resumed || decodedOnce.get()) {
                return;
            }
            if (camera != null) {
                restartPreviewIfPossible(holder);
            } else {
                startCamera(holder);
            }
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            surfaceReady = false;
            releaseCamera();
        }
    };

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void onRetryCameraClicked() {
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            showBlocked("当前设备未检测到可用摄像头，请改用导入二维码图片、粘贴链接或手动输入密钥。", false);
            return;
        }
        if (!hasCameraPermission()) {
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("需要相机权限")
                    .setMessage("仅用于实时离线扫描两步验证二维码。相机画面全程留在本机内存中处理，绝不会保存照片或上传网络。")
                    .setPositiveButton("继续授权", (d, w) -> {
                        if (sessionManager != null) {
                            sessionManager.beginExternalFlow(this);
                        }
                        try {
                            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA_PERMISSION);
                        } catch (RuntimeException ex) {
                            if (sessionManager != null) {
                                sessionManager.endExternalFlow(this);
                            }
                            showBlocked("无法发起相机权限请求，请重试或改用图片导入、粘贴链接或手动输入密钥。", true);
                        }
                    })
                    .setNegativeButton("暂不授权", null)
                    .create();
            if (dialog.getWindow() != null) {
                dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
            dialog.show();
            return;
        }
        hideBlocked();
        if (surfaceReady) {
            startCamera(surfaceView.getHolder());
        }
    }

    private void refreshBlockedState() {
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            showBlocked("当前设备没有可用的摄像头硬件，请使用下方的图片导入、链接粘贴或手动输入方式添加账号。", false);
        } else if (!hasCameraPermission()) {
            showBlocked("尚未授予相机权限。相机画面仅在本机离线解码，绝不保存或上传。您也可以直接使用下方替代方式添加账号。", true);
        }
    }

    private void startCamera(SurfaceHolder holder) {
        if (!resumed || !surfaceReady || decodedOnce.get()) {
            return;
        }
        if (camera != null) {
            hideBlocked();
            return;
        }
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            showBlocked("当前设备没有可用的摄像头硬件，请使用下方的图片导入、链接粘贴或手动输入方式添加账号。", false);
            return;
        }
        if (!hasCameraPermission()) {
            showBlocked("尚未授予相机权限。相机画面仅在本机离线解码，绝不保存或上传。", true);
            return;
        }
        int id = findPreferredCameraId();
        if (id < 0) {
            showBlocked("未找到可用的后置摄像头，请改用图片导入、粘贴链接或手动输入密钥。", false);
            return;
        }

        Camera cam;
        try {
            cam = Camera.open(id);
        } catch (RuntimeException ex) {
            showBlocked("相机被其他应用占用或无法打开，请关闭其他相机应用后重试，或改用下方方式添加账号。", true);
            return;
        }

        try {
            Camera.Parameters params = cam.getParameters();
            Camera.Size best = choosePreviewSize(params.getSupportedPreviewSizes());
            if (best != null) {
                params.setPreviewSize(best.width, best.height);
            }
            params.setPreviewFormat(ImageFormat.NV21);
            List<String> focusModes = params.getSupportedFocusModes();
            if (focusModes != null) {
                if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                    params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                }
            }
            cam.setParameters(params);
            Camera.Size activeSize = cam.getParameters().getPreviewSize();
            previewWidth = activeSize.width;
            previewHeight = activeSize.height;

            int bitsPerPixel = ImageFormat.getBitsPerPixel(ImageFormat.NV21);
            int bufSize = (previewWidth * previewHeight * (bitsPerPixel > 0 ? bitsPerPixel : 12)) / 8;
            synchronized (bufferLock) {
                previewBuffer = new byte[bufSize];
                workBuffer = new byte[bufSize];
            }

            cam.setDisplayOrientation(cameraDisplayOrientation(id));
            cam.setPreviewDisplay(holder);
            cam.setPreviewCallbackWithBuffer(previewCallback);
            cam.addCallbackBuffer(previewBuffer);
            cam.startPreview();
        } catch (Exception ex) {
            try {
                cam.release();
            } catch (RuntimeException ignored) {
            }
            zeroBuffers();
            showBlocked("相机启动失败（" + ex.getClass().getSimpleName() + "），请重试或改用图片导入/手动输入。", true);
            return;
        }

        camera = cam;
        cameraId = id;
        cameraActive = true;
        hideBlocked();
    }

    private void restartPreviewIfPossible(SurfaceHolder holder) {
        Camera cam = camera;
        if (cam == null) {
            startCamera(holder);
            return;
        }
        try {
            cam.stopPreview();
            cam.setDisplayOrientation(cameraDisplayOrientation(cameraId));
            cam.setPreviewDisplay(holder);
            cam.setPreviewCallbackWithBuffer(previewCallback);
            byte[] buf;
            synchronized (bufferLock) {
                buf = previewBuffer;
            }
            if (buf != null) {
                cam.addCallbackBuffer(buf);
            }
            cam.startPreview();
        } catch (Exception ex) {
            releaseCamera();
            startCamera(holder);
        }
    }

    private final Camera.PreviewCallback previewCallback = (data, cam) -> {
        if (!cameraActive || decodedOnce.get() || data == null) {
            Base32Codec.wipe(data);
            return;
        }
        if (!decoding.compareAndSet(false, true)) {
            requeueBuffer(cam, data);
            return;
        }
        final int w = previewWidth;
        final int h = previewHeight;
        final byte[] localCopy;
        synchronized (bufferLock) {
            if (workBuffer == null || workBuffer.length < data.length) {
                workBuffer = new byte[data.length];
            }
            System.arraycopy(data, 0, workBuffer, 0, data.length);
            localCopy = workBuffer;
        }
        decodeWorker.execute(() -> {
            try {
                if (!cameraActive || decodedOnce.get()) {
                    return;
                }
                String decodedText = qrDecoder.decodeNv21(localCopy, w, h);
                if (decodedText != null) {
                    handleDecodedPayload(decodedText);
                }
            } finally {
                synchronized (bufferLock) {
                    Base32Codec.wipe(localCopy);
                }
                decoding.set(false);
                requeueBuffer(cam, data);
            }
        });
    };

    private void requeueBuffer(Camera cam, byte[] data) {
        if (cam == null || data == null) {
            return;
        }
        if (!cameraActive || decodedOnce.get() || cam != camera) {
            Base32Codec.wipe(data);
            return;
        }
        try {
            cam.addCallbackBuffer(data);
        } catch (RuntimeException ignored) {
            Base32Codec.wipe(data);
        }
    }

    private void handleDecodedPayload(String decodedText) {
        try {
            TotpSpec parsed = OtpAuthUriParser.parse(decodedText);
            if (!decodedOnce.compareAndSet(false, true)) {
                return;
            }
            cameraActive = false;
            byte[] secretBytes = parsed.getSecret();
            final TotpConfig config;
            try {
                String base32Secret = Base32Codec.encode(secretBytes, false);
                config = new TotpConfig(
                        base32Secret,
                        TotpConfig.Algorithm.fromTotpAlgorithm(parsed.getAlgorithm()),
                        parsed.getDigits(),
                        parsed.getPeriodSeconds());
            } finally {
                Base32Codec.wipe(secretBytes);
            }
            sessionManager.mutate(current -> current.withAddedTotpEntry(
                    parsed.getIssuer(), parsed.getAccountName(), config));
            runOnUiThread(() -> {
                releaseCamera();
                if (!isFinishing() && !isDestroyed()) {
                    Intent result = new Intent();
                    result.putExtra(EXTRA_ISSUER, parsed.getIssuer());
                    result.putExtra(EXTRA_ACCOUNT, parsed.getAccountName());
                    setResult(RESULT_OK, result);
                    finish();
                }
            });
        } catch (IllegalArgumentException ex) {
            long now = System.currentTimeMillis();
            if (now - lastInvalidFeedbackAtMs >= INVALID_FEEDBACK_COOLDOWN_MS) {
                lastInvalidFeedbackAtMs = now;
                String msg = ex.getMessage();
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && statusBanner != null) {
                        statusBanner.setTextColor(0xFFFFD6A5);
                        statusBanner.setText("无法导入：" + msg);
                    }
                });
            }
        } catch (VaultException ex) {
            boolean locked = !sessionManager.isUnlocked()
                    || ex.getErrorCode() == VaultException.ErrorCode.AUTHENTICATION_FAILED;
            String msg = ex.getMessage();
            runOnUiThread(() -> {
                releaseCamera();
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (locked) {
                    setResult(RESULT_CANCELED);
                    finish();
                } else if (statusBanner != null) {
                    statusBanner.setTextColor(0xFFFFD6A5);
                    statusBanner.setText(msg != null && !msg.trim().isEmpty()
                            ? "保存失败：" + msg
                            : "保存失败，请重试");
                }
            });
        }
    }

    private void releaseCamera() {
        cameraActive = false;
        Camera cam = camera;
        camera = null;
        if (cam != null) {
            try {
                cam.setPreviewCallbackWithBuffer(null);
            } catch (RuntimeException ignored) {
            }
            try {
                cam.stopPreview();
            } catch (RuntimeException ignored) {
            }
            try {
                cam.release();
            } catch (RuntimeException ignored) {
            }
        }
        zeroBuffers();
    }

    private void zeroBuffers() {
        synchronized (bufferLock) {
            Base32Codec.wipe(previewBuffer);
            Base32Codec.wipe(workBuffer);
            previewBuffer = null;
            workBuffer = null;
        }
    }

    private void finishWithFallback(String action) {
        releaseCamera();
        Intent result = new Intent();
        result.putExtra(EXTRA_FALLBACK_ACTION, action);
        setResult(RESULT_CANCELED, result);
        finish();
    }

    private void showBlocked(String reason, boolean canRetry) {
        if (blockedPanel == null) {
            return;
        }
        blockedMessage.setText(reason);
        retryCameraBtn.setVisibility(canRetry ? View.VISIBLE : View.GONE);
        blockedPanel.setVisibility(View.VISIBLE);
    }

    private void hideBlocked() {
        if (blockedPanel != null) {
            blockedPanel.setVisibility(View.GONE);
        }
    }

    private int findPreferredCameraId() {
        int count = Camera.getNumberOfCameras();
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < count; i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                return i;
            }
        }
        return count > 0 ? 0 : -1;
    }

    private int cameraDisplayOrientation(int id) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(id, info);
        int rotation;
        try {
            rotation = getWindowManager().getDefaultDisplay().getRotation();
        } catch (RuntimeException ex) {
            rotation = Surface.ROTATION_0;
        }
        int degrees;
        switch (rotation) {
            case Surface.ROTATION_90:
                degrees = 90;
                break;
            case Surface.ROTATION_180:
                degrees = 180;
                break;
            case Surface.ROTATION_270:
                degrees = 270;
                break;
            default:
                degrees = 0;
                break;
        }
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            int result = (info.orientation + degrees) % 360;
            return (360 - result) % 360;
        }
        return (info.orientation - degrees + 360) % 360;
    }

    private Camera.Size choosePreviewSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) {
            return null;
        }
        int vw = surfaceView.getWidth();
        int vh = surfaceView.getHeight();
        if (vw <= 0 || vh <= 0) {
            vw = getResources().getDisplayMetrics().widthPixels;
            vh = getResources().getDisplayMetrics().heightPixels;
        }
        double targetAspect = (double) Math.max(vw, vh) / (double) Math.max(1, Math.min(vw, vh));
        Camera.Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Camera.Size sz : sizes) {
            double ar = (double) sz.width / Math.max(1, sz.height);
            double arOrient = ar >= 1d ? ar : 1d / ar;
            double aspectPenalty = Math.abs(arOrient - targetAspect) * 1000d;
            double areaPenalty = Math.abs((double) sz.width * sz.height - 1280d * 720d) / 1e6;
            double score = aspectPenalty + areaPenalty;
            if (score < bestScore) {
                bestScore = score;
                best = sz;
            }
        }
        return best != null ? best : sizes.get(0);
    }

    private Button createActionButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(14);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setBackground(ToolUi.ripple(this, bgColor, dp(12), Color.TRANSPARENT, 0));
        return b;
    }

    private int dp(float n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    private static final class ViewfinderOverlay extends View {
        private final Paint maskPaint = new Paint();
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();

        ViewfinderOverlay(android.content.Context ctx) {
            super(ctx);
            maskPaint.setColor(0x66000000);
            borderPaint.setColor(0xFF9BBCFF);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(ctx.getResources().getDisplayMetrics().density * 2.5f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            float side = Math.min(w, h) * 0.66f;
            float left = (w - side) * 0.5f;
            float top = (h - side) * 0.46f;
            box.set(left, top, left + side, top + side);
            canvas.drawRect(0, 0, w, box.top, maskPaint);
            canvas.drawRect(0, box.bottom, w, h, maskPaint);
            canvas.drawRect(0, box.top, box.left, box.bottom, maskPaint);
            canvas.drawRect(box.right, box.top, w, box.bottom, maskPaint);
            float radius = side * 0.04f;
            canvas.drawRoundRect(box, radius, radius, borderPaint);
        }
    }
}
