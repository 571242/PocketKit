package cn.xianhua.pocketkit.browser;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.http.SslError;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import cn.xianhua.pocketkit.ServiceStartGuard;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Foreground service running inside :script_browser with a persistent WebView profile
 * ("script_browser") shared with ScriptBrowserActivity. Keeps login cookies and storage
 * across sessions and supports START_STICKY recovery when tasks are active.
 */
public final class BrowserTaskService extends Service {
    public static final String ACTION_START_TASK = BrowserTaskCommandRouter.ACTION_START_TASK;
    public static final String ACTION_START_ENABLED = BrowserTaskCommandRouter.ACTION_START_ENABLED;
    public static final String ACTION_STOP_TASK = BrowserTaskCommandRouter.ACTION_STOP_TASK;
    public static final String ACTION_STOP_ALL = BrowserTaskCommandRouter.ACTION_STOP_ALL;
    public static final String EXTRA_TASK_ID = "task_id";

    private static final String CHANNEL = "script-browser-tasks";
    private static final int NOTIFICATION_ID = 8240;
    private static final int MAX_CONCURRENT_TASKS = 4;
    private static final long PAGE_LOAD_TIMEOUT_MS = 45_000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, TaskRunner> runners = new LinkedHashMap<>();

    private BrowserScriptStore store;
    private BrowserScriptBridge bridge;
    private PowerManager.WakeLock wakeLock;
    private long totalExecutions;
    private String lastSummary = "等待加载网页…";
    private String lastForegroundError;
    private boolean destroying;

    public static void startTask(Context context, String taskId) {
        Intent intent = new Intent(context, BrowserTaskService.class)
                .setAction(ACTION_START_TASK)
                .putExtra(EXTRA_TASK_ID, taskId);
        context.startForegroundService(intent);
    }

    public static void startAllEnabled(Context context) {
        Intent intent = new Intent(context, BrowserTaskService.class)
                .setAction(ACTION_START_ENABLED);
        context.startForegroundService(intent);
    }

    public static boolean stopTask(Context context, String taskId) {
        if (context == null) return false;
        Intent intent = new Intent(context, BrowserTaskService.class)
                .setAction(ACTION_STOP_TASK)
                .putExtra(EXTRA_TASK_ID, taskId);
        return ServiceStartGuard.startService(context, intent).succeeded();
    }

