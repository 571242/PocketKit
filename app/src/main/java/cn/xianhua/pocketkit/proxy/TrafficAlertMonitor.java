package cn.xianhua.pocketkit.proxy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import cn.xianhua.pocketkit.R;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 零新增线程、零新增订阅的轻量流量异常告警器。
 *
 * <p>直接复用 {@link PocketVpnService} 现有的每秒 1 次 {@code CommandStatus} 回调执行 O(1) 阈值检测，
 * 仅在连续超限达到设定秒数且不在冷却期内时发送低打扰通知，内存仅保留最近 10 条记录。
 */
public final class TrafficAlertMonitor {
    private static final String PREF_NAME = "proxy_traffic_alerts";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_UP_MBPS = "up_threshold_mb_s";
    private static final String KEY_DOWN_MBPS = "down_threshold_mb_s";
    private static final String KEY_SESSION_MB = "session_limit_mb";
    private static final String KEY_SUSTAIN_SEC = "sustain_seconds";

    private static final String ALERT_CHANNEL_ID = "pocketkit_proxy_alert_channel";
    private static final int ALERT_NOTIFICATION_BASE_ID = 2030;
    private static final long RATE_COOLDOWN_MS = 15L * 60L * 1000L;
    private static final int MAX_HISTORY = 10;

    private static final long MB = 1024L * 1024L;

    public static final class Settings {
        public final boolean enabled;
        /** 持续上行告警阈值（MB/s，0 表示关闭）。 */
        public final int upThresholdMbPerSec;
        /** 持续下行告警阈值（MB/s，0 表示关闭）。 */
        public final int downThresholdMbPerSec;
        /** 单次连接累计上下行流量告警阈值（MB，0 表示关闭）。 */
        public final int sessionLimitMb;
        /** 速率超限持续秒数（过滤瞬间测速尖峰）。 */
        public final int sustainSeconds;

        public Settings(boolean enabled, int upThresholdMbPerSec, int downThresholdMbPerSec,
                        int sessionLimitMb, int sustainSeconds) {
            this.enabled = enabled;
            this.upThresholdMbPerSec = Math.max(0, upThresholdMbPerSec);
            this.downThresholdMbPerSec = Math.max(0, downThresholdMbPerSec);
            this.sessionLimitMb = Math.max(0, sessionLimitMb);
            this.sustainSeconds = Math.max(2, Math.min(60, sustainSeconds));
        }
    }

    public static final class AlertRecord {
        public final long timestampMs;
        public final String title;
        public final String detail;

        AlertRecord(long timestampMs, String title, String detail) {
            this.timestampMs = timestampMs;
            this.title = title;
            this.detail = detail;
        }

        public String formatLine() {
            String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                    .format(new Date(timestampMs));
            return time + " · " + title + "：" + detail;
        }
    }

    private static final Object HISTORY_LOCK = new Object();
    private static final ArrayDeque<AlertRecord> HISTORY = new ArrayDeque<>(MAX_HISTORY);
    private static volatile Settings cachedSettings;

    interface AlertEmitter {
        void emit(int kind, String title, String detail);
    }

    private int upStreakSec;
    private int downStreakSec;
    private long lastUpAlertElapsedMs = Long.MIN_VALUE;
    private long lastDownAlertElapsedMs = Long.MIN_VALUE;
    private boolean sessionLimitFired;
    private long sessionStartUp;
    private long sessionStartDown;
    private boolean sessionBaselineSet;

    public static Settings loadSettings(Context context) {
        Settings cached = cachedSettings;
        if (cached != null) return cached;
        if (context == null) return new Settings(false, 2, 0, 500, 5);
        SharedPreferences sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        Settings loaded = new Settings(
                sp.getBoolean(KEY_ENABLED, false),
                sp.getInt(KEY_UP_MBPS, 2),
                sp.getInt(KEY_DOWN_MBPS, 0),
                sp.getInt(KEY_SESSION_MB, 500),
                sp.getInt(KEY_SUSTAIN_SEC, 5));
        cachedSettings = loaded;
        return loaded;
    }

