package cn.xianhua.pocketkit.uvc;

import android.Manifest;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.view.Surface;

import java.util.Collections;
import java.util.Map;

/**
 * Pure-Java UVC capture bridge that connects a {@link android.view.TextureView}'s {@link Surface}
 * to USB video devices.
 *
 * <p>Monitors USB video-class (UVC) attach/detach events via {@link UsbManager}, requests USB
 * permission cleanly on Android API 26–36, exposes the live {@link Surface} via {@link SurfaceSink},
 * and binds external UVC cameras exposed through {@link CameraManager} ({@code LENS_FACING_EXTERNAL})
 * directly onto the {@link Surface}.
 */
public final class UvcCaptureController {

    public static final String ACTION_USB_PERMISSION = "cn.xianhua.pocketkit.uvc.USB_PERMISSION";

    /** Optional hook allowing external UVC engines to consume the {@link TextureView} {@link Surface}. */
    public interface SurfaceSink {
        void onSurfaceReady(Surface surface, UvcVideoMode mode);
        void onSurfaceReleased();
    }

    /** Listener notified on the UI/caller handler when connection or streaming state changes. */
    public interface Listener {
        void onStatusChanged(String statusText, boolean streaming);
        void onVideoSizeChanged(int width, int height);
    }

    private final Context appContext;
    private final UsbManager usbManager;
    private final Listener listener;
    private SurfaceSink externalSink;

