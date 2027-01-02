package cn.xianhua.pocketkit;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import cn.xianhua.pocketkit.browser.BrowserProcessLock;
import cn.xianhua.pocketkit.browser.BrowserScript;
import cn.xianhua.pocketkit.browser.BrowserScriptStore;
import cn.xianhua.pocketkit.browser.BrowserTask;
import cn.xianhua.pocketkit.browser.BrowserTaskService;
import cn.xianhua.pocketkit.browser.BrowserUrls;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Manages Script Browser (N05) userscripts, persistent background tasks, auto-start settings,
 * and execution logs inside :script_browser without creating a WebView itself.
 */
public final class BrowserScriptsActivity extends BaseToolActivity {
    public static final String EXTRA_CURRENT_URL = "current_url";
    public static final String EXTRA_CURRENT_TITLE = "current_title";
    public static final String EXTRA_INITIAL_TAB = "initial_tab";
    public static final String EXTRA_QUICK_ADD_TASK = "quick_add_task";
    public static final String EXTRA_RUN_SCRIPT_ID = "run_script_id";

    private static final int TAB_TASKS = 0;
    private static final int TAB_SCRIPTS = 1;
    private static final int TAB_LOGS = 2;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    private BrowserScriptStore store;
    private int tab = TAB_TASKS;
    private int outline;
    private String currentUrl = "";
    private String currentTitle = "";
    private boolean resumed;
    private boolean dialogOpen;
    private boolean storeReady;
    private boolean uiCounted;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!resumed || isFinishing() || isDestroyed()) return;
            if (store != null && storeReady && !dialogOpen && (tab == TAB_TASKS || tab == TAB_LOGS)) {
                JSONObject rt = store.readRuntimeState();
                if (rt.optBoolean("running", false)) {
                    render();
                }
            }
            ticker.postDelayed(this, 2500L);
        }
    };

    @Override protected void onCreate(Bundle state) {
        getIntent().putExtra("title", "脚本与后台挂机").putExtra("tool_id", "N05");
        super.onCreate(null);
        BrowserProcessLock.uiOpened();
        uiCounted = true;
        outline = Color.parseColor(dark ? "#40516C" : "#D7E0ED");
        currentUrl = safeExtra(EXTRA_CURRENT_URL);
        currentTitle = safeExtra(EXTRA_CURRENT_TITLE);
        String initial = safeExtra(EXTRA_INITIAL_TAB);
        if ("scripts".equals(initial)) tab = TAB_SCRIPTS;
        else if ("logs".equals(initial)) tab = TAB_LOGS;
        try {
            store = BrowserScriptStore.getInstance(this);
        } catch (Exception ex) {
            fail(ex);
            return;
        }
        if (store.isHydrated()) {
            onStoreReady();
        } else {
            store.initializeAsync(() -> ticker.post(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    onStoreReady();
                }
            }));
        }
    }

    private void onStoreReady() {
        if (storeReady) return;
        storeReady = true;
        render();
        if (getIntent().getBooleanExtra(EXTRA_QUICK_ADD_TASK, false) && BrowserUrls.allowed(currentUrl)) {
            editTaskDialog(null, currentUrl, currentTitle);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (store != null && storeReady && !dialogOpen) render();
        ticker.removeCallbacks(poll);
        ticker.postDelayed(poll, 2500L);
    }

    @Override protected void onPause() {
        resumed = false;
        ticker.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override protected void onDestroy() {
        resumed = false;
        ticker.removeCallbacksAndMessages(null);
        if (uiCounted) {
            uiCounted = false;
            BrowserProcessLock.uiClosed();
        }
        if (isFinishing()) {
            BrowserProcessLock.requestIdleShutdown(this);
        }
        super.onDestroy();
    }

    private String safeExtra(String key) {
        String v = getIntent().getStringExtra(key);
        return v == null ? "" : v.trim();
    }

    // ---------------------------------------------------------------- render

    private void render() {
        if (store == null || isFinishing() || isDestroyed()) return;
        body.removeAllViews();
        addTabBar();
        addGuideAndImportBar();
        if (tab == TAB_TASKS) renderTasks();
        else if (tab == TAB_SCRIPTS) renderScripts();
        else renderLogs();
    }

    private void addGuideAndImportBar() {
        if (tab == TAB_LOGS) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, 0, 0, dp(8));

        Button guideBtn = outlineBtn("脚本规范（发给 AI）", this::showGuideDialog);
        row.addView(guideBtn, new LinearLayout.LayoutParams(0, dp(48), 1));

        Button importBtn = outlineBtn("导入脚本 / 任务", this::showImportDialog);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(48), 1);
        lp2.leftMargin = dp(8);
        row.addView(importBtn, lp2);

        body.addView(row);
    }

    private Button outlineBtn(String text, Runnable onClick) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setPadding(dp(8), 0, dp(8), 0);
        ToolUi.text(b, accent, 13);
        b.setBackground(ToolUi.ripple(this, surface, dp(10), outline, dp(1)));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private void addTabBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(0, 0, 0, dp(8));
        String[] labels = {"后台挂机", "内置与脚本", "运行日志"};
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean active = tab == i;
            Button btn = new Button(this);
            btn.setText(labels[i]);
            btn.setAllCaps(false);
            btn.setStateListAnimator(null);
            ToolUi.text(btn, active ? surface : ink, 14);
            btn.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            btn.setBackground(ToolUi.ripple(this, active ? accent : surface, dp(12), outline, active ? 0 : dp(1)));
            btn.setOnClickListener(v -> {
                if (tab != idx) { tab = idx; render(); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
            if (i > 0) lp.leftMargin = dp(8);
            bar.addView(btn, lp);
        }
        body.addView(bar);
    }

    private void renderTasks() {
        JSONObject runtime = store.readRuntimeState();
        boolean running = BrowserProcessLock.isTaskServiceRunning() || runtime.optBoolean("running", false);
        int activeCount = runtime.optInt("activeCount", 0);
        long totalExec = runtime.optLong("totalExecutions", 0);
        String summary = runtime.optString("summary", "");
        Set<String> activeIds = new HashSet<>();
        JSONArray arr = runtime.optJSONArray("activeIds");
        if (arr != null) for (int i = 0; i < arr.length(); i++) activeIds.add(arr.optString(i));

        LinearLayout statusCard = card();
        TextView statusTitle = new TextView(this);
        statusTitle.setText(running ? ("后台挂机运行中 · " + activeCount + " 个任务") : "后台挂机服务未运行");
        ToolUi.text(statusTitle, running ? accent : ink, 16);
        statusTitle.setTypeface(null, Typeface.BOLD);
        statusCard.addView(statusTitle);

        TextView statusSub = new TextView(this);
        String detail = running
                ? ("共享脚本浏览器持久登录态 · 累计执行 " + totalExec + " 次" + (summary.isEmpty() ? "" : "\n最新：" + summary))
                : "先在「脚本浏览器」登录目标站点，再将网址加入后台任务，登录态自动持久保留。";
        statusSub.setText(detail);
        ToolUi.text(statusSub, muted, 13);
        statusSub.setPadding(0, dp(4), 0, 0);
        statusCard.addView(statusSub);

        LinearLayout topActions = new LinearLayout(this);
        topActions.setOrientation(LinearLayout.HORIZONTAL);
        topActions.setPadding(0, dp(10), 0, 0);
        if (running) {
            topActions.addView(smallBtn("全部停止", true, () -> {
                BrowserTaskService.stopAll(this);
                ticker.postDelayed(this::render, 350);
            }), rowWeightLp(0));
            topActions.addView(smallBtn("刷新状态", false, this::render), rowWeightLp(dp(8)));
        } else {
            topActions.addView(smallBtn("启动全部已启用任务", false, () -> {
                ensureNotificationPermission();
                BrowserTaskService.startAllEnabled(this);
                ticker.postDelayed(this::render, 400);
            }), rowWeightLp(0));
        }
        topActions.addView(outlineBtn("打开浏览器", () -> {
            startActivity(new Intent(this, ScriptBrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        }), rowWeightLp(dp(8)));
        statusCard.addView(topActions);
        body.addView(statusCard, cardLp());

        // Persistent & auto-start settings card
        renderAutoStartCard();

        if (BrowserUrls.allowed(currentUrl)) {
            button("＋ 将当前网页挂入后台任务", () -> editTaskDialog(null, currentUrl, currentTitle));
        }
        button("＋ 新建后台任务", () -> editTaskDialog(null, "", ""));

        List<BrowserTask> tasks = store.listTasks();
        if (tasks.isEmpty()) {
            note("暂无后台任务。可点击上方按钮新建，绑定内置脚本或直接粘贴 AI 生成的脚本即可挂机。");
            return;
        }
        List<BrowserScript> scripts = store.listScripts();
        Map<String, BrowserScript> scriptsById = new HashMap<>(scripts.size() * 2);
        for (BrowserScript s : scripts) {
            if (s != null && s.id != null) scriptsById.put(s.id, s);
        }
        for (BrowserTask t : tasks) {
            boolean isTaskRunning = running && activeIds.contains(t.id);
            LinearLayout card = card();

            TextView title = new TextView(this);
            title.setText((isTaskRunning ? "● " : "") + t.name);
            ToolUi.text(title, isTaskRunning ? accent : ink, 15);
            title.setTypeface(null, Typeface.BOLD);
            card.addView(title);

            TextView urlView = new TextView(this);
            urlView.setText(t.url);
            ToolUi.text(urlView, muted, 12);
            urlView.setPadding(0, dp(3), 0, 0);
            card.addView(urlView);

            StringBuilder meta = new StringBuilder(t.modeLabel());
            if (t.scriptId != null && !t.scriptId.isEmpty()) {
                BrowserScript linked = scriptsById.get(t.scriptId);
                meta.append(" · 脚本: ").append(linked == null ? "已删除" : linked.name);
            } else if (t.inlineCode != null && !t.inlineCode.trim().isEmpty()) {
                meta.append(" · 内联脚本");
            } else {
                meta.append(" · 仅保活");
            }
            if (t.runCount > 0) meta.append("\n已执行 ").append(t.runCount).append(" 次");
            if (t.lastRunAt > 0) {
                meta.append(" · 最近 ").append(DateFormat.getTimeInstance(DateFormat.MEDIUM).format(new Date(t.lastRunAt)));
            }
            if (!t.lastError.isEmpty()) meta.append("\n异常: ").append(t.lastError);
            else if (!t.lastResult.isEmpty()) meta.append("\n状态: ").append(t.lastResult);

            TextView metaView = new TextView(this);
            metaView.setText(meta.toString());
            ToolUi.text(metaView, t.lastError.isEmpty() ? muted : Color.parseColor("#D9534F"), 12);
            metaView.setPadding(0, dp(4), 0, 0);
            card.addView(metaView);

            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setPadding(0, dp(10), 0, 0);
            if (isTaskRunning) {
                actions.addView(smallBtn("停止", true, () -> {
                    BrowserTaskService.stopTask(this, t.id);
                    ticker.postDelayed(this::render, 350);
                }), rowWeightLp(0));
            } else {
                actions.addView(smallBtn("启动", false, () -> {
                    ensureNotificationPermission();
                    t.enabled = true;
                    try { store.saveTask(t); } catch (Exception ignored) { }
                    BrowserTaskService.startTask(this, t.id);
                    ticker.postDelayed(this::render, 400);
                }), rowWeightLp(0));
            }
            actions.addView(smallBtn("编辑", false, () -> editTaskDialog(t, "", "")), rowWeightLp(dp(6)));
            actions.addView(smallBtn("删除", true, () -> confirmDeleteTask(t)), rowWeightLp(dp(6)));
            card.addView(actions);
            body.addView(card, cardLp());
        }
    }

    private void renderAutoStartCard() {
        JSONObject settings = store.readSettings();
        boolean autoResume = settings.optBoolean("autoResumeTasksOnOpen", true);
        boolean bootStart = settings.optBoolean("autoStartOnBoot", false);
        boolean thirdParty = settings.optBoolean("allowThirdPartyCookies", true);
        boolean batteryOk = isIgnoringBatteryOptimizations();

        LinearLayout box = card();
        TextView head = new TextView(this);
        head.setText("持久化登录与自动启动");
        ToolUi.text(head, ink, 14);
        head.setTypeface(null, Typeface.BOLD);
        box.addView(head);

        TextView desc = new TextView(this);
        desc.setText("电池优化：" + (batteryOk ? "已加入白名单（防杀后台）" : "未加白名单（后台挂机或开机自启易被系统拦截）"));
        ToolUi.text(desc, batteryOk ? accent : muted, 12);
        desc.setPadding(0, dp(4), 0, dp(8));
        box.addView(desc);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(toggleChip("打开即恢复任务", autoResume, () -> {
            store.setSettingBoolean("autoResumeTasksOnOpen", !autoResume);
            render();
        }), rowWeightLp(0));
        row1.addView(toggleChip("开机自动拉起", bootStart, () -> {
            store.setSettingBoolean("autoStartOnBoot", !bootStart);
            if (!bootStart && !batteryOk) {
                toast("已开启开机自启；请同时加入电池优化白名单并在系统管家放行自启动");
            }
            render();
        }), rowWeightLp(dp(8)));
        box.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, dp(8), 0, 0);
        row2.addView(toggleChip("三方 Cookie", thirdParty, () -> {
            store.setSettingBoolean("allowThirdPartyCookies", !thirdParty);
            toast("已更新，新打开页面或重启任务生效");
            render();
        }), rowWeightLp(0));
        row2.addView(outlineBtn(batteryOk ? "查看电池设置" : "加入电池白名单", this::openBatteryWhitelist), rowWeightLp(dp(8)));
        box.addView(row2);

        body.addView(box, cardLp());
    }

    private Button toggleChip(String label, boolean on, Runnable onClick) {
        Button b = new Button(this);
        b.setText(label + (on ? "：开" : "：关"));
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setPadding(dp(6), 0, dp(6), 0);
        ToolUi.text(b, on ? ToolUi.onAccentColor(accent) : ink, 12);
        b.setBackground(ToolUi.ripple(this, on ? accent : surface, dp(10), outline, on ? 0 : dp(1)));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private boolean isIgnoringBatteryOptimizations() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception ex) {
            return false;
        }
    }

    @SuppressLint("BatteryLife")
    private void openBatteryWhitelist() {
        try {
            if (!isIgnoringBatteryOptimizations()) {
                Intent req = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(req);
                return;
            }
        } catch (Exception ignored) { }
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception ex) {
            toast("请到系统设置 → 应用 → 拾用 → 电池 中设为「无限制」");
        }
    }

    private void renderScripts() {
        note("已预置 6 个高频通用脚本（默认关闭，按需一键开启），支持 UserScript 头部与 PK.* 持久化桥接 API。");
        LinearLayout topBtns = new LinearLayout(this);
        topBtns.setOrientation(LinearLayout.HORIZONTAL);
        topBtns.addView(smallBtn("＋ 新建脚本", false, () -> editScriptDialog(null, BrowserUrls.allowed(currentUrl) ? currentUrl : "*")), rowWeightLp(0));
        topBtns.addView(outlineBtn("恢复/同步内置脚本", () -> {
            try {
                int n = store.restoreBuiltinScripts();
                render();
                toast("已同步 " + n + " 个内置通用脚本（自定义脚本保留）");
            } catch (Exception ex) { toast("同步失败：" + ex.getMessage()); }
        }), rowWeightLp(dp(8)));
        body.addView(topBtns);

        List<BrowserScript> scripts = store.listScripts();
        if (scripts.isEmpty()) {
            note("暂无脚本；可点击上方恢复内置脚本或新建。");
            return;
        }
        boolean canRunOnCurrent = BrowserUrls.allowed(currentUrl);
        for (BrowserScript s : scripts) {
            LinearLayout card = card();

            TextView title = new TextView(this);
            String tag = s.builtin ? "[内置] " : "";
            title.setText((s.enabled ? "✓ " : "○ ") + tag + s.name);
            ToolUi.text(title, s.enabled ? ink : muted, 15);
            title.setTypeface(null, Typeface.BOLD);
            card.addView(title);

            TextView meta = new TextView(this);
            meta.setText("匹配: " + s.match.replace('\n', ' ') + " · 时机: " + s.runAtLabel());
            ToolUi.text(meta, muted, 12);
            meta.setPadding(0, dp(4), 0, 0);
            card.addView(meta);

            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setPadding(0, dp(10), 0, 0);
            actions.addView(smallBtn(s.enabled ? "停用" : "启用", false, () -> {
                s.enabled = !s.enabled;
                try { store.saveScript(s); render(); } catch (Exception ex) { toast(ex.getMessage()); }
            }), rowWeightLp(0));
            if (canRunOnCurrent) {
                actions.addView(smallBtn("当前页运行", false, () -> {
                    setResult(RESULT_OK, new Intent().putExtra(EXTRA_RUN_SCRIPT_ID, s.id));
                    finish();
                }), rowWeightLp(dp(6)));
            }
            actions.addView(smallBtn("编辑", false, () -> editScriptDialog(s, "")), rowWeightLp(dp(6)));
            actions.addView(smallBtn("删除", true, () -> confirmDeleteScript(s)), rowWeightLp(dp(6)));
            card.addView(actions);
            body.addView(card, cardLp());
        }
    }

    private void renderLogs() {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.addView(smallBtn("刷新日志", false, this::render), rowWeightLp(0));
        top.addView(smallBtn("清空日志", true, () -> { store.clearLogs(); render(); }), rowWeightLp(dp(8)));
        body.addView(top);

        List<JSONObject> logs = store.listLogs();
        if (logs.isEmpty()) {
            note("暂无运行日志。脚本调用 PK.log(...)、PK.notify(...) 或发生错误时会自动记在这里。");
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault());
        for (JSONObject row : logs) {
            LinearLayout card = card();
            String level = row.optString("level", "LOG");
            String source = row.optString("source", "脚本");
            long time = row.optLong("time", 0);
            String headText = fmt.format(new Date(time)) + "  [" + level + "] " + source;

            TextView head = new TextView(this);
            head.setText(headText);
            int levelColor = "ERR".equals(level) ? Color.parseColor("#D9534F")
                    : ("NOTIFY".equals(level) ? accent : muted);
            ToolUi.text(head, levelColor, 12);
            head.setTypeface(null, Typeface.BOLD);
            card.addView(head);

            TextView msg = new TextView(this);
            msg.setText(row.optString("message", ""));
            ToolUi.text(msg, ink, 13);
            msg.setTextIsSelectable(true);
            msg.setPadding(0, dp(3), 0, 0);
            card.addView(msg);
            body.addView(card, cardLp());
        }
    }

    // ---------------------------------------------------------------- dialogs

    private void editScriptDialog(BrowserScript existing, String prefillMatch) {
        final boolean isNew = existing == null;
        final BrowserScript target = isNew ? new BrowserScript() : existing;

        LinearLayout form = dialogForm();
        EditText nameInput = dialogField(form, "脚本名称", "例如：自动签到 / 监控价格", isNew ? "" : target.name);
        EditText matchInput = dialogField(form, "匹配网址（每行或逗号分隔，* 表示全部）", "* 或 example.com 或 *://*.example.com/*",
                isNew ? (prefillMatch.isEmpty() ? "*" : prefillMatch) : target.match);
        matchInput.setSingleLine(false);
        matchInput.setMaxLines(3);

        dialogLabel(form, "执行时机");
        Spinner timingSpinner = new Spinner(this);
        String[] timingLabels = {"页面加载完成（推荐）", "页面开始时（document-start）", "定时轮询（在匹配页循环执行）"};
        ArrayAdapter<String> timingAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, timingLabels);
        timingAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        timingSpinner.setAdapter(timingAdapter);
        String normRunAt = BrowserScript.normalizeRunAt(target.runAt);
        timingSpinner.setSelection(BrowserScript.RUN_AT_START.equals(normRunAt) ? 1
                : (BrowserScript.RUN_AT_INTERVAL.equals(normRunAt) ? 2 : 0));
        form.addView(timingSpinner);

        EditText intervalInput = dialogField(form, "轮询间隔秒数（仅定时轮询生效，最少 3 秒）", "15",
                String.valueOf(Math.max(3, target.intervalSec > 0 ? target.intervalSec : 15)));
        intervalInput.setInputType(InputType.TYPE_CLASS_NUMBER);

        EditText codeInput = dialogField(form, "JavaScript 代码（支持 await 与 // ==UserScript==）",
                "PK.log('当前标题: ' + document.title);", isNew ? "" : target.code);
        codeInput.setSingleLine(false);
        codeInput.setMinLines(6);
        codeInput.setMaxLines(14);
        codeInput.setGravity(Gravity.TOP | Gravity.START);
        codeInput.setTypeface(Typeface.MONOSPACE);
        codeInput.setTextSize(13);

        LinearLayout helperRow = new LinearLayout(this);
        helperRow.setOrientation(LinearLayout.HORIZONTAL);
        helperRow.setPadding(0, dp(8), 0, 0);
        helperRow.addView(smallBtn("识别 UserScript 头", false, () -> {
            BrowserScript.UserScriptMeta meta = BrowserScript.parseUserScriptMetadata(codeInput.getText().toString());
            if (!meta.name.isEmpty()) nameInput.setText(meta.name);
            if (!meta.match.isEmpty()) matchInput.setText(meta.match);
            if (!meta.runAt.isEmpty()) {
                timingSpinner.setSelection(BrowserScript.RUN_AT_START.equals(meta.runAt) ? 1
                        : (BrowserScript.RUN_AT_INTERVAL.equals(meta.runAt) ? 2 : 0));
            }
            if (meta.intervalSec > 0) intervalInput.setText(String.valueOf(meta.intervalSec));
            toast(meta.name.isEmpty() && meta.match.isEmpty() && meta.runAt.isEmpty()
                    ? "未检测到 ==UserScript== 元数据" : "已填充脚本信息");
        }), rowWeightLp(0));
        helperRow.addView(smallBtn("插入内置模板", false, () -> showTemplatePicker(tpl -> {
            if (nameInput.getText().toString().trim().isEmpty()) nameInput.setText(tpl.name);
            timingSpinner.setSelection(BrowserScript.RUN_AT_START.equals(tpl.runAt) ? 1
                    : (BrowserScript.RUN_AT_INTERVAL.equals(tpl.runAt) ? 2 : 0));
            if (tpl.intervalSec > 0) intervalInput.setText(String.valueOf(tpl.intervalSec));
            codeInput.setText(tpl.code);
        })), rowWeightLp(dp(8)));
        form.addView(helperRow);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(isNew ? "新建浏览器脚本" : "编辑浏览器脚本")
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnDismissListener(d -> dialogOpen = false);
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String code = codeInput.getText().toString();
            if (code.trim().isEmpty()) { codeInput.setError("请输入脚本代码"); return; }
            BrowserScript.UserScriptMeta meta = BrowserScript.parseUserScriptMetadata(code);
            String name = nameInput.getText().toString().trim();
            if (name.isEmpty()) name = meta.name.isEmpty() ? "未命名脚本" : meta.name;
            String match = matchInput.getText().toString().trim();
            if (match.isEmpty()) match = meta.match.isEmpty() ? "*" : meta.match;
            int pos = timingSpinner.getSelectedItemPosition();
            String runAt = pos == 1 ? BrowserScript.RUN_AT_START : (pos == 2 ? BrowserScript.RUN_AT_INTERVAL : BrowserScript.RUN_AT_END);
            int interval = 0;
            if (BrowserScript.RUN_AT_INTERVAL.equals(runAt)) {
                try { interval = Math.max(3, Integer.parseInt(intervalInput.getText().toString().trim())); }
                catch (Exception ex) { interval = 15; }
            }
            target.name = name;
            target.match = match;
            target.runAt = runAt;
            target.intervalSec = interval;
            target.code = code;
            try {
                store.saveScript(target);
                dialog.dismiss();
                render();
                toast("脚本已保存");
            } catch (Exception ex) {
                toast("保存失败：" + ex.getMessage());
            }
        }));
        dialogOpen = true;
        dialog.show();
    }

    private void editTaskDialog(BrowserTask existing, String prefillUrl, String prefillTitle) {
        final boolean isNew = existing == null;
        final BrowserTask target = isNew ? new BrowserTask() : existing;
        final List<BrowserScript> scripts = store.listScripts();

        LinearLayout form = dialogForm();
        EditText nameInput = dialogField(form, "任务名称", "例如：每日签到 / 挂机刷课 / 页面监控",
                isNew ? (prefillTitle.isEmpty() ? "" : prefillTitle) : target.name);
        EditText urlInput = dialogField(form, "目标网页地址", "https://...",
                isNew ? prefillUrl : target.url);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

        dialogLabel(form, "后台运行模式");
        Spinner modeSpinner = new Spinner(this);
        String[] modeLabels = {"保活轮询（打开一次页面，定时在当前页执行脚本）", "定时刷新（每次先重新加载网页，再执行脚本）"};
        ArrayAdapter<String> modeAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, modeLabels);
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modeSpinner.setAdapter(modeAdapter);
        modeSpinner.setSelection(BrowserTask.MODE_RELOAD_LOOP.equals(target.mode) ? 1 : 0);
        form.addView(modeSpinner);

        EditText intervalInput = dialogField(form, "执行间隔（秒，最少 3 秒）", "15",
                String.valueOf(BrowserTask.clampInterval(target.intervalSec)));
        intervalInput.setInputType(InputType.TYPE_CLASS_NUMBER);

        dialogLabel(form, "关联已保存脚本（可选）");
        Spinner scriptSpinner = new Spinner(this);
        List<String> scriptLabels = new ArrayList<>();
        scriptLabels.add("仅执行下方内联代码");
        int selectedScript = 0;
        for (int i = 0; i < scripts.size(); i++) {
            BrowserScript s = scripts.get(i);
            scriptLabels.add((s.builtin ? "[内置] " : "") + s.name);
            if (!isNew && s.id.equals(target.scriptId)) selectedScript = i + 1;
        }
        ArrayAdapter<String> scriptAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, scriptLabels);
        scriptAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        scriptSpinner.setAdapter(scriptAdapter);
        scriptSpinner.setSelection(selectedScript);
        form.addView(scriptSpinner);

        EditText codeInput = dialogField(form, "内联 JS 代码（可选；若已关联脚本可留空）",
                "PK.log('检查完成: ' + document.title);", isNew ? "" : target.inlineCode);
        codeInput.setSingleLine(false);
        codeInput.setMinLines(5);
        codeInput.setMaxLines(12);
        codeInput.setGravity(Gravity.TOP | Gravity.START);
        codeInput.setTypeface(Typeface.MONOSPACE);
        codeInput.setTextSize(13);

        LinearLayout tplRow = new LinearLayout(this);
        tplRow.setPadding(0, dp(8), 0, 0);
        tplRow.addView(smallBtn("插入内置模板", false, () -> showTemplatePicker(tpl -> {
            if (nameInput.getText().toString().trim().isEmpty()) nameInput.setText(tpl.name);
            codeInput.setText(tpl.code);
        })), rowWeightLp(0));
        form.addView(tplRow);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(isNew ? "新建后台网页任务" : "编辑后台网页任务")
                .setView(scroll)
                .setPositiveButton("保存并启动", null)
                .setNeutralButton("仅保存", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnDismissListener(d -> dialogOpen = false);
        dialog.setOnShowListener(d -> {
            View.OnClickListener saveAction = v -> {
                boolean startNow = v == dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                String fixedUrl;
                try { fixedUrl = BrowserUrls.address(urlInput.getText().toString()); }
                catch (Exception ex) { urlInput.setError(ex.getMessage()); return; }
                int interval;
                try { interval = BrowserTask.clampInterval(Integer.parseInt(intervalInput.getText().toString().trim())); }
                catch (Exception ex) { intervalInput.setError("请输入有效秒数"); return; }

                int sIdx = scriptSpinner.getSelectedItemPosition();
                target.scriptId = sIdx > 0 && sIdx - 1 < scripts.size() ? scripts.get(sIdx - 1).id : "";
                target.inlineCode = codeInput.getText().toString();
                String name = nameInput.getText().toString().trim();
                target.name = name.isEmpty() ? fixedUrl : name;
                target.url = fixedUrl;
                target.mode = modeSpinner.getSelectedItemPosition() == 1 ? BrowserTask.MODE_RELOAD_LOOP : BrowserTask.MODE_KEEP_ALIVE;
                target.intervalSec = interval;
                if (startNow) target.enabled = true;
                try {
                    store.saveTask(target);
                    dialog.dismiss();
                    if (startNow) {
                        ensureNotificationPermission();
                        BrowserTaskService.startTask(this, target.id);
                        toast("后台任务已启动");
                        ticker.postDelayed(this::render, 400);
                    } else {
                        render();
                        toast("任务已保存");
                    }
                } catch (Exception ex) {
                    toast("保存失败：" + ex.getMessage());
                }
            };
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(saveAction);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(saveAction);
        });
        dialogOpen = true;
        dialog.show();
    }

    private interface TemplatePick { void onPick(BrowserScript template); }

    private void showTemplatePicker(TemplatePick pick) {
        List<BrowserScript> list = BrowserScript.templates();
        String[] names = new String[list.size()];
        for (int i = 0; i < list.size(); i++) names[i] = list.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle("选择内置脚本模板")
                .setItems(names, (d, which) -> pick.onPick(list.get(which)))
                .show();
    }

    private void confirmDeleteTask(BrowserTask task) {
        new AlertDialog.Builder(this).setTitle("删除后台任务？")
                .setMessage("将停止并移除「" + task.name + "」。")
                .setPositiveButton("删除", (d, w) -> {
                    BrowserTaskService.stopTask(this, task.id);
                    try { store.deleteTask(task.id); render(); }
                    catch (Exception ex) { toast(ex.getMessage()); }
                }).setNegativeButton("取消", null).show();
    }

    private void confirmDeleteScript(BrowserScript script) {
        String note = script.builtin ? "这是内置通用脚本，删除后仍可随时通过「恢复/同步内置脚本」找回。" : "将删除「" + script.name + "」，无法撤销。";
        new AlertDialog.Builder(this).setTitle("删除脚本？")
                .setMessage(note)
                .setPositiveButton("删除", (d, w) -> {
                    try { store.deleteScript(script.id); render(); }
                    catch (Exception ex) { toast(ex.getMessage()); }
                }).setNegativeButton("取消", null).show();
    }

    private void showGuideDialog() {
        final String guide = loadScriptGuide();
        TextView view = new TextView(this);
        view.setText(guide);
        ToolUi.text(view, ink, 13);
        view.setTextIsSelectable(true);
        view.setPadding(dp(16), dp(12), dp(16), dp(12));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);

        final boolean hasPage = BrowserUrls.allowed(currentUrl);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("脚本浏览器开发规范（发给 AI）")
                .setView(scroll)
                .setPositiveButton(hasPage ? "复制规范 + 当前网页" : "复制完整规范", (d, w) -> {
                    String payload = hasPage ? buildAgentPromptWithPage(guide) : guide;
                    copyToClipboard(payload, hasPage ? "已复制开发规范与当前网页信息" : "已复制开发规范，可直接发给 AI");
                })
                .setNegativeButton("关闭", null);
        if (hasPage) {
            builder.setNeutralButton("仅复制纯规范", (d, w) ->
                    copyToClipboard(guide, "已复制纯开发规范"));
        }
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> dialogOpen = false);
        dialogOpen = true;
        dialog.show();
    }

    private String buildAgentPromptWithPage(String guide) {
        StringBuilder sb = new StringBuilder();
        sb.append("请根据以下目标网页与我的需求，生成可直接导入拾用（PocketKit）「脚本浏览器（N05）」的脚本或后台任务：\n");
        if (!currentTitle.isEmpty()) sb.append("- 目标网页标题：").append(currentTitle).append('\n');
        sb.append("- 目标网页地址：").append(currentUrl).append('\n');
        sb.append("- 我的具体需求：【请在此描述你要自动执行的网页任务】\n\n---\n\n");
        sb.append(guide);
        return sb.toString();
    }

    private String loadScriptGuide() {
        try (InputStream stream = getAssets().open("browser/script-guide.md");
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = stream.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            return "读取内置规范失败：" + ex.getMessage();
        }
    }

    private void showImportDialog() {
        LinearLayout form = dialogForm();
        TextView hint = new TextView(this);
        hint.setText("直接粘贴其他 AI 回复的 // ==UserScript== 代码块、PocketKit JSON 对象或普通 JS（自动剥离 Markdown 代码块围栏）。");
        ToolUi.text(hint, muted, 12);
        form.addView(hint);

        EditText input = dialogField(form, "粘贴脚本或 JSON 内容", "// ==UserScript== ... 或 {\"type\":\"task\",...}", "");
        input.setSingleLine(false);
        input.setMinLines(8);
        input.setMaxLines(16);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(12);

        LinearLayout pasteRow = new LinearLayout(this);
        pasteRow.setPadding(0, dp(8), 0, 0);
        pasteRow.addView(smallBtn("从剪贴板粘贴", false, () -> {
            String clip = readClipboard();
            if (clip.isEmpty()) toast("剪贴板为空");
            else input.setText(clip);
        }), rowWeightLp(0));
        form.addView(pasteRow);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("一键导入脚本 / 后台任务")
                .setView(scroll)
                .setPositiveButton("直接导入", null)
                .setNeutralButton("解析并编辑", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnDismissListener(d -> dialogOpen = false);
        dialog.setOnShowListener(d -> {
            View.OnClickListener handlerClick = v -> {
                boolean editFirst = v == dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                try {
                    BrowserScript.ImportResult parsed = BrowserScript.parseImport(
                            input.getText().toString(), currentTitle, currentUrl);
                    dialog.dismiss();
                    if (parsed.task != null) {
                        tab = TAB_TASKS;
                        if (editFirst) {
                            editTaskDialog(parsed.task, parsed.task.url, parsed.task.name);
                        } else {
                            store.saveTask(parsed.task);
                            render();
                            toast("已导入后台任务：" + parsed.task.name);
                        }
                    } else if (parsed.script != null) {
                        tab = TAB_SCRIPTS;
                        if (editFirst) {
                            editScriptDialog(parsed.script, parsed.script.match);
                        } else {
                            store.saveScript(parsed.script);
                            render();
                            toast("已导入浏览器脚本：" + parsed.script.name);
                        }
                    }
                } catch (Exception ex) {
                    input.setError(ex.getMessage());
                }
            };
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(handlerClick);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(handlerClick);
        });
        dialogOpen = true;
        dialog.show();
    }

    private void copyToClipboard(String text, String okToast) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("PocketKit 脚本规范", text));
            toast(okToast);
        }
    }

    private String readClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) {
            return "";
        }
        CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
        return cs == null ? "" : cs.toString();
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 201);
        }
    }

    // ---------------------------------------------------------------- UI helpers

    private LinearLayout card() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        box.setBackground(ToolUi.fill(surface, dp(16), outline, dp(1)));
        return box;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        return lp;
    }

    private LinearLayout.LayoutParams rowWeightLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private Button smallBtn(String text, boolean danger, Runnable onClick) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setPadding(dp(8), 0, dp(8), 0);
        int bg = danger ? Color.parseColor("#B3261E") : accent;
        ToolUi.text(b, ToolUi.onAccentColor(bg), 13);
        b.setBackground(ToolUi.ripple(this, bg, dp(10), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private LinearLayout dialogForm() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(8), dp(18), dp(8));
        return form;
    }

    private void dialogLabel(LinearLayout form, String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        ToolUi.text(tv, muted, 12);
        tv.setPadding(0, dp(8), 0, dp(2));
        form.addView(tv);
    }

    private EditText dialogField(LinearLayout form, String label, String hint, String value) {
        dialogLabel(form, label);
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value == null ? "" : value);
        et.setSingleLine(true);
        et.setTextSize(14);
        form.addView(et);
        return et;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg == null ? "操作未完成" : msg, Toast.LENGTH_SHORT).show();
    }
}
