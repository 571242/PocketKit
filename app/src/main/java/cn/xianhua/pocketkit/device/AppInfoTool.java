package cn.xianhua.pocketkit.device;


import cn.xianhua.pocketkit.UiLifecycle;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.core.SizeFmt;

/**
 * 075 应用管理：自动枚举已装应用（含无桌面图标的系统/框架组件）、实时检索过滤、
 * 一键联动 MtKit APK 深度透视仪（签名指纹 + AXML 反编译）、SAF 公共目录导出与系统分享。
 */
public final class AppInfoTool {

    private static final String EXPORT_FOLDER = "export";
    private static final int MAX_RENDER_COUNT = 120;
    private static final int ICON_CACHE_CAPACITY = 256;
    private static final int ICON_LOADER_THREADS = 2;
    private static final long SEARCH_DEBOUNCE_MS = 150L;

    /**
     * Pure-Java bounded LRU cache and generation-aware asynchronous loader for app icons.
     * Returns cached values synchronously on hits and offloads misses to an injected executor,
     * skipping stale tasks when a newer render generation has started.
     */
    static final class IconCacheLoader<V> {
        interface ValueLoader<V> {
            V load(String key) throws Exception;
        }

        interface ValueCallback<V> {
            void onLoaded(String key, long generation, V value);
        }

        private final Map<String, V> cache;
        private final ExecutorService executor;
        private final AtomicLong generation = new AtomicLong();

        IconCacheLoader(int maxEntries, ExecutorService executor) {
            if (maxEntries <= 0) {
                throw new IllegalArgumentException("maxEntries must be positive");
            }
            if (executor == null) {
                throw new IllegalArgumentException("executor must not be null");
            }
            this.executor = executor;
            this.cache = new LinkedHashMap<String, V>(Math.min(maxEntries, 32), 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                    return size() > maxEntries;
                }
            };
        }

        long nextGeneration() {
            return generation.incrementAndGet();
        }

        long currentGeneration() {
            return generation.get();
        }

        void clear() {
            synchronized (cache) {
                cache.clear();
            }
        }

        int cacheSize() {
            synchronized (cache) {
                return cache.size();
            }
        }

        V getCached(String key) {
            if (key == null) return null;
            synchronized (cache) {
                return cache.get(key);
            }
        }

