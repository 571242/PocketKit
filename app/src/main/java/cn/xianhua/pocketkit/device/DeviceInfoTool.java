package cn.xianhua.pocketkit.device;


import cn.xianhua.pocketkit.UiLifecycle;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.widget.Toast;

import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import cn.xianhua.pocketkit.core.SizeFmt;

/**
 * 077 查看设备详细信息：涵盖系统固件、屏幕真实高刷档位、电池温压健康度、处理器内存、存储、网络链路与物理传感器清单。
 */
public final class DeviceInfoTool {

    private DeviceInfoTool() {}

    public static boolean supports(String id) {
        return "077".equals(id);
    }

    public static String limitation(String id) {
        return "077".equals(id)
                ? "全部采用系统公开无特权接口本机读取，不联网不上传；受 Android 10+ 隐私限制的特权硬件标识符（IMEI/序列号）如实标注。"
                : "";
    }

    public static void build(Ui ui) {
        ui.note("全部信息均在本机实时读取，不联网、不上传。点击右上角「复制结果」或下方按钮可复制完整诊断报告。");
        final String[] lastReport = {""};

        Runnable refreshTask = () -> ui.background(() -> {
            String report = collectReport(ui.activity());
            UiLifecycle.runIfAlive(ui.activity(), () -> {
                lastReport[0] = report;
                ui.show(report);
            });
        });

        ui.button("重新采样刷新", refreshTask);
        ui.button("复制完整硬件诊断报告", () -> {
            if (lastReport[0].isEmpty()) return;
            ClipboardManager cm = (ClipboardManager) ui.activity().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("设备硬件报告", lastReport[0]));
                Toast.makeText(ui.activity(), "已复制完整设备报告", Toast.LENGTH_SHORT).show();
            }
        });

        refreshTask.run();
    }

    private static String collectReport(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("【系统与固件】\n");
        sb.append("Android 版本：").append(Build.VERSION.RELEASE)
                .append("（API ").append(Build.VERSION.SDK_INT).append("）\n");
        sb.append("安全补丁：").append(orUnknown(Build.VERSION.SECURITY_PATCH)).append("\n");
        sb.append("内核版本：").append(orUnknown(System.getProperty("os.version"))).append("\n");
        sb.append("品牌 / 制造商：").append(orUnknown(Build.BRAND)).append(" / ").append(orUnknown(Build.MANUFACTURER)).append("\n");
        sb.append("设备型号：").append(orUnknown(Build.MODEL)).append("（代号 ").append(orUnknown(Build.DEVICE)).append("）\n");
        sb.append("主板 / 硬件：").append(orUnknown(Build.BOARD)).append(" / ").append(orUnknown(Build.HARDWARE)).append("\n");
        if (Build.VERSION.SDK_INT >= 31) {
            sb.append("SoC 型号：").append(orUnknown(Build.SOC_MANUFACTURER)).append(" ").append(orUnknown(Build.SOC_MODEL)).append("\n");
        }
        sb.append("支持 ABI：").append(String.join(", ", Build.SUPPORTED_ABIS)).append("\n");
        sb.append("设备形态：").append(deviceType()).append("\n");
        sb.append("开机运行时长：").append(formatDuration(SystemClock.elapsedRealtime()))
                .append("（不含深度休眠 ").append(formatDuration(SystemClock.uptimeMillis())).append("）\n");
        sb.append("构建指纹：").append(orUnknown(Build.FINGERPRINT)).append("\n");
        sb.append("构建时间：").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date(Build.TIME))).append("\n");
        sb.append("引导程序：").append(orUnknown(Build.BOOTLOADER)).append("\n");
        sb.append("Java 虚拟机：").append(System.getProperty("java.vm.name")).append(" ").append(System.getProperty("java.vm.version")).append("\n");
        sb.append("Android ID：").append(androidId(context)).append("\n");
        sb.append("IMEI / 硬件序列号 *：Android 10+ 系统级隐私保护限制，普通应用不可读取\n");

        sb.append("\n【电池与电源实时状态】\n");
        appendBattery(context, sb);

        sb.append("\n【屏幕与高刷档位】\n");
        appendScreen(context, sb);

        sb.append("\n【处理器与内存】\n");
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mem);
            long used = Math.max(0, mem.totalMem - mem.availMem);
            int usedPct = mem.totalMem > 0 ? (int) Math.round(used * 100.0 / mem.totalMem) : 0;
            sb.append("物理内存：已用 ").append(SizeFmt.bytes(used)).append(" / 总计 ").append(SizeFmt.bytes(mem.totalMem))
                    .append("（占用 ").append(usedPct).append("%，可用 ").append(SizeFmt.bytes(mem.availMem)).append("）\n");
            sb.append("低内存阈值：").append(SizeFmt.bytes(mem.threshold))
                    .append("（当前低内存告警：").append(mem.lowMemory ? "是" : "否").append("）\n");
            sb.append("JVM 堆上限：常规 ").append(am.getMemoryClass()).append(" MB / 大堆 ").append(am.getLargeMemoryClass()).append(" MB\n");
        }
        sb.append("可用 CPU 核心数：").append(Runtime.getRuntime().availableProcessors()).append(" 核\n");

        sb.append("\n【存储空间】\n");
        appendStorage(sb, Environment.getDataDirectory().getAbsolutePath(), "内部数据分区");
        appendStorage(sb, Environment.getExternalStorageDirectory().getAbsolutePath(), "共享存储空间");

        sb.append("\n【当前活跃网络链路】\n");
        appendNetwork(context, sb);

        sb.append("\n【物理传感器清单】\n");
        appendSensors(context, sb);

        sb.append("\n【关键硬件特性支持】\n");
        appendFeatures(context, sb);
        return sb.toString();
    }

    private static void appendBattery(Context context, StringBuilder sb) {
        try {
            Intent sticky = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky == null) {
                sb.append("未获取到电池广播状态\n");
                return;
            }
            int level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int pct = (level >= 0 && scale > 0) ? Math.round(level * 100f / scale) : -1;
            int status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int tempTenths = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
            int voltageMv = sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
            int health = sticky.getIntExtra(BatteryManager.EXTRA_HEALTH, -1);
            String tech = sticky.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);

            String statusStr = switch (status) {
                case BatteryManager.BATTERY_STATUS_CHARGING -> "正在充电";
                case BatteryManager.BATTERY_STATUS_FULL -> "已充满";
                case BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中";
                case BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未充电";
                default -> "未知";
            };
            String plugStr = switch (plugged) {
                case BatteryManager.BATTERY_PLUGGED_AC -> "交流充电器 (AC)";
                case BatteryManager.BATTERY_PLUGGED_USB -> "USB 接口";
                case BatteryManager.BATTERY_PLUGGED_WIRELESS -> "无线充电";
                case 0 -> "电池供电";
                default -> "外部电源";
            };
            String healthStr = switch (health) {
                case BatteryManager.BATTERY_HEALTH_GOOD -> "良好";
                case BatteryManager.BATTERY_HEALTH_OVERHEAT -> "过热";
                case BatteryManager.BATTERY_HEALTH_DEAD -> "老化严重";
                case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "过压";
                case BatteryManager.BATTERY_HEALTH_COLD -> "低温";
                default -> "未知";
            };

            sb.append("当前电量：").append(pct >= 0 ? pct + "%" : "未知")
                    .append("（").append(statusStr).append(" · ").append(plugStr).append("）\n");
            if (tempTenths > 0) {
                sb.append(String.format(Locale.CHINA, "电池温度：%.1f ℃", tempTenths / 10.0));
                if (voltageMv > 0) sb.append("  |  电压：").append(voltageMv).append(" mV");
                sb.append('\n');
            }
            BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                long currentNowUa = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                int chargeCounterUah = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                if (currentNowUa != Long.MIN_VALUE && currentNowUa != 0) {
                    sb.append(String.format(Locale.CHINA, "实时电流：%.1f mA", currentNowUa / 1000.0));
                    if (chargeCounterUah > 0) {
                        sb.append(String.format(Locale.CHINA, "  |  剩余库仑容量：%.0f mAh", chargeCounterUah / 1000.0));
                    }
                    sb.append('\n');
                }
            }
            sb.append("健康状态：").append(healthStr)
                    .append("  |  电芯工艺：").append(orUnknown(tech)).append('\n');
        } catch (RuntimeException ex) {
            sb.append("读取电池信息异常：").append(ex.getClass().getSimpleName()).append('\n');
        }
    }

    private static void appendScreen(Context context, StringBuilder sb) {
        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            sb.append("无法获取窗口服务\n");
            return;
        }
        Display display = wm.getDefaultDisplay();
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        sb.append("物理分辨率：").append(metrics.widthPixels).append(" × ").append(metrics.heightPixels).append(" px\n");
        sb.append("像素密度：").append(metrics.densityDpi).append(" dpi")
                .append("（density ").append(String.format(Locale.US, "%.2f", metrics.density))
                .append("，xdpi/ydpi ").append(String.format(Locale.US, "%.1f/%.1f", metrics.xdpi, metrics.ydpi)).append("）\n");

        DisplayMetrics logical = context.getResources().getDisplayMetrics();
        sb.append("可用窗口尺寸：").append(Math.round(logical.widthPixels / logical.density))
                .append(" × ").append(Math.round(logical.heightPixels / logical.density)).append(" dp\n");
        sb.append(String.format(Locale.US, "当前实时刷新率：%.1f Hz\n", display.getRefreshRate()));

        Display.Mode[] modes = display.getSupportedModes();
        if (modes != null && modes.length > 0) {
            sb.append("硬件支持的显示档位（").append(modes.length).append(" 档）：");
            for (int i = 0; i < Math.min(modes.length, 6); i++) {
                Display.Mode m = modes[i];
                sb.append(i == 0 ? " " : " / ")
                        .append(m.getPhysicalWidth()).append('×').append(m.getPhysicalHeight())
                        .append('@').append(Math.round(m.getRefreshRate())).append("Hz");
            }
            if (modes.length > 6) sb.append(" …");
            sb.append('\n');
        }
        if (Build.VERSION.SDK_INT >= 26) {
            sb.append("广色域支持：").append(display.isWideColorGamut() ? "支持" : "不支持")
                    .append("  |  HDR 支持：").append(display.isHdr() ? "支持" : "不支持").append('\n');
        }
    }

    private static void appendNetwork(Context context, StringBuilder sb) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                sb.append("网络服务不可用\n");
                return;
            }
            Network active = cm.getActiveNetwork();
            if (active == null) {
                sb.append("当前无活跃网络连接\n");
                return;
            }
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            LinkProperties lp = cm.getLinkProperties(active);
            if (caps != null) {
                List<String> transports = new java.util.ArrayList<>();
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.add("Wi-Fi");
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.add("蜂窝数据");
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.add("以太网");
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.add("VPN 隧道");
                sb.append("传输类型：").append(transports.isEmpty() ? "其他" : String.join(" + ", transports))
                        .append("（已验证联网：").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? "是" : "否").append("）\n");
            }
            if (lp != null) {
                sb.append("网卡名称：").append(orUnknown(lp.getInterfaceName()));
                if (Build.VERSION.SDK_INT >= 29 && lp.getMtu() > 0) {
                    sb.append("（MTU ").append(lp.getMtu()).append("）");
                }
                sb.append('\n');
                for (LinkAddress addr : lp.getLinkAddresses()) {
                    sb.append("本机地址：").append(addr.toString()).append('\n');
                }
                for (RouteInfo route : lp.getRoutes()) {
                    if (route.isDefaultRoute() && route.getGateway() != null) {
                        sb.append("默认网关：").append(route.getGateway().getHostAddress()).append('\n');
                    }
                }
                List<InetAddress> dnsList = lp.getDnsServers();
                if (!dnsList.isEmpty()) {
                    sb.append("系统 DNS：");
                    for (int i = 0; i < dnsList.size(); i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(dnsList.get(i).getHostAddress());
                    }
                    sb.append('\n');
                }
            }
        } catch (RuntimeException ex) {
            sb.append("读取网络链路异常：").append(ex.getClass().getSimpleName()).append('\n');
        }
    }

    private static void appendSensors(Context context, StringBuilder sb) {
        SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) {
            sb.append("传感器服务不可用\n");
            return;
        }
        List<Sensor> sensors = sm.getSensorList(Sensor.TYPE_ALL);
        sb.append("已注册传感器总数：").append(sensors.size()).append(" 个\n");
        int limit = Math.min(20, sensors.size());
        for (int i = 0; i < limit; i++) {
            Sensor s = sensors.get(i);
            sb.append("  • ").append(s.getName())
                    .append("（").append(orUnknown(s.getVendor()))
                    .append(String.format(Locale.US, ", %.2f mA）\n", s.getPower()));
        }
        if (sensors.size() > limit) {
            sb.append("  …其余 ").append(sensors.size() - limit).append(" 个虚拟/复合传感器已省略\n");
        }
    }

    private static void appendStorage(StringBuilder sb, String path, String label) {
        try {
            StatFs stat = new StatFs(path);
            long total = stat.getTotalBytes();
            long free = stat.getAvailableBytes();
            sb.append(label).append("：总计 ").append(SizeFmt.bytes(total))
                    .append("，可用 ").append(SizeFmt.bytes(free))
                    .append("（").append(total > 0 ? Math.round(free * 100.0 / total) : 0).append("% 可用）\n");
        } catch (RuntimeException ex) {
            sb.append(label).append("：无法读取（").append(ex.getClass().getSimpleName()).append("）\n");
        }
    }

    private static void appendFeatures(Context context, StringBuilder sb) {
        PackageManager pm = context.getPackageManager();
        FeatureInfo[] features = pm.getSystemAvailableFeatures();
        int named = 0;
        if (features != null) {
            for (FeatureInfo info : features) if (info.name != null) named++;
        }
        sb.append("系统声明特性：共 ").append(features == null ? 0 : features.length).append(" 项（具名 ").append(named).append(" 项）\n");
        String[] interesting = {
                PackageManager.FEATURE_CAMERA_ANY,
                PackageManager.FEATURE_CAMERA_FLASH,
                PackageManager.FEATURE_BLUETOOTH_LE,
                PackageManager.FEATURE_WIFI,
                PackageManager.FEATURE_WIFI_DIRECT,
                PackageManager.FEATURE_NFC,
                PackageManager.FEATURE_LOCATION_GPS,
                PackageManager.FEATURE_SENSOR_GYROSCOPE,
                PackageManager.FEATURE_SENSOR_COMPASS,
                PackageManager.FEATURE_SENSOR_BAROMETER,
                PackageManager.FEATURE_SENSOR_STEP_COUNTER,
                PackageManager.FEATURE_USB_HOST,
                PackageManager.FEATURE_FINGERPRINT,
                PackageManager.FEATURE_TELEPHONY,
        };
        for (String name : interesting) {
            sb.append(pm.hasSystemFeature(name) ? "  ✓ " : "  ✗ ").append(shortName(name)).append("\n");
        }
    }

    private static String shortName(String feature) {
        int dot = feature.lastIndexOf('.');
        return dot >= 0 ? feature.substring(dot + 1) : feature;
    }

    private static String formatDuration(long ms) {
        long sec = ms / 1000;
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        return String.format(Locale.CHINA, "%d小时%02d分%02d秒", h, m, s);
    }

    private static String deviceType() {
        int smallestWidth = android.content.res.Resources.getSystem().getConfiguration().smallestScreenWidthDp;
        return smallestWidth >= 600
                ? "平板/折叠大屏（smallestWidth " + smallestWidth + "dp）"
                : "手机（smallestWidth " + smallestWidth + "dp）";
    }

    @SuppressWarnings("HardwareIds")
    private static String androidId(Context context) {
        try {
            String id = android.provider.Settings.Secure.getString(
                    context.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
            return id == null ? "不可用" : id;
        } catch (RuntimeException ex) {
            return "不可用（" + ex.getClass().getSimpleName() + "）";
        }
    }

    private static String orUnknown(String value) {
        return value == null || value.isEmpty() ? "未知" : value;
    }
}
