package cn.xianhua.pocketkit.automation;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;
import cn.xianhua.pocketkit.ShareBounceActivity;
import cn.xianhua.pocketkit.core.automation.AdSkipRules;
import cn.xianhua.pocketkit.device.TicketTapService;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 分享秒回控制器（复用 TicketTapService 单实例无障碍服务，零新权限/零新前台服务）。
 * 未武装时仅在 TYPE_WINDOW_STATE_CHANGED 更新 lastRealPkg，不做任何节点遍历或对象分配。
 */
public final class JumpReturnController {
    public static final String MODE_SINGLE = "single";
    public static final String MODE_BURST = "burst";
    public static final String STRATEGY_BACK_THEN_LAUNCH = "back_then_launch";
    public static final String STRATEGY_HOME_THEN_LAUNCH = "home_then_launch";
    public static final int DELAY_FAST_MS = 300;
    public static final int DELAY_SAFE_MS = 1000;
    public static final int DELAY_CONSERVATIVE_MS = 2500;

    private static final String PREFS = "jump_return";
    private static final long SINGLE_TTL_MS = 60_000L;
    private static final long BURST_TTL_MS = 180_000L;
    private static final long BACK_FALLBACK_WAIT_MS = 800L;
    private static final long DIALOG_SCAN_INTERVAL_MS = 220L;
    private static final int MAX_DIALOG_NODES = 120;
    private static final int MAX_LOGS = 5;

    private static volatile JumpReturnController instance;
    private static volatile boolean armed;
    private static volatile boolean awaitingSource;
    private static volatile boolean bouncePending;
    private static volatile boolean homeBounceActive;
    private static volatile long armUntilElapsed;
    private static volatile long pendingStartedElapsed;
    private static volatile String lastRealPkg = "";
    private static volatile String currentForegroundPkg = "";
    private static volatile String sourcePkg = "";
    private static volatile String pendingTargetPkg = "";
    private static volatile String status = "未开启（待机零开销）";

    private final AccessibilityService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String ownPkg;
    private final String defaultHomePkg;
    private long lastDialogScanElapsed;
    private boolean closed;

    private final Runnable expireTask;

    private final Runnable backFallbackTask = this::runBackFallback;
    private final Runnable backStartTask = this::performBackBounce;
    private final Runnable homeLaunchTask = this::performHomeLaunch;