    public static void stopAll(Context context) {
        context.stopService(new Intent(context, BrowserTaskService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        BrowserProcessLock.cancelPendingShutdown();
        createChannel();
        try {
            BrowserProcessLock.ensureWebViewProfile();
            store = BrowserScriptStore.getInstance(this);
            bridge = new BrowserScriptBridge(this, store, handler, taskId -> {
                TaskRunner runner = runners.get(taskId);
                if (runner != null) runner.reloadNow();
            });
        } catch (Exception ex) {
            lastSummary = "初始化失败：" + ex.getMessage();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean nullIntent = intent == null;
        String action = nullIntent ? null : intent.getAction();
        String taskId = nullIntent ? null : intent.getStringExtra(EXTRA_TASK_ID);
        BrowserTaskCommandRouter.StartResult result = BrowserTaskCommandRouter.dispatch(
                nullIntent,
                action,
                taskId,
                new BrowserTaskCommandRouter.Host() {
                    @Override public boolean isStoreReady() {
                        return store != null;
                    }

                    @Override public boolean startInForeground() {
                        return BrowserTaskService.this.startInForeground();
                    }

                    @Override public boolean hasActiveRunners() {
                        return !runners.isEmpty();
                    }

                    @Override public void prepareWebViewAndLock() {
                        BrowserProcessLock.ensureWebViewProfile();
                        BrowserProcessLock.setTaskServiceRunning(true);
                    }

                    @Override public void startTask(String targetTaskId) {
                        BrowserTask task = store.findTask(targetTaskId);
                        if (task == null) {
                            store.appendLog("后台任务", "ERR", "找不到指定任务");
                        } else {
                            startRunner(task);
                        }
                    }

                    @Override public void startEnabledTasks() {
                        List<BrowserTask> tasks = store.listTasks();
                        for (BrowserTask task : tasks) {
                            if (task.enabled) startRunner(task);
                        }
                    }

                    @Override public void stopTask(String targetTaskId) {
                        stopRunner(targetTaskId);
                    }

                    @Override public void onForegroundStartBlocked(boolean stickyNullIntent) {
                        handleForegroundStartBlocked(stickyNullIntent);
                    }

                    @Override public void acquireWakeLock() {
                        BrowserTaskService.this.acquireWakeLock();
                    }

                    @Override public void publishState() {
                        BrowserTaskService.this.publishState();
                    }

                    @Override public void stopCleanly() {
                        BrowserTaskService.this.stopCleanly();
                    }
                });
        return result == BrowserTaskCommandRouter.StartResult.STICKY ? START_STICKY : START_NOT_STICKY;
    }

    private void handleForegroundStartBlocked(boolean stickyNullIntent) {
        String detail = (lastForegroundError == null || lastForegroundError.trim().isEmpty())
                ? "系统限制后台启动前台服务"
                : lastForegroundError.trim();
        lastSummary = "系统限制后台启动前台服务";
        if (store != null) {
            String prefix = stickyNullIntent
                    ? "系统回收后自动恢复受限，已停止后台服务（请确认已加入电池优化白名单并开启自启权限）："
                    : "系统限制启动前台服务，已停止后台服务（请确认已加入电池优化白名单并开启自启权限）：";
            store.appendLog("后台任务", "ERR", prefix + detail);
        }
    }

    private void startRunner(BrowserTask task) {
        if (!BrowserUrls.allowed(task.url)) {
            store.appendLog("后台:" + task.name, "ERR", "网址无效，仅支持 HTTP/HTTPS");
            return;
        }
        TaskRunner existing = runners.get(task.id);
        if (existing != null) {
            existing.updateConfig(task);
            existing.reloadNow();
            return;
        }
        if (runners.size() >= MAX_CONCURRENT_TASKS) {
            store.appendLog("后台:" + task.name, "ERR", "最多同时运行 " + MAX_CONCURRENT_TASKS + " 个后台网页任务");
            return;
        }
        TaskRunner runner = new TaskRunner(task);
        if (!runner.start()) {
            return;
        }
        runners.put(task.id, runner);
        store.appendLog("后台:" + task.name, "LOG", "后台任务已启动 (" + task.modeLabel() + ")");
    }

    private void handleRunnerFatalError(TaskRunner runner, RuntimeException error) {
        runner.destroy();
        runners.remove(runner.task.id, runner);
        String detail = describeError(error);
        String err = "WebView 不可用，后台任务已停止：" + detail;
        runner.task.lastError = err;
        store.updateTaskStatus(runner.task.id, runner.task.runCount, System.currentTimeMillis(), null, err);
        store.appendLog("后台:" + runner.task.name, "ERR", err);
        lastSummary = runner.task.name + "：WebView 不可用";
        if (runners.isEmpty()) {
            stopCleanly();
        } else {
            publishState();
        }
    }

    private static String describeError(Throwable error) {
        if (error == null) return "未知错误";
        String msg = error.getMessage();
        if (msg != null && !msg.trim().isEmpty()) return msg.trim();
        return error.getClass().getSimpleName();
    }

    private void stopRunner(String taskId) {
        if (taskId == null) return;
        TaskRunner runner = runners.remove(taskId);
        if (runner != null) {
            runner.destroy();
            store.appendLog("后台:" + runner.task.name, "LOG", "后台任务已停止");
        }
    }

    private void stopCleanly() {
        for (TaskRunner runner : new ArrayList<>(runners.values())) {
            runner.destroy();
        }
        runners.clear();
        BrowserProcessLock.setTaskServiceRunning(false);
        releaseWakeLock();
        if (store != null) {
            store.writeRuntimeState(false, new ArrayList<>(), totalExecutions, "已停止");
        }
        stopSelf();
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketKit:ScriptBrowserWakeLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(12L * 60L * 60L * 1000L);
            }
        } catch (Exception ignored) { }
    }

    private void releaseWakeLock() {
        if (wakeLock != null) {
            try { if (wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
            wakeLock = null;
        }
    }

    private void publishState() {
        List<String> ids = new ArrayList<>(runners.keySet());
        if (store != null) {
            store.writeRuntimeState(!runners.isEmpty(), ids, totalExecutions, lastSummary);
        }
        updateNotification();
    }

    private void createChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "脚本浏览器后台任务", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("脚本浏览器在后台持续挂机执行网页脚本时常驻；可随时查看或停止");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private boolean startInForeground() {
        lastForegroundError = null;
        ServiceStartGuard.Result result = ServiceStartGuard.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        if (result.isBlocked()) {
            lastForegroundError = result.errorMessage();
            return false;
        }
        return true;
    }

    private Notification buildNotification() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Intent open = new Intent(this, cn.xianhua.pocketkit.BrowserScriptsActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 8241, open, flags);

        Intent browser = new Intent(this, cn.xianhua.pocketkit.ScriptBrowserActivity.class);
        browser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent browserPi = PendingIntent.getActivity(this, 8242, browser, flags);

        Intent stop = new Intent(this, BrowserTaskService.class).setAction(ACTION_STOP_ALL);
        PendingIntent stopPi = PendingIntent.getService(this, 8243, stop, flags);

        int count = runners.size();
        String title = count > 0 ? ("脚本挂机运行中（" + count + " 个任务）") : "脚本后台服务准备中";
        String body = lastSummary + (totalExecutions > 0 ? " · 累计执行 " + totalExecutions + " 次" : "");

        return new Notification.Builder(this, CHANNEL)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(content)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_view, "打开浏览器", browserPi).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "全部停止", stopPi).build())
                .build();
    }

    private void updateNotification() {
        if (destroying) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    @Override public void onDestroy() {
        destroying = true;
        for (TaskRunner runner : new ArrayList<>(runners.values())) {
            runner.destroy();
        }
        runners.clear();
        BrowserProcessLock.setTaskServiceRunning(false);
        releaseWakeLock();
        if (store != null) {
            store.writeRuntimeState(false, new ArrayList<>(), totalExecutions, "已停止");
        }
        if (bridge != null) bridge.shutdown();
        handler.removeCallbacksAndMessages(null);
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
        BrowserProcessLock.requestIdleShutdown(this);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private static WebResourceResponse blocked() {
        return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
    }

    private void attachEarlyScripts(WebView view) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) || store == null) return;
        for (BrowserScript s : store.listScripts()) {
            if (!s.enabled || !BrowserScript.RUN_AT_START.equals(BrowserScript.normalizeRunAt(s.runAt))) continue;
            String wrapped = BrowserScript.wrapExecutable("后台预注入:" + s.name, "", buildMatchedGuard(s), true);
            try {
                WebViewCompat.addDocumentStartJavaScript(view, wrapped, Collections.singleton("*"));
            } catch (RuntimeException ignored) { }
        }
    }

    private static String buildMatchedGuard(BrowserScript script) {
        String match = script.match == null ? "*" : script.match.trim();
        if (match.isEmpty() || "*".equals(match) || "*://*/*".equals(match) || "<all_urls>".equals(match)) {
            return script.code == null ? "" : script.code;
        }
        String[] parts = match.split("[,\\n\\r;]+");
        StringBuilder js = new StringBuilder();
        js.append("const __u=location.href.toLowerCase(),__h=location.hostname.toLowerCase();\n");
        js.append("const __pats=").append(new JSONArray(java.util.Arrays.asList(parts)).toString()).append(";\n");
        js.append("let __ok=false;for(const raw of __pats){const p=String(raw||'').trim().toLowerCase();if(!p)continue;");
        js.append("if(p==='*'||p==='*://*/*'||p==='<all_urls>'){__ok=true;break;}");
        js.append("if(!p.includes('://')&&!p.includes('/')){const r=p.startsWith('*.')?p.slice(2):p;if(__h===r||__h.endsWith('.'+r)){__ok=true;break;}}");
        js.append("const rx=new RegExp('^'+p.replace(/[.*+?^${}()|[\\]\\\\]/g,'\\\\$&').replace(/\\\\\\*/g,'.*')+'$');if(rx.test(__u)){__ok=true;break;}}\n");
        js.append("if(!__ok)return;\n");
        js.append(script.code == null ? "" : script.code);
        return js.toString();
    }

    // ---------------------------------------------------------------- runner

    private final class TaskRunner {
        BrowserTask task;

        private final Runnable scheduledCycle = new Runnable() {
            @Override public void run() {
                boolean reloadLoop = BrowserTask.MODE_RELOAD_LOOP.equals(BrowserTask.normalizeMode(task.mode));
                lifecycle.onScheduledCycleTimer(reloadLoop);
            }
        };

        private final Runnable loadTimeout = () -> this.lifecycle.onLoadTimeout();

        private final Runnable renderRecovery = () -> this.lifecycle.onRenderRecoveryTimer();

        private final BrowserTaskRunnerLifecycle<WebView> lifecycle = new BrowserTaskRunnerLifecycle<>(
                new BrowserTaskRunnerLifecycle.Host<>() {
                    @Override public WebView createWebView() {
                        return TaskRunner.this.createWebView();
                    }

                    @Override public void destroyWebView(WebView old) {
                        TaskRunner.this.destroyWebView(old);
                    }

                    @Override public void loadTargetUrl(WebView targetView) {
                        targetView.onResume();
                        targetView.resumeTimers();
                        targetView.loadUrl(task.url);
                    }

                    @Override public void executeScript(WebView targetView, int myCycle) {
                        TaskRunner.this.executeScript(targetView, myCycle);
                    }

                    @Override public void cancelScheduledCycle() {
                        handler.removeCallbacks(scheduledCycle);
                    }

                    @Override public void scheduleNextCycle() {
                        TaskRunner.this.scheduleNext();
                    }

                    @Override public void cancelLoadTimeout() {
                        handler.removeCallbacks(loadTimeout);
                    }

                    @Override public void scheduleLoadTimeout() {
                        handler.postDelayed(loadTimeout, PAGE_LOAD_TIMEOUT_MS);
                    }

                    @Override public void cancelRenderRecovery() {
                        handler.removeCallbacks(renderRecovery);
                    }

                    @Override public void scheduleRenderRecovery(long delayMs) {
                        handler.postDelayed(renderRecovery, delayMs);
                    }

                    @Override public void onPageFinishedFlushCookies() {
                        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
                    }

                    @Override public void onLoadTimeout() {
                        String err = "页面加载超时（" + (PAGE_LOAD_TIMEOUT_MS / 1000) + "s）";
                        task.lastError = err;
                        store.updateTaskStatus(task.id, task.runCount, System.currentTimeMillis(), null, err);
                        store.appendLog("后台:" + task.name, "ERR", err);
                        lastSummary = task.name + "：" + err;
                        publishState();
                    }

                    @Override public void onSslError() {
                        String err = "证书校验失败，已阻止";
                        task.lastError = err;
                        store.updateTaskStatus(task.id, task.runCount, System.currentTimeMillis(), null, err);
                        store.appendLog("后台:" + task.name, "ERR", err);
                    }

                    @Override public void onMainFrameError(String desc) {
                        task.lastError = desc;
                        store.updateTaskStatus(task.id, task.runCount, System.currentTimeMillis(), null, desc);
                        store.appendLog("后台:" + task.name, "ERR", desc);
                        lastSummary = task.name + "：加载失败";
                        publishState();
                    }

                    @Override public void onRenderProcessGone(long recoveryDelayMs) {
                        store.appendLog("后台:" + task.name, "ERR",
                                "网页渲染进程重启，" + (recoveryDelayMs / 1000L) + "秒后恢复");
                    }

                    @Override public void onWebViewInitFailedOnStart(RuntimeException error) {
                        String err = "WebView 初始化失败：" + describeError(error);
                        task.lastError = err;
                        store.updateTaskStatus(task.id, task.runCount, System.currentTimeMillis(), null, err);
                        store.appendLog("后台:" + task.name, "ERR", err);
                        lastSummary = task.name + "：WebView 初始化失败";
                    }

                    @Override public void onWebViewRecoveryRetryScheduled(
                            int attempt, int maxAttempts, long delayMs, RuntimeException error) {
                        String err = "WebView 重建失败（" + attempt + "/" + maxAttempts + "），"
                                + (delayMs / 1000L) + "秒后重试：" + describeError(error);
                        task.lastError = err;
                        store.updateTaskStatus(task.id, task.runCount, System.currentTimeMillis(), null, err);
                        store.appendLog("后台:" + task.name, "ERR", err);
                        lastSummary = task.name + "：等待重建 WebView";
                        publishState();
                    }

                    @Override public void onWebViewRecoveryExhausted(RuntimeException error) {
                        handleRunnerFatalError(TaskRunner.this, error);
                    }
                });

        TaskRunner(BrowserTask task) {
            this.task = task;
        }

        void updateConfig(BrowserTask updated) {
            this.task = updated;
        }

        boolean start() {
            return lifecycle.start();
        }

        void reloadNow() {
            lifecycle.reloadNow();
        }

        private void scheduleNext() {
            if (lifecycle.isDisposed()) return;
            handler.removeCallbacks(scheduledCycle);
            long delayMs = BrowserTask.clampInterval(task.intervalSec) * 1000L;
            handler.postDelayed(scheduledCycle, delayMs);
        }

        private void executeScript(WebView targetView, int myCycle) {
            if (lifecycle.isDisposed() || targetView == null) return;
            BrowserTask latest = store.findTask(task.id);
            if (latest != null) {
                task.name = latest.name;
                task.url = latest.url;
                task.scriptId = latest.scriptId;
                task.inlineCode = latest.inlineCode;
                task.mode = latest.mode;
                task.intervalSec = latest.intervalSec;
            }
            String code = resolveCode();
            if (code.trim().isEmpty()) {
                task.runCount++;
                task.lastRunAt = System.currentTimeMillis();
                task.lastResult = "保活心跳正常（无附加脚本）";
                task.lastError = "";
                totalExecutions++;
                lastSummary = task.name + "：" + task.lastResult;
                store.updateTaskStatus(task.id, task.runCount, task.lastRunAt, task.lastResult, "");
                publishState();
                scheduleNext();
                return;
            }
            String wrapped = BrowserScript.wrapExecutable("后台:" + task.name, task.id, code, true);
            targetView.evaluateJavascript(wrapped, value -> {
                if (!lifecycle.isScriptResultCurrent(myCycle)) return;
                task.runCount++;
                task.lastRunAt = System.currentTimeMillis();
                task.lastError = "";
                task.lastResult = "已执行（第 " + task.runCount + " 次）";
                totalExecutions++;
                lastSummary = task.name + " · 第 " + task.runCount + " 次";
                store.updateTaskStatus(task.id, task.runCount, task.lastRunAt, task.lastResult, "");
                publishState();
                scheduleNext();
            });
        }

        private String resolveCode() {
            StringBuilder sb = new StringBuilder();
            if (task.scriptId != null && !task.scriptId.trim().isEmpty()) {
                BrowserScript linked = store.findScript(task.scriptId.trim());
                if (linked != null && linked.code != null && !linked.code.trim().isEmpty()) {
                    sb.append(linked.code).append('\n');
                }
            }
            if (task.inlineCode != null && !task.inlineCode.trim().isEmpty()) {
                sb.append(task.inlineCode);
            }
            return sb.toString();
        }

        @SuppressLint("SetJavaScriptEnabled")
        private WebView createWebView() {
            WebView wv = new WebView(BrowserTaskService.this);
            try {
                WebSettings s = wv.getSettings();
                s.setJavaScriptEnabled(true);
                s.setDomStorageEnabled(true);
                s.setDatabaseEnabled(true);
                s.setCacheMode(WebSettings.LOAD_DEFAULT);
                s.setAllowFileAccess(false);
                s.setAllowContentAccess(false);
                s.setAllowFileAccessFromFileURLs(false);
                s.setAllowUniversalAccessFromFileURLs(false);
                s.setGeolocationEnabled(false);
                s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
                s.setSafeBrowsingEnabled(true);
                s.setMediaPlaybackRequiresUserGesture(false);
                s.setJavaScriptCanOpenWindowsAutomatically(false);
                s.setSupportMultipleWindows(false);
                s.setUseWideViewPort(true);
                s.setLoadWithOverviewMode(true);
                JSONObject settings = store.readSettings();
                CookieManager.getInstance().setAcceptCookie(true);
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, settings.optBoolean("allowThirdPartyCookies", true));
                attachEarlyScripts(wv);
                wv.addJavascriptInterface(bridge, "__pkBridge");
                wv.layout(0, 0, 1080, 1920);
                wv.onResume();
                wv.resumeTimers();

                wv.setWebViewClient(new WebViewClient() {
                    @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        return !BrowserUrls.allowed(request.getUrl().toString());
                    }
                    @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                        String scheme = request.getUrl().getScheme();
                        if ("file".equalsIgnoreCase(scheme) || "content".equalsIgnoreCase(scheme)) return blocked();
                        return null;
                    }
                    @Override public void onPageFinished(WebView v, String url) {
                        lifecycle.onPageFinished(v);
                    }
                    @Override public void onReceivedSslError(WebView v, SslErrorHandler h, SslError error) {
                        lifecycle.onReceivedSslError(v, h != null ? h::cancel : null);
                    }
                    @Override public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError error) {
                        boolean isMainFrame = request != null && request.isForMainFrame();
                        String desc = Build.VERSION.SDK_INT >= 23 && error != null && error.getDescription() != null
                                ? error.getDescription().toString() : "网页加载失败";
                        lifecycle.onReceivedError(v, isMainFrame, desc);
                    }
                    @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                        return lifecycle.onRenderProcessGone(v);
                    }
                });

                wv.setWebChromeClient(new WebChromeClient() {
                    @Override public boolean onJsAlert(WebView v, String url, String message, JsResult result) {
                        store.appendLog("后台:" + task.name, "LOG", "alert: " + message);
                        result.confirm();
                        return true;
                    }
                    @Override public boolean onJsConfirm(WebView v, String url, String message, JsResult result) {
                        store.appendLog("后台:" + task.name, "LOG", "confirm(已自动取消): " + message);
                        result.cancel();
                        return true;
                    }
                    @Override public boolean onJsPrompt(WebView v, String url, String message, String defVal, JsPromptResult result) {
                        result.cancel();
                        return true;
                    }
                    @Override public boolean onJsBeforeUnload(WebView v, String url, String message, JsResult result) {
                        result.confirm();
                        return true;
                    }
                    @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
                    @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                        cb.invoke(origin, false, false);
                    }
                    @Override public boolean onConsoleMessage(ConsoleMessage consoleMessage) { return true; }
                });
                return wv;
            } catch (RuntimeException ex) {
                destroyWebView(wv);
                throw ex;
            }
        }

        private void destroyWebView(WebView old) {
            if (old == null) return;
            try {
                old.stopLoading();
                old.removeJavascriptInterface("__pkBridge");
                old.getSettings().setJavaScriptEnabled(false);
                old.getSettings().setBlockNetworkLoads(true);
                old.setWebChromeClient(null);
                old.setWebViewClient(new WebViewClient());
                old.destroy();
            } catch (Exception ignored) { }
        }

        void destroy() {
            lifecycle.destroy();
        }
    }
}
