package cn.xianhua.pocketkit.update;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import cn.xianhua.pocketkit.proxy.PocketVpnService;
import cn.xianhua.pocketkit.proxy.ProxyNodeTester;
import cn.xianhua.pocketkit.proxy.ProxyProfileManager;
import cn.xianhua.pocketkit.proxy.ProxyRulesStore;
import cn.xianhua.pocketkit.proxy.ProxyState;
import cn.xianhua.pocketkit.proxy.SpeedTestEngine;
import java.io.IOException;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/**
 * Syncs the cloud proxy rules directly from {@code MetaCubeX/meta-rules-dat} ({@code sing} branch)
 * with multi-CDN/GitHub fallback, and optionally checks the legacy hub subscription on startup.
 *
 * <p>APK updates travel through {@link RepositoryUpdater} and {@link UpdateSheet}.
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

    private static final class RuleSyncOutcome {
        final boolean ok;
        final boolean updated;
        final int entries;
        final String errorMessage;

        RuleSyncOutcome(boolean ok, boolean updated, int entries, String errorMessage) {
            this.ok = ok;
            this.updated = updated;
            this.entries = entries;
            this.errorMessage = errorMessage;
        }
    }

    /**
     * Manual/startup rule sync (and best-effort startup hub-node sync when {@code !manual}).
     * Manual "更新规则" runs directly against {@code MetaCubeX/meta-rules-dat@sing} mirrors so a
     * stale or unreachable legacy hub never blocks rule updates.
     */
    public void check(Context context, boolean manual, UpdateCallback callback) {
        if (!checking.compareAndSet(false, true)) {
            report(context, manual, callback, false, "正在检查更新，请稍候");
            return;
        }
        worker.execute(() -> {
            try {
                boolean configSynced = false;
                if (!manual) {
                    configSynced = syncNodesFromHubBestEffort(context);
                }
                RuleSyncOutcome outcome = syncRulesDirect(context);
                final boolean reloadConfig = configSynced;
                if (configSynced || outcome.updated) {
                    Context appCtx = context.getApplicationContext();
                    main.post(() -> ReloadGuard.triggerIfEligible(
                            reloadConfig,
                            ProxyState.get().getMode(),
                            ProxyState.get().getStatus(),
                            () -> PocketVpnService.reload(appCtx)));
                }
                String result;
                if (outcome.updated) {
                    result = outcome.entries > 0
                            ? "分流规则已更新（" + outcome.entries + " 条）"
                            : "分流规则已更新";
                } else if (outcome.ok) {
                    result = "本地分流规则与云端一致";
                } else {
                    result = outcome.errorMessage.isEmpty()
                            ? "规则同步未成功，继续使用本地规则"
                            : outcome.errorMessage;
                }
                if (configSynced) result = "订阅已同步；" + result;
                String message = result;
                main.post(() -> {
                    if (!alive(context)) return;
                    if (manual) Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                    if (callback != null) callback.onCheckFinished(reloadConfig || outcome.updated, message);
                });
            } catch (Exception error) {
                new ProxyRulesStore(context).recordFailure("云端暂不可达，继续使用原规则");
                report(context, manual, callback, false, "云端暂不可达，继续使用原规则");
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
                RuleSyncOutcome outcome = syncRulesDirect(context);
                if (outcome.updated) {
                    scheduleRuleReloadWhenIdle(context);
                }
            } catch (Exception ignored) {
                new ProxyRulesStore(context).recordFailure("云端暂不可达，继续使用原规则");
            } finally { checking.set(false); }
        });
    }

    private boolean syncNodesFromHubBestEffort(Context context) {
        if (new ProxyProfileManager(context).isHubSyncDisabled()) return false;
        try {
            JSONObject payload = new ProxyRulesStore(context).fetchManifest(DEFAULT_HUB_URL);
            return syncNodes(context, payload);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 当正在并发测速或流量测速时延迟静默规则重载，待测速空闲后再刷新内核配置。 */
    private void scheduleRuleReloadWhenIdle(Context context) {
        Context appCtx = context.getApplicationContext();
        if (!pendingRuleReload.compareAndSet(false, true)) return;
        main.post(() -> tryReloadOrDefer(appCtx, 0));
    }

    /** Pure-Java reload eligibility helper (avoids initializing Android Looper in JVM unit tests). */
    static final class ReloadGuard {
        private ReloadGuard() {
        }

        static boolean isVpnActive(ProxyState.Status status) {
            return status == ProxyState.Status.CONNECTED || status == ProxyState.Status.CONNECTING;
        }

        static boolean triggerIfEligible(
                boolean reloadConfig,
                ProxyState.Mode mode,
                ProxyState.Status status,
                BooleanSupplier reloadAction) {
            if (!reloadConfig && mode != ProxyState.Mode.RULE) {
                return false;
            }
            if (!isVpnActive(status) || reloadAction == null) {
                return false;
            }
            return reloadAction.getAsBoolean();
        }
    }

    private void tryReloadOrDefer(Context appCtx, int attempt) {
        ProxyState state = ProxyState.get();
        if (state.getMode() != ProxyState.Mode.RULE || !ReloadGuard.isVpnActive(state.getStatus())) {
            pendingRuleReload.set(false);
            return;
        }
        if (!ProxyNodeTester.isTestingAny() && !SpeedTestEngine.isTestingAny()) {
            pendingRuleReload.set(false);
            ReloadGuard.triggerIfEligible(
                    false, state.getMode(), state.getStatus(), () -> PocketVpnService.reload(appCtx));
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

    private static boolean isVersionPending(Context context, String configVersion) {
        String local = context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)
                .getString(KEY_CONFIG_VERSION, "");
        return !configVersion.equals(local);
    }

    /**
     * 直接从官方上游 {@code MetaCubeX/meta-rules-dat}（{@code sing} 分支）下载、校验并激活
     * Mihomo Geo ({@code .srs}) 规则包组。
     */
    private RuleSyncOutcome syncRulesDirect(Context context) {
        ProxyRulesStore store = new ProxyRulesStore(context);
        try {
            ProxyRulesStore.PendingSrsBundle pending = store.downloadDirectMetaBundle();
            if (pending == null) {
                store.recordFailure("");
                return new RuleSyncOutcome(true, false, 0, "");
            }
            if (!PocketVpnService.candidateAccepted(context, pending.rules, store.loadDnsFilterOptions())) {
                store.discardSrsBundle(pending);
                String msg = "新规则未通过内核校验，继续使用上一版";
                store.recordFailure(msg);
                return new RuleSyncOutcome(false, false, 0, msg);
            }
            if (!store.commitSrsBundle(pending)) {
                String msg = "规则保存失败，继续使用上一版";
                store.recordFailure(msg);
                return new RuleSyncOutcome(false, false, 0, msg);
            }
            return new RuleSyncOutcome(true, true, pending.totalEntries, "");
        } catch (IOException error) {
            String reason = error.getMessage();
            if (reason == null || reason.isEmpty() || reason.contains("://")) {
                reason = "云端暂不可达，继续使用原规则";
            }
            store.recordFailure(reason);
            return new RuleSyncOutcome(false, false, 0, reason);
        }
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
