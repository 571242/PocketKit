package cn.xianhua.pocketkit.uvc;

import android.view.Surface;

import com.serenegiant.usb.UVCCamera;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Lazy native UVC bridge wrapping {@link UVCCamera} v1.0.0.
 *
 * <p>This class is intentionally separated from {@code UvcMonitorActivity} so that
 * {@code Class.forName("cn.xianhua.pocketkit.UvcMonitorActivity")} and static reflection probes
 * never load {@code UVCCamera} or trigger {@code System.loadLibrary(...)} during startup or
 * desktop coverage checks.
 */
public final class UvcCameraBridge {
    private static final float DEFAULT_BANDWIDTH = 1.0f;

    public static final class OpenResult {
        public final UvcModeNegotiator.VideoMode activeMode;
        public final String supportedSizesJson;

        public OpenResult(UvcModeNegotiator.VideoMode activeMode, String supportedSizesJson) {
            this.activeMode = activeMode;
            this.supportedSizesJson = supportedSizesJson;
        }
    }

    private final Object lock = new Object();
    private UVCCamera camera;
    private long nativePtr;
    private boolean connected;
    private boolean previewing;
    private UvcModeNegotiator.VideoMode activeMode;
    private String supportedSizesJson;

    private static Field nativePtrField;
    private static Method nativeConnectMethod;
    private static Method nativeGetSupportedSizeMethod;
    private static Method nativeStartPreviewMethod;
    private static Method nativeStopPreviewMethod;

    public OpenResult openAndStart(
            int vendorId,
            int productId,
            int fileDescriptor,
            int busNum,
            int devNum,
            String usbfs,
            Surface previewSurface,
            UvcModeNegotiator.VideoMode preferredMode) throws Exception {
        synchronized (lock) {
            closeLocked();
            if (fileDescriptor < 0) {
                throw new IllegalArgumentException("无效的 USB 文件描述符");
            }
            if (previewSurface == null || !previewSurface.isValid()) {
                throw new IllegalStateException("预览画面尚未就绪");
            }

            try {
                ensureReflection();
                camera = new UVCCamera();
                nativePtr = nativePtrField.getLong(camera);
                if (nativePtr == 0L) {
                    throw new IllegalStateException("UVC 原生实例初始化失败");
                }

                String fs = (usbfs == null || usbfs.isEmpty()) ? UvcUsbHelper.DEFAULT_USBFS : usbfs;
                int rc = (Integer) nativeConnectMethod.invoke(
                        camera, nativePtr, vendorId, productId, fileDescriptor, busNum, devNum, fs);
                if (rc != 0) {
                    throw new IllegalStateException("UVC 设备打开失败 (code=" + rc + ")");
                }
                connected = true;

                Object rawSupported = nativeGetSupportedSizeMethod.invoke(null, nativePtr);
                supportedSizesJson = rawSupported == null ? "" : rawSupported.toString();

                List<UvcModeNegotiator.VideoMode> plan =
                        UvcModeNegotiator.buildNegotiationPlan(supportedSizesJson, preferredMode);
                UvcModeNegotiator.VideoMode negotiated = negotiateModeLocked(plan);
                if (negotiated == null) {
                    throw new IllegalStateException("采集卡不支持任何可用的 UVC 视频格式");
                }

                camera.setPreviewDisplay(previewSurface);
                int startRc = (Integer) nativeStartPreviewMethod.invoke(null, nativePtr);
                if (startRc != 0) {
                    throw new IllegalStateException("启动 UVC 预览失败 (code=" + startRc + ")");
                }
                activeMode = negotiated;
                previewing = true;
                return new OpenResult(activeMode, supportedSizesJson);
            } catch (LinkageError err) {
                closeLocked();
                throw new IllegalStateException("原生 UVC 库加载失败：" + err.getMessage(), err);
            } catch (Exception ex) {
                closeLocked();
                throw ex;
            }
        }
    }

    public UvcModeNegotiator.VideoMode switchMode(
            UvcModeNegotiator.VideoMode requested, Surface previewSurface) throws Exception {
        synchronized (lock) {
            if (!connected || camera == null || nativePtr == 0L) {
                throw new IllegalStateException("UVC 设备尚未连接");
            }
            if (previewSurface == null || !previewSurface.isValid()) {
                throw new IllegalStateException("预览画面尚未就绪");
            }
            stopPreviewLocked();
            activeMode = null;
            List<UvcModeNegotiator.VideoMode> plan =
                    UvcModeNegotiator.buildNegotiationPlan(supportedSizesJson, requested);
            UvcModeNegotiator.VideoMode negotiated = negotiateModeLocked(plan);
            if (negotiated == null) {
                throw new IllegalStateException("无法切换到所选分辨率/帧率");
            }
            camera.setPreviewDisplay(previewSurface);
            int startRc = (Integer) nativeStartPreviewMethod.invoke(null, nativePtr);
            if (startRc != 0) {
                throw new IllegalStateException("重启 UVC 预览失败 (code=" + startRc + ")");
            }
            activeMode = negotiated;
            previewing = true;
            return activeMode;
        }
    }

    public UvcModeNegotiator.VideoMode getActiveMode() {
        synchronized (lock) {
            return activeMode;
        }
    }

    public String getSupportedSizesJson() {
        synchronized (lock) {
            return supportedSizesJson;
        }
    }

    public boolean isPreviewing() {
        synchronized (lock) {
            return previewing;
        }
    }

    public void close() {
        synchronized (lock) {
            closeLocked();
        }
    }

    private UvcModeNegotiator.VideoMode negotiateModeLocked(List<UvcModeNegotiator.VideoMode> plan) {
        for (UvcModeNegotiator.VideoMode candidate : plan) {
            try {
                camera.setPreviewSize(
                        candidate.width,
                        candidate.height,
                        1,
                        candidate.fps,
                        candidate.frameFormat,
                        DEFAULT_BANDWIDTH);
                return candidate;
            } catch (IllegalArgumentException ignored) {
                // Capture card rejected this mode; fall back to next candidate.
            }
        }
        return null;
    }

    private void stopPreviewLocked() {
        if (!previewing) return;
        previewing = false;
        if (camera != null && nativePtr != 0L && nativeStopPreviewMethod != null) {
            try {
                nativeStopPreviewMethod.invoke(null, nativePtr);
            } catch (Throwable ignored) {
            }
        }
    }

    private void closeLocked() {
        stopPreviewLocked();
        if (camera != null) {
            try {
                camera.destroy();
            } catch (Throwable ignored) {
            }
            camera = null;
        }
        nativePtr = 0L;
        connected = false;
        activeMode = null;
    }

    private static synchronized void ensureReflection() throws ReflectiveOperationException {
        if (nativePtrField != null) return;
        Class<UVCCamera> cls = UVCCamera.class;
        Field ptr = cls.getDeclaredField("mNativePtr");
        ptr.setAccessible(true);

        Method connect = cls.getDeclaredMethod(
                "nativeConnect",
                long.class, int.class, int.class, int.class, int.class, int.class, String.class);
        connect.setAccessible(true);

        Method supported = cls.getDeclaredMethod("nativeGetSupportedSize", long.class);
        supported.setAccessible(true);

        Method start = cls.getDeclaredMethod("nativeStartPreview", long.class);
        start.setAccessible(true);

        Method stop = cls.getDeclaredMethod("nativeStopPreview", long.class);
        stop.setAccessible(true);

        nativePtrField = ptr;
        nativeConnectMethod = connect;
        nativeGetSupportedSizeMethod = supported;
        nativeStartPreviewMethod = start;
        nativeStopPreviewMethod = stop;
    }
}
