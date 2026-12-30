package cn.xianhua.pocketkit.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

public final class AppInfoIconLoaderTest {

    @Test
    public void cacheHitReturnsSynchronouslyWithoutReloading() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AppInfoTool.IconCacheLoader<String> loader = new AppInfoTool.IconCacheLoader<>(16, executor);
            AtomicInteger loadCalls = new AtomicInteger();
            CountDownLatch loaded = new CountDownLatch(1);
            AtomicReference<String> callbackValue = new AtomicReference<>();

            long gen1 = loader.nextGeneration();
            String first = loader.request("com.example.one", gen1, key -> {
                loadCalls.incrementAndGet();
                return "icon:" + key;
            }, (key, gen, value) -> {
                callbackValue.set(value);
                loaded.countDown();
            });

            assertNull(first);
            assertTrue("Expected async load callback", loaded.await(3, TimeUnit.SECONDS));
            assertEquals("icon:com.example.one", callbackValue.get());
            assertEquals(1, loadCalls.get());

            long gen2 = loader.nextGeneration();
            AtomicInteger secondCallbacks = new AtomicInteger();
            String cached = loader.request("com.example.one", gen2, key -> {
                loadCalls.incrementAndGet();
                return "reloaded:" + key;
            }, (key, gen, value) -> secondCallbacks.incrementAndGet());

