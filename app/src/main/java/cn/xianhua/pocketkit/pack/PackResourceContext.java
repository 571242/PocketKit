package cn.xianhua.pocketkit.pack;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.view.LayoutInflater;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * 绑定到已校验独立 `.apk` 插件的 {@link ContextWrapper} 资源桥接上下文。
 *
 * <p>优先使用公开 SDK 路径（{@link PackageManager#getPackageArchiveInfo} 与
 * {@link PackageManager#getResourcesForApplication}）以规避 Android 14-16 的非 SDK 隐藏接口限制；
 * 仅在公开路径返回空或失败时，回退至反射调用 {@code AssetManager.addAssetPath}。
 * 若两条路径均失败，抛出 {@link PackVerificationException}（{@code RESOURCE_LOAD_FAILED}），
 * 由 {@code PackHostActivity} 捕获并展示中文诊断提示，绝不崩溃宿主进程。
 */
public final class PackResourceContext extends ContextWrapper {

    public enum LoadMode {
        PACKAGE_MANAGER,
        ASSET_MANAGER_REFLECTION
    }

    public static final class LoadedResources {
        public final Resources resources;
        public final AssetManager assets;
        public final LoadMode mode;

        public LoadedResources(Resources resources, AssetManager assets, LoadMode mode) {
            this.resources = resources;
            this.assets = assets;
            this.mode = mode;
        }
    }

    /** 资源加载策略抽象，便于单测验证公开路径、反射回退路径与双路失败诊断。 */
    public interface ResourceLoader {
        LoadedResources loadViaPackageManager(Context base, String apkPath) throws Exception;
        LoadedResources loadViaAssetManagerReflection(Context base, String apkPath) throws Exception;
    }

    public static final ResourceLoader DEFAULT_LOADER = new DefaultResourceLoader();

    private final Resources pluginResources;
    private final AssetManager pluginAssets;
    private final ClassLoader pluginClassLoader;
    private final LoadMode loadMode;
    private Resources.Theme pluginTheme;
    private LayoutInflater pluginInflater;

    public PackResourceContext(Context base, Resources pluginResources, AssetManager pluginAssets,
                               ClassLoader pluginClassLoader, LoadMode loadMode) {
        super(base);
        this.pluginResources = pluginResources;
        this.pluginAssets = pluginAssets;
        this.pluginClassLoader = pluginClassLoader;
        this.loadMode = loadMode;
    }

    public static PackResourceContext create(Context base, File stagedApk, ClassLoader pluginClassLoader)
            throws PackVerificationException {
        return create(base, stagedApk, pluginClassLoader, DEFAULT_LOADER);
    }

    public static PackResourceContext create(Context base, File stagedApk, ClassLoader pluginClassLoader,
                                             ResourceLoader loader) throws PackVerificationException {
        if (base == null || stagedApk == null || !stagedApk.isFile()) {
            throw new PackVerificationException(PackVerificationException.Code.RESOURCE_LOAD_FAILED,
                    "插件资源上下文初始化失败：插件 APK 不存在。");
        }
        String apkPath = stagedApk.getAbsolutePath();
        LoadedResources loaded = loadResourcesWithFallback(base, apkPath, loader);
        return new PackResourceContext(base, loaded.resources, loaded.assets, pluginClassLoader, loaded.mode);
    }

    /**
     * 先尝试公开 PackageManager 路径，失败后回退到反射 AssetManager.addAssetPath。
     * 暴露为 package-private / public static 便于纯 JVM 单测覆盖所有回退分支。
     */
    public static LoadedResources loadResourcesWithFallback(Context base, String apkPath, ResourceLoader loader)
            throws PackVerificationException {
        Throwable primaryError = null;
        try {
            LoadedResources primary = loader.loadViaPackageManager(base, apkPath);
            if (primary != null && primary.resources != null && primary.assets != null) {
                return primary;
            }
        } catch (Throwable ex) {
            primaryError = ex;
        }

        Throwable fallbackError = null;
        try {
            LoadedResources fallback = loader.loadViaAssetManagerReflection(base, apkPath);
            if (fallback != null && fallback.resources != null && fallback.assets != null) {
                return fallback;
            }
        } catch (Throwable ex) {
            fallbackError = ex;
        }

        StringBuilder reason = new StringBuilder("当前系统无法加载插件 APK 资源（已尝试 PackageManager 与 AssetManager 反射回退）。");
        if (primaryError != null) {
            reason.append("主路径错误：").append(primaryError.getClass().getSimpleName());
            if (primaryError.getMessage() != null && !primaryError.getMessage().isEmpty()) {
                reason.append('(').append(primaryError.getMessage()).append(')');
            }
            reason.append("；");
        }
        if (fallbackError != null) {
            reason.append("回退路径错误：").append(fallbackError.getClass().getSimpleName());
            if (fallbackError.getMessage() != null && !fallbackError.getMessage().isEmpty()) {
                reason.append('(').append(fallbackError.getMessage()).append(')');
            }
        }
        throw new PackVerificationException(
                PackVerificationException.Code.RESOURCE_LOAD_FAILED,
                reason.toString(),
                fallbackError != null ? fallbackError : primaryError);
    }

    public LoadMode getLoadMode() {
        return loadMode;
    }

    @Override
    public Resources getResources() {
        return pluginResources;
    }

    @Override
    public AssetManager getAssets() {
        return pluginAssets;
    }

    @Override
    public ClassLoader getClassLoader() {
        return pluginClassLoader != null ? pluginClassLoader : super.getClassLoader();
    }

    @Override
    public Resources.Theme getTheme() {
        if (pluginTheme == null) {
            pluginTheme = pluginResources.newTheme();
            try {
                Resources.Theme baseTheme = getBaseContext().getTheme();
                if (baseTheme != null) {
                    pluginTheme.setTo(baseTheme);
                }
            } catch (RuntimeException ignored) {
                // 部分 OEM 跨 AssetManager 复制 Theme 时会抛出异常，回退至系统默认主题。
                pluginTheme.applyStyle(android.R.style.Theme_DeviceDefault, true);
            }
        }
        return pluginTheme;
    }

    @Override
    public Object getSystemService(String name) {
        if (LAYOUT_INFLATER_SERVICE.equals(name)) {
            if (pluginInflater == null) {
                LayoutInflater baseInflater = LayoutInflater.from(getBaseContext());
                pluginInflater = baseInflater.cloneInContext(this);
            }
            return pluginInflater;
        }
        return super.getSystemService(name);
    }

    private static final class DefaultResourceLoader implements ResourceLoader {
        @Override
        public LoadedResources loadViaPackageManager(Context base, String apkPath) throws Exception {
            PackageManager pm = base.getPackageManager();
            if (pm == null) return null;
            PackageInfo pkgInfo = pm.getPackageArchiveInfo(apkPath, 0);
            if (pkgInfo == null || pkgInfo.applicationInfo == null) return null;
            ApplicationInfo appInfo = pkgInfo.applicationInfo;
            appInfo.sourceDir = apkPath;
            appInfo.publicSourceDir = apkPath;
            Resources resources = pm.getResourcesForApplication(appInfo);
            if (resources == null) return null;
            AssetManager assets = resources.getAssets();
            if (assets == null) return null;
            return new LoadedResources(resources, assets, LoadMode.PACKAGE_MANAGER);
        }

        @Override
        @SuppressWarnings({"deprecation", "JavaReflectionMemberAccess"})
        public LoadedResources loadViaAssetManagerReflection(Context base, String apkPath) throws Exception {
            Constructor<AssetManager> ctor = AssetManager.class.getDeclaredConstructor();
            ctor.setAccessible(true);
            AssetManager am = ctor.newInstance();
            Method addAssetPath = AssetManager.class.getMethod("addAssetPath", String.class);
            Object cookie = addAssetPath.invoke(am, apkPath);
            if (!(cookie instanceof Integer) || ((Integer) cookie) == 0) {
                throw new IllegalStateException("AssetManager.addAssetPath returned 0 for " + apkPath);
            }
            Resources baseRes = base.getResources();
            Resources resources = new Resources(am, baseRes.getDisplayMetrics(), baseRes.getConfiguration());
            return new LoadedResources(resources, am, LoadMode.ASSET_MANAGER_REFLECTION);
        }
    }
}
