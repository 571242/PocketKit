package cn.xianhua.pocketkit.browser;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Cross-process safe persistent storage for Script Browser (N05):
 * userscripts (with built-in presets), background tasks, KV state, runtime snapshots,
 * logs, browser settings, bookmarks, and saved tabs under noBackupFilesDir/script-browser/.
 */
public final class BrowserScriptStore {
    private static final int MAX_LOGS = 120;
    private static final int MAX_KV_KEYS = 256;
    private static final int MAX_KV_BYTES = 256 * 1024;
    private static final int BUILTIN_SEED_VERSION = 2;

    private final File root;
    private final File lockFile;
    private final File scriptsFile;
    private final File tasksFile;
    private final File logsFile;
    private final File kvFile;
    private final File runtimeFile;
    private final File settingsFile;
    private final File tabsFile;
    private final File bookmarksFile;

    public BrowserScriptStore(Context context) throws IOException {
        File noBackup = context.getApplicationContext().getNoBackupFilesDir();
        root = new File(noBackup, "script-browser");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法创建脚本浏览器存储目录");
        lockFile = new File(root, "scripts.lock");
        scriptsFile = new File(root, "scripts.json");
        tasksFile = new File(root, "tasks.json");
        logsFile = new File(root, "script-logs.json");
        kvFile = new File(root, "script-kv.json");
        runtimeFile = new File(root, "task-runtime.json");
        settingsFile = new File(root, "settings.json");
        tabsFile = new File(root, "tabs.json");
        bookmarksFile = new File(root, "bookmarks.json");
        migrateLegacyFromPrivateBrowser(new File(noBackup, "private-browser"));
        ensureBuiltinScriptsSeeded();
    }

    private interface LockedWork<T> { T run() throws Exception; }

