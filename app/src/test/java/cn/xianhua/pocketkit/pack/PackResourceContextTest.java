package cn.xianhua.pocketkit.pack;

import android.content.Context;
import android.content.res.AssetManager;
import android.content.res.Resources;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Pure JVM tests for PackResourceContext primary PackageManager path, reflection fallback, and fail-closed error handling. */
public final class PackResourceContextTest {

    @Test
    public void prefersPrimaryPackageManagerPathWhenAvailable() throws Exception {
        Resources fakeRes = allocateStub(Resources.class);
        AssetManager fakeAssets = allocateStub(AssetManager.class);
        PackResourceContext.LoadedResources expected = new PackResourceContext.LoadedResources(
                fakeRes, fakeAssets, PackResourceContext.LoadMode.PACKAGE_MANAGER);

        PackResourceContext.ResourceLoader loader = new PackResourceContext.ResourceLoader() {
            @Override
            public PackResourceContext.LoadedResources loadViaPackageManager(Context base, String apkPath) {
                return expected;
            }

            @Override
            public PackResourceContext.LoadedResources loadViaAssetManagerReflection(Context base, String apkPath) {
                throw new AssertionError("Fallback should not be called when primary succeeds");
            }
        };

        PackResourceContext.LoadedResources actual =
                PackResourceContext.loadResourcesWithFallback(null, "/tmp/sample.apk", loader);
        assertEquals(PackResourceContext.LoadMode.PACKAGE_MANAGER, actual.mode);
        assertSame(fakeRes, actual.resources);
        assertSame(fakeAssets, actual.assets);
    }

    @Test
    public void fallsBackToAssetManagerReflectionWhenPrimaryFails() throws Exception {
        Resources fakeRes = allocateStub(Resources.class);
        AssetManager fakeAssets = allocateStub(AssetManager.class);
        PackResourceContext.LoadedResources fallbackResult = new PackResourceContext.LoadedResources(
                fakeRes, fakeAssets, PackResourceContext.LoadMode.ASSET_MANAGER_REFLECTION);

        PackResourceContext.ResourceLoader loader = new PackResourceContext.ResourceLoader() {
            @Override
            public PackResourceContext.LoadedResources loadViaPackageManager(Context base, String apkPath) {
                throw new IllegalStateException("OEM PackageManager returned null");
            }

            @Override
            public PackResourceContext.LoadedResources loadViaAssetManagerReflection(Context base, String apkPath) {
                return fallbackResult;
            }
        };

        PackResourceContext.LoadedResources actual =
                PackResourceContext.loadResourcesWithFallback(null, "/tmp/sample.apk", loader);
        assertEquals(PackResourceContext.LoadMode.ASSET_MANAGER_REFLECTION, actual.mode);
        assertSame(fakeRes, actual.resources);
    }

    @Test
    public void throwsClearChineseDiagnosticWhenBothPathsFail() {
        PackResourceContext.ResourceLoader loader = new PackResourceContext.ResourceLoader() {
            @Override
            public PackResourceContext.LoadedResources loadViaPackageManager(Context base, String apkPath) {
                throw new RuntimeException("pm blocked");
            }

            @Override
            public PackResourceContext.LoadedResources loadViaAssetManagerReflection(Context base, String apkPath) throws Exception {
                throw new IllegalAccessException("hidden API restricted");
            }
        };

        try {
            PackResourceContext.loadResourcesWithFallback(null, "/tmp/sample.apk", loader);
            fail("Expected RESOURCE_LOAD_FAILED");
        } catch (PackVerificationException ex) {
            assertEquals(PackVerificationException.Code.RESOURCE_LOAD_FAILED, ex.code);
            assertTrue("Diagnostic should be localized Chinese", ex.getMessage().contains("无法加载插件 APK 资源"));
            assertTrue("Diagnostic should mention primary error", ex.getMessage().contains("pm blocked"));
            assertTrue("Diagnostic should mention fallback error", ex.getMessage().contains("hidden API restricted"));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateStub(Class<T> type) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field f = unsafeClass.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        return (T) alloc.invoke(unsafe, type);
    }
}
