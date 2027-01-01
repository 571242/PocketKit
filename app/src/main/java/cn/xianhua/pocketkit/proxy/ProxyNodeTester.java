package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * 高并发节点真实延迟与抖动测速引擎。
 *
 * <p>双模测速：
 * <ul>
 *   <li><b>HTTP 204 全协议真连接（默认推荐）</b>：通过 sing-box 本机 Clash API 对各节点发起端到端
 *       HTTP 204 真实握手测试（完整支持 VLESS/VMess/Trojan/SS/Hysteria2 QUIC，不受中转假活误导）；
 *       VPN 已连接时直接复用运行中内核不中断主连接，未连接时按需启动无 TUN 环回内核并在测完立即销毁。</li>
 *   <li><b>物理网卡直连握手（极速零流量）</b>：强制绑定具备 {@code NET_CAPABILITY_NOT_VPN} 的底层物理网卡
 *       {@link Network#getSocketFactory()} 建立两次握手采样，彻底消除 VPN 开启时的套娃失真。</li>
 * </ul>
 */
public final class ProxyNodeTester {
    public static final String MODE_HTTP204 = "http204";
    public static final String MODE_TCP = "tcp";
    /** 对齐 Clash Verge / FlClash 默认测速口径，避免目标站点额外 TLS 握手拉高 1~2 个跨国 RTT。 */
    private static final String TEST_URL = "http://www.gstatic.com/generate_204";
    private static final int TIMEOUT_MS = 3500;
    private static final int CONCURRENCY = 8;
    private static final AtomicInteger GLOBAL_ACTIVE_COUNT = new AtomicInteger(0);

    public interface Callback {
        void onProgress(int finished, int total, int reachable, Map<String, int[]> partialResults);
        default void onProgress(int finished, int total, int reachable,
                                Map<String, int[]> partialResults, Map<String, String> partialModes) {
            onProgress(finished, total, reachable, partialResults);
        }
        void onCompleted(int total, int reachable, Map<String, int[]> finalResults, String modeUsed, boolean cancelled);
    }

    static final class ProbeOutcome {
        final int delayMs;
        final int jitterMs;
        final String mode;

        ProbeOutcome(int delayMs, int jitterMs, String mode) {
            this.delayMs = delayMs;
            this.jitterMs = jitterMs;
            this.mode = mode;
        }

        int[] toMetric() {
            return new int[]{delayMs, jitterMs};
        }
    }

    private final Context appContext;
    private final Consumer<Runnable> mainPoster;
    private final ExecutorService coordinator;
    private final ExecutorService cleanupExecutor;
    private final Consumer<PocketVpnService.ProbeSession> tempProbeStopper;
    private final IntFunction<ExecutorService> poolFactory;
    private final AtomicInteger runGeneration = new AtomicInteger(0);
    private final AtomicInteger latestBatchId = new AtomicInteger(0);
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private final AtomicBoolean countedInGlobal = new AtomicBoolean(false);
    private final AtomicReference<PocketVpnService.ProbeSession> activeTempSession = new AtomicReference<>();
    private final AtomicReference<AtomicBoolean> activeTempProbeCancel = new AtomicReference<>();
    private final Set<HttpURLConnection> openHttpConns = ConcurrentHashMap.newKeySet();
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final AtomicReference<ExecutorService> activePool = new AtomicReference<>();

    public ProxyNodeTester(Context context) {
        this(
                context.getApplicationContext(),
                new Handler(Looper.getMainLooper()),
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "proxy-test-coord");
                    t.setDaemon(true);
                    return t;
                }),
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "proxy-probe-cleanup");
                    t.setDaemon(true);
                    return t;
                }),
                PocketVpnService::stopTempProbeSession
        );
    }

    ProxyNodeTester(Context appContext,
                    Handler main,
                    ExecutorService coordinator,
                    ExecutorService cleanupExecutor,
                    Consumer<PocketVpnService.ProbeSession> tempProbeStopper) {
        this(
                appContext,
                main != null ? main::post : Runnable::run,
                coordinator,
                cleanupExecutor,
                tempProbeStopper,
                ProxyNodeTester::createDefaultProbePool
        );
    }

    ProxyNodeTester(Context appContext,
                    Consumer<Runnable> mainPoster,
                    ExecutorService coordinator,
                    ExecutorService cleanupExecutor,
                    Consumer<PocketVpnService.ProbeSession> tempProbeStopper,
                    IntFunction<ExecutorService> poolFactory) {
        this.appContext = appContext;
        this.mainPoster = mainPoster != null ? mainPoster : Runnable::run;
        this.coordinator = coordinator;
        this.cleanupExecutor = cleanupExecutor;
        this.tempProbeStopper = tempProbeStopper;
        this.poolFactory = poolFactory != null ? poolFactory : ProxyNodeTester::createDefaultProbePool;
    }

    private static ExecutorService createDefaultProbePool(int threads) {
        return Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "proxy-node-probe");
            t.setDaemon(true);
            return t;
        });
    }

    static boolean shouldDeliverCompletion(int batchId, int currentLatestBatchId, boolean isReleased) {
        return !isReleased && batchId == currentLatestBatchId;
    }

    static boolean tryAcquireProgressSlot(AtomicLong lastUiMs, long nowMs, long minIntervalMs, boolean isFinal) {
        if (isFinal) {
            lastUiMs.set(nowMs);
            return true;
        }
        while (true) {
            long prev = lastUiMs.get();
            if (prev != 0L && nowMs - prev < minIntervalMs) {
                return false;
            }
            if (lastUiMs.compareAndSet(prev, nowMs)) {
                return true;
            }
        }
    }

    void trackActiveTempSessionForTest(PocketVpnService.ProbeSession session) {
        activeTempSession.set(session);
    }

    void trackActiveTempProbeCancelForTest(AtomicBoolean token) {
        activeTempProbeCancel.set(token);
    }

    ExecutorService getActivePoolForTest() {
        return activePool.get();
    }

    private void submitTempProbeCleanup(PocketVpnService.ProbeSession session) {
        if (session == null) return;
        try {
            cleanupExecutor.execute(() -> tempProbeStopper.accept(session));
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** 供后台静默规则同步避让：当前是否有任何节点测速任务正在执行。 */
    public static boolean isTestingAny() {
        return GLOBAL_ACTIVE_COUNT.get() > 0;
    }

    public boolean isRunning() {
        return active.get();
    }

    private void acquireGlobalCount() {
        if (countedInGlobal.compareAndSet(false, true)) {
            GLOBAL_ACTIVE_COUNT.incrementAndGet();
        }
    }

    private void releaseGlobalCount() {
        if (countedInGlobal.compareAndSet(true, false)) {
            GLOBAL_ACTIVE_COUNT.decrementAndGet();
        }
    }

    /** 立即中止正在进行中的并发测速任务并断开全部活动套接字，实现毫秒级取消 */
    public void cancel() {
        runGeneration.incrementAndGet();
        active.set(false);
        releaseGlobalCount();
        AtomicBoolean cancelToken = activeTempProbeCancel.getAndSet(null);
        if (cancelToken != null) {
            cancelToken.set(true);
        }
        for (HttpURLConnection conn : openHttpConns) {
            try { conn.disconnect(); } catch (Throwable ignored) { }
        }
        openHttpConns.clear();
        for (Socket s : openSockets) {
            try { s.close(); } catch (Throwable ignored) { }
        }
        openSockets.clear();
        ExecutorService pool = activePool.getAndSet(null);
        if (pool != null) {
            pool.shutdownNow();
        }
        PocketVpnService.ProbeSession toStop = activeTempSession.getAndSet(null);
        submitTempProbeCleanup(toStop);
    }

    /** 释放内部协调器（Activity 销毁时调用） */
    public void release() {
        released.set(true);
        cancel();
        coordinator.shutdownNow();
        cleanupExecutor.shutdown();
    }

    /**
     * 并发测试一批节点的延迟与抖动，并在结束时一次性落盘至 {@link ProxyProfileManager}。
     */
    public void testNodes(List<ProxyProfileManager.Node> targets, String preferredMode,
                          ProxyProfileManager profileManager, Callback callback) {
        if (targets == null || targets.isEmpty()) {
            if (callback != null && !released.get()) {
                mainPoster.accept(() -> {
                    if (!released.get()) {
                        callback.onCompleted(0, 0, new LinkedHashMap<>(), preferredMode, false);
                    }
                });
            }
            return;
        }
        final int batchId = latestBatchId.incrementAndGet();
        cancel();
        final int gen = runGeneration.incrementAndGet();

        final List<ProxyProfileManager.Node> snapshot = new ArrayList<>();
        for (ProxyProfileManager.Node n : targets) {
            if (n != null && n.usable()) snapshot.add(n);
        }
        if (snapshot.isEmpty()) {
            active.set(false);
            if (callback != null && shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                mainPoster.accept(() -> {
                    if (shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                        callback.onCompleted(0, 0, new LinkedHashMap<>(), preferredMode, false);
                    }
                });
            }
            return;
        }
        active.set(true);
        acquireGlobalCount();
        try {
            coordinator.execute(() -> executeBatch(gen, batchId, snapshot, preferredMode, profileManager, callback));
        } catch (RuntimeException rejected) {
            active.set(false);
            releaseGlobalCount();
        }
    }

    private void executeBatch(int gen, int batchId, List<ProxyProfileManager.Node> nodes, String preferredMode,
                              ProxyProfileManager profileManager, Callback callback) {
        boolean wantHttp204 = MODE_HTTP204.equals(preferredMode);
        PocketVpnService.ProbeSession probeSession = null;
        boolean ownsTempSession = false;
        String effectiveMode = MODE_TCP;
        ExecutorService pool = null;

        try {
            if (gen != runGeneration.get()) {
                if (callback != null && shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                    Map<String, int[]> emptySnap = new LinkedHashMap<>();
                    mainPoster.accept(() -> {
                        if (shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                            callback.onCompleted(nodes.size(), 0, emptySnap, MODE_TCP, true);
                        }
                    });
                }
                return;
            }
            if (wantHttp204) {
                // 1. 优先复用已运行的 VPN 主内核 Clash API
                probeSession = PocketVpnService.getActiveProbeSession(nodes);
                // 2. VPN 未运行时按需启动无 TUN 轻量环回内核（以跨订阅唯一键映射 tag）
                if (probeSession == null && ProxyState.get().getStatus() == ProxyState.Status.DISCONNECTED
                        && gen == runGeneration.get()) {
                    Map<String, String> outbounds = new LinkedHashMap<>();
                    Map<String, String> keyToTag = new LinkedHashMap<>();
                    int idx = 0;
                    for (ProxyProfileManager.Node n : nodes) {
                        if (n.outboundJson == null || n.outboundJson.trim().isEmpty()) continue;
                        String tag = "probe_" + (idx++);
                        outbounds.put(tag, n.outboundJson);
                        keyToTag.put(n.uniqueKey(), tag);
                    }
                    AtomicBoolean probeCancel = new AtomicBoolean(false);
                    activeTempProbeCancel.set(probeCancel);
                    if (gen != runGeneration.get()) {
                        probeCancel.set(true);
                        activeTempProbeCancel.compareAndSet(probeCancel, null);
                    } else {
                        try {
                            probeSession = PocketVpnService.startTempProbeSession(
                                    appContext, outbounds, keyToTag, probeCancel);
                        } finally {
                            activeTempProbeCancel.compareAndSet(probeCancel, null);
                        }
                        ownsTempSession = (probeSession != null);
                        if (ownsTempSession) {
                            activeTempSession.set(probeSession);
                        }
                    }
                }
                if (probeSession != null) {
                    effectiveMode = MODE_HTTP204;
                }
            }

            final PocketVpnService.ProbeSession session = probeSession;
            final String modeLabel = effectiveMode;
            if (gen != runGeneration.get()) {
                if (callback != null && shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                    Map<String, int[]> emptySnap = new LinkedHashMap<>();
                    mainPoster.accept(() -> {
                        if (shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                            callback.onCompleted(nodes.size(), 0, emptySnap, modeLabel, true);
                        }
                    });
                }
                return;
            }
            final Network physicalNet = findPhysicalDirectNetwork(appContext);

            int threads = Math.min(CONCURRENCY, Math.max(1, nodes.size()));
            pool = poolFactory.apply(threads);
            activePool.set(pool);

            Map<String, int[]> results = new ConcurrentHashMap<>();
            Map<String, String> resultModes = new ConcurrentHashMap<>();
            AtomicInteger finished = new AtomicInteger(0);
            AtomicInteger reachable = new AtomicInteger(0);
            AtomicLong lastUiMs = new AtomicLong(0L);
            List<Future<?>> futures = new ArrayList<>(nodes.size());

            final boolean measureJitter = nodes.size() == 1;
            for (ProxyProfileManager.Node node : nodes) {
                if (gen != runGeneration.get()) break;
                try {
                    futures.add(pool.submit(() -> {
                        if (gen != runGeneration.get() || Thread.currentThread().isInterrupted()) return;
                        ProbeOutcome outcome = probeSingle(gen, node, session, physicalNet, measureJitter);
                        if (gen != runGeneration.get()) return;
                        String key = node.uniqueKey();
                        results.put(key, outcome.toMetric());
                        resultModes.put(key, outcome.mode);
                        if (outcome.delayMs > 0) reachable.incrementAndGet();
                        int done = finished.incrementAndGet();
                        long now = SystemClock.elapsedRealtime();
                        boolean isFinal = (done == nodes.size());
                        if (callback != null && gen == runGeneration.get()
                                && tryAcquireProgressSlot(lastUiMs, now, 120L, isFinal)) {
                            Map<String, int[]> snap = new LinkedHashMap<>(results);
                            Map<String, String> modeSnap = new LinkedHashMap<>(resultModes);
                            int rCount = reachable.get();
                            mainPoster.accept(() -> {
                                if (gen == runGeneration.get() && !released.get()) {
                                    callback.onProgress(done, nodes.size(), rCount, snap, modeSnap);
                                }
                            });
                        }
                    }));
                } catch (RejectedExecutionException ignored) {
                    break;
                }
            }

            for (Future<?> f : futures) {
                if (gen != runGeneration.get()) break;
                try {
                    f.get();
                } catch (Exception ignored) {
                }
            }

            boolean wasCancelled = (gen != runGeneration.get());
            if (!results.isEmpty() && profileManager != null) {
                profileManager.updateNodeDelaysByKey(results, resultModes, modeLabel);
            }
            if (gen == runGeneration.get()) {
                active.set(false);
                releaseGlobalCount();
            }
            if (callback != null && shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                Map<String, int[]> finalSnap = new LinkedHashMap<>(results);
                int rCount = reachable.get();
                mainPoster.accept(() -> {
                    if (shouldDeliverCompletion(batchId, latestBatchId.get(), released.get())) {
                        callback.onCompleted(nodes.size(), rCount, finalSnap, modeLabel, wasCancelled);
                    }
                });
            }
        } finally {
            if (pool != null) {
                activePool.compareAndSet(pool, null);
                pool.shutdownNow();
            }
            if (ownsTempSession && probeSession != null) {
                activeTempSession.compareAndSet(probeSession, null);
                tempProbeStopper.accept(probeSession);
            }
            if (gen == runGeneration.get()) {
                active.set(false);
                releaseGlobalCount();
            }
        }
    }

    /** 返回逐节点真实测速结果及实际生效模式（http204 或 tcp 回退）。 */
    private ProbeOutcome probeSingle(int gen,
                                     ProxyProfileManager.Node node,
                                     PocketVpnService.ProbeSession session,
                                     Network physicalNet,
                                     boolean measureJitter) {
        if (gen != runGeneration.get()) return new ProbeOutcome(-2, -1, MODE_TCP);
        if (session != null) {
            String tag = session.tagFor(node);
            if (tag != null) {
                int first = queryClashDelay(gen, session.port, session.secret, tag);
                if (first <= 0 || gen != runGeneration.get()) {
                    return new ProbeOutcome(-2, -1, MODE_HTTP204);
                }
                if (!measureJitter) {
                    return new ProbeOutcome(first, -1, MODE_HTTP204);
                }
                // 单节点详测时追加第二次采样获取抖动（Jitter），批量并发测速单次采样提速 2 倍
                int second = queryClashDelay(gen, session.port, session.secret, tag);
                if (second > 0) {
                    int avg = Math.max(1, (first + second) / 2);
                    int jitter = Math.abs(first - second);
                    return new ProbeOutcome(avg, jitter, MODE_HTTP204);
                }
                return new ProbeOutcome(first, 0, MODE_HTTP204);
            }
        }
        // 回退/物理握手模式：尝试物理网卡直连握手
        int s1 = probePhysicalTcp(gen, node.server, node.port, physicalNet);
        if (s1 <= 0 || gen != runGeneration.get()) {
            return new ProbeOutcome(-2, -1, MODE_TCP);
        }
        if (!measureJitter) {
            return new ProbeOutcome(s1, -1, MODE_TCP);
        }
        int s2 = probePhysicalTcp(gen, node.server, node.port, physicalNet);
        if (s2 > 0) {
            return new ProbeOutcome(Math.max(1, (s1 + s2) / 2), Math.abs(s1 - s2), MODE_TCP);
        }
        return new ProbeOutcome(s1, 0, MODE_TCP);
    }

    private int queryClashDelay(int gen, int port, String secret, String tag) {
        if (gen != runGeneration.get()) return -2;
        HttpURLConnection conn = null;
        try {
            String encodedTag = URLEncoder.encode(tag, "UTF-8").replace("+", "%20");
            String encodedUrl = URLEncoder.encode(TEST_URL, "UTF-8");
            URL url = new URL("http://127.0.0.1:" + port + "/proxies/" + encodedTag
                    + "/delay?url=" + encodedUrl + "&timeout=" + TIMEOUT_MS);
            conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(TIMEOUT_MS + 1200);
            conn.setRequestMethod("GET");
            if (secret != null && !secret.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + secret);
            }
            openHttpConns.add(conn);
            if (gen != runGeneration.get()) return -2;
            if (conn.getResponseCode() != 200) return -2;
            String body = readSmallText(conn.getInputStream());
            JSONObject obj = new JSONObject(body);
            int delay = obj.optInt("delay", -1);
            return delay > 0 ? delay : -2;
        } catch (Exception ignored) {
            return -2;
        } finally {
            if (conn != null) {
                openHttpConns.remove(conn);
                conn.disconnect();
            }
        }
    }

    private int probePhysicalTcp(int gen, String host, int port, Network physicalNet) {
        if (host == null || host.isEmpty() || port <= 0 || gen != runGeneration.get()) return -2;
        Socket socket = null;
        try {
            InetAddress addr = physicalNet != null ? physicalNet.getByName(host) : InetAddress.getByName(host);
            if (addr == null || gen != runGeneration.get()) return -2;
            socket = physicalNet != null ? physicalNet.getSocketFactory().createSocket() : new Socket();
            openSockets.add(socket);
            if (gen != runGeneration.get()) return -2;
            long t0 = SystemClock.elapsedRealtime();
            socket.connect(new InetSocketAddress(addr, port), 2200);
            int elapsed = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
            return elapsed;
        } catch (Exception ignored) {
            return -2;
        } finally {
            if (socket != null) {
                openSockets.remove(socket);
                try { socket.close(); } catch (IOException ignored) {}
            }
        }
    }

    /** 查找具备真实联网能力且非 VPN 隧道的底层物理网卡，防止 VPN 开启时产生套娃路由 */
    public static Network findPhysicalDirectNetwork(Context context) {
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            if (cm == null) return null;
            Network active = cm.getActiveNetwork();
            if (isPhysicalInternet(cm, active)) return active;
            for (Network net : cm.getAllNetworks()) {
                if (isPhysicalInternet(cm, net)) return net;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isPhysicalInternet(ConnectivityManager cm, Network net) {
        if (net == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        return caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    }

    private static String readSmallText(InputStream in) throws IOException {
        try (InputStream s = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = s.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 16384) break;
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }
}
