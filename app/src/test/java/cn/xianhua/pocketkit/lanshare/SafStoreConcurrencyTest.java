package cn.xianhua.pocketkit.lanshare;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * 纯 JVM 的 SafStore 缓存与并发基准测试。
 *
 * 验证：
 *  1. CountingOutputStream 精确统计单字节、数组、切片、空文件以及异常写入边界；
 *  2. 100 个已上传文件下，对比基线（持锁逐条查 SAF size）与修复后（缓存不可变 SharedFile + 锁外 I/O）的
 *     查询次数与锁持有耗时；
 *  3. 并发 uploaded() / existingNames() / commit() / delete() 期间：
 *     - uploaded() 零查询且锁持有时间保持亚毫秒；
 *     - 任何模拟 SAF I/O（query / delete）均不会在持有 uploads 锁时执行；
 *     - 保持插入顺序、u&lt;N&gt; ASCII ID 与未知大小 -1 兜底；
 *  4. 接入 LanServer HTTP 通路后，GET /f/&lt;id&gt; 返回精确 Content-Length 且列表无额查询。
 */
public final class SafStoreConcurrencyTest {

    private static final int FILE_COUNT = 100;
    private static final long SIMULATED_IPC_DELAY_MS = 1L;

    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    @Test
    public void verifySafStoreConcurrency() throws Exception {
        main(new String[0]);
    }

    public static void main(String[] args) throws Exception {
        checks = 0;
        failures.clear();
        checkCountingOutputStream();
        checkBaselineVsCachedBenchmark();
        checkFallbackAndOrdering();
        checkConcurrentOperations();
        checkHttpContentLengthIntegration();

        System.out.println(checks + " checks, "
                + (failures.isEmpty() ? "all passed" : failures.size() + " FAILURES"));
        for (String failure : failures) {
            System.out.println("  - " + failure);
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("SafStoreConcurrencyTest failures: " + failures);
        }
    }

    private static void checkCountingOutputStream() throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        final boolean[] flushed = {false};
        final boolean[] closed = {false};
        OutputStream delegate = new OutputStream() {
            @Override public void write(int b) {
                raw.write(b);
            }

            @Override public void write(byte[] b, int off, int len) {
                raw.write(b, off, len);
            }

            @Override public void flush() {
                flushed[0] = true;
            }

            @Override public void close() {
                closed[0] = true;
            }
        };

        CountingOutputStream out = new CountingOutputStream(delegate);
        check(out.bytesWritten() == 0, "初始字节计数为 0");
        out.write(0x41);
        out.write("hello".getBytes(StandardCharsets.UTF_8));
        out.write("xxworldyy".getBytes(StandardCharsets.UTF_8), 2, 5);
        out.write(new byte[0]);
        out.flush();
        out.close();

        check(out.bytesWritten() == 11, "CountingOutputStream 精确累加 1 + 5 + 5 = 11 字节");
        check("Ahelloworld".equals(raw.toString(StandardCharsets.UTF_8)), "底层流收到完整字节");
        check(flushed[0], "flush() 透传到底层流");
        check(closed[0], "close() 透传到底层流");

