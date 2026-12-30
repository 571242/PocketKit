package android.content;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class SharedPreferences {
    private final Map<String, Object> map = new ConcurrentHashMap<>();

    public boolean getBoolean(String key, boolean defValue) {
        Object v = map.get(key);
        return v instanceof Boolean ? (Boolean) v : defValue;
    }

    public String getString(String key, String defValue) {
        Object v = map.get(key);
        return v instanceof String ? (String) v : defValue;
    }

    public Editor edit() {
        return new Editor(map);
    }

    public static final class Editor {
        private final Map<String, Object> target;
        private final Map<String, Object> staged = new ConcurrentHashMap<>();

        Editor(Map<String, Object> target) {
            this.target = target;
        }

        public Editor putBoolean(String key, boolean value) {
            staged.put(key, value);
            return this;
        }

        public Editor putString(String key, String value) {
            staged.put(key, value == null ? "" : value);
            return this;
        }

        public void apply() {
            target.putAll(staged);
        }
    }
}
