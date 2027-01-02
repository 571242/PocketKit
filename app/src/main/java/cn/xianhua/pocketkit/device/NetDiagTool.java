package cn.xianhua.pocketkit.device;


import cn.xianhua.pocketkit.UiLifecycle;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.os.SystemClock;
import android.widget.EditText;
import cn.xianhua.pocketkit.proxy.ProxyDiagnostics;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * N04 局域网与端口诊断仪（纯本机网络运维工具，无第三方依赖）。
 *
 * <p>包含四大模块：
 * <ol>
 *   <li>本机全网卡与路由全景（IPv4/IPv6/前缀/MTU/默认网关/DNS）；</li>
 *   <li>TCP 延迟抖动测探与多端口并发扫描；</li>
 *   <li>同网段 /24 局域网活跃主机雷达；</li>
 *   <li>多源 UDP DNS 解析对比（系统/阿里/腾讯/Cloudflare）与 HTTPS/TLS 证书有效期透视。</li>
 * </ol>
 */
public final class NetDiagTool {

    private static final int[] COMMON_PORTS = {
            21, 22, 23, 53, 80, 139, 443, 445, 554, 1080, 1883,
            2080, 3306, 3389, 5000, 5432, 5555, 6379, 7890, 8000, 8080, 8443, 9000, 9090
    };

    private static final Map<Integer, String> PORT_NAMES = new LinkedHashMap<>();
    static {
        PORT_NAMES.put(21, "FTP");
        PORT_NAMES.put(22, "SSH");
        PORT_NAMES.put(23, "Telnet");
        PORT_NAMES.put(53, "DNS");
        PORT_NAMES.put(80, "HTTP");
        PORT_NAMES.put(139, "NetBIOS");
        PORT_NAMES.put(443, "HTTPS");
        PORT_NAMES.put(445, "SMB");
        PORT_NAMES.put(554, "RTSP");
        PORT_NAMES.put(1080, "SOCKS");
        PORT_NAMES.put(1883, "MQTT");
        PORT_NAMES.put(2080, "Proxy-Mixed");
        PORT_NAMES.put(3306, "MySQL");
        PORT_NAMES.put(3389, "RDP");
        PORT_NAMES.put(5000, "Web/NAS");
        PORT_NAMES.put(5432, "PostgreSQL");
        PORT_NAMES.put(5555, "ADB");
        PORT_NAMES.put(6379, "Redis");
        PORT_NAMES.put(7890, "Proxy");
        PORT_NAMES.put(8000, "HTTP-Alt");
        PORT_NAMES.put(8080, "HTTP-Proxy");
        PORT_NAMES.put(8443, "HTTPS-Alt");
        PORT_NAMES.put(9000, "Service");
        PORT_NAMES.put(9090, "Clash-API");
    }

    private NetDiagTool() {}

    public static boolean supports(String id) { return "N04".equals(id); }

    public static String limitation(String id) {
        return "N04".equals(id)
                ? "所有探测均在用户主动点击后从本机发起；Android 普通应用无 RAW ICMP 权限，延迟与局域网雷达采用标准 TCP 握手与系统可达性探测，适合排障本机服务与局域网设备。"
                : "";
    }

