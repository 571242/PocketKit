package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 代理网络双路出口对比、常用站点连通矩阵与双路 DNS 实测诊断引擎。
 * 严格遵守 0.9.5 隐私铁律：仅在用户于「分流与诊断」页主动点击检测时发起请求，绝不后台静默探测。
 */
public final class ProxyDiagnostics {

    public static final class ExitInfo {
        public final String label;
        public final String ip;
        public final String location;
        public final int latencyMs;
        public final boolean reachable;

        ExitInfo(String label, String ip, String location, int latencyMs, boolean reachable) {
            this.label = label;
            this.ip = ip;
            this.location = location;
            this.latencyMs = latencyMs;
            this.reachable = reachable;
        }
    }

    public static final class DualExitResult {
        public final ExitInfo direct;
        public final ExitInfo proxy;

        DualExitResult(ExitInfo direct, ExitInfo proxy) {
            this.direct = direct;
            this.proxy = proxy;
        }
    }

    public static final class SiteProbeResult {
        public final String name;
        public final String host;
        public final String expectedRoute;
        public final int statusCode;
        public final int latencyMs;
        public final boolean ok;

        SiteProbeResult(String name, String host, String expectedRoute, int statusCode, int latencyMs, boolean ok) {
            this.name = name;
            this.host = host;
            this.expectedRoute = expectedRoute;
            this.statusCode = statusCode;
            this.latencyMs = latencyMs;
            this.ok = ok;
        }
    }

    public static final class DnsResolveResult {
        public final String directDnsIp;
        public final int directDnsMs;
        public final String systemDnsIp;
        public final int systemDnsMs;

        DnsResolveResult(String directDnsIp, int directDnsMs, String systemDnsIp, int systemDnsMs) {
            this.directDnsIp = directDnsIp;
            this.directDnsMs = directDnsMs;
            this.systemDnsIp = systemDnsIp;
            this.systemDnsMs = systemDnsMs;
        }
    }

    public interface Callback<T> {
        void onResult(T result);
    }

    interface ProbeBackend {
        ExitInfo queryDirectExit();
        ExitInfo queryProxyExit();
        boolean isVpnConnected();
        SiteProbeResult probeSite(String name, String host, String urlStr, String expectedRoute, boolean useLocalMixedProxy);
    }

    static final String[][] SITE_MATRIX = {
            {"Google", "www.google.com", "https://www.google.com/generate_204"},
            {"GitHub", "github.com", "https://github.com/robots.txt"},
            {"Cloudflare", "www.cloudflare.com", "https://www.cloudflare.com/cdn-cgi/trace"},
            {"ChatGPT Trace", "chatgpt.com", "https://chatgpt.com/cdn-cgi/trace"},
            {"哔哩哔哩", "www.bilibili.com", "https://www.bilibili.com/favicon.ico"},
            {"百度", "www.baidu.com", "https://www.baidu.com/favicon.ico"}
    };

    private final Context appContext;
    private final Executor callbackExecutor;
    private final ExecutorService pool;
    private final ProbeBackend backend;
    private final Set<HttpURLConnection> activeConnections = ConcurrentHashMap.newKeySet();
    private final Set<DatagramSocket> activeDatagramSockets = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean released = new AtomicBoolean(false);

    public ProxyDiagnostics(Context context) {
        this.appContext = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        this.callbackExecutor = main::post;
        this.pool = createDefaultPool();
        this.backend = new ProbeBackend() {
            @Override
            public ExitInfo queryDirectExit() {
                Network physicalNet = ProxyNodeTester.findPhysicalDirectNetwork(appContext);
                return ProxyDiagnostics.this.queryDirectExit(physicalNet);
            }

            @Override
            public ExitInfo queryProxyExit() {
                return ProxyDiagnostics.this.queryProxyExit();
            }

            @Override
            public boolean isVpnConnected() {
                return ProxyState.get().getStatus() == ProxyState.Status.CONNECTED;
            }

            @Override
            public SiteProbeResult probeSite(String name, String host, String urlStr,
                                             String expectedRoute, boolean useLocalMixedProxy) {
                return ProxyDiagnostics.this.probeSingleSite(name, host, urlStr, expectedRoute, useLocalMixedProxy);
            }
        };
    }

