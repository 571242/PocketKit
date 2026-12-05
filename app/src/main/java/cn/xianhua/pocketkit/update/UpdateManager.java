package cn.xianhua.pocketkit.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import cn.xianhua.pocketkit.proxy.PocketVpnService;
import cn.xianhua.pocketkit.proxy.ProxyNodeTester;
import cn.xianhua.pocketkit.proxy.ProxyProfileManager;
import cn.xianhua.pocketkit.proxy.ProxyRules;
import cn.xianhua.pocketkit.proxy.ProxyRulesStore;
import cn.xianhua.pocketkit.proxy.ProxyState;
import cn.xianhua.pocketkit.proxy.SpeedTestEngine;
import java.io.IOException;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Syncs the cloud proxy rules (and the hub's own subscription) from the author's host.
 *
 * <p>APK updates no longer travel through this host — see {@link RepositoryUpdater} and
 * {@link UpdateSheet}; the small free host only carries the rule bundle now.
 */
public final class UpdateManager {
    public static final String DEFAULT_HUB_URL = "https://9876-agqvov42zisdyuvnzmi23lrrw4.instabox.tech/api/check-update";
    private static final String PREF_UPDATE = "pocketkit_cloud_update";
    private static final String KEY_CONFIG_VERSION = "local_proxy_config_version";
    private static final UpdateManager INSTANCE = new UpdateManager();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = new ThreadPoolExecutor(
            0, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final AtomicBoolean checking = new AtomicBoolean();
    private final AtomicBoolean pendingRuleReload = new AtomicBoolean();
    public interface UpdateCallback {
        void onCheckFinished(boolean hasConfigUpdate, String message);
    }
    private UpdateManager() { }
    public static UpdateManager get() { return INSTANCE; }

    /**
     * Manual/timed rule and subscription sync. Never looks for an APK: the release channel is the
     * user's chosen repository, so this host only answers for proxy rules and config.
     */
    public void check(Context context, boolean manual, UpdateCallback callback) {
        if (!checking.compareAndSet(false, true)) {
            report(context, manual, callback, false, "正在检查更新，请稍候");
            return;
        }
        worker.execute(() -> {
            try {
                JSONObject payload = new ProxyRulesStore(context).fetchManifest(DEFAULT_HUB_URL);
                boolean configSynced = syncNodes(context, payload);
                boolean rulesSynced = syncRules(context, payload);
                // One reload for both: nodes and rules share the same live tunnel.
                if (configSynced || rulesSynced) {
                    main.post(() -> {
                        if (configSynced || ProxyState.get().getMode() == ProxyState.Mode.RULE) {
                            PocketVpnService.reload(context.getApplicationContext());
                        }
                    });
                }
                String result = rulesSynced ? "分流规则已更新"
                        : new ProxyRulesStore(context).getLastError().isEmpty()
                        ? "本地分流规则与云端一致" : "规则同步未成功，继续使用本地规则";
                if (configSynced) result = "订阅已同步；" + result;
                else if (hasPendingNodeSync(context, payload)) result = "订阅同步未成功，已保留原配置；" + result;
                String message = result;
                main.post(() -> {
                    if (!alive(context)) return;
                    if (manual) Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                    if (callback != null) callback.onCheckFinished(configSynced || rulesSynced, message);
                });
            } catch (Exception error) {
                // URLs and native/parser messages can contain subscription credentials.
                new ProxyRulesStore(context).recordFailure("规则清单获取失败，继续使用本地规则");
                report(context, manual, callback, false, "规则清单获取失败，继续使用本地规则");
            } finally { checking.set(false); }
        });
    }

    /**
     * Silent cloud-rule check, used by the 15-minute VPN timer. Never shows a dialog or a toast and
     * never touches the node selection: a failure only leaves a status line behind.
     */
    public void checkRules(Context context) {
        if (!checking.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                JSONObject payload = new ProxyRulesStore(context).fetchManifest(DEFAULT_HUB_URL);
                boolean synced = syncRules(context, payload);
                if (synced) {
                    scheduleRuleReloadWhenIdle(context);
                }
            } catch (Exception ignored) {
                new ProxyRulesStore(context).recordFailure("云端暂不可达，继续使用原规则");
            } finally { checking.set(false); }
        });
    }

    /** 当正在并发测速或流量测速时延迟静默规则重载，待测速空闲后再刷新内核配置。 */
    private void scheduleRuleReloadWhenIdle(Context context) {
        Context appCtx = context.getApplicationContext();
        if (!pendingRuleReload.compareAndSet(false, true)) return;
        main.post(() -> tryReloadOrDefer(appCtx, 0));
    }

    private void tryReloadOrDefer(Context appCtx, int attempt) {
        if (ProxyState.get().getMode() != ProxyState.Mode.RULE) {
            pendingRuleReload.set(false);
            return;
        }
        if (!ProxyNodeTester.isTestingAny() && !SpeedTestEngine.isTestingAny()) {
            pendingRuleReload.set(false);
            PocketVpnService.reload(appCtx);
            return;
        }
        if (attempt >= 30) {
            pendingRuleReload.set(false);
            return;
        }
        main.postDelayed(() -> tryReloadOrDefer(appCtx, attempt + 1), 2000L);
    }

    /** Existing behaviour: the Hub subscription only replaces its own nodes in the pool. */
    private boolean syncNodes(Context context, JSONObject payload) {
        String configVersion = payload.optString("configVersion", "");
        String configUrl = payload.optString("proxyConfigUrl", "");
        if (configVersion.isEmpty() || !isVersionPending(context, configVersion)) return false;
        if (configUrl.isEmpty()) return false;
        try {
            if (!isHttps(configUrl)) throw new IllegalArgumentException("Unencrypted config URL");
            ProxyProfileManager profiles = new ProxyProfileManager(context);
            if (profiles.isHubSyncDisabled() || !profiles.importRemoteConfig(configUrl)) return false;
            ProxyState state = ProxyState.get();
            state.init(context);
            boolean validSelection = false;
            for (ProxyProfileManager.Node node : profiles.getNodes()) {
                if (node.usable() && node.name.equals(state.getSelectedProxy())) { validSelection = true; break; }
            }
            if (!validSelection) for (ProxyProfileManager.Node node : profiles.getNodes()) {
                if (node.usable()) { state.setSelectedProxy(node.name, context); break; }
            }
            context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CONFIG_VERSION, configVersion).apply();
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    private boolean hasPendingNodeSync(Context context, JSONObject payload) {
        String configVersion = payload.optString("configVersion", "");
        return !new ProxyProfileManager(context).isHubSyncDisabled()
                && !configVersion.isEmpty() && !payload.optString("proxyConfigUrl", "").isEmpty()
                && isVersionPending(context, configVersion);
    }

    private static boolean isVersionPending(Context context, String configVersion) {
        String local = context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)
                .getString(KEY_CONFIG_VERSION, "");
        return !configVersion.equals(local);
    }

    /**
     * 下载、校验并激活云端 V2 Mihomo Geo ({@code .srs}) 规则包组。
     *
     * <p>优先识别 {@code rulesV2SchemaVersion == 2} 与 {@code rulesV2Files} 清单；若服务端仅提供旧版 V1
     * JSON 规则且无 V2 字段，则保持当前内置/已激活 {@code .srs} 核心包不被旧格式覆盖。
     *
     * @return 仅当成功提交新版规则集时返回 true
     */
    private boolean syncRules(Context context, JSONObject payload) {
        ProxyRulesStore store = new ProxyRulesStore(context);
        store.recordUpstreams(payload);

        if (payload.optInt("rulesV2SchemaVersion", 0) != ProxyRules.SCHEMA_VERSION_V2
                || !payload.has("rulesV2Files")) {
            // 服务端未开启 V2 .srs 下发时，安全保持随包内置或当前已激活的 Mihomo Geo (.srs)
            return false;
        }
        if (payload.optLong("rulesV2MinAppCode", 0) > cn.xianhua.pocketkit.BuildConfig.VERSION_CODE) {
            store.recordFailure("新规则需要升级应用，继续使用原规则");
            return false;
        }
        String version = payload.optString("rulesV2Version", "").trim();
        String announced = payload.optString("rulesV2Sha256", "").trim();
        if (!ProxyRules.versionsAgree(version, announced)) {
            store.recordFailure("规则版本信息不一致，继续使用上一版");
            return false;
        }
        String effectiveSha = announced.isEmpty() ? version : announced;

        Map<String, String> expectedTagShas = extractV2TagShas(payload.optJSONArray("rulesV2Files"));
        if (store.hasVerifiedV2Rules(effectiveSha, expectedTagShas)) {
            store.recordFailure("");
            return false;
        }
        try {
            ProxyRulesStore.PendingSrsBundle pending = store.downloadSrsBundle(DEFAULT_HUB_URL, payload);
            if (!PocketVpnService.candidateAccepted(context, pending.rules)) {
                store.recordFailure("新规则未通过内核校验，继续使用上一版");
                return false;
            }
            if (!store.commitSrsBundle(pending)) {
                store.recordFailure("规则保存失败，继续使用上一版");
                return false;
            }
            return true;
        } catch (IOException error) {
            String reason = error.getMessage();
            store.recordFailure(reason == null || reason.isEmpty() ? "规则下载失败，继续使用上一版" : reason);
            return false;
        }
    }

    private static Map<String, String> extractV2TagShas(JSONArray filesArr) {
        Map<String, String> map = new LinkedHashMap<>();
        if (filesArr == null) return map;
        for (int i = 0; i < filesArr.length(); i++) {
            JSONObject item = filesArr.optJSONObject(i);
            if (item == null) continue;
            String tag = item.optString("tag", "").trim();
            String sha = item.optString("sha256", "").trim();
            if (!tag.isEmpty() && ProxyRules.isSha256Hex(sha)) {
                map.put(tag, sha);
            }
        }
        return map;
    }

    private static boolean alive(Context context) {
        return !(context instanceof Activity) || (!((Activity) context).isFinishing() && !((Activity) context).isDestroyed());
    }
    private static boolean isHttps(String value) {
        try { URL url = new URL(value); return "https".equals(url.getProtocol()) && !url.getHost().isEmpty() && url.getUserInfo() == null; }
        catch (Exception ignored) { return false; }
    }
    private void report(Context context, boolean manual, UpdateCallback callback, boolean config, String message) {
        main.post(() -> {
            if (!alive(context)) return;
            if (manual) Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
            if (callback != null) callback.onCheckFinished(config, message);
        });
    }
}
