package cn.xianhua.pocketkit.pack;

import android.content.Context;
import cn.xianhua.pocketkit.ToolRegistry;
import cn.xianhua.pocketkit.pack.api.PackManifest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 供 {@link ToolRegistry} 按需反射调用的插件目录桥接类，保持 {@code ToolRegistry.java}
 * 在宿主机独立编译自检（{@code tools/startup-selftest/run.py}）中零额外编译依赖。
 */
public final class PackRegistryBridge {
    private PackRegistryBridge() {}

    public static List<ToolRegistry.Entry> loadInstalledEntries(Context context) {
        List<ToolRegistry.Entry> entries = new ArrayList<>();
        if (context == null) return entries;
        Context appContext = context.getApplicationContext();
        if (appContext == null) appContext = context;
        PackStore store = new PackStore(appContext);
        for (PackStore.InstalledPackRecord record : store.listInstalled()) {
            for (PackManifest.ToolDescriptor tool : record.manifest.tools) {
                entries.add(ToolRegistry.Entry.fromPlugin(
                        tool.id,
                        tool.name,
                        tool.category,
                        tool.description,
                        tool.keywords,
                        tool.enhancements,
                        record.packId));
            }
        }
        return entries;
    }

    public static void onCatalogUpdated(Set<String> pluginIds) {
        PackRuntimeManager.updateRegisteredToolIds(pluginIds);
    }

    public static void clearRuntimeCache() {
        PackRuntimeManager.clearCache();
    }
}
