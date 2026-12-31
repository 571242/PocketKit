package cn.xianhua.pocketkit;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.*;

/** 工具目录注册表：解析内置工具清单并叠加已安装独立 `.apk` 插件与可选扩展包，按需反射探测各模块实现就绪状态，提供进程内缓存与动态重载。 */
public final class ToolRegistry {
    private static final String PACK_BRIDGE_CLASS = "cn.xianhua.pocketkit.pack.PackRegistryBridge";
    private static volatile List<Entry> cached;
    private static volatile List<Entry> dynamicEntries = Collections.emptyList();
    private static final List<Runnable> RELOAD_LISTENERS = new CopyOnWriteArrayList<>();

    public static final class Entry {
        public final String id, rawName, name, category, module, searchText;
        public final boolean optionalPack;
        public final String packDescription;
        public final List<String> enhancements = new ArrayList<>();
        public final boolean isPlugin;
        public final String packId;
        public final String pluginDescription;
        public boolean ready = true;
        public String limitation = "";
        private volatile boolean verified;
        private Class<?> resolvedActivityClass;

        Entry(JSONObject json) throws JSONException {
            id = json.getString("id");
            rawName = json.getString("name");
            name = ToolCatalog.name(id, rawName);
            category = ToolCatalog.category(id, json.getString("category"));
            module = "048".equals(id) ? "AiVoiceToolsActivity" : json.getString("module");
            isPlugin = false;
            packId = null;
            pluginDescription = "";
            optionalPack = false;
            packDescription = "";
            JSONArray extras = json.optJSONArray("enhancements");
            if (extras != null) for (int i = 0; i < extras.length(); i++) enhancements.add(extras.getString(i));
            String titleTokens = rawName.equals(name) ? name : (name + " " + rawName);
            searchText = (titleTokens + " " + id + " " + category + " " + ToolDescriptions.get(this) + " " + ToolCatalog.keywords(id)).toLowerCase(Locale.ROOT);
        }

        private Entry(String id, String name, String category, String description,
                      String keywords, List<String> enhancements, String packId) {
            this.id = id;
            this.rawName = name;
            this.name = name;
            this.category = ToolCatalog.CATEGORIES.contains(category) ? category : "日常效率";
            this.module = "PackHostActivity";
            this.isPlugin = true;
            this.packId = packId;
            this.pluginDescription = description == null ? "" : description;
            this.optionalPack = false;
            this.packDescription = "";
            if (enhancements != null) this.enhancements.addAll(enhancements);
            this.ready = true;
            this.limitation = "";
            this.verified = true;
            String kw = keywords == null ? "" : keywords;
            this.searchText = (this.name + " " + this.id + " " + this.category + " " + this.pluginDescription + " " + kw).toLowerCase(Locale.ROOT);
        }

        /** 由已安装的独立 `.apk` 插件清单条目构造动态注册表项。 */
        public static Entry fromPlugin(String id, String name, String category, String description,
                                       String keywords, List<String> enhancements, String packId) {
            return new Entry(id, name, category, description, keywords, enhancements, packId);
        }

        private Entry(String id, String name, String category, String description, String module) {
            this.id = id;
            this.rawName = name;
            this.name = name;
            this.category = category;
            this.module = module == null ? "" : module;
            this.isPlugin = false;
            this.packId = null;
            this.pluginDescription = "";
            this.optionalPack = true;
            this.packDescription = description == null ? "" : description;
            this.searchText = (name + " " + id + " " + category + " " + this.packDescription).toLowerCase(Locale.ROOT);
        }

        public static Entry dynamicPack(String id, String name, String category, String description, String module) {
            return new Entry(id, name, category, description, module);
        }

        public Class<?> activityClass() throws ClassNotFoundException {
            if (module == null || module.isEmpty()) {
                throw new ClassNotFoundException("Optional pack runtime module not bound: " + id);
            }
            Class<?> type = resolvedActivityClass;
            if (type != null) return type;
            type = Class.forName("cn.xianhua.pocketkit." + module);
            resolvedActivityClass = type;
            return type;
        }

        public boolean ensureReady() {
            if (optionalPack && (module == null || module.isEmpty())) {
                ready = true;
                verified = true;
                return true;
            }
            if (!verified) {
                synchronized (this) {
                    if (!verified) {
                        refresh();
                    }
                }
            }
            return ready;
        }

        void refresh() {
            try {
                Class<?> type = activityClass();
                Method method = type.getMethod("supports", String.class);
                ready = Boolean.TRUE.equals(method.invoke(null, id));
                Object text = type.getMethod("limitation", String.class).invoke(null, id);
                limitation = text == null ? "" : text.toString();
                if (!ready && limitation.trim().isEmpty()) limitation = "该功能尚未接通，暂不可用。";
            } catch (ClassNotFoundException ex) {
                ready = false; limitation = "模块正在开发中，暂不可用。";
            } catch (LinkageError ex) {
                ready = false; limitation = "模块加载失败：" + ex.getClass().getSimpleName() + "；其他工具仍可使用。";
                android.util.Log.e("PocketKit", "Loading module " + module, ex);
            } catch (ReflectiveOperationException ex) {
                ready = false; limitation = "模块接口异常：" + ex.getClass().getSimpleName();
            }
            verified = true;
        }
    }

    private ToolRegistry() {}

