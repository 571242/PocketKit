package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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

    private static final String[][] SITE_MATRIX = {
            {"Google", "www.google.com", "https://www.google.com/generate_204"},
            {"GitHub", "github.com", "https://github.com/robots.txt"},
            {"Cloudflare", "www.cloudflare.com", "https://www.cloudflare.com/cdn-cgi/trace"},
            {"ChatGPT Trace", "chatgpt.com", "https://chatgpt.com/cdn-cgi/trace"},
            {"哔哩哔哩", "www.bilibili.com", "https://www.bilibili.com/favicon.ico"},
            {"百度", "www.baidu.com", "https://www.baidu.com/favicon.ico"}
    };

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "proxy-diag");
        t.setDaemon(true);
        return t;
    });

    public ProxyDiagnostics(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public void release() {
        pool.shutdownNow();
    }

    /** 并发探测「国内物理直连出口」与「代理隧道落地出口」 */
    public void probeDualExits(Callback<DualExitResult> callback) {
        pool.execute(() -> {
            Network physicalNet = ProxyNodeTester.findPhysicalDirectNetwork(appContext);
            Future<ExitInfo> fDirect = pool.submit(() -> queryDirectExit(physicalNet));
            Future<ExitInfo> fProxy = pool.submit(this::queryProxyExit);
            ExitInfo direct;
            ExitInfo proxy;
            try { direct = fDirect.get(); } catch (Exception e) { direct = new ExitInfo("物理网卡直连", "探测失败", "", -1, false); }
            try { proxy = fProxy.get(); } catch (Exception e) { proxy = new ExitInfo("代理隧道出口", "未连接或超时", "", -1, false); }
            DualExitResult res = new DualExitResult(direct, proxy);
            if (callback != null) main.post(() -> callback.onResult(res));
        });
    }

    /** 并发探测 6 大国内外代表站点的分流握手状态与耗时 */
    public void probeSiteMatrix(ProxyRules rules, ProxyState.Mode mode, Callback<List<SiteProbeResult>> callback) {
        pool.execute(() -> {
            boolean vpnUp = ProxyState.get().getStatus() == ProxyState.Status.CONNECTED;
            List<Future<SiteProbeResult>> futures = new ArrayList<>();
            for (String[] site : SITE_MATRIX) {
                futures.add(pool.submit(() -> {
                    String expected = "直连";
                    try {
                        ProxyRules.Decision dec = ProxyRules.simulate(rules, site[1], mode.coreValue);
                        expected = dec.outboundLabel();
                    } catch (Exception ignored) {}
                    return probeSingleSite(site[0], site[1], site[2], expected, vpnUp);
                }));
            }
            List<SiteProbeResult> list = new ArrayList<>();
            for (Future<SiteProbeResult> f : futures) {
                try { list.add(f.get()); } catch (Exception ignored) {}
            }
            if (callback != null) main.post(() -> callback.onResult(list));
        });
    }

    /** 实测国内直连 DNS (223.5.5.5 UDP，VPN 开启时强绑物理网卡绕过 TUN) 与当前系统解析结果，配合 ProxyRules.simulate 完成精确 IP 网段命中判定 */
    public void resolveDomainForSimulation(String domain, Callback<DnsResolveResult> callback) {
        pool.execute(() -> {
            Network physicalNet = ProxyNodeTester.findPhysicalDirectNetwork(appContext);
            long t0 = SystemClock.elapsedRealtime();
            String directIp = queryUdpDnsA("223.5.5.5", domain, 2000, physicalNet);
            int directMs = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);

            long t1 = SystemClock.elapsedRealtime();
            String sysIp = "";
            try {
                InetAddress addr = InetAddress.getByName(domain);
                if (addr != null) sysIp = addr.getHostAddress();
            } catch (Exception ignored) {}
            int sysMs = (int) Math.max(1L, SystemClock.elapsedRealtime() - t1);

            DnsResolveResult res = new DnsResolveResult(directIp, directMs, sysIp, sysMs);
            if (callback != null) main.post(() -> callback.onResult(res));
        });
    }

    private ExitInfo queryDirectExit(Network physicalNet) {
        long t0 = SystemClock.elapsedRealtime();
        try {
            String raw = httpGet("https://myip.ipip.net/json", physicalNet, false);
            int ms = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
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
        t0 = SystemClock.elapsedRealtime();
        try {
            String trace = httpGet("https://cloudflare.com/cdn-cgi/trace", physicalNet, false);
            int ms = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
            return parseCloudflareTrace("物理直连出口", trace, ms);
        } catch (Exception ignored) {
            return new ExitInfo("物理直连出口", "探测超时", "请检查本机网络", -1, false);
        }
    }

    private ExitInfo queryProxyExit() {
        if (ProxyState.get().getStatus() != ProxyState.Status.CONNECTED) {
            return new ExitInfo("代理隧道出口", "代理未开启", "开启代理后可对比落地出口", -1, false);
        }
        long t0 = SystemClock.elapsedRealtime();
        try {
            String raw = httpGet("https://api.ip.sb/geoip", null, true);
            int ms = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
            JSONObject json = new JSONObject(raw);
            String ip = json.optString("ip", "");
            String place = (json.optString("country", "") + " " + json.optString("city", "")
                    + (json.has("asn_organization") ? " · " + json.optString("asn_organization", "") : "")).trim();
            if (!ip.isEmpty()) return new ExitInfo("代理隧道出口", ip, place, ms, true);
        } catch (Exception ignored) {}

        t0 = SystemClock.elapsedRealtime();
        try {
            String trace = httpGet("https://cloudflare.com/cdn-cgi/trace", null, true);
            int ms = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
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

    private static SiteProbeResult probeSingleSite(String name, String host, String urlStr,
                                                   String expectedRoute, boolean useLocalMixedProxy) {
        HttpURLConnection conn = null;
        long t0 = SystemClock.elapsedRealtime();
        try {
            Proxy proxy = useLocalMixedProxy
                    ? new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 2080))
                    : Proxy.NO_PROXY;
            conn = (HttpURLConnection) new URL(urlStr).openConnection(proxy);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "PocketKit-Diag/1.0");
            int code = conn.getResponseCode();
            int ms = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
            boolean ok = code >= 200 && code < 400;
            return new SiteProbeResult(name, host, expectedRoute, code, ms, ok);
        } catch (Exception ignored) {
            return new SiteProbeResult(name, host, expectedRoute, -1, -1, false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpGet(String urlStr, Network physicalNet, boolean viaLocalProxy) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            if (viaLocalProxy) {
                conn = (HttpURLConnection) url.openConnection(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 2080)));
            } else if (physicalNet != null) {
                conn = (HttpURLConnection) physicalNet.openConnection(url, Proxy.NO_PROXY);
            } else {
                conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            }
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
            if (conn != null) conn.disconnect();
        }
    }

    /** 纯 Java 发送标准 DNS UDP A 记录查询报文并解析首个 IPv4 地址 */
    public static String queryUdpDnsA(String dnsServerIp, String domain, int timeoutMs) {
        return queryUdpDnsA(dnsServerIp, domain, timeoutMs, null);
    }

    /** 发送标准 DNS UDP A 记录查询报文；传入 {@code physicalNet} 时强绑底层物理网卡绕过 TUN 劫持。 */
    public static String queryUdpDnsA(String dnsServerIp, String domain, int timeoutMs, Network physicalNet) {
        if (domain == null || domain.trim().isEmpty()) return "";
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            if (physicalNet != null) {
                try {
                    physicalNet.bindSocket(socket);
                } catch (Exception ignored) { }
            }
            ByteArrayOutputStream q = new ByteArrayOutputStream();
            q.write(0x12); q.write(0x34); // Transaction ID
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
            socket.send(new DatagramPacket(req, req.length, InetAddress.getByName(dnsServerIp), 53));

            byte[] resp = new byte[512];
            DatagramPacket pkt = new DatagramPacket(resp, resp.length);
            socket.receive(pkt);
            int len = pkt.getLength();
            if (len < 12) return "";
            int anCount = ((resp[6] & 0xFF) << 8) | (resp[7] & 0xFF);
            if (anCount <= 0) return "";
            int pos = skipDnsName(resp, 12, len);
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
        } catch (Exception ignored) {}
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