            assertEquals("icon:com.example.one", cached);
            assertEquals(1, loadCalls.get());
            assertEquals(0, secondCallbacks.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void lruEvictionAtCapacityRetainsRecentlyUsedEntries() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AppInfoTool.IconCacheLoader<String> loader = new AppInfoTool.IconCacheLoader<>(2, executor);
            long gen = loader.nextGeneration();

            loadSync(loader, "pkg.a", gen);
            loadSync(loader, "pkg.b", gen);
            assertEquals(2, loader.cacheSize());

            // Touch pkg.a so pkg.b becomes least recently used.
            assertEquals("icon:pkg.a", loader.request("pkg.a", gen, key -> "unexpected", null));

            // Loading pkg.c should evict pkg.b, leaving pkg.a and pkg.c.
            loadSync(loader, "pkg.c", gen);
            assertEquals(2, loader.cacheSize());
            assertEquals("icon:pkg.a", loader.getCached("pkg.a"));
            assertNull(loader.getCached("pkg.b"));
            assertEquals("icon:pkg.c", loader.getCached("pkg.c"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void staleGenerationTasksAreSkipped() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AppInfoTool.IconCacheLoader<String> loader = new AppInfoTool.IconCacheLoader<>(16, executor);
            CountDownLatch gate = new CountDownLatch(1);
            CountDownLatch blockerStarted = new CountDownLatch(1);

            // Occupy the single worker thread so queued stale tasks sit in the queue.
            executor.execute(() -> {
                blockerStarted.countDown();
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blockerStarted.await(3, TimeUnit.SECONDS));

            long staleGen = loader.nextGeneration();
            AtomicInteger staleLoads = new AtomicInteger();
            AtomicInteger staleCallbacks = new AtomicInteger();
            for (int i = 0; i < 10; i++) {
                loader.request("pkg.stale." + i, staleGen, key -> {
                    staleLoads.incrementAndGet();
                    return "icon:" + key;
                }, (key, gen, value) -> staleCallbacks.incrementAndGet());
            }

            // Advance generation before releasing worker.
            long activeGen = loader.nextGeneration();
            CountDownLatch activeDone = new CountDownLatch(1);
            AtomicReference<String> activeResult = new AtomicReference<>();
            loader.request("pkg.active", activeGen, key -> "icon:" + key, (key, gen, value) -> {
                activeResult.set(value);
                activeDone.countDown();
            });

            gate.countDown();
            assertTrue(activeDone.await(3, TimeUnit.SECONDS));
            assertEquals("icon:pkg.active", activeResult.get());
            assertEquals(0, staleLoads.get());
            assertEquals(0, staleCallbacks.get());
            assertEquals(1, loader.cacheSize());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void exceptionsAndNullsDoNotCrashOrPopulateCache() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AppInfoTool.IconCacheLoader<String> loader = new AppInfoTool.IconCacheLoader<>(16, executor);
            long gen = loader.nextGeneration();
            AtomicInteger callbacks = new AtomicInteger();

            loader.request("pkg.missing", gen, key -> {
                throw new Exception("NameNotFoundException simulation");
            }, (key, g, v) -> callbacks.incrementAndGet());

            loader.request("pkg.null", gen, key -> null, (key, g, v) -> callbacks.incrementAndGet());

            // Drain executor with a known-good load.
            loadSync(loader, "pkg.ok", gen);

            assertEquals(0, callbacks.get());
            assertNull(loader.getCached("pkg.missing"));
            assertNull(loader.getCached("pkg.null"));
            assertEquals("icon:pkg.ok", loader.getCached("pkg.ok"));
            assertEquals(1, loader.cacheSize());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void uncachedLoadsNeverRunOnCallingThread() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AppInfoTool.IconCacheLoader<String> loader = new AppInfoTool.IconCacheLoader<>(32, executor);
            Thread callerThread = Thread.currentThread();
            AtomicInteger callerThreadLoads = new AtomicInteger();
            AtomicReference<Thread> workerThread = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(5);

            long gen = loader.nextGeneration();
            for (int i = 0; i < 5; i++) {
                String syncResult = loader.request("pkg.async." + i, gen, key -> {
                    Thread current = Thread.currentThread();
                    if (current == callerThread) {
                        callerThreadLoads.incrementAndGet();
                    }
                    workerThread.set(current);
                    return "icon:" + key;
                }, (key, g, v) -> done.countDown());
                assertNull(syncResult);
            }

            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals(0, callerThreadLoads.get());
            assertNotEquals(callerThread, workerThread.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void benchmarkFiveKeystrokesOver120PackagesEliminatesCallingThreadIpc() throws Exception {
        final int keystrokes = 5;
        final int packageCount = 120;
        final List<String> packages = new ArrayList<>(packageCount);
        for (int i = 0; i < packageCount; i++) {
            packages.add("com.example.app" + i);
        }

        // Baseline (before): synchronous uncached icon IPC on the calling thread for every keystroke.
        final Thread callerThread = Thread.currentThread();
        AtomicInteger baselineCallingThreadIpc = new AtomicInteger();
        AtomicInteger baselineTotalLoads = new AtomicInteger();
        long baselineStartNs = System.nanoTime();
        for (int k = 0; k < keystrokes; k++) {
            for (String pkg : packages) {
                if (Thread.currentThread() == callerThread) {
                    baselineCallingThreadIpc.incrementAndGet();
                }
                baselineTotalLoads.incrementAndGet();
                simulateIconIpcDelay();
            }
        }
        long baselineCallingThreadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - baselineStartNs);
        assertEquals(600, baselineCallingThreadIpc.get());
        assertEquals(600, baselineTotalLoads.get());

        // Optimized (after): IconCacheLoader with 2 background threads and 256-entry LRU cache.
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AppInfoTool.IconCacheLoader<String> loader = new AppInfoTool.IconCacheLoader<>(256, executor);
            AtomicInteger optimizedCallingThreadIpc = new AtomicInteger();
            AtomicInteger optimizedTotalLoads = new AtomicInteger();

            long optimizedCallerStartNs = System.nanoTime();
            CountDownLatch lastKeystrokeAsync = null;
            for (int k = 0; k < keystrokes; k++) {
                long gen = loader.nextGeneration();
                CountDownLatch passLatch = new CountDownLatch(packageCount);
                for (String pkg : packages) {
                    String cached = loader.request(pkg, gen, key -> {
                        if (Thread.currentThread() == callerThread) {
                            optimizedCallingThreadIpc.incrementAndGet();
                        }
                        optimizedTotalLoads.incrementAndGet();
                        simulateIconIpcDelay();
                        return "icon:" + key;
                    }, (key, g, v) -> passLatch.countDown());
                    if (cached != null) {
                        passLatch.countDown();
                    }
                }
                if (k == 0) {
                    // Wait for initial pass to populate cache before subsequent keystrokes.
                    assertTrue("Initial pass should finish loading", passLatch.await(10, TimeUnit.SECONDS));
                }
                lastKeystrokeAsync = passLatch;
            }
            long optimizedCallingThreadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - optimizedCallerStartNs);
            assertTrue(lastKeystrokeAsync.await(10, TimeUnit.SECONDS));

            assertEquals("Calling-thread IPC count must drop from 600 to 0", 0, optimizedCallingThreadIpc.get());
            assertTrue("Total loader calls must drop from 600 to at most 120, was " + optimizedTotalLoads.get(),
                    optimizedTotalLoads.get() <= packageCount);
            assertEquals(packageCount, loader.cacheSize());

            System.out.printf(
                    "AppInfoIconLoader benchmark: baseline_caller_ipc=%d baseline_total_loads=%d baseline_ms=%d | "
                            + "optimized_caller_ipc=%d optimized_total_loads=%d optimized_ms=%d%n",
                    baselineCallingThreadIpc.get(), baselineTotalLoads.get(), baselineCallingThreadMs,
                    optimizedCallingThreadIpc.get(), optimizedTotalLoads.get(), optimizedCallingThreadMs);
        } finally {
            executor.shutdownNow();
        }
    }

    private static void loadSync(AppInfoTool.IconCacheLoader<String> loader, String key, long gen)
            throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        String cached = loader.request(key, gen, k -> "icon:" + k, (k, g, v) -> latch.countDown());
        if (cached == null) {
            assertTrue("Timed out loading " + key, latch.await(3, TimeUnit.SECONDS));
        }
    }

    private static void simulateIconIpcDelay() {
        try {
            Thread.sleep(1L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
