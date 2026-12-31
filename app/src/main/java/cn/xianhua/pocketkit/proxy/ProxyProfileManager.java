package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Multi-subscription profile management & unified node aggregation pool.
 *
 * <p>Each node keeps its complete sing-box outbound JSON so the runtime config never has to
 * re-derive credentials from a lossy summary. Subscriptions are only a source of nodes; the
 * sing-box config for the active node comes from {@link #buildRuntimeConfig(String, ProxyState.Mode)}.
 */
public final class ProxyProfileManager {
    private static final String TAG = "ProxyProfileManager";
    private static final Object DB_LOCK = new Object();

    /** Controlled name for the untrusted "Hub" remote config; no URL or credentials baked in. */
    public static final String HUB_SUBSCRIPTION_NAME = "Hub 订阅";

    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final String USER_AGENT = "clash.meta/1.19.0 sing-box/1.14.3";
    private static final String[] SUBSCRIPTION_AGENTS = {"Clash.Meta/1.19.0", "sing-box/1.14.3"};

    public static final class Subscription {
        public static final String LOCAL_URL_PREFIX = "local://";

        public String id;
        public String name;
        public String url;
        public int nodeCount;
        public long lastUpdated;
        public boolean enabled;
        /** 机场套餐已用字节（upload + download），未知为 -1。 */
        public long usedBytes = -1;
        /** 机场套餐总字节，未知为 -1。 */
        public long totalBytes = -1;
        /** 机场套餐到期秒级时间戳，未知为 0。 */
        public long expireEpochSec = 0;

        public Subscription(String id, String name, String url) {
            this.id = id == null || id.isEmpty() ? UUID.randomUUID().toString() : id;
            this.name = name;
            this.url = url;
            this.nodeCount = 0;
            this.lastUpdated = 0;
            this.enabled = true;
        }

        /** 是否为从本地文件导入的静态节点分组。 */
        public boolean isLocalFile() {
            return url != null && url.startsWith(LOCAL_URL_PREFIX);
        }

        /** 本地导入时的原始文件名展示（非本地文件返回空串）。 */
        public String localFileName() {
            return isLocalFile() ? url.substring(LOCAL_URL_PREFIX.length()) : "";
        }

        public JSONObject toJson() {
            try {
                JSONObject obj = new JSONObject();
                obj.put("id", id);
                obj.put("name", name);
                obj.put("url", url);
                obj.put("nodeCount", nodeCount);
                obj.put("lastUpdated", lastUpdated);
                obj.put("enabled", enabled);
                if (usedBytes >= 0) obj.put("usedBytes", usedBytes);
                if (totalBytes > 0) obj.put("totalBytes", totalBytes);
                if (expireEpochSec > 0) obj.put("expireEpochSec", expireEpochSec);
                return obj;
            } catch (Exception e) {
                return new JSONObject();
            }
        }

        public static Subscription fromJson(JSONObject obj) {
            Subscription s = new Subscription(
                    obj.optString("id", UUID.randomUUID().toString()),
                    obj.optString("name", "未命名订阅"),
                    obj.optString("url", "")
            );
            s.nodeCount = obj.optInt("nodeCount", 0);
            s.lastUpdated = obj.optLong("lastUpdated", 0);
            s.enabled = obj.optBoolean("enabled", true);
            s.usedBytes = obj.optLong("usedBytes", -1);
            s.totalBytes = obj.optLong("totalBytes", -1);
            s.expireEpochSec = obj.optLong("expireEpochSec", 0);
            return s;
        }
    }

    public static final class Node {
        public final String name;
        public final String type;
        public final String server;
        public final int port;
        public final String subId;
        public final String subName;
        public int delayMs = -1; // -1: 未测试, 0: 测试中, >0: 延迟毫秒, -2: 失败/超时
        public int jitterMs = -1; // >=0: 抖动毫秒
        public String delayMode = ""; // "http204" 或 "tcp"

        /** Complete sing-box outbound JSON (no tag); null when the node was rejected. */
        public final String outboundJson;
        /** Why this node cannot be used, null when usable. */
        public final String rejectReason;

        public Node(String name, String type, String server, int port, String subId, String subName) {
            this(name, type, server, port, subId, subName, null, null);
        }

        public Node(String name, String type, String server, int port, String subId, String subName,
                    String outboundJson, String rejectReason) {
            this.name = name;
            this.type = type;
            this.server = server;
            this.port = port;
            this.subId = subId;
            this.subName = subName;
            this.outboundJson = outboundJson;
            this.rejectReason = rejectReason;
        }

        public boolean usable() {
            return outboundJson != null && !outboundJson.isEmpty();
        }

        /** 跨订阅唯一键，避免不同订阅下同名节点互相覆盖测速或误删。 */
        public String uniqueKey() {
            return nodeKey(subId, name);
        }

        public static String nodeKey(String subId, String name) {
            return (subId == null ? "" : subId) + "::" + (name == null ? "" : name);
        }

        public JSONObject toJson() {
            try {
                JSONObject obj = new JSONObject();
                obj.put("name", name);
                obj.put("type", type);
                obj.put("server", server);
                obj.put("port", port);
                obj.put("subId", subId);
                obj.put("subName", subName);
                obj.put("delayMs", delayMs);
                if (jitterMs >= 0) obj.put("jitterMs", jitterMs);
                if (delayMode != null && !delayMode.isEmpty()) obj.put("delayMode", delayMode);
                if (outboundJson != null) obj.put("outbound", outboundJson);
                if (rejectReason != null) obj.put("rejectReason", rejectReason);
                return obj;
            } catch (Exception e) {
                return new JSONObject();
            }
        }

        public static Node fromJson(JSONObject obj) {
            Node n = new Node(
                    obj.optString("name", "未命名"),
                    obj.optString("type", "ss"),
                    obj.optString("server", ""),
                    obj.optInt("port", 443),
                    obj.optString("subId", ""),
                    obj.optString("subName", ""),
                    obj.isNull("outbound") ? null : obj.optString("outbound", null),
                    obj.isNull("rejectReason") ? null : obj.optString("rejectReason", null)
            );
            n.delayMs = obj.optInt("delayMs", -1);
            n.jitterMs = obj.optInt("jitterMs", -1);
            n.delayMode = obj.optString("delayMode", "");
            return n;
        }
    }

    private static final String PREF_PROFILES = "proxy_multi_subscriptions_db";
    private static final String KEY_SUBSCRIPTIONS = "subscriptions_list";
    private static final String KEY_NODES_POOL = "unified_nodes_pool";
    private static final String KEY_HUB_REMOVED = "hub_subscription_removed";
    private static final String KEY_SELECTED_NODE_KEY = "selected_node_key";
    private static final int MAX_SYNC_CONCURRENCY = 4;

    /** 本地节点文件导入结果摘要。 */
    public static final class LocalImportResult {
        public final boolean ok;
        public final String subId;
        public final String subName;
        public final int usableCount;
        public final int totalCount;
        public final String firstUsableName;
        public final String firstUsableKey;
        public final String message;

        LocalImportResult(boolean ok, String subId, String subName, int usableCount, int totalCount,
                          String firstUsableName, String firstUsableKey, String message) {
            this.ok = ok;
            this.subId = subId;
            this.subName = subName;
            this.usableCount = usableCount;
            this.totalCount = totalCount;
            this.firstUsableName = firstUsableName;
            this.firstUsableKey = firstUsableKey;
            this.message = message;
        }
    }

    /** 并发订阅更新汇总结果。 */
    public static final class BatchSyncResult {
        public final int attempted;
        public final int succeeded;
        public final int skippedLocal;

        BatchSyncResult(int attempted, int succeeded, int skippedLocal) {
            this.attempted = attempted;
            this.succeeded = succeeded;
            this.skippedLocal = skippedLocal;
        }
    }

    private final Context context;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final List<Node> nodes = new ArrayList<>();
    /** Set once the pool has been read from disk; every mutator keeps {@link #nodes} current. */
    private boolean loaded;
    private volatile String lastError;

    public ProxyProfileManager(Context context) {
        this.context = context.getApplicationContext();
        load();
    }

    /** Last failure that a UI can show; cleared by the next successful operation. Never contains URLs. */
    public String getLastError() {
        return lastError;
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREF_PROFILES, Context.MODE_PRIVATE);
    }

    public boolean isHubSyncDisabled() { return prefs().getBoolean(KEY_HUB_REMOVED, false); }

    public void load() {
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            subscriptions.clear();
            subscriptions.addAll(readSubscriptions(sp));
            nodes.clear();
            nodes.addAll(retainActiveNodes(subscriptions, readNodes(sp)));
            loaded = true;
        }
    }

    /** Drop deleted-source and credential-less placeholders; preserve usable manual entries. */
    static List<Node> retainActiveNodes(List<Subscription> subs, List<Node> stored) {
        Set<String> owners = new HashSet<>();
        for (Subscription sub : subs) owners.add(sub.id);
        List<Node> kept = new ArrayList<>();
        for (Node node : stored) {
            if (node != null && node.usable()
                    && (node.subId == null || node.subId.isEmpty() || owners.contains(node.subId))) kept.add(node);
        }
        return kept;
    }

    private static List<Subscription> readSubscriptions(SharedPreferences sp) {
        List<Subscription> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp.getString(KEY_SUBSCRIPTIONS, "[]"));
            for (int i = 0; i < arr.length(); i++) list.add(Subscription.fromJson(arr.getJSONObject(i)));
        } catch (Exception ignored) {}
        return list;
    }

    private static List<Node> readNodes(SharedPreferences sp) {
        List<Node> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp.getString(KEY_NODES_POOL, "[]"));
            for (int i = 0; i < arr.length(); i++) list.add(Node.fromJson(arr.getJSONObject(i)));
        } catch (Exception ignored) {}
        return list;
    }

    private static void write(SharedPreferences sp, List<Subscription> subs, List<Node> nodeList) {
        List<Node> kept = retainActiveNodes(subs, nodeList);
        JSONArray subArr = new JSONArray();
        for (Subscription s : subs) {
            s.nodeCount = 0;
            for (Node n : kept) if (s.id.equals(n.subId)) s.nodeCount++;
            subArr.put(s.toJson());
        }
        JSONArray nodeArr = new JSONArray();
        for (Node n : kept) nodeArr.put(n.toJson());
        sp.edit()
                .putString(KEY_SUBSCRIPTIONS, subArr.toString())
                .putString(KEY_NODES_POOL, nodeArr.toString())
                .apply();
    }

    public List<Subscription> getSubscriptions() {
        synchronized (DB_LOCK) {
            load();
            return new ArrayList<>(subscriptions);
        }
    }

    public void addSubscription(String name, String url) {
        synchronized (DB_LOCK) {
            if (url == null || url.trim().isEmpty()) {
                lastError = "订阅地址为空";
                return;
            }
            // Re-read first: another instance may have added subscriptions since we loaded.
            SharedPreferences sp = prefs();
            List<Subscription> current = readSubscriptions(sp);
            String label = (name == null || name.trim().isEmpty()) ? "订阅 " + (current.size() + 1) : name.trim();
            current.add(new Subscription(UUID.randomUUID().toString(), label, url.trim()));
            if (HUB_SUBSCRIPTION_NAME.equals(label)) sp.edit().putBoolean(KEY_HUB_REMOVED, false).apply();
            write(sp, current, readNodes(sp));
            subscriptions.clear();
            subscriptions.addAll(current);
            lastError = null;
        }
    }

    public void removeSubscription(String subId) {
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            Iterator<Subscription> it = subs.iterator();
            boolean removedHub = false;
            while (it.hasNext()) {
                Subscription entry = it.next();
                if (entry.id.equals(subId)) {
                    removedHub |= HUB_SUBSCRIPTION_NAME.equals(entry.name);
                    it.remove();
                }
            }
            if (removedHub) sp.edit().putBoolean(KEY_HUB_REMOVED, true).apply();
            List<Node> kept = readNodes(sp);
            Iterator<Node> nIt = kept.iterator();
            while (nIt.hasNext()) {
                if (subId.equals(nIt.next().subId)) nIt.remove();
            }
            write(sp, subs, kept);
            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(kept);
        }
    }

    public List<Node> getNodes() {
        synchronized (DB_LOCK) {
            // load() re-reads and re-parses the whole pool from disk. Every mutator here already
            // refreshes `nodes`, so this is only needed on the first call — and the callers are on
            // the main thread (list rendering), where a full JSON parse per call is visible.
            if (!loaded) {
                load();
                loaded = true;
            }
            return new ArrayList<>(nodes);
        }
    }

    /** Latency results are cosmetic: re-read the pool so a concurrent subscription refresh is not overwritten. */
    public void updateNodeDelay(String name, int delayMs) {
        updateNodeDelay(name, delayMs, -1, "");
    }

    public void updateNodeDelay(String name, int delayMs, int jitterMs, String mode) {
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Node> stored = readNodes(sp);
            for (Node n : stored) {
                if (n.name.equals(name)) {
                    n.delayMs = delayMs;
                    n.jitterMs = jitterMs;
                    n.delayMode = mode == null ? "" : mode;
                }
            }
            write(sp, readSubscriptions(sp), stored);
            nodes.clear();
            nodes.addAll(stored);
        }
    }

    /** 记忆当前精确选中的节点唯一键（兼容仅支持 getString/putString 的测试桩）。 */
    public void rememberSelectedNode(Node node) {
        synchronized (DB_LOCK) {
            String key = node == null ? "" : node.uniqueKey();
            prefs().edit().putString(KEY_SELECTED_NODE_KEY, key).apply();
        }
    }

    public String getRememberedNodeKey() {
        return prefs().getString(KEY_SELECTED_NODE_KEY, "");
    }

    /**
     * 按唯一键优先匹配已选节点；若无唯一键记录或名称外部切换过，则平滑回退到按名称匹配首个可用节点，
     * 保证多订阅同名节点互不干扰且 100% 兼容历史配置。
     */
    public Node resolveSelectedNode(String selectedName) {
        String wanted = selectedName == null ? "" : selectedName.trim();
        if (wanted.isEmpty()) return null;
        if (ProxyConfig.AUTO_SELECT_NAME.equals(wanted)) {
            for (Node n : getEnabledNodes()) {
                if (n != null && n.usable()) return n;
            }
            for (Node n : getNodes()) {
                if (n != null && n.usable()) return n;
            }
            return null;
        }
        String rememberedKey = getRememberedNodeKey();
        List<Node> pool = getNodes();
        if (!rememberedKey.isEmpty()) {
            for (Node n : pool) {
                if (n.usable() && rememberedKey.equals(n.uniqueKey()) && wanted.equals(n.name)) {
                    return n;
                }
            }
        }
        for (Node n : pool) {
            if (n.usable() && wanted.equals(n.name)) {
                return n;
            }
        }
        return null;
    }

    /** 批量落盘更新多节点的延迟与抖动（按唯一键精确匹配，避免跨订阅同名节点互相覆盖）。 */
    public void updateNodeDelaysByKey(java.util.Map<String, int[]> delayAndJitter, String mode) {
        updateNodeDelaysByKey(delayAndJitter, null, mode);
    }

    /** 批量落盘更新多节点的延迟、抖动与逐节点测速模式（支持同一批次内 HTTP 204 与 TCP 回退混合记录）。 */
    public void updateNodeDelaysByKey(java.util.Map<String, int[]> delayAndJitter,
                                      java.util.Map<String, String> modesByKey,
                                      String fallbackMode) {
        if (delayAndJitter == null || delayAndJitter.isEmpty()) return;
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Node> stored = readNodes(sp);
            String defaultLabel = fallbackMode == null ? "" : fallbackMode;
            for (Node n : stored) {
                String key = n.uniqueKey();
                int[] pair = delayAndJitter.get(key);
                if (pair != null && pair.length >= 1) {
                    n.delayMs = pair[0];
                    n.jitterMs = pair.length >= 2 ? pair[1] : -1;
                    String nodeMode = modesByKey != null ? modesByKey.get(key) : null;
                    n.delayMode = (nodeMode != null && !nodeMode.isEmpty()) ? nodeMode : defaultLabel;
                }
            }
            write(sp, readSubscriptions(sp), stored);
            nodes.clear();
            nodes.addAll(stored);
        }
    }

    /** 批量落盘更新多节点的延迟与抖动（一次 JSON 序列化写回，消除并发测速时的磁盘 I/O 抖动）。 */
    public void updateNodeDelays(java.util.Map<String, int[]> delayAndJitter, String mode) {
        if (delayAndJitter == null || delayAndJitter.isEmpty()) return;
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Node> stored = readNodes(sp);
            String label = mode == null ? "" : mode;
            for (Node n : stored) {
                int[] pair = delayAndJitter.get(n.uniqueKey());
                if (pair == null) pair = delayAndJitter.get(n.name);
                if (pair != null && pair.length >= 1) {
                    n.delayMs = pair[0];
                    n.jitterMs = pair.length >= 2 ? pair[1] : -1;
                    n.delayMode = label;
                }
            }
            write(sp, readSubscriptions(sp), stored);
            nodes.clear();
            nodes.addAll(stored);
        }
    }

    /** 编辑订阅名称与内容地址；名称变更时同步更新其名下节点的来源标签。 */
    public boolean updateSubscription(String subId, String newName, String newUrl) {
        if (subId == null || subId.isEmpty() || newUrl == null || newUrl.trim().isEmpty()) {
            lastError = "订阅地址不能为空";
            return false;
        }
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            Subscription found = null;
            for (Subscription s : subs) {
                if (subId.equals(s.id)) {
                    found = s;
                    break;
                }
            }
            if (found == null) {
                lastError = "未找到对应订阅";
                return false;
            }
            String cleanName = (newName == null || newName.trim().isEmpty()) ? found.name : newName.trim();
            found.name = cleanName;
            found.url = newUrl.trim();
            List<Node> stored = readNodes(sp);
            List<Node> updatedNodes = new ArrayList<>(stored.size());
            for (Node n : stored) {
                if (subId.equals(n.subId) && !cleanName.equals(n.subName)) {
                    Node copy = new Node(n.name, n.type, n.server, n.port, n.subId, cleanName, n.outboundJson, n.rejectReason);
                    copy.delayMs = n.delayMs;
                    copy.jitterMs = n.jitterMs;
                    copy.delayMode = n.delayMode;
                    updatedNodes.add(copy);
                } else {
                    updatedNodes.add(n);
                }
            }
            write(sp, subs, updatedNodes);
            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(retainActiveNodes(subs, updatedNodes));
            lastError = null;
            return true;
        }
    }

    /** 切换订阅的启用/停用状态（停用的订阅保留配置，但在工作台节点列表中可被过滤隐藏）。 */
    public void setSubscriptionEnabled(String subId, boolean enabled) {
        if (subId == null || subId.isEmpty()) return;
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            for (Subscription s : subs) {
                if (subId.equals(s.id)) s.enabled = enabled;
            }
            List<Node> stored = readNodes(sp);
            write(sp, subs, stored);
            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(retainActiveNodes(subs, stored));
        }
    }

    /** 返回所属订阅处于启用状态的节点（含无订阅归属的手动节点）。 */
    public List<Node> getEnabledNodes() {
        synchronized (DB_LOCK) {
            if (!loaded) load();
            Set<String> disabled = new HashSet<>();
            for (Subscription s : subscriptions) {
                if (!s.enabled) disabled.add(s.id);
            }
            if (disabled.isEmpty()) return new ArrayList<>(nodes);
            List<Node> active = new ArrayList<>();
            for (Node n : nodes) {
                if (n.subId == null || n.subId.isEmpty() || !disabled.contains(n.subId)) active.add(n);
            }
            return active;
        }
    }

    /** 仅重命名订阅或本地导入分组，不改动来源地址并同步其名下节点标签。 */
    public boolean renameSubscription(String subId, String newName) {
        if (subId == null || subId.isEmpty() || newName == null || newName.trim().isEmpty()) {
            lastError = "名称不能为空";
            return false;
        }
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            Subscription found = null;
            for (Subscription s : subs) {
                if (subId.equals(s.id)) {
                    found = s;
                    break;
                }
            }
            if (found == null) return false;
            String url = found.url;
            return updateSubscription(subId, newName.trim(), url);
        }
    }

    /** 删除单个指定节点（按跨订阅唯一键精确删除，避免误删其他订阅同名节点）。 */
    public void removeNode(Node target) {
        if (target == null) return;
        removeNodeByKey(target.uniqueKey());
    }

    public void removeNodeByKey(String uniqueKey) {
        if (uniqueKey == null || uniqueKey.isEmpty()) return;
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            List<Node> stored = readNodes(sp);
            Iterator<Node> it = stored.iterator();
            while (it.hasNext()) {
                if (uniqueKey.equals(it.next().uniqueKey())) {
                    it.remove();
                    break;
                }
            }
            write(sp, subs, stored);
            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(retainActiveNodes(subs, stored));
        }
    }

    /** 删除单个节点；若某订阅因此清空，同步刷新其节点计数。 */
    public void removeNodeByName(String nodeName) {
        if (nodeName == null || nodeName.isEmpty()) return;
        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            List<Node> stored = readNodes(sp);
            Iterator<Node> it = stored.iterator();
            while (it.hasNext()) {
                if (nodeName.equals(it.next().name)) it.remove();
            }
            write(sp, subs, stored);
            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(retainActiveNodes(subs, stored));
        }
    }

    public File getConfigFile() {
        File dir = new File(context.getFilesDir(), "clash");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "config.yaml");
    }

    /** Writes a caller-supplied config file only; subscription fetches never go through here. */
    public synchronized void writeConfigYaml(String yaml) {
        if (yaml == null) return;
        try (FileOutputStream fos = new FileOutputStream(getConfigFile())) {
            fos.write(yaml.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Exception e) {
            Log.w(TAG, "writeConfigYaml failed", e);
        }
    }

    // ---------------------------------------------------------------- runtime config

    /**
     * sing-box 1.14 runtime config for the selected node.
     *
     * @throws IllegalStateException when the mode needs a node but none is usable; the caller must
     *                               refuse to start rather than fall back to an empty tunnel.
     */
    public String buildRuntimeConfig(String selectedName, ProxyState.Mode mode) {
        return buildRuntimeConfig(selectedName, mode, null);
    }

    public String buildRuntimeConfig(String selectedName, ProxyState.Mode mode, String clashApiSecret) {
        return buildRuntimeConfig(selectedName, mode, clashApiSecret, null);
    }

    /**
     * @param rules cloud routing rules, null to fall back to the pre-rules split (private IPs + .cn)
     */
    public String buildRuntimeConfig(String selectedName, ProxyState.Mode mode, String clashApiSecret,
                                     ProxyRules rules) {
        ProxyState.Mode effective = mode == null ? ProxyState.Mode.RULE : mode;
        if (effective == ProxyState.Mode.DIRECT) {
            lastError = null;
            return ProxyConfig.buildRuntimeConfig(null, effective.coreValue, clashApiSecret, rules);
        }

        String wanted = selectedName == null ? "" : selectedName.trim();
        if (wanted.isEmpty()) {
            lastError = "未选择节点";
            throw new IllegalStateException(lastError);
        }
        Node chosen = resolveSelectedNode(wanted);
        String reason = null;
        if (chosen == null) {
            for (Node n : getNodes()) {
                if (!n.name.equals(wanted)) continue;
                if (reason == null) reason = n.rejectReason;
            }
            lastError = reason != null && !reason.isEmpty()
                    ? "节点「" + wanted + "」不可用: " + reason
                    : "未找到有效节点「" + wanted + "」，请先更新订阅";
            throw new IllegalStateException(lastError);
        }
        try {
            lastError = null;
            return ProxyConfig.buildRuntimeConfig(chosen.outboundJson, effective.coreValue, clashApiSecret, rules);
        } catch (RuntimeException e) {
            lastError = "节点配置生成失败，请重新同步订阅";
            throw new IllegalStateException(lastError, e);
        }
    }

    // ---------------------------------------------------------------- fetching

    /**
     * Bounded, validated HTTP(S) fetch: 5 redirects, capped body size, gzip/deflate, always released.
     */
    public static String fetchHttpContent(String targetUrl) throws IOException {
        return fetchHttpContent(targetUrl, USER_AGENT, null, false, false, null);
    }

    private static final class UserInfoMeta {
        long usedBytes = -1;
        long totalBytes = -1;
        long expireEpochSec = 0;
    }

    private static String fetchHttpContent(String targetUrl, String userAgent, Object directNetwork,
                                           boolean direct, boolean subscription, UserInfoMeta metaOut) throws IOException {
        String currentUrl = validateUrl(targetUrl);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentUrl);
                conn = openHttpConnection(url, directNetwork, direct);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "gzip, deflate");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);

                int status = conn.getResponseCode();
                if (status == HttpURLConnection.HTTP_MOVED_PERM || status == HttpURLConnection.HTTP_MOVED_TEMP
                        || status == HttpURLConnection.HTTP_SEE_OTHER || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        throw new IOException("HTTP " + status + " 跳转缺少 Location");
                    }
                    String redirected = validateUrl(new URL(new URL(currentUrl), location.trim()).toString());
                    if ("https".equalsIgnoreCase(new URL(currentUrl).getProtocol())
                            && !"https".equalsIgnoreCase(new URL(redirected).getProtocol())) {
                        throw new IOException("拒绝 HTTPS 降级跳转");
                    }
                    currentUrl = redirected;
                    continue;
                }
                if (status < 200 || status >= 300) {
                    if (subscription) throw new SubscriptionHttpException(status);
                    throw new IOException("HTTP " + status);
                }
                if (subscription && metaOut != null) {
                    parseSubscriptionUserInfo(conn, metaOut);
                }
                return subscription ? readSubscriptionBody(conn) : readBody(conn);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw new IOException("跳转次数超过 " + MAX_REDIRECTS);
    }

    /** 解析机场标准的 Subscription-Userinfo 响应头（upload=...; download=...; total=...; expire=...）。 */
    private static void parseSubscriptionUserInfo(HttpURLConnection conn, UserInfoMeta out) {
        try {
            String raw = null;
            java.util.Map<String, List<String>> headers = conn.getHeaderFields();
            if (headers != null) {
                for (java.util.Map.Entry<String, List<String>> e : headers.entrySet()) {
                    if (e.getKey() != null && "subscription-userinfo".equalsIgnoreCase(e.getKey())
                            && e.getValue() != null && !e.getValue().isEmpty()) {
                        raw = e.getValue().get(0);
                        break;
                    }
                }
            }
            if (raw == null || raw.isEmpty()) return;
            long up = -1, down = -1, total = -1, expire = 0;
            for (String part : raw.split(";")) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                String k = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                String v = part.substring(eq + 1).trim();
                int dot = v.indexOf('.');
                if (dot >= 0) v = v.substring(0, dot);
                if (v.isEmpty()) continue;
                long num = Long.parseLong(v);
                if ("upload".equals(k)) up = Math.max(0, num);
                else if ("download".equals(k)) down = Math.max(0, num);
                else if ("total".equals(k)) total = num;
                else if ("expire".equals(k)) expire = Math.max(0, num);
            }
            if (up >= 0 || down >= 0) out.usedBytes = Math.max(0, up) + Math.max(0, down);
            if (total > 0) out.totalBytes = total;
            if (expire > 0) out.expireEpochSec = expire;
        } catch (RuntimeException ignored) { }
    }

    private static HttpURLConnection openHttpConnection(URL url, Object directNetwork, boolean direct) throws IOException {
        if (directNetwork != null) {
            try {
                Object opened = directNetwork.getClass()
                        .getMethod("openConnection", URL.class, Proxy.class)
                        .invoke(directNetwork, url, Proxy.NO_PROXY);
                if (opened instanceof HttpURLConnection) return (HttpURLConnection) opened;
            } catch (ReflectiveOperationException | RuntimeException ignored) { }
        }
        return (HttpURLConnection) (direct ? url.openConnection(Proxy.NO_PROXY) : url.openConnection());
    }

    private static final class SubscriptionHttpException extends IOException {
        final int status;
        SubscriptionHttpException(int status) { super("HTTP " + status); this.status = status; }
    }

    private static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException() { super("响应超过 " + (MAX_RESPONSE_BYTES / 1024 / 1024) + "MB 上限"); }
    }

    private String fetchSubscriptionContent(String targetUrl, String userAgent, UserInfoMeta metaOut) throws IOException {
        try {
            return fetchHttpContent(targetUrl, userAgent, null, false, true, metaOut);
        } catch (IOException error) {
            if (!(error instanceof SocketException) && !(error instanceof SocketTimeoutException)
                    && !(error instanceof UnknownHostException) && !(error instanceof EOFException)) throw error;
            return fetchHttpContent(targetUrl, userAgent, findDirectNetwork(), true, true, metaOut);
        }
    }

    /**
     * 通过反射查找具备 NET_CAPABILITY_INTERNET(12) 与 NET_CAPABILITY_NOT_VPN(15) 的底层物理网络，
     * 使无 android.jar 的离线自测（subscription-selftest.py）无需额外网络桩类即可直接编译运行。
     */
    private Object findDirectNetwork() {
        try {
            Class<?> cmClass = Class.forName("android.net.ConnectivityManager");
            Object manager = context.getClass().getMethod("getSystemService", Class.class).invoke(context, cmClass);
            if (manager == null) return null;
            Object active = cmClass.getMethod("getActiveNetwork").invoke(manager);
            if (isDirectNetworkReflective(cmClass, manager, active)) return active;
            Object[] all = (Object[]) cmClass.getMethod("getAllNetworks").invoke(manager);
            if (all != null) {
                for (Object network : all) {
                    if (isDirectNetworkReflective(cmClass, manager, network)) return network;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean isDirectNetworkReflective(Class<?> cmClass, Object manager, Object network) {
        if (network == null) return false;
        try {
            Class<?> netClass = Class.forName("android.net.Network");
            Object caps = cmClass.getMethod("getNetworkCapabilities", netClass).invoke(manager, network);
            if (caps == null) return false;
            java.lang.reflect.Method hasCap = caps.getClass().getMethod("hasCapability", int.class);
            // NetworkCapabilities.NET_CAPABILITY_INTERNET = 12, NET_CAPABILITY_NOT_VPN = 15
            boolean hasInternet = Boolean.TRUE.equals(hasCap.invoke(caps, 12));
            boolean notVpn = Boolean.TRUE.equals(hasCap.invoke(caps, 15));
            return hasInternet && notVpn;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static byte[] readBounded(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int count;
        while ((count = in.read(buffer)) != -1) {
            if (out.size() + count > MAX_RESPONSE_BYTES) throw new ResponseTooLargeException();
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }

    /** FlClash also detects gzip/zlib payloads when Content-Encoding is missing. */
    private static String readSubscriptionBody(HttpURLConnection conn) throws IOException {
        byte[] bytes;
        try (InputStream in = conn.getInputStream()) { bytes = readBounded(in); }
        String encoding = conn.getHeaderField("Content-Encoding");
        String lower = encoding == null ? "" : encoding.toLowerCase(Locale.ROOT);
        boolean gzip = lower.contains("gzip");
        boolean zlib = lower.contains("deflate");
        boolean sniffed = !gzip && !zlib && (lower.isEmpty() || "identity".equals(lower));
        if (sniffed && bytes.length >= 2) {
            int a = bytes[0] & 0xff, b = bytes[1] & 0xff;
            gzip = a == 0x1f && b == 0x8b;
            zlib = a == 0x78 && ((a << 8) | b) % 31 == 0;
        }
        if (gzip || zlib) {
            try (InputStream in = gzip ? new GZIPInputStream(new ByteArrayInputStream(bytes))
                    : new InflaterInputStream(new ByteArrayInputStream(bytes))) {
                bytes = readBounded(in);
            } catch (IOException error) {
                if (!sniffed || error instanceof ResponseTooLargeException) throw error;
            }
        }
        String body = new String(bytes, StandardCharsets.UTF_8);
        return body.startsWith("\uFEFF") ? body.substring(1) : body;
    }

    private static String readBody(HttpURLConnection conn) throws IOException {
        InputStream in = conn.getInputStream();
        try {
            String encoding = conn.getHeaderField("Content-Encoding");
            String lower = encoding == null ? "" : encoding.toLowerCase(Locale.ROOT);
            if (lower.contains("gzip")) {
                in = new GZIPInputStream(in);
            } else if (lower.contains("deflate")) {
                in = new InflaterInputStream(in);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > MAX_RESPONSE_BYTES) {
                    throw new IOException("响应超过 " + (MAX_RESPONSE_BYTES / 1024 / 1024) + "MB 上限");
                }
                out.write(buffer, 0, read);
            }
            String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return body.startsWith("\uFEFF") ? body.substring(1) : body;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {}
        }
    }

    /** Rejects non-HTTP(S) and host-less targets before any socket is opened. */
    static String validateUrl(String raw) throws IOException {
        if (raw == null || raw.trim().isEmpty()) throw new IOException("订阅地址为空");
        URL url;
        try {
            url = new URL(raw.trim());
        } catch (Exception e) {
            throw new IOException("订阅地址不是合法 URL");
        }
        String protocol = url.getProtocol() == null ? "" : url.getProtocol().toLowerCase(Locale.ROOT);
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            throw new IOException("仅支持 http/https 订阅地址");
        }
        if (url.getHost() == null || url.getHost().isEmpty()) throw new IOException("订阅地址缺少主机名");
        if (url.getUserInfo() != null) throw new IOException("订阅地址不能含嵌入式账户口令");
        return url.toString();
    }

    /**
     * Fetch and parse one subscription into the shared node pool.
     *
     * <p>Reads the current preferences first so another instance's nodes are never clobbered, and
     * aborts (keeping the old nodes) when the subscription was deleted while we were fetching.
     */
    public boolean fetchAndParseSubscription(Subscription sub) {
        if (sub == null || sub.url == null || sub.url.trim().isEmpty()) {
            lastError = "订阅地址为空";
            return false;
        }
        String input = sub.url.trim();
        if (input.startsWith(Subscription.LOCAL_URL_PREFIX)) {
            lastError = "本地导入分组请通过重新选择文件更新";
            return false;
        }
        List<Node> parsed = null;
        UserInfoMeta bestMeta = null;
        if (input.regionMatches(true, 0, "http://", 0, 7)
                || input.regionMatches(true, 0, "https://", 0, 8)) {
            IOException failure = null;
            int bestCount = -1;
            for (String userAgent : SUBSCRIPTION_AGENTS) {
                try {
                    UserInfoMeta candidateMeta = new UserInfoMeta();
                    String content = fetchSubscriptionContent(input, userAgent, candidateMeta);
                    List<Node> candidate = parseContentToNodes(content, sub.id, sub.name);
                    int count = 0;
                    for (Node node : candidate) if (node.usable()) count++;
                    if (count > bestCount) { parsed = candidate; bestCount = count; bestMeta = candidateMeta; }
                    // 仅当 HTTP 拒访或解析出 0 个可用节点时才换下一 UA，避免有部分不支持节点时重复拉取翻倍耗时
                    if (count > 0) { parsed = candidate; bestMeta = candidateMeta; break; }
                } catch (IOException error) {
                    failure = error;
                    if (!(error instanceof SubscriptionHttpException)) break;
                    int status = ((SubscriptionHttpException) error).status;
                    if (status != 401 && status != 403 && status != 404
                            && status != 406 && status != 415) break;
                }
            }
            if (parsed == null) {
                String reason = failure instanceof SubscriptionHttpException
                        ? "HTTP " + ((SubscriptionHttpException) failure).status
                        : failure == null ? "IOException" : failure.getClass().getSimpleName();
                lastError = "订阅拉取失败（" + reason + "），已保留原节点";
                Log.w(TAG, "Subscription fetch failed: " + reason);
                return false;
            }
        } else {
            parsed = parseContentToNodes(input, sub.id, sub.name);
        }
        List<Node> usable = new ArrayList<>();
        String firstReject = null;
        for (Node n : parsed) {
            if (n.usable()) usable.add(n);
            else if (firstReject == null) firstReject = n.rejectReason;
        }
        if (usable.isEmpty()) {
            lastError = "「" + sub.name + "」无可用节点"
                    + (firstReject != null ? ": " + firstReject : "（内容为空或格式不支持）");
            Log.w(TAG, "no usable nodes for sub " + sub.name);
            return false;
        }

        synchronized (DB_LOCK) {
            // Deletion race: the subscription may be gone (removed by another instance) while fetching.
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            Subscription target = null;
            for (Subscription s : subs) {
                if (s.id.equals(sub.id)) target = s;
            }
            if (target == null) {
                lastError = "「" + sub.name + "」已在拉取期间被删除";
                load();
                return false;
            }

            List<Node> stored = retainActiveNodes(subs, readNodes(sp));
            // 同订阅刷新时若节点标识与地址未变，保留最近一次实测延迟
            for (Node freshNode : usable) {
                for (Node oldNode : stored) {
                    if (sub.id.equals(oldNode.subId) && freshNode.name.equals(oldNode.name)
                            && freshNode.server.equals(oldNode.server) && freshNode.port == oldNode.port
                            && oldNode.delayMs > 0) {
                        freshNode.delayMs = oldNode.delayMs;
                        freshNode.jitterMs = oldNode.jitterMs;
                        freshNode.delayMode = oldNode.delayMode;
                        break;
                    }
                }
            }
            List<Node> merged = mergeForSubscription(stored, sub.id, usable);

            target.nodeCount = usable.size();
            target.lastUpdated = System.currentTimeMillis();
            if (bestMeta != null) {
                if (bestMeta.usedBytes >= 0) target.usedBytes = bestMeta.usedBytes;
                if (bestMeta.totalBytes > 0) target.totalBytes = bestMeta.totalBytes;
                if (bestMeta.expireEpochSec > 0) target.expireEpochSec = bestMeta.expireEpochSec;
            }
            write(sp, subs, merged);

            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(merged);

            sub.nodeCount = target.nodeCount;
            sub.lastUpdated = target.lastUpdated;
            sub.usedBytes = target.usedBytes;
            sub.totalBytes = target.totalBytes;
            sub.expireEpochSec = target.expireEpochSec;
        }
        lastError = usable.size() < parsed.size()
                ? "「" + sub.name + "」部分节点被拒绝: " + (usable.size()) + "/" + parsed.size() + " 可用"
                : null;
        return true;
    }

    /**
     * 导入本地节点文件内容为独立分组（不把大文件正文存入 SharedPreferences），支持新建或覆盖已有本地分组。
     */
    public LocalImportResult importLocalNodes(String existingSubId, String groupName, String fileName, String content) {
        String cleanFile = sanitizeLocalFileName(fileName);
        String defaultGroup = stripExtension(cleanFile);
        String cleanGroup = (groupName == null || groupName.trim().isEmpty())
                ? (defaultGroup.isEmpty() ? "本地节点" : defaultGroup)
                : groupName.trim();
        if (content == null || content.trim().isEmpty()) {
            lastError = "本地文件内容为空";
            return new LocalImportResult(false, "", cleanGroup, 0, 0, "", "", lastError);
        }

        String targetSubId = (existingSubId != null && !existingSubId.trim().isEmpty())
                ? existingSubId.trim() : UUID.randomUUID().toString();
        List<Node> parsed = parseContentToNodes(content, targetSubId, cleanGroup);
        List<Node> usable = new ArrayList<>();
        String firstReject = null;
        for (Node n : parsed) {
            if (n.usable()) usable.add(n);
            else if (firstReject == null) firstReject = n.rejectReason;
        }
        if (usable.isEmpty()) {
            lastError = "「" + cleanGroup + "」未识别到可用节点"
                    + (firstReject != null ? ": " + firstReject : "（请确认文件为 Clash/sing-box/节点链接）");
            return new LocalImportResult(false, "", cleanGroup, 0, parsed.size(), "", "", lastError);
        }

        synchronized (DB_LOCK) {
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            Subscription target = null;
            for (Subscription s : subs) {
                if (targetSubId.equals(s.id)) {
                    target = s;
                    break;
                }
            }
            if (target == null) {
                target = new Subscription(targetSubId, cleanGroup, Subscription.LOCAL_URL_PREFIX + cleanFile);
                subs.add(target);
            } else {
                if (groupName != null && !groupName.trim().isEmpty()) {
                    target.name = cleanGroup;
                } else {
                    cleanGroup = target.name;
                    // 重新用最终分组名生成一次节点，确保 subName 一致
                    parsed = parseContentToNodes(content, targetSubId, cleanGroup);
                    usable.clear();
                    for (Node n : parsed) if (n.usable()) usable.add(n);
                }
                target.url = Subscription.LOCAL_URL_PREFIX + cleanFile;
                target.enabled = true;
            }

            List<Node> stored = retainActiveNodes(subs, readNodes(sp));
            for (Node freshNode : usable) {
                for (Node oldNode : stored) {
                    if (targetSubId.equals(oldNode.subId) && freshNode.name.equals(oldNode.name)
                            && freshNode.server.equals(oldNode.server) && freshNode.port == oldNode.port
                            && oldNode.delayMs > 0) {
                        freshNode.delayMs = oldNode.delayMs;
                        freshNode.jitterMs = oldNode.jitterMs;
                        freshNode.delayMode = oldNode.delayMode;
                        break;
                    }
                }
            }
            List<Node> merged = mergeForSubscription(stored, targetSubId, usable);
            target.nodeCount = usable.size();
            target.lastUpdated = System.currentTimeMillis();
            write(sp, subs, merged);

            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(merged);
        }

        int skipped = Math.max(0, parsed.size() - usable.size());
        Node first = usable.get(0);
        String msg = "已导入「" + cleanGroup + "」：" + usable.size() + " 个可用节点"
                + (skipped > 0 ? "（跳过 " + skipped + " 个不支持条目）" : "");
        lastError = skipped > 0 ? msg : null;
        return new LocalImportResult(true, targetSubId, cleanGroup, usable.size(), parsed.size(),
                first.name, first.uniqueKey(), msg);
    }

    /** 有界并发刷新全部启用中的远程订阅（自动跳过本地导入文件分组）。 */
    public BatchSyncResult syncAllEnabledSubscriptions() {
        List<Subscription> snapshot = getSubscriptions();
        List<Subscription> remoteTargets = new ArrayList<>();
        int skippedLocal = 0;
        for (Subscription s : snapshot) {
            if (!s.enabled) continue;
            if (s.isLocalFile()) {
                skippedLocal++;
            } else {
                remoteTargets.add(s);
            }
        }
        if (remoteTargets.isEmpty()) {
            return new BatchSyncResult(0, 0, skippedLocal);
        }
        int threads = Math.min(MAX_SYNC_CONCURRENCY, remoteTargets.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Boolean>> futures = new ArrayList<>(remoteTargets.size());
        for (Subscription target : remoteTargets) {
            futures.add(pool.submit((Callable<Boolean>) () -> fetchAndParseSubscription(target)));
        }
        pool.shutdown();
        int succeeded = 0;
        for (Future<Boolean> future : futures) {
            try {
                if (Boolean.TRUE.equals(future.get())) succeeded++;
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException ignored) {
            }
        }
        return new BatchSyncResult(remoteTargets.size(), succeeded, skippedLocal);
    }

    private static String sanitizeLocalFileName(String raw) {
        if (raw == null) return "nodes.txt";
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[\\r\\n\\t]+", " ").trim();
        return name.isEmpty() ? "nodes.txt" : name;
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot).trim() : fileName;
    }

    /**
     * Replaces one subscription's slice of the pool and keeps every other subscription's nodes.
     * Package-visible so the multi-instance merge rule is testable off-device.
     */
    static List<Node> mergeForSubscription(List<Node> stored, String subId, List<Node> fresh) {
        List<Node> merged = new ArrayList<>();
        for (Node n : stored) {
            if (!subId.equals(n.subId)) merged.add(n);
        }
        merged.addAll(fresh);
        return merged;
    }

    /**
     * Maintains the single "Hub" remote config subscription and refreshes it.
     * Used by update flows so Hub configs never overwrite user subscriptions' nodes.
     */
    public boolean importRemoteConfig(String url) {
        String trimmed = url == null ? "" : url.trim();
        if (trimmed.isEmpty()) {
            lastError = "Hub 订阅地址为空";
            return false;
        }
        Subscription hub;
        synchronized (DB_LOCK) {
            if (isHubSyncDisabled()) {
                lastError = "已取消云订阅自动同步；可手动添加 Hub 订阅恢复";
                return false;
            }
            SharedPreferences sp = prefs();
            List<Subscription> subs = readSubscriptions(sp);
            Subscription existing = null;
            for (Subscription s : subs) {
                if (HUB_SUBSCRIPTION_NAME.equals(s.name)) {
                    existing = s;
                    break;
                }
            }
            if (existing == null) {
                existing = new Subscription(UUID.randomUUID().toString(), HUB_SUBSCRIPTION_NAME, trimmed);
                subs.add(existing);
                write(sp, subs, readNodes(sp));
            } else if (!trimmed.equals(existing.url)) {
                existing.url = trimmed;
                write(sp, subs, readNodes(sp));
            }
            subscriptions.clear();
            subscriptions.addAll(subs);
            nodes.clear();
            nodes.addAll(readNodes(sp));
            hub = existing;
        }
        return fetchAndParseSubscription(hub);
    }

    // ---------------------------------------------------------------- parsing

    /**
     * Parses Clash JSON/YAML, base64-wrapped URI lists and plain URI lists.
     * Rejected entries are kept (with a reason) so the UI can explain why a node is unusable.
     */
    public List<Node> parseContentToNodes(String content, String subId, String subName) {
        List<Node> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ProxyConfig.Entry entry : ProxyConfig.parse(content)) {
            // Same name twice would make selection ambiguous; keep them distinct.
            String name = entry.name;
            if (!seen.add(name)) {
                int suffix = 2;
                while (!seen.add(name + " (" + suffix + ")")) suffix++;
                name = name + " (" + suffix + ")";
            }
            result.add(new Node(name, entry.type, entry.server, entry.port, subId, subName,
                    entry.outboundJson, entry.rejectReason));
        }
        return result;
    }
}
