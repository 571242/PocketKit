package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DeflaterOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pure-Java unit verification, regression tests, and sequential-vs-parallel benchmark harness
 * for bounded parallel .srs fetching and single-pass SrsRuleSet verification.
 */
public final class ParallelSrsSyncSelfTest {
    private static final String COMMIT = "abcdef1234567890abcdef1234567890abcdef12";
    private static final String[] CORE_REL_PATHS = {
            "geo/geosite/private.srs",
            "geo/geosite/cn.srs",
            "geo/geosite/geolocation-!cn.srs",
            "geo/geoip/private.srs",
            "geo/geoip/cn.srs",
    };
    private static final String ADS_REL_PATH = "geo/geosite/category-ads-all.srs";

    private static int checks = 0;
    private static volatile int activeServerPort = -1;

    private static final class MemPrefs implements SharedPreferences {
        private final Map<String, Object> data = new ConcurrentHashMap<>();

        @Override
        public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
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
        public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }

        @Override
        public Editor edit() {
            Map<String, Object> staged = new HashMap<>(data);
            return new Editor() {
                @Override
                public Editor putString(String key, String value) {
                    if (value == null) staged.remove(key);
                    else staged.put(key, value);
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
                public boolean commit() {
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
    }

    private static final class MockSrsServer implements AutoCloseable {
        final HttpServer server;
        final ExecutorService executor;
        final Map<String, byte[]> payloads = new ConcurrentHashMap<>();
        final Map<String, Integer> statusOverrides = new ConcurrentHashMap<>();
        final AtomicLong perSrsDelayMs = new AtomicLong(0L);
        final AtomicInteger requestCount = new AtomicInteger(0);

        MockSrsServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            executor = Executors.newFixedThreadPool(8, r -> {
                Thread t = new Thread(r, "mock-srs-http");
                t.setDaemon(true);
                return t;
            });
            server.setExecutor(executor);
            server.createContext("/", this::handle);
            server.start();
            activeServerPort = server.getAddress().getPort();
        }

        int port() {
            return server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            requestCount.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            String relKey = extractRelPath(path);
            Integer override = statusOverrides.get(relKey);
            if (override != null) {
                exchange.sendResponseHeaders(override, -1);
                exchange.close();
                return;
            }
            if (path.endsWith(".srs")) {
                long delay = perSrsDelayMs.get();
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        exchange.close();
                        return;
                    }
                }
            }
            byte[] body = payloads.get(path);
            if (body == null && relKey != null) {
                body = payloads.get(relKey);
            }
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        }

        private static String extractRelPath(String path) {
            int idx = path.indexOf("/geo/");
            return idx >= 0 ? path.substring(idx + 1) : path;
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
            activeServerPort = -1;
        }
    }

