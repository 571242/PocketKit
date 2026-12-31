package cn.xianhua.pocketkit.vault;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.net.Uri;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.xianhua.pocketkit.MlKitBootstrap;
import cn.xianhua.pocketkit.ToolUi;

/**
 * Pure-Java programmatic QR scanner dialog for TOTP {@code otpauth://} enrollment.
 *
 * <p>Initializes ML Kit lazily only when scanning starts, and falls back to ZXing
 * {@link QRCodeReader} if ML Kit is unavailable. Always releases camera and scanner
 * resources on dismiss or activity stop.
 */
@SuppressWarnings("deprecation")
public final class TotpQrScannerDialog {

    public interface Callback {
        void onQrDetected(String rawText);
        void onError(String message);
    }

    private final Activity activity;
    private final ExecutorService executor;
    private final Callback callback;
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private final AtomicBoolean finished = new AtomicBoolean(false);

    private Dialog dialog;
    private Camera camera;
    private BarcodeScanner barcodeScanner;

    public TotpQrScannerDialog(Activity activity, ExecutorService executor, Callback callback) {
        this.activity = activity;
        this.executor = executor;
        this.callback = callback;
    }

    public void show() {
        finished.set(false);
        decoding.set(false);

        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundColor(0xFF0E1624);
        int pad = ToolUi.dp(activity, 14);
        container.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(activity);
        title.setText("扫描 TOTP 二维码");
        ToolUi.text(title, Color.WHITE, 18);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        container.addView(title);

        TextView hint = new TextView(activity);
        hint.setText("请将镜头对准服务商提供的 2FA / otpauth:// 二维码");
        ToolUi.text(hint, 0xFFB5C4DC, 13);
        hint.setPadding(0, ToolUi.dp(activity, 4), 0, ToolUi.dp(activity, 10));
        container.addView(hint);

        FrameLayout previewFrame = new FrameLayout(activity);
        previewFrame.setBackgroundColor(Color.BLACK);
        SurfaceView surfaceView = new SurfaceView(activity);
        previewFrame.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ToolUi.dp(activity, 320));
        container.addView(previewFrame, previewLp);