    public static void saveSettings(Context context, Settings s) {
        if (s == null) return;
        cachedSettings = s;
        if (context == null) return;
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, s.enabled)
                .putInt(KEY_UP_MBPS, s.upThresholdMbPerSec)
                .putInt(KEY_DOWN_MBPS, s.downThresholdMbPerSec)
                .putInt(KEY_SESSION_MB, s.sessionLimitMb)
                .putInt(KEY_SUSTAIN_SEC, s.sustainSeconds)
                .apply();
    }

    public static void setEnabled(Context context, boolean enabled) {
        Settings cur = loadSettings(context);
        cachedSettings = new Settings(
                enabled,
                cur.upThresholdMbPerSec,
                cur.downThresholdMbPerSec,
                cur.sessionLimitMb,
                cur.sustainSeconds);
        if (context == null) return;
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static boolean isEnabled(Context context) {
        return loadSettings(context).enabled;
    }

    static void resetCacheForTest() {
        cachedSettings = null;
    }

    public static List<AlertRecord> getRecentAlerts() {
        synchronized (HISTORY_LOCK) {
            return Collections.unmodifiableList(new ArrayList<>(HISTORY));
        }
    }

    public static void clearAlerts() {
        synchronized (HISTORY_LOCK) {
            HISTORY.clear();
        }
    }

    public static String summaryLine(Context context) {
        Settings s = loadSettings(context);
        if (!s.enabled) {
            return "已关闭 · 开启后复用现有 1 秒状态回调，零新增后台订阅";
        }
        List<String> parts = new ArrayList<>();
        if (s.upThresholdMbPerSec > 0) parts.add("上行 ≥ " + s.upThresholdMbPerSec + " MB/s");
        if (s.downThresholdMbPerSec > 0) parts.add("下行 ≥ " + s.downThresholdMbPerSec + " MB/s");
        String rate = parts.isEmpty() ? "未启用速率阈值" : String.join(" / ", parts) + " 持续 " + s.sustainSeconds + "s";
        String session = s.sessionLimitMb > 0 ? "单次会话 ≥ " + s.sessionLimitMb + " MB" : "未启用会话上限";
        return "已开启 · " + rate + " · " + session;
    }

    /** 每次 VPN 隧道建立或断开时重置会话内基线与连续计数。 */
    public synchronized void resetSession() {
        upStreakSec = 0;
        downStreakSec = 0;
        sessionLimitFired = false;
        sessionStartUp = 0L;
        sessionStartDown = 0L;
        sessionBaselineSet = false;
    }

    /**
     * 在既有 1 秒 {@code CommandStatus} 回调内调用；纯 O(1) 整数比较，无分配无 I/O。
     */
    public synchronized void onSample(Context context, long upBps, long downBps,
                                      long coreTotalUp, long coreTotalDown) {
        if (context == null) return;
        Settings s = loadSettings(context);
        if (!s.enabled) {
            upStreakSec = 0;
            downStreakSec = 0;
            return;
        }
        onSampleWithSettings(
                s,
                SystemClock.elapsedRealtime(),
                upBps,
                downBps,
                coreTotalUp,
                coreTotalDown,
                (kind, title, detail) -> emit(context, kind, title, detail));
    }

    synchronized void onSampleWithSettings(Settings s, long nowElapsedMs, long upBps, long downBps,
                                           long coreTotalUp, long coreTotalDown, AlertEmitter emitter) {
        if (s == null || !s.enabled) {
            upStreakSec = 0;
            downStreakSec = 0;
            return;
        }
        if (!sessionBaselineSet) {
            sessionStartUp = coreTotalUp;
            sessionStartDown = coreTotalDown;
            sessionBaselineSet = true;
        }

        // 1. 持续高上行检测
        if (s.upThresholdMbPerSec > 0 && upBps >= s.upThresholdMbPerSec * MB) {
            upStreakSec++;
            boolean cooldownElapsed = lastUpAlertElapsedMs == Long.MIN_VALUE
                    || (nowElapsedMs - lastUpAlertElapsedMs) >= RATE_COOLDOWN_MS;
            if (upStreakSec >= s.sustainSeconds && cooldownElapsed) {
                lastUpAlertElapsedMs = nowElapsedMs;
                upStreakSec = 0;
                if (emitter != null) {
                    emitter.emit(1, "异常高上行",
                            "持续 " + s.sustainSeconds + " 秒超过 " + s.upThresholdMbPerSec + " MB/s（当前 "
                                    + formatSpeed(upBps) + "）");
                }
            }
        } else {
            upStreakSec = 0;
        }

        // 2. 持续高下行检测
        if (s.downThresholdMbPerSec > 0 && downBps >= s.downThresholdMbPerSec * MB) {
            downStreakSec++;
            boolean cooldownElapsed = lastDownAlertElapsedMs == Long.MIN_VALUE
                    || (nowElapsedMs - lastDownAlertElapsedMs) >= RATE_COOLDOWN_MS;
            if (downStreakSec >= s.sustainSeconds && cooldownElapsed) {
                lastDownAlertElapsedMs = nowElapsedMs;
                downStreakSec = 0;
                if (emitter != null) {
                    emitter.emit(2, "异常高下行",
                            "持续 " + s.sustainSeconds + " 秒超过 " + s.downThresholdMbPerSec + " MB/s（当前 "
                                    + formatSpeed(downBps) + "）");
                }
            }
        } else {
            downStreakSec = 0;
        }

        // 3. 单次连接累计流量上限检测
        if (s.sessionLimitMb > 0 && !sessionLimitFired) {
            long usedBytes = Math.max(0L, coreTotalUp - sessionStartUp)
                    + Math.max(0L, coreTotalDown - sessionStartDown);
            if (usedBytes >= s.sessionLimitMb * MB) {
                sessionLimitFired = true;
                if (emitter != null) {
                    emitter.emit(3, "会话流量提醒",
                            "本次连接已消耗 " + formatBytes(usedBytes)
                                    + "（阈值 " + s.sessionLimitMb + " MB）");
                }
            }
        }
    }

    private static String formatSpeed(long bytes) {
        if (bytes <= 0) return "0 B/s";
        if (bytes < 1024) return bytes + " B/s";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB/s", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.2f MB/s", bytes / (1024.0 * 1024.0));
    }

    private static String formatBytes(long bytes) {
        if (bytes <= 0) return "0 MB";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    private void emit(Context context, int kind, String title, String detail) {
        long now = System.currentTimeMillis();
        synchronized (HISTORY_LOCK) {
            if (HISTORY.size() >= MAX_HISTORY) HISTORY.removeLast();
            HISTORY.addFirst(new AlertRecord(now, title, detail));
        }
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) return;
            ensureChannel(nm);
            Intent openIntent = new Intent(context, ProxyActivity.class)
                    .putExtra("tool_id", "P01")
                    .putExtra("initial_tab", 2);
            PendingIntent pi = PendingIntent.getActivity(
                    context, ALERT_NOTIFICATION_BASE_ID + kind, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification notification = new Notification.Builder(context, ALERT_CHANNEL_ID)
                    .setContentTitle("拾用代理 · " + title)
                    .setContentText(detail)
                    .setStyle(new Notification.BigTextStyle().bigText(detail))
                    .setSmallIcon(R.drawable.ic_stat_pocketkit)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .build();
            nm.notify(ALERT_NOTIFICATION_BASE_ID + kind, notification);
        } catch (RuntimeException ignored) {
            // 通知权限未授或系统限制时仍保留内存历史记录
        }
    }

    private static void ensureChannel(NotificationManager nm) {
        if (nm.getNotificationChannel(ALERT_CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(
                ALERT_CHANNEL_ID, "代理流量异常告警", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }
}