    public JumpReturnController(AccessibilityService service) {
        this.service = service;
        this.ownPkg = service.getPackageName();
        this.defaultHomePkg = resolveDefaultHomePackage(service);
        this.expireTask = () -> {
            if (armed && SystemClock.elapsedRealtime() >= armUntilElapsed) {
                disarm(this.service, "已到期自动关闭");
            }
        };
        instance = this;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String getMode(Context context) {
        String value = prefs(context).getString("mode", MODE_SINGLE);
        return MODE_BURST.equals(value) ? MODE_BURST : MODE_SINGLE;
    }

    public static void setMode(Context context, String mode) {
        prefs(context).edit().putString("mode", MODE_BURST.equals(mode) ? MODE_BURST : MODE_SINGLE).apply();
    }

    public static String getStrategy(Context context) {
        String value = prefs(context).getString("strategy", STRATEGY_BACK_THEN_LAUNCH);
        return STRATEGY_HOME_THEN_LAUNCH.equals(value) ? STRATEGY_HOME_THEN_LAUNCH : STRATEGY_BACK_THEN_LAUNCH;
    }

    public static void setStrategy(Context context, String strategy) {
        prefs(context).edit().putString("strategy",
                STRATEGY_HOME_THEN_LAUNCH.equals(strategy) ? STRATEGY_HOME_THEN_LAUNCH : STRATEGY_BACK_THEN_LAUNCH).apply();
    }

    public static int getDelayMs(Context context) {
        int value = prefs(context).getInt("delay_ms", DELAY_SAFE_MS);
        if (value == DELAY_FAST_MS || value == DELAY_CONSERVATIVE_MS) return value;
        return DELAY_SAFE_MS;
    }

    public static void setDelayMs(Context context, int delayMs) {
        int clean = (delayMs == DELAY_FAST_MS || delayMs == DELAY_CONSERVATIVE_MS) ? delayMs : DELAY_SAFE_MS;
        prefs(context).edit().putInt("delay_ms", clean).apply();
    }

    public static boolean isAutoCancelRomDialog(Context context) {
        return prefs(context).getBoolean("auto_cancel_rom_dialog", false);
    }

    public static void setAutoCancelRomDialog(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("auto_cancel_rom_dialog", enabled).apply();
    }

    public static boolean isShareBounceEnabled(Context context) {
        ComponentName cn = new ComponentName(context.getApplicationContext(), ShareBounceActivity.class);
        int state = context.getApplicationContext().getPackageManager().getComponentEnabledSetting(cn);
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    public static void setShareBounceEnabled(Context context, boolean enabled) {
        ComponentName cn = new ComponentName(context.getApplicationContext(), ShareBounceActivity.class);
        context.getApplicationContext().getPackageManager().setComponentEnabledSetting(
                cn,
                enabled ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
    }

    public static boolean isArmed() {
        if (armed && SystemClock.elapsedRealtime() >= armUntilElapsed) {
            armed = false;
            awaitingSource = false;
            bouncePending = false;
            homeBounceActive = false;
            status = "已到期自动关闭";
        }
        return armed;
    }

    public static long remainingSeconds() {
        if (!isArmed()) return 0L;
        return Math.max(0L, (armUntilElapsed - SystemClock.elapsedRealtime() + 999L) / 1000L);
    }

    public static String sourcePackage() { return sourcePkg; }

    public static String status() {
        isArmed();
        return status;
    }

    public static String recentLogsText(Context context) {
        String raw = prefs(context).getString("logs", "");
        return raw == null || raw.isEmpty() ? "暂无回弹记录" : raw;
    }

    public static boolean toggle(Context context, boolean fromTile) {
        if (isArmed()) {
            disarm(context, "已手动关闭");
            return false;
        }
        return arm(context, fromTile);
    }

    public static boolean arm(Context context, boolean fromTile) {
        Context app = context.getApplicationContext();
        if (!TicketTapService.isEnabled()) {
            status = "请先开启系统无障碍服务";
            JumpReturnTileService.requestRefresh(app);
            return false;
        }
        JumpReturnController ctrl = instance;
        if (ctrl != null) ctrl.cancelPending();

        String mode = getMode(app);
        long ttl = MODE_BURST.equals(mode) ? BURST_TTL_MS : SINGLE_TTL_MS;
        armed = true;
        armUntilElapsed = SystemClock.elapsedRealtime() + ttl;
        bouncePending = false;
        homeBounceActive = false;
        pendingTargetPkg = "";

        String anchor = lastRealPkg;
        if (fromTile && !anchor.isEmpty() && ctrl != null && !ctrl.isIgnoredForBounce(anchor) && !ctrl.isLauncher(anchor)) {
            sourcePkg = anchor;
            awaitingSource = false;
            status = (MODE_BURST.equals(mode) ? "连发武装中 · " : "单次武装中 · ") + shortPkg(anchor);
        } else {
            sourcePkg = "";
            awaitingSource = true;
            status = fromTile ? "已武装，等待识别当前 App…" : "已武装，请切到目标 App 后点分享";
        }
        if (ctrl != null) {
            ctrl.main.removeCallbacks(ctrl.expireTask);
            ctrl.main.postDelayed(ctrl.expireTask, ttl + 50L);
        }
        JumpReturnTileService.requestRefresh(app);
        return true;
    }

    public static void disarm(Context context, String reason) {
        Context app = context == null ? null : context.getApplicationContext();
        JumpReturnController ctrl = instance;
        if (ctrl != null) {
            ctrl.cancelPending();
            ctrl.main.removeCallbacks(ctrl.expireTask);
        }
        armed = false;
        awaitingSource = false;
        bouncePending = false;
        homeBounceActive = false;
        pendingTargetPkg = "";
        sourcePkg = "";
        status = (reason == null || reason.isEmpty()) ? "未开启（待机零开销）" : reason;
        if (app != null) JumpReturnTileService.requestRefresh(app);
    }

    public void suspend() {
        cancelPending();
        if (armed) {
            main.removeCallbacks(expireTask);
            armed = false;
            awaitingSource = false;
            bouncePending = false;
            homeBounceActive = false;
            pendingTargetPkg = "";
            sourcePkg = "";
            status = "自动化运行，分享秒回已让路关闭";
            JumpReturnTileService.requestRefresh(service);
        }
    }

    public void close() {
        closed = true;
        cancelPending();
        main.removeCallbacksAndMessages(null);
        if (instance == this) instance = null;
        if (armed) {
            armed = false;
            awaitingSource = false;
            status = "无障碍服务已断开";
            JumpReturnTileService.requestRefresh(service);
        }
    }

    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (closed || event == null) return;
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        CharSequence rawPkg = event.getPackageName();
        String pkg = rawPkg == null ? "" : rawPkg.toString();
        if (pkg.isEmpty()) return;

        // 未武装时只跟踪最近真实 App 包名，零节点遍历、零额外分配
        if (!armed) {
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    && !isIgnoredForBounce(pkg) && !isLauncher(pkg)) {
                lastRealPkg = pkg;
                currentForegroundPkg = pkg;
            }
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if (now >= armUntilElapsed) {
            disarm(service, "已到期自动关闭");
            return;
        }

        // 先独立检查 ROM「允许打开」确认弹窗，避免被常规忽略清单（android / systemui / resolver）提前拦截
        if (isAutoCancelRomDialog(service) && isRomDialogCandidate(pkg)) {
            if (now - lastDialogScanElapsed >= DIALOG_SCAN_INTERVAL_MS) {
                lastDialogScanElapsed = now;
                if (tryCancelRomDialog(pkg, now)) return;
            }
            return;
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        if (isIgnoredForBounce(pkg)) return;

        if (isLauncher(pkg)) {
            currentForegroundPkg = pkg;
            if (!homeBounceActive && bouncePending) {
                // 用户主动切回桌面时放弃本次回弹，不强拽回原 App
                cancelPending();
                status = "检测到回到桌面，已取消本次回弹";
                JumpReturnTileService.requestRefresh(service);
            }
            return;
        }

        lastRealPkg = pkg;
        currentForegroundPkg = pkg;

        if (awaitingSource || sourcePkg.isEmpty()) {
            sourcePkg = pkg;
            awaitingSource = false;
            String modeLabel = MODE_BURST.equals(getMode(service)) ? "连发武装中 · " : "单次武装中 · ";
            status = modeLabel + shortPkg(pkg);
            JumpReturnTileService.requestRefresh(service);
            return;
        }

        if (pkg.equals(sourcePkg)) {
            if (bouncePending && !homeBounceActive) {
                completeBounce(pendingTargetPkg, "已返回(BACK)", SystemClock.elapsedRealtime() - pendingStartedElapsed);
            }
            return;
        }

        if (bouncePending) return;

        // 命中外部跳转
        pendingTargetPkg = pkg;
        pendingStartedElapsed = now;
        bouncePending = true;
        int delayMs = getDelayMs(service);
        String strategy = getStrategy(service);
        status = "检测到跳出 " + shortPkg(pkg) + "，准备秒回…";
        JumpReturnTileService.requestRefresh(service);

        if (STRATEGY_HOME_THEN_LAUNCH.equals(strategy)) {
            homeBounceActive = true;
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
            main.postDelayed(homeLaunchTask, delayMs);
        } else {
            homeBounceActive = false;
            main.postDelayed(backStartTask, delayMs);
        }
    }

    private void performBackBounce() {
        if (closed || !armed || !bouncePending || homeBounceActive) return;
        if (sourcePkg.equals(currentForegroundPkg) || isLauncher(currentForegroundPkg)) {
            cancelPending();
            return;
        }
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        main.postDelayed(backFallbackTask, BACK_FALLBACK_WAIT_MS);
    }

    private void runBackFallback() {
        if (closed || !armed || !bouncePending || homeBounceActive) return;
        String fg = currentForegroundPkg;
        // 若未收到新窗口事件，补查一次当前活动窗口根包名以区分「已回到源 App」与「仍卡在外部 App」
        if (pendingTargetPkg.equals(fg)) {
            AccessibilityNodeInfo root = null;
            try {
                root = service.getRootInActiveWindow();
                if (root != null && root.getPackageName() != null) {
                    fg = root.getPackageName().toString();
                    currentForegroundPkg = fg;
                }
            } catch (RuntimeException ignored) {
            } finally {
                if (root != null) root.recycle();
            }
        }
        if (sourcePkg.equals(fg)) {
            completeBounce(pendingTargetPkg, "已秒回(BACK)", SystemClock.elapsedRealtime() - pendingStartedElapsed);
            return;
        }
        if (isLauncher(fg) || !pendingTargetPkg.equals(fg)) {
            cancelPending();
            return;
        }
        // 明确仍停留在外部目标包时才补拉回，注意部分 ROM 对无障碍后台启动 Activity (BAL) 仍有限制
        boolean launched = launchSourceApp();
        completeBounce(pendingTargetPkg, launched ? "已秒回(BACK+拉回)" : "BACK后无法拉回(无入口)",
                SystemClock.elapsedRealtime() - pendingStartedElapsed);
    }

    private void performHomeLaunch() {
        if (closed || !armed || !bouncePending || !homeBounceActive) return;
        boolean launched = launchSourceApp();
        completeBounce(pendingTargetPkg, launched ? "已秒回(压桌面+拉回)" : "压桌面后无法拉回(无入口)",
                SystemClock.elapsedRealtime() - pendingStartedElapsed);
    }

    private boolean launchSourceApp() {
        if (sourcePkg.isEmpty()) return false;
        Intent intent = service.getPackageManager().getLaunchIntentForPackage(sourcePkg);
        if (intent == null) return false;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            service.startActivity(intent);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void completeBounce(String target, String action, long elapsedMs) {
        String src = sourcePkg;
        cancelPending();
        appendLog(service, src, target, action, elapsedMs);
        vibrateShort(service);
        Toast.makeText(service, "已秒回", Toast.LENGTH_SHORT).show();
        if (MODE_BURST.equals(getMode(service)) && SystemClock.elapsedRealtime() < armUntilElapsed) {
            status = "连发武装中 · 上次" + action;
            JumpReturnTileService.requestRefresh(service);
        } else {
            disarm(service, action + " · 已复位");
        }
    }

    private void cancelPending() {
        main.removeCallbacks(backStartTask);
        main.removeCallbacks(backFallbackTask);
        main.removeCallbacks(homeLaunchTask);
        bouncePending = false;
        homeBounceActive = false;
        pendingTargetPkg = "";
    }

    private boolean tryCancelRomDialog(String dialogPkg, long now) {
        AccessibilityNodeInfo root = null;
        try {
            root = service.getRootInActiveWindow();
            if (root == null) return false;
            boolean hasPrompt = false;
            AccessibilityNodeInfo cancelBtn = null;
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(AccessibilityNodeInfo.obtain(root));
            int seen = 0;
            try {
                while (!queue.isEmpty() && seen++ < MAX_DIALOG_NODES) {
                    AccessibilityNodeInfo node = queue.removeFirst();
                    try {
                        CharSequence text = node.getText();
                        CharSequence desc = node.getContentDescription();
                        String t = text == null ? "" : text.toString();
                        String d = desc == null ? "" : desc.toString();
                        if (!hasPrompt && (isOpenPrompt(t) || isOpenPrompt(d))) {
                            hasPrompt = true;
                        }
                        if (cancelBtn == null && node.isVisibleToUser() && node.isEnabled()
                                && (isCancelLabel(t) || isCancelLabel(d))) {
                            cancelBtn = AccessibilityNodeInfo.obtain(node);
                        }
                        for (int i = 0; i < node.getChildCount() && queue.size() < MAX_DIALOG_NODES; i++) {
                            AccessibilityNodeInfo child = node.getChild(i);
                            if (child != null) queue.add(child);
                        }
                    } finally {
                        node.recycle();
                    }
                }
                if (hasPrompt && cancelBtn != null && clickSelfOrParent(cancelBtn)) {
                    completeBounce(dialogPkg, "已取消打开弹窗", SystemClock.elapsedRealtime() - now);
                    return true;
                }
                return false;
            } finally {
                if (cancelBtn != null) cancelBtn.recycle();
                while (!queue.isEmpty()) queue.removeFirst().recycle();
            }
        } catch (RuntimeException ignored) {
            return false;
        } finally {
            if (root != null) root.recycle();
        }
    }

    private static boolean clickSelfOrParent(AccessibilityNodeInfo node) {
        if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        AccessibilityNodeInfo parent = node.getParent();
        for (int depth = 0; parent != null && depth < 3; depth++) {
            AccessibilityNodeInfo cur = parent;
            parent = null;
            try {
                if (cur.isClickable() && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                parent = cur.getParent();
            } finally {
                cur.recycle();
            }
        }
        if (parent != null) parent.recycle();
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static boolean isOpenPrompt(String s) {
        if (s.isEmpty() || s.length() > 60) return false;
        return s.contains("打开") || s.contains("跳转") || s.contains("前往") || s.contains("启动");
    }

    private static boolean isCancelLabel(String s) {
        String trimmed = s.trim();
        return "取消".equals(trimmed) || "拒绝".equals(trimmed) || "不允许".equals(trimmed) || "暂不".equals(trimmed);
    }

    private boolean isRomDialogCandidate(String pkg) {
        String lower = pkg.toLowerCase(Locale.ROOT);
        return lower.equals("android") || lower.equals("com.android.systemui")
                || lower.contains("intentresolver") || lower.contains("resolver")
                || lower.contains("securitycenter") || lower.contains("internal.app");
    }

    private boolean isIgnoredForBounce(String pkg) {
        if (pkg.isEmpty() || pkg.equals(ownPkg)) return true;
        if (AdSkipRules.isTransientPackage(pkg)) return true;
        String lower = pkg.toLowerCase(Locale.ROOT);
        return lower.equals("com.android.settings")
                || lower.equals("com.android.dialer")
                || lower.equals("com.android.incallui")
                || lower.equals("com.android.contacts")
                || lower.equals("com.android.mms")
                || lower.contains("intentresolver")
                || lower.contains("resolver")
                || lower.contains("telecom")
                || lower.contains("telephony")
                || lower.contains("securitycenter")
                || lower.contains("internal.app");
    }

    private boolean isLauncher(String pkg) {
        if (pkg.isEmpty()) return false;
        if (!defaultHomePkg.isEmpty() && pkg.equals(defaultHomePkg)) return true;
        return AdSkipRules.isLauncherPackage(pkg);
    }

    private static String resolveDefaultHomePackage(Context context) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo info = context.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && info.activityInfo != null && info.activityInfo.packageName != null) {
                return info.activityInfo.packageName;
            }
        } catch (RuntimeException ignored) { }
        return "";
    }

    public static void vibrateShort(Context context) {
        try {
            Vibrator vibrator;
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = context.getSystemService(VibratorManager.class);
                vibrator = vm == null ? null : vm.getDefaultVibrator();
            } else {
                vibrator = context.getSystemService(Vibrator.class);
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(25L, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (RuntimeException ignored) { }
    }

    private static void appendLog(Context context, String src, String target, String action, long elapsedMs) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        String line = time + " " + shortPkg(src) + " → " + shortPkg(target) + " · " + action + " (" + elapsedMs + "ms)";
        SharedPreferences p = prefs(context);
        String old = p.getString("logs", "");
        String[] lines = old == null || old.isEmpty() ? new String[0] : old.split("\\n");
        StringBuilder sb = new StringBuilder(line);
        for (int i = 0; i < lines.length && i < MAX_LOGS - 1; i++) {
            if (!lines[i].isEmpty()) sb.append('\n').append(lines[i]);
        }
        p.edit().putString("logs", sb.toString()).apply();
    }

    private static String shortPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "?";
        int dot = pkg.lastIndexOf('.');
        return dot >= 0 && dot + 1 < pkg.length() ? pkg.substring(dot + 1) : pkg;
    }
}