    public static void build(Ui ui) {
        ui.note("一站式本机网络运维诊断：网卡拓扑、TCP Ping/端口扫描、局域网 /24 活跃设备发现、多源 UDP DNS 对比与 HTTPS 证书检查。");

        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        final ExecutorService[] activePool = {null};
        Runnable stopAll = () -> {
            cancelFlag.set(true);
            ExecutorService p = activePool[0];
            if (p != null) {
                p.shutdownNow();
                activePool[0] = null;
            }
        };
        ui.onStopAction(stopAll);
        ui.addCleanup(stopAll);

        EditText hostField = ui.field("目标主机 / 域名 / IP", "192.168.1.1 或 github.com");
        EditText portsField = ui.field("端口（单端口测延，或逗号/范围如 22,80,443,8000-8010；留空扫常用 24 端口）", "443");

        ui.button("1. 查看本机全网卡与网关 DNS 全景", () -> ui.background(() -> {
            String report = inspectLocalInterfaces(ui.activity());
            UiLifecycle.runIfAlive(ui.activity(), () -> ui.show(report));
        }));

        ui.button("2. TCP Ping 测延（5 次握手算均值与抖动）", () -> {
            String host = cleanHost(hostField.getText().toString());
            if (host.isEmpty()) {
                ui.fail(new IllegalArgumentException("请输入目标域名或 IP"));
                return;
            }
            int port = parseFirstPort(portsField.getText().toString(), 443);
            cancelFlag.set(false);
            ui.background(() -> {
                String res = runTcpPing(host, port, cancelFlag);
                UiLifecycle.runIfAlive(ui.activity(), () -> ui.show(res));
            });
        });

        ui.button("3. 并发端口扫描（自定义或常用 24 端口）", () -> {
            String host = cleanHost(hostField.getText().toString());
            if (host.isEmpty()) {
                ui.fail(new IllegalArgumentException("请输入目标主机或 IP"));
                return;
            }
            List<Integer> ports = parsePortSpec(portsField.getText().toString());
            if (ports.isEmpty()) {
                ui.fail(new IllegalArgumentException("端口格式无效，示例：22,80,443 或 8000-8020"));
                return;
            }
            if (ports.size() > 512) {
                ui.fail(new IllegalArgumentException("单次最多扫描 512 个端口，请缩小范围"));
                return;
            }
            stopAll.run();
            cancelFlag.set(false);
            ui.background(() -> {
                String res = scanPorts(host, ports, cancelFlag, activePool, ui);
                UiLifecycle.runIfAlive(ui.activity(), () -> ui.show(res));
            });
        });

        ui.button("4. 扫描当前局域网 /24 活跃设备雷达", () -> {
            stopAll.run();
            cancelFlag.set(false);
            ui.background(() -> {
                String res = scanLanSubnet(ui.activity(), cancelFlag, activePool, ui);
                UiLifecycle.runIfAlive(ui.activity(), () -> ui.show(res));
            });
        });

        ui.button("5. 多源 UDP DNS 对比（系统 / 阿里 / 腾讯 / CF）", () -> {
            String host = cleanHost(hostField.getText().toString());
            if (host.isEmpty()) {
                ui.fail(new IllegalArgumentException("请输入待解析域名，例如 github.com"));
                return;
            }
            ui.background(() -> {
                String res = compareDns(host);
                UiLifecycle.runIfAlive(ui.activity(), () -> ui.show(res));
            });
        });

        ui.button("6. HTTPS / TLS 证书与协议透视", () -> {
            String host = cleanHost(hostField.getText().toString());
            if (host.isEmpty()) {
                ui.fail(new IllegalArgumentException("请输入目标域名，例如 github.com"));
                return;
            }
            int port = parseFirstPort(portsField.getText().toString(), 443);
            ui.background(() -> {
                String res = inspectTlsCertificate(host, port);
                UiLifecycle.runIfAlive(ui.activity(), () -> ui.show(res));
            });
        });

        ui.button("停止当前扫描", () -> {
            stopAll.run();
            ui.show("已发送停止信号，扫描线程将立即中止。");
        });

        ui.show("点击上方任一诊断项目开始检测；顶部右侧「复制结果」可一键导出完整报告。");
    }

    // ---------------- 1. 网卡全景 ----------------

