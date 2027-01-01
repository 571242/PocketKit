package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/**
 * 订阅导入、本地节点文件导入、跨订阅同名节点隔离与并发订阅刷新端到端自测。
 */
public final class SubscriptionCompatibilitySelfTest {
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static final class Prefs implements SharedPreferences {
        final Map<String, String> strings = new HashMap<>();
        final Map<String, Boolean> booleans = new HashMap<>();
        public synchronized String getString(String k, String d) { return strings.getOrDefault(k, d); }
        public synchronized boolean getBoolean(String k, boolean d) { return booleans.getOrDefault(k, d); }
        public Editor edit() {
            return new Editor() {
                final Map<String, String> pendingStr = new HashMap<>();
                final Map<String, Boolean> pendingBool = new HashMap<>();
                public Editor putString(String k, String v) { pendingStr.put(k, v); return this; }
                public Editor putBoolean(String k, boolean v) { pendingBool.put(k, v); return this; }
                public void apply() {
                    synchronized (Prefs.this) {
                        strings.putAll(pendingStr);
                        booleans.putAll(pendingBool);
                    }
                }
            };
        }
    }

    private static final class TestContext extends Context {
        final Prefs prefs = new Prefs();
        public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static void parsing() throws Exception {
        String nativeJson = "{\"outbounds\":[{\"type\":\"direct\",\"tag\":\"direct\"},"
                + "{\"type\":\"vless\",\"tag\":\"Native\",\"server\":\"v.example\",\"server_port\":443,"
                + "\"uuid\":\"11111111-2222-3333-4444-555555555555\",\"tls\":{\"enabled\":true,\"server_name\":\"sni.example\"}}]}";
        List<ProxyConfig.Entry> nativeEntries = ProxyConfig.parse(nativeJson);
        check(nativeEntries.size() == 1 && nativeEntries.get(0).usable(), "sing-box JSON outbound imported");
        check("Native".equals(nativeEntries.get(0).name), "native tag becomes name");
        JSONObject nativeOut = new JSONObject(nativeEntries.get(0).outboundJson);
        check(!nativeOut.has("tag") && "sni.example".equals(nativeOut.getJSONObject("tls").getString("server_name")),
                "native outbound credentials and options retained, without tag");
        String nativeYaml = "outbounds:\n  - type: trojan\n    tag: YAML\n    server: t.example\n    server_port: 443\n    password: secret\n    tls: {enabled: true}\n";
        List<ProxyConfig.Entry> yaml = ProxyConfig.parse(nativeYaml);
        check(yaml.size() == 1 && yaml.get(0).usable(), "sing-box YAML imported");
        List<ProxyConfig.Entry> wrappedYaml = ProxyConfig.parse(b64(nativeYaml));
        check(wrappedYaml.size() == 1 && wrappedYaml.get(0).usable(), "URL-safe base64-wrapped YAML imported");
        String nodes = "vless://11111111-2222-3333-4444-555555555555@v.example:443?security=tls#one\n"
                + "trojan://password@t.example:443#two";
        check(ProxyConfig.parse(b64(nodes)).size() == 2, "URL-safe unpadded base64 URI list");
        String dependent = "{\"outbounds\":[{\"type\":\"trojan\",\"tag\":\"dep\",\"server\":\"x.example\",\"server_port\":443,\"password\":\"p\",\"detour\":\"other\"}]}";
        List<ProxyConfig.Entry> dep = ProxyConfig.parse(dependent);
        check(dep.size() == 1 && !dep.get(0).usable(), "dependent native outbound is not imported broken");
        String vm = "{\"v\":\"2\",\"ps\":\"VM\",\"add\":\"vm.example\",\"port\":\"443\","
                + "\"id\":\"11111111-2222-3333-4444-555555555555\",\"net\":\"ws\",\"path\":\"/vm\",\"tls\":\"tls\"}";
        String[] shares = {
                "vmess://" + b64(vm),
                "vless://11111111-2222-3333-4444-555555555555@[2001:db8::1]:443?security=tls#VLESS",
                "trojan://p%40ss@t.example:443?sni=t.example#Trojan",
                "ss://" + b64("aes-128-gcm:pass") + "@s.example:8388#SIP002",
                "ss://" + b64("aes-128-gcm:pass@s.example:8388") + "#legacy",
                "hy2://pass@h.example:443?sni=h.example#HY2"
        };
        for (String share : shares) {
            List<ProxyConfig.Entry> entries = ProxyConfig.parse(share);
            check(entries.size() == 1 && entries.get(0).usable(), "share URI imports: " + share.substring(0, share.indexOf(':')));
            String runtime = ProxyConfig.buildRuntimeConfig(entries.get(0).outboundJson, "Rule", "fixture");
            java.nio.file.Path dir = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "native-configs");
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.writeString(dir.resolve("node-" + sharesIndex(share, shares) + ".json"), runtime);
        }
        String nativeRuntime = ProxyConfig.buildRuntimeConfig(nativeEntries.get(0).outboundJson, "Rule", "fixture");
        java.nio.file.Files.writeString(java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "native-configs", "native.json"), nativeRuntime);
    }

    private static int sharesIndex(String value, String[] values) {
        return java.util.Arrays.asList(values).indexOf(value);
    }

    private static void directImportAndPreservation() throws Exception {
        TestContext context = new TestContext();
        ProxyProfileManager manager = new ProxyProfileManager(context);
        String direct = "vless://11111111-2222-3333-4444-555555555555@v.example:443?security=tls#One\n"
                + "trojan://password@t.example:443#Two";
        manager.addSubscription("direct", direct);
        ProxyProfileManager.Subscription sub = manager.getSubscriptions().get(0);
        check(manager.fetchAndParseSubscription(sub), "multi-line nodes imported: " + manager.getLastError());
        check(manager.getNodes().size() == 2, "both nodes entered the pool");
        ProxyProfileManager reopened = new ProxyProfileManager(context);
        check(reopened.getNodes().size() == 2, "direct nodes persist after reload");
        sub.url = "trojan://@missing.example:443#bad";
        check(!manager.fetchAndParseSubscription(sub), "invalid update is rejected");
        check(new ProxyProfileManager(context).getNodes().size() == 2, "invalid update keeps old nodes");
    }

    private static void httpImportAndPreservation() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] response = {"trojan://password@net.example:443#Network"};
        final AtomicInteger mixedSubCalls = new AtomicInteger(0);
        server.createContext("/sub", exchange -> {
            byte[] bytes = response[0].getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/mixed", exchange -> {
            mixedSubCalls.incrementAndGet();
            String payload = "trojan://password@good.example:443#Good\nsocks5://bad.example:1080#Unsupported\n";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/gzip");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/gzip", exchange -> {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            try (java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(bytes)) {
                gzip.write(response[0].getBytes(StandardCharsets.UTF_8));
            }
            exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, bytes.size());
            bytes.writeTo(exchange.getResponseBody());
            exchange.close();
        });
        server.start();
        try {
            TestContext context = new TestContext();
            ProxyProfileManager manager = new ProxyProfileManager(context);
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            manager.addSubscription("http", base + "/sub");
            ProxyProfileManager.Subscription sub = manager.getSubscriptions().get(0);
            check(manager.fetchAndParseSubscription(sub), "HTTP subscription imported: " + manager.getLastError());
            String redirected = base + "/redirect";
            check(ProxyProfileManager.fetchHttpContent(redirected).equals(response[0]), "relative redirect and gzip decode");
            response[0] = "not a subscription";
            check(!manager.fetchAndParseSubscription(sub), "invalid HTTP response rejected");
            check(new ProxyProfileManager(context).getNodes().size() == 1, "failed HTTP refresh keeps old node");

            // 有可用节点又有被拒绝条目时不再重复切换 UA 反复拉取
            manager.addSubscription("mixed", base + "/mixed");
            ProxyProfileManager.Subscription mixedSub = manager.getSubscriptions().get(1);
            check(manager.fetchAndParseSubscription(mixedSub), "mixed subscription imported");
            check(mixedSubCalls.get() == 1, "usable nodes found on first UA without redundant UA retries");

            // 同时测试本地导入分组在批量并发同步时被跳过
            manager.importLocalNodes(null, "", "airport-export.yaml",
                    "proxies:\n  - {name: LocalOnly, type: trojan, server: l.example, port: 443, password: pw}\n");
            ProxyProfileManager.BatchSyncResult batch = manager.syncAllEnabledSubscriptions();
            check(batch.skippedLocal == 1, "syncAllEnabledSubscriptions skips local file group");
        } finally {
            server.stop(0);
        }
    }

    /** 本地节点文件导入、覆盖保留测速延迟、重命名、以及跨订阅同名节点隔离验证。 */
    private static void localImportAndCrossSubIsolation() throws Exception {
        TestContext context = new TestContext();
        ProxyProfileManager manager = new ProxyProfileManager(context);

        // 1. 两个订阅包含同名节点 "香港 01"
        manager.addSubscription("机场A", "trojan://pwA@a.example.com:443#%E9%A6%99%E6%B8%AF%2001");
        manager.addSubscription("机场B", "trojan://pwB@b.example.com:443#%E9%A6%99%E6%B8%AF%2001");
        List<ProxyProfileManager.Subscription> subs = manager.getSubscriptions();
        check(manager.fetchAndParseSubscription(subs.get(0)), "机场A导入");
        check(manager.fetchAndParseSubscription(subs.get(1)), "机场B导入");

        List<ProxyProfileManager.Node> pool = manager.getNodes();
        check(pool.size() == 2, "同名节点跨订阅共存于节点池");
        ProxyProfileManager.Node nodeA = pool.get(0);
        ProxyProfileManager.Node nodeB = pool.get(1);
        check(!nodeA.uniqueKey().equals(nodeB.uniqueKey()), "两个同名节点 uniqueKey 不同");

        // 2. 按 uniqueKey 更新测速与精确选中，互不覆盖（并支持混合逐节点模式）
        Map<String, int[]> delays = new HashMap<>();
        delays.put(nodeA.uniqueKey(), new int[]{88, 5});
        delays.put(nodeB.uniqueKey(), new int[]{166, 12});
        Map<String, String> modes = new HashMap<>();
        modes.put(nodeA.uniqueKey(), "http204");
        modes.put(nodeB.uniqueKey(), "tcp");
        manager.updateNodeDelaysByKey(delays, modes, "http204");
        manager.rememberSelectedNode(nodeB);
        ProxyProfileManager reopened = new ProxyProfileManager(context);
        ProxyProfileManager.Node resolved = reopened.resolveSelectedNode("香港 01");
        check(resolved != null && nodeB.uniqueKey().equals(resolved.uniqueKey()), "精确恢复选中的机场B节点");
        check(reopened.getNodes().get(0).delayMs == 88 && reopened.getNodes().get(1).delayMs == 166,
                "同名节点各自保持独立延迟与抖动");
        check("http204".equals(reopened.getNodes().get(0).delayMode)
                        && "tcp".equals(reopened.getNodes().get(1).delayMode),
                "混合测速批次按节点独立持久化 http204 与 tcp 模式");

        // 3. 删除机场A节点绝不误删机场B同名节点
        reopened.removeNode(nodeA);
        check(reopened.getNodes().size() == 1 && nodeB.uniqueKey().equals(reopened.getNodes().get(0).uniqueKey()),
                "removeNode 精准按 uniqueKey 删除");

        // 4. 本地节点文件导入与重选文件覆盖保留历史延迟
        String localYaml = "proxies:\n"
                + "  - {name: 本地节点, type: trojan, server: local.example.com, port: 443, password: pw}\n"
                + "  - {name: 无效插件, type: ss, server: 1.1.1.1, port: 443, cipher: aes-128-gcm, password: x, plugin: obfs}\n";
        ProxyProfileManager.LocalImportResult imp = manager.importLocalNodes(null, "", "my-nodes.yaml", localYaml);
        check(imp.ok && "my-nodes".equals(imp.subName), "自动去掉扩展名作为默认分组名");
        check(imp.usableCount == 1 && imp.totalCount == 2, "正确统计可用与总条数");

        ProxyProfileManager.Subscription localSub = null;
        for (ProxyProfileManager.Subscription s : manager.getSubscriptions()) {
            if (imp.subId.equals(s.id)) localSub = s;
        }
        check(localSub != null && localSub.isLocalFile() && "my-nodes.yaml".equals(localSub.localFileName()),
                "本地分组存储 local:// 文件名而非正文");

        Map<String, int[]> localDelay = new HashMap<>();
        localDelay.put(imp.firstUsableKey, new int[]{55, 3});
        manager.updateNodeDelaysByKey(localDelay, "http204");

        // 再次导入覆盖该本地分组，同一 server:port 节点应保留 55ms 延迟
        ProxyProfileManager.LocalImportResult reimp = manager.importLocalNodes(
                imp.subId, null, "updated.yaml", localYaml);
        check(reimp.ok && "my-nodes".equals(reimp.subName), "覆盖时保留原分组名");
        ProxyProfileManager.Node updatedLocalNode = null;
        for (ProxyProfileManager.Node n : manager.getNodes()) {
            if (imp.subId.equals(n.subId)) updatedLocalNode = n;
        }
        check(updatedLocalNode != null && updatedLocalNode.delayMs == 55, "本地文件重导入保留原测速延迟");
        check(manager.renameSubscription(imp.subId, "新本地组"), "本地分组改名成功");
    }

    public static void main(String[] args) throws Exception {
        directImportAndPreservation();
        parsing();
        httpImportAndPreservation();
        localImportAndCrossSubIsolation();
        System.out.println("Subscription compatibility self-test passed (" + checks + " checks)");
    }
}
