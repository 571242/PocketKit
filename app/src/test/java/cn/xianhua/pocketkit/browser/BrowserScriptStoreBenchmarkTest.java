package cn.xianhua.pocketkit.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Concurrency benchmark and regression tests comparing synchronous FileLock + fsync
 * baseline behavior against the process-shared snapshot-cached async {@link BrowserScriptStore}.
 */
public final class BrowserScriptStoreBenchmarkTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private final List<BrowserScriptStore> storesToClose = new ArrayList<>();

    @After
    public void tearDown() {
        for (BrowserScriptStore store : storesToClose) {
            store.shutdownForTest();
        }
        storesToClose.clear();
    }

    /**
     * Minimal replica of the pre-fix synchronous FileLock + fsync BrowserScriptStore
     * for apples-to-apples baseline latency comparison on the same filesystem.
     */
    private static final class SynchronousBaselineStore {
        private final File lockFile;
        private final File scriptsFile;
        private final File tasksFile;
        private final File logsFile;
        private final File kvFile;
        private final File runtimeFile;
        private final File tabsFile;
        private final BrowserScriptStoreTest.RecordingJvmFileOps ops;

        SynchronousBaselineStore(File root, BrowserScriptStoreTest.RecordingJvmFileOps ops) {
            this.ops = ops;
            root.mkdirs();
            this.lockFile = new File(root, "scripts.lock");
            this.scriptsFile = new File(root, "scripts.json");
            this.tasksFile = new File(root, "tasks.json");
            this.logsFile = new File(root, "script-logs.json");
            this.kvFile = new File(root, "script-kv.json");
            this.runtimeFile = new File(root, "task-runtime.json");
            this.tabsFile = new File(root, "tabs.json");
        }

        private synchronized <T> T withLock(BrowserScriptStore.LockedWork<T> work) throws Exception {
            return ops.withLock(lockFile, work);
        }

        void saveScript(BrowserScript s) throws Exception {
            withLock(() -> {
                List<BrowserScript> list = readScriptsLocked();
                list.add(0, s);
                JSONArray arr = new JSONArray();
                for (BrowserScript item : list) arr.put(item.toJson());
                ops.writeText(scriptsFile, arr.toString());
                return null;
            });
        }

        List<BrowserScript> listScripts() throws Exception {
            return withLock(this::readScriptsLocked);
        }

        private List<BrowserScript> readScriptsLocked() throws Exception {
            List<BrowserScript> list = new ArrayList<>();
            String raw = ops.readText(scriptsFile);
            if (raw.trim().isEmpty()) return list;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) list.add(BrowserScript.fromJson(arr.getJSONObject(i)));
            return list;
        }

        BrowserScript findScript(String id) throws Exception {
            for (BrowserScript s : listScripts()) {
                if (id.equals(s.id)) return s;
            }
            return null;
        }

        void saveTask(BrowserTask t) throws Exception {
            withLock(() -> {
                List<BrowserTask> list = readTasksLocked();
                list.add(0, t);
                JSONArray arr = new JSONArray();
                for (BrowserTask item : list) arr.put(item.toJson());
                ops.writeText(tasksFile, arr.toString());
                return null;
            });
        }

        List<BrowserTask> listTasks() throws Exception {
            return withLock(this::readTasksLocked);
        }

        private List<BrowserTask> readTasksLocked() throws Exception {
            List<BrowserTask> list = new ArrayList<>();
            String raw = ops.readText(tasksFile);
            if (raw.trim().isEmpty()) return list;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) list.add(BrowserTask.fromJson(arr.getJSONObject(i)));
            return list;
        }

        void updateTaskStatus(String taskId, long runCount, long lastRunAt, String res, String err) throws Exception {
            withLock(() -> {
                List<BrowserTask> list = readTasksLocked();
                for (BrowserTask t : list) {
                    if (taskId.equals(t.id)) {
                        t.runCount = runCount;
                        t.lastRunAt = lastRunAt;
                        t.lastResult = res;
                        t.lastError = err;
                        break;
                    }
                }
                JSONArray arr = new JSONArray();
                for (BrowserTask item : list) arr.put(item.toJson());
                ops.writeText(tasksFile, arr.toString());
                return null;
            });
        }

        void appendLog(String source, String level, String message) throws Exception {
            JSONObject row = new JSONObject()
                    .put("time", System.currentTimeMillis())
                    .put("source", source)
                    .put("level", level)
                    .put("message", message);
            withLock(() -> {
                String raw = ops.readText(logsFile);
                JSONArray arr = raw.trim().isEmpty() ? new JSONArray() : new JSONArray(raw);
                JSONArray next = new JSONArray();
                next.put(row);
                int limit = Math.min(arr.length(), BrowserScriptStore.MAX_LOGS - 1);
                for (int i = 0; i < limit; i++) next.put(arr.get(i));
                ops.writeText(logsFile, next.toString());
                return null;
            });
        }

        void setKv(String key, String value) throws Exception {
            withLock(() -> {
                String raw = ops.readText(kvFile);
                JSONObject obj = raw.trim().isEmpty() ? new JSONObject() : new JSONObject(raw);
                if (!obj.has(key) && obj.length() >= BrowserScriptStore.MAX_KV_KEYS) {
                    Iterator<String> it = obj.keys();
                    if (it.hasNext()) { it.next(); it.remove(); }
                }
                obj.put(key, value);
                String encoded = obj.toString();
                if (encoded.getBytes(StandardCharsets.UTF_8).length <= BrowserScriptStore.MAX_KV_BYTES) {
                    ops.writeText(kvFile, encoded);
                }
                return null;
            });
        }

        void writeRuntimeState(boolean running, List<String> activeIds, long total, String summary) throws Exception {
            JSONObject obj = new JSONObject()
                    .put("running", running)
                    .put("activeCount", activeIds.size())
                    .put("activeIds", new JSONArray(activeIds))
                    .put("totalExecutions", total)
                    .put("summary", summary)
                    .put("updatedAt", System.currentTimeMillis());
            withLock(() -> {
                ops.writeText(runtimeFile, obj.toString());
                return null;
            });
        }

        JSONObject readRuntimeState() throws Exception {
            return withLock(() -> {
                String raw = ops.readText(runtimeFile);
                return raw.trim().isEmpty() ? new JSONObject().put("running", false) : new JSONObject(raw);
            });
        }

        void writeSavedTabs(JSONArray tabs) throws Exception {
            final String encoded = tabs.toString();
            withLock(() -> {
                ops.writeText(tabsFile, encoded);
                return null;
            });
        }
    }

    @Test
    public void regressionCheckZeroCallerThreadDiskIoAfterHydration() throws Exception {
        File root = new File(tmp.getRoot(), "regression-store");
        BrowserScriptStoreTest.RecordingJvmFileOps ops = new BrowserScriptStoreTest.RecordingJvmFileOps();
        BrowserScriptStore store = new BrowserScriptStore(root, null, ops, 30L);
        storesToClose.add(store);

        // Wait for hydration to finish on background thread
        CountDownLatch ready = new CountDownLatch(1);
        store.initializeAsync(ready::countDown);
        assertTrue(ready.await(2, TimeUnit.SECONDS));

        // Seed scripts and tasks
        for (int i = 0; i < 20; i++) {
            BrowserScript s = new BrowserScript();
            s.id = "script-" + i;
            s.name = "Script " + i;
            s.code = "PK.log(" + i + ");";
            store.saveScript(s);
        }
        for (int i = 0; i < 10; i++) {
            BrowserTask t = new BrowserTask();
            t.id = "task-" + i;
            t.name = "Task " + i;
            t.url = "https://example.com/" + i;
            t.scriptId = "script-" + i;
            store.saveTask(t);
        }
        assertTrue(store.flushPendingWrites(2000L));

        // Enable strict caller-thread disk I/O guard
        ops.forbiddenCallerThread = Thread.currentThread();
        ops.guardActive = true;
        int scriptsReadsBefore = ops.readCountsByName.getOrDefault("scripts.json", new AtomicInteger()).get();

        try {
            // Exercise every critical UI/main-thread operation — MUST NOT touch FileOps on caller thread.
            assertNotNull(store.readRuntimeState());
            List<BrowserTask> tasks = store.listTasks();
            assertEquals(10, tasks.size());
            for (BrowserTask t : tasks) {
                BrowserScript linked = store.findScript(t.scriptId);
                assertNotNull(linked);
                assertEquals("Script " + t.id.substring(5), linked.name);
            }
            store.writeRuntimeState(true, Arrays.asList("task-0", "task-1"), 15L, "running");
            store.writeSavedTabs(new JSONArray().put(new JSONObject().put("url", "https://example.com").put("title", "Ex")));
            store.updateTaskStatus("task-0", 5L, System.currentTimeMillis(), "ok", "");
            store.appendLog("ui", "LOG", "hello");
            store.setKv("k", "v");
            assertEquals("v", store.getKv("k"));
        } finally {
            ops.guardActive = false;
        }

        // Verify scripts.json was never reloaded during renderTasks()-style loop
        int scriptsReadsAfter = ops.readCountsByName.getOrDefault("scripts.json", new AtomicInteger()).get();
        assertEquals("findScript() must not reload scripts.json", scriptsReadsBefore, scriptsReadsAfter);
        assertTrue(store.flushPendingWrites(2000L));
    }

    @Test
    public void benchmarkBaselineVsAsyncSnapshotCacheUnderConcurrentContention() throws Exception {
        final int numScripts = 20;
        final int numTasks = 10;
        final int numLogs = 120;
        final int kvEntries = 50;
        final String kvVal = repeat('K', 4000); // ~200 KiB total KV payload
        final JSONArray sampleTabs = new JSONArray()
                .put(new JSONObject().put("url", "https://example.com/1").put("title", "Tab 1"))
                .put(new JSONObject().put("url", "https://example.com/2").put("title", "Tab 2"));

        // 1. Seed and measure BASELINE synchronous store
        File baselineRoot = new File(tmp.getRoot(), "bench-baseline");
        BrowserScriptStoreTest.RecordingJvmFileOps baselineOps = new BrowserScriptStoreTest.RecordingJvmFileOps();
        SynchronousBaselineStore baseline = new SynchronousBaselineStore(baselineRoot, baselineOps);
        for (int i = 0; i < numScripts; i++) {
            BrowserScript s = new BrowserScript();
            s.id = "s-" + i;
            s.name = "Script " + i;
            s.code = "PK.log('script " + i + "');";
            baseline.saveScript(s);
        }
        for (int i = 0; i < numTasks; i++) {
            BrowserTask t = new BrowserTask();
            t.id = "t-" + i;
            t.name = "Task " + i;
            t.url = "https://example.com/t" + i;
            t.scriptId = "s-" + i;
            baseline.saveTask(t);
        }
        for (int i = 0; i < numLogs; i++) {
            baseline.appendLog("seed", "LOG", "log-" + i);
        }
        for (int i = 0; i < kvEntries; i++) {
            baseline.setKv("kv-" + i, kvVal);
        }
        baseline.writeRuntimeState(true, Arrays.asList("t-0", "t-1"), 10L, "running");

        double baselineAvgMs = runWorkload(
                () -> {
                    baseline.readRuntimeState();
                    List<BrowserTask> tasks = baseline.listTasks();
                    for (BrowserTask t : tasks) baseline.findScript(t.scriptId);
                    baseline.writeSavedTabs(sampleTabs);
                    baseline.updateTaskStatus("t-0", 11L, System.currentTimeMillis(), "ok", "");
                    baseline.writeRuntimeState(true, Arrays.asList("t-0", "t-1"), 11L, "ok");
                },
                (idx) -> baseline.appendLog("bg", "LOG", "bg-log-" + idx),
                (idx) -> baseline.setKv("kv-" + (idx % kvEntries), kvVal),
                5);

        // 2. Seed and measure POST-FIX async snapshot-cached BrowserScriptStore
        File asyncRoot = new File(tmp.getRoot(), "bench-async");
        BrowserScriptStoreTest.RecordingJvmFileOps asyncOps = new BrowserScriptStoreTest.RecordingJvmFileOps();
        BrowserScriptStore asyncStore = new BrowserScriptStore(asyncRoot, null, asyncOps, 40L);
        storesToClose.add(asyncStore);

        for (int i = 0; i < numScripts; i++) {
            BrowserScript s = new BrowserScript();
            s.id = "s-" + i;
            s.name = "Script " + i;
            s.code = "PK.log('script " + i + "');";
            asyncStore.saveScript(s);
        }
        for (int i = 0; i < numTasks; i++) {
            BrowserTask t = new BrowserTask();
            t.id = "t-" + i;
            t.name = "Task " + i;
            t.url = "https://example.com/t" + i;
            t.scriptId = "s-" + i;
            asyncStore.saveTask(t);
        }
        for (int i = 0; i < numLogs; i++) {
            asyncStore.appendLog("seed", "LOG", "log-" + i);
        }
        for (int i = 0; i < kvEntries; i++) {
            asyncStore.setKv("kv-" + i, kvVal);
        }
        asyncStore.writeRuntimeState(true, Arrays.asList("t-0", "t-1"), 10L, "running");
        assertTrue(asyncStore.flushPendingWrites(3000L));

        // Guard caller thread to prove zero disk I/O during benchmark
        asyncOps.forbiddenCallerThread = Thread.currentThread();
        asyncOps.guardActive = true;
        double asyncAvgMs;
        try {
            asyncAvgMs = runWorkload(
                    () -> {
                        asyncStore.readRuntimeState();
                        List<BrowserTask> tasks = asyncStore.listTasks();
                        for (BrowserTask t : tasks) asyncStore.findScript(t.scriptId);
                        asyncStore.writeSavedTabs(sampleTabs);
                        asyncStore.updateTaskStatus("t-0", 11L, System.currentTimeMillis(), "ok", "");
                        asyncStore.writeRuntimeState(true, Arrays.asList("t-0", "t-1"), 11L, "ok");
                    },
                    (idx) -> asyncStore.appendLog("bg", "LOG", "bg-log-" + idx),
                    (idx) -> asyncStore.setKv("kv-" + (idx % kvEntries), kvVal),
                    20);
        } finally {
            asyncOps.guardActive = false;
        }
        assertTrue(asyncStore.flushPendingWrites(3000L));

        // Per-operation average (15 operations per cycle: 1 readRuntimeState, 1 listTasks, 10 findScript,
        // 1 writeSavedTabs, 1 updateTaskStatus, 1 writeRuntimeState).
        double baselinePerOpMs = baselineAvgMs / 15.0;
        double asyncPerOpMs = asyncAvgMs / 15.0;
        System.out.printf(
                "BrowserScriptStore Benchmark: baseline cycle=%.3f ms (%.3f ms/op), post-fix cycle=%.3f ms (%.4f ms/op), speedup=%.1fx%n",
                baselineAvgMs, baselinePerOpMs, asyncAvgMs, asyncPerOpMs,
                baselineAvgMs / Math.max(0.001, asyncAvgMs));

        assertTrue("Expected post-fix per-op latency < 1.0 ms, was " + asyncPerOpMs + " ms",
                asyncPerOpMs < 1.0);
        assertTrue("Expected post-fix to be faster than baseline (" + asyncAvgMs + " vs " + baselineAvgMs + ")",
                asyncAvgMs < baselineAvgMs);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private interface ThrowingIntConsumer {
        void accept(int i) throws Exception;
    }

    private static double runWorkload(
            ThrowingRunnable callerCycle,
            ThrowingIntConsumer bgLogWriter,
            ThrowingIntConsumer bgKvWriter,
            int iterations) throws Exception {
        ExecutorService bg = Executors.newFixedThreadPool(2);
        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch started = new CountDownLatch(2);
        bg.execute(() -> {
            started.countDown();
            int i = 0;
            while (!stop.get()) {
                try { bgLogWriter.accept(i++); } catch (Exception ignored) { }
            }
        });
        bg.execute(() -> {
            started.countDown();
            int i = 0;
            while (!stop.get()) {
                try { bgKvWriter.accept(i++); } catch (Exception ignored) { }
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));

        // Warm up once
        callerCycle.run();

        List<Double> samplesMs = new ArrayList<>(iterations);
        for (int i = 0; i < iterations; i++) {
            long t0 = System.nanoTime();
            callerCycle.run();
            long elapsedNs = System.nanoTime() - t0;
            samplesMs.add(elapsedNs / 1_000_000.0);
        }
        stop.set(true);
        bg.shutdownNow();
        bg.awaitTermination(2, TimeUnit.SECONDS);

        double sum = 0.0;
        for (double v : samplesMs) sum += v;
        return sum / samplesMs.size();
    }

    private static String repeat(char c, int count) {
        char[] arr = new char[count];
        Arrays.fill(arr, c);
        return new String(arr);
    }
}