    private static String inspectLocalInterfaces(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("【本机活动网络拓扑】\n");
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        if (cm != null) {
            Network[] nets = cm.getAllNetworks();
            if (nets == null || nets.length == 0) {
                sb.append("（未检测到活动系统网络）\n");
            } else {
                for (Network net : nets) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    LinkProperties lp = cm.getLinkProperties(net);
                    if (caps == null || lp == null) continue;
                    List<String> kinds = new ArrayList<>();
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) kinds.add("Wi-Fi");
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) kinds.add("蜂窝");
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) kinds.add("VPN");
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) kinds.add("以太网");
                    if (kinds.isEmpty()) kinds.add("其他");
                    sb.append("\n• 接口：").append(lp.getInterfaceName() == null ? "未知" : lp.getInterfaceName())
                            .append(" [").append(String.join("/", kinds)).append("]");
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) sb.append(" · 已联网验证");
                    sb.append('\n');
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        sb.append("  地址：").append(la.toString()).append('\n');
                    }
                    for (RouteInfo r : lp.getRoutes()) {
                        if (r.isDefaultRoute() && r.getGateway() != null) {
                            sb.append("  默认网关：").append(r.getGateway().getHostAddress()).append('\n');
                        }
                    }
                    if (!lp.getDnsServers().isEmpty()) {
                        List<String> dnsList = new ArrayList<>();
                        for (InetAddress d : lp.getDnsServers()) dnsList.add(d.getHostAddress());
                        sb.append("  DNS：").append(String.join(", ", dnsList)).append('\n');
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        int mtu = lp.getMtu();
                        if (mtu > 0) sb.append("  MTU：").append(mtu).append('\n');
                    }
                }
            }
        }

        sb.append("\n【底层 UP 网卡列表】\n");
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                List<String> addrs = new ArrayList<>();
                Enumeration<InetAddress> ia = ni.getInetAddresses();
                while (ia.hasMoreElements()) {
                    InetAddress addr = ia.nextElement();
                    String ip = addr.getHostAddress();
                    if (ip != null) {
                        int pct = ip.indexOf('%');
                        addrs.add(pct > 0 ? ip.substring(0, pct) : ip);
                    }
                }
                if (addrs.isEmpty()) continue;
                sb.append("• ").append(ni.getName()).append(" (MTU ").append(ni.getMTU()).append(")：")
                        .append(String.join(" , ", addrs)).append('\n');
            }
        } catch (Exception ex) {
            sb.append("枚举失败：").append(ex.getMessage()).append('\n');
        }
        return sb.toString().trim();
    }

    // ---------------- 2. TCP Ping ----------------

    private static String runTcpPing(String host, int port, AtomicBoolean cancel) {
        StringBuilder sb = new StringBuilder();
        String resolvedIp = "";
        try {
            InetAddress addr = InetAddress.getByName(host);
            resolvedIp = addr.getHostAddress();
        } catch (Exception ex) {
            return "DNS 解析失败：" + host + "（" + ex.getMessage() + "）";
        }
        sb.append("TCP Ping ").append(host).append(" (").append(resolvedIp).append("):").append(port).append("\n\n");
        List<Double> rtts = new ArrayList<>();
        int total = 5;
        for (int i = 1; i <= total && !cancel.get(); i++) {
            long t0 = SystemClock.elapsedRealtimeNanos();
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(resolvedIp, port), 2500);
                double ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0;
                rtts.add(ms);
                sb.append(String.format(Locale.US, "第 %d 次：连通 · %.1f ms\n", i, ms));
            } catch (Exception ex) {
                sb.append(String.format(Locale.US, "第 %d 次：失败/超时（%s）\n", i, ex.getClass().getSimpleName()));
            }
            if (i < total && !cancel.get()) SystemClock.sleep(150);
        }
        if (rtts.isEmpty()) {
            sb.append("\n统计：0 / ").append(total).append(" 成功（丢包 100%）");
            return sb.toString();
        }
        double min = Double.MAX_VALUE, max = 0, sum = 0;
        for (double v : rtts) {
            if (v < min) min = v;
            if (v > max) max = v;
            sum += v;
        }
        double avg = sum / rtts.size();
        double jitter = 0;
        if (rtts.size() >= 2) {
            double diff = 0;
            for (int i = 1; i < rtts.size(); i++) diff += Math.abs(rtts.get(i) - rtts.get(i - 1));
            jitter = diff / (rtts.size() - 1);
        }
        int loss = Math.round((total - rtts.size()) * 100f / total);
        sb.append(String.format(Locale.US,
                "\n统计：成功 %d/%d（丢包 %d%%）\n最小 %.1f ms · 平均 %.1f ms · 最大 %.1f ms · 抖动 ±%.1f ms",
                rtts.size(), total, loss, min, avg, max, jitter));
        return sb.toString();
    }

    // ---------------- 3. 并发端口扫描 ----------------

    private static String scanPorts(String host, List<Integer> ports, AtomicBoolean cancel,
                                    ExecutorService[] poolHolder, Ui ui) {
        String ip;
        try {
            ip = InetAddress.getByName(host).getHostAddress();
        } catch (Exception ex) {
            return "无法解析目标主机：" + host;
        }
        UiLifecycle.runIfAlive(ui.activity(), () -> ui.show("正在并发扫描 " + host + " (" + ip + ") 的 " + ports.size() + " 个端口…"));

        ExecutorService pool = Executors.newFixedThreadPool(16);
        poolHolder[0] = pool;
        Map<Integer, Integer> openPorts = new ConcurrentSkipListMap<>();
        List<Future<?>> futures = new ArrayList<>();
        long tStart = SystemClock.elapsedRealtime();

        for (int p : ports) {
            futures.add(pool.submit(() -> {
                if (cancel.get() || Thread.currentThread().isInterrupted()) return;
                long t0 = SystemClock.elapsedRealtime();
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(ip, p), 900);
                    openPorts.put(p, (int) Math.max(1L, SystemClock.elapsedRealtime() - t0));
                } catch (Exception ignored) {}
            }));
        }
        for (Future<?> f : futures) {
            if (cancel.get()) break;
            try { f.get(); } catch (Exception ignored) {}
        }
        pool.shutdownNow();
        if (poolHolder[0] == pool) poolHolder[0] = null;

        long elapsed = SystemClock.elapsedRealtime() - tStart;
        StringBuilder sb = new StringBuilder();
        sb.append("端口扫描结果：").append(host).append(" (").append(ip).append(")\n");
        sb.append("扫描范围：").append(ports.size()).append(" 个端口 · 耗时 ").append(elapsed).append(" ms")
                .append(cancel.get() ? "（已中止）" : "").append("\n\n");
        if (openPorts.isEmpty()) {
            sb.append("未发现开放的 TCP 端口。");
        } else {
            sb.append("发现 ").append(openPorts.size()).append(" 个开放端口：\n");
            for (Map.Entry<Integer, Integer> e : openPorts.entrySet()) {
                String svc = PORT_NAMES.getOrDefault(e.getKey(), "TCP");
                sb.append(String.format(Locale.US, "  • %5d/TCP  %-12s  (%d ms)\n", e.getKey(), svc, e.getValue()));
            }
        }
        return sb.toString().trim();
    }

    // ---------------- 4. 局域网 /24 雷达 ----------------

    private static String scanLanSubnet(Context ctx, AtomicBoolean cancel, ExecutorService[] poolHolder, Ui ui) {
        String localIp = findLocalPrivateIpv4();
        if (localIp == null) {
            return "未检测到私有局域网 IPv4 地址（192.168.x.x / 10.x.x.x / 172.16-31.x.x），请连接 Wi-Fi 后重试。";
        }
        int lastDot = localIp.lastIndexOf('.');
        String prefix = localIp.substring(0, lastDot + 1);
        UiLifecycle.runIfAlive(ui.activity(), () -> ui.show("本机局域网 IP：" + localIp + "\n正在扫描网段 " + prefix + "1 ~ 254 …"));

        ExecutorService pool = Executors.newFixedThreadPool(32);
        poolHolder[0] = pool;
        Map<Integer, String> found = new ConcurrentSkipListMap<>();
        int[] probePorts = {80, 443, 22, 445, 8080, 5555};
        List<Future<?>> futures = new ArrayList<>();
        long tStart = SystemClock.elapsedRealtime();

        for (int host = 1; host <= 254; host++) {
            final int octet = host;
            final String targetIp = prefix + octet;
            futures.add(pool.submit(() -> {
                if (cancel.get() || Thread.currentThread().isInterrupted()) return;
                if (targetIp.equals(localIp)) {
                    found.put(octet, targetIp + "  [本机]");
                    return;
                }
                List<String> hits = new ArrayList<>();
                int firstMs = -1;
                for (int p : probePorts) {
                    if (cancel.get()) return;
                    long t0 = SystemClock.elapsedRealtime();
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(targetIp, p), 220);
                        if (firstMs < 0) firstMs = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
                        hits.add(String.valueOf(p));
                    } catch (Exception ignored) {}
                }
                boolean reachable = !hits.isEmpty();
                if (!reachable && !cancel.get()) {
                    try {
                        long t0 = SystemClock.elapsedRealtime();
                        if (InetAddress.getByName(targetIp).isReachable(280)) {
                            reachable = true;
                            firstMs = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
                        }
                    } catch (Exception ignored) {}
                }
                if (reachable) {
                    String name = "";
                    try {
                        String hostName = InetAddress.getByName(targetIp).getCanonicalHostName();
                        if (hostName != null && !hostName.equals(targetIp)) name = " (" + hostName + ")";
                    } catch (Exception ignored) {}
                    String portNote = hits.isEmpty() ? "ICMP/Echo" : "开放端口 " + String.join(",", hits);
                    found.put(octet, targetIp + name + " · " + firstMs + " ms · " + portNote);
                }
            }));
        }

        for (Future<?> f : futures) {
            if (cancel.get()) break;
            try { f.get(); } catch (Exception ignored) {}
        }
        pool.shutdownNow();
        if (poolHolder[0] == pool) poolHolder[0] = null;

        long elapsed = SystemClock.elapsedRealtime() - tStart;
        StringBuilder sb = new StringBuilder();
        sb.append("局域网设备扫描（").append(prefix).append("0/24）\n");
        sb.append("本机 IP：").append(localIp).append(" · 耗时 ").append(elapsed).append(" ms")
                .append(cancel.get() ? "（已中止）" : "").append("\n\n");
        sb.append("发现 ").append(found.size()).append(" 台活跃设备：\n");
        for (String line : found.values()) {
            sb.append("• ").append(line).append('\n');
        }
        return sb.toString().trim();
    }

    private static String findLocalPrivateIpv4() {
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("ccmni")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ---------------- 5. 多源 UDP DNS 对比 ----------------

    private static String compareDns(String host) {
        StringBuilder sb = new StringBuilder();
        sb.append("多源 DNS 解析对比：").append(host).append("\n\n");

        long tSys = SystemClock.elapsedRealtime();
        try {
            InetAddress[] all = InetAddress.getAllByName(host);
            long ms = Math.max(1L, SystemClock.elapsedRealtime() - tSys);
            List<String> ips = new ArrayList<>();
            for (InetAddress a : all) ips.add(a.getHostAddress());
            sb.append("• 系统默认 DNS (").append(ms).append(" ms)：\n  ").append(String.join(", ", ips)).append('\n');
        } catch (Exception ex) {
            sb.append("• 系统默认 DNS：解析失败（").append(ex.getClass().getSimpleName()).append("）\n");
        }

        String[][] servers = {
                {"阿里 DNS", "223.5.5.5"},
                {"腾讯 DNSPod", "119.29.29.29"},
                {"Cloudflare", "1.1.1.1"}
        };
        for (String[] srv : servers) {
            long t0 = SystemClock.elapsedRealtime();
            String ip = ProxyDiagnostics.queryUdpDnsA(srv[1], host, 2500);
            long ms = Math.max(1L, SystemClock.elapsedRealtime() - t0);
            sb.append("• ").append(srv[0]).append(" (").append(srv[1]).append(" · ").append(ms).append(" ms)：\n  ")
                    .append(ip.isEmpty() ? "超时或无 A 记录" : ip).append('\n');
        }
        return sb.toString().trim();
    }

    // ---------------- 6. HTTPS / TLS 证书透视 ----------------

    private static String inspectTlsCertificate(String host, int port) {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        long t0 = SystemClock.elapsedRealtime();
        try (SSLSocket socket = (SSLSocket) factory.createSocket()) {
            socket.connect(new InetSocketAddress(host, port), 4500);
            socket.setSoTimeout(4500);
            socket.startHandshake();
            long handshakeMs = Math.max(1L, SystemClock.elapsedRealtime() - t0);
            SSLSession session = socket.getSession();
            StringBuilder sb = new StringBuilder();
            sb.append("HTTPS / TLS 握手详情：").append(host).append(':').append(port).append('\n');
            sb.append("握手耗时：").append(handshakeMs).append(" ms\n");
            sb.append("协商协议：").append(session.getProtocol()).append('\n');
            sb.append("密码套件：").append(session.getCipherSuite()).append("\n\n");

            Certificate[] certs = session.getPeerCertificates();
            if (certs != null && certs.length > 0 && certs[0] instanceof X509Certificate) {
                X509Certificate x509 = (X509Certificate) certs[0];
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
                Date notBefore = x509.getNotBefore();
                Date notAfter = x509.getNotAfter();
                long daysLeft = (notAfter.getTime() - System.currentTimeMillis()) / (24L * 3600L * 1000L);
                sb.append("【站点证书】\n");
                sb.append("主体 (Subject)：").append(x509.getSubjectX500Principal().getName()).append('\n');
                sb.append("签发者 (Issuer)：").append(x509.getIssuerX500Principal().getName()).append('\n');
                sb.append("生效时间：").append(fmt.format(notBefore)).append('\n');
                sb.append("到期时间：").append(fmt.format(notAfter))
                        .append(daysLeft >= 0 ? "（剩余 " + daysLeft + " 天）" : "（已过期 " + (-daysLeft) + " 天！）").append('\n');
                sb.append("签名算法：").append(x509.getSigAlgName()).append('\n');
                Collection<List<?>> sans = x509.getSubjectAlternativeNames();
                if (sans != null && !sans.isEmpty()) {
                    List<String> names = new ArrayList<>();
                    for (List<?> item : sans) {
                        if (item.size() >= 2 && item.get(1) != null) names.add(String.valueOf(item.get(1)));
                        if (names.size() >= 12) break;
                    }
                    sb.append("SAN 覆盖域名：").append(String.join(", ", names));
                    if (sans.size() > 12) sb.append(" 等共 ").append(sans.size()).append(" 项");
                    sb.append('\n');
                }
                sb.append("证书链长度：").append(certs.length);
            }
            return sb.toString().trim();
        } catch (Exception ex) {
            return "TLS 握手失败（" + host + ":" + port + "）：\n" + ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
    }

    // ---------------- 工具方法 ----------------

    private static String cleanHost(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 0) return s.substring(1, close);
        }
        int colon = s.indexOf(':');
        if (colon > 0 && colon == s.lastIndexOf(':')) s = s.substring(0, colon);
        return s.trim();
    }

    private static int parseFirstPort(String raw, int fallback) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        String first = raw.trim().split("[,\\s-]+")[0];
        try {
            int p = Integer.parseInt(first);
            return (p >= 1 && p <= 65535) ? p : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static List<Integer> parsePortSpec(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            List<Integer> preset = new ArrayList<>();
            for (int p : COMMON_PORTS) preset.add(p);
            return preset;
        }
        List<Integer> out = new ArrayList<>();
        for (String token : raw.trim().split("[,\\s]+")) {
            if (token.isEmpty()) continue;
            int dash = token.indexOf('-');
            try {
                if (dash > 0) {
                    int a = Integer.parseInt(token.substring(0, dash).trim());
                    int b = Integer.parseInt(token.substring(dash + 1).trim());
                    if (a < 1 || b > 65535 || a > b) return Collections.emptyList();
                    for (int p = a; p <= b; p++) {
                        if (!out.contains(p)) out.add(p);
                        if (out.size() > 513) return out;
                    }
                } else {
                    int p = Integer.parseInt(token);
                    if (p < 1 || p > 65535) return Collections.emptyList();
                    if (!out.contains(p)) out.add(p);
                }
            } catch (NumberFormatException ex) {
                return Collections.emptyList();
            }
        }
        return out;
    }
}