    private Surface activeSurface;
    private UvcVideoMode currentMode = UvcVideoMode.DEFAULTS.get(1); // 1080p@30 default
    private boolean receiverRegistered = false;
    private boolean streaming = false;

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private UsbDevice activeUsbDevice;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            UsbDevice device = getUsbDeviceExtra(intent);
            if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && device != null) {
                    activeUsbDevice = device;
                    notifyStatus("已获得 USB 权限：" + deviceDisplayName(device), streaming);
                    tryBindExternalCamera();
                } else {
                    notifyStatus("未授予 USB 设备访问权限，点击重试或重新插拔采集卡", false);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                if (device != null && isUvcDevice(device)) {
                    activeUsbDevice = device;
                    requestPermissionOrOpen(device);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                if (device != null && (activeUsbDevice == null || device.getDeviceId() == activeUsbDevice.getDeviceId())) {
                    closeExternalCamera();
                    activeUsbDevice = null;
                    notifyStatus("USB 采集卡已拔出，请插入设备（点击画面显示控制栏）", false);
                }
            }
        }
    };

    public UvcCaptureController(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.usbManager = (UsbManager) appContext.getSystemService(Context.USB_SERVICE);
        this.listener = listener;
    }

    public void setExternalSink(SurfaceSink sink) {
        this.externalSink = sink;
        if (sink != null && activeSurface != null && activeSurface.isValid()) {
            sink.onSurfaceReady(activeSurface, currentMode);
        }
    }

    public Surface getActiveSurface() {
        return activeSurface;
    }

    public UvcVideoMode getCurrentMode() {
        return currentMode;
    }

    public boolean isStreaming() {
        return streaming;
    }

    /** Registers USB attach/detach/permission receivers and scans already-attached UVC devices. */
    public void start() {
        registerReceiverIfNeeded();
        scanAttachedDevices();
    }

    /** Attaches the {@link Surface} created from {@link android.view.TextureView}'s {@code SurfaceTexture}. */
    public void attachSurface(Surface surface) {
        this.activeSurface = surface;
        if (externalSink != null && surface != null && surface.isValid()) {
            externalSink.onSurfaceReady(surface, currentMode);
        }
        tryBindExternalCamera();
    }

    /** Detaches the {@link Surface} before it is destroyed. */
    public void detachSurface() {
        closeExternalCamera();
        if (externalSink != null) {
            externalSink.onSurfaceReleased();
        }
        this.activeSurface = null;
    }

    /** Updates the target video mode and reconfigures the stream if active. */
    public void setVideoMode(UvcVideoMode mode) {
        if (mode == null || mode.equals(currentMode)) {
            return;
        }
        currentMode = mode;
        if (listener != null) {
            listener.onVideoSizeChanged(mode.width, mode.height);
        }
        if (externalSink != null && activeSurface != null && activeSurface.isValid()) {
            externalSink.onSurfaceReady(activeSurface, currentMode);
        }
        if (cameraDevice != null) {
            reconfigureCaptureSession();
        }
    }

    /** Scans currently connected USB devices for any UVC video-class device. */
    public void scanAttachedDevices() {
        if (usbManager == null) {
            notifyStatus("当前设备不支持 USB Host（点击画面显示控制栏）", false);
            return;
        }
        Map<String, UsbDevice> devices = usbManager.getDeviceList();
        if (devices != null) {
            for (UsbDevice device : devices.values()) {
                if (isUvcDevice(device)) {
                    activeUsbDevice = device;
                    requestPermissionOrOpen(device);
                    return;
                }
            }
        }
        if (!tryBindExternalCamera()) {
            notifyStatus("未检测到 USB 采集卡，请插入 HDMI/UVC 设备（点击画面显示控制栏）", false);
        }
    }

    /** Stops streaming and unregisters USB receivers safely. */
    public void stop() {
        closeExternalCamera();
        unregisterReceiverIfNeeded();
    }

    /** Returns {@code true} if the USB device exposes at least one Video Class interface. */
    public static boolean isUvcDevice(UsbDevice device) {
        if (device == null) return false;
        if (device.getDeviceClass() == UsbConstants.USB_CLASS_VIDEO) {
            return true;
        }
        int count = device.getInterfaceCount();
        for (int i = 0; i < count; i++) {
            UsbInterface iface = device.getInterface(i);
            if (iface != null && iface.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) {
                return true;
            }
        }
        return false;
    }

    private void requestPermissionOrOpen(UsbDevice device) {
        if (usbManager == null || device == null) return;
        if (usbManager.hasPermission(device)) {
            notifyStatus("已连接 UVC 设备：" + deviceDisplayName(device), streaming);
            tryBindExternalCamera();
            return;
        }
        notifyStatus("正在请求 USB 访问权限：" + deviceDisplayName(device), false);
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(appContext.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent pi = PendingIntent.getBroadcast(appContext, 0, intent, flags);
        usbManager.requestPermission(device, pi);
    }

    private boolean tryBindExternalCamera() {
        Surface surface = activeSurface;
        if (surface == null || !surface.isValid()) {
            return false;
        }
        if (appContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        CameraManager cm = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) {
            return false;
        }
        String externalId = findExternalCameraId(cm);
        if (externalId == null) {
            return false;
        }
        if (cameraDevice != null) {
            reconfigureCaptureSession();
            return true;
        }
        ensureCameraThread();
        try {
            cm.openCamera(externalId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    cameraDevice = camera;
                    reconfigureCaptureSession();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    closeExternalCamera();
                    notifyStatus("外部视频流已断开", false);
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    closeExternalCamera();
                    notifyStatus("外部视频流打开失败（错误码 " + error + "）", false);
                }
            }, cameraHandler);
            return true;
        } catch (CameraAccessException | SecurityException | IllegalArgumentException ex) {
            return false;
        }
    }

    private void reconfigureCaptureSession() {
        CameraDevice device = cameraDevice;
        Surface surface = activeSurface;
        if (device == null || surface == null || !surface.isValid()) {
            return;
        }
        try {
            closeSessionOnly();
            CaptureRequest.Builder req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(surface);
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(currentMode.fps, currentMode.fps));
            //noinspection deprecation
            device.createCaptureSession(Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    if (cameraDevice == null) {
                        session.close();
                        return;
                    }
                    captureSession = session;
                    try {
                        session.setRepeatingRequest(req.build(), null, cameraHandler);
                        streaming = true;
                        notifyStatus("", true);
                    } catch (CameraAccessException | IllegalStateException ex) {
                        streaming = false;
                        notifyStatus("无法启动视频预览：" + ex.getMessage(), false);
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    streaming = false;
                    notifyStatus("视频会话配置失败，请尝试切换分辨率", false);
                }
            }, cameraHandler);
        } catch (CameraAccessException | IllegalStateException ex) {
            streaming = false;
            notifyStatus("视频配置异常：" + ex.getMessage(), false);
        }
    }

    private static String findExternalCameraId(CameraManager cm) {
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics chars = cm.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                    return id;
                }
            }
        } catch (CameraAccessException ignored) {
            // No accessible external camera.
        }
        return null;
    }

    private void ensureCameraThread() {
        if (cameraThread == null) {
            cameraThread = new HandlerThread("uvc-camera-bridge");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());
        }
    }

    private void closeSessionOnly() {
        CameraCaptureSession session = captureSession;
        captureSession = null;
        if (session != null) {
            try { session.close(); } catch (Exception ignored) { }
        }
    }

    private void closeExternalCamera() {
        streaming = false;
        closeSessionOnly();
        CameraDevice device = cameraDevice;
        cameraDevice = null;
        if (device != null) {
            try { device.close(); } catch (Exception ignored) { }
        }
        HandlerThread thread = cameraThread;
        cameraThread = null;
        cameraHandler = null;
        if (thread != null) {
            thread.quitSafely();
        }
    }

    private void registerReceiverIfNeeded() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            appContext.registerReceiver(usbReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void unregisterReceiverIfNeeded() {
        if (!receiverRegistered) return;
        receiverRegistered = false;
        try {
            appContext.unregisterReceiver(usbReceiver);
        } catch (IllegalArgumentException ignored) {
            // Receiver was already unregistered.
        }
    }

    @SuppressWarnings("deprecation")
    private static UsbDevice getUsbDeviceExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        }
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private static String deviceDisplayName(UsbDevice device) {
        String name = device.getProductName();
        if (name != null && !name.trim().isEmpty()) {
            return name.trim();
        }
        return String.format(java.util.Locale.US, "VID:%04X PID:%04X", device.getVendorId(), device.getProductId());
    }

    private void notifyStatus(String text, boolean isStreaming) {
        if (listener != null) {
            listener.onStatusChanged(text, isStreaming);
        }
    }
}
