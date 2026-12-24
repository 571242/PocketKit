package cn.xianhua.pocketkit.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.webkit.JavascriptInterface;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal JS bridge exposed as window.__pkBridge on HTTP/HTTPS pages inside :script_browser.
 */
public final class BrowserScriptBridge {
    public interface ReloadHandler {
        void onReloadRequested(String taskId);
    }

    private static final String ALERT_CHANNEL = "browser-script-alerts";
    private static final long NOTIFY_COOLDOWN_MS = 3000L;

    private final Context context;
    private final BrowserScriptStore store;
    private final Handler uiHandler;
    private final ReloadHandler reloadHandler;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Map<String, Long> lastNotifyAt = new ConcurrentHashMap<>();
    private int notifySeq = 9100;

    public BrowserScriptBridge(Context context, BrowserScriptStore store, Handler uiHandler, ReloadHandler reloadHandler) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.uiHandler = uiHandler;
        this.reloadHandler = reloadHandler;
        ensureChannel();
    }

    private void ensureChannel() {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                ALERT_CHANNEL, "网页脚本提醒", NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("浏览器脚本或后台任务触发的自定义提醒");
        manager.createNotificationChannel(channel);
    }

    @JavascriptInterface
    public void log(String source, String message) {
        io.execute(() -> store.appendLog(source, "LOG", message));
    }

    @JavascriptInterface
    public void error(String source, String message) {
        io.execute(() -> store.appendLog(source, "ERR", message));
    }

    @JavascriptInterface
    public void notify(String source, String title, String message) {
        String key = source == null ? "script" : source;
        long now = System.currentTimeMillis();
        Long prev = lastNotifyAt.get(key);
        io.execute(() -> store.appendLog(key, "NOTIFY", (title == null ? "" : title + ": ") + (message == null ? "" : message)));
        if (prev != null && now - prev < NOTIFY_COOLDOWN_MS) return;
        lastNotifyAt.put(key, now);
        uiHandler.post(() -> postAlertNotification(title, message));
    }

    @JavascriptInterface
    public void reload(String taskId) {
        if (reloadHandler != null) {
            uiHandler.post(() -> reloadHandler.onReloadRequested(taskId));
        }
    }

    @JavascriptInterface
    public String getValue(String key) {
        return store.getKv(key);
    }

    @JavascriptInterface
    public void setValue(String key, String value) {
        store.setKv(key, value);
    }

    private void postAlertNotification(String title, String message) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        Intent open = new Intent(context, cn.xianhua.pocketkit.BrowserScriptsActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(context, 9101, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String safeTitle = (title == null || title.trim().isEmpty()) ? "网页脚本提醒" : title.trim();
        String safeBody = (message == null || message.trim().isEmpty()) ? "脚本触发了通知" : message.trim();
        Notification notification = new Notification.Builder(context, ALERT_CHANNEL)
                .setContentTitle(safeTitle)
                .setContentText(safeBody)
                .setStyle(new Notification.BigTextStyle().bigText(safeBody))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build();
        int id = 9102 + (Math.abs(notifySeq++) % 8);
        try {
            manager.notify(id, notification);
        } catch (SecurityException ignored) { }
    }

    public void shutdown() {
        io.shutdownNow();
    }
}
