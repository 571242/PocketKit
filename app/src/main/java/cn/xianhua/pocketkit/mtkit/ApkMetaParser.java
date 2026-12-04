package cn.xianhua.pocketkit.mtkit;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK 全维度深度元数据提取引擎。
 * 同时支持任意未安装的本地 .apk 文件与本机已安装应用，
 * 结合 PackageManager、ZIP 条目扫描、纯 Java V1/V2/V3 签名验证器与 AXML 反编译兜底提取。
 */
public final class ApkMetaParser {
    private static final Map<String, String> PERMISSION_HINTS = new HashMap<>();
    static {
        PERMISSION_HINTS.put("android.permission.INTERNET", "访问互联网");
        PERMISSION_HINTS.put("android.permission.ACCESS_NETWORK_STATE", "查看网络连接状态");
        PERMISSION_HINTS.put("android.permission.ACCESS_WIFI_STATE", "查看 Wi-Fi 状态");
        PERMISSION_HINTS.put("android.permission.CHANGE_WIFI_STATE", "更改 Wi-Fi 连接状态");
        PERMISSION_HINTS.put("android.permission.CAMERA", "拍摄照片和录制视频 [敏感]");
        PERMISSION_HINTS.put("android.permission.RECORD_AUDIO", "录制麦克风音频 [敏感]");
        PERMISSION_HINTS.put("android.permission.ACCESS_FINE_LOCATION", "获取精确地理位置 [敏感]");
        PERMISSION_HINTS.put("android.permission.ACCESS_COARSE_LOCATION", "获取大致地理位置 [敏感]");
        PERMISSION_HINTS.put("android.permission.ACCESS_BACKGROUND_LOCATION", "后台持续访问位置 [高危]");
        PERMISSION_HINTS.put("android.permission.READ_EXTERNAL_STORAGE", "读取共享外部存储");
        PERMISSION_HINTS.put("android.permission.WRITE_EXTERNAL_STORAGE", "写入共享外部存储");
        PERMISSION_HINTS.put("android.permission.MANAGE_EXTERNAL_STORAGE", "所有文件访问权限 [高危]");
        PERMISSION_HINTS.put("android.permission.READ_MEDIA_IMAGES", "读取相册图片");
        PERMISSION_HINTS.put("android.permission.READ_MEDIA_VIDEO", "读取视频文件");
        PERMISSION_HINTS.put("android.permission.READ_MEDIA_AUDIO", "读取音频文件");
        PERMISSION_HINTS.put("android.permission.REQUEST_INSTALL_PACKAGES", "请求安装应用包 [高危]");
        PERMISSION_HINTS.put("android.permission.REQUEST_DELETE_PACKAGES", "请求卸载应用包");
        PERMISSION_HINTS.put("android.permission.QUERY_ALL_PACKAGES", "读取本机全部已装应用列表 [敏感]");
        PERMISSION_HINTS.put("android.permission.SYSTEM_ALERT_WINDOW", "显示在其他应用上层（悬浮窗） [敏感]");
        PERMISSION_HINTS.put("android.permission.BIND_ACCESSIBILITY_SERVICE", "无障碍辅助服务绑定 [高危]");
        PERMISSION_HINTS.put("android.permission.BIND_VPN_SERVICE", "本地 VPN 隧道服务");
        PERMISSION_HINTS.put("android.permission.READ_PHONE_STATE", "读取手机状态与设备标识 [敏感]");
        PERMISSION_HINTS.put("android.permission.READ_CONTACTS", "读取通讯录联系人 [敏感]");
        PERMISSION_HINTS.put("android.permission.SEND_SMS", "发送短信 [高危]");
        PERMISSION_HINTS.put("android.permission.READ_SMS", "读取短信内容 [高危]");
        PERMISSION_HINTS.put("android.permission.RECEIVE_BOOT_COMPLETED", "开机自动启动");
        PERMISSION_HINTS.put("android.permission.FOREGROUND_SERVICE", "运行前台服务");
        PERMISSION_HINTS.put("android.permission.POST_NOTIFICATIONS", "发送系统通知");
        PERMISSION_HINTS.put("android.permission.VIBRATE", "控制振动器");
        PERMISSION_HINTS.put("android.permission.WAKE_LOCK", "防止处理器休眠");
        PERMISSION_HINTS.put("android.permission.SCHEDULE_EXACT_ALARM", "设置精确闹钟");
        PERMISSION_HINTS.put("android.permission.WRITE_SETTINGS", "修改系统设置 [敏感]");
    }

