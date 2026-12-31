package cn.xianhua.pocketkit;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;
import java.util.*;
import org.json.*;

/** 工具目录注册表：解析内置工具清单并按需反射探测各模块实现就绪状态，提供进程内缓存避免启动期与重复反射开销。 */
public final class ToolRegistry {
    private static volatile List<Entry> cached;

    public static final class Entry {
        public final String id, rawName, name, category, module, searchText;
        public final List<String> enhancements = new ArrayList<>();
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
            JSONArray extras = json.optJSONArray("enhancements");
            if (extras != null) for (int i = 0; i < extras.length(); i++) enhancements.add(extras.getString(i));
            String titleTokens = rawName.equals(name) ? name : (name + " " + rawName);
            searchText = (titleTokens + " " + id + " " + category + " " + ToolDescriptions.get(this) + " " + ToolCatalog.keywords(id)).toLowerCase(Locale.ROOT);
        }

        public Class<?> activityClass() throws ClassNotFoundException {
            Class<?> type = resolvedActivityClass;
            if (type != null) return type;
            type = Class.forName("cn.xianhua.pocketkit." + module);
            resolvedActivityClass = type;
            return type;
        }

        public boolean ensureReady() {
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

    public static List<Entry> load(Context context) throws IOException, JSONException {
        List<Entry> current = cached;
        if (current != null) return current;
        synchronized (ToolRegistry.class) {
            if (cached != null) return cached;
            StringBuilder text = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(context.getAssets().open("selected-tools.json"), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) text.append(line).append('\n');
            }
            JSONArray array = new JSONArray(text.toString());
            List<Entry> result = new ArrayList<>(array.length());
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < array.length(); i++) {
                Entry e = new Entry(array.getJSONObject(i));
                if (!ids.add(e.id)) throw new IOException("目录编号重复：" + e.id);
                result.add(e);
            }
            cached = Collections.unmodifiableList(result);
            return cached;
        }
    }
}
