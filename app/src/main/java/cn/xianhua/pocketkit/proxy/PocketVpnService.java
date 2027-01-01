package cn.xianhua.pocketkit.proxy;

import android.app.*;
import android.app.Notification;
import android.content.*;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.VpnService;
import android.os.*;
import android.system.OsConstants;
import android.widget.Toast;
import cn.xianhua.pocketkit.R;
import cn.xianhua.pocketkit.ServiceStartGuard;
import cn.xianhua.pocketkit.update.UpdateManager;
import io.nekohasekai.libbox.*;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Owns the TUN and a real sing-box core. A failed core must never leave a black-hole VPN. */
public final class PocketVpnService extends VpnService {
    private static final String CHANNEL_ID = "pocketkit_proxy_channel";
    private static final int NOTIFICATION_ID = 2026;
    public static final String ACTION_START = "cn.xianhua.pocketkit.proxy.START";
    public static final String ACTION_STOP = "cn.xianhua.pocketkit.proxy.STOP";
    private static final String ACTION_RELOAD = "cn.xianhua.pocketkit.proxy.RELOAD";
    /** Silent cloud-rule check while the tunnel stays up; the timer dies with the service. */
    private static final long RULES_CHECK_INTERVAL_MS = TimeUnit.MINUTES.toMillis(15);
    /** 主内核额外注册用于并发 HTTP 204 测速的候选出站上限，避免超大订阅拖慢主连接启动。 */
    private static final int MAX_POOL_PROBES = 120;
    /** Maximum time onDestroy waits for worker teardown before running direct fallback cleanup. */
    static final long DESTROY_WAIT_TIMEOUT_MS = 2_000L;
    /** Minimum interval between non-forced foreground notification updates. */
    static final long NOTIFICATION_UPDATE_INTERVAL_MS = 2_000L;
    /** Bounded retry budget when syncing Clash API right after core.startOrReloadService(). */
    static final int CLASH_SYNC_MAX_ATTEMPTS = 5;
    static final long[] CLASH_SYNC_BACKOFF_MS = {25L, 50L, 100L, 200L};
    private static final String NODE_TAG_PREFIX = "node_";
    private static final int NODE_TAG_HASH_BYTES = 8;
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final String PLACEHOLDER_OUTBOUND_JSON =
            "{\"type\":\"trojan\",\"server\":\"127.0.0.1\",\"server_port\":443,\"password\":\"check\"}";