    private ApkMetaParser() {}

    /** 解析结果全量模型 */
    public static final class ApkMeta {
        public final File apkFile;
        public final boolean temporaryStaged;
        public final boolean installedTarget;
        public final Drawable icon;
        public final String appName;
        public final String packageName;
        public final String versionName;
        public final long versionCode;
        public final int minSdk;
        public final int targetSdk;
        public final int compileSdk;
        public final long fileSize;
        public final String md5;
        public final String sha1;
        public final String sha256;
        public final String installedComparison;
        public final String installTimeInfo;
        public final int dexCount;
        public final long dexTotalBytes;
        public final int totalEntries;
        public final boolean hasResourcesArsc;
        public final Map<String, Integer> abiSoCounts;
        public final ApkSignatureVerifier.SignatureReport signature;
        public final List<String> permissions;
        public final List<String> activities;
        public final List<String> services;
        public final List<String> receivers;
        public final List<String> providers;
        public final String decompiledManifest;

        ApkMeta(File apkFile, boolean temporaryStaged, boolean installedTarget, Drawable icon,
                String appName, String packageName, String versionName, long versionCode,
                int minSdk, int targetSdk, int compileSdk, long fileSize,
                String md5, String sha1, String sha256, String installedComparison,
                String installTimeInfo, int dexCount, long dexTotalBytes, int totalEntries,
                boolean hasResourcesArsc, Map<String, Integer> abiSoCounts,
                ApkSignatureVerifier.SignatureReport signature, List<String> permissions,
                List<String> activities, List<String> services, List<String> receivers,
                List<String> providers, String decompiledManifest) {
            this.apkFile = apkFile;
            this.temporaryStaged = temporaryStaged;
            this.installedTarget = installedTarget;
            this.icon = icon;
            this.appName = appName;
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.minSdk = minSdk;
            this.targetSdk = targetSdk;
            this.compileSdk = compileSdk;
            this.fileSize = fileSize;
            this.md5 = md5;
            this.sha1 = sha1;
            this.sha256 = sha256;
            this.installedComparison = installedComparison;
            this.installTimeInfo = installTimeInfo;
            this.dexCount = dexCount;
            this.dexTotalBytes = dexTotalBytes;
            this.totalEntries = totalEntries;
            this.hasResourcesArsc = hasResourcesArsc;
            this.abiSoCounts = abiSoCounts;
            this.signature = signature;
            this.permissions = permissions;
            this.activities = activities;
            this.services = services;
            this.receivers = receivers;
            this.providers = providers;
            this.decompiledManifest = decompiledManifest;
        }
    }

    /** 解析已安装应用 */
    public static ApkMeta parseInstalled(Context context, String packageName) throws Exception {
        PackageManager pm = context.getPackageManager();
        int flags = PackageManager.GET_PERMISSIONS
                | PackageManager.GET_ACTIVITIES
                | PackageManager.GET_SERVICES
                | PackageManager.GET_RECEIVERS
                | PackageManager.GET_PROVIDERS;
        PackageInfo pkgInfo;
        try {
            pkgInfo = pm.getPackageInfo(packageName, flags);
        } catch (Exception fallback) {
            pkgInfo = pm.getPackageInfo(packageName, 0);
        }
        ApplicationInfo appInfo = pkgInfo.applicationInfo;
        File baseApk = (appInfo != null && appInfo.sourceDir != null) ? new File(appInfo.sourceDir) : null;
        if (baseApk == null || !baseApk.isFile()) {
            throw new IllegalStateException("系统未返回可读的基础 APK 路径：" + packageName);
        }
        return parseInternal(context, baseApk, false, true, pkgInfo);
    }

    /** 解析本地 APK 文件 */
    public static ApkMeta parseApkFile(Context context, File apkFile, boolean temporaryStaged) throws Exception {
        PackageManager pm = context.getPackageManager();
        int flags = PackageManager.GET_PERMISSIONS
                | PackageManager.GET_ACTIVITIES
                | PackageManager.GET_SERVICES
                | PackageManager.GET_RECEIVERS
                | PackageManager.GET_PROVIDERS;
        PackageInfo archiveInfo = null;
        try {
            archiveInfo = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (archiveInfo == null) {
                archiveInfo = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
            }
        } catch (Throwable ignored) {
        }
        return parseInternal(context, apkFile, temporaryStaged, false, archiveInfo);
    }