    private synchronized <T> T withLock(LockedWork<T> work) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
             FileLock ignored = raf.getChannel().lock()) {
            return work.run();
        }
    }

    private void migrateLegacyFromPrivateBrowser(File legacyRoot) {
        if (legacyRoot == null || !legacyRoot.isDirectory()) return;
        try {
            withLock(() -> {
                copyIfMissing(new File(legacyRoot, "scripts.json"), scriptsFile);
                copyIfMissing(new File(legacyRoot, "tasks.json"), tasksFile);
                copyIfMissing(new File(legacyRoot, "script-kv.json"), kvFile);
                copyIfMissing(new File(legacyRoot, "script-logs.json"), logsFile);
                return null;
            });
        } catch (Exception ignored) { }
    }

    private static void copyIfMissing(File src, File dst) {
        if (!src.isFile() || dst.exists()) return;
        try {
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) { }
    }

    private static String readText(File file) throws IOException {
        if (!file.exists()) return "";
        byte[] bytes = new AtomicFile(file).readFully();
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeText(File file, String content) throws IOException {
        AtomicFile atomic = new AtomicFile(file);
        FileOutputStream stream = null;
        try {
            stream = atomic.startWrite();
            stream.write(content.getBytes(StandardCharsets.UTF_8));
            atomic.finishWrite(stream);
        } catch (Exception ex) {
            if (stream != null) atomic.failWrite(stream);
            if (ex instanceof IOException) throw (IOException) ex;
            throw new IOException(ex);
        }
    }

    // ---------------------------------------------------------------- built-in presets

    private void ensureBuiltinScriptsSeeded() {
        try {
            withLock(() -> {
                JSONObject settings = readSettingsLocked();
                int seeded = settings.optInt("builtinSeedVersion", 0);
                if (seeded >= BUILTIN_SEED_VERSION && scriptsFile.exists()) return null;
                List<BrowserScript> existing = readScriptsLocked();
                Map<String, Integer> byId = new HashMap<>();
                for (int i = 0; i < existing.size(); i++) byId.put(existing.get(i).id, i);
                boolean changed = false;
                for (BrowserScript preset : BrowserScript.builtinScripts()) {
                    if (!byId.containsKey(preset.id)) {
                        existing.add(preset);
                        changed = true;
                    }
                }
                if (changed || !scriptsFile.exists()) writeScriptsLocked(existing);
                settings.put("builtinSeedVersion", BUILTIN_SEED_VERSION);
                writeText(settingsFile, settings.toString());
                return null;
            });
        } catch (Exception ignored) { }
    }

    /** Restores missing built-in scripts and refreshes their code while keeping user scripts intact. */
    public int restoreBuiltinScripts() throws Exception {
        return withLock(() -> {
            List<BrowserScript> existing = readScriptsLocked();
            Map<String, Integer> byId = new HashMap<>();
            for (int i = 0; i < existing.size(); i++) byId.put(existing.get(i).id, i);
            int updated = 0;
            for (BrowserScript preset : BrowserScript.builtinScripts()) {
                Integer idx = byId.get(preset.id);
                if (idx != null) {
                    preset.enabled = existing.get(idx).enabled;
                    existing.set(idx, preset);
                } else {
                    existing.add(preset);
                }
                updated++;
            }
            writeScriptsLocked(existing);
            return updated;
        });
    }

    // ---------------------------------------------------------------- scripts

    public List<BrowserScript> listScripts() {
        try {
            return withLock(this::readScriptsLocked);
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    private List<BrowserScript> readScriptsLocked() throws Exception {
        List<BrowserScript> list = new ArrayList<>();
        String raw = readText(scriptsFile);
        if (raw.trim().isEmpty()) return list;
        JSONArray arr = new JSONArray(raw);
        for (int i = 0; i < arr.length(); i++) {
            list.add(BrowserScript.fromJson(arr.getJSONObject(i)));
        }
        return list;
    }

    private void writeScriptsLocked(List<BrowserScript> list) throws Exception {
        JSONArray arr = new JSONArray();
        for (BrowserScript s : list) arr.put(s.toJson());
        writeText(scriptsFile, arr.toString());
    }

    public BrowserScript findScript(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        for (BrowserScript s : listScripts()) {
            if (id.equals(s.id)) return s;
        }
        return null;
    }

    public void saveScript(BrowserScript script) throws Exception {
        if (script == null) throw new IllegalArgumentException("脚本不能为空");
        script.updatedAt = System.currentTimeMillis();
        withLock(() -> {
            List<BrowserScript> list = readScriptsLocked();
            boolean replaced = false;
            for (int i = 0; i < list.size(); i++) {
                if (script.id.equals(list.get(i).id)) {
                    list.set(i, script);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) list.add(0, script);
            writeScriptsLocked(list);
            return null;
        });
    }

    public void deleteScript(String id) throws Exception {
        withLock(() -> {
            List<BrowserScript> list = readScriptsLocked();
            list.removeIf(s -> s.id.equals(id));
            writeScriptsLocked(list);
            return null;
        });
    }

    // ---------------------------------------------------------------- tasks

    public List<BrowserTask> listTasks() {
        try {
            return withLock(this::readTasksLocked);
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    private List<BrowserTask> readTasksLocked() throws Exception {
        List<BrowserTask> list = new ArrayList<>();
        String raw = readText(tasksFile);
        if (raw.trim().isEmpty()) return list;
        JSONArray arr = new JSONArray(raw);
        for (int i = 0; i < arr.length(); i++) {
            list.add(BrowserTask.fromJson(arr.getJSONObject(i)));
        }
        return list;
    }

    private void writeTasksLocked(List<BrowserTask> list) throws Exception {
        JSONArray arr = new JSONArray();
        for (BrowserTask t : list) arr.put(t.toJson());
        writeText(tasksFile, arr.toString());
    }

    public BrowserTask findTask(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        for (BrowserTask t : listTasks()) {
            if (id.equals(t.id)) return t;
        }
        return null;
    }

    public boolean hasEnabledTasks() {
        for (BrowserTask t : listTasks()) {
            if (t.enabled) return true;
        }
        return false;
    }

    public void saveTask(BrowserTask task) throws Exception {
        if (task == null) throw new IllegalArgumentException("任务不能为空");
        BrowserUrls.network(task.url);
        withLock(() -> {
            List<BrowserTask> list = readTasksLocked();
            boolean replaced = false;
            for (int i = 0; i < list.size(); i++) {
                if (task.id.equals(list.get(i).id)) {
                    list.set(i, task);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) list.add(0, task);
            writeTasksLocked(list);
            return null;
        });
    }

    public void updateTaskStatus(String taskId, long runCount, long lastRunAt, String lastResult, String lastError) {
        try {
            withLock(() -> {
                List<BrowserTask> list = readTasksLocked();
                for (BrowserTask t : list) {
                    if (taskId.equals(t.id)) {
                        t.runCount = runCount;
                        t.lastRunAt = lastRunAt;
                        if (lastResult != null) t.lastResult = truncate(lastResult, 180);
                        if (lastError != null) t.lastError = truncate(lastError, 180);
                        break;
                    }
                }
                writeTasksLocked(list);
                return null;
            });
        } catch (Exception ignored) { }
    }

    public void deleteTask(String id) throws Exception {
        withLock(() -> {
            List<BrowserTask> list = readTasksLocked();
            list.removeIf(t -> t.id.equals(id));
            writeTasksLocked(list);
            return null;
        });
    }

    // ---------------------------------------------------------------- logs

    public void appendLog(String source, String level, String message) {
        try {
            final long now = System.currentTimeMillis();
            final JSONObject row = new JSONObject()
                    .put("time", now)
                    .put("source", truncate(source == null ? "脚本" : source, 40))
                    .put("level", level == null ? "LOG" : level)
                    .put("message", truncate(message == null ? "" : message, 360));
            withLock(() -> {
                String raw = readText(logsFile);
                JSONArray arr = raw.trim().isEmpty() ? new JSONArray() : new JSONArray(raw);
                JSONArray next = new JSONArray();
                next.put(row);
                int limit = Math.min(arr.length(), MAX_LOGS - 1);
                for (int i = 0; i < limit; i++) next.put(arr.get(i));
                writeText(logsFile, next.toString());
                return null;
            });
        } catch (Exception ignored) { }
    }

    public List<JSONObject> listLogs() {
        try {
            return withLock(() -> {
                List<JSONObject> rows = new ArrayList<>();
                String raw = readText(logsFile);
                if (raw.trim().isEmpty()) return rows;
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) rows.add(arr.getJSONObject(i));
                return rows;
            });
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    public void clearLogs() {
        try {
            withLock(() -> {
                writeText(logsFile, "[]");
                return null;
            });
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- KV storage for scripts

    public String getKv(String key) {
        if (key == null || key.isEmpty()) return null;
        try {
            return withLock(() -> {
                String raw = readText(kvFile);
                if (raw.trim().isEmpty()) return null;
                JSONObject obj = new JSONObject(raw);
                return obj.has(key) ? obj.optString(key, null) : null;
            });
        } catch (Exception ex) {
            return null;
        }
    }

    public void setKv(String key, String value) {
        if (key == null || key.isEmpty()) return;
        try {
            withLock(() -> {
                String raw = readText(kvFile);
                JSONObject obj = raw.trim().isEmpty() ? new JSONObject() : new JSONObject(raw);
                if (value == null || value.isEmpty()) {
                    obj.remove(key);
                } else {
                    if (!obj.has(key) && obj.length() >= MAX_KV_KEYS) {
                        Iterator<String> it = obj.keys();
                        if (it.hasNext()) { it.next(); it.remove(); }
                    }
                    obj.put(truncate(key, 128), truncate(value, 16384));
                }
                String encoded = obj.toString();
                if (encoded.getBytes(StandardCharsets.UTF_8).length <= MAX_KV_BYTES) {
                    writeText(kvFile, encoded);
                }
                return null;
            });
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- runtime snapshot

    public void writeRuntimeState(boolean running, List<String> activeTaskIds, long totalExecutions, String summary) {
        try {
            JSONObject obj = new JSONObject()
                    .put("running", running)
                    .put("activeCount", activeTaskIds == null ? 0 : activeTaskIds.size())
                    .put("activeIds", new JSONArray(activeTaskIds == null ? new ArrayList<>() : activeTaskIds))
                    .put("totalExecutions", Math.max(0L, totalExecutions))
                    .put("summary", truncate(summary == null ? "" : summary, 160))
                    .put("updatedAt", System.currentTimeMillis());
            withLock(() -> {
                writeText(runtimeFile, obj.toString());
                return null;
            });
        } catch (Exception ignored) { }
    }

    public JSONObject readRuntimeState() {
        try {
            return withLock(() -> {
                String raw = readText(runtimeFile);
                if (raw.trim().isEmpty()) return new JSONObject().put("running", false).put("activeCount", 0);
                return new JSONObject(raw);
            });
        } catch (Exception ex) {
            return new JSONObject();
        }
    }

    // ---------------------------------------------------------------- settings, tabs, bookmarks

    private JSONObject readSettingsLocked() throws Exception {
        String raw = readText(settingsFile);
        JSONObject obj = raw.trim().isEmpty() ? new JSONObject() : new JSONObject(raw);
        if (!obj.has("autoResumeTasksOnOpen")) obj.put("autoResumeTasksOnOpen", true);
        if (!obj.has("autoStartOnBoot")) obj.put("autoStartOnBoot", false);
        if (!obj.has("allowThirdPartyCookies")) obj.put("allowThirdPartyCookies", true);
        return obj;
    }

    public JSONObject readSettings() {
        try {
            return withLock(this::readSettingsLocked);
        } catch (Exception ex) {
            JSONObject fallback = new JSONObject();
            try {
                fallback.put("autoResumeTasksOnOpen", true)
                        .put("autoStartOnBoot", false)
                        .put("allowThirdPartyCookies", true);
            } catch (Exception ignored) { }
            return fallback;
        }
    }

    public void setSettingBoolean(String key, boolean value) {
        try {
            withLock(() -> {
                JSONObject obj = readSettingsLocked();
                obj.put(key, value);
                writeText(settingsFile, obj.toString());
                return null;
            });
        } catch (Exception ignored) { }
    }

    public JSONArray readSavedTabs() {
        try {
            return withLock(() -> {
                String raw = readText(tabsFile);
                return raw.trim().isEmpty() ? new JSONArray() : new JSONArray(raw);
            });
        } catch (Exception ex) {
            return new JSONArray();
        }
    }

    public void writeSavedTabs(JSONArray tabs) {
        try {
            final String encoded = (tabs == null ? new JSONArray() : tabs).toString();
            withLock(() -> {
                writeText(tabsFile, encoded);
                return null;
            });
        } catch (Exception ignored) { }
    }

    public JSONArray readBookmarks() {
        try {
            return withLock(() -> {
                String raw = readText(bookmarksFile);
                return raw.trim().isEmpty() ? new JSONArray() : new JSONArray(raw);
            });
        } catch (Exception ex) {
            return new JSONArray();
        }
    }

    public void writeBookmarks(JSONArray items) throws Exception {
        final String encoded = (items == null ? new JSONArray() : items).toString();
        withLock(() -> {
            writeText(bookmarksFile, encoded);
            return null;
        });
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
