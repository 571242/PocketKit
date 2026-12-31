package cn.xianhua.pocketkit.uvc;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java Android USB Host helper for UVC capture cards.
 *
 * <p>Replaces legacy polling-based USB monitors: enumerates UVC interfaces on demand via
 * {@link UsbManager}, requests permission with an explicit package-scoped {@link Intent} and
 * {@link PendingIntent#FLAG_MUTABLE}, registers attach/detach/permission receivers with
 * {@link Context#RECEIVER_NOT_EXPORTED} on Android 13+, and manages the
 * {@link UsbDeviceConnection} file descriptor lifecycle without leaks.
 */
public final class UvcUsbHelper {
    public static final String ACTION_USB_PERMISSION = "cn.xianhua.pocketkit.uvc.ACTION_USB_PERMISSION";
    public static final String DEFAULT_USBFS = "/dev/bus/usb";

    public static final class UsbPath {
        public final String usbfs;
        public final int busNum;
        public final int devNum;

        public UsbPath(String usbfs, int busNum, int devNum) {
            this.usbfs = usbfs;
            this.busNum = busNum;
            this.devNum = devNum;
        }
    }

    public interface Listener {
        void onDeviceAttached(UsbDevice device);
        void onDeviceDetached(UsbDevice device);
        void onPermissionGranted(UsbDevice device);
        void onPermissionDenied(UsbDevice device);
    }

    private final Context appContext;
    private final UsbManager usbManager;
    private final Listener listener;
    private final Object lock = new Object();

    private boolean registered;
    private UsbDevice activeDevice;
    private UsbDeviceConnection activeConnection;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            UsbDevice device = extractUsbDevice(intent);
            if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (device != null) {
                    if (granted) {
                        listener.onPermissionGranted(device);
                    } else {
                        listener.onPermissionDenied(device);
                    }
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                if (device != null && isUvcDevice(device)) {
                    listener.onDeviceAttached(device);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                if (device != null) {
                    boolean wasActive;
                    synchronized (lock) {
                        wasActive = activeDevice != null && sameDevice(activeDevice, device);
                    }
                    if (wasActive || isUvcDevice(device)) {
                        listener.onDeviceDetached(device);
                    }
                }
            }
        }
    };

    public UvcUsbHelper(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.usbManager = (UsbManager) this.appContext.getSystemService(Context.USB_SERVICE);
        this.listener = listener;
    }

    public static boolean hasUsbHostSupport(Context context) {
        if (context == null) return false;
        PackageManager pm = context.getPackageManager();
        if (pm == null || !pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            return false;
        }
        return context.getSystemService(Context.USB_SERVICE) != null;
    }

    /**
     * Checks whether a {@link UsbDevice} exposes a UVC (Video Class 0x0E) interface.
     * Supports both standalone UVC devices and composite IAD capture cards (MS2109/MS2130).
     */
    public static boolean isUvcDevice(UsbDevice device) {
        if (device == null) return false;
        if (isUvcClass(device.getDeviceClass())) return true;
        int count = device.getInterfaceCount();
        for (int i = 0; i < count; i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf != null && isUvcClass(intf.getInterfaceClass())) {
                return true;
            }
        }
        return false;
    }

    public static boolean isUvcClass(int usbClass) {
        return usbClass == UsbConstants.USB_CLASS_VIDEO;
    }

    /**
     * Parses Android's usbfs path (e.g. {@code /dev/bus/usb/001/002}) into
     * {@code usbfs="/dev/bus/usb", busNum=1, devNum=2}.
     */
    public static UsbPath parseUsbPath(String deviceName) {
        if (deviceName == null || deviceName.trim().isEmpty()) {
            return new UsbPath(DEFAULT_USBFS, 0, 0);
        }
        String[] parts = deviceName.trim().split("/");
        if (parts.length < 3) {
            return new UsbPath(DEFAULT_USBFS, 0, 0);
        }
        int busNum = 0;
        int devNum = 0;
        try {
            busNum = Integer.parseInt(parts[parts.length - 2]);
            devNum = Integer.parseInt(parts[parts.length - 1]);
        } catch (NumberFormatException ignored) {
        }
        StringBuilder usbfs = new StringBuilder();
        for (int i = 0; i < parts.length - 2; i++) {
            if (i > 0) usbfs.append('/');
            usbfs.append(parts[i]);
        }
        String base = usbfs.length() == 0 ? DEFAULT_USBFS : usbfs.toString();
        return new UsbPath(base, busNum, devNum);
    }

    public static String describeDevice(UsbDevice device) {
        if (device == null) return "未知 USB 设备";
        String product = device.getProductName();
        if (product != null && !product.trim().isEmpty()) {
            return product.trim();
        }
        String manufacturer = device.getManufacturerName();
        String vidPid = String.format(Locale.US, "%04X:%04X", device.getVendorId(), device.getProductId());
        if (manufacturer != null && !manufacturer.trim().isEmpty()) {
            return manufacturer.trim() + " (" + vidPid + ")";
        }
        return "UVC 采集卡 (" + vidPid + ")";
    }

    public static boolean sameDevice(UsbDevice a, UsbDevice b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.getDeviceId() == b.getDeviceId() && a.getDeviceId() != 0) return true;
        String nameA = a.getDeviceName();
        return nameA != null && nameA.equals(b.getDeviceName());
    }

    public void register() {
        synchronized (lock) {
            if (registered || usbManager == null) return;
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_USB_PERMISSION);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appContext.registerReceiver(usbReceiver, filter);
            }
            registered = true;
        }
    }

    public void unregister() {
        synchronized (lock) {
            if (!registered) return;
            try {
                appContext.unregisterReceiver(usbReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            registered = false;
        }
    }

    public List<UsbDevice> findUvcDevices() {
        List<UsbDevice> result = new ArrayList<>();
        if (usbManager == null) return result;
        HashMap<String, UsbDevice> map = usbManager.getDeviceList();
        if (map == null || map.isEmpty()) return result;
        for (UsbDevice device : map.values()) {
            if (isUvcDevice(device)) {
                result.add(device);
            }
        }
        return result;
    }

    public boolean hasPermission(UsbDevice device) {
        return usbManager != null && device != null && usbManager.hasPermission(device);
    }

    public void requestPermission(UsbDevice device) {
        if (usbManager == null || device == null) return;
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(appContext.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getBroadcast(appContext, 0, intent, flags);
        usbManager.requestPermission(device, pendingIntent);
    }

    public UsbDeviceConnection openConnection(UsbDevice device) {
        synchronized (lock) {
            closeConnectionLocked();
            if (usbManager == null || device == null) return null;
            UsbDeviceConnection conn = usbManager.openDevice(device);
            if (conn == null) return null;
            if (conn.getFileDescriptor() < 0) {
                conn.close();
                return null;
            }
            activeDevice = device;
            activeConnection = conn;
            return conn;
        }
    }

    public UsbDevice getActiveDevice() {
        synchronized (lock) {
            return activeDevice;
        }
    }

    public void closeConnection() {
        synchronized (lock) {
            closeConnectionLocked();
        }
    }

    private void closeConnectionLocked() {
        if (activeConnection != null) {
            try {
                activeConnection.close();
            } catch (RuntimeException ignored) {
            }
            activeConnection = null;
        }
        activeDevice = null;
    }

    @SuppressWarnings("deprecation")
    private static UsbDevice extractUsbDevice(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        }
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }
}
