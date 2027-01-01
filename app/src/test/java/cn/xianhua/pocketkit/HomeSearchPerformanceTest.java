package cn.xianhua.pocketkit;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.junit.Test;

/**
 * Pure JVM benchmark and regression suite for PocketKit home screen search indexing,
 * input debouncing, and pooled view reuse.
 */
public final class HomeSearchPerformanceTest {
    private static final int BENCHMARK_QUERIES = 10_000;
    private static final String[] SAMPLE_QUERIES = {
            "pdf", "图片", "录音", "二维码", "base64", "md5", "vpn", "034", "v01",
            "代理", "压缩", "扫描", "json", "hex", "时钟", "倒计时", "尺子",
            "音频", "文件管理", "保险库", "vault", "不存在的工具xyz"
    };

    private static final class FakeScheduler implements SearchDebouncer.Scheduler {
        Runnable scheduledTask;
        long scheduledDelayMs = -1;
        int postCount;
        int cancelCount;

        @Override
        public void postDelayed(Runnable task, long delayMs) {
            postCount++;
            scheduledTask = task;
            scheduledDelayMs = delayMs;
        }

        @Override
        public void removeCallbacks(Runnable task) {
            if (scheduledTask == task) {
                cancelCount++;
                scheduledTask = null;
                scheduledDelayMs = -1;
            }
        }

        void flush() {
            Runnable task = scheduledTask;
            scheduledTask = null;
            scheduledDelayMs = -1;
            if (task != null) task.run();
        }
    }

    @Test
    public void verifyHomeSearchPerformance() throws Exception {
        main(new String[0]);
    }

    public static void main(String[] args) throws Exception {
        Path root = args.length == 0 ? TestPaths.repoRoot() : Path.of(args[0]);
        List<ToolRegistry.Entry> entries = loadEntries(root);
        require(entries.size() == 126, "Expected 126 catalog tools, got " + entries.size());

        List<ToolRegistry.Entry> visible = new ArrayList<>();
        for (ToolRegistry.Entry e : entries) {
            if (ToolCatalog.visible(e.id)) visible.add(e);
        }
        require(visible.size() == 71, "Expected 71 visible tools in unified catalog, got " + visible.size());

        verifySearchEquivalence(visible);
        benchmarkSearch(visible);
        verifyDebounceCoalescing();
        verifyPoolReuse(visible);
        verifyMainActivityContracts(root);

        System.out.println("HomeSearchPerformanceTest PASS");
    }

