package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 交互式四阶段网络带宽测速引擎（Ping/Jitter → 多流并发下行 → 流式分块上行 → 汇总）。
 *
 * <p>核心安全保障：
 * <ul>
 *   <li>严格由用户手动触发，绝不在后台静默启动；</li>
 *   <li>内置四档流量安全硬上限（20 / 50 / 100 / 200 MB），底层每读写 8KB 原子记账，触顶毫秒级熔断；</li>
 *   <li>支持随时一键停止，并强制 disconnect 所有活动连接确保零余量流量消耗。</li>
 * </ul>
 */
public final class SpeedTestEngine {
    public enum SourcePreset {
        CLOUDFLARE("Cloudflare 全球测速",
                "https://speed.cloudflare.com/__down?bytes=0",
                "https://speed.cloudflare.com/__down?bytes=25000000",
                "https://speed.cloudflare.com/__up"),
        OVERSEAS_CDN("海外边缘测速源",
                "https://www.gstatic.com/generate_204",
                "https://speed.cloudflare.com/__down?bytes=25000000",
                "https://speed.cloudflare.com/__up"),
        CHINA_DIRECT("国内直连对比源",
                "https://connect.rom.miui.com/generate_204",
                "https://dldir1.qq.com/weixin/Windows/WeChatSetup.exe",
                "https://speed.cloudflare.com/__up");

        public final String label;
        public final String pingUrl;
        public final String downloadUrl;
        public final String uploadUrl;

        SourcePreset(String label, String pingUrl, String downloadUrl, String uploadUrl) {
            this.label = label;
            this.pingUrl = pingUrl;
            this.downloadUrl = downloadUrl;
            this.uploadUrl = uploadUrl;
        }
    }

    public enum RouteChannel {
        FOLLOW_CURRENT("跟随当前模式"),
        FORCE_PROXY("强制走代理隧道"),
        FORCE_DIRECT("强制物理网卡直连");

        public final String label;
        RouteChannel(String label) { this.label = label; }
    }

    public static final class Summary {
        public final double pingMs;
        public final double jitterMs;
        public final double downloadMbps;
        public final double uploadMbps;
        public final long totalBytesUsed;
        public final boolean hitBudgetCap;
        public final boolean cancelled;
        public final String note;

        Summary(double pingMs, double jitterMs, double downloadMbps, double uploadMbps,
                long totalBytesUsed, boolean hitBudgetCap, boolean cancelled, String note) {
            this.pingMs = pingMs;
            this.jitterMs = jitterMs;
            this.downloadMbps = downloadMbps;
            this.uploadMbps = uploadMbps;
            this.totalBytesUsed = totalBytesUsed;
            this.hitBudgetCap = hitBudgetCap;
            this.cancelled = cancelled;
            this.note = note;
        }
    }

    public interface Listener {
        void onPhaseUpdate(String phaseLabel, double liveMbps, boolean isUpload, boolean appendSample,
                           double pingMs, double jitterMs, long bytesUsed, long budgetBytes);
        void onFinished(Summary summary);
        void onError(String message);
    }