        // 写入抛异常时不得多计字节数。
        CountingOutputStream failing = new CountingOutputStream(new OutputStream() {
            @Override public void write(int b) throws IOException {
                throw new IOException("disk full");
            }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                throw new IOException("disk full");
            }
        });
        boolean threwSingle = false;
        try {
            failing.write(1);
        } catch (IOException expected) {
            threwSingle = true;
        }
        boolean threwArray = false;
        try {
            failing.write(new byte[16], 0, 16);
        } catch (IOException expected) {
            threwArray = true;
        }
        check(threwSingle && threwArray, "底层写入异常正常抛出");
        check(failing.bytesWritten() == 0, "写入失败后字节计数不被污染");
    }

    private static void checkBaselineVsCachedBenchmark() throws Exception {
        SimulatedSafBackend baselineBackend = new SimulatedSafBackend(SIMULATED_IPC_DELAY_MS);
        BaselineLockedStore baseline = new BaselineLockedStore(baselineBackend);
        populateFiles(baseline, FILE_COUNT);
        baselineBackend.resetCounters();

        long baselineStartNs = System.nanoTime();
        List<LanServer.SharedFile> baselineFiles = baseline.uploaded();
        long baselineElapsedNs = System.nanoTime() - baselineStartNs;
        int baselineQueries = baselineBackend.queryCount.get();
        long baselineLockHoldNs = baseline.lastLockHoldNs;

        SimulatedSafBackend cachedBackend = new SimulatedSafBackend(SIMULATED_IPC_DELAY_MS);
        CachedUnlockedStore cached = new CachedUnlockedStore(cachedBackend);
        populateFiles(cached, FILE_COUNT);
        cachedBackend.resetCounters();

        // 预热一次消除冷启动 JIT 抖动
        cached.uploaded();
        cachedBackend.resetCounters();

        long cachedStartNs = System.nanoTime();
        List<LanServer.SharedFile> cachedFiles = cached.uploaded();
        long cachedElapsedNs = System.nanoTime() - cachedStartNs;
        int cachedQueries = cachedBackend.queryCount.get();
        long cachedLockHoldNs = cached.lastLockHoldNs;

        System.out.printf(java.util.Locale.ROOT,
                "BENCHMARK (%d files, %dms simulated IPC):%n"
                        + "  baseline uploaded(): queries=%d, total=%.3f ms, lockHold=%.3f ms%n"
                        + "  post-fix uploaded(): queries=%d, total=%.3f ms, lockHold=%.3f ms%n",
                FILE_COUNT, SIMULATED_IPC_DELAY_MS,
                baselineQueries, baselineElapsedNs / 1_000_000.0, baselineLockHoldNs / 1_000_000.0,
                cachedQueries, cachedElapsedNs / 1_000_000.0, cachedLockHoldNs / 1_000_000.0);

        check(baselineFiles.size() == FILE_COUNT, "基线列出 100 个文件");
        check(cachedFiles.size() == FILE_COUNT, "修复后列出 100 个文件");
        check(baselineQueries == FILE_COUNT, "基线每次 uploaded() 触发 N=100 次查询");
        check(cachedQueries == 0, "修复后每次 uploaded() 触发 0 次查询");
        check(baselineLockHoldNs >= FILE_COUNT * SIMULATED_IPC_DELAY_MS * 1_000_000L / 2,
                "基线持锁耗时达到 O(N) 模拟 IPC 级别");
        check(cachedLockHoldNs < 1_000_000L,
                "修复后持锁耗时低于 1 ms（实际 " + String.format(java.util.Locale.ROOT, "%.3f", cachedLockHoldNs / 1_000_000.0) + " ms）");
        check(cachedBackend.ioUnderLockViolations.get() == 0, "修复后从未在持锁期间执行 I/O");
    }

    private static void checkFallbackAndOrdering() throws Exception {
        SimulatedSafBackend backend = new SimulatedSafBackend(0);
        CachedUnlockedStore store = new CachedUnlockedStore(backend);

        // 1. 正常通过 CountingOutputStream 写入
        LanServer.Sink s1 = store.create("alpha.bin", 12);
        try (OutputStream out = s1.open()) {
            out.write("0123456789ab".getBytes(StandardCharsets.UTF_8));
        }
        s1.commit();

        // 2. expectedBytes 为 -1 但实际写了 5 字节 -> 走 CountingOutputStream，不查后端
        LanServer.Sink s2 = store.create("beta.bin", -1);
        try (OutputStream out = s2.open()) {
            out.write("12345".getBytes(StandardCharsets.UTF_8));
        }
        s2.commit();

        // 3. 未 open()，expectedBytes 有效 -> 用 expectedBytes，不查后端
        LanServer.Sink s3 = store.create("gamma.bin", 77);
        s3.commit();

        // 4. 未 open()，expectedBytes 为 -1 -> 在锁外回退调用 size()，后端未知大小返回 -1
        LanServer.Sink s4 = store.create("delta.bin", -1);
        s4.commit();

        // 5. 空文件（open() 后写 0 字节）-> 大小为 0
        LanServer.Sink s5 = store.create("empty.bin", 0);
        try (OutputStream out = s5.open()) {
            out.flush();
        }
        s5.commit();

        check(backend.queryCount.get() == 1, "仅未知大小且未打开流的条目回退调用一次 size() 查询");
        check(backend.ioUnderLockViolations.get() == 0, "回退 size() 查询在锁外执行");

        List<LanServer.SharedFile> list = store.uploaded();
        check(list.size() == 5, "共有 5 条已提交文件");
        check("u1".equals(list.get(0).id) && "alpha.bin".equals(list.get(0).name) && list.get(0).size == 12,
                "第 1 条保持 u1、顺序与精确大小 12");
        check("u2".equals(list.get(1).id) && "beta.bin".equals(list.get(1).name) && list.get(1).size == 5,
                "第 2 条保持 u2、expectedBytes=-1 时由计数流记录 5 字节");
        check("u3".equals(list.get(2).id) && "gamma.bin".equals(list.get(2).name) && list.get(2).size == 77,
                "第 3 条保持 u3、未打开流时采用有效 expectedBytes=77");
        check("u4".equals(list.get(3).id) && "delta.bin".equals(list.get(3).name) && list.get(3).size == -1,
                "第 4 条保持 u4、大小未知时回退 -1");
        check("u5".equals(list.get(4).id) && "empty.bin".equals(list.get(4).name) && list.get(4).size == 0,
                "第 5 条保持 u5、空文件大小为 0");
        check(backend.queryCount.get() == 1, "uploaded() 调用未增加任何查询次数");
    }

    private static void checkConcurrentOperations() throws Exception {
        SimulatedSafBackend backend = new SimulatedSafBackend(2L);
        CachedUnlockedStore store = new CachedUnlockedStore(backend);
        populateFiles(store, FILE_COUNT);
        backend.resetCounters();

        ExecutorService pool = Executors.newFixedThreadPool(6);
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicLong maxUploadedNs = new AtomicLong(0);
        AtomicLong totalUploadedNs = new AtomicLong(0);
        AtomicInteger uploadedCalls = new AtomicInteger(0);
        AtomicInteger committedCount = new AtomicInteger(0);
        AtomicInteger deletedCount = new AtomicInteger(0);
        CountDownLatch started = new CountDownLatch(6);

        List<Future<?>> futures = new ArrayList<>();

        // 2 个读线程持续调用 uploaded() 与 existingNames()
        for (int r = 0; r < 2; r++) {
            futures.add(pool.submit(() -> {
                started.countDown();
                while (!stop.get()) {
                    long t0 = System.nanoTime();
                    List<LanServer.SharedFile> snapshot = store.uploaded();
                    long elapsed = System.nanoTime() - t0;
                    maxUploadedNs.accumulateAndGet(elapsed, Math::max);
                    totalUploadedNs.addAndGet(elapsed);
                    uploadedCalls.incrementAndGet();
                    for (LanServer.SharedFile f : snapshot) {
                        if (!f.uploaded || f.id == null || !f.id.startsWith("u")) {
                            throw new AssertionError("非法 SharedFile 条目: " + f);
                        }
                    }
                    store.existingNames();
                }
            }));
        }

        // 2 个上传线程并发 create + write + commit（交替覆盖计数流和锁外 size() 回退）
        for (int w = 0; w < 2; w++) {
            final int workerId = w;
            futures.add(pool.submit(() -> {
                started.countDown();
                for (int i = 0; i < 20; i++) {
                    String name = "concurrent-" + workerId + "-" + i + ".dat";
                    try {
                        if (i % 5 == 0) {
                            // 触发锁外 size() 回退（含 2ms 模拟 IPC）
                            LanServer.Sink sink = store.create(name, -1);
                            sink.commit();
                        } else {
                            byte[] payload = new byte[64 + i];
                            LanServer.Sink sink = store.create(name, payload.length);
                            try (OutputStream out = sink.open()) {
                                out.write(payload);
                            }
                            sink.commit();
                        }
                        committedCount.incrementAndGet();
                    } catch (IOException ex) {
                        throw new RuntimeException(ex);
                    }
                }
            }));
        }

        // 2 个删除线程并发 delete()（含 2ms 模拟删除 IPC，在锁外执行）
        List<LanServer.SharedFile> initial = store.uploaded();
        for (int d = 0; d < 2; d++) {
            final int workerId = d;
            futures.add(pool.submit(() -> {
                started.countDown();
                for (int i = workerId; i < 40; i += 2) {
                    if (store.delete(initial.get(i))) {
                        deletedCount.incrementAndGet();
                    }
                }
            }));
        }

        check(started.await(5, TimeUnit.SECONDS), "所有并发线程启动");
        // 等待上传与删除线程完成
        for (int i = 2; i < futures.size(); i++) {
            futures.get(i).get(15, TimeUnit.SECONDS);
        }
        stop.set(true);
        for (int i = 0; i < 2; i++) {
            futures.get(i).get(15, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        check(committedCount.get() == 40, "并发提交全部 40 个文件");
        check(deletedCount.get() == 40, "并发删除全部 40 个目标文件");
        check(store.uploaded().size() == FILE_COUNT, "最终文件数为 100 + 40 - 40 = 100");
        check(uploadedCalls.get() > 10, "并发期间完成多次 uploaded() 快照读取");
        check(backend.ioUnderLockViolations.get() == 0, "并发压测期间零次持锁 I/O 违规");
        // 即使并发线程在执行 2ms 模拟 delete/size I/O，uploaded() 仍不应被 I/O 阻塞；
        // 使用平均耗时 (<1ms) + 宽松单次上限 (<50ms) 避免共享 CI 运行器上单次 GC/线程抢占抖动误报。
        long calls = Math.max(1, uploadedCalls.get());
        double avgUploadedMs = (totalUploadedNs.get() / (double) calls) / 1_000_000.0;
        double maxUploadedMs = maxUploadedNs.get() / 1_000_000.0;
        check(avgUploadedMs < 1.0 && maxUploadedNs.get() < 50_000_000L,
                "并发压力下 uploaded() 耗时未被慢 I/O 阻塞（平均 "
                        + String.format(java.util.Locale.ROOT, "%.3f", avgUploadedMs)
                        + " ms，最大 "
                        + String.format(java.util.Locale.ROOT, "%.3f", maxUploadedMs) + " ms）");
    }

    private static void checkHttpContentLengthIntegration() throws Exception {
        SimulatedSafBackend backend = new SimulatedSafBackend(SIMULATED_IPC_DELAY_MS);
        CachedUnlockedStore store = new CachedUnlockedStore(backend);
        String token = "0123456789abcdefghijklmnopqrstuv";
        LanServer server = new LanServer(token, store, "<html></html>", event -> { },
                InetAddress.getLoopbackAddress(), 0, 8L * 1024 * 1024);
        server.start();
        String base = "http://127.0.0.1:" + server.port() + "/t/" + token;
        try {
            byte[] payload = "cached-size-check-payload-0123456789".getBytes(StandardCharsets.UTF_8);
            HttpURLConnection up = (HttpURLConnection) new URL(base + "/api/upload?name=report.txt").openConnection();
            up.setRequestMethod("POST");
            up.setRequestProperty("X-LanShare", "1");
            up.setDoOutput(true);
            up.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = up.getOutputStream()) {
                out.write(payload);
            }
            check(up.getResponseCode() == 200, "HTTP 上传返回 200");
            up.disconnect();

            backend.resetCounters();
            List<LanServer.SharedFile> files = store.uploaded();
            check(files.size() == 1 && files.get(0).size == payload.length, "缓存大小与上传字节数一致");
            check(backend.queryCount.get() == 0, "HTTP 上传后 uploaded() 零查询");

            HttpURLConnection dl = (HttpURLConnection) new URL(base + "/f/" + files.get(0).id).openConnection();
            check(dl.getResponseCode() == 200, "HTTP 下载返回 200");
            check(dl.getContentLengthLong() == payload.length,
                    "HTTP 下载 Content-Length 精确等于缓存大小 " + payload.length);
            byte[] received = readAll(dl.getInputStream());
            dl.disconnect();
            check(java.util.Arrays.equals(received, payload), "下载内容与上传完全一致");
            check(backend.queryCount.get() == 0, "GET /f/<id> 期间零 SAF size 查询");

            HttpURLConnection del = (HttpURLConnection) new URL(base + "/api/delete?id=" + files.get(0).id).openConnection();
            del.setRequestMethod("POST");
            del.setRequestProperty("X-LanShare", "1");
            del.setDoOutput(true);
            del.setFixedLengthStreamingMode(0);
            check(del.getResponseCode() == 200, "HTTP 删除返回 200");
            del.disconnect();
            check(store.uploaded().isEmpty(), "删除后缓存列表为空");
        } finally {
            server.stop();
        }
    }

    private static void populateFiles(LanServer.Store store, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            String name = "file-" + i + ".bin";
            byte[] content = new byte[128 + i];
            LanServer.Sink sink = store.create(name, content.length);
            try (OutputStream out = sink.open()) {
                out.write(content);
            }
            sink.commit();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int read;
        while ((read = in.read(buf)) > 0) {
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) {
            failures.add(label);
        }
    }

    // ---------------- 模拟慢速 SAF 后端 ----------------

    private static final class SimulatedSafBackend {
        private final long ipcDelayMs;
        private final Map<String, byte[]> documents = new ConcurrentHashMap<>();
        final AtomicInteger queryCount = new AtomicInteger();
        final AtomicInteger deleteCount = new AtomicInteger();
        final AtomicInteger ioUnderLockViolations = new AtomicInteger();
        volatile Object forbiddenLock;

        SimulatedSafBackend(long ipcDelayMs) {
            this.ipcDelayMs = ipcDelayMs;
        }

        void resetCounters() {
            queryCount.set(0);
            deleteCount.set(0);
            ioUnderLockViolations.set(0);
        }

        String createDocument(String uniqueName) {
            assertLockNotHeld();
            String docId = "doc://" + uniqueName + "#" + System.nanoTime();
            documents.put(docId, new byte[0]);
            return docId;
        }

        OutputStream openOutputStream(String docId) {
            assertLockNotHeld();
            return new ByteArrayOutputStream() {
                @Override public void close() throws IOException {
                    super.close();
                    documents.put(docId, toByteArray());
                }
            };
        }

        InputStream openInputStream(String docId) throws IOException {
            assertLockNotHeld();
            byte[] data = documents.get(docId);
            if (data == null) {
                throw new IOException("missing document");
            }
            return new ByteArrayInputStream(data);
        }

        long querySize(String docId) {
            assertLockNotHeld();
            queryCount.incrementAndGet();
            sleepIpc();
            byte[] data = documents.get(docId);
            if (data == null || data.length == 0) {
                return -1;
            }
            return data.length;
        }

        boolean deleteDocument(String docId) {
            assertLockNotHeld();
            deleteCount.incrementAndGet();
            sleepIpc();
            return documents.remove(docId) != null;
        }

        private void assertLockNotHeld() {
            Object lock = forbiddenLock;
            if (lock != null && Thread.holdsLock(lock)) {
                ioUnderLockViolations.incrementAndGet();
            }
        }

        private void sleepIpc() {
            if (ipcDelayMs <= 0) {
                return;
            }
            try {
                Thread.sleep(ipcDelayMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 基线实现：复现修复前 SafStore.uploaded() 在 synchronized (uploads) 内逐条 query size。 */
    private static final class BaselineLockedStore implements LanServer.Store {
        private final SimulatedSafBackend backend;
        private final Map<String, String> uploads = new LinkedHashMap<>();
        private final Map<String, String> ids = new LinkedHashMap<>();
        private int nextId;
        volatile long lastLockHoldNs;

        BaselineLockedStore(SimulatedSafBackend backend) {
            this.backend = backend;
        }

        @Override public Set<String> existingNames() {
            synchronized (uploads) {
                return new LinkedHashSet<>(uploads.keySet());
            }
        }

        @Override public LanServer.Sink create(String uniqueName, long expectedBytes) {
            String doc = backend.createDocument(uniqueName);
            return new LanServer.Sink() {
                private OutputStream stream;

                @Override public OutputStream open() {
                    stream = backend.openOutputStream(doc);
                    return stream;
                }

                @Override public void commit() {
                    synchronized (uploads) {
                        uploads.put(uniqueName, doc);
                        ids.put(uniqueName, "u" + (++nextId));
                    }
                }

                @Override public void abort() {
                    backend.deleteDocument(doc);
                }
            };
        }

        @Override public List<LanServer.SharedFile> uploaded() {
            List<LanServer.SharedFile> result = new ArrayList<>();
            long start = System.nanoTime();
            synchronized (uploads) {
                for (Map.Entry<String, String> entry : uploads.entrySet()) {
                    String id = ids.get(entry.getKey());
                    if (id == null) {
                        continue;
                    }
                    result.add(new LanServer.SharedFile(
                            id, entry.getKey(), backend.querySize(entry.getValue()), true, entry.getValue(), null));
                }
            }
            lastLockHoldNs = System.nanoTime() - start;
            return result;
        }

        @Override public InputStream open(LanServer.SharedFile file) throws IOException {
            return backend.openInputStream((String) file.handle);
        }

        @Override public boolean delete(LanServer.SharedFile file) {
            if (!backend.deleteDocument((String) file.handle)) {
                return false;
            }
            synchronized (uploads) {
                uploads.remove(file.name);
                ids.remove(file.name);
            }
            return true;
        }
    }

    /** 修复后实现：与 SafStore 保持完全一致的 CountingOutputStream + 不可变缓存 + 锁外 I/O 结构。 */
    private static final class CachedUnlockedStore implements LanServer.Store {
        private final SimulatedSafBackend backend;
        private final Map<String, LanServer.SharedFile> uploads = new LinkedHashMap<>();
        private int nextId;
        volatile long lastLockHoldNs;

        CachedUnlockedStore(SimulatedSafBackend backend) {
            this.backend = backend;
            this.backend.forbiddenLock = uploads;
        }

        @Override public Set<String> existingNames() {
            Set<String> names = new LinkedHashSet<>();
            synchronized (uploads) {
                names.addAll(uploads.keySet());
            }
            return names;
        }

        @Override public LanServer.Sink create(String uniqueName, long expectedBytes) {
            String doc = backend.createDocument(uniqueName);
            return new LanServer.Sink() {
                private CountingOutputStream stream;
                private boolean opened;

                @Override public OutputStream open() {
                    stream = new CountingOutputStream(backend.openOutputStream(doc));
                    opened = true;
                    return stream;
                }

                @Override public void commit() {
                    long resolvedSize;
                    if (opened && stream != null) {
                        resolvedSize = stream.bytesWritten();
                    } else if (expectedBytes >= 0) {
                        resolvedSize = expectedBytes;
                    } else {
                        resolvedSize = backend.querySize(doc);
                    }
                    synchronized (uploads) {
                        String id = "u" + (++nextId);
                        uploads.put(uniqueName, new LanServer.SharedFile(
                                id, uniqueName, resolvedSize, true, doc, null));
                    }
                }

                @Override public void abort() {
                    if (stream != null) {
                        try {
                            stream.close();
                        } catch (IOException ignored) {
                            // 清理阶段忽略关流失败
                        }
                        stream = null;
                    }
                    backend.deleteDocument(doc);
                }
            };
        }

        @Override public List<LanServer.SharedFile> uploaded() {
            long start = System.nanoTime();
            List<LanServer.SharedFile> snapshot;
            synchronized (uploads) {
                snapshot = new ArrayList<>(uploads.values());
            }
            lastLockHoldNs = System.nanoTime() - start;
            return snapshot;
        }

        @Override public InputStream open(LanServer.SharedFile file) throws IOException {
            return backend.openInputStream((String) file.handle);
        }

        @Override public boolean delete(LanServer.SharedFile file) {
            String doc = (String) file.handle;
            if (!backend.deleteDocument(doc)) {
                return false;
            }
            synchronized (uploads) {
                LanServer.SharedFile existing = uploads.get(file.name);
                if (existing != null && doc.equals(existing.handle)) {
                    uploads.remove(file.name);
                }
            }
            return true;
        }
    }
}
