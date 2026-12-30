package android.content;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class Context {
    private final Map<String, SharedPreferences> prefs = new ConcurrentHashMap<>();
    private String packageName = "cn.xianhua.pocketkit";

    public SharedPreferences getSharedPreferences(String name, int mode) {
        return prefs.computeIfAbsent(name, k -> new SharedPreferences());
    }

    public String getPackageName() {
        return packageName;
    }

    public void setPackageName(String pkg) {
        this.packageName = pkg;
    }

    public <T> T getSystemService(Class<T> serviceClass) {
        return null;
    }
}
