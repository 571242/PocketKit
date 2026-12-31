package cn.xianhua.pocketkit.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * JVM unit tests for {@link BrowserScriptStore} covering all 8 data domains,
 * bounds/truncation limits, legacy migration, preset seeding, defensive copies,
 * write coalescing, async initialization, and flushPendingWrites durability.
 */
public final class BrowserScriptStoreTest {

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

    static final class RecordingJvmFileOps implements BrowserScriptStore.FileOps {
        final AtomicInteger readCalls = new AtomicInteger();
        final AtomicInteger writeCalls = new AtomicInteger();
        final AtomicInteger lockCalls = new AtomicInteger();
        final Map<String, AtomicInteger> writeCountsByName = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> readCountsByName = new ConcurrentHashMap<>();
        volatile Thread forbiddenCallerThread;
        volatile boolean guardActive;

        @Override public String readText(File file) throws IOException {
            checkGuard("readText(" + file.getName() + ")");
            readCalls.incrementAndGet();
            readCountsByName.computeIfAbsent(file.getName(), k -> new AtomicInteger()).incrementAndGet();
            if (!file.exists()) return "";
            try (FileInputStream in = new FileInputStream(file);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        }

        @Override public void writeText(File file, String content) throws IOException {
            checkGuard("writeText(" + file.getName() + ")");
            writeCalls.incrementAndGet();
            writeCountsByName.computeIfAbsent(file.getName(), k -> new AtomicInteger()).incrementAndGet();
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            File temp = new File(parent, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            try {
                Files.move(temp.toPath(), file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }

        @Override public <T> T withLock(File lockFile, BrowserScriptStore.LockedWork<T> work) throws Exception {
            checkGuard("withLock(" + lockFile.getName() + ")");
            lockCalls.incrementAndGet();
            File parent = lockFile.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileLock ignored = raf.getChannel().lock()) {
                return work.run();
            }
        }

        private void checkGuard(String op) {
            if (guardActive && Thread.currentThread() == forbiddenCallerThread) {
                throw new AssertionError("Unexpected synchronous disk I/O on caller thread: " + op);
            }
        }
    }

    private BrowserScriptStore openStore(File root, File legacy, RecordingJvmFileOps ops, long flushDelayMs) {
        BrowserScriptStore store = new BrowserScriptStore(root, legacy, ops, flushDelayMs);
        storesToClose.add(store);
        return store;
    }

    @Test
    public void seedsBuiltinScriptsAndRestoresPreservingEnabledAndUserScripts() throws Exception {
        File root = new File(tmp.getRoot(), "script-browser");
        RecordingJvmFileOps ops = new RecordingJvmFileOps();
        BrowserScriptStore store = openStore(root, null, ops, 20L);

        List<BrowserScript> initial = store.listScripts();
        assertEquals(BrowserScript.builtinScripts().size(), initial.size());
        assertEquals(BrowserScriptStore.BUILTIN_SEED_VERSION,
                store.readSettings().optInt("builtinSeedVersion", 0));

        // Enable one built-in script, add a custom user script, delete another built-in script.
        BrowserScript video = store.findScript(BrowserScript.ID_BUILTIN_VIDEO);
        assertNotNull(video);
        video.enabled = true;
        video.code = "// modified";
        store.saveScript(video);

        BrowserScript custom = new BrowserScript();
        custom.id = "user_custom_1";
        custom.name = "User Script";
        custom.code = "PK.log('hi');";
        store.saveScript(custom);

        store.deleteScript(BrowserScript.ID_BUILTIN_UNLOCK_COPY);
        assertNull(store.findScript(BrowserScript.ID_BUILTIN_UNLOCK_COPY));

        int restored = store.restoreBuiltinScripts();
        assertEquals(BrowserScript.builtinScripts().size(), restored);

        BrowserScript refreshedVideo = store.findScript(BrowserScript.ID_BUILTIN_VIDEO);
        assertNotNull(refreshedVideo);
        assertTrue(refreshedVideo.enabled);
        assertFalse("// modified".equals(refreshedVideo.code));
        assertNotNull(store.findScript(BrowserScript.ID_BUILTIN_UNLOCK_COPY));
        assertNotNull(store.findScript("user_custom_1"));
    }

    @Test
    public void crudAndDurabilityAcrossAllEightDomains() throws Exception {
        File root = new File(tmp.getRoot(), "script-browser-crud");
        RecordingJvmFileOps ops = new RecordingJvmFileOps();
        BrowserScriptStore store = openStore(root, null, ops, 20L);

        // 1. Scripts
        BrowserScript script = new BrowserScript();
        script.id = "s1";
        script.name = "My Script";
        script.code = "console.log(1);";
        store.saveScript(script);
        assertEquals("My Script", store.findScript("s1").name);

        // 2. Tasks + URL validation
        BrowserTask invalidTask = new BrowserTask();
        invalidTask.url = "javascript:alert(1)";
        try {
            store.saveTask(invalidTask);
            fail("Expected invalid URL to be rejected");
        } catch (IllegalArgumentException expected) { }

        BrowserTask task = new BrowserTask();
        task.id = "t1";
        task.name = "Checkin";
        task.url = "https://example.com/path";
        task.scriptId = "s1";
        task.enabled = true;
        store.saveTask(task);
        assertTrue(store.hasEnabledTasks());
        assertEquals("Checkin", store.findTask("t1").name);

        String longResult = repeat('R', 250);
        String longError = repeat('E', 250);
        store.updateTaskStatus("t1", 7L, 123456L, longResult, longError);
        BrowserTask updatedTask = store.findTask("t1");
        assertEquals(7L, updatedTask.runCount);
        assertEquals(123456L, updatedTask.lastRunAt);
        assertEquals(180, updatedTask.lastResult.length());
        assertTrue(updatedTask.lastResult.endsWith("…"));
        assertEquals(180, updatedTask.lastError.length());
        assertTrue(updatedTask.lastError.endsWith("…"));

        // 3. Logs
        store.appendLog(repeat('S', 60), "LOG", repeat('M', 400));
        List<JSONObject> logs = store.listLogs();
        assertEquals(1, logs.size());
        assertEquals(40, logs.get(0).getString("source").length());
        assertEquals(360, logs.get(0).getString("message").length());

        // 4. KV
        store.setKv("k1", "v1");
        assertEquals("v1", store.getKv("k1"));
        store.setKv("k1", "");
        assertNull(store.getKv("k1"));
        store.setKv("k2", repeat('V', 20000));
        assertEquals(16384, store.getKv("k2").length());

        // 5. Runtime state
        store.writeRuntimeState(true, Arrays.asList("t1"), 42L, repeat('X', 200));
        JSONObject rt = store.readRuntimeState();
        assertTrue(rt.getBoolean("running"));
        assertEquals(1, rt.getInt("activeCount"));
        assertEquals(42L, rt.getLong("totalExecutions"));
        assertEquals(160, rt.getString("summary").length());

        // 6. Settings
        store.setSettingBoolean("autoStartOnBoot", true);
        assertTrue(store.readSettings().getBoolean("autoStartOnBoot"));
        assertTrue(store.readSettings().getBoolean("autoResumeTasksOnOpen"));

        // 7. Tabs
        JSONArray tabs = new JSONArray().put(new JSONObject().put("url", "https://example.com").put("title", "Example"));
        store.writeSavedTabs(tabs);
        assertEquals(1, store.readSavedTabs().length());

        // 8. Bookmarks
        JSONArray bookmarks = new JSONArray().put(new JSONObject().put("url", "https://example.org").put("title", "Org"));
        store.writeBookmarks(bookmarks);
        assertEquals(1, store.readBookmarks().length());

        // Flush and reload in a fresh store instance to verify disk durability.
        assertTrue(store.flushPendingWrites(2000L));

        BrowserScriptStore reloaded = openStore(root, null, new RecordingJvmFileOps(), 20L);
        assertEquals("My Script", reloaded.findScript("s1").name);
        assertEquals(7L, reloaded.findTask("t1").runCount);
        assertEquals(1, reloaded.listLogs().size());
        assertEquals(16384, reloaded.getKv("k2").length());
        assertTrue(reloaded.readRuntimeState().getBoolean("running"));
        assertTrue(reloaded.readSettings().getBoolean("autoStartOnBoot"));
        assertEquals("https://example.com", reloaded.readSavedTabs().getJSONObject(0).getString("url"));
        assertEquals("https://example.org", reloaded.readBookmarks().getJSONObject(0).getString("url"));

        // Deletions and clearLogs
        reloaded.deleteTask("t1");
        assertNull(reloaded.findTask("t1"));
        assertFalse(reloaded.hasEnabledTasks());
        reloaded.deleteScript("s1");
        assertNull(reloaded.findScript("s1"));
        reloaded.clearLogs();
        assertTrue(reloaded.listLogs().isEmpty());
        assertTrue(reloaded.flushPendingWrites(2000L));
    }

    @Test
    public void enforcesLogLimitKvKeyLimitAndKvByteLimit() throws Exception {
        File root = new File(tmp.getRoot(), "script-browser-limits");
        BrowserScriptStore store = openStore(root, null, new RecordingJvmFileOps(), 20L);

        // MAX_LOGS = 120
        for (int i = 0; i < 140; i++) {
            store.appendLog("src", "LOG", "msg-" + i);
        }
        List<JSONObject> logs = store.listLogs();
        assertEquals(BrowserScriptStore.MAX_LOGS, logs.size());
        assertEquals("msg-139", logs.get(0).getString("message"));
        assertEquals("msg-20", logs.get(logs.size() - 1).getString("message"));

        // MAX_KV_KEYS = 256 (oldest key evicted)
        for (int i = 0; i < 260; i++) {
            store.setKv("k" + i, "v" + i);
        }
        assertNull(store.getKv("k0"));
        assertNull(store.getKv("k3"));
        assertEquals("v4", store.getKv("k4"));
        assertEquals("v259", store.getKv("k259"));

        // MAX_KV_BYTES = 256 KiB
        File root2 = new File(tmp.getRoot(), "script-browser-kv-bytes");
        BrowserScriptStore store2 = openStore(root2, null, new RecordingJvmFileOps(), 20L);
        String chunk = repeat('A', 16000);
        for (int i = 0; i < 16; i++) {
            store2.setKv("big-" + i, chunk);
        }
        // 16 * 16000 = 256000 bytes + JSON framing; adding another 16000-byte entry must be rejected
        store2.setKv("overflow", chunk);
        assertNull(store2.getKv("overflow"));
        assertEquals(chunk, store2.getKv("big-0"));
    }

    @Test
    public void defensiveCopiesIsolateCacheFromCallerMutations() throws Exception {
        File root = new File(tmp.getRoot(), "script-browser-defensive");
        BrowserScriptStore store = openStore(root, null, new RecordingJvmFileOps(), 20L);

        BrowserScript s = new BrowserScript();
        s.id = "s-copy";
        s.name = "Original";
        store.saveScript(s);
        s.name = "MutatedAfterSave";
        assertEquals("Original", store.findScript("s-copy").name);

        BrowserScript readS = store.findScript("s-copy");
        readS.name = "MutatedAfterRead";
        assertEquals("Original", store.findScript("s-copy").name);

        BrowserTask t = new BrowserTask();
        t.id = "t-copy";
        t.name = "TaskOrig";
        t.url = "https://example.com";
        store.saveTask(t);
        t.name = "TaskMutatedAfterSave";
        assertEquals("TaskOrig", store.findTask("t-copy").name);

        BrowserTask readT = store.findTask("t-copy");
        readT.name = "TaskMutatedAfterRead";
        assertEquals("TaskOrig", store.findTask("t-copy").name);

        JSONArray tabs = new JSONArray().put(new JSONObject().put("url", "https://a.example"));
        store.writeSavedTabs(tabs);
        tabs.put(new JSONObject().put("url", "https://b.example"));
        assertEquals(1, store.readSavedTabs().length());

        JSONArray readTabs = store.readSavedTabs();
        readTabs.getJSONObject(0).put("url", "https://mutated.example");
        assertEquals("https://a.example", store.readSavedTabs().getJSONObject(0).getString("url"));

        JSONObject settings = store.readSettings();
        settings.put("autoStartOnBoot", true);
        assertFalse(store.readSettings().getBoolean("autoStartOnBoot"));
    }

    @Test
    public void migratesLegacyFilesFromPrivateBrowserOnColdStart() throws Exception {
        File legacy = new File(tmp.getRoot(), "private-browser");
        assertTrue(legacy.mkdirs());
        RecordingJvmFileOps ops = new RecordingJvmFileOps();
        ops.writeText(new File(legacy, "script-kv.json"), "{\"migrated\":\"yes\"}");

        File root = new File(tmp.getRoot(), "script-browser-migrated");
        BrowserScriptStore store = openStore(root, legacy, ops, 20L);
        assertEquals("yes", store.getKv("migrated"));
    }

    @Test
    public void coalescesRapidBurstWritesIntoFewFsyncOperations() throws Exception {
        File root = new File(tmp.getRoot(), "script-browser-coalesce");
        RecordingJvmFileOps ops = new RecordingJvmFileOps();
        BrowserScriptStore store = openStore(root, null, ops, 60L);

        // Wait for cold-start hydration
        CountDownLatch ready = new CountDownLatch(1);
        store.initializeAsync(ready::countDown);
        assertTrue(ready.await(2, TimeUnit.SECONDS));

        ops.writeCalls.set(0);
        ops.writeCountsByName.clear();

        // Burst 50 runtime writes, 50 log writes, and 50 KV writes in rapid succession
        for (int i = 0; i < 50; i++) {
            store.writeRuntimeState(true, Arrays.asList("t1"), i, "summary-" + i);
            store.appendLog("worker", "LOG", "entry-" + i);
            store.setKv("counter", String.valueOf(i));
        }

        // Synchronous read-after-write visibility before disk flush
        assertEquals(49L, store.readRuntimeState().getLong("totalExecutions"));
        assertEquals("49", store.getKv("counter"));
        assertEquals("entry-49", store.listLogs().get(0).getString("message"));

        assertTrue(store.flushPendingWrites(2000L));

        int runtimeWrites = ops.writeCountsByName.getOrDefault("task-runtime.json", new AtomicInteger()).get();
        int logWrites = ops.writeCountsByName.getOrDefault("script-logs.json", new AtomicInteger()).get();
        int kvWrites = ops.writeCountsByName.getOrDefault("script-kv.json", new AtomicInteger()).get();

        assertTrue("Expected runtime writes to coalesce (was " + runtimeWrites + ")", runtimeWrites >= 1 && runtimeWrites <= 5);
        assertTrue("Expected log writes to coalesce (was " + logWrites + ")", logWrites >= 1 && logWrites <= 5);
        assertTrue("Expected KV writes to coalesce (was " + kvWrites + ")", kvWrites >= 1 && kvWrites <= 5);

        // Verify latest values are durable on disk
        BrowserScriptStore reopened = openStore(root, null, new RecordingJvmFileOps(), 20L);
        assertEquals(49L, reopened.readRuntimeState().getLong("totalExecutions"));
        assertEquals("49", reopened.getKv("counter"));
        assertEquals("entry-49", reopened.listLogs().get(0).getString("message"));
    }

    private static String repeat(char c, int count) {
        char[] arr = new char[count];
        Arrays.fill(arr, c);
        return new String(arr);
    }
}