    public static void main(String[] args) throws Exception {
        Path repoRoot = Path.of(args.length > 0 && !args[0].isEmpty() ? args[0] : ".");
        URL.setURLStreamHandlerFactory(protocol -> "https".equals(protocol) ? new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) throws IOException {
                return openLocalProxyConnection(u);
            }
        } : null);

        Map<String, byte[]> corePayloads = loadCorePayloads(repoRoot);
        byte[] adsPayload = synthesizeKeywordSrs("adrule", 600);

        try (MockSrsServer server = new MockSrsServer()) {
            seedStandardPayloads(server, corePayloads, adsPayload);

            verifiesSinglePassDirectBundleSync(repoRoot, server, corePayloads);
            verifiesSinglePassAdsRuleSetDownload(repoRoot, server, adsPayload);
            verifiesTamperedStagedFileInvalidatesCacheAndFailsCommit(repoRoot, server);
            verifiesPartialFailureAbortsBatchWithNoLeakedThreads(repoRoot, server);
            benchmarkSequentialVsBoundedParallel(repoRoot, server, corePayloads);
        }

        System.out.println("ParallelSrsSyncSelfTest passed (" + checks + " checks)");
    }

    private static URLConnection openLocalProxyConnection(URL original) throws IOException {
        int port = activeServerPort;
        if (port <= 0) {
            throw new IOException("mock HTTP server not running");
        }
        String query = original.getQuery();
        String localUrl = "http://127.0.0.1:" + port + original.getPath()
                + (query != null && !query.isEmpty() ? "?" + query : "");
        return new URL(localUrl).openConnection();
    }

    private static Context createContext(Path repoRoot, Path filesDir, MemPrefs prefs) {
        Network physical = new Network() {
            @Override
            public URLConnection openConnection(URL url) throws IOException {
                return openLocalProxyConnection(url);
            }
        };
        ConnectivityManager cm = new ConnectivityManager() {
            @Override
            public Network getActiveNetwork() {
                return physical;
            }

            @Override
            public Network[] getAllNetworks() {
                return new Network[]{physical};
            }

            @Override
            public NetworkCapabilities getNetworkCapabilities(Network network) {
                return new NetworkCapabilities(network == physical);
            }
        };
        AssetManager assets = new AssetManager() {
            @Override
            public InputStream open(String fileName) throws IOException {
                return Files.newInputStream(repoRoot.resolve("app/src/main/assets").resolve(fileName));
            }
        };
        return new Context() {
            @Override
            public <T> T getSystemService(Class<T> type) {
                return type.cast(cm);
            }

            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return prefs;
            }

            @Override
            public File getFilesDir() {
                return filesDir.toFile();
            }

            @Override
            public AssetManager getAssets() {
                return assets;
            }
        };
    }

    private static Map<String, byte[]> loadCorePayloads(Path repoRoot) throws Exception {
        Path assetsRules = repoRoot.resolve("app/src/main/assets/rules");
        JSONObject manifest = new JSONObject(
                Files.readString(assetsRules.resolve("manifest.json"), StandardCharsets.UTF_8));
        JSONArray files = manifest.getJSONArray("files");
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (int i = 0; i < files.length(); i++) {
            JSONObject item = files.getJSONObject(i);
            byte[] raw = Files.readAllBytes(assetsRules.resolve(item.getString("file")));
            out.put(CORE_REL_PATHS[i], raw);
        }
        // Replace geosite-private with a distinct valid .srs (>= 10 entries) so bundle is treated as an update.
        out.put(CORE_REL_PATHS[0], synthesizeKeywordSrs("privupdate", 16));
        return out;
    }

    private static void seedStandardPayloads(
            MockSrsServer server, Map<String, byte[]> corePayloads, byte[] adsPayload) {
        server.payloads.clear();
        server.statusOverrides.clear();
        server.perSrsDelayMs.set(0L);
        String refsBody = "001e# service=git-upload-pack\n00000040" + COMMIT + " refs/heads/sing\n";
        server.payloads.put("/MetaCubeX/meta-rules-dat.git/info/refs",
                refsBody.getBytes(StandardCharsets.UTF_8));
        for (Map.Entry<String, byte[]> entry : corePayloads.entrySet()) {
            server.payloads.put(entry.getKey(), entry.getValue());
        }
        server.payloads.put(ADS_REL_PATH, adsPayload);
    }

    /** Unit test 1: downloadDirectMetaBundle() + commitSrsBundle() invokes SrsRuleSet.parse() exactly 5 times. */
    private static void verifiesSinglePassDirectBundleSync(
            Path repoRoot, MockSrsServer server, Map<String, byte[]> corePayloads) throws Exception {
        Path filesDir = Files.createTempDirectory("srs-unit-direct-");
        ProxyRulesStore store = new ProxyRulesStore(createContext(repoRoot, filesDir, new MemPrefs()));
        ProxyRulesStore.clearVerifiedSrsCacheForTest();
        SrsRuleSet.resetParseInvocationCount();

        ProxyRulesStore.PendingSrsBundle pending = store.downloadDirectMetaBundle();
        check(pending != null, "downloadDirectMetaBundle() returns PendingSrsBundle");
        long parsesAfterDownload = SrsRuleSet.parseInvocationCount();
        check(parsesAfterDownload == 5L,
                "downloadDirectMetaBundle() invokes SrsRuleSet.parse() exactly 5 times, got " + parsesAfterDownload);

        boolean committed = store.commitSrsBundle(pending);
        check(committed, "commitSrsBundle() succeeds");
        long parsesAfterCommit = SrsRuleSet.parseInvocationCount();
        check(parsesAfterCommit == 5L,
                "downloadDirectMetaBundle() + commitSrsBundle() invokes SrsRuleSet.parse() exactly 5 times total, got "
                        + parsesAfterCommit);

        // Verify deterministic META_SRS_SPECS / CORE_TAGS order and deterministic V2 version hash.
        List<String> tagKeys = new ArrayList<>(pending.tagToSha256.keySet());
        List<String> fileKeys = new ArrayList<>(pending.files.keySet());
        check(ProxyRules.CORE_TAGS.equals(tagKeys), "tagToSha256 preserves deterministic META_SRS_SPECS order");
        check(ProxyRules.CORE_TAGS.equals(fileKeys), "stagedFiles preserves deterministic META_SRS_SPECS order");

        StringBuilder expectedVersionInput = new StringBuilder();
        for (int i = 0; i < ProxyRules.CORE_TAGS.size(); i++) {
            String tag = ProxyRules.CORE_TAGS.get(i);
            String expectedSha = ProxyRules.sha256Hex(corePayloads.get(CORE_REL_PATHS[i]));
            check(expectedSha.equals(pending.tagToSha256.get(tag)), "SHA-256 matches for " + tag);
            expectedVersionInput.append(tag).append('=').append(expectedSha).append('\n');
        }
        String expectedVersion = ProxyRules.sha256Hex(expectedVersionInput.toString().getBytes(StandardCharsets.UTF_8));
        check(expectedVersion.equals(pending.version), "V2 version hash is deterministic");

        // Subsequent load() hits VERIFIED_SRS_CACHE with 0 extra parses.
        ProxyRules loaded = store.load();
        check(loaded.hasBinaryRuleSets() && !loaded.isBuiltIn() && expectedVersion.equals(loaded.sha256),
                "store.load() activates committed cloud V2 bundle");
        check(SrsRuleSet.parseInvocationCount() == 5L,
                "store.load() hits VERIFIED_SRS_CACHE with 0 extra parses, got " + SrsRuleSet.parseInvocationCount());
    }

    /** Unit test 2: downloadAdsRuleSet() invokes SrsRuleSet.parse() exactly once. */
    private static void verifiesSinglePassAdsRuleSetDownload(
            Path repoRoot, MockSrsServer server, byte[] adsPayload) throws Exception {
        Path filesDir = Files.createTempDirectory("srs-unit-ads-");
        ProxyRulesStore store = new ProxyRulesStore(createContext(repoRoot, filesDir, new MemPrefs()));
        ProxyRulesStore.clearVerifiedSrsCacheForTest();
        SrsRuleSet.resetParseInvocationCount();

        int entries = store.downloadAdsRuleSet();
        check(entries == 600, "downloadAdsRuleSet() returns expected entry count 600, got " + entries);
        long parsesAfterAds = SrsRuleSet.parseInvocationCount();
        check(parsesAfterAds == 1L,
                "downloadAdsRuleSet() invokes SrsRuleSet.parse() exactly once, got " + parsesAfterAds);

        // Verify loadDnsFilterOptions() hits VERIFIED_SRS_CACHE with 0 extra parses.
        store.setDnsFilterEnabled(true);
        ProxyRules.DnsFilterOptions opts = store.loadDnsFilterOptions();
        check(opts.hasRuleSet(), "loadDnsFilterOptions() exposes verified ads .srs path");
        check(SrsRuleSet.parseInvocationCount() == 1L,
                "loadDnsFilterOptions() hits VERIFIED_SRS_CACHE with 0 extra parses, got "
                        + SrsRuleSet.parseInvocationCount());
    }

    /** Regression test 3: tampering with a staged file invalidates VERIFIED_SRS_CACHE and fails commitSrsBundle(). */
    private static void verifiesTamperedStagedFileInvalidatesCacheAndFailsCommit(
            Path repoRoot, MockSrsServer server) throws Exception {
        // Subcase A: size mismatch tampering
        Path filesDirA = Files.createTempDirectory("srs-tamper-size-");
        ProxyRulesStore storeA = new ProxyRulesStore(createContext(repoRoot, filesDirA, new MemPrefs()));
        ProxyRulesStore.clearVerifiedSrsCacheForTest();
        ProxyRulesStore.PendingSrsBundle pendingA = storeA.downloadDirectMetaBundle();
        check(pendingA != null, "tamper-size: staging succeeds");

        File stagedA = pendingA.files.get(ProxyRules.TAG_GEOSITE_PRIVATE);
        byte[] origA = Files.readAllBytes(stagedA.toPath());
        byte[] grown = new byte[origA.length + 17];
        System.arraycopy(origA, 0, grown, 0, origA.length);
        Files.write(stagedA.toPath(), grown);

        check(!storeA.commitSrsBundle(pendingA), "tamper-size: commitSrsBundle() rejects size-tampered staged file");
        check(storeA.getActiveV2Version().isEmpty(), "tamper-size: no partial V2 version committed");

        // Subcase B: same-size content + mtime tampering
        Path filesDirB = Files.createTempDirectory("srs-tamper-mtime-");
        ProxyRulesStore storeB = new ProxyRulesStore(createContext(repoRoot, filesDirB, new MemPrefs()));
        ProxyRulesStore.clearVerifiedSrsCacheForTest();
        ProxyRulesStore.PendingSrsBundle pendingB = storeB.downloadDirectMetaBundle();
        check(pendingB != null, "tamper-mtime: staging succeeds");

        File stagedB = pendingB.files.get(ProxyRules.TAG_GEOSITE_PRIVATE);
        byte[] origB = Files.readAllBytes(stagedB.toPath());
        long origMtime = stagedB.lastModified();
        byte[] corruptedSameSize = origB.clone();
        corruptedSameSize[corruptedSameSize.length - 1] ^= 0x5A;
        Files.write(stagedB.toPath(), corruptedSameSize);
        check(stagedB.setLastModified(origMtime + 5000L), "tamper-mtime: updated mtime");

        check(!storeB.commitSrsBundle(pendingB),
                "tamper-mtime: commitSrsBundle() rejects same-size mtime-tampered staged file");
        check(storeB.getActiveV2Version().isEmpty(), "tamper-mtime: no partial V2 version committed");
    }

    /** Regression test 4: one failing spec aborts the batch, leaks no worker threads, and commits no partial state. */
    private static void verifiesPartialFailureAbortsBatchWithNoLeakedThreads(
            Path repoRoot, MockSrsServer server) throws Exception {
        Path filesDir = Files.createTempDirectory("srs-partial-fail-");
        ProxyRulesStore store = new ProxyRulesStore(createContext(repoRoot, filesDir, new MemPrefs()));
        ProxyRulesStore.clearVerifiedSrsCacheForTest();

        server.perSrsDelayMs.set(400L);
        server.statusOverrides.put(CORE_REL_PATHS[4], 500);
        try {
            boolean threw = false;
            try {
                store.downloadDirectMetaBundle();
            } catch (IOException expected) {
                threw = true;
            }
            check(threw, "partial failure throws IOException");
            check(store.getActiveV2Version().isEmpty(), "partial failure does not commit any active V2 version");

            File srsDir = filesDir.resolve("rules/srs").toFile();
            File[] staged = srsDir.listFiles();
            check(staged == null || staged.length == 0,
                    "partial failure stages zero files on disk before all futures succeed");

            int leakedWorkers = countLiveFetchWorkerThreads();
            check(leakedWorkers == 0, "partial failure leaves 0 leaked worker threads, found " + leakedWorkers);
        } finally {
            server.statusOverrides.clear();
            server.perSrsDelayMs.set(0L);
        }
    }

    /** Benchmark: baseline sequential multi-pass sync vs bounded parallel single-pass sync (150ms/file). */
    private static void benchmarkSequentialVsBoundedParallel(
            Path repoRoot, MockSrsServer server, Map<String, byte[]> corePayloads) throws Exception {
        long latencyMs = 150L;
        server.perSrsDelayMs.set(latencyMs);
        try {
            // 1. Baseline: sequential fetch + legacy multi-pass parse/verify (download + commit)
            Path seqFilesDir = Files.createTempDirectory("srs-bench-seq-");
            ProxyRulesStore.clearVerifiedSrsCacheForTest();
            SrsRuleSet.resetParseInvocationCount();
            long seqStartNs = System.nanoTime();
            runLegacySequentialBaseline(server.port(), seqFilesDir);
            long seqWallMs = (System.nanoTime() - seqStartNs) / 1_000_000L;
            long seqParses = SrsRuleSet.parseInvocationCount();

            // 2. Optimized: bounded parallel fetch + single-pass verification (download + commit)
            Path parFilesDir = Files.createTempDirectory("srs-bench-par-");
            ProxyRulesStore store = new ProxyRulesStore(createContext(repoRoot, parFilesDir, new MemPrefs()));
            ProxyRulesStore.clearVerifiedSrsCacheForTest();
            SrsRuleSet.resetParseInvocationCount();
            long parStartNs = System.nanoTime();
            ProxyRulesStore.PendingSrsBundle pending = store.downloadDirectMetaBundle();
            check(pending != null && store.commitSrsBundle(pending), "benchmark parallel sync commits cleanly");
            long parWallMs = (System.nanoTime() - parStartNs) / 1_000_000L;
            long parParses = SrsRuleSet.parseInvocationCount();

            double speedup = parWallMs > 0 ? (double) seqWallMs / (double) parWallMs : 0.0;
            System.out.printf(
                    "SRS Sync Benchmark (5 files, %dms simulated latency/file):%n"
                            + "  Baseline (sequential, multi-pass): wall=%dms, SrsRuleSet.parse()=%d%n"
                            + "  Optimized (parallel, single-pass): wall=%dms, SrsRuleSet.parse()=%d (%.2fx faster)%n",
                    latencyMs, seqWallMs, seqParses, parWallMs, parParses, speedup);

            check(seqParses == 15L, "baseline sequential multi-pass invokes SrsRuleSet.parse() 15 times, got " + seqParses);
            check(parParses == 5L, "optimized parallel single-pass invokes SrsRuleSet.parse() 5 times, got " + parParses);
            check(parWallMs < (long) (seqWallMs * 0.75),
                    "parallel sync (" + parWallMs + "ms) must be substantially faster than sequential (" + seqWallMs + "ms)");
        } finally {
            server.perSrsDelayMs.set(0L);
        }
    }

    /** Reproduces the pre-change sequential fetch + 3x parse/verify path against the same mock HTTP server. */
    private static void runLegacySequentialBaseline(int port, Path filesDir) throws IOException {
        File srsDir = filesDir.resolve("rules/srs").toFile();
        Map<String, File> stagedFiles = new LinkedHashMap<>();
        Map<String, String> tagToSha = new LinkedHashMap<>();
        // Fetch info/refs once just like downloadDirectMetaBundle()
        httpGet("http://127.0.0.1:" + port + "/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack");
        for (int i = 0; i < CORE_REL_PATHS.length; i++) {
            String rel = CORE_REL_PATHS[i];
            String tag = ProxyRules.CORE_TAGS.get(i);
            byte[] data = httpGet("http://127.0.0.1:" + port + "/gh/MetaCubeX/meta-rules-dat@" + COMMIT + "/" + rel);
            // Pass 1: fetchSrsFromMirrors()
            SrsRuleSet.parse(data);
            // Pass 2: downloadDirectMetaBundle() re-parse
            SrsRuleSet.parse(data);
            String sha = ProxyRules.sha256Hex(data);
            File target = new File(srsDir, sha + ".srs");
            if (!ProxyRules.verifySrsFile(target, sha) || target.length() != data.length) {
                if (!ProxyRules.writeAtomic(target, data)) {
                    throw new IOException("baseline writeAtomic failed");
                }
            }
            tagToSha.put(tag, sha);
            stagedFiles.put(tag, target);
        }
        // Pass 3: commitSrsBundle() verifySrsFile() on all 5 staged files
        for (String tag : ProxyRules.CORE_TAGS) {
            if (!ProxyRules.verifySrsFile(stagedFiles.get(tag), tagToSha.get(tag))) {
                throw new IOException("baseline commit verify failed");
            }
        }
    }

    private static byte[] httpGet(String rawUrl) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(rawUrl).openConnection();
        try {
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status);
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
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

    private static int countLiveFetchWorkerThreads() {
        int count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith("pocketkit-srs-fetch-")) {
                count++;
            }
        }
        return count;
    }

    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) {
            System.err.println("FAIL: " + label);
            System.exit(1);
        }
    }
}
