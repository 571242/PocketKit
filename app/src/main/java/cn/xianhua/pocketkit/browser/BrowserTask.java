package cn.xianhua.pocketkit.browser;

import java.util.UUID;
import org.json.JSONObject;

/**
 * Pure-Java model for a persistent background webpage automation task.
 */
public final class BrowserTask {
    public static final String MODE_KEEP_ALIVE = "keep_alive";
    public static final String MODE_RELOAD_LOOP = "reload_loop";
    public static final int MIN_INTERVAL_SEC = 3;

    public String id;
    public String name;
    public String url;
    public String scriptId = "";
    public String inlineCode = "";
    public String mode = MODE_KEEP_ALIVE;
    public int intervalSec = 15;
    public boolean enabled = true;
    public long runCount;
    public long lastRunAt;
    public String lastResult = "";
    public String lastError = "";

    public BrowserTask() {
        this.id = UUID.randomUUID().toString().replace("-", "");
    }

    public static String normalizeMode(String value) {
        if (MODE_RELOAD_LOOP.equals(value)) return MODE_RELOAD_LOOP;
        return MODE_KEEP_ALIVE;
    }

    public static int clampInterval(int sec) {
        return Math.max(MIN_INTERVAL_SEC, Math.min(86400, sec));
    }

    public String modeLabel() {
        String prefix = MODE_RELOAD_LOOP.equals(normalizeMode(mode)) ? "定时刷新" : "保活轮询";
        return prefix + " · 每 " + clampInterval(intervalSec) + " 秒";
    }

    public static BrowserTask fromJson(JSONObject json) {
        BrowserTask t = new BrowserTask();
        String rawId = json.optString("id", "").trim();
        if (!rawId.isEmpty()) t.id = rawId;
        t.name = json.optString("name", "未命名任务");
        t.url = json.optString("url", "");
        t.scriptId = json.optString("scriptId", "");
        t.inlineCode = json.optString("inlineCode", "");
        t.mode = normalizeMode(json.optString("mode", MODE_KEEP_ALIVE));
        t.intervalSec = clampInterval(json.optInt("intervalSec", 15));
        t.enabled = json.optBoolean("enabled", true);
        t.runCount = Math.max(0L, json.optLong("runCount", 0L));
        t.lastRunAt = Math.max(0L, json.optLong("lastRunAt", 0L));
        t.lastResult = json.optString("lastResult", "");
        t.lastError = json.optString("lastError", "");
        return t;
    }

    public JSONObject toJson() {
        try {
            return new JSONObject()
                    .put("id", id)
                    .put("name", name == null || name.trim().isEmpty() ? "未命名任务" : name.trim())
                    .put("url", url == null ? "" : url)
                    .put("scriptId", scriptId == null ? "" : scriptId)
                    .put("inlineCode", inlineCode == null ? "" : inlineCode)
                    .put("mode", normalizeMode(mode))
                    .put("intervalSec", clampInterval(intervalSec))
                    .put("enabled", enabled)
                    .put("runCount", Math.max(0L, runCount))
                    .put("lastRunAt", Math.max(0L, lastRunAt))
                    .put("lastResult", lastResult == null ? "" : lastResult)
                    .put("lastError", lastError == null ? "" : lastError);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
