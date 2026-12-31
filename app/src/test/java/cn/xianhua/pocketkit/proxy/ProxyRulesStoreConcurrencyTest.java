package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.DeflaterOutputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 regression tests for {@link ProxyRulesStore} mutation serialization
 * ({@code STORE_LOCK}), preservation of last-known-good (LKG) core rollback {@code .srs} files
 * during ad-rule updates and clears, and off-UI-thread {@code clearAdsRuleSet()} dispatch in
 * {@link ProxyActivity}.
 */
public final class ProxyRulesStoreConcurrencyTest {

    private Path tempDir;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("proxy-rules-store-concurrency-test-");
        ProxyRulesStore.clearVerifiedSrsCacheForTest();
    }

    @After
    public void tearDown() throws Exception {
        ProxyRulesStore.clearVerifiedSrsCacheForTest();
        if (tempDir != null) {
            deleteTree(tempDir.toFile());
        }
    }

    @Test
    public void concurrentCommitSrsBundleAndClearAdsRuleSetPreservesPromotedFiles() throws Exception {
        HookedSharedPreferences prefs = new HookedSharedPreferences();
        ProxyRulesStore store = new ProxyRulesStore(tempDir.toFile(), prefs);

        // Seed core bundle V1 and an active ads rule set.
        BundleFixture v1 = createPendingBundle("v1", 20);
        assertTrue(store.commitSrsBundle(v1.pending));

        byte[] adsBytes = synthesizeKeywordSrs("ads-v1", 600);
        String adsSha = ProxyRules.sha256Hex(adsBytes);
        assertEquals(600, store.commitAdsRuleSetPayload(adsBytes, adsSha, 600, null));
        File adsFile = srsFile(adsSha);
        assertTrue(adsFile.isFile());

        // Prepare core bundle V2 and hook SharedPreferences.commit() right when KEY_V2_FILES is written.
        BundleFixture v2 = createPendingBundle("v2", 25);
        CountDownLatch commitStarted = new CountDownLatch(1);
        CountDownLatch clearEntered = new CountDownLatch(1);
        CountDownLatch clearFinished = new CountDownLatch(1);
        AtomicBoolean clearRanDuringCommit = new AtomicBoolean(false);

        prefs.beforeCommitHook = staged -> {
            if (staged.containsKey("rules_v2_files")
                    && v2.version.equals(staged.get("rules_v2_version"))) {
                commitStarted.countDown();
                try {
                    // Wait until clearAdsRuleSet() is actively attempting to acquire STORE_LOCK.
                    clearEntered.await(3, TimeUnit.SECONDS);
                    // Give clearAdsRuleSet() a window to race if STORE_LOCK were missing.
                    if (clearFinished.await(120, TimeUnit.MILLISECONDS)) {
                        clearRanDuringCommit.set(true);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> commitFuture = pool.submit(() -> store.commitSrsBundle(v2.pending));
            assertTrue("commitSrsBundle should reach SharedPreferences.commit()",
                    commitStarted.await(5, TimeUnit.SECONDS));

            Future<?> clearFuture = pool.submit(() -> {
                clearEntered.countDown();
                store.clearAdsRuleSet();
                clearFinished.countDown();
            });

            assertTrue("commitSrsBundle() must succeed", commitFuture.get(10, TimeUnit.SECONDS));
            clearFuture.get(10, TimeUnit.SECONDS);

            assertFalse("clearAdsRuleSet() must serialize behind commitSrsBundle() under STORE_LOCK",
                    clearRanDuringCommit.get());
            assertTrue("All newly promoted V2 core .srs files must remain verified on disk",
                    store.hasVerifiedV2Rules(v2.version, v2.tagToSha));
            for (String sha : v2.tagToSha.values()) {
                assertTrue("Active V2 .srs must exist: " + sha, srsFile(sha).isFile());
            }
            for (String sha : v1.tagToSha.values()) {
                assertTrue("Previous V1 LKG rollback .srs must remain on disk: " + sha, srsFile(sha).isFile());
            }
            assertFalse("Cleared ads .srs must be deleted", adsFile.exists());
            assertEquals("", store.getActiveAdsSha256());
        } finally {
            prefs.beforeCommitHook = null;
            pool.shutdownNow();
        }
    }

    @Test
    public void concurrentCommitSrsBundleAndDownloadAdsRuleSetPreservesBoth() throws Exception {
        HookedSharedPreferences prefs = new HookedSharedPreferences();
        ProxyRulesStore store = new ProxyRulesStore(tempDir.toFile(), prefs);

        BundleFixture v1 = createPendingBundle("base", 20);
        assertTrue(store.commitSrsBundle(v1.pending));

        byte[] adsOld = synthesizeKeywordSrs("ads-old", 600);
        String adsOldSha = ProxyRules.sha256Hex(adsOld);
        assertEquals(600, store.commitAdsRuleSetPayload(adsOld, adsOldSha, 600, null));

        BundleFixture v2 = createPendingBundle("next", 25);
        byte[] adsNew = synthesizeKeywordSrs("ads-new", 620);
        String adsNewSha = ProxyRules.sha256Hex(adsNew);

        CountDownLatch commitReached = new CountDownLatch(1);
        CountDownLatch adsStarted = new CountDownLatch(1);
        prefs.beforeCommitHook = staged -> {
            if (v2.version.equals(staged.get("rules_v2_version"))) {
                commitReached.countDown();
                try {
                    adsStarted.await(3, TimeUnit.SECONDS);
                    Thread.sleep(60);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> coreFuture = pool.submit(() -> store.commitSrsBundle(v2.pending));
            assertTrue(commitReached.await(5, TimeUnit.SECONDS));

            Future<Integer> adsFuture = pool.submit(() -> {
                adsStarted.countDown();
                return store.commitAdsRuleSetPayload(adsNew, adsNewSha, 620, null);
            });

            assertTrue(coreFuture.get(10, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(620), adsFuture.get(10, TimeUnit.SECONDS));

            assertTrue("Active V2 core rules must remain intact", store.hasVerifiedV2Rules(v2.version, v2.tagToSha));
            for (String sha : v1.tagToSha.values()) {
                assertTrue("Previous core LKG rollback file must remain intact: " + sha, srsFile(sha).isFile());
            }
            assertEquals(adsNewSha, store.getActiveAdsSha256());
            assertTrue("New ads .srs file must exist", srsFile(adsNewSha).isFile());
            assertFalse("Replaced old ads .srs file must be deleted", srsFile(adsOldSha).exists());
        } finally {
            prefs.beforeCommitHook = null;
            pool.shutdownNow();
        }
    }

    @Test
    public void clearAdsRuleSetPreservesPreviousCoreRollbackFiles() throws Exception {
        HookedSharedPreferences prefs = new HookedSharedPreferences();
        ProxyRulesStore store = new ProxyRulesStore(tempDir.toFile(), prefs);

        BundleFixture v1 = createPendingBundle("lkg-v1", 20);
        assertTrue(store.commitSrsBundle(v1.pending));
        BundleFixture v2 = createPendingBundle("active-v2", 25);
        assertTrue(store.commitSrsBundle(v2.pending));

        byte[] adsBytes = synthesizeKeywordSrs("ads-clear", 600);
        String adsSha = ProxyRules.sha256Hex(adsBytes);
        assertEquals(600, store.commitAdsRuleSetPayload(adsBytes, adsSha, 600, null));
        File adsFile = srsFile(adsSha);
        assertTrue(adsFile.isFile());

        store.clearAdsRuleSet();

        assertFalse("Old ads .srs file should be deleted", adsFile.exists());
        assertFalse("hasAdsRuleSet() should be false after clear", store.hasAdsRuleSet());
        assertEquals("", store.getActiveAdsSha256());
        assertTrue("Active V2 core rules must remain verified", store.hasVerifiedV2Rules(v2.version, v2.tagToSha));
        for (String sha : v1.tagToSha.values()) {
            assertTrue("Previous core LKG rollback .srs must be preserved on clearAdsRuleSet(): " + sha,
                    srsFile(sha).isFile());
        }
    }

    @Test
    public void downloadAdsRuleSetPreservesPreviousCoreRollbackFiles() throws Exception {
        HookedSharedPreferences prefs = new HookedSharedPreferences();
        ProxyRulesStore store = new ProxyRulesStore(tempDir.toFile(), prefs);

        BundleFixture v1 = createPendingBundle("lkg-core-1", 20);
        assertTrue(store.commitSrsBundle(v1.pending));
        BundleFixture v2 = createPendingBundle("active-core-2", 25);
        assertTrue(store.commitSrsBundle(v2.pending));

        byte[] ads1 = synthesizeKeywordSrs("ads-r1", 600);
        String ads1Sha = ProxyRules.sha256Hex(ads1);
        assertEquals(600, store.commitAdsRuleSetPayload(ads1, ads1Sha, 600, null));
        assertTrue(srsFile(ads1Sha).isFile());

        byte[] ads2 = synthesizeKeywordSrs("ads-r2", 610);
        String ads2Sha = ProxyRules.sha256Hex(ads2);
        assertEquals(610, store.commitAdsRuleSetPayload(ads2, ads2Sha, 610, null));

        assertFalse("Replaced ads V1 .srs must be deleted", srsFile(ads1Sha).exists());
        assertTrue("New ads V2 .srs must exist", srsFile(ads2Sha).isFile());
        assertEquals(ads2Sha, store.getActiveAdsSha256());
        assertTrue("Active core rules must remain verified", store.hasVerifiedV2Rules(v2.version, v2.tagToSha));
        for (String sha : v1.tagToSha.values()) {
            assertTrue("Previous core LKG rollback .srs must be preserved on ads update: " + sha,
                    srsFile(sha).isFile());
        }
    }

    @Test
    public void adRuleCleanupSkipsDeletionWhenPrevShaMatchesActiveCoreRule() throws Exception {
        HookedSharedPreferences prefs = new HookedSharedPreferences();
        ProxyRulesStore store = new ProxyRulesStore(tempDir.toFile(), prefs);

        // Use 600 entries so one core tag's .srs file is also valid as an ads rule set payload.
        byte[] sharedPayload = synthesizeKeywordSrs("shared-core-and-ads", 600);
        String sharedSha = ProxyRules.sha256Hex(sharedPayload);

        BundleFixture core = createPendingBundleWithOverride("collision", 20, ProxyRules.TAG_GEOSITE_CN, sharedPayload);
        assertTrue(store.commitSrsBundle(core.pending));

        // Install the identical SHA as the ads rule set, then clear it.
        assertEquals(600, store.commitAdsRuleSetPayload(sharedPayload, sharedSha, 600, null));
        store.clearAdsRuleSet();

        assertTrue("Core .srs file sharing hash with cleared ads rule must NOT be deleted",
                srsFile(sharedSha).isFile());
        assertTrue("Core V2 bundle must remain verified", store.hasVerifiedV2Rules(core.version, core.tagToSha));

        // Also test replacing it with a different ads rule set.
        assertEquals(600, store.commitAdsRuleSetPayload(sharedPayload, sharedSha, 600, null));
        byte[] otherAds = synthesizeKeywordSrs("distinct-ads", 610);
        String otherAdsSha = ProxyRules.sha256Hex(otherAds);
        assertEquals(610, store.commitAdsRuleSetPayload(otherAds, otherAdsSha, 610, null));

        assertTrue("Core .srs file sharing hash with replaced ads rule must NOT be deleted",
                srsFile(sharedSha).isFile());
        assertTrue("New ads .srs file must exist", srsFile(otherAdsSha).isFile());
        assertTrue("Core V2 bundle must remain verified after ads replacement",
                store.hasVerifiedV2Rules(core.version, core.tagToSha));
    }

    @Test
    public void candidateValidatorRunsOutsideStoreLockAndResetDoesNotDeadlock() throws Exception {
        HookedSharedPreferences prefs = new HookedSharedPreferences();
        ProxyRulesStore store = new ProxyRulesStore(tempDir.toFile(), prefs);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1. commitSrsBundle validator runs outside STORE_LOCK.
            BundleFixture bundle = createPendingBundle("validator-unlock", 20);
            AtomicReference<Throwable> validatorError = new AtomicReference<>();
            boolean committed = store.commitSrsBundle(bundle.pending, (rules, dnsFilter) -> {
                Future<?> f = pool.submit(store::clearAdsRuleSet);
                try {
                    f.get(3, TimeUnit.SECONDS);
                    return true;
                } catch (Throwable t) {
                    validatorError.set(t);
                    return false;
                }
            });
            assertTrue("commitSrsBundle validator must run outside STORE_LOCK: " + validatorError.get(), committed);

            // 2. commitAdsRuleSetPayload validator runs outside STORE_LOCK.
            byte[] adsBytes = synthesizeKeywordSrs("ads-val-unlock", 600);
            String adsSha = ProxyRules.sha256Hex(adsBytes);
            int entries = store.commitAdsRuleSetPayload(adsBytes, adsSha, 600, (rules, dnsFilter) -> {
                Future<?> f = pool.submit(store::clearAdsRuleSet);
                try {
                    f.get(3, TimeUnit.SECONDS);
                    return true;
                } catch (Throwable t) {
                    validatorError.set(t);
                    return false;
                }
            });
            assertEquals(600, entries);

            // 3. resetToBuiltIn() releases STORE_LOCK before builtIn() and completes cleanly under contention.
            Future<Boolean> resetFuture = pool.submit(store::resetToBuiltIn);
            Future<?> clearFuture = pool.submit(store::clearAdsRuleSet);
            assertTrue(resetFuture.get(5, TimeUnit.SECONDS));
            clearFuture.get(5, TimeUnit.SECONDS);
            assertEquals("", store.getActiveV2Version());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void proxyActivityConfirmClearAdsRuleSetRunsOffUiThread() throws Exception {
        Path activityPath = resolveRepoFile("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyActivity.java");
        String source = new String(Files.readAllBytes(activityPath), StandardCharsets.UTF_8);
        int start = source.indexOf("private void confirmClearAdsRuleSet()");
        int end = source.indexOf("private void showDnsWhitelistDialog()", start);
        assertTrue("confirmClearAdsRuleSet() method should exist", start >= 0 && end > start);
        String body = source.substring(start, end);

        assertTrue("Should disable btnDnsFilterClear before background dispatch",
                body.contains("btnDnsFilterClear.setEnabled(false)"));
        assertTrue("Should run clearAdsRuleSet() on workers executor",
                body.contains("workers.execute(") && body.contains("store.clearAdsRuleSet()"));
        assertTrue("Should post UI updates back via handler.post()",
                body.contains("handler.post("));
        assertTrue("Should guard UI callback with isFinishing() || isDestroyed()",
                body.contains("isFinishing() || isDestroyed()"));
        assertTrue("Should re-enable btnDnsFilterClear on UI callback",
                body.contains("btnDnsFilterClear.setEnabled(true)"));
    }

    // ---------------------------------------------------------------- Helpers

    private File srsFile(String sha) {
        return new File(new File(new File(tempDir.toFile(), "rules"), "srs"), sha + ".srs");
    }

    private BundleFixture createPendingBundle(String prefix, int entriesPerTag) throws IOException {
        return createPendingBundleWithOverride(prefix, entriesPerTag, null, null);
    }

    private BundleFixture createPendingBundleWithOverride(
            String prefix, int entriesPerTag, String overrideTag, byte[] overrideBytes) throws IOException {
        File stagingDir = Files.createTempDirectory(tempDir, "staging-" + prefix + "-").toFile();
        Map<String, String> tagToSha = new LinkedHashMap<>();
        Map<String, File> files = new LinkedHashMap<>();
        long totalBytes = 0;
        int totalEntries = 0;
        for (String tag : ProxyRules.CORE_TAGS) {
            byte[] data = (tag.equals(overrideTag) && overrideBytes != null)
                    ? overrideBytes
                    : synthesizeKeywordSrs(prefix + "-" + tag, entriesPerTag);
            String sha = ProxyRules.sha256Hex(data);
            File staged = new File(stagingDir, sha + ".srs");
            assertTrue(ProxyRules.writeAtomic(staged, data));
            tagToSha.put(tag, sha);
            files.put(tag, staged);
            totalBytes += data.length;
            totalEntries += SrsRuleSet.parse(data).entryCount();
        }
        StringBuilder versionSeed = new StringBuilder();
        for (String tag : ProxyRules.CORE_TAGS) {
            versionSeed.append(tag).append('=').append(tagToSha.get(tag)).append('\n');
        }
        String version = ProxyRules.sha256Hex(versionSeed.toString().getBytes(StandardCharsets.UTF_8));
        ProxyRules rules = ProxyRules.fromSrsFiles(files, version, false, "test", totalEntries);
        ProxyRulesStore.PendingSrsBundle pending = new ProxyRulesStore.PendingSrsBundle(
                version, "0123456789abcdef0123456789abcdef01234567", "test",
                tagToSha, files, totalEntries, totalBytes, rules, stagingDir);
        return new BundleFixture(version, tagToSha, pending);
    }

    private static final class BundleFixture {
        final String version;
        final Map<String, String> tagToSha;
        final ProxyRulesStore.PendingSrsBundle pending;

        BundleFixture(String version, Map<String, String> tagToSha, ProxyRulesStore.PendingSrsBundle pending) {
            this.version = version;
            this.tagToSha = tagToSha;
            this.pending = pending;
        }
    }

    private static byte[] synthesizeKeywordSrs(String prefix, int count) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        writeUvarint(payload, 1); // ruleCount = 1
        payload.write(0); // RULE_TYPE_DEFAULT
        payload.write(3); // ITEM_DOMAIN_KEYWORD
        writeUvarint(payload, count);
        for (int i = 0; i < count; i++) {
            byte[] kw = (prefix + "-" + i).getBytes(StandardCharsets.UTF_8);
            writeUvarint(payload, kw.length);
            payload.write(kw);
        }
        payload.write(0xFF); // ITEM_FINAL
        payload.write(0); // invert = false

        ByteArrayOutputStream srs = new ByteArrayOutputStream();
        srs.write('S');
        srs.write('R');
        srs.write('S');
        srs.write(2);
        try (DeflaterOutputStream def = new DeflaterOutputStream(srs)) {
            def.write(payload.toByteArray());
        }
        return srs.toByteArray();
    }

    private static void writeUvarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static Path resolveRepoFile(String relativePath) {
        Path direct = Path.of(relativePath);
        if (Files.isRegularFile(direct)) return direct;
        Path parent = Path.of("..", relativePath);
        if (Files.isRegularFile(parent)) return parent;
        throw new AssertionError("Cannot locate repository file: " + relativePath);
    }

    private static void deleteTree(File path) {
        if (path == null || !path.exists()) return;
        if (path.isDirectory()) {
            File[] children = path.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        path.delete();
    }

    @FunctionalInterface
    private interface CommitHook {
        void beforeCommit(Map<String, Object> staged);
    }

    private static final class HookedSharedPreferences implements SharedPreferences {
        private final Map<String, Object> data = new ConcurrentHashMap<>();
        volatile CommitHook beforeCommitHook;

        @Override
        public Map<String, ?> getAll() {
            synchronized (data) {
                return new HashMap<>(data);
            }
        }

        @Override
        public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }

        @Override
        public Set<String> getStringSet(String key, Set<String> defValues) {
            Object v = data.get(key);
            if (v instanceof Set<?>) {
                Set<String> out = new HashSet<>();
                for (Object item : (Set<?>) v) {
                    if (item instanceof String) out.add((String) item);
                }
                return out;
            }
            return defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            Object v = data.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            Object v = data.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }

        @Override
        public boolean contains(String key) {
            return data.containsKey(key);
        }

        @Override
        public Editor edit() {
            Map<String, Object> staged;
            synchronized (data) {
                staged = new HashMap<>(data);
            }
            return new Editor() {
                @Override
                public Editor putString(String key, String value) {
                    if (value == null) staged.remove(key);
                    else staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putStringSet(String key, Set<String> values) {
                    if (values == null) staged.remove(key);
                    else staged.put(key, new HashSet<>(values));
                    return this;
                }

                @Override
                public Editor putInt(String key, int value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putLong(String key, long value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putFloat(String key, float value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putBoolean(String key, boolean value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor remove(String key) {
                    staged.remove(key);
                    return this;
                }

                @Override
                public Editor clear() {
                    staged.clear();
                    return this;
                }

                @Override
                public boolean commit() {
                    CommitHook hook = beforeCommitHook;
                    if (hook != null) {
                        hook.beforeCommit(Collections.unmodifiableMap(new HashMap<>(staged)));
                    }
                    synchronized (data) {
                        data.clear();
                        data.putAll(staged);
                    }
                    return true;
                }

                @Override
                public void apply() {
                    commit();
                }
            };
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }
    }
}