    private static List<ToolRegistry.Entry> loadEntries(Path root) throws Exception {
        String json = TestPaths.readUtf8(root.resolve("app/src/main/assets/selected-tools.json"));
        JSONArray array = new JSONArray(json);
        List<ToolRegistry.Entry> entries = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            entries.add(new ToolRegistry.Entry(array.getJSONObject(i)));
        }
        return entries;
    }

    private static List<String> filterBaseline(List<ToolRegistry.Entry> entries, String query) {
        List<String> matches = new ArrayList<>();
        for (ToolRegistry.Entry e : entries) {
            String titleTokens = e.rawName.equals(e.name) ? e.name : (e.name + " " + e.rawName);
            String combined = (titleTokens + " " + e.id + " " + e.category + " "
                    + ToolDescriptions.get(e) + " " + ToolCatalog.keywords(e.id)).toLowerCase(Locale.ROOT);
            if (combined.contains(query)) matches.add(e.id);
        }
        return matches;
    }

    private static List<String> filterIndexed(List<ToolRegistry.Entry> entries, String query) {
        List<String> matches = new ArrayList<>();
        for (ToolRegistry.Entry e : entries) {
            if (e.searchText.contains(query)) matches.add(e.id);
        }
        return matches;
    }

    private static int countBaseline(List<ToolRegistry.Entry> entries, String query) {
        int hits = 0;
        for (ToolRegistry.Entry e : entries) {
            String titleTokens = e.rawName.equals(e.name) ? e.name : (e.name + " " + e.rawName);
            String combined = (titleTokens + " " + e.id + " " + e.category + " "
                    + ToolDescriptions.get(e) + " " + ToolCatalog.keywords(e.id)).toLowerCase(Locale.ROOT);
            if (combined.contains(query)) hits++;
        }
        return hits;
    }

    private static int countIndexed(List<ToolRegistry.Entry> entries, String query) {
        int hits = 0;
        for (ToolRegistry.Entry e : entries) {
            if (e.searchText.contains(query)) hits++;
        }
        return hits;
    }

    private static void verifySearchEquivalence(List<ToolRegistry.Entry> entries) {
        for (String raw : SAMPLE_QUERIES) {
            String q = raw.trim().toLowerCase(Locale.ROOT);
            List<String> expected = filterBaseline(entries, q);
            List<String> actual = filterIndexed(entries, q);
            require(expected.equals(actual), "Mismatch for query '" + q + "': expected=" + expected + " actual=" + actual);
        }
        for (String n06Query : new String[]{"wol", "wake", "cidr", "subnet", "唤醒", "子网"}) {
            List<String> hits = filterIndexed(entries, n06Query);
            require(hits.contains("N06"), "Expected N06 to match query '" + n06Query + "', got " + hits);
        }
        for (String d03Query : new String[]{"密钥", "uuid", "净化"}) {
            List<String> hits = filterIndexed(entries, d03Query);
            require(hits.contains("D03"), "Expected D03 to match query '" + d03Query + "', got " + hits);
        }
        for (String d05Query : new String[]{"openai", "llm", "sse", "对话", "api"}) {
            List<String> hits = filterIndexed(entries, d05Query);
            require(hits.contains("D05"), "Expected D05 to match query '" + d05Query + "', got " + hits);
        }
        for (String totpQuery : new String[]{"totp", "2fa", "otpauth", "验证器", "动态口令"}) {
            List<String> hits = filterIndexed(entries, totpQuery);
            require(hits.contains("S02"), "Expected S02 to match query '" + totpQuery + "', got " + hits);
        }
        for (String vaultQuery : new String[]{"vault", "密码库", "pkv1"}) {
            List<String> hits = filterIndexed(entries, vaultQuery);
            require(hits.contains("D06"), "Expected D06 to match query '" + vaultQuery + "', got " + hits);
        }
        String[][] mergedQueries = {
                {"九格切图", "013"},
                {"大文件", "076"},
                {"重复文件", "076"},
                {"番茄时钟", "064"},
                {"近反义词", "094"},
                {"图片转pdf", "A01"},
                {"ocr", "A03"},
                {"视频提取音频", "V01"},
                {"模拟足迹", "L01"},
                {"水平仪", "067"},
                {"汇率", "051"},
                {"base64", "D02"},
                {"抢票", "C01"},
                {"设备信息", "D04"},
                {"ftp", "N01"}
        };
        for (String[] pair : mergedQueries) {
            List<String> hits = filterIndexed(entries, pair[0]);
            require(hits.contains(pair[1]), "Expected " + pair[1] + " to match merged query '" + pair[0] + "', got " + hits);
        }
        // Also verify every tool's own ID, name, and category match via searchText.
        for (ToolRegistry.Entry e : entries) {
            require(e.searchText.contains(e.id.toLowerCase(Locale.ROOT)), "Missing id in searchText: " + e.id);
            require(e.searchText.contains(e.name.toLowerCase(Locale.ROOT)), "Missing name in searchText: " + e.id);
            require(e.searchText.contains(e.category.toLowerCase(Locale.ROOT)), "Missing category in searchText: " + e.id);
            require(e.searchText.contains(ToolDescriptions.get(e).toLowerCase(Locale.ROOT)), "Missing description in searchText: " + e.id);
        }
    }

    private static void benchmarkSearch(List<ToolRegistry.Entry> entries) {
        String[] queries = new String[SAMPLE_QUERIES.length];
        for (int i = 0; i < SAMPLE_QUERIES.length; i++) {
            queries[i] = SAMPLE_QUERIES[i].trim().toLowerCase(Locale.ROOT);
        }

        // Warm up JIT for both paths.
        int warmSink = 0;
        for (int i = 0; i < 2_000; i++) {
            String q = queries[i % queries.length];
            warmSink += countBaseline(entries, q);
            warmSink += countIndexed(entries, q);
        }
        require(warmSink > 0, "Warmup produced zero hits");

        long baselineStart = System.nanoTime();
        int baselineHits = 0;
        for (int i = 0; i < BENCHMARK_QUERIES; i++) {
            baselineHits += countBaseline(entries, queries[i % queries.length]);
        }
        long baselineNanos = System.nanoTime() - baselineStart;

        long indexedStart = System.nanoTime();
        int indexedHits = 0;
        for (int i = 0; i < BENCHMARK_QUERIES; i++) {
            indexedHits += countIndexed(entries, queries[i % queries.length]);
        }
        long indexedNanos = System.nanoTime() - indexedStart;

        require(baselineHits == indexedHits, "Benchmark hit counts diverged: " + baselineHits + " vs " + indexedHits);

        double baselineMs = baselineNanos / 1_000_000.0;
        double indexedMs = indexedNanos / 1_000_000.0;
        double speedup = baselineNanos / (double) Math.max(1L, indexedNanos);
        System.out.printf(Locale.ROOT,
                "Search benchmark (%d queries x %d tools): baseline=%.2f ms, indexed=%.2f ms, speedup=%.2fx (hits=%d)%n",
                BENCHMARK_QUERIES, entries.size(), baselineMs, indexedMs, speedup, indexedHits);
        require(speedup >= 5.0, String.format(Locale.ROOT,
                "Expected >= 5x speedup, got %.2fx (baseline=%.2f ms, indexed=%.2f ms)", speedup, baselineMs, indexedMs));
    }

    private static void verifyDebounceCoalescing() {
        FakeScheduler scheduler = new FakeScheduler();
        int[] renders = {0};
        SearchDebouncer debouncer = new SearchDebouncer(scheduler, () -> renders[0]++);
        require(debouncer.delayMs() >= 100L && debouncer.delayMs() <= 120L,
                "Debounce delay must be 100..120 ms, got " + debouncer.delayMs());

        // Rapid multi-character typing coalesces into a single render.
        debouncer.onQueryChanged("p");
        debouncer.onQueryChanged("pd");
        debouncer.onQueryChanged("pdf");
        require(renders[0] == 0, "Typing must not render synchronously before debounce window");
        require(debouncer.isPending(), "Debouncer should have one pending callback");
        require(scheduler.postCount == 3 && scheduler.cancelCount == 2,
                "Expected 3 posts and 2 cancellations, got posts=" + scheduler.postCount + " cancels=" + scheduler.cancelCount);

        scheduler.flush();
        require(renders[0] == 1, "Expected 1 coalesced render after debounce window, got " + renders[0]);
        require(!debouncer.isPending(), "Pending flag must clear after flush");

        // Clearing query renders immediately and cancels any pending debounce.
        debouncer.onQueryChanged("图");
        require(debouncer.isPending(), "Expected pending callback before clear");
        debouncer.onQueryChanged("");
        require(!debouncer.isPending(), "Clearing query must cancel pending callback");
        require(renders[0] == 2, "Clearing query must render immediately");
        scheduler.flush();
        require(renders[0] == 2, "Cancelled callback must not fire after clear");

        // Immediate actions (tab/category/pin) cancel pending debounce and render once.
        debouncer.onQueryChanged("录");
        debouncer.runNow();
        require(renders[0] == 3 && !debouncer.isPending(), "runNow must render immediately and cancel pending");
        scheduler.flush();
        require(renders[0] == 3, "No duplicate render after runNow");

        // onDestroy cancellation prevents post-destroy render.
        debouncer.onQueryChanged("扫");
        debouncer.cancel();
        require(!debouncer.isPending(), "cancel must clear pending state");
        scheduler.flush();
        require(renders[0] == 3, "Cancelled callback must not fire after destroy");
    }

    private static void verifyPoolReuse(List<ToolRegistry.Entry> entries) {
        ReusablePool<StringBuilder> cardPool = new ReusablePool<>(StringBuilder::new);
        // Warm-up render with full catalog (118 visible tools).
        cardPool.beginFrame();
        for (ToolRegistry.Entry e : entries) {
            StringBuilder holder = cardPool.acquire();
            holder.setLength(0);
            holder.append(e.id);
        }
        int afterWarmupCreated = cardPool.createdCount();
        require(afterWarmupCreated == entries.size(), "Warm-up should allocate once per visible tool");
        require(cardPool.reusedCount() == 0, "Warm-up should have 0 reuses");

        // Simulate typing multi-character query, switching categories, and clearing back to full list.
        String[] typedQueries = {"p", "pd", "pdf", "图", "图片", ""};
        for (String q : typedQueries) {
            cardPool.beginFrame();
            for (ToolRegistry.Entry e : entries) {
                if (q.isEmpty() || e.searchText.contains(q)) {
                    StringBuilder holder = cardPool.acquire();
                    holder.setLength(0);
                    holder.append(e.id);
                }
            }
        }
        require(cardPool.createdCount() == afterWarmupCreated,
                "Typing and clearing must create 0 new card views after warm-up; created=" + cardPool.createdCount());
        require(cardPool.reusedCount() > entries.size(),
                "Expected significant pool reuse across filter/clear passes; reused=" + cardPool.reusedCount());
    }

    private static void verifyMainActivityContracts(Path root) throws Exception {
        String main = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java"));
        require(!main.contains("filters.removeAllViews()"), "MainActivity must not call filters.removeAllViews()");
        require(!main.contains("results.removeAllViews()"), "MainActivity must not call results.removeAllViews()");
        require(main.contains("e.searchText.contains(query)"), "MainActivity must filter using precomputed e.searchText");
        require(!main.contains("ToolCatalog.keywords(e.id)"), "MainActivity must not concatenate keywords per keystroke");
        require(main.contains("SearchDebouncer"), "MainActivity must use SearchDebouncer");
        require(main.contains("searchDebouncer.cancel()"), "MainActivity must cancel debouncer in onDestroy()");
        require(main.contains("ReusablePool<CardHolder>"), "MainActivity must pool CardHolder views");
        require(main.contains("ReusablePool<RowHolder>"), "MainActivity must pool RowHolder views");
        require(main.contains("holder.icon.setIcon("), "MainActivity must rebind ToolIconView via setIcon()");

        String icon = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/ToolIconView.java"));
        require(icon.contains("public void setIcon(String kind, int color)"), "ToolIconView must expose setIcon(String kind, int color)");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
