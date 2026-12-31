package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import cn.xianhua.pocketkit.pack.PackResourceContext;
import cn.xianhua.pocketkit.pack.PackRuntimeManager;
import cn.xianhua.pocketkit.pack.PackStore;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Instrumentation regression suite for signed standalone `.apk` plugin runtime:
 * <ol>
 *   <li>Verifies a signed `.apk` plugin stages as read-only under {@code getCodeCacheDir()},
 *       loads classes via {@code DexClassLoader}, and resolves plugin XML resources in
 *       {@link PackHostActivity} without {@link SecurityException}.</li>
 *   <li>Verifies resource reflection failures and tampered `.apk` files fail safely with
 *       localized Chinese diagnostics while built-in tools keep working.</li>
 * </ol>
 */
final class PackRuntimeRegressionSuite {
    private final Instrumentation instrumentation;
    private final List<String> passed = new ArrayList<>();

    PackRuntimeRegressionSuite(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
    }

    void run(Bundle arguments) {
        Bundle result = new Bundle();
        Context target = instrumentation.getTargetContext();
        try {
            String sampleApkPath = arguments.getString("sample_pack_apk");
            if (sampleApkPath != null && !sampleApkPath.isEmpty()) {
                File sourceApk = new File(sampleApkPath);
                require(sourceApk.isFile(), "sample plugin APK exists at " + sampleApkPath);

                PackStore.InstalledPackRecord record = PackRuntimeManager.installPack(target, sourceApk, null);
                List<ToolRegistry.Entry> reloaded = ToolRegistry.reload(target);
                boolean found = false;
                for (ToolRegistry.Entry e : reloaded) {
                    if ("P901".equals(e.id) && e.isPlugin) {
                        found = true;
                        require(e.activityClass() == PackHostActivity.class, "plugin routes to PackHostActivity");
                    }
                }
                require(found, "ToolRegistry.reload exposes installed P901 plugin");

                // 1. Happy path: signed APK stages read-only, loads via DexClassLoader, inflates XML resources.
                PackRuntimeManager.LoadedTool loaded = PackRuntimeManager.loadTool(target, "P901");
                require(!loaded.stagedApkFile.canWrite(), "staged plugin APK is read-only under codeCacheDir");
                require(loaded.stagedApkFile.getAbsolutePath().startsWith(target.getCodeCacheDir().getAbsolutePath()),
                        "staged plugin APK resides in getCodeCacheDir()");

                Activity host = openPackTool("P901", "示例资源插件");
                require(contains(host.getWindow().getDecorView(), "APK 插件资源已加载"),
                        "PackHostActivity renders compiled plugin XML layout and string resources");
                instrumentation.runOnMainSync(host::finish);
                instrumentation.waitForIdleSync();

                // 2. Resource reflection failure path: fails safely with Chinese diagnostic.
                PackRuntimeManager.setResourceLoaderOverrideForTesting(new PackResourceContext.ResourceLoader() {
                    @Override
                    public PackResourceContext.LoadedResources loadViaPackageManager(Context base, String apkPath) {
                        throw new RuntimeException("simulated OEM PackageManager restriction");
                    }

                    @Override
                    public PackResourceContext.LoadedResources loadViaAssetManagerReflection(Context base, String apkPath) throws Exception {
                        throw new IllegalAccessException("simulated hidden API restriction");
                    }
                });
                try {
                    Activity degraded = openPackTool("P901", "示例资源插件");
                    require(contains(degraded.getWindow().getDecorView(), "插件运行失败"),
                            "resource reflection failure is isolated inside PackHostActivity");
                    instrumentation.runOnMainSync(degraded::finish);
                    instrumentation.waitForIdleSync();
                } finally {
                    PackRuntimeManager.setResourceLoaderOverrideForTesting(null);
                }

                // 3. Tampered APK path: corrupt stored APK bytes and verify fail-closed isolation.
                try (FileOutputStream out = new FileOutputStream(record.apkPath, true)) {
                    out.write("tampered".getBytes(StandardCharsets.UTF_8));
                }
                Activity tampered = openPackTool("P901", "示例资源插件");
                require(contains(tampered.getWindow().getDecorView(), "SHA256_MISMATCH"),
                        "tampered APK fails closed with SHA256_MISMATCH diagnostic");
                instrumentation.runOnMainSync(tampered::finish);
                instrumentation.waitForIdleSync();

                new PackStore(target).remove(record.packId);
                ToolRegistry.reload(target);
            } else {
                // Even without a pushed sample APK, verify missing plugin fails safely and built-in tools work.
                Activity missing = openPackTool("P901", "示例资源插件");
                require(contains(missing.getWindow().getDecorView(), "TOOL_NOT_FOUND"),
                        "missing plugin fails safely with TOOL_NOT_FOUND diagnostic");
                instrumentation.runOnMainSync(missing::finish);
                instrumentation.waitForIdleSync();
            }

            // Confirm built-in tool still launches cleanly after plugin failures.
            Activity builtIn = instrumentation.startActivitySync(
                    new Intent(target, DeviceToolsActivity.class)
                            .putExtra("tool_id", "072")
                            .putExtra("title", "尺子")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            instrumentation.waitForIdleSync();
            require(!contains(builtIn.getWindow().getDecorView(), "未完成"), "built-in tool remains healthy");
            instrumentation.runOnMainSync(builtIn::finish);
            instrumentation.waitForIdleSync();

            result.putString("stream", "PASS " + passed.size() + " pack runtime checks\n"
                    + String.join("\n", passed) + "\n");
            instrumentation.finish(Activity.RESULT_OK, result);
        } catch (Throwable ex) {
            PackRuntimeManager.setResourceLoaderOverrideForTesting(null);
            result.putString("stream", "FAIL after " + passed.size() + " checks: " + ex + "\n"
                    + String.join("\n", passed) + "\n");
            instrumentation.finish(Activity.RESULT_CANCELED, result);
        }
    }

    private Activity openPackTool(String id, String title) {
        Activity activity = instrumentation.startActivitySync(
                new Intent(instrumentation.getTargetContext(), PackHostActivity.class)
                        .putExtra("tool_id", id)
                        .putExtra("title", title)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
        return activity;
    }

    private void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        passed.add(message);
    }

    private static boolean contains(View view, String text) {
        if (view instanceof TextView && ((TextView) view).getText().toString().contains(text)) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (contains(group.getChildAt(i), text)) return true;
            }
        }
        return false;
    }
}