    ProxyDiagnostics(ExecutorService pool, Executor callbackExecutor, ProbeBackend backend) {
        this.appContext = null;
        this.pool = pool;
        this.callbackExecutor = callbackExecutor;
        this.backend = backend;
    }

    private static ExecutorService createDefaultPool() {
        return Executors.newFixedThreadPool(6, r -> {
            Thread t = new Thread(r, "proxy-diag");
            t.setDaemon(true);
            return t;
        });
    }

    public void release() {
        released.set(true);
        for (HttpURLConnection conn : activeConnections) {
            activeConnections.remove(conn);
            try {
                conn.disconnect();
            } catch (Exception ignored) {}
        }
        for (DatagramSocket socket : activeDatagramSockets) {
            activeDatagramSockets.remove(socket);
            try {
                socket.close();
            } catch (Exception ignored) {}
        }
        pool.shutdownNow();
    }

    boolean isReleased() {
        return released.get();
    }

    int activeConnectionCount() {
        return activeConnections.size();
    }

    int activeDatagramSocketCount() {
        return activeDatagramSockets.size();
    }

    void trackDatagramSocket(DatagramSocket socket) throws IOException {
        if (socket == null) return;
        if (released.get()) {
            try {
                socket.close();
            } catch (Exception ignored) {}
            throw new IOException("ProxyDiagnostics released");
        }
        activeDatagramSockets.add(socket);
        if (released.get()) {
            activeDatagramSockets.remove(socket);
            try {
                socket.close();
            } catch (Exception ignored) {}
            throw new IOException("ProxyDiagnostics released");
        }
    }

    void untrackDatagramSocket(DatagramSocket socket) {
        if (socket == null) return;
        activeDatagramSockets.remove(socket);
        try {
            socket.close();
        } catch (Exception ignored) {}
    }

