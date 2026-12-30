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
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Process-shared persistent storage for Script Browser (N05) inside :script_browser:
 * userscripts (with built-in presets), background tasks, KV state, runtime snapshots,
 * logs, browser settings, bookmarks, and saved tabs under noBackupFilesDir/script-browser/.
 *
 * <p>Reads are served from an in-memory snapshot cache with O(1) script/task indices,
 * while cold-start hydration and coalesced AtomicFile writes run strictly on a single
 * background writer thread.
 */
public final class BrowserScriptStore {
    static final int MAX_LOGS = 120;
    static final int MAX_KV_KEYS = 256;
    static final int MAX_KV_BYTES = 256 * 1024;
    static final int BUILTIN_SEED_VERSION = 2;
    static final long DEFAULT_FLUSH_DELAY_MS = 40L;

    interface LockedWork<T> {
        T run() throws Exception;
    }

    interface FileOps {
        String readText(File file) throws IOException;
        void writeText(File file, String content) throws IOException;
        <T> T withLock(File lockFile, LockedWork<T> work) throws Exception;
    }

    private enum Domain {
        SCRIPTS,
        TASKS,
        LOGS,
        KV,
        RUNTIME,
        SETTINGS,
        TABS,
        BOOKMARKS
    }

    private static final FileOps ANDROID_FILE_OPS = new FileOps() {
        @Override public String readText(File file) throws IOException {
            if (!file.exists()) return "";
            byte[] bytes = new AtomicFile(file).readFully();
            return new String(bytes, StandardCharsets.UTF_8);
        }

        @Override public void writeText(File file, String content) throws IOException {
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

        @Override public <T> T withLock(File lockFile, LockedWork<T> work) throws Exception {
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileLock ignored = raf.getChannel().lock()) {
                return work.run();
            }
        }
    };

    private static final Object INSTANCE_LOCK = new Object();
    private static volatile BrowserScriptStore instance;

    private final File root;
    private final File legacyRoot;
    private final File lockFile;
    private final File scriptsFile;
    private final File tasksFile;
    private final File logsFile;
    private final File kvFile;
    private final File runtimeFile;
    private final File settingsFile;
    private final File tabsFile;
    private final File bookmarksFile;
    private final FileOps fileOps;
    private final long flushDelayMs;

    private final Object cacheLock = new Object();
    private final CountDownLatch hydratedLatch = new CountDownLatch(1);
    private final ScheduledExecutorService writerExecutor;

    private volatile boolean hydrated;
    private final List<Runnable> readyCallbacks = new ArrayList<>();

    private List<BrowserScript> scriptsCache = new ArrayList<>();
    private Map<String, BrowserScript> scriptsById = new HashMap<>();
    private List<BrowserTask> tasksCache = new ArrayList<>();
    private Map<String, BrowserTask> tasksById = new HashMap<>();
    private List<JSONObject> logsCache = new ArrayList<>();
    private LinkedHashMap<String, String> kvCache = new LinkedHashMap<>();
    private HashMap<String, Integer> kvEntryBytes = new HashMap<>();
    private int kvSumEntryBytes;
    private JSONObject runtimeCache = defaultRuntime();
    private JSONObject settingsCache = defaultSettings();
    private JSONArray tabsCache = new JSONArray();
    private JSONArray bookmarksCache = new JSONArray();

    private final EnumSet<Domain> dirtyDomains = EnumSet.noneOf(Domain.class);
    private boolean flushScheduled;

    /** Returns the process-wide singleton store inside :script_browser. */
    public static BrowserScriptStore getInstance(Context context) throws IOException {
        if (context == null) throw new IllegalArgumentException("Context 不能为空");
        BrowserScriptStore current = instance;
        if (current != null) return current;
        synchronized (INSTANCE_LOCK) {
            if (instance == null) {
                File noBackup = context.getApplicationContext().getNoBackupFilesDir();
                if (noBackup == null) throw new IOException("无法获取脚本浏览器存储目录");
                instance = new BrowserScriptStore(
                        new File(noBackup, "script-browser"),
                        new File(noBackup, "private-browser"),
                        ANDROID_FILE_OPS,
                        DEFAULT_FLUSH_DELAY_MS);
            }
            return instance;
        }
    }

    /** Returns true if the process-wide singleton store has been initialized. */
    static boolean hasActiveInstance() {
        return instance != null;
    }