    private static final long DOWNLOAD_WINDOW_MS = 7500L;
    private static final long UPLOAD_WINDOW_MS = 5500L;
    private static final int DOWNLOAD_STREAMS = 3;
    private static final int UPLOAD_STREAMS = 2;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService runner = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "proxy-speedtest-main");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicInteger GLOBAL_ACTIVE_COUNT = new AtomicInteger(0);

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final Set<HttpURLConnection> openConnections = ConcurrentHashMap.newKeySet();

    public SpeedTestEngine(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /** 供后台静默规则同步避让：当前是否有任何带宽测速任务正在执行。 */
    public static boolean isTestingAny() {
        return GLOBAL_ACTIVE_COUNT.get() > 0;
    }

    public boolean isRunning() {
        return running.get();
    }

    /** 毫秒级立即中止测速并强制断开全部 HTTP 套接字 */
    public void stop() {
        cancelled.set(true);
        for (HttpURLConnection conn : openConnections) {
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
        openConnections.clear();
    }

    public void release() {
        stop();
        runner.shutdownNow();
    }

    /** 启动完整四阶段测速 */
    public void start(SourcePreset preset, RouteChannel channel, int budgetMb, Listener listener) {
        if (!running.compareAndSet(false, true)) return;
        cancelled.set(false);
        GLOBAL_ACTIVE_COUNT.incrementAndGet();
        final long budgetBytes = Math.max(5L, budgetMb) * 1024L * 1024L;

        try {
            runner.execute(() -> {
                AtomicLong totalBytes = new AtomicLong(0L);
                AtomicBoolean hitCap = new AtomicBoolean(false);
                double pingMs = -1;
                double jitterMs = -1;
                double downMbps = 0;
                double upMbps = 0;
                String note = "";

                try {
                    if (channel == RouteChannel.FORCE_PROXY
                            && ProxyState.get().getStatus() != ProxyState.Status.CONNECTED) {
                        throw new IOException("当前代理未连接，无法使用「强制走代理隧道」通道，请先启动代理或切换通道");
                    }
                    Network directNet = (channel == RouteChannel.FORCE_DIRECT)
                            ? ProxyNodeTester.findPhysicalDirectNetwork(appContext) : null;

                    // 阶段 1：Ping & RFC 3550 Jitter（5 次首字节握手采样）
                    emit(listener, "探测延迟与抖动…", 0, false, false, -1, -1, 0, budgetBytes);
                    double[] pj = measurePingAndJitter(preset.pingUrl, channel, directNet);
                    pingMs = pj[0];
                    jitterMs = pj[1];
                    if (cancelled.get()) {
                        finish(listener, new Summary(pingMs, jitterMs, 0, 0, totalBytes.get(), false, true, "已手动停止"));
                        return;
                    }
                    emit(listener, "测试下行带宽…", 0, false, false, pingMs, jitterMs, totalBytes.get(), budgetBytes);

                    // 阶段 2：多流并发下行带宽测速（下行预算占总预算的 75%，为上行预留额度）
                    long downCapBytes = (long) (budgetBytes * 0.75);
                    downMbps = measureDownload(preset.downloadUrl, channel, directNet,
                            totalBytes, downCapBytes, budgetBytes, hitCap, pingMs, jitterMs, listener);
                    if (cancelled.get()) {
                        finish(listener, new Summary(pingMs, jitterMs, downMbps, 0, totalBytes.get(), hitCap.get(), true, "已手动停止"));
                        return;
                    }

                    // 阶段 3：流式分块上行带宽测速（ChunkedStreamingMode 零大内存缓冲）
                    if (totalBytes.get() < budgetBytes - 512 * 1024) {
                        emit(listener, "测试上行带宽…", 0, true, false, pingMs, jitterMs, totalBytes.get(), budgetBytes);
                        upMbps = measureUpload(preset.uploadUrl, channel, directNet,
                                totalBytes, budgetBytes, hitCap, pingMs, jitterMs, listener);
                    } else {
                        note = "已触达流量省流上限，跳过上行阶段";
                    }

                    if (hitCap.get() && note.isEmpty()) {
                        note = "已触发 " + budgetMb + " MB 省流保护上限并自动停止";
                    } else if (note.isEmpty()) {
                        note = preset.label + " · " + channel.label;
                    }

                    finish(listener, new Summary(pingMs, jitterMs, downMbps, upMbps,
                            totalBytes.get(), hitCap.get(), cancelled.get(), note));
                } catch (Throwable ex) {
                    if (cancelled.get()) {
                        finish(listener, new Summary(pingMs, jitterMs, downMbps, upMbps,
                                totalBytes.get(), hitCap.get(), true, "已手动停止"));
                    } else {
                        final String errMsg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                        main.post(() -> {
                            if (listener != null) listener.onError("测速中断：" + errMsg);
                        });
                    }
                } finally {
                    stop();
                    running.set(false);
                    GLOBAL_ACTIVE_COUNT.decrementAndGet();
                }
            });
        } catch (RuntimeException rejected) {
            running.set(false);
            GLOBAL_ACTIVE_COUNT.decrementAndGet();
            if (listener != null) {
                main.post(() -> listener.onError("测速引擎已关闭"));
            }
        }
    }

    private double[] measurePingAndJitter(String urlStr, RouteChannel channel, Network directNet) {
        List<Double> samples = new ArrayList<>();
        for (int i = 0; i < 5 && !cancelled.get(); i++) {
            HttpURLConnection conn = null;
            try {
                long t0 = SystemClock.elapsedRealtimeNanos();
                conn = openConnection(urlStr, channel, directNet, 3500, 3500);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                long elapsedNanos = SystemClock.elapsedRealtimeNanos() - t0;
                if (code >= 200 && code < 400) {
                    samples.add(elapsedNanos / 1_000_000.0);
                }
            } catch (Exception ignored) {
            } finally {
                closeQuietly(conn);
            }
        }
        if (samples.isEmpty()) return new double[]{-1, -1};
        // 丢弃首个冷连接握手（若有多于 2 个样本），使延迟更接近稳定往返 RTT
        List<Double> effective = samples.size() > 2 ? samples.subList(1, samples.size()) : samples;
        double sum = 0;
        for (double v : effective) sum += v;
        double avg = sum / effective.size();
        double jitter = 0;
        if (effective.size() >= 2) {
            double diffSum = 0;
            for (int i = 1; i < effective.size(); i++) {
                diffSum += Math.abs(effective.get(i) - effective.get(i - 1));
            }
            jitter = diffSum / (effective.size() - 1);
        }
        return new double[]{avg, jitter};
    }

    private double measureDownload(String urlStr, RouteChannel channel, Network directNet,
                                   AtomicLong totalBytes, long stageBudgetBytes, long totalBudgetBytes,
                                   AtomicBoolean hitCap, double pingMs, double jitterMs, Listener listener) {
        AtomicLong stageBytes = new AtomicLong(0L);
        long startMs = SystemClock.elapsedRealtime();
        long endDeadline = startMs + DOWNLOAD_WINDOW_MS;
        ExecutorService pool = Executors.newFixedThreadPool(DOWNLOAD_STREAMS);
        List<Future<?>> tasks = new ArrayList<>();

        for (int i = 0; i < DOWNLOAD_STREAMS; i++) {
            tasks.add(pool.submit(() -> {
                byte[] buf = new byte[8192];
                while (!cancelled.get() && SystemClock.elapsedRealtime() < endDeadline) {
                    if (totalBytes.get() >= stageBudgetBytes) {
                        hitCap.set(true);
                        break;
                    }
                    HttpURLConnection conn = null;
                    try {
                        conn = openConnection(urlStr, channel, directNet, 5000, 5000);
                        conn.setRequestMethod("GET");
                        conn.setRequestProperty("Cache-Control", "no-cache");
                        int code = conn.getResponseCode();
                        if (code < 200 || code >= 300) break;
                        try (InputStream in = conn.getInputStream()) {
                            int n;
                            while (!cancelled.get() && SystemClock.elapsedRealtime() < endDeadline
                                    && (n = in.read(buf)) != -1) {
                                stageBytes.addAndGet(n);
                                long used = totalBytes.addAndGet(n);
                                if (used >= stageBudgetBytes) {
                                    hitCap.set(true);
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignored) {
                        break;
                    } finally {
                        closeQuietly(conn);
                    }
                }
            }));
        }

        // 每 160ms 采样一次窗口瞬时吞吐量驱动仪表盘与实时波形
        long prevBytes = 0L;
        long prevMs = startMs;
        while (!cancelled.get() && SystemClock.elapsedRealtime() < endDeadline && !allDone(tasks)) {
            if (totalBytes.get() >= stageBudgetBytes) {
                hitCap.set(true);
                disconnectAll();
                break;
            }
            SystemClock.sleep(160);
            long now = SystemClock.elapsedRealtime();
            long curBytes = stageBytes.get();
            long dt = Math.max(1L, now - prevMs);
            double instantMbps = (curBytes - prevBytes) * 8.0 / (dt * 1000.0);
            prevBytes = curBytes;
            prevMs = now;
            emit(listener, "测试下行带宽…", instantMbps, false, true, pingMs, jitterMs, totalBytes.get(), totalBudgetBytes);
        }

        disconnectAll();
        pool.shutdownNow();
        long elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startMs);
        return stageBytes.get() * 8.0 / (elapsedMs * 1000.0);
    }

    private double measureUpload(String urlStr, RouteChannel channel, Network directNet,
                                 AtomicLong totalBytes, long totalBudgetBytes,
                                 AtomicBoolean hitCap, double pingMs, double jitterMs, Listener listener) {
        AtomicLong stageBytes = new AtomicLong(0L);
        long startMs = SystemClock.elapsedRealtime();
        long endDeadline = startMs + UPLOAD_WINDOW_MS;
        ExecutorService pool = Executors.newFixedThreadPool(UPLOAD_STREAMS);
        List<Future<?>> tasks = new ArrayList<>();
        final byte[] payloadChunk = new byte[8192];
        for (int i = 0; i < payloadChunk.length; i++) payloadChunk[i] = (byte) (i & 0x7F);

        for (int i = 0; i < UPLOAD_STREAMS; i++) {
            tasks.add(pool.submit(() -> {
                while (!cancelled.get() && SystemClock.elapsedRealtime() < endDeadline) {
                    if (totalBytes.get() >= totalBudgetBytes) {
                        hitCap.set(true);
                        break;
                    }
                    HttpURLConnection conn = null;
                    try {
                        conn = openConnection(urlStr, channel, directNet, 5000, 5000);
                        conn.setRequestMethod("POST");
                        conn.setDoOutput(true);
                        conn.setRequestProperty("Content-Type", "application/octet-stream");
                        conn.setChunkedStreamingMode(8192);
                        long perReqLimit = Math.min(4L * 1024 * 1024, Math.max(64 * 1024, totalBudgetBytes - totalBytes.get()));
                        long writtenThisReq = 0L;
                        try (OutputStream out = conn.getOutputStream()) {
                            while (!cancelled.get()
                                    && SystemClock.elapsedRealtime() < endDeadline
                                    && writtenThisReq < perReqLimit) {
                                if (totalBytes.get() >= totalBudgetBytes) {
                                    hitCap.set(true);
                                    break;
                                }
                                out.write(payloadChunk);
                                writtenThisReq += payloadChunk.length;
                                stageBytes.addAndGet(payloadChunk.length);
                                totalBytes.addAndGet(payloadChunk.length);
                            }
                            out.flush();
                        }
                        try { conn.getResponseCode(); } catch (Exception ignored) {}
                    } catch (Exception ignored) {
                        break;
                    } finally {
                        closeQuietly(conn);
                    }
                }
            }));
        }

        long prevBytes = 0L;
        long prevMs = startMs;
        while (!cancelled.get() && SystemClock.elapsedRealtime() < endDeadline && !allDone(tasks)) {
            if (totalBytes.get() >= totalBudgetBytes) {
                hitCap.set(true);
                disconnectAll();
                break;
            }
            SystemClock.sleep(160);
            long now = SystemClock.elapsedRealtime();
            long curBytes = stageBytes.get();
            long dt = Math.max(1L, now - prevMs);
            double instantMbps = (curBytes - prevBytes) * 8.0 / (dt * 1000.0);
            prevBytes = curBytes;
            prevMs = now;
            emit(listener, "测试上行带宽…", instantMbps, true, true, pingMs, jitterMs, totalBytes.get(), totalBudgetBytes);
        }

        disconnectAll();
        pool.shutdownNow();
        long elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startMs);
        return stageBytes.get() * 8.0 / (elapsedMs * 1000.0);
    }

    private HttpURLConnection openConnection(String urlStr, RouteChannel channel, Network directNet,
                                             int connectMs, int readMs) throws IOException {
        URL url = new URL(urlStr);
        HttpURLConnection conn;
        if (channel == RouteChannel.FORCE_PROXY) {
            Proxy localProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 2080));
            conn = (HttpURLConnection) url.openConnection(localProxy);
        } else if (channel == RouteChannel.FORCE_DIRECT) {
            conn = (HttpURLConnection) (directNet != null
                    ? directNet.openConnection(url, Proxy.NO_PROXY)
                    : url.openConnection(Proxy.NO_PROXY));
        } else {
            boolean connected = ProxyState.get().getStatus() == ProxyState.Status.CONNECTED;
            Proxy proxy = connected
                    ? new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 2080))
                    : Proxy.NO_PROXY;
            conn = (HttpURLConnection) url.openConnection(proxy);
        }
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setUseCaches(false);
        conn.setRequestProperty("User-Agent", "PocketKit-SpeedTest/1.0");
        openConnections.add(conn);
        return conn;
    }

    private void closeQuietly(HttpURLConnection conn) {
        if (conn != null) {
            openConnections.remove(conn);
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private void disconnectAll() {
        for (HttpURLConnection conn : openConnections) {
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
        openConnections.clear();
    }

    private static boolean allDone(List<Future<?>> list) {
        for (Future<?> f : list) {
            if (!f.isDone()) return false;
        }
        return true;
    }

    private void emit(Listener listener, String phase, double mbps, boolean isUpload, boolean appendSample,
                      double pingMs, double jitterMs, long used, long budget) {
        if (listener == null) return;
        main.post(() -> listener.onPhaseUpdate(phase, mbps, isUpload, appendSample, pingMs, jitterMs, used, budget));
    }

    private void finish(Listener listener, Summary summary) {
        if (listener == null) return;
        main.post(() -> listener.onFinished(summary));
    }
}