        Button cancelBtn = new Button(activity);
        cancelBtn.setText("取消扫码");
        cancelBtn.setAllCaps(false);
        ToolUi.text(cancelBtn, Color.WHITE, 15);
        cancelBtn.setBackground(ToolUi.ripple(activity, 0xFF2B3D5B, ToolUi.dp(activity, 12), 0xFF475C7D, ToolUi.dp(activity, 1)));
        cancelBtn.setOnClickListener(v -> dismiss());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ToolUi.dp(activity, 46));
        btnLp.topMargin = ToolUi.dp(activity, 12);
        container.addView(cancelBtn, btnLp);

        dialog.setContentView(container);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            dialog.getWindow().setGravity(Gravity.CENTER);
        }
        dialog.setOnDismissListener(d -> stopAndRelease());

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                startCamera(holder);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                // Preview size configured in surfaceCreated.
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                stopAndRelease();
            }
        });

        dialog.show();
    }

    public void dismiss() {
        stopAndRelease();
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    public void stopAndRelease() {
        finished.set(true);
        Camera cam = camera;
        camera = null;
        if (cam != null) {
            try {
                cam.setPreviewCallback(null);
            } catch (Exception ignored) {
            }
            try {
                cam.stopPreview();
            } catch (Exception ignored) {
            }
            try {
                cam.release();
            } catch (Exception ignored) {
            }
        }
        BarcodeScanner scanner = barcodeScanner;
        barcodeScanner = null;
        if (scanner != null) {
            try {
                scanner.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void startCamera(SurfaceHolder holder) {
        if (finished.get()) {
            return;
        }
        try {
            // Lazy ML Kit initialization only when camera QR scan actually starts.
            try {
                MlKitBootstrap.ensureInitialized(activity);
                BarcodeScannerOptions options = new BarcodeScannerOptions.Builder()
                        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                        .build();
                barcodeScanner = BarcodeScanning.getClient(options);
            } catch (Throwable ignored) {
                barcodeScanner = null;
            }

            int backId = findBackCameraId();
            camera = backId >= 0 ? Camera.open(backId) : Camera.open();
            if (camera == null) {
                notifyError("无法打开后置相机");
                return;
            }
            camera.setDisplayOrientation(90);
            Camera.Parameters params = camera.getParameters();
            params.setPreviewFormat(ImageFormat.NV21);
            List<String> focusModes = params.getSupportedFocusModes();
            if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(params);
            final Camera.Size previewSize = camera.getParameters().getPreviewSize();
            camera.setPreviewDisplay(holder);
            camera.setPreviewCallback((data, cam) -> {
                if (finished.get() || data == null || previewSize == null) {
                    return;
                }
                if (!decoding.compareAndSet(false, true)) {
                    return;
                }
                byte[] frameCopy = data.clone();
                int width = previewSize.width;
                int height = previewSize.height;
                executor.execute(() -> decodeFrame(frameCopy, width, height));
            });
            camera.startPreview();
        } catch (Exception ex) {
            notifyError("启动相机扫码失败：" + ex.getMessage());
        }
    }

    private void decodeFrame(byte[] nv21, int width, int height) {
        try {
            if (finished.get()) {
                return;
            }
            String found = null;
            BarcodeScanner scanner = barcodeScanner;
            if (scanner != null) {
                try {
                    InputImage image = InputImage.fromByteArray(nv21, width, height, 90, InputImage.IMAGE_FORMAT_NV21);
                    List<Barcode> barcodes = com.google.android.gms.tasks.Tasks.await(scanner.process(image));
                    found = firstQrText(barcodes);
                } catch (Throwable ignored) {
                    // Fall through to ZXing pure-Java fallback.
                }
            }
            if (found == null) {
                found = decodeNv21WithZxing(nv21, width, height);
            }
            if (found != null && !found.trim().isEmpty() && finished.compareAndSet(false, true)) {
                final String result = found.trim();
                activity.runOnUiThread(() -> {
                    dismiss();
                    callback.onQrDetected(result);
                });
            }
        } finally {
            decoding.set(false);
        }
    }

    private static String firstQrText(List<Barcode> barcodes) {
        if (barcodes == null) {
            return null;
        }
        String fallback = null;
        for (Barcode barcode : barcodes) {
            String raw = barcode == null ? null : barcode.getRawValue();
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            if (raw.trim().toLowerCase(Locale.ROOT).startsWith("otpauth://")) {
                return raw.trim();
            }
            if (fallback == null) {
                fallback = raw.trim();
            }
        }
        return fallback;
    }

    private static String decodeNv21WithZxing(byte[] nv21, int width, int height) {
        try {
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(
                    nv21, width, height, 0, 0, width, height, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            Result result = new QRCodeReader().decode(bitmap);
            return result == null ? null : result.getText();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int findBackCameraId() {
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

    private void notifyError(String message) {
        activity.runOnUiThread(() -> {
            dismiss();
            callback.onError(message);
        });
    }

    /**
     * Decodes a QR code from a user-selected image URI on a background thread.
     * Lazily initializes ML Kit and falls back to ZXing.
     */
    public static String decodeQrFromImageUri(Context context, Uri uri) throws Exception {
        Bitmap bitmap = null;
        BarcodeScanner scanner = null;
        try {
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    throw new IllegalArgumentException("无法读取所选图片");
                }
                bitmap = BitmapFactory.decodeStream(in);
            }
            if (bitmap == null) {
                throw new IllegalArgumentException("图片解码失败");
            }
            try {
                MlKitBootstrap.ensureInitialized(context);
                BarcodeScannerOptions options = new BarcodeScannerOptions.Builder()
                        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                        .build();
                scanner = BarcodeScanning.getClient(options);
                List<Barcode> barcodes = com.google.android.gms.tasks.Tasks.await(
                        scanner.process(InputImage.fromBitmap(bitmap, 0)));
                String found = firstQrText(barcodes);
                if (found != null) {
                    return found;
                }
            } catch (Throwable ignored) {
                // Fall back to ZXing below.
            }

            int w = bitmap.getWidth();
            int h = bitmap.getHeight();
            int[] pixels = new int[w * h];
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
            RGBLuminanceSource source = new RGBLuminanceSource(w, h, pixels);
            Result result = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)));
            if (result != null && result.getText() != null && !result.getText().trim().isEmpty()) {
                return result.getText().trim();
            }
            throw new IllegalArgumentException("未在图片中识别到有效的二维码");
        } finally {
            if (scanner != null) {
                try {
                    scanner.close();
                } catch (Exception ignored) {
                }
            }
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }
}