    /**
     * Derives a deterministic, URL- and ASCII-safe outbound tag from a node's {@code uniqueKey()}.
     * Format: {@code node_<16 lowercase SHA-256 hex chars>}.
     */
    static String stableNodeTag(String uniqueKey) {
        String normalized = uniqueKey == null ? "" : uniqueKey;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(normalized.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[NODE_TAG_PREFIX.length() + NODE_TAG_HASH_BYTES * 2];
            NODE_TAG_PREFIX.getChars(0, NODE_TAG_PREFIX.length(), out, 0);
            int pos = NODE_TAG_PREFIX.length();
            for (int i = 0; i < NODE_TAG_HASH_BYTES; i++) {
                int b = digest[i] & 0xFF;
                out[pos++] = HEX_DIGITS[b >>> 4];
                out[pos++] = HEX_DIGITS[b & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static boolean isReservedOutboundTag(String tag) {
        return tag == null || tag.isEmpty()
                || "direct".equals(tag)
                || "proxy".equals(tag)
                || ProxyConfig.AUTO_SELECT_TAG.equals(tag);
    }

    /**
     * Resolves rare hash collisions or reserved candidate tags with a deterministic numeric suffix.
     */
    static String resolveUniqueNodeTag(String candidateBase, Set<String> usedTags) {
        String base = isReservedOutboundTag(candidateBase)
                ? NODE_TAG_PREFIX + (candidateBase == null || candidateBase.isEmpty() ? "fallback" : candidateBase)
                : candidateBase;
        if (!isReservedOutboundTag(base) && (usedTags == null || !usedTags.contains(base))) {
            return base;
        }
        int suffix = 2;
        while (true) {
            String candidate = base + "_" + suffix;
            if (!isReservedOutboundTag(candidate) && (usedTags == null || !usedTags.contains(candidate))) {
                return candidate;
            }
            suffix++;
        }
    }

    static String allocateStableNodeTag(String uniqueKey, Set<String> usedTags) {
        return resolveUniqueNodeTag(stableNodeTag(uniqueKey), usedTags);
    }

    enum PowerTransition {
        NONE,
        PAUSE,
        WAKE
    }

    static PowerTransition decidePowerTransition(
            String action,
            boolean deviceIdle,
            boolean running,
            boolean stopping,
            boolean destroyed,
            boolean currentlyPaused) {
        if (!running || stopping || destroyed || action == null) {
            return PowerTransition.NONE;
        }
        if (Intent.ACTION_SCREEN_ON.equals(action)) {
            return currentlyPaused ? PowerTransition.WAKE : PowerTransition.NONE;
        }
        if (PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED.equals(action)) {
            if (deviceIdle) {
                return currentlyPaused ? PowerTransition.NONE : PowerTransition.PAUSE;
            }
            return currentlyPaused ? PowerTransition.WAKE : PowerTransition.NONE;
        }
        return PowerTransition.NONE;
    }

    static boolean shouldPostNotificationUpdate(
            boolean interactive,
            boolean paused,
            long nowMs,
            long lastPostMs,
            String candidateText,
            String lastText) {
        if (!interactive || paused) return false;
        if (candidateText == null || candidateText.equals(lastText)) return false;
        if (lastPostMs > 0L && (nowMs - lastPostMs) < NOTIFICATION_UPDATE_INTERVAL_MS) return false;
        return true;
    }

    enum StartCommandDecision {
        STOP,
        PROMOTE_AND_STOP_SELF,
        PROMOTE_AND_DEFER_RESTART,
        PROMOTE_AND_IGNORE,
        PROMOTE_AND_START,
        IGNORE
    }

    static StartCommandDecision decideStartCommand(
            String action, boolean destroyed, boolean stopping, boolean running, boolean connecting) {
        if (ACTION_STOP.equals(action) || action == null) {
            return StartCommandDecision.STOP;
        }
        boolean isStart = ACTION_START.equals(action) || VpnService.SERVICE_INTERFACE.equals(action);
        if (isStart) {
            if (destroyed) return StartCommandDecision.PROMOTE_AND_STOP_SELF;
            if (stopping) return StartCommandDecision.PROMOTE_AND_DEFER_RESTART;
            if (running || connecting) return StartCommandDecision.PROMOTE_AND_IGNORE;
            return StartCommandDecision.PROMOTE_AND_START;
        }
        if (destroyed || stopping || !ACTION_RELOAD.equals(action)) {
            return StartCommandDecision.IGNORE;
        }
        return StartCommandDecision.PROMOTE_AND_START;
    }

    static boolean shutdownWorkerAndAwait(
            ExecutorService executor, Runnable closeTask, long timeoutMs, Runnable fallbackCleanup) {
        boolean submitted = false;
        try {
            executor.execute(closeTask);
            submitted = true;
        } catch (RejectedExecutionException ignored) {
            submitted = false;
        }
        executor.shutdown();
        boolean terminated = false;
        if (submitted) {
            try {
                terminated = executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                terminated = false;
            }
        }
        if (!terminated && fallbackCleanup != null) {
            fallbackCleanup.run();
        }
        return terminated;
    }

    /**
     * Binary-split batch validator that isolates invalid outbounds in O(log N) checks
     * while preserving insertion order and honoring cancellation between splits.
     */
    static Map<String, String> filterValidOutbounds(
            Map<String, String> candidates,
            Predicate<Map<String, String>> batchValidator,
            BooleanSupplier cancelled) {
        Map<String, String> valid = new LinkedHashMap<>();
        if (candidates == null || candidates.isEmpty() || batchValidator == null) {
            return valid;
        }
        if (cancelled != null && cancelled.getAsBoolean()) {
            return valid;
        }
        List<Map.Entry<String, String>> entries = new ArrayList<>(candidates.entrySet());
        filterValidOutboundsRange(entries, 0, entries.size(), batchValidator, cancelled, valid);
        return valid;
    }

    private static void filterValidOutboundsRange(
            List<Map.Entry<String, String>> entries,
            int start,
            int end,
            Predicate<Map<String, String>> batchValidator,
            BooleanSupplier cancelled,
            Map<String, String> validOut) {
        if (start >= end || (cancelled != null && cancelled.getAsBoolean())) {
            return;
        }
        Map<String, String> batch = new LinkedHashMap<>(end - start);
        for (int i = start; i < end; i++) {
            Map.Entry<String, String> entry = entries.get(i);
            batch.put(entry.getKey(), entry.getValue());
        }
        boolean valid = batchValidator.test(batch);
        if (cancelled != null && cancelled.getAsBoolean()) {
            return;
        }
        if (valid) {
            validOut.putAll(batch);
            return;
        }
        if (end - start <= 1) {
            return;
        }
        int mid = start + (end - start) / 2;
        filterValidOutboundsRange(entries, start, mid, batchValidator, cancelled, validOut);
        filterValidOutboundsRange(entries, mid, end, batchValidator, cancelled, validOut);
    }

    private static boolean checkConfigBatch(Supplier<String> configBuilder) {
        try {
            Libbox.checkConfig(configBuilder.get());
            return true;
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    private static boolean coreInitialized;
    private static final Object CORE_LOCK = new Object();
    private static final AtomicInteger SERVICE_EPOCH = new AtomicInteger();
    private static volatile PocketVpnService coreOwner;
    private static final Set<AtomicBoolean> activeTempProbeCancels = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger coreStartPendingCount = new AtomicInteger();

    /** 主 VPN 运行中或临时测速内核暴露的本机 Clash API 句柄（仅限 127.0.0.1，一次性随机秘钥）。 */
    public static final class ProbeSession {
        public final int port;
        public final String secret;
        private final Map<String, String> nameToTag;
        private final Map<String, String> keyToTag;

        ProbeSession(int port, String secret, Map<String, String> nameToTag) {
            this(port, secret, nameToTag, null);
        }

        ProbeSession(int port, String secret, Map<String, String> nameToTag, Map<String, String> keyToTag) {
            this.port = port;
            this.secret = secret == null ? "" : secret;
            this.nameToTag = nameToTag == null ? Collections.emptyMap() : new LinkedHashMap<>(nameToTag);
            this.keyToTag = keyToTag == null ? Collections.emptyMap() : new LinkedHashMap<>(keyToTag);
        }

        public String tagFor(String nodeName) {
            return nodeName == null ? null : nameToTag.get(nodeName);
        }

        /** 按跨订阅唯一键优先查找测速标签，避免不同订阅同名节点互相遮蔽。 */
        public String tagFor(ProxyProfileManager.Node node) {
            if (node == null) return null;
            String byKey = keyToTag.get(node.uniqueKey());
            if (byKey != null) return byKey;
            return tagFor(node.name);
        }
    }

    private static ProbeSession activeProbeSession;
    private static CommandServer tempProbeCore;
    private static HeadlessProbePlatform tempProbePlatform;
    private static ProbeSession tempProbeSession;

    private int serviceEpoch;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger generation = new AtomicInteger();
    private final Object tunLock = new Object();
    private ParcelFileDescriptor vpnInterface;
    private ProxyPlatform platform;
    private CommandServer core;
    private CommandClient stats;
    private volatile boolean running;
    private volatile boolean unifiedCoreReady;
    private long lastUpload, lastDownload;
    private final TrafficAlertMonitor trafficAlerts = new TrafficAlertMonitor();
    private volatile ProxyState.Mode activeMode;
    private volatile String activeProxy;
    private volatile String activeRulesVersion = "";
    private volatile String activeAdsSrsSha = "";
    private volatile boolean destroyed, stopping;
    /** 关停期间收到新启动请求时暂存动作，彻底释放内核后再补发，避免固定延时丢启动。 */
    private volatile String pendingRestartAction;
    private PowerManager powerManager;
    private volatile boolean screenInteractive = true;
    private volatile boolean corePaused;
    private volatile long lastNotificationAtMs;
    private volatile long lastNotificationPostAtMs;
    private volatile String lastNotificationText = "";
    /** Newest startId seen, so a delayed shutdown cannot stop a start that arrived later. */
    private volatile int lastStartId;

    private final BroadcastReceiver powerStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (action == null) return;
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                screenInteractive = false;
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                screenInteractive = true;
                if (running && !stopping && !destroyed) {
                    if (corePaused) {
                        handlePowerEvent(action, false);
                    } else {
                        main.post(() -> updateNotification(true));
                    }
                }
            } else if (PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED.equals(action)) {
                boolean deviceIdle = powerManager != null && powerManager.isDeviceIdleMode();
                if (running && !stopping && !destroyed) {
                    handlePowerEvent(action, deviceIdle);
                }
            }
        }
    };

    public static boolean start(Context context) {
        if (context == null) return false;
        return ServiceStartGuard.startForegroundService(
                context, new Intent(context, PocketVpnService.class).setAction(ACTION_START)).succeeded();
    }
    public static boolean stop(Context context) {
        if (context == null) return false;
        return ServiceStartGuard.startService(
                context, new Intent(context, PocketVpnService.class).setAction(ACTION_STOP)).succeeded();
    }
    public static boolean reload(Context context) {
        if (context == null) return false;
        ProxyState.Status status = ProxyState.get().getStatus();
        if (status == ProxyState.Status.CONNECTED || status == ProxyState.Status.CONNECTING) {
            return ServiceStartGuard.startService(
                    context, new Intent(context, PocketVpnService.class).setAction(ACTION_RELOAD)).succeeded();
        }
        return false;
    }

    static boolean shouldReloadForRuleMode(
            ProxyState.Mode targetMode,
            String loadedRulesVersion,
            String loadedAdsSha,
            String currentRulesVersion,
            String currentAdsSha) {
        if (targetMode != ProxyState.Mode.RULE) return false;
        String lv = loadedRulesVersion == null ? "" : loadedRulesVersion;
        String la = loadedAdsSha == null ? "" : loadedAdsSha;
        String cv = currentRulesVersion == null ? "" : currentRulesVersion;
        String ca = currentAdsSha == null ? "" : currentAdsSha;
        return !lv.equals(cv) || !la.equals(ca);
    }

    private boolean isRuleFingerprintStale(Context appCtx) {
        ProxyRulesStore store = new ProxyRulesStore(appCtx);
        return shouldReloadForRuleMode(
                ProxyState.Mode.RULE,
                activeRulesVersion,
                activeAdsSrsSha,
                store.getActiveRuleVersionFingerprint(),
                store.getActiveAdsSha256());
    }

    /**
     * 优先通过本机 Clash API 毫秒级热切运行模式（规则/全局/直连），不拆 TUN、不断流；
     * 若当前内核尚未就绪、处于无节点直连模式，或切回规则模式时磁盘规则指纹已变更，则平滑回退至 {@link #reload(Context)}。
     */
    public static void switchModeOrReload(Context context, ProxyState.Mode targetMode) {
        if (context == null || targetMode == null) return;
        ProxyState.Status status = ProxyState.get().getStatus();
        if (status != ProxyState.Status.CONNECTED && status != ProxyState.Status.CONNECTING) return;
        PocketVpnService owner;
        synchronized (CORE_LOCK) {
            owner = coreOwner;
        }
        if (owner == null || !owner.running || !owner.unifiedCoreReady) {
            reload(context);
            return;
        }
        Context appCtx = context.getApplicationContext();
        try {
            owner.worker.execute(() -> {
                boolean ok = false;
                if (owner.running && owner.unifiedCoreReady && !owner.stopping && !owner.destroyed) {
                    ProbeSession session;
                    synchronized (CORE_LOCK) {
                        session = coreOwner == owner ? activeProbeSession : null;
                    }
                    if (session != null) {
                        if (targetMode == ProxyState.Mode.RULE && owner.isRuleFingerprintStale(appCtx)) {
                            reload(appCtx);
                            return;
                        }
                        try {
                            String body = new JSONObject().put("mode", targetMode.coreValue).toString();
                            ok = clashApiRequest(session.port, session.secret, "PATCH", "/configs", body);
                        } catch (Exception ignored) { }
                    }
                }
                if (ok) {
                    owner.activeMode = targetMode;
                    owner.main.post(() -> {
                        if (!owner.running || owner.destroyed) return;
                        owner.updateNotification(true);
                        OutboundIpDetector.refresh();
                        ProxyTileService.requestRefresh(appCtx);
                    });
                } else if (owner.running && !owner.stopping && !owner.destroyed) {
                    reload(appCtx);
                }
            });
        } catch (RejectedExecutionException ignored) {
            reload(appCtx);
        }
    }

    /**
     * 优先通过本机 Clash API 毫秒级热切 selector("proxy") 出站节点（含「自动选优」urltest），
     * 仅打断旧代理连接，国内直连完全不受影响；新导入未入池节点自动回退至 {@link #reload(Context)}。
     */
    public static void switchNodeOrReload(Context context, ProxyProfileManager.Node node, boolean autoSelect) {
        if (context == null) return;
        ProxyState.Status status = ProxyState.get().getStatus();
        if (status != ProxyState.Status.CONNECTED && status != ProxyState.Status.CONNECTING) return;
        PocketVpnService owner;
        synchronized (CORE_LOCK) {
            owner = coreOwner;
        }
        if (owner == null || !owner.running || !owner.unifiedCoreReady) {
            reload(context);
            return;
        }
        String fallbackSelected = node == null && !autoSelect ? ProxyState.get().getSelectedProxy() : null;
        String chosenLabel = autoSelect ? ProxyConfig.AUTO_SELECT_NAME
                : (node != null ? node.name : fallbackSelected);
        Context appCtx = context.getApplicationContext();
        try {
            owner.worker.execute(() -> {
                boolean ok = false;
                if (owner.running && owner.unifiedCoreReady && !owner.stopping && !owner.destroyed) {
                    ProbeSession session;
                    synchronized (CORE_LOCK) {
                        session = coreOwner == owner ? activeProbeSession : null;
                    }
                    if (session != null) {
                        String tag = autoSelect ? ProxyConfig.AUTO_SELECT_TAG
                                : (node != null ? session.tagFor(node) : session.tagFor(fallbackSelected));
                        if (tag != null && !tag.isEmpty()) {
                            try {
                                String body = new JSONObject().put("name", tag).toString();
                                ok = clashApiRequest(session.port, session.secret, "PUT", "/proxies/proxy", body);
                            } catch (Exception ignored) { }
                        }
                    }
                }
                if (ok) {
                    owner.activeProxy = chosenLabel;
                    owner.main.post(() -> {
                        if (!owner.running || owner.destroyed) return;
                        owner.updateNotification(true);
                        OutboundIpDetector.refresh();
                        ProxyTileService.requestRefresh(appCtx);
                    });
                } else if (owner.running && !owner.stopping && !owner.destroyed) {
                    reload(appCtx);
                }
            });
        } catch (RejectedExecutionException ignored) {
            reload(appCtx);
        }
    }

    /** 轻量本机回环 HTTP/1.1 请求（原生支持 PATCH/PUT，规避部分 Android HttpURLConnection 拒收 PATCH）。 */
    private static boolean clashApiRequest(int port, String secret, String method, String path, String jsonBody) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            socket.setSoTimeout(2000);
            byte[] bodyBytes = jsonBody == null ? new byte[0] : jsonBody.getBytes(StandardCharsets.UTF_8);
            StringBuilder header = new StringBuilder();
            header.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            header.append("Host: 127.0.0.1:").append(port).append("\r\n");
            if (secret != null && !secret.isEmpty()) {
                header.append("Authorization: Bearer ").append(secret).append("\r\n");
            }
            header.append("Content-Type: application/json\r\n");
            header.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            header.append("Connection: close\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(header.toString().getBytes(StandardCharsets.UTF_8));
            if (bodyBytes.length > 0) out.write(bodyBytes);
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String statusLine = reader.readLine();
            if (statusLine == null) return false;
            String[] parts = statusLine.split(" ");
            if (parts.length < 2) return false;
            int code = Integer.parseInt(parts[1]);
            return code >= 200 && code < 300;
        } catch (Exception ignored) {
            return false;
        }
    }

    @FunctionalInterface
    interface ClashApiSender {
        boolean send(String method, String path, String jsonBody);
    }

    /**
     * Synchronizes requested routing mode and (in unified mode) selected proxy tag to Clash API
     * right after core startup so persisted {@code cache.db} state never overrides the UI selection.
     */
    static boolean syncClashApiStateAfterStart(
            int port,
            String secret,
            ProxyState.Mode requestedMode,
            boolean useUnified,
            String effectiveSelectedTag,
            BooleanSupplier cancelled) {
        return syncClashApiStateAfterStart(
                requestedMode,
                useUnified,
                effectiveSelectedTag,
                cancelled,
                (method, path, body) -> clashApiRequest(port, secret, method, path, body),
                PocketVpnService::sleepQuietly);
    }

    static boolean syncClashApiStateAfterStart(
            ProxyState.Mode requestedMode,
            boolean useUnified,
            String effectiveSelectedTag,
            BooleanSupplier cancelled,
            ClashApiSender sender,
            LongConsumer sleeper) {
        if (isSyncCancelled(cancelled) || requestedMode == null || sender == null) {
            return false;
        }
        String modeBody;
        try {
            modeBody = new JSONObject().put("mode", requestedMode.coreValue).toString();
        } catch (Exception ignored) {
            return false;
        }
        if (!sendClashApiWithRetry("PATCH", "/configs", modeBody, cancelled, sender, sleeper)) {
            return false;
        }
        if (useUnified) {
            if (isSyncCancelled(cancelled) || effectiveSelectedTag == null || effectiveSelectedTag.isEmpty()) {
                return false;
            }
            String proxyBody;
            try {
                proxyBody = new JSONObject().put("name", effectiveSelectedTag).toString();
            } catch (Exception ignored) {
                return false;
            }
            if (!sendClashApiWithRetry("PUT", "/proxies/proxy", proxyBody, cancelled, sender, sleeper)) {
                return false;
            }
        }
        return !isSyncCancelled(cancelled);
    }

    private static boolean sendClashApiWithRetry(
            String method,
            String path,
            String jsonBody,
            BooleanSupplier cancelled,
            ClashApiSender sender,
            LongConsumer sleeper) {
        for (int attempt = 0; attempt < CLASH_SYNC_MAX_ATTEMPTS; attempt++) {
            if (isSyncCancelled(cancelled)) {
                return false;
            }
            if (sender.send(method, path, jsonBody)) {
                return true;
            }
            if (attempt + 1 < CLASH_SYNC_MAX_ATTEMPTS) {
                if (isSyncCancelled(cancelled)) {
                    return false;
                }
                long delayMs = CLASH_SYNC_BACKOFF_MS[Math.min(attempt, CLASH_SYNC_BACKOFF_MS.length - 1)];
                if (sleeper != null && delayMs > 0L) {
                    sleeper.accept(delayMs);
                }
            }
        }
        return false;
    }

    private static boolean isSyncCancelled(BooleanSupplier cancelled) {
        return (cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted();
    }

    private static void sleepQuietly(long delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** 若主 VPN 已运行且注册了候选出站，直接复用其 Clash API 进行不中断主连接的 HTTP 204 测速。 */
    public static ProbeSession getActiveProbeSession(List<ProxyProfileManager.Node> nodes) {
        synchronized (CORE_LOCK) {
            if (coreOwner == null || !coreOwner.running || activeProbeSession == null) return null;
            if (nodes == null || nodes.isEmpty()) return activeProbeSession;
            for (ProxyProfileManager.Node n : nodes) {
                if (n != null && activeProbeSession.tagFor(n) != null) return activeProbeSession;
            }
            return null;
        }
    }

    /** VPN 未连接时按需启动无 TUN 的本机环回 sing-box 实例，供全协议（含 Hysteria2 QUIC）真连接测速，用完即毁。 */
    public static ProbeSession startTempProbeSession(Context context, Map<String, String> outbounds,
                                                     Map<String, String> nameToTag) {
        return startTempProbeSession(context, outbounds, nameToTag, null);
    }

    /** 支持外部取消令牌的临时测速内核启动；配置校验与二分过滤在 CORE_LOCK 之外执行，避免阻塞主 VPN 启动。 */
    public static ProbeSession startTempProbeSession(Context context, Map<String, String> outbounds,
                                                     Map<String, String> nameToTag,
                                                     AtomicBoolean externalCancel) {
        if (context == null || outbounds == null || outbounds.isEmpty() || nameToTag == null) return null;
        AtomicBoolean cancelToken = externalCancel != null ? externalCancel : new AtomicBoolean(false);
        BooleanSupplier cancelled = () -> cancelToken.get()
                || Thread.currentThread().isInterrupted()
                || coreStartPendingCount.get() > 0
                || (coreOwner != null && coreOwner.running);
        if (cancelled.getAsBoolean()) return null;

        Context appCtx = context.getApplicationContext();
        activeTempProbeCancels.add(cancelToken);
        try {
            synchronized (CORE_LOCK) {
                if (cancelled.getAsBoolean()) return null;
                stopTempProbeSessionLocked();
                try {
                    initializeCore(appCtx);
                } catch (Exception | LinkageError ignored) {
                    return null;
                }
            }

            // 过滤并校验待测出站（在 CORE_LOCK 之外执行），避免单条坏配置导致整批测速内核无法启动或阻塞主连接
            Map<String, String> candidateOutbounds = new LinkedHashMap<>();
            Map<String, String> validOutbounds;
            Map<String, String> validNameToTag = new LinkedHashMap<>();
            int port = findFreeLoopbackPort();
            if (port <= 0 || cancelled.getAsBoolean()) return null;
            String secret = UUID.randomUUID().toString();

            int count = 0;
            for (Map.Entry<String, String> e : outbounds.entrySet()) {
                if (count >= MAX_POOL_PROBES) break;
                candidateOutbounds.put(e.getKey(), e.getValue());
                count++;
            }

            String config;
            try {
                config = ProxyConfig.buildUrlTestConfig(candidateOutbounds, port, secret);
                Libbox.checkConfig(config);
                validOutbounds = candidateOutbounds;
            } catch (Exception | LinkageError batchError) {
                if (cancelled.getAsBoolean()) return null;
                // 先校验空出站基础配置（DNS/Clash API/路由），若基础配置异常则立即中止
                Libbox.checkConfig(ProxyConfig.buildUrlTestConfig(Collections.emptyMap(), port, secret));
                if (cancelled.getAsBoolean()) return null;
                // 整批校验失败时二分过滤坏节点，剔除坏节点保留其余可用节点
                validOutbounds = filterValidOutbounds(
                        candidateOutbounds,
                        batch -> checkConfigBatch(() -> ProxyConfig.buildUrlTestConfig(batch, port, secret)),
                        cancelled);
                if (cancelled.getAsBoolean() || validOutbounds.isEmpty()) return null;
                config = ProxyConfig.buildUrlTestConfig(validOutbounds, port, secret);
                Libbox.checkConfig(config);
            }

            if (cancelled.getAsBoolean()) return null;
            for (Map.Entry<String, String> e : nameToTag.entrySet()) {
                if (validOutbounds.containsKey(e.getValue())) {
                    validNameToTag.put(e.getKey(), e.getValue());
                }
            }
            if (validNameToTag.isEmpty() || cancelled.getAsBoolean()) return null;

            synchronized (CORE_LOCK) {
                if (cancelled.getAsBoolean() || (coreOwner != null && coreOwner.running)) return null;
                stopTempProbeSessionLocked();
                try {
                    HeadlessProbePlatform headless = new HeadlessProbePlatform(appCtx);
                    tempProbePlatform = headless;
                    CommandServer server = new CommandServer(new CommandServerHandler() {
                        public int connectSSHAgent() { return -1; }
                        public SystemProxyStatus getSystemProxyStatus() { return new SystemProxyStatus(); }
                        public void serviceReload() { }
                        public void serviceStop() { }
                        public void setSystemProxyEnabled(boolean enabled) { throw new UnsupportedOperationException(); }
                        public void triggerNativeCrash() { throw new UnsupportedOperationException(); }
                        public void writeDebugMessage(String message) { }
                    }, headless);
                    tempProbeCore = server;
                    server.start();
                    server.startOrReloadService(config, new OverrideOptions());

                    tempProbeSession = new ProbeSession(port, secret, validNameToTag, validNameToTag);
                    return tempProbeSession;
                } catch (Exception | LinkageError ignored) {
                    stopTempProbeSessionLocked();
                    return null;
                }
            }
        } catch (Exception | LinkageError ignored) {
            return null;
        } finally {
            activeTempProbeCancels.remove(cancelToken);
        }
    }

    static void cancelActiveTempProbes() {
        for (AtomicBoolean token : activeTempProbeCancels) {
            token.set(true);
        }
    }

    static Map<String, String> filterTempProbeOutbounds(
            Map<String, String> candidates,
            Predicate<Map<String, String>> batchValidator,
            AtomicBoolean externalCancel) {
        AtomicBoolean cancelToken = externalCancel != null ? externalCancel : new AtomicBoolean(false);
        BooleanSupplier cancelled = () -> cancelToken.get()
                || Thread.currentThread().isInterrupted()
                || coreStartPendingCount.get() > 0
                || (coreOwner != null && coreOwner.running);
        if (cancelled.getAsBoolean()) return Collections.emptyMap();
        activeTempProbeCancels.add(cancelToken);
        try {
            return filterValidOutbounds(candidates, batchValidator, cancelled);
        } finally {
            activeTempProbeCancels.remove(cancelToken);
        }
    }

    static void runWithCoreLockForTest(Runnable action) {
        synchronized (CORE_LOCK) {
            action.run();
        }
    }

    /** 立即关闭并释放无 TUN 临时测速内核。 */
    public static void stopTempProbeSession() {
        cancelActiveTempProbes();
        synchronized (CORE_LOCK) {
            stopTempProbeSessionLocked();
        }
    }

    /** 仅当当前临时测速会话仍为指定实例时才关闭，防止已取消批次的异步清理误关新批次会话。 */
    public static void stopTempProbeSession(ProbeSession expected) {
        if (expected == null) return;
        synchronized (CORE_LOCK) {
            if (tempProbeSession == expected) {
                stopTempProbeSessionLocked();
            }
        }
    }

    private static void stopTempProbeSessionLocked() {
        tempProbeSession = null;
        if (tempProbeCore != null) {
            try { tempProbeCore.closeService(); } catch (Exception | LinkageError ignored) { }
            try { tempProbeCore.close(); } catch (Exception | LinkageError ignored) { }
            tempProbeCore = null;
        }
        if (tempProbePlatform != null) {
            tempProbePlatform.close();
            tempProbePlatform = null;
        }
    }

    private static int findFreeLoopbackPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        } catch (Exception ignored) {
            return 19090;
        }
    }

    /** 在 RULE 模式下通过 sing-box 内核完整校验候选规则（自动结合当前生效的 DNS 过滤选项）。 */
    public static boolean candidateAccepted(Context context, ProxyRules rules) {
        if (context == null || rules == null) return false;
        ProxyRules.DnsFilterOptions dnsFilter = new ProxyRulesStore(context).loadDnsFilterOptions();
        return candidateAccepted(context, rules, dnsFilter);
    }

    /** 在 RULE 模式下通过 sing-box 内核完整校验候选核心规则与可选 DNS 过滤增强包（含磁盘二进制 .srs 规则集）。 */
    public static boolean candidateAccepted(
            Context context, ProxyRules rules, ProxyRules.DnsFilterOptions dnsFilter) {
        if (context == null || rules == null) return false;
        ProxyRules.DnsFilterOptions effectiveFilter = dnsFilter == null
                ? ProxyRules.DnsFilterOptions.DISABLED : dnsFilter;
        synchronized (CORE_LOCK) {
            try {
                initializeCore(context.getApplicationContext());
                // 使用本地占位出站触发规则与 DNS 语法/规则集文件校验，不建立真实外网连接。
                String config = ProxyConfig.buildRuntimeConfigWithPool(
                        PLACEHOLDER_OUTBOUND_JSON,
                        null, "Rule", null, rules, 9090, effectiveFilter);
                Libbox.checkConfig(config);
                return true;
            } catch (Exception | LinkageError error) {
                return false;
            }
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        serviceEpoch = SERVICE_EPOCH.incrementAndGet();
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "代理常驻通知", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        powerManager = getSystemService(PowerManager.class);
        screenInteractive = powerManager == null || powerManager.isInteractive();
        IntentFilter powerFilter = new IntentFilter();
        powerFilter.addAction(Intent.ACTION_SCREEN_OFF);
        powerFilter.addAction(Intent.ACTION_SCREEN_ON);
        powerFilter.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(powerStateReceiver, powerFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(powerStateReceiver, powerFilter);
        }
        platform = new ProxyPlatform(this);
        ProxyState.get().init(this);
    }

    private boolean promoteToForeground(String text, int startId) {
        try {
            Notification notification = notification(text);
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            return true;
        } catch (RuntimeException error) {
            pendingRestartAction = null;
            fail("无法启动前台 VPN 服务，请重新授权后重试", startId);
            return false;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        String action = intent == null ? null : intent.getAction();
        boolean connecting = ProxyState.get().getStatus() == ProxyState.Status.CONNECTING;
        StartCommandDecision decision = decideStartCommand(action, destroyed, stopping, running, connecting);
        if (decision == StartCommandDecision.STOP) {
            pendingRestartAction = null;
            requestStop();
            return START_NOT_STICKY;
        }
        if (decision == StartCommandDecision.IGNORE) {
            return START_NOT_STICKY;
        }
        String foregroundText = (decision == StartCommandDecision.PROMOTE_AND_IGNORE
                && running && !lastNotificationText.isEmpty())
                ? lastNotificationText : "正在启动真实代理内核…";
        if (!promoteToForeground(foregroundText, startId)) {
            return START_NOT_STICKY;
        }
        if (decision == StartCommandDecision.PROMOTE_AND_STOP_SELF) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (decision == StartCommandDecision.PROMOTE_AND_DEFER_RESTART) {
            // 关停未完成时暂存新的启动意向，待 requestStop 释放完内核与 TUN 后立即接续启动
            pendingRestartAction = ACTION_START;
            return START_NOT_STICKY;
        }
        if (decision == StartCommandDecision.PROMOTE_AND_IGNORE) {
            return START_NOT_STICKY;
        }
        int token = generation.incrementAndGet();
        ProxyState.get().setStatus(ProxyState.Status.CONNECTING);
        worker.execute(() -> startCore(token, startId));
        return START_NOT_STICKY;
    }

    private void startCore(int token, int startId) {
        if (token != generation.get()) return;
        coreStartPendingCount.incrementAndGet();
        cancelActiveTempProbes();
        try {
            synchronized (CORE_LOCK) {
                if (token != generation.get()) return;
                stopTempProbeSessionLocked();
                if (coreOwner != null && coreOwner != this) coreOwner.closeCore();
                startCoreLocked(token, startId);
            }
        } finally {
            coreStartPendingCount.decrementAndGet();
        }
    }

    private void startCoreLocked(int token, int startId) {
        if (token != generation.get()) return;
        ProxyState.Mode requestedMode = ProxyState.get().getMode();
        String requestedProxy = ProxyState.get().getSelectedProxy();
        String clashSecret = UUID.randomUUID().toString();
        int foundClashPort = findFreeLoopbackPort();
        int clashPort = foundClashPort > 0 ? foundClashPort : 19090;
        Map<String, String> nameToTag = new LinkedHashMap<>();
        Map<String, String> keyToTag = new LinkedHashMap<>();
        String config;
        boolean useUnified = false;
        String effectiveSelectedTag = null;
        String loadedRulesVersion = "";
        String loadedAdsSha = "";
        try {
            ProxyProfileManager profiles = new ProxyProfileManager(this);
            ProxyRulesStore rulesStore = new ProxyRulesStore(this);
            ProxyRules rules = rulesStore.load();
            ProxyRules.DnsFilterOptions dnsFilter = rulesStore.loadDnsFilterOptions();
            loadedRulesVersion = ProxyRulesStore.ruleVersionFingerprint(rules);
            loadedAdsSha = rulesStore.getActiveAdsSha256();
            initializeCore(this);

            boolean wantAuto = ProxyConfig.AUTO_SELECT_NAME.equals(requestedProxy);
            ProxyProfileManager.Node chosenNode = null;
            if (requestedMode != ProxyState.Mode.DIRECT) {
                chosenNode = profiles.resolveSelectedNode(requestedProxy);
                if (chosenNode == null) {
                    // 触发原有精确不可用/未选择异常提示
                    profiles.buildRuntimeConfig(requestedProxy, requestedMode, clashSecret, rules);
                }
            } else {
                chosenNode = profiles.resolveSelectedNode(requestedProxy);
            }

            // 将全部可用节点（上限 MAX_POOL_PROBES）装入统一 selector("proxy") + urltest("auto") 配置，
            // 实现节点与规则/全局/直连三模式毫秒级热切换，并支持不中断主连接的并发测速。
            Map<String, String> poolOutbounds = new LinkedHashMap<>();
            Map<String, String> candidateNameToTag = new LinkedHashMap<>();
            Map<String, String> candidateKeyToTag = new LinkedHashMap<>();
            String chosenKey = chosenNode == null ? "" : chosenNode.uniqueKey();

            if (chosenNode != null && chosenNode.usable()) {
                String tag = allocateStableNodeTag(chosenNode.uniqueKey(), poolOutbounds.keySet());
                poolOutbounds.put(tag, chosenNode.outboundJson);
                candidateKeyToTag.put(chosenNode.uniqueKey(), tag);
                candidateNameToTag.put(chosenNode.name, tag);
            }
            for (ProxyProfileManager.Node node : profiles.getEnabledNodes()) {
                if (node == null || !node.usable()) continue;
                if (chosenNode != null && chosenKey.equals(node.uniqueKey())) continue;
                if (poolOutbounds.size() >= MAX_POOL_PROBES) break;
                String tag = allocateStableNodeTag(node.uniqueKey(), poolOutbounds.keySet());
                poolOutbounds.put(tag, node.outboundJson);
                if (!candidateKeyToTag.containsKey(node.uniqueKey())) {
                    candidateKeyToTag.put(node.uniqueKey(), tag);
                }
                if (!candidateNameToTag.containsKey(node.name)) {
                    candidateNameToTag.put(node.name, tag);
                }
            }

            if (!poolOutbounds.isEmpty()) {
                String selectedTag = wantAuto ? ProxyConfig.AUTO_SELECT_TAG
                        : (chosenNode != null && candidateKeyToTag.containsKey(chosenKey)
                                ? candidateKeyToTag.get(chosenKey) : poolOutbounds.keySet().iterator().next());
                String unifiedConfig = ProxyConfig.buildUnifiedRuntimeConfig(
                        poolOutbounds, selectedTag, requestedMode.coreValue, clashSecret, rules, clashPort, dnsFilter);
                try {
                    Libbox.checkConfig(unifiedConfig);
                    config = unifiedConfig;
                    useUnified = true;
                    effectiveSelectedTag = selectedTag;
                    nameToTag.putAll(candidateNameToTag);
                    keyToTag.putAll(candidateKeyToTag);
                    nameToTag.put(ProxyConfig.AUTO_SELECT_NAME, ProxyConfig.AUTO_SELECT_TAG);
                } catch (Exception | LinkageError poolError) {
                    BooleanSupplier cancelled = () -> token != generation.get();
                    if (cancelled.getAsBoolean()) return;
                    // 先使用占位出站预检基础规则与 DNS 配置，若规则或 DNS 损坏则立即中止
                    String baseCheckConfig = ProxyConfig.buildRuntimeConfigWithPool(
                            PLACEHOLDER_OUTBOUND_JSON,
                            null, requestedMode.coreValue, clashSecret, rules, clashPort, dnsFilter);
                    Libbox.checkConfig(baseCheckConfig);
                    if (cancelled.getAsBoolean()) return;
                    // 整批校验失败时二分过滤坏节点，尽量保留统一热切换能力
                    Map<String, String> validOutbounds = filterValidOutbounds(
                            poolOutbounds,
                            batch -> checkConfigBatch(() -> ProxyConfig.buildUrlTestConfig(batch, clashPort, clashSecret)),
                            cancelled);
                    if (cancelled.getAsBoolean()) return;
                    if (!validOutbounds.isEmpty()) {
                        String filteredSelected = ProxyConfig.AUTO_SELECT_TAG.equals(selectedTag)
                                ? ProxyConfig.AUTO_SELECT_TAG
                                : (validOutbounds.containsKey(selectedTag)
                                        ? selectedTag : validOutbounds.keySet().iterator().next());
                        String filteredConfig = ProxyConfig.buildUnifiedRuntimeConfig(
                                validOutbounds, filteredSelected, requestedMode.coreValue, clashSecret, rules, clashPort, dnsFilter);
                        Libbox.checkConfig(filteredConfig);
                        config = filteredConfig;
                        useUnified = true;
                        effectiveSelectedTag = filteredSelected;
                        for (Map.Entry<String, String> e : candidateKeyToTag.entrySet()) {
                            if (validOutbounds.containsKey(e.getValue())) keyToTag.put(e.getKey(), e.getValue());
                        }
                        for (Map.Entry<String, String> e : candidateNameToTag.entrySet()) {
                            if (validOutbounds.containsKey(e.getValue())) nameToTag.put(e.getKey(), e.getValue());
                        }
                        nameToTag.put(ProxyConfig.AUTO_SELECT_NAME, ProxyConfig.AUTO_SELECT_TAG);
                    } else if (requestedMode == ProxyState.Mode.DIRECT) {
                        String bareDirect = ProxyConfig.buildRuntimeConfigWithPool(
                                null, null, requestedMode.coreValue, clashSecret, rules, clashPort, dnsFilter);
                        Libbox.checkConfig(bareDirect);
                        config = bareDirect;
                    } else {
                        throw poolError;
                    }
                }
            } else {
                String bareDirect = ProxyConfig.buildRuntimeConfigWithPool(
                        null, null, requestedMode.coreValue, clashSecret, rules, clashPort, dnsFilter);
                Libbox.checkConfig(bareDirect);
                config = bareDirect;
            }
        } catch (Exception | LinkageError error) {
            if (token != generation.get()) return;
            if (running) {
                main.post(() -> {
                    if (token != generation.get()) return;
                    ProxyState.get().restoreSelection(activeMode, activeProxy, this);
                    ProxyState.get().setError("新配置未通过校验，继续使用原连接");
                    ProxyState.get().setStatus(ProxyState.Status.CONNECTED);
                    Toast.makeText(this, "新配置未通过校验，已保留原连接", Toast.LENGTH_LONG).show();
                    updateNotification(true);
                });
            } else {
                fail("请选择有效节点并更新订阅后重试（" + error.getClass().getSimpleName() + "）", startId);
            }
            return;
        }
        try {
            if (token != generation.get()) return;
            closeCore();
            if (token != generation.get()) return;
            core = new CommandServer(new CommandServerHandler() {
                public int connectSSHAgent() { return -1; }
                public SystemProxyStatus getSystemProxyStatus() { return new SystemProxyStatus(); }
                public void serviceReload() { main.post(() -> reload(PocketVpnService.this)); }
                public void serviceStop() { main.post(() -> stop(PocketVpnService.this)); }
                public void setSystemProxyEnabled(boolean enabled) { throw new UnsupportedOperationException(); }
                public void triggerNativeCrash() { throw new UnsupportedOperationException(); }
                public void writeDebugMessage(String message) { }
            }, platform);
            coreOwner = this;
            core.start();
            core.startOrReloadService(config, new OverrideOptions());
            if (token != generation.get()) { closeCore(); return; }
            boolean synced = syncClashApiStateAfterStart(
                    clashPort, clashSecret, requestedMode, useUnified, effectiveSelectedTag,
                    () -> token != generation.get());
            if (token != generation.get()) { closeCore(); return; }
            if (!synced) {
                throw new java.io.IOException("Clash API post-start state sync failed");
            }
            activeMode = requestedMode;
            activeProxy = requestedProxy;
            activeRulesVersion = loadedRulesVersion;
            activeAdsSrsSha = loadedAdsSha;
            activeProbeSession = keyToTag.isEmpty() && nameToTag.isEmpty()
                    ? null : new ProbeSession(clashPort, clashSecret, nameToTag, keyToTag);
            unifiedCoreReady = useUnified;
            running = true;
            main.post(() -> {
                if (token != generation.get()) return;
                ProxyState.get().setError("");
                ProxyState.get().setStatus(ProxyState.Status.CONNECTED);
                updateNotification(true);
                ProxyTileService.requestRefresh(PocketVpnService.this);
                OutboundIpDetector.refresh();
                scheduleRulesCheck();
            });
            startStatistics();
        } catch (Exception | LinkageError error) {
            closeCore();
            if (token == generation.get()) {
                // Native errors can include complete outbound configs; never send credentials to logcat.
                fail("代理内核启动失败：请更新订阅、选择有效节点后重试（" + error.getClass().getSimpleName() + "）", startId);
            }
        }
    }

    // Both callers hold CORE_LOCK. Setup alone never starts a tunnel or a listener.
    private static void initializeCore(Context context) throws Exception {
        if (coreInitialized) return;
        go.Seq.setContext(context.getApplicationContext());
        File dir = new File(context.getFilesDir(), "sing-box");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("Cannot create core directory");
        SetupOptions options = new SetupOptions();
        options.setBasePath(dir.getAbsolutePath());
        options.setWorkingPath(dir.getAbsolutePath());
        options.setTempPath(context.getCacheDir().getAbsolutePath());
        options.setFixAndroidStack(true);
        options.setCommandServerSecret(UUID.randomUUID().toString());
        options.setLogMaxLines(50);
        // 启用 libbox 软内存限制（128 MiB），防止高速下载时 Go 堆暴涨触发国产系统后台查杀
        options.setOomKillerEnabled(true);
        options.setOomMemoryLimit(128L * 1024L * 1024L);
        Libbox.setup(options);
        coreInitialized = true;
    }

    int openTun(TunOptions options) throws Exception {
        if (stopping || destroyed) throw new java.io.IOException("VPN start cancelled");
        if (prepare(this) != null) throw new SecurityException("VPN permission revoked");
        Builder builder = new Builder().setSession("拾用 · " + ProxyState.get().getMode().label).setMtu(options.getMTU());
        boolean hasV4 = false;
        RoutePrefixIterator addresses = options.getInet4Address();
        while (addresses.hasNext()) {
            RoutePrefix address = addresses.next();
            builder.addAddress(address.address(), address.prefix());
            hasV4 = true;
        }
        boolean hasV6 = false;
        addresses = options.getInet6Address();
        while (addresses.hasNext()) {
            RoutePrefix address = addresses.next();
            builder.addAddress(address.address(), address.prefix());
            hasV6 = true;
        }
        // 遵循 sing-box 计算好的排除局域网后的路由段，避免局域网与无效 IPv6 流量白绕 TUN
        if (hasV4) {
            boolean addedV4Route = false;
            RoutePrefixIterator v4Routes = options.getInet4RouteRange();
            if (v4Routes != null) {
                while (v4Routes.hasNext()) {
                    RoutePrefix route = v4Routes.next();
                    builder.addRoute(route.address(), route.prefix());
                    addedV4Route = true;
                }
            }
            if (!addedV4Route) builder.addRoute("0.0.0.0", 0);
        }
        if (hasV6) {
            boolean addedV6Route = false;
            RoutePrefixIterator v6Routes = options.getInet6RouteRange();
            if (v6Routes != null) {
                while (v6Routes.hasNext()) {
                    RoutePrefix route = v6Routes.next();
                    builder.addRoute(route.address(), route.prefix());
                    addedV6Route = true;
                }
            }
            if (!addedV6Route) builder.addRoute("::", 0);
        }
        boolean addedDns = false;
        StringIterator dnsServers = options.getDNSServerAddress();
        if (dnsServers != null) {
            while (dnsServers.hasNext()) {
                String dnsAddr = dnsServers.next();
                if (dnsAddr != null && !dnsAddr.isEmpty()) {
                    builder.addDnsServer(dnsAddr);
                    addedDns = true;
                }
            }
        }
        if (!addedDns) builder.addDnsServer("172.19.0.2");
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false);
        // Core sockets use protect(fd); only user-selected packages bypass this TUN.
        ProxyBypass.apply(ProxyBypass.preferences(this), builder);
        closeTun();
        ParcelFileDescriptor established = builder.establish();
        if (established == null) throw new java.io.IOException("VPN interface unavailable");
        synchronized (tunLock) {
            vpnInterface = established;
        }
        if (stopping || destroyed) { closeTun(); throw new java.io.IOException("VPN start cancelled"); }
        platform.onTunEstablished();
        return established.getFd();
    }

    /**
     * Arms the silent cloud-rule check. Posting the same Runnable re-schedules instead of stacking,
     * and it is only armed from a successful start so the period is counted from connect.
     */
    private void scheduleRulesCheck() {
        main.removeCallbacks(rulesCheck);
        main.postDelayed(rulesCheck, RULES_CHECK_INTERVAL_MS);
    }

    private final Runnable rulesCheck = new Runnable() {
        @Override public void run() {
            if (!running || destroyed) return;
            scheduleRulesCheck();
            UpdateManager.get().checkRules(getApplicationContext());
        }
    };

    private void startStatistics() {
        lastUpload = lastDownload = 0;
        trafficAlerts.resetSession();
        CommandClientOptions options = new CommandClientOptions();
        options.addCommand(Libbox.CommandStatus);
        options.setStatusInterval(TimeUnit.SECONDS.toNanos(1));
        stats = new CommandClient(new CommandClientHandler() {
            public void writeStatus(StatusMessage status) {
                if (!running || !status.getTrafficAvailable()) return;
                long up = status.getUplinkTotal(), down = status.getDownlinkTotal();
                long deltaUp = Math.max(0, up - lastUpload), deltaDown = Math.max(0, down - lastDownload);
                lastUpload = up; lastDownload = down;
                ProxyState.get().updateTraffic(status.getUplink(), status.getDownlink(), deltaUp, deltaDown);
                // 复用既有每秒 1 次状态回调执行 O(1) 流量异常检测（零新增订阅、零新增线程）
                trafficAlerts.onSample(getApplicationContext(), status.getUplink(), status.getDownlink(), up, down);
                long now = SystemClock.elapsedRealtime();
                String candidateText = formatNotificationText();
                if (shouldPostNotificationUpdate(
                        screenInteractive, corePaused, now, lastNotificationPostAtMs, candidateText, lastNotificationText)) {
                    lastNotificationPostAtMs = now;
                    main.post(() -> updateNotification(false));
                }
            }
            public void connected() { }
            public void disconnected(String message) { }
            public void clearLogs() { }
            public void setDefaultLogLevel(int level) { }
            public void initializeClashMode(StringIterator modes, String mode) { }
            public void updateClashMode(String mode) { }
            public void writeConnectionEvents(ConnectionEvents events) { }
            public void writeGroups(OutboundGroupIterator groups) { }
            public void writeLogs(LogIterator logs) { }
            public void writeOutbounds(OutboundGroupItemIterator outbounds) { }
        }, options);
        try { stats.connect(); }
        catch (Exception error) { ProxyState.get().updateTraffic(0, 0, 0, 0); }
    }

    private void closeTun() {
        ParcelFileDescriptor tun;
        synchronized (tunLock) {
            tun = vpnInterface;
            vpnInterface = null;
        }
        if (tun != null) {
            try { tun.close(); } catch (java.io.IOException ignored) { }
        }
    }
    private void closeCore() {
        running = false;
        corePaused = false;
        unifiedCoreReady = false;
        activeRulesVersion = "";
        activeAdsSrsSha = "";
        activeProbeSession = null;
        trafficAlerts.resetSession();
        lastNotificationText = "";
        lastNotificationAtMs = 0L;
        lastNotificationPostAtMs = 0L;
        main.removeCallbacks(rulesCheck);
        if (stats != null) { try { stats.disconnect(); } catch (Exception ignored) { } stats = null; }
        // libbox owns a duplicated descriptor; both native and Java TUN handles must close.
        closeTun();
        if (core != null) {
            try { core.closeService(); } catch (Exception ignored) { }
            try { core.close(); } catch (Exception | LinkageError ignored) { }
            core = null;
        }
        platform.close();
        if (coreOwner == this) coreOwner = null;
    }
    private void fail(String message, int startId) {
        main.post(() -> {
            if (stopping || destroyed || serviceEpoch != SERVICE_EPOCH.get()) return;
            ProxyState.get().setError(message);
            ProxyState.get().setStatus(ProxyState.Status.DISCONNECTED);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
        });
    }
    /** VpnService may remain system-bound: stopSelf alone does not close its TUN. */
    private void requestStop() {
        if (stopping || destroyed) return;
        stopping = true;
        generation.incrementAndGet();
        running = false;
        main.removeCallbacks(rulesCheck);
        ProxyState.get().setStatus(ProxyState.Status.DISCONNECTING);
        worker.execute(() -> {
            synchronized (CORE_LOCK) { closeCore(); }
            main.post(() -> {
                if (destroyed) return;
                stopping = false;
                String pending = pendingRestartAction;
                pendingRestartAction = null;
                if (ACTION_START.equals(pending)) {
                    if (!promoteToForeground("正在启动真实代理内核…", lastStartId)) {
                        if (serviceEpoch == SERVICE_EPOCH.get()) ProxyState.get().setStatus(ProxyState.Status.DISCONNECTED);
                        return;
                    }
                    int reToken = generation.incrementAndGet();
                    ProxyState.get().setStatus(ProxyState.Status.CONNECTING);
                    worker.execute(() -> startCore(reToken, lastStartId));
                    return;
                }
                if (serviceEpoch == SERVICE_EPOCH.get()) ProxyState.get().setStatus(ProxyState.Status.DISCONNECTED);
                ProxyTileService.requestRefresh(PocketVpnService.this);
                stopForeground(STOP_FOREGROUND_REMOVE);
                // Without startId this could tear down a newer ACTION_START that arrived while the
                // shutdown was in flight.
                stopSelf(lastStartId);
            });
        });
    }
    @Override public void onRevoke() {
        pendingRestartAction = null;
        main.post(this::requestStop);
    }
    @Override public void onDestroy() {
        generation.incrementAndGet();
        destroyed = true;
        stopping = true;
        pendingRestartAction = null;
        main.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(powerStateReceiver);
        } catch (IllegalArgumentException ignored) { }
        if (ProxyState.get().getStatus() != ProxyState.Status.DISCONNECTED)
            ProxyState.get().setStatus(ProxyState.Status.DISCONNECTING);
        boolean terminated = shutdownWorkerAndAwait(
                worker,
                () -> {
                    synchronized (CORE_LOCK) { closeCore(); }
                },
                DESTROY_WAIT_TIMEOUT_MS,
                () -> {
                    closeTun();
                    if (platform != null) platform.close();
                });
        if (!terminated) {
            running = false;
            unifiedCoreReady = false;
        }
        if (serviceEpoch == SERVICE_EPOCH.get()) {
            ProxyState.get().setStatus(ProxyState.Status.DISCONNECTED);
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private Notification notification(String text) {
        Intent openIntent = new Intent(this, ProxyActivity.class).putExtra("tool_id", "P01");
        PendingIntent open = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, PocketVpnService.class).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID).setContentTitle("拾用 · " + ProxyState.get().getMode().label)
                .setContentText(text).setSmallIcon(R.drawable.ic_stat_pocketkit)
                .setContentIntent(open)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开连接", stop).setOnlyAlertOnce(true).setOngoing(true).build();
    }
    /** 底层物理默认网络发生真实切换且隧道运行中时，异步重置内核连接状态并重检出口 IP。 */
    void onUnderlyingNetworkChanged() {
        if (!running || stopping || destroyed) return;
        final int token = generation.get();
        main.post(() -> {
            if (token == generation.get() && running && !stopping && !destroyed) {
                OutboundIpDetector.refresh();
            }
        });
        try {
            worker.execute(() -> {
                synchronized (CORE_LOCK) {
                    CommandServer current = core;
                    if (token != generation.get() || !running || stopping || destroyed
                            || current == null || coreOwner != PocketVpnService.this) {
                        return;
                    }
                    try {
                        current.resetNetwork();
                    } catch (Throwable ignored) { }
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void handlePowerEvent(String action, boolean deviceIdle) {
        if (!running || stopping || destroyed) return;
        final int token = generation.get();
        try {
            worker.execute(() -> {
                synchronized (CORE_LOCK) {
                    CommandServer current = core;
                    if (token != generation.get() || !running || stopping || destroyed
                            || current == null || coreOwner != PocketVpnService.this) {
                        return;
                    }
                    PowerTransition transition = decidePowerTransition(
                            action, deviceIdle, running, stopping, destroyed, corePaused);
                    if (transition == PowerTransition.PAUSE) {
                        corePaused = true;
                        try {
                            current.pause();
                        } catch (Throwable ignored) { }
                    } else if (transition == PowerTransition.WAKE) {
                        corePaused = false;
                        try {
                            current.wake();
                        } catch (Throwable ignored) { }
                        main.post(() -> updateNotification(true));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private String formatNotificationText() {
        ProxyState state = ProxyState.get();
        return state.getSelectedProxy() + " · " + state.getMode().label + " ↑ "
                + ProxyState.formatSpeed(state.getUploadSpeedBps()) + " ↓ "
                + ProxyState.formatSpeed(state.getDownloadSpeedBps());
    }

    private void updateNotification(boolean force) {
        if (!running || destroyed) return;
        String text = formatNotificationText();
        long now = SystemClock.elapsedRealtime();
        // 空闲零变化或间隔不足 2 秒时不重复 notify()，避免部分系统对高频常驻通知限流
        if (!force && (text.equals(lastNotificationText) || (now - lastNotificationAtMs < NOTIFICATION_UPDATE_INTERVAL_MS))) {
            return;
        }
        lastNotificationText = text;
        lastNotificationAtMs = now;
        lastNotificationPostAtMs = now;
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(text));
    }

    /** 无 TUN 环回测速专用轻量平台桥接，仅上报物理网卡拓扑，绝不接管系统流量。 */
    private static final class HeadlessProbePlatform implements PlatformInterface {
        private final ConnectivityManager connectivity;
        private volatile InterfaceUpdateListener listener;
        private ConnectivityManager.NetworkCallback callback;

        HeadlessProbePlatform(Context context) {
            this.connectivity = context.getSystemService(ConnectivityManager.class);
        }

        public boolean usePlatformAutoDetectInterfaceControl() { return false; }
        public void autoDetectInterfaceControl(int fd) { }
        public int openTun(TunOptions options) throws Exception { throw new UnsupportedOperationException("Probe session has no TUN"); }
        public boolean useProcFS() { return false; }
        public ConnectionOwner findConnectionOwner(int protocol, String src, int srcPort, String dst, int dstPort) {
            throw new UnsupportedOperationException();
        }

        public synchronized void startDefaultInterfaceMonitor(InterfaceUpdateListener update) {
            listener = update;
            if (connectivity == null) return;
            if (callback == null) {
                callback = new ConnectivityManager.NetworkCallback() {
                    public void onAvailable(Network network) { refreshDefault(); }
                    public void onLost(Network network) { refreshDefault(); }
                    public void onLinkPropertiesChanged(Network network, LinkProperties links) { refreshDefault(); }
                };
                try {
                    connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback);
                } catch (RuntimeException ignored) { callback = null; }
            }
            refreshDefault();
        }

        private void refreshDefault() {
            InterfaceUpdateListener update = listener;
            if (update == null || connectivity == null) return;
            Network chosen = null;
            Network active = connectivity.getActiveNetwork();
            if (usable(active)) chosen = active;
            if (chosen == null) {
                for (Network net : connectivity.getAllNetworks()) {
                    if (usable(net)) { chosen = net; break; }
                }
            }
            if (chosen == null) { update.updateDefaultInterface("", -1, false, false); return; }
            LinkProperties links = connectivity.getLinkProperties(chosen);
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(chosen);
            if (links == null || links.getInterfaceName() == null || caps == null) return;
            try {
                java.net.NetworkInterface ni = java.net.NetworkInterface.getByName(links.getInterfaceName());
                if (ni != null) {
                    update.updateDefaultInterface(ni.getName(), ni.getIndex(),
                            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED), false);
                }
            } catch (Exception ignored) { }
        }

        private boolean usable(Network network) {
            if (network == null || connectivity == null) return false;
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }

        public synchronized void closeDefaultInterfaceMonitor(InterfaceUpdateListener ignored) {
            listener = null;
            if (callback != null && connectivity != null) {
                ConnectivityManager.NetworkCallback prev = callback;
                callback = null;
                try { connectivity.unregisterNetworkCallback(prev); } catch (RuntimeException ignoredErr) { }
            }
        }

        void close() { closeDefaultInterfaceMonitor(null); }

        public NetworkInterfaceIterator getInterfaces() throws Exception {
            List<io.nekohasekai.libbox.NetworkInterface> result = new ArrayList<>();
            if (connectivity != null) {
                for (Network network : connectivity.getAllNetworks()) {
                    if (!usable(network)) continue;
                    LinkProperties links = connectivity.getLinkProperties(network);
                    NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                    if (links == null || links.getInterfaceName() == null || caps == null) continue;
                    java.net.NetworkInterface nativeIf = java.net.NetworkInterface.getByName(links.getInterfaceName());
                    if (nativeIf == null) continue;
                    io.nekohasekai.libbox.NetworkInterface item = new io.nekohasekai.libbox.NetworkInterface();
                    item.setName(nativeIf.getName());
                    item.setIndex(nativeIf.getIndex());
                    item.setMTU(nativeIf.getMTU());
                    int flags = OsConstants.IFF_UP | OsConstants.IFF_RUNNING;
                    if (nativeIf.isLoopback()) flags |= OsConstants.IFF_LOOPBACK;
                    if (nativeIf.isPointToPoint()) flags |= OsConstants.IFF_POINTOPOINT;
                    if (nativeIf.supportsMulticast()) flags |= OsConstants.IFF_MULTICAST;
                    item.setFlags(flags);
                    item.setType(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? Libbox.InterfaceTypeWIFI
                            : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? Libbox.InterfaceTypeCellular
                            : caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? Libbox.InterfaceTypeEthernet : Libbox.InterfaceTypeOther);
                    item.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
                    List<String> addresses = new ArrayList<>(), dns = new ArrayList<>(), gateways = new ArrayList<>();
                    for (LinkAddress address : links.getLinkAddresses()) addresses.add(address.toString());
                    for (java.net.InetAddress address : links.getDnsServers()) dns.add(address.getHostAddress());
                    for (RouteInfo route : links.getRoutes()) if (route.isDefaultRoute() && route.getGateway() != null) gateways.add(route.getGateway().getHostAddress());
                    item.setAddresses(ProxyPlatform.strings(addresses));
                    item.setDNSServer(ProxyPlatform.strings(dns));
                    item.setGateway(ProxyPlatform.strings(gateways));
                    result.add(item);
                }
            }
            Iterator<io.nekohasekai.libbox.NetworkInterface> it = result.iterator();
            return new NetworkInterfaceIterator() {
                public boolean hasNext() { return it.hasNext(); }
                public io.nekohasekai.libbox.NetworkInterface next() { return it.next(); }
            };
        }

        public boolean underNetworkExtension() { return false; }
        public boolean includeAllNetworks() { return false; }
        public LocalDNSTransport localDNSTransport() { return null; }
        public void clearDNSCache() { }
        public WIFIState readWIFIState() { return null; }
        public void registerMyInterface(String name) { }
        public void sendNotification(io.nekohasekai.libbox.Notification notification) { }
        public void cancelNotification(String id, int type) { }
        public void startNeighborMonitor(NeighborUpdateListener listener) { }
        public void closeNeighborMonitor(NeighborUpdateListener listener) { }
        public boolean usePlatformShell() { return false; }
        public boolean usePlatformBridge() { return false; }
        public void checkPlatformShell() { throw new UnsupportedOperationException(); }
        public ShellSession openShellSession(PlatformUser user, String cmd, StringIterator env, String term, int rows, int cols) { throw new UnsupportedOperationException(); }
        public String readSystemSSHHostKey() { throw new UnsupportedOperationException(); }
        public String lookupSFTPServer() { throw new UnsupportedOperationException(); }
        public PlatformUser lookupUser(String name) { throw new UnsupportedOperationException(); }
        public String tailscaleHostname() { return "PocketKit"; }
        public BridgeSession createBridge(BridgeOptions options) { throw new UnsupportedOperationException(); }
    }
}