    void trackConnection(HttpURLConnection conn) throws IOException {
        if (conn == null) return;
        if (released.get()) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {}
            throw new IOException("ProxyDiagnostics released");
        }
        activeConnections.add(conn);
        if (released.get()) {
            activeConnections.remove(conn);
            try {
                conn.disconnect();
            } catch (Exception ignored) {}
            throw new IOException("ProxyDiagnostics released");
        }
    }

    void untrackConnection(HttpURLConnection conn) {
        if (conn == null) return;
        activeConnections.remove(conn);
        try {
            conn.disconnect();
        } catch (Exception ignored) {}
    }

    private <T> void postResult(Callback<T> callback, T result) {
        if (callback == null || released.get()) return;
        try {
            callbackExecutor.execute(() -> {
                if (!released.get()) {
                    callback.onResult(result);
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    private static int elapsedMsSince(long startNs) {
        return (int) Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
    }

    /** 并发探测「国内物理直连出口」与「代理隧道落地出口」 */
    public void probeDualExits(Callback<DualExitResult> callback) {
        if (released.get()) return;
        try {
            CompletableFuture<ExitInfo> fDirect = CompletableFuture.supplyAsync(() -> {
                if (released.get()) {
                    return new ExitInfo("物理网卡直连", "探测失败", "", -1, false);
                }
                try {
                    ExitInfo info = backend.queryDirectExit();
                    return info != null ? info : new ExitInfo("物理网卡直连", "探测失败", "", -1, false);
                } catch (Throwable ignored) {
                    return new ExitInfo("物理网卡直连", "探测失败", "", -1, false);
                }
            }, pool);
            CompletableFuture<ExitInfo> fProxy = CompletableFuture.supplyAsync(() -> {
                if (released.get()) {
                    return new ExitInfo("代理隧道出口", "未连接或超时", "", -1, false);
                }
                try {
                    ExitInfo info = backend.queryProxyExit();
                    return info != null ? info : new ExitInfo("代理隧道出口", "未连接或超时", "", -1, false);
                } catch (Throwable ignored) {
                    return new ExitInfo("代理隧道出口", "未连接或超时", "", -1, false);
                }
            }, pool);
            fDirect.thenCombine(fProxy, DualExitResult::new)
                    .thenAccept(res -> postResult(callback, res));
        } catch (RejectedExecutionException ignored) {}
    }

    /** 并发探测 6 大国内外代表站点的分流握手状态与耗时 */
    public void probeSiteMatrix(ProxyRules rules, ProxyState.Mode mode, Callback<List<SiteProbeResult>> callback) {
        if (released.get()) return;
        boolean vpnUp = backend.isVpnConnected();
        String modeCoreValue = mode != null ? mode.coreValue : ProxyState.Mode.RULE.coreValue;
        @SuppressWarnings("unchecked")
        CompletableFuture<SiteProbeResult>[] futures = new CompletableFuture[SITE_MATRIX.length];
        try {
            for (int i = 0; i < SITE_MATRIX.length; i++) {
                final String[] site = SITE_MATRIX[i];
                futures[i] = CompletableFuture.supplyAsync(() -> {
                    String expected = "直连";
                    try {
                        ProxyRules.Decision dec = ProxyRules.simulate(rules, site[1], modeCoreValue);
                        expected = dec.outboundLabel();
                    } catch (Exception ignored) {}
                    if (released.get()) {
                        return new SiteProbeResult(site[0], site[1], expected, -1, -1, false);
                    }
                    try {
                        SiteProbeResult result = backend.probeSite(site[0], site[1], site[2], expected, vpnUp);
                        return result != null
                                ? result
                                : new SiteProbeResult(site[0], site[1], expected, -1, -1, false);
                    } catch (Throwable ignored) {
                        return new SiteProbeResult(site[0], site[1], expected, -1, -1, false);
                    }
                }, pool);
            }
            CompletableFuture.allOf(futures).thenRun(() -> {
                if (released.get()) return;
                List<SiteProbeResult> list = new ArrayList<>(futures.length);
                for (CompletableFuture<SiteProbeResult> f : futures) {
                    list.add(f.join());
                }
                postResult(callback, list);
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /** 实测国内直连 DNS (223.5.5.5 UDP，VPN 开启时强绑物理网卡绕过 TUN) 与当前系统解析结果，配合 ProxyRules.simulate 完成精确 IP 网段命中判定 */
    public void resolveDomainForSimulation(String domain, Callback<DnsResolveResult> callback) {
        if (released.get()) return;
        try {
            pool.execute(() -> {
                if (released.get()) return;
                Network physicalNet = appContext != null
                        ? ProxyNodeTester.findPhysicalDirectNetwork(appContext)
                        : null;
                long t0 = System.nanoTime();
                String directIp = queryTrackedUdpDnsA("223.5.5.5", 53, domain, 2000, physicalNet);
                if (released.get()) return;
                int directMs = elapsedMsSince(t0);

                long t1 = System.nanoTime();
                String sysIp = "";
                try {
                    InetAddress addr = InetAddress.getByName(domain);
                    if (addr != null) sysIp = addr.getHostAddress();
                } catch (Exception ignored) {}
                int sysMs = elapsedMsSince(t1);

                DnsResolveResult res = new DnsResolveResult(directIp, directMs, sysIp, sysMs);
                postResult(callback, res);
            });
        } catch (RejectedExecutionException ignored) {}
    }

    private ExitInfo queryDirectExit(Network physicalNet) {
        long t0 = System.nanoTime();
        try {
            String raw = httpGet("https://myip.ipip.net/json", physicalNet, false);
            int ms = elapsedMsSince(t0);
            JSONObject root = new JSONObject(raw);
            JSONObject data = root.optJSONObject("data");
            if (data != null) {
                String ip = data.optString("ip", "");
                org.json.JSONArray loc = data.optJSONArray("location");
                StringBuilder place = new StringBuilder();
                if (loc != null) {
                    for (int i = 0; i < loc.length(); i++) {
                        String seg = loc.optString(i, "").trim();
                        if (!seg.isEmpty()) {
                            if (place.length() > 0) place.append(' ');
                            place.append(seg);
                        }
                    }
                }
                if (!ip.isEmpty()) return new ExitInfo("国内直连出口", ip, place.toString(), ms, true);
            }
        } catch (Exception ignored) {}

        // 备用直连接口
        t0 = System.nanoTime();
        try {
            String trace = httpGet("https://cloudflare.com/cdn-cgi/trace", physicalNet, false);
            int ms = elapsedMsSince(t0);
            return parseCloudflareTrace("物理直连出口", trace, ms);
        } catch (Exception ignored) {
            return new ExitInfo("物理直连出口", "探测超时", "请检查本机网络", -1, false);
        }
    }

    private ExitInfo queryProxyExit() {
        if (ProxyState.get().getStatus() != ProxyState.Status.CONNECTED) {
            return new ExitInfo("代理隧道出口", "代理未开启", "开启代理后可对比落地出口", -1, false);
        }
        long t0 = System.nanoTime();
        try {
            String raw = httpGet("https://api.ip.sb/geoip", null, true);
            int ms = elapsedMsSince(t0);
            JSONObject json = new JSONObject(raw);
            String ip = json.optString("ip", "");
            String place = (json.optString("country", "") + " " + json.optString("city", "")
                    + (json.has("asn_organization") ? " · " + json.optString("asn_organization", "") : "")).trim();
            if (!ip.isEmpty()) return new ExitInfo("代理隧道出口", ip, place, ms, true);
        } catch (Exception ignored) {}

        t0 = System.nanoTime();
        try {
            String trace = httpGet("https://cloudflare.com/cdn-cgi/trace", null, true);
            int ms = elapsedMsSince(t0);
            return parseCloudflareTrace("代理隧道出口", trace, ms);
        } catch (Exception ignored) {
            return new ExitInfo("代理隧道出口", "探测超时", "节点落地不可达或超时", -1, false);
        }
    }

    private static ExitInfo parseCloudflareTrace(String label, String trace, int ms) {
        String ip = "";
        String loc = "";
        for (String line : trace.split("\n")) {
            if (line.startsWith("ip=")) ip = line.substring(3).trim();
            else if (line.startsWith("loc=")) loc = line.substring(4).trim();
        }
        if (ip.isEmpty()) return new ExitInfo(label, "解析失败", "", ms, false);
        return new ExitInfo(label, ip, loc, ms, true);
    }

    SiteProbeResult probeSingleSite(String name, String host, String urlStr,
                                    String expectedRoute, boolean useLocalMixedProxy) {
        HttpURLConnection conn = null;
        long t0 = System.nanoTime();
        try {
            if (released.get()) {
                return new SiteProbeResult(name, host, expectedRoute, -1, -1, false);
            }
            Proxy proxy = useLocalMixedProxy
                    ? new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 2080))
                    : Proxy.NO_PROXY;
            conn = (HttpURLConnection) new URL(urlStr).openConnection(proxy);
            trackConnection(conn);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "PocketKit-Diag/1.0");
            int code = conn.getResponseCode();
            int ms = elapsedMsSince(t0);
            boolean ok = code >= 200 && code < 400;
            return new SiteProbeResult(name, host, expectedRoute, code, ms, ok);
        } catch (Exception ignored) {
            return new SiteProbeResult(name, host, expectedRoute, -1, -1, false);
        } finally {
            untrackConnection(conn);
        }
    }

    String httpGet(String urlStr, Network physicalNet, boolean viaLocalProxy) throws IOException {
        HttpURLConnection conn = null;
        try {
            if (released.get()) {
                throw new IOException("ProxyDiagnostics released");
            }
            URL url = new URL(urlStr);
            if (viaLocalProxy) {
                conn = (HttpURLConnection) url.openConnection(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 2080)));
            } else if (physicalNet != null) {
                conn = (HttpURLConnection) physicalNet.openConnection(url, Proxy.NO_PROXY);
            } else {
                conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            }
            trackConnection(conn);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setRequestProperty("User-Agent", "PocketKit-Diag/1.0");
            if (conn.getResponseCode() != 200) throw new IOException("HTTP " + conn.getResponseCode());
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > 16384) break;
                }
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            untrackConnection(conn);
        }
    }

    /** 纯 Java 发送标准 DNS UDP A 记录查询报文并解析首个 IPv4 地址 */
    public static String queryUdpDnsA(String dnsServerIp, String domain, int timeoutMs) {
        return queryUdpDnsA(dnsServerIp, 53, domain, timeoutMs, null);
    }

    /** 发送标准 DNS UDP A 记录查询报文；传入 {@code physicalNet} 时强绑底层物理网卡绕过 TUN 劫持。 */
    public static String queryUdpDnsA(String dnsServerIp, String domain, int timeoutMs, Network physicalNet) {
        return queryUdpDnsA(dnsServerIp, 53, domain, timeoutMs, physicalNet);
    }

    String queryTrackedUdpDnsA(String dnsServerIp, int port, String domain, int timeoutMs, Network physicalNet) {
        return queryUdpDnsA(dnsServerIp, port, domain, timeoutMs, physicalNet, this);
    }

    static String queryUdpDnsA(String dnsServerIp, int port, String domain, int timeoutMs, Network physicalNet) {
        return queryUdpDnsA(dnsServerIp, port, domain, timeoutMs, physicalNet, null);
    }

    private static String queryUdpDnsA(String dnsServerIp, int port, String domain, int timeoutMs,
                                       Network physicalNet, ProxyDiagnostics tracker) {
        if (domain == null || domain.trim().isEmpty()) return "";
        if (tracker != null && tracker.isReleased()) return "";
        int txId = ThreadLocalRandom.current().nextInt(0x10000);
        int txHi = (txId >>> 8) & 0xFF;
        int txLo = txId & 0xFF;
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            if (tracker != null) {
                tracker.trackDatagramSocket(socket);
            }
            int effectiveTimeoutMs = Math.max(1, timeoutMs);
            socket.setSoTimeout(effectiveTimeoutMs);
            if (physicalNet != null) {
                try {
                    physicalNet.bindSocket(socket);
                } catch (Exception ignored) { }
            }
            ByteArrayOutputStream q = new ByteArrayOutputStream();
            q.write(txHi); q.write(txLo); // Random 16-bit Transaction ID
            q.write(0x01); q.write(0x00); // Standard query, RD=1
            q.write(0x00); q.write(0x01); // QDCOUNT=1
            q.write(0x00); q.write(0x00); // ANCOUNT=0
            q.write(0x00); q.write(0x00); // NSCOUNT=0
            q.write(0x00); q.write(0x00); // ARCOUNT=0
            for (String label : domain.trim().split("\\.")) {
                byte[] lb = label.getBytes(StandardCharsets.UTF_8);
                if (lb.length == 0 || lb.length > 63) continue;
                q.write(lb.length);
                q.write(lb);
            }
            q.write(0x00);
            q.write(0x00); q.write(0x01); // QTYPE=A
            q.write(0x00); q.write(0x01); // QCLASS=IN
            byte[] req = q.toByteArray();
            socket.send(new DatagramPacket(req, req.length, InetAddress.getByName(dnsServerIp), port));

            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMs);
            byte[] resp = new byte[512];
            while (true) {
                if (tracker != null && tracker.isReleased()) return "";
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0) return "";
                long remainingMs = (remainingNs + 999_999L) / 1_000_000L;
                socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, remainingMs));
                DatagramPacket pkt = new DatagramPacket(resp, resp.length);
                socket.receive(pkt);
                int len = pkt.getLength();
                if (len < 12) continue;
                if ((resp[0] & 0xFF) != txHi || (resp[1] & 0xFF) != txLo) continue;
                if ((resp[2] & 0x80) == 0) continue; // QR bit must be set for response
                int anCount = ((resp[6] & 0xFF) << 8) | (resp[7] & 0xFF);
                if (anCount <= 0) return "";
                int pos = skipDnsName(resp, 12, len);
                if (pos + 4 > len) return "";
                pos += 4; // 跳过 QTYPE(2) + QCLASS(2)
                for (int i = 0; i < anCount && pos + 12 <= len; i++) {
                    pos = skipDnsName(resp, pos, len);
                    if (pos + 10 > len) break;
                    int type = ((resp[pos] & 0xFF) << 8) | (resp[pos + 1] & 0xFF);
                    int rdLen = ((resp[pos + 8] & 0xFF) << 8) | (resp[pos + 9] & 0xFF);
                    pos += 10;
                    if (type == 1 && rdLen == 4 && pos + 4 <= len) {
                        return (resp[pos] & 0xFF) + "." + (resp[pos + 1] & 0xFF) + "."
                                + (resp[pos + 2] & 0xFF) + "." + (resp[pos + 3] & 0xFF);
                    }
                    pos += rdLen;
                }
                return "";
            }
        } catch (Exception ignored) {
        } finally {
            if (tracker != null) {
                tracker.untrackDatagramSocket(socket);
            } else if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {}
            }
        }
        return "";
    }

    /** 跳过标准 DNS 报文中的标签序列或压缩指针（0xC0 开头占 2 字节即终止）。 */
    private static int skipDnsName(byte[] resp, int pos, int len) {
        while (pos < len) {
            int b = resp[pos] & 0xFF;
            if (b == 0) return pos + 1;
            if ((b & 0xC0) == 0xC0) return Math.min(len, pos + 2);
            pos += b + 1;
        }
        return len;
    }
}
