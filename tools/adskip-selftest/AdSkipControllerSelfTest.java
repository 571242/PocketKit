import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import cn.xianhua.pocketkit.automation.AdSkipController;
import cn.xianhua.pocketkit.automation.AutomationRuntime;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class AdSkipControllerSelfTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        boolean benchmarkOnly = args.length > 0 && "--benchmark-only".equals(args[0]);
        Looper.startDedicatedMainLooper();
        if (benchmarkOnly) {
            runBenchmark("BASELINE");
            return;
        }
        testWorkerThreadAndNoMainThreadIpc();
        testEventNotRetainedAcrossThreads();
        testGestureCallbackOnWorkerAndGenerationChecked();
        testCancellationRecyclesAllNodes("suspend");
        testCancellationRecyclesAllNodes("close");
        testCancellationRecyclesAllNodes("package_switch");
        testCloseLifecycleAndNoThreadLeak();
        testTicketTapServiceContract();
        runBenchmark("POST_FIX");
        System.out.println("AdSkipControllerSelfTest PASS: " + checks + " checks");
    }

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) throw new AssertionError("FAILED: " + label);
    }

    private static final class FakeService extends AccessibilityService {
        private final KeyguardManager keyguard = new KeyguardManager();
        private final WindowManager windowManager = new WindowManager(1080, 2400);
        volatile AccessibilityNodeInfo rootTemplate;
        final List<Thread> rootQueryThreads = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger rootQueries = new AtomicInteger();
        final AtomicInteger mainThreadRootQueries = new AtomicInteger();
        final AtomicReference<Handler> gestureHandlerRef = new AtomicReference<>();
        final AtomicReference<Thread> gestureDispatchThread = new AtomicReference<>();
        final AtomicReference<Thread> gestureCallbackThread = new AtomicReference<>();
        volatile CountDownLatch rootLatch;
        volatile CountDownLatch gestureLatch;
        volatile boolean autoCompleteGesture = true;
        volatile boolean cancelGestureInstead = false;
        volatile Runnable beforeGestureCallback;

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getSystemService(Class<T> serviceClass) {
            if (serviceClass == KeyguardManager.class) return (T) keyguard;
            if (serviceClass == WindowManager.class) return (T) windowManager;
            return null;
        }

        @Override
        public AccessibilityNodeInfo getRootInActiveWindow() {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                AccessibilityNodeInfo.MAIN_THREAD_IPC_CALLS.incrementAndGet();
                mainThreadRootQueries.incrementAndGet();
            }
            rootQueryThreads.add(Thread.currentThread());
            rootQueries.incrementAndGet();
            CountDownLatch l = rootLatch;
            if (l != null) l.countDown();
            AccessibilityNodeInfo tpl = rootTemplate;
            return tpl == null ? null : tpl.copyObtained();
        }

        @Override
        public boolean dispatchGesture(GestureDescription gesture, GestureResultCallback callback, Handler handler) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                AccessibilityNodeInfo.MAIN_THREAD_IPC_CALLS.incrementAndGet();
            }
            gestureDispatchThread.set(Thread.currentThread());
            gestureHandlerRef.set(handler);
            if (autoCompleteGesture && callback != null && handler != null) {
                handler.post(() -> {
                    Runnable hook = beforeGestureCallback;
                    if (hook != null) hook.run();
                    gestureCallbackThread.set(Thread.currentThread());
                    if (cancelGestureInstead) callback.onCancelled(gesture);
                    else callback.onCompleted(gesture);
                    CountDownLatch l = gestureLatch;
                    if (l != null) l.countDown();
                });
            }
            return true;
        }
    }

    private static AccessibilityNodeInfo buildTree(String pkg, int totalNodes, boolean includeSkipMatch, boolean acceptClick) {
        AccessibilityNodeInfo root = new AccessibilityNodeInfo(
                pkg, pkg + ":id/root", "", "", new Rect(0, 0, 1080, 2400),
                true, true, false, false, false, false);
        int created = 1;
        int groups = Math.max(1, (totalNodes - 2) / 10);
        for (int g = 0; g < groups && created < totalNodes - (includeSkipMatch ? 1 : 0); g++) {
            AccessibilityNodeInfo group = new AccessibilityNodeInfo(
                    pkg, pkg + ":id/group_" + g, "", "", new Rect(0, 300, 1080, 2000),
                    true, true, false, false, false, false);
            root.addChild(group);
            created++;
            for (int c = 0; c < 9 && created < totalNodes - (includeSkipMatch ? 1 : 0); c++) {
                AccessibilityNodeInfo leaf = new AccessibilityNodeInfo(
                        pkg, pkg + ":id/item_" + created, "内容" + created, "", new Rect(50, 500, 500, 600),
                        true, true, false, false, false, false);
                group.addChild(leaf);
                created++;
            }
        }
        if (includeSkipMatch) {
            AccessibilityNodeInfo skip = new AccessibilityNodeInfo(
                    pkg, pkg + ":id/tt_splash_skip_btn", "跳过 5s", "跳过广告", new Rect(870, 60, 1040, 150),
                    true, true, true, false, false, acceptClick);
            root.addChild(skip);
        }
        return root;
    }

    private static void runOnMainSync(Runnable action) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                err.set(t);
            } finally {
                done.countDown();
            }
        });
        if (!done.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out running on main looper");
        if (err.get() != null) {
            if (err.get() instanceof Exception) throw (Exception) err.get();
            throw new AssertionError(err.get());
        }
    }

    private static HandlerThread getWorkerThread(AdSkipController controller) throws Exception {
        for (Field f : AdSkipController.class.getDeclaredFields()) {
            if (HandlerThread.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return (HandlerThread) f.get(controller);
            }
        }
        return null;
    }

    private static void awaitWorkerIdle(HandlerThread wt) throws Exception {
        CountDownLatch idle = new CountDownLatch(1);
        new Handler(wt.getLooper()).post(idle::countDown);
        if (!idle.await(3, TimeUnit.SECONDS)) {
            throw new AssertionError("Timed out waiting for worker looper to finish current task");
        }
    }

    private static void testWorkerThreadAndNoMainThreadIpc() throws Exception {
        AccessibilityNodeInfo.resetCounters();
        AutomationRuntime.setActive(false);
        FakeService service = new FakeService();
        AdSkipController.setEnabled(service, true);
        service.rootTemplate = buildTree("com.example.video", 300, true, true);
        service.rootLatch = new CountDownLatch(1);

        AdSkipController controller = new AdSkipController(service);
        try {
            HandlerThread wt = getWorkerThread(controller);
            check(wt != null, "AdSkipController owns a HandlerThread");
            check("PocketKit-AdSkip".equals(wt.getName()), "HandlerThread named PocketKit-AdSkip");
            check(wt.getThreadPriority() == Process.THREAD_PRIORITY_BACKGROUND, "HandlerThread uses THREAD_PRIORITY_BACKGROUND");

            runOnMainSync(() -> {
                AccessibilityEvent ev = new AccessibilityEvent(
                        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                        "com.example.video",
                        "com.example.video.SplashActivity");
                controller.onAccessibilityEvent(ev);
                check(service.mainThreadRootQueries.get() == 0, "Zero main-thread getRootInActiveWindow calls during onAccessibilityEvent");
                check(AccessibilityNodeInfo.MAIN_THREAD_IPC_CALLS.get() == 0, "Zero main-thread Binder IPC during onAccessibilityEvent");
            });

            check(service.rootLatch.await(3, TimeUnit.SECONDS), "Background scan executed");
            awaitWorkerIdle(wt);
            controller.close();
            wt.join(2000);
            check(AccessibilityNodeInfo.MAIN_THREAD_IPC_CALLS.get() == 0, "Zero main-thread Binder IPC across entire scan");
            for (Thread t : service.rootQueryThreads) {
                check(t == wt, "activeRoot/scan ran exclusively on PocketKit-AdSkip worker thread");
                check(t != Looper.getMainLooper().getThread(), "scan never ran on Looper.getMainLooper()");
            }
            check(AccessibilityNodeInfo.LIVE_NODES.get() == 0, "All nodes recycled after scan (live=" + AccessibilityNodeInfo.LIVE_NODES.get() + ")");
        } finally {
            controller.close();
        }
    }

    private static void testEventNotRetainedAcrossThreads() throws Exception {
        AccessibilityNodeInfo.resetCounters();
        AutomationRuntime.setActive(false);
        FakeService service = new FakeService();
        AdSkipController.setEnabled(service, true);
        service.rootTemplate = buildTree("com.example.app", 20, false, false);
        service.rootLatch = new CountDownLatch(1);

        AdSkipController controller = new AdSkipController(service);
        try {
            HandlerThread wt = getWorkerThread(controller);
            runOnMainSync(() -> {
                AccessibilityEvent ev = new AccessibilityEvent(
                        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                        "com.example.app",
                        "com.example.app.SplashActivity");
                controller.onAccessibilityEvent(ev);
                // Immediately mutate & mark recycled right after onAccessibilityEvent returns.
                // If the worker thread retained the event object, accessing it will throw IllegalStateException.
                ev.mutateAndRecycle();
            });
            check(service.rootLatch.await(3, TimeUnit.SECONDS), "Scan ran cleanly after event was recycled on main thread");
            awaitWorkerIdle(wt);
            controller.close();
            wt.join(2000);
            check(!AdSkipController.diagnostics(service).contains("IllegalStateException"), "Worker did not touch recycled AccessibilityEvent");
            check(AccessibilityNodeInfo.LIVE_NODES.get() == 0, "No node leak in event-retention test");
        } finally {
            controller.close();
        }
    }

    private static void testGestureCallbackOnWorkerAndGenerationChecked() throws Exception {
        AccessibilityNodeInfo.resetCounters();
        AutomationRuntime.setActive(false);
        FakeService service = new FakeService();
        AdSkipController.setEnabled(service, true);
        // acceptClick=false forces fallback to dispatchGesture
        service.rootTemplate = buildTree("com.example.gesture", 40, true, false);
        service.gestureLatch = new CountDownLatch(1);

        AdSkipController controller = new AdSkipController(service);
        try {
            HandlerThread wt = getWorkerThread(controller);
            runOnMainSync(() -> controller.onAccessibilityEvent(new AccessibilityEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    "com.example.gesture",
                    "com.example.gesture.SplashActivity")));

            check(service.gestureLatch.await(3, TimeUnit.SECONDS), "Gesture dispatched and callback invoked");
            awaitWorkerIdle(wt);
            controller.close();
            wt.join(2000);
            check(service.gestureDispatchThread.get() == wt, "dispatchGesture called on worker thread");
            check(service.gestureHandlerRef.get() != null && service.gestureHandlerRef.get().getLooper() == wt.getLooper(),
                    "dispatchGesture passed worker Handler, not main Handler");
            check(service.gestureCallbackThread.get() == wt, "GestureResultCallback.onCompleted ran on worker thread");
            check(AccessibilityNodeInfo.MAIN_THREAD_IPC_CALLS.get() == 0, "Zero main-thread IPC during gesture fallback");
            check(AccessibilityNodeInfo.LIVE_NODES.get() == 0, "No node leak after gesture fallback");
        } finally {
            controller.close();
        }
    }

    private static void testCancellationRecyclesAllNodes(String mode) throws Exception {
        AccessibilityNodeInfo.resetCounters();
        AutomationRuntime.setActive(false);
        FakeService service = new FakeService();
        AdSkipController.setEnabled(service, true);
        service.rootTemplate = buildTree("com.example.cancel", 1200, false, false);

        AdSkipController controller = new AdSkipController(service);
        HandlerThread wt = getWorkerThread(controller);
        AtomicInteger visited = new AtomicInteger();
        CountDownLatch cancelledLatch = new CountDownLatch(1);
        CountDownLatch enteredFind = new CountDownLatch(1);
        try {
            AccessibilityNodeInfo.onNodeVisit = () -> {
                int n = visited.incrementAndGet();
                if (n == 40) {
                    enteredFind.countDown();
                    if ("suspend".equals(mode)) {
                        controller.suspend();
                    } else if ("close".equals(mode)) {
                        controller.close();
                    } else if ("package_switch".equals(mode)) {
                        service.rootTemplate = buildTree("com.example.other", 5, false, false);
                        controller.onAccessibilityEvent(new AccessibilityEvent(
                                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                                "com.example.other",
                                "com.example.other.MainActivity"));
                    }
                    cancelledLatch.countDown();
                }
            };

            runOnMainSync(() -> controller.onAccessibilityEvent(new AccessibilityEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    "com.example.cancel",
                    "com.example.cancel.SplashActivity")));

            check(enteredFind.await(3, TimeUnit.SECONDS), mode + ": find() started traversing");
            check(cancelledLatch.await(3, TimeUnit.SECONDS), mode + ": cancellation triggered mid-traversal");
            // Wait for cancelled scan to exit and unwind finally blocks deterministically
            if ("close".equals(mode)) {
                wt.join(2000);
            } else {
                awaitWorkerIdle(wt);
            }
            // Stop second scan from interfering in package_switch mode before checking visited
            int nodesVisitedBeforeClose = visited.get();
            AccessibilityNodeInfo.onNodeVisit = null;
            if (!"close".equals(mode)) {
                controller.close();
                wt.join(2000);
            }
            check(nodesVisitedBeforeClose < 400, mode + ": find() aborted early (visited=" + nodesVisitedBeforeClose + " of 1200)");
            check(AccessibilityNodeInfo.TOTAL_OBTAINED.get() > 0, mode + ": nodes were obtained");
            check(AccessibilityNodeInfo.LIVE_NODES.get() == 0,
                    mode + ": every obtained AccessibilityNodeInfo was recycled (obtained="
                            + AccessibilityNodeInfo.TOTAL_OBTAINED.get()
                            + ", recycled=" + AccessibilityNodeInfo.TOTAL_RECYCLED.get()
                            + ", live=" + AccessibilityNodeInfo.LIVE_NODES.get() + ")");
        } finally {
            AccessibilityNodeInfo.onNodeVisit = null;
            controller.close();
        }
    }

    private static void testCloseLifecycleAndNoThreadLeak() throws Exception {
        AccessibilityNodeInfo.resetCounters();
        AutomationRuntime.setActive(false);
        FakeService service = new FakeService();
        AdSkipController.setEnabled(service, true);

        for (int i = 0; i < 5; i++) {
            AdSkipController controller = new AdSkipController(service);
            HandlerThread wt = getWorkerThread(controller);
            check(wt != null && wt.isAlive(), "Cycle " + i + ": worker thread alive after start");
            controller.close();
            wt.join(2000);
            check(!wt.isAlive(), "Cycle " + i + ": worker thread terminated cleanly after close()");
            // Subsequent calls after close must not throw IllegalStateException
            controller.onAccessibilityEvent(new AccessibilityEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    "com.example.afterclose",
                    "com.example.afterclose.MainActivity"));
            controller.suspend();
            controller.close();
        }
    }

    private static void testTicketTapServiceContract() throws Exception {
        String src = Files.readString(Path.of("app/src/main/java/cn/xianhua/pocketkit/device/TicketTapService.java"), StandardCharsets.UTF_8);
        check(src.contains("if (adSkip != null) adSkip.close();"), "TicketTapService calls adSkip.close()");
        check(src.contains("FLAG_INCLUDE_NOT_IMPORTANT_VIEWS"), "TicketTapService preserves FLAG_INCLUDE_NOT_IMPORTANT_VIEWS");
        check(src.contains("FLAG_REPORT_VIEW_IDS"), "TicketTapService preserves FLAG_REPORT_VIEW_IDS");
        int onDestroyIdx = src.indexOf("onDestroy()");
        check(onDestroyIdx > 0 && src.indexOf("adSkip.close()", onDestroyIdx) > onDestroyIdx,
                "TicketTapService.onDestroy() calls adSkip.close()");
    }

    private static void runBenchmark(String label) throws Exception {
        AccessibilityNodeInfo.resetCounters();
        AutomationRuntime.setActive(false);
        // Simulate 20 microseconds per Binder IPC call across a 1,200-node tree (~48 ms per full scan)
        AccessibilityNodeInfo.ipcDelayNanos = 20_000L;

        FakeService service = new FakeService();
        AdSkipController.setEnabled(service, true);
        service.rootTemplate = buildTree("com.example.bench", 1200, false, false);
        service.rootLatch = new CountDownLatch(1);

        AdSkipController controller = new AdSkipController(service);
        try {
            AtomicLong eventDurationNs = new AtomicLong();
            AtomicLong urgentKeyQueueDelayNs = new AtomicLong();
            CountDownLatch urgentKeyRan = new CountDownLatch(1);
            Handler mainHandler = new Handler(Looper.getMainLooper());

            runOnMainSync(() -> {
                AccessibilityEvent ev = new AccessibilityEvent(
                        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                        "com.example.bench",
                        "com.example.bench.SplashActivity");
                if ("POST_FIX".equals(label)) {
                    // Warm up once, then take the median of 9 samples so a single OS preemption
                    // or GC safepoint on a shared CI runner does not cause a false >1 ms flake
                    // while any synchronous main-thread scan regression still fails decisively.
                    controller.onAccessibilityEvent(ev);
                    long[] samples = new long[9];
                    for (int i = 0; i < samples.length; i++) {
                        long t0 = System.nanoTime();
                        controller.onAccessibilityEvent(ev);
                        samples[i] = System.nanoTime() - t0;
                    }
                    Arrays.sort(samples);
                    eventDurationNs.set(samples[samples.length / 2]);
                } else {
                    long t0 = System.nanoTime();
                    controller.onAccessibilityEvent(ev);
                    eventDurationNs.set(System.nanoTime() - t0);
                }

                // Post an urgent runnable (simulating KEYCODE_VOLUME_DOWN onKeyEvent on main looper)
                // right after the scan is queued.
                if (!"POST_FIX".equals(label)) {
                    long postTime = System.nanoTime();
                    mainHandler.postDelayed(() -> {
                        urgentKeyQueueDelayNs.set(System.nanoTime() - postTime - 5_000_000L);
                        urgentKeyRan.countDown();
                    }, 5L);
                }
            });

            if ("POST_FIX".equals(label)) {
                long[] delaySamples = new long[5];
                for (int i = 0; i < delaySamples.length; i++) {
                    CountDownLatch sampleLatch = new CountDownLatch(1);
                    AtomicLong sampleDelay = new AtomicLong();
                    runOnMainSync(() -> {
                        controller.onAccessibilityEvent(new AccessibilityEvent(
                                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                                "com.example.bench",
                                "com.example.bench.SplashActivity"));
                        long postTime = System.nanoTime();
                        mainHandler.postDelayed(() -> {
                            sampleDelay.set(System.nanoTime() - postTime - 5_000_000L);
                            sampleLatch.countDown();
                        }, 5L);
                    });
                    if (!sampleLatch.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Urgent main-looper runnable did not execute");
                    }
                    delaySamples[i] = sampleDelay.get();
                }
                Arrays.sort(delaySamples);
                urgentKeyQueueDelayNs.set(delaySamples[delaySamples.length / 2]);
                urgentKeyRan.countDown();
            }

            if (!service.rootLatch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Benchmark scan did not execute");
            }
            if (!urgentKeyRan.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Urgent main-looper runnable did not execute");
            }
            Thread.sleep(120);

            double eventMs = eventDurationNs.get() / 1_000_000.0;
            double keyDelayMs = Math.max(0.0, urgentKeyQueueDelayNs.get() / 1_000_000.0);
            int mainIpcCalls = AccessibilityNodeInfo.MAIN_THREAD_IPC_CALLS.get();
            double estimatedMainScanMs = (mainIpcCalls * AccessibilityNodeInfo.ipcDelayNanos) / 1_000_000.0;

            System.out.printf(
                    "BENCHMARK [%s] 1200-node tree: onAccessibilityEvent=%.3f ms | mainThreadIpcCalls=%d | mainThreadScanTime=%.2f ms | mainLooperUrgentQueueDelay=%.2f ms%n",
                    label, eventMs, mainIpcCalls, estimatedMainScanMs, keyDelayMs);

            if ("POST_FIX".equals(label)) {
                check(eventMs < 1.0, "Post-fix onAccessibilityEvent main-thread time < 1 ms (actual=" + eventMs + " ms)");
                check(mainIpcCalls == 0, "Post-fix main-thread Binder IPC calls == 0 (actual=" + mainIpcCalls + ")");
                check(keyDelayMs < 10.0, "Post-fix main-looper urgent queue delay < 10 ms (actual=" + keyDelayMs + " ms)");
            }
        } finally {
            AccessibilityNodeInfo.ipcDelayNanos = 0L;
            controller.close();
        }
    }
}