    private static ApkMeta parseInternal(Context context, File apkFile, boolean temporaryStaged,
                                         boolean installedTarget, PackageInfo pmInfo) throws Exception {
        PackageManager pm = context.getPackageManager();
        Drawable icon = null;
        String appName = "";
        String packageName = "";
        String versionName = "";
        long versionCode = 0L;
        int minSdk = 0;
        int targetSdk = 0;
        int compileSdk = 0;

        Set<String> perms = new LinkedHashSet<>();
        Set<String> acts = new LinkedHashSet<>();
        Set<String> svcs = new LinkedHashSet<>();
        Set<String> rcvs = new LinkedHashSet<>();
        Set<String> prvs = new LinkedHashSet<>();

        if (pmInfo != null) {
            packageName = pmInfo.packageName == null ? "" : pmInfo.packageName;
            versionName = pmInfo.versionName == null ? "" : pmInfo.versionName;
            versionCode = Build.VERSION.SDK_INT >= 28 ? pmInfo.getLongVersionCode() : pmInfo.versionCode;
            ApplicationInfo app = pmInfo.applicationInfo;
            if (app != null) {
                if (!installedTarget) {
                    app.sourceDir = apkFile.getAbsolutePath();
                    app.publicSourceDir = apkFile.getAbsolutePath();
                }
                try {
                    CharSequence label = app.loadLabel(pm);
                    if (label != null) appName = label.toString();
                } catch (Throwable ignored) {
                }
                try {
                    icon = app.loadIcon(pm);
                } catch (Throwable ignored) {
                }
                minSdk = app.minSdkVersion;
                targetSdk = app.targetSdkVersion;
                if (compileSdk == 0 && Build.VERSION.SDK_INT >= 31) {
                    compileSdk = app.compileSdkVersion;
                }
            }
            if (pmInfo.requestedPermissions != null) {
                Collections.addAll(perms, pmInfo.requestedPermissions);
            }
            if (pmInfo.activities != null) {
                for (ActivityInfo a : pmInfo.activities) if (a != null && a.name != null) acts.add(a.name);
            }
            if (pmInfo.services != null) {
                for (ServiceInfo s : pmInfo.services) if (s != null && s.name != null) svcs.add(s.name);
            }
            if (pmInfo.receivers != null) {
                for (ActivityInfo r : pmInfo.receivers) if (r != null && r.name != null) rcvs.add(r.name);
            }
            if (pmInfo.providers != null) {
                for (ProviderInfo p : pmInfo.providers) if (p != null && p.name != null) prvs.add(p.name);
            }
        }

        // 扫描 ZIP 包体结构并提取 AndroidManifest.xml 反编译
        int dexCount = 0;
        long dexBytes = 0L;
        int entryCount = 0;
        boolean hasArsc = false;
        Map<String, Integer> abiMap = new LinkedHashMap<>();
        String manifestXml = "";

        try (ZipFile zf = new ZipFile(apkFile)) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("解析已取消");
                }
                ZipEntry entry = entries.nextElement();
                entryCount++;
                String name = entry.getName();
                if ("resources.arsc".equals(name)) {
                    hasArsc = true;
                } else if (!name.contains("/") && name.startsWith("classes") && name.endsWith(".dex")) {
                    dexCount++;
                    if (entry.getSize() > 0) dexBytes += entry.getSize();
                } else if (name.startsWith("lib/") && name.endsWith(".so") && !entry.isDirectory()) {
                    int secondSlash = name.indexOf('/', 4);
                    if (secondSlash > 4) {
                        String abi = name.substring(4, secondSlash);
                        abiMap.put(abi, abiMap.getOrDefault(abi, 0) + 1);
                    }
                }
            }

            ZipEntry manifestEntry = zf.getEntry("AndroidManifest.xml");
            if (manifestEntry != null && !manifestEntry.isDirectory() && manifestEntry.getSize() <= 16 * 1024 * 1024) {
                try (InputStream in = zf.getInputStream(manifestEntry)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    MtSources.copyBounded(in, bos, 16 * 1024 * 1024);
                    byte[] rawManifest = bos.toByteArray();
                    if (AxmlDecompiler.isBinaryXml(rawManifest)) {
                        manifestXml = AxmlDecompiler.decompile(rawManifest);
                    } else {
                        manifestXml = new String(rawManifest, java.nio.charset.StandardCharsets.UTF_8);
                    }
                } catch (Exception ex) {
                    manifestXml = "<!-- AndroidManifest.xml 反编译异常：" + ex.getMessage() + " -->";
                }
            }
        }

        // 若系统 PackageArchiveInfo 缺失部分字段，直接从反编译出的 Manifest XML 兜底补齐
        if (!manifestXml.isEmpty() && !manifestXml.startsWith("<!--")) {
            if (packageName.isEmpty()) {
                packageName = extractAttr(manifestXml, "manifest", "package");
            }
            if (versionName.isEmpty()) {
                versionName = extractAttr(manifestXml, "manifest", "android:versionName");
            }
            if (versionCode == 0L) {
                versionCode = parseLongSafe(extractAttr(manifestXml, "manifest", "android:versionCode"));
            }
            if (compileSdk == 0) {
                compileSdk = (int) parseLongSafe(extractAttr(manifestXml, "manifest", "android:compileSdkVersion"));
            }
            if (minSdk == 0) {
                minSdk = (int) parseLongSafe(extractAttr(manifestXml, "uses-sdk", "android:minSdkVersion"));
            }
            if (targetSdk == 0) {
                targetSdk = (int) parseLongSafe(extractAttr(manifestXml, "uses-sdk", "android:targetSdkVersion"));
            }
            if (perms.isEmpty()) {
                extractTagNames(manifestXml, "uses-permission", packageName, perms);
            }
            if (acts.isEmpty()) {
                extractTagNames(manifestXml, "activity", packageName, acts);
            }
            if (svcs.isEmpty()) {
                extractTagNames(manifestXml, "service", packageName, svcs);
            }
            if (rcvs.isEmpty()) {
                extractTagNames(manifestXml, "receiver", packageName, rcvs);
            }
            if (prvs.isEmpty()) {
                extractTagNames(manifestXml, "provider", packageName, prvs);
            }
        }

        if (appName.isEmpty()) {
            appName = packageName.isEmpty() ? apkFile.getName() : packageName;
        }
        if (versionName.isEmpty()) {
            versionName = "未知";
        }

        // 本机安装对比与安装时间
        String installedCompare = "未安装";
        String installTime = "";
        if (!packageName.isEmpty()) {
            try {
                PackageInfo installed = pm.getPackageInfo(packageName, 0);
                long instCode = Build.VERSION.SDK_INT >= 28 ? installed.getLongVersionCode() : installed.versionCode;
                String instVer = installed.versionName == null ? "?" : installed.versionName;
                if (installedTarget) {
                    boolean sys = installed.applicationInfo != null
                            && (installed.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    installedCompare = sys ? "本机系统应用（已安装）" : "本机用户应用（已安装）";
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT);
                    installTime = "首次安装：" + sdf.format(new Date(installed.firstInstallTime))
                            + " · 最近更新：" + sdf.format(new Date(installed.lastUpdateTime));
                } else if (versionCode > instCode) {
                    installedCompare = "可覆盖升级（本机已装 " + instVer + " [" + instCode + "]）";
                } else if (versionCode == instCode) {
                    installedCompare = "与本机已装同版本（" + instVer + " [" + instCode + "]）";
                } else {
                    installedCompare = "低于本机已装版本（本机 " + instVer + " [" + instCode + "]，降级安装需先卸载）";
                }
            } catch (PackageManager.NameNotFoundException notInstalled) {
                installedCompare = "本机尚未安装";
            } catch (Throwable ignored) {
            }
        }

        // 计算 APK 文件哈希（超过 512MB 时跳过全量哈希并在 UI 注明，保证秒开）
        long fileSize = apkFile.length();
        String md5 = "体积超过 512 MB，已跳过自动全量校验";
        String sha1 = md5;
        String sha256 = md5;
        if (fileSize <= 512L * 1024 * 1024) {
            MessageDigest dMd5 = MessageDigest.getInstance("MD5");
            MessageDigest dSha1 = MessageDigest.getInstance("SHA-1");
            MessageDigest dSha256 = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            try (InputStream in = new FileInputStream(apkFile)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException("解析已取消");
                    }
                    dMd5.update(buf, 0, n);
                    dSha1.update(buf, 0, n);
                    dSha256.update(buf, 0, n);
                }
            }
            md5 = ApkSignatureVerifier.hexPlain(dMd5.digest());
            sha1 = ApkSignatureVerifier.hexPlain(dSha1.digest());
            sha256 = ApkSignatureVerifier.hexPlain(dSha256.digest());
        }

        ApkSignatureVerifier.SignatureReport sig = ApkSignatureVerifier.inspect(apkFile);

        return new ApkMeta(
                apkFile, temporaryStaged, installedTarget, icon,
                appName, packageName, versionName, versionCode,
                minSdk, targetSdk, compileSdk, fileSize,
                md5, sha1, sha256, installedCompare, installTime,
                dexCount, dexBytes, entryCount, hasArsc, abiMap, sig,
                new ArrayList<>(perms), new ArrayList<>(acts),
                new ArrayList<>(svcs), new ArrayList<>(rcvs),
                new ArrayList<>(prvs), manifestXml
        );
    }

    /** 将 API 级别格式化为带 Android 系统代号的可读文本 */
    public static String formatSdk(int api) {
        if (api <= 0) return "未知";
        String ver;
        switch (api) {
            case 21: ver = "Android 5.0"; break;
            case 22: ver = "Android 5.1"; break;
            case 23: ver = "Android 6.0"; break;
            case 24: ver = "Android 7.0"; break;
            case 25: ver = "Android 7.1"; break;
            case 26: ver = "Android 8.0"; break;
            case 27: ver = "Android 8.1"; break;
            case 28: ver = "Android 9"; break;
            case 29: ver = "Android 10"; break;
            case 30: ver = "Android 11"; break;
            case 31: ver = "Android 12"; break;
            case 32: ver = "Android 12L"; break;
            case 33: ver = "Android 13"; break;
            case 34: ver = "Android 14"; break;
            case 35: ver = "Android 15"; break;
            case 36: ver = "Android 16"; break;
            default: ver = "API " + api; break;
        }
        return api + " (" + ver + ")";
    }

    /** 获取权限中文简注，若未知则返回空字符串 */
    public static String describePermission(String perm) {
        if (perm == null) return "";
        String exact = PERMISSION_HINTS.get(perm);
        if (exact != null) return exact;
        if (perm.startsWith("android.permission.FOREGROUND_SERVICE_")) {
            return "专项前台服务权限（" + perm.substring("android.permission.FOREGROUND_SERVICE_".length()) + "）";
        }
        return "";
    }

    /** 将 Drawable 图标编码为高清 PNG 字节数组 */
    public static byte[] renderIconPng(Drawable icon) throws Exception {
        if (icon == null) {
            throw new IllegalStateException("该 APK 没有可导出的应用图标");
        }
        int w = icon.getIntrinsicWidth() > 0 ? Math.min(512, Math.max(192, icon.getIntrinsicWidth())) : 256;
        int h = icon.getIntrinsicHeight() > 0 ? Math.min(512, Math.max(192, icon.getIntrinsicHeight())) : 256;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            icon.setBounds(0, 0, w, h);
            icon.draw(canvas);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IllegalStateException("图标 PNG 压缩失败");
            }
            return out.toByteArray();
        } finally {
            bmp.recycle();
        }
    }

    private static String extractAttr(String xml, String tag, String attr) {
        Pattern p = Pattern.compile("<" + Pattern.quote(tag) + "\\b[^>]*?\\b"
                + Pattern.quote(attr) + "=\"([^\"]*)\"", Pattern.DOTALL);
        Matcher m = p.matcher(xml);
        return m.find() ? m.group(1) : "";
    }

    private static void extractTagNames(String xml, String tag, String pkg, Set<String> out) {
        Pattern p = Pattern.compile("<" + Pattern.quote(tag) + "\\b[^>]*?\\bandroid:name=\"([^\"]+)\"", Pattern.DOTALL);
        Matcher m = p.matcher(xml);
        while (m.find()) {
            String v = m.group(1);
            if (v == null || v.isEmpty()) continue;
            if (!"uses-permission".equals(tag) && v.startsWith(".") && !pkg.isEmpty()) {
                v = pkg + v;
            }
            out.add(v);
        }
    }

    private static long parseLongSafe(String s) {
        if (s == null || s.isEmpty()) return 0L;
        try {
            return s.startsWith("0x") ? Long.parseUnsignedLong(s.substring(2), 16) : Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