        V request(String key, long requestGeneration, ValueLoader<V> loader, ValueCallback<V> onLoaded) {
            if (key == null) return null;
            synchronized (cache) {
                V cached = cache.get(key);
                if (cached != null) {
                    return cached;
                }
            }
            if (requestGeneration != generation.get()) {
                return null;
            }
            try {
                executor.execute(() -> {
                    if (requestGeneration != generation.get()) return;
                    V value;
                    synchronized (cache) {
                        value = cache.get(key);
                    }
                    if (value == null) {
                        try {
                            value = loader.load(key);
                        } catch (Throwable ignored) {
                            return;
                        }
                        if (value == null) return;
                        if (requestGeneration != generation.get()) return;
                        synchronized (cache) {
                            cache.put(key, value);
                        }
                    }
                    if (requestGeneration != generation.get()) return;
                    if (onLoaded != null) {
                        onLoaded.onLoaded(key, requestGeneration, value);
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // Executor was shut down during Activity cleanup.
            }
            return null;
        }
    }

    private AppInfoTool() {}

    public static boolean supports(String id) {
        return "075".equals(id);
    }

    public static String limitation(String id) {
        return "075".equals(id)
                ? "支持查看用户应用、桌面应用及全部系统组件，支持 APK/图标另存为公共目录、系统分享与 APK 签名/Manifest 深度透视；卸载走系统标准确认界面，不提供需要 Root 的冻结或静默卸载。"
                : "";
    }

    /** 一条应用记录。 */
    public static final class AppEntry {
        public final String label;
        public final String packageName;
        public final String versionName;
        public final long versionCode;
        public final boolean system;
        public final boolean hasLauncher;
        public final boolean enabled;
        public final long firstInstallTime;
        public final long lastUpdateTime;
        public final int minSdk;
        public final int targetSdk;
        public final String installer;
        public final String apkPath;
        public final long apkSize;

        AppEntry(String label, String packageName, String versionName, long versionCode, boolean system,
                 boolean hasLauncher, boolean enabled, long firstInstallTime, long lastUpdateTime,
                 int minSdk, int targetSdk, String installer, String apkPath, long apkSize) {
            this.label = label;
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.system = system;
            this.hasLauncher = hasLauncher;
            this.enabled = enabled;
            this.firstInstallTime = firstInstallTime;
            this.lastUpdateTime = lastUpdateTime;
            this.minSdk = minSdk;
            this.targetSdk = targetSdk;
            this.installer = installer;
            this.apkPath = apkPath;
            this.apkSize = apkSize;
        }
    }

    /** 兼容既有调用：默认收集桌面可见应用。 */
    public static List<AppEntry> collect(Context context) {
        return collectAll(context, false);
    }

    /** 收集本机已安装应用；includeNonLauncher 为 true 时包含无桌面入口的框架与后台组件。 */
    public static List<AppEntry> collectAll(Context context, boolean includeNonLauncher) {
        PackageManager pm = context.getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<android.content.pm.ResolveInfo> resolved = pm.queryIntentActivities(launcher, 0);
        Set<String> launcherPkgs = new HashSet<>();
        for (android.content.pm.ResolveInfo info : resolved) {
            if (info.activityInfo != null && info.activityInfo.packageName != null) {
                launcherPkgs.add(info.activityInfo.packageName);
            }
        }
        List<AppEntry> result = new ArrayList<>();
        if (includeNonLauncher) {
            List<PackageInfo> packages = pm.getInstalledPackages(0);
            for (PackageInfo pkg : packages) {
                if (pkg == null || pkg.packageName == null) continue;
                AppEntry entry = buildEntry(pm, pkg, launcherPkgs.contains(pkg.packageName));
                if (entry != null) result.add(entry);
            }
        } else {
            for (String pkgName : launcherPkgs) {
                try {
                    PackageInfo pkg = pm.getPackageInfo(pkgName, 0);
                    AppEntry entry = buildEntry(pm, pkg, true);
                    if (entry != null) result.add(entry);
                } catch (Exception ignored) {}
            }
        }
        Collections.sort(result, (a, b) -> {
            if (a.system != b.system) return a.system ? 1 : -1;
            return a.label.compareToIgnoreCase(b.label);
        });
        return result;
    }

    private static AppEntry buildEntry(PackageManager pm, PackageInfo info, boolean hasLauncher) {
        ApplicationInfo app = info.applicationInfo;
        if (app == null) return null;
        String packageName = info.packageName;
        String label = String.valueOf(app.loadLabel(pm));
        long versionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        boolean system = (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                && (app.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
        String installer = null;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                installer = pm.getInstallSourceInfo(packageName).getInstallingPackageName();
            } catch (Exception ignored) {}
        } else {
            try {
                installer = pm.getInstallerPackageName(packageName);
            } catch (Exception ignored) {}
        }
        long size = 0L;
        if (app.sourceDir != null) {
            File f = new File(app.sourceDir);
            if (f.isFile()) size = f.length();
        }
        int minSdk = Build.VERSION.SDK_INT >= 24 ? app.minSdkVersion : 0;
        return new AppEntry(label, packageName,
                info.versionName == null ? "未知" : info.versionName, versionCode,
                system, hasLauncher, app.enabled, info.firstInstallTime, info.lastUpdateTime,
                minSdk, app.targetSdkVersion,
                installer == null ? "侧载或系统预装" : installer,
                app.sourceDir, size);
    }

    public static void build(Ui ui) {
        ui.note("支持实时检索名称与包名，一键深度透视 APK 签名指纹与反编译 AndroidManifest.xml，或通过系统选择器将安装包/图标另存到公共目录与直接分享。");

        final List<AppEntry> allPackages = new ArrayList<>();
        final boolean[] fullLoaded = {false};
        final TextView summary = ui.note("正在异步加载本机应用列表…");
        summary.setTextColor(ui.accent());

        final EditText keyword = ui.field("实时搜索（应用名或包名）", "例如 微信、相机 或 com.android");
        final Spinner filter = ui.select("筛选范围",
                "用户安装应用",
                "全部桌面应用（含系统桌面图标）",
                "仅系统桌面应用",
                "全部组件（含无图标系统/框架包）");

        final LinearLayout listHolder = new LinearLayout(ui.activity());
        listHolder.setOrientation(LinearLayout.VERTICAL);
        ui.body().addView(listHolder);

        final ExecutorService iconExecutor = Executors.newFixedThreadPool(ICON_LOADER_THREADS, r -> {
            Thread t = new Thread(r, "appinfo-icon-loader");
            t.setDaemon(true);
            return t;
        });
        final IconCacheLoader<Drawable> iconLoader = new IconCacheLoader<>(ICON_CACHE_CAPACITY, iconExecutor);

        final Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            final long renderGen = iconLoader.nextGeneration();
            String key = keyword.getText().toString().trim().toLowerCase(Locale.ROOT);
            int mode = filter.getSelectedItemPosition();
            listHolder.removeAllViews();
            int shown = 0;
            int matched = 0;
            for (AppEntry entry : allPackages) {
                if (mode == 0 && (entry.system || !entry.hasLauncher)) continue;
                if (mode == 1 && !entry.hasLauncher) continue;
                if (mode == 2 && (!entry.system || !entry.hasLauncher)) continue;
                if (!key.isEmpty()
                        && !entry.label.toLowerCase(Locale.ROOT).contains(key)
                        && !entry.packageName.toLowerCase(Locale.ROOT).contains(key)) {
                    continue;
                }
                matched++;
                if (shown >= MAX_RENDER_COUNT) continue;
                listHolder.addView(renderRow(ui, entry, iconLoader, renderGen), new LinearLayout.LayoutParams(-1, -2));
                shown++;
            }
            summary.setText(String.format(Locale.CHINA,
                    "已载入 %d 个包 · 匹配 %d 个%s",
                    allPackages.size(), matched,
                    matched > MAX_RENDER_COUNT ? "（展示前 " + MAX_RENDER_COUNT + " 个，请输入关键词过滤）" : ""));
        };

        final Runnable debouncedRefresh = () -> refresh[0].run();

        final Runnable loadTask = () -> {
            boolean needAll = filter.getSelectedItemPosition() == 3;
            iconLoader.nextGeneration();
            iconLoader.clear();
            summary.setText("正在读取系统包管理器…");
            ui.background(() -> {
                List<AppEntry> loaded = collectAll(ui.activity(), true);
                ui.activity().runOnUiThread(() -> {
                    Activity act = ui.activity();
                    if (act.isFinishing() || act.isDestroyed()) return;
                    keyword.removeCallbacks(debouncedRefresh);
                    allPackages.clear();
                    allPackages.addAll(loaded);
                    fullLoaded[0] = true;
                    refresh[0].run();
                    ui.show("应用列表已就绪（共 " + loaded.size() + " 个包）。点击任意应用的「APK透视」可查看签名证书与反编译清单。");
                });
            });
        };

        keyword.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                keyword.removeCallbacks(debouncedRefresh);
                keyword.postDelayed(debouncedRefresh, SEARCH_DEBOUNCE_MS);
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        filter.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (fullLoaded[0]) {
                    keyword.removeCallbacks(debouncedRefresh);
                    refresh[0].run();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        ui.addCleanup(() -> {
            keyword.removeCallbacks(debouncedRefresh);
            iconLoader.nextGeneration();
            iconLoader.clear();
            iconExecutor.shutdownNow();
        });

        ui.button("重新刷新应用列表", loadTask);
        // 进入页面自动触发首次异步加载
        loadTask.run();
    }

    private static Drawable cloneDrawable(Activity act, Drawable drawable) {
        if (drawable == null) return null;
        Drawable.ConstantState state = drawable.getConstantState();
        return state != null ? state.newDrawable(act.getResources()) : drawable;
    }

    private static View renderRow(Ui ui, AppEntry entry, IconCacheLoader<Drawable> iconLoader, long renderGen) {
        Activity act = ui.activity();
        int surfaceColor = Color.luminance(ui.ink()) > 0.5f ? Color.parseColor("#1B293E") : Color.WHITE;
        int outline = Color.argb(55, 128, 145, 175);

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(10));
        card.setBackground(ToolUi.fill(surfaceColor, ui.dp(16), outline, ui.dp(1)));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = ui.dp(8);
        card.setLayoutParams(cardLp);

        LinearLayout top = new LinearLayout(act);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        ImageView iconView = new ImageView(act);
        iconView.setContentDescription(entry.label + " 应用图标");
        iconView.setTag(entry.packageName);
        final PackageManager pm = act.getPackageManager();
        Drawable cachedIcon = iconLoader.request(
                entry.packageName,
                renderGen,
                pm::getApplicationIcon,
                (pkgName, loadedGen, icon) -> act.runOnUiThread(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    if (loadedGen != iconLoader.currentGeneration()) return;
                    if (!pkgName.equals(iconView.getTag())) return;
                    iconView.setImageDrawable(cloneDrawable(act, icon));
                }));
        if (cachedIcon != null) {
            iconView.setImageDrawable(cloneDrawable(act, cachedIcon));
        }
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42));
        iconLp.rightMargin = ui.dp(10);
        top.addView(iconView, iconLp);

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(act);
        String tag = entry.system ? " [系统]" : " [用户]";
        if (!entry.enabled) tag += " [已停用]";
        title.setText(entry.label + tag);
        ToolUi.text(title, ui.ink(), 15);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleCol.addView(title);

        TextView sub = new TextView(act);
        sub.setText(entry.packageName + "\n" + entry.versionName + " (" + entry.versionCode + ")"
                + " · API " + entry.minSdk + "→" + entry.targetSdk
                + (entry.apkSize > 0 ? " · " + SizeFmt.bytes(entry.apkSize) : ""));
        ToolUi.text(sub, ui.muted(), 12);
        sub.setTextIsSelectable(true);
        titleCol.addView(sub);

        top.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(top);

        HorizontalScrollView barScroll = new HorizontalScrollView(act);
        barScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout actions = new LinearLayout(act);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, ui.dp(8), 0, 0);

        addActionChip(ui, actions, "APK透视", true, () -> inspectApp(ui, entry));
        addActionChip(ui, actions, "另存APK", false, () -> saveApkAs(ui, entry));
        addActionChip(ui, actions, "分享APK", false, () -> shareApk(ui, entry));
        addActionChip(ui, actions, "另存图标", false, () -> saveIconAs(ui, entry));
        addActionChip(ui, actions, "系统详情", false, () -> openAppSettings(ui, entry));
        addActionChip(ui, actions, "复制包名", false, () -> {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("包名", entry.packageName));
                Toast.makeText(act, "已复制：" + entry.packageName, Toast.LENGTH_SHORT).show();
            }
        });
        if (!entry.system) {
            addActionChip(ui, actions, "卸载", false, () -> requestUninstall(ui, entry));
        }

        barScroll.addView(actions);
        card.addView(barScroll, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private static void addActionChip(Ui ui, LinearLayout row, String label, boolean highlight, Runnable action) {
        Activity act = ui.activity();
        int surfaceColor = Color.luminance(ui.ink()) > 0.5f ? Color.parseColor("#1B293E") : Color.WHITE;
        int outline = Color.argb(65, 128, 145, 175);
        Button btn = new Button(act);
        btn.setText(label);
        btn.setAllCaps(false);
        boolean danger = "卸载".equals(label);
        int bg = highlight ? ui.accent() : surfaceColor;
        int fg = highlight ? surfaceColor : danger ? Color.parseColor("#B3261E") : ui.accent();
        ToolUi.text(btn, fg, 12);
        btn.setMinHeight(ui.dp(48));
        btn.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        btn.setBackground(ToolUi.ripple(act, bg, ui.dp(10), highlight ? Color.TRANSPARENT : outline, highlight ? 0 : ui.dp(1)));
        btn.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, ui.dp(48));
        lp.rightMargin = ui.dp(6);
        row.addView(btn, lp);
    }

    /** 联动 MtKit.openInstalledAppInspector 深度透视签名与反编译 AXML；若不可用则回退展示完整详情弹窗。 */
    private static void inspectApp(Ui ui, AppEntry entry) {
        try {
            Class<?> mtKit = Class.forName("cn.xianhua.pocketkit.mtkit.MtKit");
            Class<?> actionsType = Class.forName("cn.xianhua.pocketkit.mtkit.MtKit$ApkHostActions");
            Method method = mtKit.getMethod("openInstalledAppInspector", Activity.class, String.class, actionsType);
            method.invoke(null, ui.activity(), entry.packageName, null);
            return;
        } catch (Throwable ignored) {
            // 若组件未加载则平滑展示本页详细报告弹窗
        }
        String details = renderDetails(entry);
        ui.show(details);
        new AlertDialog.Builder(ui.activity())
                .setTitle(entry.label)
                .setMessage(details)
                .setPositiveButton("复制详情", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) ui.activity().getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("应用详情", details));
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private static void saveApkAs(Ui ui, AppEntry entry) {
        File source = entry.apkPath == null ? null : new File(entry.apkPath);
        if (source == null || !source.isFile()) {
            ui.fail(new IOException("系统未提供该应用的基础 APK 路径，无法导出。"));
            return;
        }
        String fileName = sanitizeFileName(entry.label + "_" + entry.versionName + ".apk");
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/vnd.android.package-archive")
                .putExtra(Intent.EXTRA_TITLE, fileName);
        ui.requestActivityResult(create, (code, data) -> {
            if (code != Activity.RESULT_OK || data == null || data.getData() == null) {
                ui.show("已取消另存 APK。");
                return;
            }
            Uri dest = data.getData();
            ui.background(() -> {
                long total = 0;
                try (InputStream in = new FileInputStream(source);
                     OutputStream out = ui.activity().getContentResolver().openOutputStream(dest, "wt")) {
                    if (out == null) throw new IOException("无法打开所选保存位置的输出流。");
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                }
                final long written = total;
                UiLifecycle.runIfAlive(ui.activity(), () -> ui.show("已成功另存 APK（" + SizeFmt.bytes(written) + "）：\n" + fileName));
            });
        });
    }

    private static void shareApk(Ui ui, AppEntry entry) {
        File source = entry.apkPath == null ? null : new File(entry.apkPath);
        if (source == null || !source.isFile()) {
            ui.fail(new IOException("系统未提供该应用的 APK 路径，无法分享。"));
            return;
        }
        ui.background(() -> {
            File shareDir = new File(ui.activity().getCacheDir(), "manager-exports");
            if (!shareDir.exists() && !shareDir.mkdirs()) {
                throw new IOException("无法准备临时分享缓存目录。");
            }
            String safeName = sanitizeFileName(entry.label + "_" + entry.versionName + ".apk");
            File staged = new File(shareDir, safeName);
            long bytes = copy(source, staged);
            Uri contentUri = new Uri.Builder()
                    .scheme("content")
                    .authority(ui.activity().getPackageName() + ".manager.share")
                    .appendPath(staged.getName())
                    .build();
            UiLifecycle.runIfAlive(ui.activity(), () -> {
                Intent send = new Intent(Intent.ACTION_SEND)
                        .setType("application/vnd.android.package-archive")
                        .putExtra(Intent.EXTRA_STREAM, contentUri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setClipData(ClipData.newRawUri(safeName, contentUri));
                ui.activity().startActivity(Intent.createChooser(send, "分享安装包：" + entry.label + " (" + SizeFmt.bytes(bytes) + ")"));
                ui.show("已调起系统分享：" + safeName + "（" + SizeFmt.bytes(bytes) + "）");
            });
        });
    }

    private static void saveIconAs(Ui ui, AppEntry entry) {
        String fileName = sanitizeFileName(entry.label + "_icon.png");
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/png")
                .putExtra(Intent.EXTRA_TITLE, fileName);
        ui.requestActivityResult(create, (code, data) -> {
            if (code != Activity.RESULT_OK || data == null || data.getData() == null) {
                ui.show("已取消另存图标。");
                return;
            }
            Uri dest = data.getData();
            ui.background(() -> {
                Drawable drawable = ui.activity().getPackageManager().getApplicationIcon(entry.packageName);
                int intrinsic = drawable.getIntrinsicWidth() > 0 ? drawable.getIntrinsicWidth() : 256;
                final int size = Math.max(128, Math.min(512, intrinsic));
                Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                try {
                    Canvas canvas = new Canvas(bitmap);
                    drawable.setBounds(0, 0, size, size);
                    drawable.draw(canvas);
                    try (OutputStream out = ui.activity().getContentResolver().openOutputStream(dest, "wt")) {
                        if (out == null) throw new IOException("无法写入目标图片文件。");
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
                    }
                } finally {
                    bitmap.recycle();
                }
                UiLifecycle.runIfAlive(ui.activity(), () -> ui.show("已保存应用图标（" + size + "×" + size + " PNG）：" + fileName));
            });
        });
    }

    private static void openAppSettings(Ui ui, AppEntry entry) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + entry.packageName));
            ui.activity().startActivity(intent);
        } catch (Exception ex) {
            ui.fail(new IllegalStateException("无法打开系统应用详情页：" + ex.getMessage()));
        }
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "app_export";
        String cleaned = raw.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        while (cleaned.startsWith(".")) cleaned = cleaned.substring(1);
        return cleaned.isEmpty() ? "app_export" : cleaned;
    }

    private static String renderDetails(AppEntry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append(entry.label).append('\n');
        sb.append("包名：").append(entry.packageName).append('\n');
        sb.append("类型：").append(entry.system ? "系统应用" : "用户应用")
                .append(entry.hasLauncher ? "（带桌面图标）" : "（无桌面入口后台/组件包）").append('\n');
        sb.append("版本名：").append(entry.versionName).append('\n');
        sb.append("版本号：").append(entry.versionCode).append('\n');
        sb.append("最低 API：").append(entry.minSdk).append(" / 目标 API：").append(entry.targetSdk).append('\n');
        sb.append("状态：").append(entry.enabled ? "已启用" : "已停用").append('\n');
        sb.append("安装来源：").append(entry.installer).append('\n');
        sb.append("首次安装：").append(formatTime(entry.firstInstallTime)).append('\n');
        sb.append("最近更新：").append(formatTime(entry.lastUpdateTime)).append('\n');
        sb.append("APK 路径：").append(entry.apkPath == null ? "未知" : entry.apkPath).append('\n');
        if (entry.apkSize > 0) {
            sb.append("基础 APK 大小：").append(SizeFmt.bytes(entry.apkSize)).append('\n');
        }
        return sb.toString();
    }

    private static String formatTime(long millis) {
        if (millis <= 0) return "未知";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                .format(new java.util.Date(millis));
    }

    private static void requestUninstall(Ui ui, AppEntry entry) {
        if (entry.system) {
            ui.fail(new IllegalStateException("「" + entry.label + "」是系统应用，无 Root 权限无法卸载。"));
            return;
        }
        Intent uninstall = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + entry.packageName));
        try {
            ui.activity().startActivity(uninstall);
            ui.show("已打开系统卸载确认界面：" + entry.label);
        } catch (Exception ex) {
            ui.fail(new IllegalStateException("系统没有可用的卸载界面：" + ex.getMessage()));
        }
    }

    static File exportDir(Context context) {
        File base = context.getExternalFilesDir(null);
        if (base == null) base = context.getFilesDir();
        File dir = new File(base, EXPORT_FOLDER);
        if (!dir.exists() && !dir.mkdirs()) return base;
        return dir;
    }

    private static long copy(File source, File target) throws IOException {
        long total = 0;
        try (InputStream in = new FileInputStream(source);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                total += read;
            }
        }
        return total;
    }
}