    /**
     * Flushes pending writes on the process-wide singleton store if initialized.
     * Safe to call from a background thread before process termination.
     */
    static boolean flushActiveInstanceIfPresent(long timeoutMs) {
        BrowserScriptStore current = instance;
        return current == null || current.flushPendingWrites(timeoutMs);
    }

    public BrowserScriptStore(Context context) throws IOException {
        this(resolveRoot(context), resolveLegacyRoot(context), ANDROID_FILE_OPS, DEFAULT_FLUSH_DELAY_MS);
    }

    BrowserScriptStore(File root, File legacyRoot, FileOps fileOps, long flushDelayMs) {
        if (root == null) throw new IllegalArgumentException("存储目录不能为空");
        this.root = root;
        this.legacyRoot = legacyRoot;
        this.lockFile = new File(root, "scripts.lock");
        this.scriptsFile = new File(root, "scripts.json");
        this.tasksFile = new File(root, "tasks.json");
        this.logsFile = new File(root, "script-logs.json");
        this.kvFile = new File(root, "script-kv.json");
        this.runtimeFile = new File(root, "task-runtime.json");
        this.settingsFile = new File(root, "settings.json");
        this.tabsFile = new File(root, "tabs.json");
        this.bookmarksFile = new File(root, "bookmarks.json");
        this.fileOps = fileOps != null ? fileOps : ANDROID_FILE_OPS;
        this.flushDelayMs = Math.max(0L, flushDelayMs);
        this.writerExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "script-store-io");
            t.setDaemon(true);
            return t;
        });
        this.writerExecutor.execute(this::hydrateFromDisk);
    }

    private static File resolveRoot(Context context) throws IOException {
        if (context == null) throw new IllegalArgumentException("Context 不能为空");
        File noBackup = context.getApplicationContext().getNoBackupFilesDir();
        if (noBackup == null) throw new IOException("无法获取脚本浏览器存储目录");
        return new File(noBackup, "script-browser");
    }

    private static File resolveLegacyRoot(Context context) {
        File noBackup = context.getApplicationContext().getNoBackupFilesDir();
        return noBackup == null ? null : new File(noBackup, "private-browser");
    }

    /** Returns true once cold-start disk hydration has completed. */
    public boolean isHydrated() {
        return hydrated;
    }

    /**
     * Registers a callback to run once cold-start hydration completes.
     * If already hydrated, invokes {@code onReady} immediately on the caller thread;
     * otherwise invokes it on the background store thread when hydration finishes.
     */
    public void initializeAsync(Runnable onReady) {
        if (onReady == null) return;
        boolean runNow;
        synchronized (cacheLock) {
            runNow = hydrated;
            if (!runNow) {
                readyCallbacks.add(onReady);
            }
        }
        if (runNow) {
            onReady.run();
        }
    }

    /**
     * Flushes all pending dirty domains to disk on the background writer thread and waits
     * up to {@code timeoutMs} milliseconds for completion. Call from a background thread
     * before process termination.
     */
    public boolean flushPendingWrites(long timeoutMs) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        try {
            if (!hydratedLatch.await(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS)) {
                return false;
            }
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            Future<?> future = writerExecutor.submit(this::flushDirtyOnWriter);
            future.get(remainingMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ex) {
            return false;
        }
    }

    void shutdownForTest() {
        flushPendingWrites(2000L);
        writerExecutor.shutdownNow();
    }

    private void ensureHydrated() {
        if (hydrated) return;
        boolean interrupted = false;
        while (!hydrated) {
            try {
                hydratedLatch.await();
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- cold-start hydration

    private void hydrateFromDisk() {
        List<BrowserScript> loadedScripts = new ArrayList<>();
        List<BrowserTask> loadedTasks = new ArrayList<>();
        List<JSONObject> loadedLogs = new ArrayList<>();
        LinkedHashMap<String, String> loadedKv = new LinkedHashMap<>();
        JSONObject loadedRuntime = defaultRuntime();
        JSONObject loadedSettings = defaultSettings();
        JSONArray loadedTabs = new JSONArray();
        JSONArray loadedBookmarks = new JSONArray();

        try {
            if (!root.isDirectory() && !root.mkdirs()) {
                throw new IOException("无法创建脚本浏览器存储目录");
            }
            fileOps.withLock(lockFile, () -> {
                migrateLegacyFromPrivateBrowserLocked(legacyRoot);
                JSONObject settings = readSettingsLocked();
                List<BrowserScript> scripts = readScriptsLocked();
                ensureBuiltinScriptsSeededLocked(settings, scripts);

                loadedSettings.keys(); // touch
                copySettingsInto(settings, loadedSettings);
                loadedScripts.addAll(scripts);
                loadedTasks.addAll(readTasksLocked());
                loadedLogs.addAll(readLogsLocked());
                loadedKv.putAll(readKvLocked());
                JSONObject rt = readRuntimeLocked();
                copyJsonFields(rt, loadedRuntime);
                JSONArray tabs = readJsonArrayLocked(tabsFile);
                for (int i = 0; i < tabs.length(); i++) loadedTabs.put(tabs.get(i));
                JSONArray bookmarks = readJsonArrayLocked(bookmarksFile);
                for (int i = 0; i < bookmarks.length(); i++) loadedBookmarks.put(bookmarks.get(i));
                return null;
            });
        } catch (Exception ignored) {
            // Keep safe defaults in cache if disk hydration partially fails.
        }

        List<Runnable> callbacks;
        synchronized (cacheLock) {
            scriptsCache = loadedScripts;
            scriptsById = indexScripts(loadedScripts);
            tasksCache = loadedTasks;
            tasksById = indexTasks(loadedTasks);
            logsCache = loadedLogs;
            kvCache = loadedKv;
            kvEntryBytes = new HashMap<>(loadedKv.size() * 2);
            kvSumEntryBytes = 0;
            for (Map.Entry<String, String> entry : loadedKv.entrySet()) {
                int entrySize = computeKvEntryBytes(entry.getKey(), entry.getValue());
                kvEntryBytes.put(entry.getKey(), entrySize);
                kvSumEntryBytes += entrySize;
            }
            runtimeCache = loadedRuntime;
            settingsCache = loadedSettings;
            tabsCache = loadedTabs;
            bookmarksCache = loadedBookmarks;
            hydrated = true;
            callbacks = new ArrayList<>(readyCallbacks);
            readyCallbacks.clear();
        }
        hydratedLatch.countDown();
        for (Runnable callback : callbacks) {
            try {
                callback.run();
            } catch (Exception ignored) { }
        }
    }

    private void migrateLegacyFromPrivateBrowserLocked(File legacy) {
        if (legacy == null || !legacy.isDirectory()) return;
        copyIfMissing(new File(legacy, "scripts.json"), scriptsFile);
        copyIfMissing(new File(legacy, "tasks.json"), tasksFile);
        copyIfMissing(new File(legacy, "script-kv.json"), kvFile);
        copyIfMissing(new File(legacy, "script-logs.json"), logsFile);
    }

    private static void copyIfMissing(File src, File dst) {
        if (!src.isFile() || dst.exists()) return;
        try {
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) { }
    }

    private void ensureBuiltinScriptsSeededLocked(JSONObject settings, List<BrowserScript> existing) throws Exception {
        int seeded = settings.optInt("builtinSeedVersion", 0);
        if (seeded >= BUILTIN_SEED_VERSION && scriptsFile.exists()) return;
        Map<String, Integer> byId = new HashMap<>();
        for (int i = 0; i < existing.size(); i++) byId.put(existing.get(i).id, i);
        boolean changed = false;
        for (BrowserScript preset : BrowserScript.builtinScripts()) {
            if (!byId.containsKey(preset.id)) {
                existing.add(preset);
                changed = true;
            }
        }
        if (changed || !scriptsFile.exists()) {
            fileOps.writeText(scriptsFile, encodeScripts(existing));
        }
        settings.put("builtinSeedVersion", BUILTIN_SEED_VERSION);
        fileOps.writeText(settingsFile, settings.toString());
    }

    // ---------------------------------------------------------------- async coalesced flush

    private void markDirtyLocked(Domain domain) {
        dirtyDomains.add(domain);
        if (!flushScheduled) {
            flushScheduled = true;
            if (flushDelayMs <= 0L) {
                writerExecutor.execute(this::flushDirtyOnWriter);
            } else {
                writerExecutor.schedule(this::flushDirtyOnWriter, flushDelayMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void flushDirtyOnWriter() {
        while (true) {
            EnumSet<Domain> toFlush;
            List<BrowserScript> scriptsSnapshot = null;
            List<BrowserTask> tasksSnapshot = null;
            List<JSONObject> logsSnapshot = null;
            LinkedHashMap<String, String> kvSnapshot = null;
            String runtimePayload = null;
            String settingsPayload = null;
            String tabsPayload = null;
            String bookmarksPayload = null;

            synchronized (cacheLock) {
                flushScheduled = false;
                if (dirtyDomains.isEmpty()) {
                    return;
                }
                toFlush = EnumSet.copyOf(dirtyDomains);
                dirtyDomains.clear();
                if (toFlush.contains(Domain.SCRIPTS)) {
                    scriptsSnapshot = copyScriptList(scriptsCache);
                }
                if (toFlush.contains(Domain.TASKS)) {
                    tasksSnapshot = copyTaskList(tasksCache);
                }
                if (toFlush.contains(Domain.LOGS)) {
                    logsSnapshot = copyJsonObjectList(logsCache);
                }
                if (toFlush.contains(Domain.KV)) {
                    kvSnapshot = new LinkedHashMap<>(kvCache);
                }
                if (toFlush.contains(Domain.RUNTIME)) {
                    runtimePayload = runtimeCache.toString();
                }
                if (toFlush.contains(Domain.SETTINGS)) {
                    settingsPayload = settingsCache.toString();
                }
                if (toFlush.contains(Domain.TABS)) {
                    tabsPayload = tabsCache.toString();
                }
                if (toFlush.contains(Domain.BOOKMARKS)) {
                    bookmarksPayload = bookmarksCache.toString();
                }
            }

            // Serialize outside cacheLock and write under FileLock on the single writer thread.
            EnumMap<Domain, String> payloads = new EnumMap<>(Domain.class);
            if (scriptsSnapshot != null) payloads.put(Domain.SCRIPTS, encodeScripts(scriptsSnapshot));
            if (tasksSnapshot != null) payloads.put(Domain.TASKS, encodeTasks(tasksSnapshot));
            if (logsSnapshot != null) payloads.put(Domain.LOGS, encodeLogs(logsSnapshot));
            if (kvSnapshot != null) payloads.put(Domain.KV, encodeKv(kvSnapshot));
            if (runtimePayload != null) payloads.put(Domain.RUNTIME, runtimePayload);
            if (settingsPayload != null) payloads.put(Domain.SETTINGS, settingsPayload);
            if (tabsPayload != null) payloads.put(Domain.TABS, tabsPayload);
            if (bookmarksPayload != null) payloads.put(Domain.BOOKMARKS, bookmarksPayload);

            try {
                if (!root.isDirectory()) {
                    root.mkdirs();
                }
                fileOps.withLock(lockFile, () -> {
                    for (Map.Entry<Domain, String> entry : payloads.entrySet()) {
                        fileOps.writeText(fileFor(entry.getKey()), entry.getValue());
                    }
                    return null;
                });
            } catch (Exception ignored) { }
        }
    }

    private File fileFor(Domain domain) {
        switch (domain) {
            case SCRIPTS: return scriptsFile;
            case TASKS: return tasksFile;
            case LOGS: return logsFile;
            case KV: return kvFile;
            case RUNTIME: return runtimeFile;
            case SETTINGS: return settingsFile;
            case TABS: return tabsFile;
            case BOOKMARKS: return bookmarksFile;
            default: throw new IllegalStateException("Unknown domain: " + domain);
        }
    }

    // ---------------------------------------------------------------- built-in presets

    /** Restores missing built-in scripts and refreshes their code while keeping user scripts intact. */
    public int restoreBuiltinScripts() throws Exception {
        ensureHydrated();
        List<BrowserScript> builtins = BrowserScript.builtinScripts();
        synchronized (cacheLock) {
            Map<String, Integer> byId = new HashMap<>();
            for (int i = 0; i < scriptsCache.size(); i++) {
                byId.put(scriptsCache.get(i).id, i);
            }
            int updated = 0;
            for (BrowserScript preset : builtins) {
                BrowserScript copy = copyScript(preset);
                Integer idx = byId.get(copy.id);
                if (idx != null) {
                    copy.enabled = scriptsCache.get(idx).enabled;
                    scriptsCache.set(idx, copy);
                } else {
                    scriptsCache.add(copy);
                    byId.put(copy.id, scriptsCache.size() - 1);
                }
                scriptsById.put(copy.id, copy);
                updated++;
            }
            markDirtyLocked(Domain.SCRIPTS);
            return updated;
        }
    }

    // ---------------------------------------------------------------- scripts

    public List<BrowserScript> listScripts() {
        ensureHydrated();
        synchronized (cacheLock) {
            return copyScriptList(scriptsCache);
        }
    }

    private List<BrowserScript> readScriptsLocked() throws Exception {
        List<BrowserScript> list = new ArrayList<>();
        String raw = fileOps.readText(scriptsFile);
        if (raw.trim().isEmpty()) return list;
        JSONArray arr = new JSONArray(raw);
        for (int i = 0; i < arr.length(); i++) {
            list.add(BrowserScript.fromJson(arr.getJSONObject(i)));
        }
        return list;
    }

    private static String encodeScripts(List<BrowserScript> list) {
        JSONArray arr = new JSONArray();
        for (BrowserScript s : list) arr.put(s.toJson());
        return arr.toString();
    }

    public BrowserScript findScript(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        ensureHydrated();
        synchronized (cacheLock) {
            BrowserScript found = scriptsById.get(id);
            return found == null ? null : copyScript(found);
        }
    }

    public void saveScript(BrowserScript script) throws Exception {
        if (script == null) throw new IllegalArgumentException("脚本不能为空");
        ensureHydrated();
        script.updatedAt = System.currentTimeMillis();
        BrowserScript copy = copyScript(script);
        synchronized (cacheLock) {
            boolean replaced = false;
            for (int i = 0; i < scriptsCache.size(); i++) {
                if (copy.id.equals(scriptsCache.get(i).id)) {
                    scriptsCache.set(i, copy);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) scriptsCache.add(0, copy);
            scriptsById.put(copy.id, copy);
            markDirtyLocked(Domain.SCRIPTS);
        }
    }

    public void deleteScript(String id) throws Exception {
        ensureHydrated();
        synchronized (cacheLock) {
            scriptsCache.removeIf(s -> s.id.equals(id));
            scriptsById.remove(id);
            markDirtyLocked(Domain.SCRIPTS);
        }
    }

    // ---------------------------------------------------------------- tasks

    public List<BrowserTask> listTasks() {
        ensureHydrated();
        synchronized (cacheLock) {
            return copyTaskList(tasksCache);
        }
    }

    private List<BrowserTask> readTasksLocked() throws Exception {
        List<BrowserTask> list = new ArrayList<>();
        String raw = fileOps.readText(tasksFile);
        if (raw.trim().isEmpty()) return list;
        JSONArray arr = new JSONArray(raw);
        for (int i = 0; i < arr.length(); i++) {
            list.add(BrowserTask.fromJson(arr.getJSONObject(i)));
        }
        return list;
    }

    private static String encodeTasks(List<BrowserTask> list) {
        JSONArray arr = new JSONArray();
        for (BrowserTask t : list) arr.put(t.toJson());
        return arr.toString();
    }

    public BrowserTask findTask(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        ensureHydrated();
        synchronized (cacheLock) {
            BrowserTask found = tasksById.get(id);
            return found == null ? null : copyTask(found);
        }
    }

    public boolean hasEnabledTasks() {
        ensureHydrated();
        synchronized (cacheLock) {
            for (BrowserTask t : tasksCache) {
                if (t.enabled) return true;
            }
            return false;
        }
    }

    public void saveTask(BrowserTask task) throws Exception {
        if (task == null) throw new IllegalArgumentException("任务不能为空");
        BrowserUrls.network(task.url);
        ensureHydrated();
        BrowserTask copy = copyTask(task);
        synchronized (cacheLock) {
            boolean replaced = false;
            for (int i = 0; i < tasksCache.size(); i++) {
                if (copy.id.equals(tasksCache.get(i).id)) {
                    tasksCache.set(i, copy);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) tasksCache.add(0, copy);
            tasksById.put(copy.id, copy);
            markDirtyLocked(Domain.TASKS);
        }
    }

    public void updateTaskStatus(String taskId, long runCount, long lastRunAt, String lastResult, String lastError) {
        if (taskId == null) return;
        ensureHydrated();
        String truncResult = lastResult != null ? truncate(lastResult, 180) : null;
        String truncError = lastError != null ? truncate(lastError, 180) : null;
        synchronized (cacheLock) {
            BrowserTask t = tasksById.get(taskId);
            if (t != null) {
                t.runCount = runCount;
                t.lastRunAt = lastRunAt;
                if (truncResult != null) t.lastResult = truncResult;
                if (truncError != null) t.lastError = truncError;
                markDirtyLocked(Domain.TASKS);
            }
        }
    }

    public void deleteTask(String id) throws Exception {
        ensureHydrated();
        synchronized (cacheLock) {
            tasksCache.removeIf(t -> t.id.equals(id));
            tasksById.remove(id);
            markDirtyLocked(Domain.TASKS);
        }
    }

    // ---------------------------------------------------------------- logs

    public void appendLog(String source, String level, String message) {
        ensureHydrated();
        try {
            final long now = System.currentTimeMillis();
            final JSONObject row = new JSONObject()
                    .put("time", now)
                    .put("source", truncate(source == null ? "脚本" : source, 40))
                    .put("level", level == null ? "LOG" : level)
                    .put("message", truncate(message == null ? "" : message, 360));
            synchronized (cacheLock) {
                logsCache.add(0, row);
                while (logsCache.size() > MAX_LOGS) {
                    logsCache.remove(logsCache.size() - 1);
                }
                markDirtyLocked(Domain.LOGS);
            }
        } catch (Exception ignored) { }
    }

    private List<JSONObject> readLogsLocked() throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        String raw = fileOps.readText(logsFile);
        if (raw.trim().isEmpty()) return rows;
        JSONArray arr = new JSONArray(raw);
        int limit = Math.min(arr.length(), MAX_LOGS);
        for (int i = 0; i < limit; i++) {
            rows.add(arr.getJSONObject(i));
        }
        return rows;
    }

    private static String encodeLogs(List<JSONObject> rows) {
        JSONArray arr = new JSONArray();
        for (JSONObject row : rows) arr.put(row);
        return arr.toString();
    }

    public List<JSONObject> listLogs() {
        ensureHydrated();
        synchronized (cacheLock) {
            return copyJsonObjectList(logsCache);
        }
    }

    public void clearLogs() {
        ensureHydrated();
        synchronized (cacheLock) {
            logsCache.clear();
            markDirtyLocked(Domain.LOGS);
        }
    }

    // ---------------------------------------------------------------- KV storage for scripts

    private LinkedHashMap<String, String> readKvLocked() throws Exception {
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        String raw = fileOps.readText(kvFile);
        if (raw.trim().isEmpty()) return map;
        JSONObject obj = new JSONObject(raw);
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!obj.isNull(k)) {
                map.put(k, obj.optString(k, null));
            }
        }
        return map;
    }

    private static String encodeKv(Map<String, String> map) {
        JSONObject obj = new JSONObject();
        try {
            for (Map.Entry<String, String> entry : map.entrySet()) {
                obj.put(entry.getKey(), entry.getValue());
            }
        } catch (Exception ignored) { }
        return obj.toString();
    }

    private static int computeKvEntryBytes(String key, String value) {
        return JSONObject.quote(key).getBytes(StandardCharsets.UTF_8).length
                + 1
                + JSONObject.quote(value).getBytes(StandardCharsets.UTF_8).length;
    }

    private static int totalKvJsonBytes(int sumEntryBytes, int entryCount) {
        return 2 + sumEntryBytes + (entryCount > 1 ? entryCount - 1 : 0);
    }

    public String getKv(String key) {
        if (key == null || key.isEmpty()) return null;
        ensureHydrated();
        synchronized (cacheLock) {
            return kvCache.get(key);
        }
    }

    public void setKv(String key, String value) {
        if (key == null || key.isEmpty()) return;
        ensureHydrated();
        if (value == null || value.isEmpty()) {
            synchronized (cacheLock) {
                if (kvCache.remove(key) != null) {
                    Integer removedBytes = kvEntryBytes.remove(key);
                    if (removedBytes != null) kvSumEntryBytes -= removedBytes;
                }
                markDirtyLocked(Domain.KV);
            }
            return;
        }
        final String storedKey = truncate(key, 128);
        final String storedVal = truncate(value, 16384);
        final int newEntrySize = computeKvEntryBytes(storedKey, storedVal);
        synchronized (cacheLock) {
            boolean existed = kvCache.containsKey(storedKey);
            int candidateCount = kvCache.size();
            int candidateSum = kvSumEntryBytes;
            String evictedKey = null;
            int evictedBytes = 0;

            if (existed) {
                Integer oldBytes = kvEntryBytes.get(storedKey);
                candidateSum -= (oldBytes == null ? 0 : oldBytes);
                candidateSum += newEntrySize;
            } else {
                if (candidateCount >= MAX_KV_KEYS) {
                    Iterator<Map.Entry<String, String>> it = kvCache.entrySet().iterator();
                    if (it.hasNext()) {
                        Map.Entry<String, String> first = it.next();
                        evictedKey = first.getKey();
                        Integer eb = kvEntryBytes.get(evictedKey);
                        evictedBytes = eb == null ? 0 : eb;
                        candidateSum -= evictedBytes;
                        candidateCount--;
                    }
                }
                candidateSum += newEntrySize;
                candidateCount++;
            }

            if (totalKvJsonBytes(candidateSum, candidateCount) > MAX_KV_BYTES) {
                return;
            }
            if (evictedKey != null) {
                kvCache.remove(evictedKey);
                kvEntryBytes.remove(evictedKey);
            }
            kvCache.put(storedKey, storedVal);
            kvEntryBytes.put(storedKey, newEntrySize);
            kvSumEntryBytes = candidateSum;
            markDirtyLocked(Domain.KV);
        }
    }

    // ---------------------------------------------------------------- runtime snapshot

    private static JSONObject defaultRuntime() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("running", false).put("activeCount", 0);
        } catch (Exception ignored) { }
        return obj;
    }

    private JSONObject readRuntimeLocked() throws Exception {
        String raw = fileOps.readText(runtimeFile);
        if (raw.trim().isEmpty()) return defaultRuntime();
        return new JSONObject(raw);
    }

    public void writeRuntimeState(boolean running, List<String> activeTaskIds, long totalExecutions, String summary) {
        ensureHydrated();
        try {
            JSONObject obj = new JSONObject()
                    .put("running", running)
                    .put("activeCount", activeTaskIds == null ? 0 : activeTaskIds.size())
                    .put("activeIds", new JSONArray(activeTaskIds == null ? new ArrayList<>() : activeTaskIds))
                    .put("totalExecutions", Math.max(0L, totalExecutions))
                    .put("summary", truncate(summary == null ? "" : summary, 160))
                    .put("updatedAt", System.currentTimeMillis());
            synchronized (cacheLock) {
                runtimeCache = obj;
                markDirtyLocked(Domain.RUNTIME);
            }
        } catch (Exception ignored) { }
    }

    public JSONObject readRuntimeState() {
        ensureHydrated();
        synchronized (cacheLock) {
            return copyJsonObject(runtimeCache);
        }
    }

    // ---------------------------------------------------------------- settings, tabs, bookmarks

    private static JSONObject defaultSettings() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("autoResumeTasksOnOpen", true)
                    .put("autoStartOnBoot", false)
                    .put("allowThirdPartyCookies", true);
        } catch (Exception ignored) { }
        return obj;
    }

    private JSONObject readSettingsLocked() throws Exception {
        String raw = fileOps.readText(settingsFile);
        JSONObject obj = raw.trim().isEmpty() ? new JSONObject() : new JSONObject(raw);
        if (!obj.has("autoResumeTasksOnOpen")) obj.put("autoResumeTasksOnOpen", true);
        if (!obj.has("autoStartOnBoot")) obj.put("autoStartOnBoot", false);
        if (!obj.has("allowThirdPartyCookies")) obj.put("allowThirdPartyCookies", true);
        return obj;
    }

    public JSONObject readSettings() {
        ensureHydrated();
        synchronized (cacheLock) {
            return copyJsonObject(settingsCache);
        }
    }

    public void setSettingBoolean(String key, boolean value) {
        if (key == null) return;
        ensureHydrated();
        synchronized (cacheLock) {
            try {
                settingsCache.put(key, value);
                markDirtyLocked(Domain.SETTINGS);
            } catch (Exception ignored) { }
        }
    }

    private JSONArray readJsonArrayLocked(File file) throws Exception {
        String raw = fileOps.readText(file);
        return raw.trim().isEmpty() ? new JSONArray() : new JSONArray(raw);
    }

    public JSONArray readSavedTabs() {
        ensureHydrated();
        synchronized (cacheLock) {
            return copyJsonArray(tabsCache);
        }
    }

    public void writeSavedTabs(JSONArray tabs) {
        ensureHydrated();
        JSONArray copy = copyJsonArray(tabs == null ? new JSONArray() : tabs);
        synchronized (cacheLock) {
            tabsCache = copy;
            markDirtyLocked(Domain.TABS);
        }
    }

    public JSONArray readBookmarks() {
        ensureHydrated();
        synchronized (cacheLock) {
            return copyJsonArray(bookmarksCache);
        }
    }

    public void writeBookmarks(JSONArray items) throws Exception {
        ensureHydrated();
        JSONArray copy = copyJsonArray(items == null ? new JSONArray() : items);
        synchronized (cacheLock) {
            bookmarksCache = copy;
            markDirtyLocked(Domain.BOOKMARKS);
        }
    }

    // ---------------------------------------------------------------- defensive copy & helpers

    private static Map<String, BrowserScript> indexScripts(List<BrowserScript> list) {
        Map<String, BrowserScript> map = new HashMap<>(list.size() * 2);
        for (BrowserScript s : list) {
            if (s != null && s.id != null) map.put(s.id, s);
        }
        return map;
    }

    private static Map<String, BrowserTask> indexTasks(List<BrowserTask> list) {
        Map<String, BrowserTask> map = new HashMap<>(list.size() * 2);
        for (BrowserTask t : list) {
            if (t != null && t.id != null) map.put(t.id, t);
        }
        return map;
    }

    private static BrowserScript copyScript(BrowserScript src) {
        BrowserScript copy = new BrowserScript();
        copy.id = src.id;
        copy.name = src.name;
        copy.enabled = src.enabled;
        copy.builtin = src.builtin;
        copy.match = src.match;
        copy.runAt = src.runAt;
        copy.intervalSec = src.intervalSec;
        copy.code = src.code;
        copy.updatedAt = src.updatedAt;
        return copy;
    }

    private static List<BrowserScript> copyScriptList(List<BrowserScript> src) {
        List<BrowserScript> out = new ArrayList<>(src.size());
        for (BrowserScript s : src) out.add(copyScript(s));
        return out;
    }

    private static BrowserTask copyTask(BrowserTask src) {
        BrowserTask copy = new BrowserTask();
        copy.id = src.id;
        copy.name = src.name;
        copy.url = src.url;
        copy.scriptId = src.scriptId;
        copy.inlineCode = src.inlineCode;
        copy.mode = src.mode;
        copy.intervalSec = src.intervalSec;
        copy.enabled = src.enabled;
        copy.runCount = src.runCount;
        copy.lastRunAt = src.lastRunAt;
        copy.lastResult = src.lastResult;
        copy.lastError = src.lastError;
        return copy;
    }

    private static List<BrowserTask> copyTaskList(List<BrowserTask> src) {
        List<BrowserTask> out = new ArrayList<>(src.size());
        for (BrowserTask t : src) out.add(copyTask(t));
        return out;
    }

    private static JSONObject copyJsonObject(JSONObject src) {
        if (src == null) return new JSONObject();
        try {
            return new JSONObject(src.toString());
        } catch (Exception ex) {
            return new JSONObject();
        }
    }

    private static List<JSONObject> copyJsonObjectList(List<JSONObject> src) {
        List<JSONObject> out = new ArrayList<>(src.size());
        for (JSONObject row : src) out.add(copyJsonObject(row));
        return out;
    }

    private static JSONArray copyJsonArray(JSONArray src) {
        if (src == null) return new JSONArray();
        try {
            return new JSONArray(src.toString());
        } catch (Exception ex) {
            return new JSONArray();
        }
    }

    private static void copyJsonFields(JSONObject src, JSONObject dst) throws Exception {
        Iterator<String> it = src.keys();
        while (it.hasNext()) {
            String k = it.next();
            dst.put(k, src.get(k));
        }
    }

    private static void copySettingsInto(JSONObject src, JSONObject dst) throws Exception {
        copyJsonFields(src, dst);
        if (!dst.has("autoResumeTasksOnOpen")) dst.put("autoResumeTasksOnOpen", true);
        if (!dst.has("autoStartOnBoot")) dst.put("autoStartOnBoot", false);
        if (!dst.has("allowThirdPartyCookies")) dst.put("allowThirdPartyCookies", true);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