    public static void addReloadListener(Runnable listener) {
        if (listener != null) RELOAD_LISTENERS.add(listener);
    }

    public static void removeReloadListener(Runnable listener) {
        if (listener != null) RELOAD_LISTENERS.remove(listener);
    }

    public static void invalidateCache() {
        synchronized (ToolRegistry.class) {
            cached = null;
        }
    }

    /** 更新已安装的可选扩展包动态条目，清空缓存并通知监听者刷新目录。 */
    public static void setDynamicEntries(List<Entry> entries) {
        synchronized (ToolRegistry.class) {
            if (entries == null || entries.isEmpty()) {
                dynamicEntries = Collections.emptyList();
            } else {
                dynamicEntries = Collections.unmodifiableList(new ArrayList<>(entries));
            }
            cached = null;
        }
        for (Runnable listener : RELOAD_LISTENERS) {
            listener.run();
        }
    }

    public static List<Entry> dynamicEntries() {
        return dynamicEntries;
    }

    public static List<Entry> load(Context context) throws IOException, JSONException {
        List<Entry> current = cached;
        if (current != null) return current;
        synchronized (ToolRegistry.class) {
            if (cached != null) return cached;
            cached = buildMergedCatalog(context);
            return cached;
        }
    }

    /** 清除进程内目录缓存与插件运行时缓存，重新合并内置工具、已安装 `.apk` 插件与可选扩展包列表。 */
    public static List<Entry> reload(Context context) throws IOException, JSONException {
        synchronized (ToolRegistry.class) {
            cached = null;
            invokeBridgeClearCache();
            cached = buildMergedCatalog(context);
            return cached;
        }
    }

    /**
     * 纯 Java 合并逻辑：将静态内置条目与动态插件/扩展包条目合并为不可变列表。
     * 安全约束：插件不能覆盖已存在的静态内置工具编号；退役或新增工具编号可由插件补充提供。
     */
    public static List<Entry> mergeEntries(List<Entry> staticEntries, List<Entry> pluginEntries) {
        List<Entry> merged = new ArrayList<>(staticEntries.size() + (pluginEntries == null ? 0 : pluginEntries.size()));
        Set<String> ids = new HashSet<>();
        for (Entry e : staticEntries) {
            if (e != null && ids.add(e.id)) {
                merged.add(e);
            }
        }
        Set<String> pluginIds = new HashSet<>();
        if (pluginEntries != null) {
            for (Entry e : pluginEntries) {
                if (e != null && e.id != null && ids.add(e.id)) {
                    merged.add(e);
                    if (e.isPlugin) {
                        pluginIds.add(e.id);
                    }
                }
            }
        }
        invokeBridgeCatalogUpdated(pluginIds);
        return Collections.unmodifiableList(merged);
    }

    private static List<Entry> buildMergedCatalog(Context context) throws IOException, JSONException {
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(context.getAssets().open("selected-tools.json"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) text.append(line).append('\n');
        }
        JSONArray array = new JSONArray(text.toString());
        List<Entry> staticEntries = new ArrayList<>(array.length());
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            Entry e = new Entry(array.getJSONObject(i));
            if (!ids.add(e.id)) throw new IOException("目录编号重复：" + e.id);
            staticEntries.add(e);
        }

        List<Entry> pluginEntries = invokeBridgeLoadPlugins(context);
        List<Entry> dynamic = dynamicEntries;
        if (dynamic.isEmpty()) {
            return mergeEntries(staticEntries, pluginEntries);
        }
        List<Entry> combinedOverlay = new ArrayList<>(pluginEntries.size() + dynamic.size());
        combinedOverlay.addAll(pluginEntries);
        combinedOverlay.addAll(dynamic);
        return mergeEntries(staticEntries, combinedOverlay);
    }

    @SuppressWarnings("unchecked")
    private static List<Entry> invokeBridgeLoadPlugins(Context context) {
        try {
            Class<?> bridge = Class.forName(PACK_BRIDGE_CLASS);
            Method method = bridge.getMethod("loadInstalledEntries", Context.class);
            Object result = method.invoke(null, context);
            if (result instanceof List) {
                return (List<Entry>) result;
            }
        } catch (ClassNotFoundException ignored) {
            // 独立宿主机目录测试未包含插件运行时类，仅加载静态目录。
        } catch (Throwable ex) {
            android.util.Log.e("PocketKit", "Loading installed plugin overlay failed; continuing with built-in tools", ex);
        }
        return Collections.emptyList();
    }

    private static void invokeBridgeCatalogUpdated(Set<String> pluginIds) {
        try {
            Class<?> bridge = Class.forName(PACK_BRIDGE_CLASS);
            Method method = bridge.getMethod("onCatalogUpdated", Set.class);
            method.invoke(null, pluginIds);
        } catch (ClassNotFoundException ignored) {
            // Standalone host stub test.
        } catch (Throwable ex) {
            android.util.Log.e("PocketKit", "Updating registered plugin tool IDs failed", ex);
        }
    }

    private static void invokeBridgeClearCache() {
        try {
            Class<?> bridge = Class.forName(PACK_BRIDGE_CLASS);
            Method method = bridge.getMethod("clearRuntimeCache");
            method.invoke(null);
        } catch (ClassNotFoundException ignored) {
            // Standalone host stub test.
        } catch (Throwable ex) {
            android.util.Log.e("PocketKit", "Clearing plugin runtime cache failed", ex);
        }
    }
}
