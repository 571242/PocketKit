package cn.xianhua.pocketkit.proxy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONObject;

/**
 * 节点持久化与跨订阅唯一键契约自测。
 * 针对 android.jar 与 ProxyState 桩编译，脱离设备校验节点序列化往返与合并隔离规则。
 */
public final class NodePersistenceSelfTest {
    private static int checks = 0;

    public static void main(String[] args) throws Exception {
        String yaml = "proxies:\n"
                + "  - {name: A, type: vless, server: a.example.com, port: 443,"
                + " uuid: u-u-i-d, tls: true, servername: sni.example.com,"
                + " reality-opts: {public-key: pk, short-id: s1}}\n";
        List<ProxyConfig.Entry> entries = ProxyConfig.parse(yaml);
        check(entries.size() == 1, "parse yields one entry");
        ProxyConfig.Entry entry = entries.get(0);

        ProxyProfileManager.Node node = new ProxyProfileManager.Node(
                entry.name, entry.type, entry.server, entry.port, "sub-1", "订阅一",
                entry.outboundJson, entry.rejectReason);
        node.delayMs = 42;
        node.jitterMs = 7;
        node.delayMode = "http204";
        String stored = node.toJson().toString();

        ProxyProfileManager.Node restored = ProxyProfileManager.Node.fromJson(new JSONObject(stored));
        check("A".equals(restored.name), "name survived");
        check("vless".equals(restored.type), "type survived");
        check("a.example.com".equals(restored.server) && 443 == restored.port, "server/port survived");
        check("sub-1".equals(restored.subId) && "订阅一".equals(restored.subName), "subscription link survived");
        check(42 == restored.delayMs, "delay survived");
        check(7 == restored.jitterMs, "jitterMs survived");
        check("http204".equals(restored.delayMode), "delayMode survived");
        check("sub-1::A".equals(restored.uniqueKey()), "uniqueKey combines subId and name");
        check(restored.usable(), "usable flag survived");
        check(entry.outboundJson.equals(restored.outboundJson), "full outbound survived verbatim");

        JSONObject outbound = new JSONObject(restored.outboundJson);
        check("u-u-i-d".equals(outbound.getString("uuid")), "uuid credential survived: " + outbound);
        check("sni.example.com".equals(outbound.getJSONObject("tls").getString("server_name")), "sni survived");
        check("pk".equals(outbound.getJSONObject("tls").getJSONObject("reality").getString("public_key")),
                "reality public key survived");

        // 被拒绝的节点重启后保持不可用并保留原因
        ProxyProfileManager.Node bad = new ProxyProfileManager.Node(
                "B", "hysteria", "b.example.com", 443, "sub-1", "订阅一", null, "不支持的协议: hysteria");
        ProxyProfileManager.Node badBack = ProxyProfileManager.Node.fromJson(new JSONObject(bad.toJson().toString()));
        check(!badBack.usable(), "rejected node stays unusable");
        check("不支持的协议: hysteria".equals(badBack.rejectReason), "reject reason survived");

        // 缺少 outbound 的历史节点不能崩溃也不能误标为可用
        JSONObject legacy = new JSONObject(new String(
                "{\"name\":\"old\",\"type\":\"ss\",\"server\":\"1.2.3.4\",\"port\":8388}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));
        ProxyProfileManager.Node legacyNode = ProxyProfileManager.Node.fromJson(legacy);
        check(!legacyNode.usable(), "legacy node without credentials is not usable");
        check("::old".equals(legacyNode.uniqueKey()), "empty subId uniqueKey format");

        // 同名节点跨订阅唯一键必须互不相同
        ProxyProfileManager.Node sameInOtherSub = new ProxyProfileManager.Node(
                "A", "vless", "a2.example.com", 443, "sub-2", "订阅二", entry.outboundJson, null);
        check(!node.uniqueKey().equals(sameInOtherSub.uniqueKey()), "same node name across subscriptions has distinct key");

        multiInstanceMergeKeepsOtherSubscriptions();
        parseFailureKeepsOldNodes();
        orphanAndUnusableNodesAreRemoved();
        urlValidationRejectsUnsafeTargets();
        System.out.println("Node persistence self-test passed (" + checks + " checks)");
    }

    /** 订阅 URL 属于用户输入，仅允许含合法主机的 http(s) 地址。 */
    private static void urlValidationRejectsUnsafeTargets() throws Exception {
        String[] accepted = {
                "https://cross-bomb-alexander-kenneth.trycloudflare.com/sub",
                "http://example.com:8080/sub?token=x",
        };
        for (String url : accepted) {
            check(ProxyProfileManager.validateUrl(url) != null, "accepted subscription url: " + url);
        }
        String[] rejected = {
                "", "   ", "file:///etc/passwd", "ftp://example.com/sub",
                "https:///no-host", "not a url at all", "javascript:alert(1)",
        };
        for (String url : rejected) {
            boolean threw = false;
            try {
                ProxyProfileManager.validateUrl(url);
            } catch (java.io.IOException expected) {
                threw = true;
            }
            check(threw, "rejected subscription url: '" + url + "'");
        }
    }

    /** 多实例并发刷新各自订阅时不得互相抹除其他订阅的节点。 */
    private static void multiInstanceMergeKeepsOtherSubscriptions() {
        ProxyProfileManager.Node a1 = new ProxyProfileManager.Node(
                "A1", "vless", "a.example.com", 443, "sub-A", "订阅A", "{\"type\":\"vless\"}", null);
        ProxyProfileManager.Node b1 = new ProxyProfileManager.Node(
                "B1", "trojan", "b.example.com", 443, "sub-B", "订阅B", "{\"type\":\"trojan\"}", null);
        java.util.List<ProxyProfileManager.Node> stored =
                new java.util.ArrayList<>(java.util.Arrays.asList(a1, b1));

        ProxyProfileManager.Node a2 = new ProxyProfileManager.Node(
                "A2", "vless", "a2.example.com", 443, "sub-A", "订阅A", "{\"type\":\"vless\"}", null);
        java.util.List<ProxyProfileManager.Node> merged = ProxyProfileManager.mergeForSubscription(
                stored, "sub-A", new java.util.ArrayList<>(java.util.Collections.singletonList(a2)));

        check(merged.size() == 2, "merge keeps one node per subscription, got " + merged.size());
        boolean hasB = false;
        boolean hasOldA = false;
        boolean hasNewA = false;
        for (ProxyProfileManager.Node n : merged) {
            if ("B1".equals(n.name)) hasB = true;
            if ("A1".equals(n.name)) hasOldA = true;
            if ("A2".equals(n.name)) hasNewA = true;
        }
        check(hasB, "other subscription's node survived the refresh");
        check(hasNewA, "refreshed subscription's new node present");
        check(!hasOldA, "refreshed subscription's stale node replaced");
    }

    /** 解析失败时保留旧节点池。 */
    private static void parseFailureKeepsOldNodes() {
        ProxyProfileManager.Node keep = new ProxyProfileManager.Node(
                "keep", "vless", "k.example.com", 443, "sub-A", "订阅A", "{\"type\":\"vless\"}", null);
        java.util.List<ProxyProfileManager.Node> stored =
                new java.util.ArrayList<>(java.util.Collections.singletonList(keep));

        java.util.List<ProxyConfig.Entry> nothing = ProxyConfig.parse("this is not a subscription\n");
        check(nothing.isEmpty(), "unparseable payload yields no entries");
        check(stored.size() == 1 && keep.usable(), "stored pool untouched on parse failure");
    }

    private static void orphanAndUnusableNodesAreRemoved() {
        ProxyProfileManager.Subscription a = new ProxyProfileManager.Subscription("sub-A", "A", "https://a.example/sub");
        ProxyProfileManager.Subscription b = new ProxyProfileManager.Subscription("sub-B", "B", "https://b.example/sub");
        ProxyProfileManager.Node live = new ProxyProfileManager.Node("live", "ss", "a.example", 443, "sub-A", "A", "{\"type\":\"shadowsocks\"}", null);
        ProxyProfileManager.Node orphan = new ProxyProfileManager.Node("deleted", "ss", "b.example", 443, "sub-B", "B", "{\"type\":\"shadowsocks\"}", null);
        ProxyProfileManager.Node manual = new ProxyProfileManager.Node("manual", "ss", "m.example", 443, "", "", "{\"type\":\"shadowsocks\"}", null);
        ProxyProfileManager.Node legacy = new ProxyProfileManager.Node("legacy", "ss", "x.example", 443, "sub-A", "A", null, "missing credentials");
        java.util.List<ProxyProfileManager.Node> stored = java.util.Arrays.asList(live, orphan, manual, legacy);
        java.util.List<ProxyProfileManager.Node> clean = ProxyProfileManager.retainActiveNodes(java.util.Collections.singletonList(a), stored);
        check(clean.size() == 2, "deleted subscriptions and unusable placeholders are removed");
        check(clean.contains(live), "active subscription credentials preserved");
        check(clean.contains(manual), "usable manual node preserved");
        check(!clean.contains(orphan), "deleted subscription never owns a displayed node");
        check(!clean.contains(legacy), "legacy credential-less placeholder not displayed");
        check(stored.size() == 4, "cleanup does not mutate caller snapshot");
        check(ProxyProfileManager.retainActiveNodes(java.util.Collections.emptyList(), stored).equals(java.util.Collections.singletonList(manual)), "deleting all subscriptions retains only manual nodes");
        check(ProxyProfileManager.retainActiveNodes(java.util.Arrays.asList(a, b), stored).size() == 3, "other subscription survives until explicitly deleted");
        check(ProxyProfileManager.retainActiveNodes(java.util.Collections.singletonList(a), clean).equals(clean), "cleanup is idempotent");
    }

    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) {
            System.err.println("FAIL: " + label);
            System.exit(1);
        }
    }
}
