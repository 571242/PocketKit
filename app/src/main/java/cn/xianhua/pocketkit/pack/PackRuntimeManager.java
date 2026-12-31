package cn.xianhua.pocketkit.pack;

import android.content.Context;
import cn.xianhua.pocketkit.pack.api.PackManifest;
import cn.xianhua.pocketkit.pack.api.PackTool;
import dalvik.system.DexClassLoader;
import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 独立 `.apk` 插件运行时协调器：统一串联 {@link PackVerifier}、{@link PackStager}、
 * {@link DexClassLoader} 与 {@link PackResourceContext}，并提供进程内只读缓存。
 */
public final class PackRuntimeManager {
    public static final class LoadedPack {
        public final PackVerifier.VerifiedPack verified;
        public final PackStager.StagedApk staged;
        public final ClassLoader classLoader;

        LoadedPack(PackVerifier.VerifiedPack verified, PackStager.StagedApk staged, ClassLoader classLoader) {
            this.verified = verified;
            this.staged = staged;
            this.classLoader = classLoader;
        }
    }

    public static final class LoadedTool {
        public final PackTool tool;
        public final PackResourceContext resourceContext;
        public final PackManifest manifest;
        public final PackManifest.ToolDescriptor descriptor;
        public final File stagedApkFile;

        LoadedTool(PackTool tool, PackResourceContext resourceContext, PackManifest manifest,
                   PackManifest.ToolDescriptor descriptor, File stagedApkFile) {
            this.tool = tool;
            this.resourceContext = resourceContext;
            this.manifest = manifest;
            this.descriptor = descriptor;
            this.stagedApkFile = stagedApkFile;
        }
    }

    private static final Object LOCK = new Object();
    private static final Map<String, LoadedPack> CACHE = new HashMap<>();
    private static volatile Set<String> registeredToolIds = Collections.emptySet();
    private static volatile PackResourceContext.ResourceLoader resourceLoaderOverride;

    private PackRuntimeManager() {}

    /** 注册当前已安装的插件工具编号集合，供 {@code PackHostActivity.supports(id)} 静态反射查询。 */
    public static void updateRegisteredToolIds(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            registeredToolIds = Collections.emptySet();
        } else {
            registeredToolIds = Collections.unmodifiableSet(new HashSet<>(ids));
        }
    }

    public static boolean isToolRegistered(String toolId) {
        return toolId != null && registeredToolIds.contains(toolId);
    }

    /** 仅供测试注入自定义资源加载策略（例如模拟 OEM 反射受限场景）。 */
    public static void setResourceLoaderOverrideForTesting(PackResourceContext.ResourceLoader loader) {
        resourceLoaderOverride = loader;
    }

    public static void clearCache() {
        synchronized (LOCK) {
            CACHE.clear();
        }
    }

    /**
     * 校验、安装并登记一个插件 `.apk` 文件到宿主私有目录。
     */
    public static PackStore.InstalledPackRecord installPack(Context context, File sourceApk, String expectedSha256)
            throws PackVerificationException {
        PackVerifier verifier = new PackVerifier(context);
        PackVerifier.VerifiedPack verified = verifier.verify(sourceApk, expectedSha256);
        PackStore store = new PackStore(context);
        try {
            PackStore.InstalledPackRecord record = store.installVerified(verified);
            synchronized (LOCK) {
                CACHE.remove(record.packId);
            }
            return record;
        } catch (Exception ex) {
            throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                    "保存已校验插件失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 按工具编号加载已安装插件并实例化 {@link PackTool} 与 {@link PackResourceContext}。
     */
    public static LoadedTool loadTool(Context activityContext, String toolId) throws PackVerificationException {
        Context appContext = activityContext.getApplicationContext();
        PackStore store = new PackStore(appContext);
        PackStore.ToolLookup lookup = store.findTool(toolId);
        if (lookup == null) {
            throw new PackVerificationException(PackVerificationException.Code.TOOL_NOT_FOUND,
                    "未找到工具编号 " + toolId + " 对应的已安装插件包。");
        }
        return loadToolFromRecord(activityContext, lookup.pack, lookup.tool);
    }

    /**
     * 从指定的已安装记录加载插件（每次重新校验或命中已校验缓存，fail-closed）。
     */
    public static LoadedTool loadToolFromRecord(Context activityContext,
                                                PackStore.InstalledPackRecord record,
                                                PackManifest.ToolDescriptor descriptor)
            throws PackVerificationException {
        Context appContext = activityContext.getApplicationContext();
        File apkFile = new File(record.apkPath);
        LoadedPack loadedPack = loadOrVerifyPack(appContext, apkFile, record.sha256Hex);
        PackResourceContext.ResourceLoader loader = resourceLoaderOverride != null
                ? resourceLoaderOverride
                : PackResourceContext.DEFAULT_LOADER;
        PackResourceContext resourceContext = PackResourceContext.create(
                activityContext,
                loadedPack.staged.apkFile,
                loadedPack.classLoader,
                loader);
        PackTool toolInstance = instantiateTool(loadedPack.classLoader, descriptor.entryClass);
        return new LoadedTool(toolInstance, resourceContext, loadedPack.verified.manifest,
                descriptor, loadedPack.staged.apkFile);
    }

    private static LoadedPack loadOrVerifyPack(Context appContext, File apkFile, String expectedSha256)
            throws PackVerificationException {
        // 每次启动前先核验底层文件是否被外部篡改。
        PackVerifier verifier = new PackVerifier(appContext);
        PackVerifier.VerifiedPack verified = verifier.verify(apkFile, expectedSha256);

        synchronized (LOCK) {
            LoadedPack cached = CACHE.get(verified.manifest.packId);
            if (cached != null
                    && cached.verified.sha256Hex.equals(verified.sha256Hex)
                    && cached.staged.apkFile.isFile()
                    && !cached.staged.apkFile.canWrite()) {
                return cached;
            }
            PackStager stager = new PackStager(appContext);
            PackStager.StagedApk staged = stager.stage(verified.apkFile, verified.manifest.packId, verified.sha256Hex);
            ClassLoader classLoader;
            try {
                classLoader = new DexClassLoader(
                        staged.apkFile.getAbsolutePath(),
                        staged.optimizedDir.getAbsolutePath(),
                        null,
                        PackRuntimeManager.class.getClassLoader());
            } catch (RuntimeException | LinkageError ex) {
                throw new PackVerificationException(PackVerificationException.Code.CLASSLOADER_FAILED,
                        "初始化插件 DexClassLoader 失败：" + ex.getMessage(), ex);
            }
            LoadedPack loaded = new LoadedPack(verified, staged, classLoader);
            CACHE.put(verified.manifest.packId, loaded);
            return loaded;
        }
    }

    private static PackTool instantiateTool(ClassLoader classLoader, String entryClass)
            throws PackVerificationException {
        try {
            Class<?> clazz = classLoader.loadClass(entryClass);
            if (!PackTool.class.isAssignableFrom(clazz)) {
                throw new PackVerificationException(PackVerificationException.Code.CLASSLOADER_FAILED,
                        "插件入口类 " + entryClass + " 未实现 PackTool 接口。");
            }
            return (PackTool) clazz.getDeclaredConstructor().newInstance();
        } catch (PackVerificationException ex) {
            throw ex;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            throw new PackVerificationException(PackVerificationException.Code.CLASSLOADER_FAILED,
                    "实例化插件入口类 " + entryClass + " 失败：" + ex.getClass().getSimpleName(), ex);
        }
    }
}
