package cn.xianhua.pocketkit;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.webkit.ScriptHandler;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import cn.xianhua.pocketkit.browser.BrowserProcessLock;
import cn.xianhua.pocketkit.browser.BrowserScript;
import cn.xianhua.pocketkit.browser.BrowserScriptBridge;
import cn.xianhua.pocketkit.browser.BrowserScriptStore;
import cn.xianhua.pocketkit.browser.BrowserTaskService;
import cn.xianhua.pocketkit.browser.BrowserUrls;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Minimal Via-style persistent browser dedicated to userscripts and background web tasks (N05).
 * Runs in :script_browser with a persistent WebView profile ("script_browser") completely
 * isolated from N02 PrivateBrowserActivity so login sessions survive restarts and background runs.
 */
public final class ScriptBrowserActivity extends Activity {
    private static final int MAX_TABS = 10;
    private static final int REQ_SCRIPTS = 401;

    public static boolean supports(String id) { return "N05".equals(id); }
    public static String limitation(String id) { return ""; }

    private static final class Tab {
        WebView view;
        String url = "";
        String title = "";
        String defaultUa = "";
        int version;
        int lastStartVersion = -1;
        int lastEndVersion = -1;
        boolean loading;
        boolean desktopMode;
        Tab opener;
        final List<ScriptHandler> userStartScripts = new ArrayList<>();
        final Map<String, Long> intervalLastRun = new HashMap<>();
    }

    private static final class Row {
        final String title;
        final String subtitle;
        String badgeText;
        boolean badgeOn;
        Runnable run, close, badgeClick;
        boolean highlight;
        Row(String title, String subtitle) { this.title = title; this.subtitle = subtitle; }
    }

    private final List<Tab> tabs = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BrowserScriptStore store;
    private BrowserScriptBridge scriptBridge;
    private List<BrowserScript> cachedScripts = new ArrayList<>();
    private int active = -1;
    private FrameLayout root, viewport, sheetHost;
    private LinearLayout column, chrome, addressPill, findBar, startPage;
    private View chromeDivider;
    private EditText address, findInput;
    private TextView backGlyph, forwardGlyph, actionGlyph, scriptGlyph, tabCount, menuGlyph, findCount, findPrevGlyph, findNextGlyph, findCloseGlyph;
    private ProgressBar progress;
    private ToolUi.Palette palette;
    private int lastNightMode;
    private int ink, muted, surface, accent, base, outline;
    private boolean leaving, resumed, uiCounted, storeInitialized;
    private Object backCallback;

    private final Runnable scriptIntervalTick = new Runnable() {
        @Override public void run() {
            if (!resumed || leaving) return;
            runIntervalScriptsOnTabs();
            syncScriptBadge();
            handler.postDelayed(this, 1000L);
        }
    };

    @Override protected void onCreate(Bundle state) {
        getIntent().putExtra("title", "脚本浏览器").putExtra("tool_id", "N05");
        super.onCreate(null);
        buildUi();
        if (Build.VERSION.SDK_INT >= 33) backCallback = Api33Back.register(this);
        try {
            BrowserProcessLock.ensureWebViewProfile();
            store = BrowserScriptStore.getInstance(this);
            scriptBridge = new BrowserScriptBridge(this, store, handler, taskId -> {
                Tab t = current();
                if (t != null && t.view != null) t.view.reload();
            });
            BrowserProcessLock.uiOpened();
            uiCounted = true;
            if (store.isHydrated()) {
                onStoreReady();
            } else {
                store.initializeAsync(() -> handler.post(() -> {
                    if (!leaving && !isFinishing() && !isDestroyed()) {
                        onStoreReady();
                    }
                }));
            }
        } catch (Exception | LinkageError ex) {
            startPage.removeAllViews();
            TextView text = new TextView(this);
            ToolUi.text(text, ink, 15);
            text.setGravity(Gravity.CENTER);
            text.setPadding(dp(28), dp(28), dp(28), dp(28));
            text.setText("无法启动脚本浏览器。\n" + ex.getMessage());
            startPage.addView(text, new LinearLayout.LayoutParams(-1, -2));
            startPage.bringToFront();
            startPage.setVisibility(View.VISIBLE);
        }
    }

    private void onStoreReady() {
        if (storeInitialized) return;
        storeInitialized = true;
        reloadScriptsCache();
        restoreTabs();
        maybeAutoResumeTasks();
    }

    private void maybeAutoResumeTasks() {
        if (store == null || BrowserProcessLock.isTaskServiceRunning()) return;
        JSONObject settings = store.readSettings();
        if (settings.optBoolean("autoResumeTasksOnOpen", true) && store.hasEnabledTasks()) {
            try {
                BrowserTaskService.startAllEnabled(this);
                toast("已带登录态自动恢复后台挂机任务");
            } catch (Exception ex) {
                store.appendLog("自动恢复", "ERR", "拉起后台任务失败：" + ex.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- layout

    private void applyPaletteTokens(ToolUi.Palette next) {
        palette = next;
        ink = next.ink;
        muted = next.muted;
        surface = next.surface;
        accent = next.accent;
        base = next.base;
        outline = next.outline;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig == null) return;
        int nightMode = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (nightMode == lastNightMode) return;
        lastNightMode = nightMode;
        applyPaletteTokens(ToolUi.Palette.from(newConfig));
        applyThemeToViews();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !palette.dark);
        }
    }

    private void applyThemeToViews() {
        if (root != null) root.setBackgroundColor(base);
        if (chrome != null) chrome.setBackgroundColor(surface);
        if (addressPill != null) addressPill.setBackground(ToolUi.ripple(this, base, dp(17), Color.TRANSPARENT, 0));
        if (address != null) {
            address.setTextColor(ink);
            address.setHintTextColor(muted);
        }
        if (backGlyph != null) backGlyph.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(16), Color.TRANSPARENT, 0));
        if (forwardGlyph != null) forwardGlyph.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(16), Color.TRANSPARENT, 0));
        if (actionGlyph != null) {
            actionGlyph.setTextColor(ink);
            actionGlyph.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(16), Color.TRANSPARENT, 0));
        }
        if (scriptGlyph != null) scriptGlyph.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(16), Color.TRANSPARENT, 0));
        if (tabCount != null) {
            tabCount.setTextColor(ink);
            tabCount.setBackground(ToolUi.ripple(this, base, dp(12), Color.TRANSPARENT, 0));
        }
        if (menuGlyph != null) {
            menuGlyph.setTextColor(ink);
            menuGlyph.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(16), Color.TRANSPARENT, 0));
        }
        if (chromeDivider != null) chromeDivider.setBackgroundColor(outline);
        if (findBar != null) findBar.setBackgroundColor(surface);
        if (findInput != null) {
            findInput.setTextColor(ink);
            findInput.setHintTextColor(muted);
            findInput.setBackground(ToolUi.ripple(this, base, dp(14), Color.TRANSPARENT, 0));
        }
        if (findCount != null) findCount.setTextColor(muted);
        if (findPrevGlyph != null) findPrevGlyph.setTextColor(ink);
        if (findNextGlyph != null) findNextGlyph.setTextColor(ink);
        if (findCloseGlyph != null) findCloseGlyph.setTextColor(ink);
        if (startPage != null) {
            startPage.setBackgroundColor(base);
            if (storeInitialized) rebuildStartPage();
        }
        syncNav();
        syncActionGlyph();
        syncScriptBadge();
    }

    private void buildUi() {
        Configuration config = getResources().getConfiguration();
        lastNightMode = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        applyPaletteTokens(ToolUi.Palette.from(config));
        boolean dark = palette.dark;

        root = new FrameLayout(this);
        root.setBackgroundColor(base);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets edge = WindowInsetsHelper.edgeInsets(insets, true);
            column.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            if (sheetHost != null) sheetHost.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));

        chrome = buildChrome();
        column.addView(chrome, new LinearLayout.LayoutParams(-1, -2));

        findBar = buildFindBar();
        findBar.setVisibility(View.GONE);
        column.addView(findBar, new LinearLayout.LayoutParams(-1, -2));

        viewport = new FrameLayout(this);
        column.addView(viewport, new LinearLayout.LayoutParams(-1, 0, 1));

        startPage = new LinearLayout(this);
        startPage.setOrientation(LinearLayout.VERTICAL);
        startPage.setGravity(Gravity.CENTER);
        startPage.setBackgroundColor(base);
        startPage.setPadding(dp(24), dp(24), dp(24), dp(24));
        startPage.setOnClickListener(v -> focusAddress());
        viewport.addView(startPage, new FrameLayout.LayoutParams(-1, -1));

        sheetHost = new FrameLayout(this);
        sheetHost.setVisibility(View.GONE);
        root.addView(sheetHost, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
        }
        root.requestApplyInsets();
    }

    private void rebuildStartPage() {
        startPage.removeAllViews();
        TextView title = new TextView(this);
        title.setText("脚本浏览器");
        ToolUi.text(title, ink, 22);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        startPage.addView(title, new LinearLayout.LayoutParams(-1, -2));

        TextView hint = new TextView(this);
        hint.setText("极简持久登录态 · 内置通用脚本 · 后台持续挂机");
        ToolUi.text(hint, muted, 13);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(6), 0, dp(16));
        startPage.addView(hint, new LinearLayout.LayoutParams(-1, -2));

        JSONObject rt = store == null ? new JSONObject() : store.readRuntimeState();
        boolean bgOn = BrowserProcessLock.isTaskServiceRunning() || rt.optBoolean("running", false);
        int enabledScripts = 0;
        for (BrowserScript s : cachedScripts) if (s.enabled) enabledScripts++;

        TextView statusPill = new TextView(this);
        if (bgOn) {
            int cnt = rt.optInt("activeCount", 1);
            long execs = rt.optLong("totalExecutions", 0);
            statusPill.setText("⚡ 后台挂机运行中（" + cnt + " 任务 · 执行 " + execs + " 次）");
            ToolUi.text(statusPill, ToolUi.onAccentColor(accent), 13);
            statusPill.setBackground(ToolUi.ripple(this, accent, dp(14), Color.TRANSPARENT, 0));
        } else {
            statusPill.setText("⚙ 管理脚本与后台任务（已启用 " + enabledScripts + " 个脚本）");
            ToolUi.text(statusPill, accent, 13);
            statusPill.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1)));
        }
        statusPill.setGravity(Gravity.CENTER);
        statusPill.setPadding(dp(16), dp(11), dp(16), dp(11));
        statusPill.setOnClickListener(v -> openScriptsManager(false, bgOn ? "tasks" : "scripts"));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(dp(290), -2);
        sLp.bottomMargin = dp(10);
        startPage.addView(statusPill, sLp);

        if (!bgOn && store != null && store.hasEnabledTasks()) {
            TextView startBg = new TextView(this);
            startBg.setText("▶ 一键启动全部已启用后台任务");
            ToolUi.text(startBg, ink, 13);
            startBg.setGravity(Gravity.CENTER);
            startBg.setPadding(dp(16), dp(10), dp(16), dp(10));
            startBg.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1)));
            startBg.setOnClickListener(v -> {
                BrowserTaskService.startAllEnabled(this);
                toast("正在启动后台任务…");
                handler.postDelayed(this::rebuildStartPage, 450);
            });
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(290), -2);
            bLp.bottomMargin = dp(14);
            startPage.addView(startBg, bLp);
        }

        if (store != null) {
            JSONArray bookmarks = store.readBookmarks();
            int show = Math.min(bookmarks.length(), 6);
            if (show > 0) {
                TextView bmLabel = new TextView(this);
                bmLabel.setText("快捷书签");
                ToolUi.text(bmLabel, muted, 12);
                bmLabel.setGravity(Gravity.CENTER);
                bmLabel.setPadding(0, dp(4), 0, dp(8));
                startPage.addView(bmLabel, new LinearLayout.LayoutParams(-1, -2));
                for (int i = 0; i < show; i++) {
                    JSONObject item = bookmarks.optJSONObject(i);
                    if (item == null) continue;
                    final String bUrl = item.optString("url", "");
                    if (!BrowserUrls.allowed(bUrl)) continue;
                    String bTitle = item.optString("title", bUrl);
                    TextView chip = new TextView(this);
                    chip.setText(bTitle);
                    ToolUi.text(chip, ink, 14);
                    chip.setSingleLine(true);
                    chip.setEllipsize(TextUtils.TruncateAt.END);
                    chip.setGravity(Gravity.CENTER);
                    chip.setPadding(dp(16), dp(10), dp(16), dp(10));
                    chip.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1)));
                    chip.setOnClickListener(v -> openUrl(bUrl));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(260), -2);
                    lp.bottomMargin = dp(8);
                    startPage.addView(chip, lp);
                }
            }
        }
    }

    private LinearLayout buildChrome() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(surface);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), dp(6), dp(4), dp(6));
        bar.addView(row, new LinearLayout.LayoutParams(-1, dp(48)));

        backGlyph = glyph("←", 19);
        backGlyph.setContentDescription("后退");
        backGlyph.setOnClickListener(v -> { Tab t = current(); if (!leaving && t != null && t.view.canGoBack()) t.view.goBack(); });
        row.addView(backGlyph, new LinearLayout.LayoutParams(dp(34), -1));

        forwardGlyph = glyph("→", 19);
        forwardGlyph.setContentDescription("前进");
        forwardGlyph.setOnClickListener(v -> { Tab t = current(); if (!leaving && t != null && t.view.canGoForward()) t.view.goForward(); });
        row.addView(forwardGlyph, new LinearLayout.LayoutParams(dp(34), -1));

        address = new EditText(this);
        address.setSingleLine(true);
        address.setHint("搜索或输入网址");
        address.setHintTextColor(muted);
        address.setTextColor(ink);
        address.setTextSize(14);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setBackground(null);
        address.setPadding(dp(10), 0, dp(4), 0);
        address.setCursorVisible(false);
        address.setSelectAllOnFocus(true);
        address.setOnClickListener(v -> {
            if (!address.hasFocus()) return;
            address.setCursorVisible(true);
            InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (ime != null) ime.showSoftInput(address, InputMethodManager.SHOW_IMPLICIT);
        });
        address.setOnFocusChangeListener((v, focused) -> {
            if (focused) {
                Tab t = current();
                address.setText(t == null || t.url.isEmpty() ? "" : t.url);
                address.selectAll();
                address.setCursorVisible(true);
                syncActionGlyph();
                address.postDelayed(() -> {
                    InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (ime != null) ime.showSoftInput(address, InputMethodManager.SHOW_IMPLICIT);
                }, 120);
            } else {
                address.setCursorVisible(false);
                InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (ime != null) ime.hideSoftInputFromWindow(address.getWindowToken(), 0);
                syncAddress();
                syncActionGlyph();
            }
        });
        address.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_GO || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_UP)) {
                if (!leaving) try { navigate(); } catch (Exception ex) { address.setError(ex.getMessage()); }
                return true;
            }
            return false;
        });

        addressPill = new LinearLayout(this);
        addressPill.setOrientation(LinearLayout.HORIZONTAL);
        addressPill.setGravity(Gravity.CENTER_VERTICAL);
        addressPill.setBackground(ToolUi.ripple(this, base, dp(17), Color.TRANSPARENT, 0));
        addressPill.addView(address, new LinearLayout.LayoutParams(0, -1, 1));

        actionGlyph = glyph("↻", 15);
        actionGlyph.setContentDescription("刷新页面");
        actionGlyph.setOnClickListener(v -> onActionGlyphTap());
        addressPill.addView(actionGlyph, new LinearLayout.LayoutParams(dp(30), -1));

        LinearLayout.LayoutParams addressLayout = new LinearLayout.LayoutParams(0, dp(36), 1);
        addressLayout.setMargins(dp(2), 0, dp(2), 0);
        row.addView(addressPill, addressLayout);

        scriptGlyph = glyph("⚡", 15);
        scriptGlyph.setContentDescription("用户脚本");
        scriptGlyph.setOnClickListener(v -> { if (!leaving) openScriptsQuickSheet(); });
        row.addView(scriptGlyph, new LinearLayout.LayoutParams(dp(30), -1));

        tabCount = glyph("1", 12);
        tabCount.setContentDescription("标签页");
        tabCount.setTypeface(null, Typeface.BOLD);
        tabCount.setBackground(ToolUi.ripple(this, base, dp(12), Color.TRANSPARENT, 0));
        tabCount.setOnClickListener(v -> { if (!leaving) openTabs(); });
        row.addView(tabCount, new LinearLayout.LayoutParams(dp(24), dp(24)));

        menuGlyph = glyph("⋮", 19);
        menuGlyph.setContentDescription("更多选项");
        menuGlyph.setOnClickListener(v -> { if (!leaving) showMenu(); });
        LinearLayout.LayoutParams menuLayout = new LinearLayout.LayoutParams(dp(32), -1);
        menuLayout.setMargins(dp(2), 0, 0, 0);
        row.addView(menuGlyph, menuLayout);

        ToolUi.expandTouchTarget(row, backGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(row, forwardGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(row, addressPill, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(row, actionGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(row, scriptGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(row, tabCount, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(row, menuGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);

        chromeDivider = new View(this);
        chromeDivider.setBackgroundColor(outline);
        bar.addView(chromeDivider, new LinearLayout.LayoutParams(-1, Math.max(1, dp(0.5f))));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.INVISIBLE);
        bar.addView(progress, new LinearLayout.LayoutParams(-1, dp(2)));
        return bar;
    }

    private LinearLayout buildFindBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(surface);
        bar.setMinimumHeight(dp(48));
        bar.setPadding(dp(10), dp(4), dp(8), dp(6));

        findInput = new EditText(this);
        findInput.setSingleLine(true);
        findInput.setHint("在当前页查找…");
        findInput.setHintTextColor(muted);
        findInput.setTextColor(ink);
        findInput.setTextSize(14);
        findInput.setBackground(ToolUi.ripple(this, base, dp(14), Color.TRANSPARENT, 0));
        findInput.setPadding(dp(10), dp(6), dp(10), dp(6));
        findInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                Tab t = current();
                if (t == null || t.view == null) return;
                String q = s.toString();
                if (q.isEmpty()) {
                    t.view.clearMatches();
                    findCount.setText("0/0");
                } else {
                    t.view.findAllAsync(q);
                }
            }
        });
        bar.addView(findInput, new LinearLayout.LayoutParams(0, dp(48), 1));

        findCount = new TextView(this);
        findCount.setText("0/0");
        ToolUi.text(findCount, muted, 12);
        findCount.setPadding(dp(8), 0, dp(4), 0);
        bar.addView(findCount, new LinearLayout.LayoutParams(-2, -2));

        findPrevGlyph = glyph("↑", 16);
        findPrevGlyph.setContentDescription("上一个匹配");
        findPrevGlyph.setOnClickListener(v -> { Tab t = current(); if (t != null && t.view != null) t.view.findNext(false); });
        bar.addView(findPrevGlyph, new LinearLayout.LayoutParams(dp(34), dp(34)));

        findNextGlyph = glyph("↓", 16);
        findNextGlyph.setContentDescription("下一个匹配");
        findNextGlyph.setOnClickListener(v -> { Tab t = current(); if (t != null && t.view != null) t.view.findNext(true); });
        bar.addView(findNextGlyph, new LinearLayout.LayoutParams(dp(34), dp(34)));

        findCloseGlyph = glyph("✕", 15);
        findCloseGlyph.setContentDescription("关闭查找");
        findCloseGlyph.setOnClickListener(v -> closeFindBar());
        bar.addView(findCloseGlyph, new LinearLayout.LayoutParams(dp(34), dp(34)));
        ToolUi.expandTouchTarget(bar, findPrevGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(bar, findNextGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        ToolUi.expandTouchTarget(bar, findCloseGlyph, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
        return bar;
    }

    private void openFindBar() {
        if (findBar == null) return;
        findBar.setVisibility(View.VISIBLE);
        findInput.requestFocus();
        InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (ime != null) ime.showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT);
    }

    private void closeFindBar() {
        if (findBar == null) return;
        findBar.setVisibility(View.GONE);
        findInput.setText("");
        findCount.setText("0/0");
        Tab t = current();
        if (t != null && t.view != null) t.view.clearMatches();
        InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (ime != null) ime.hideSoftInputFromWindow(findInput.getWindowToken(), 0);
    }

    private void syncScriptBadge() {
        if (scriptGlyph == null) return;
        boolean bgOn = BrowserProcessLock.isTaskServiceRunning();
        scriptGlyph.setTextColor(bgOn ? accent : ink);
    }

    private void syncActionGlyph() {
        if (actionGlyph == null) return;
        if (address != null && address.hasFocus()) {
            actionGlyph.setText("✕");
            actionGlyph.setContentDescription("清除地址");
            actionGlyph.setVisibility(View.VISIBLE);
            return;
        }
        Tab t = current();
        if (t == null || t.url.isEmpty()) {
            actionGlyph.setVisibility(View.GONE);
        } else if (t.loading) {
            actionGlyph.setText("✕");
            actionGlyph.setContentDescription("停止加载");
            actionGlyph.setVisibility(View.VISIBLE);
        } else {
            actionGlyph.setText("↻");
            actionGlyph.setContentDescription("刷新页面");
            actionGlyph.setVisibility(View.VISIBLE);
        }
    }

    private void onActionGlyphTap() {
        if (leaving) return;
        if (address != null && address.hasFocus()) {
            address.setText("");
            return;
        }
        Tab t = current();
        if (t == null || t.view == null || t.url.isEmpty()) return;
        if (t.loading) t.view.stopLoading();
        else t.view.reload();
    }

    private TextView glyph(String text, float size) {
        TextView view = new TextView(this);
        view.setText(text);
        ToolUi.text(view, ink, size);
        view.setGravity(Gravity.CENTER);
        view.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(18), Color.TRANSPARENT, 0));
        return view;
    }

    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private Tab current() { return active >= 0 && active < tabs.size() ? tabs.get(active) : null; }

    // ---------------------------------------------------------------- tabs persistence

    private void restoreTabs() {
        JSONArray saved = store == null ? new JSONArray() : store.readSavedTabs();
        int loaded = 0;
        for (int i = 0; i < saved.length() && loaded < MAX_TABS; i++) {
            JSONObject item = saved.optJSONObject(i);
            if (item == null) continue;
            String url = item.optString("url", "");
            if (!BrowserUrls.allowed(url)) continue;
            Tab t = newTab(url, false);
            if (t != null) {
                t.title = item.optString("title", "");
                loaded++;
            }
        }
        if (tabs.isEmpty()) {
            tabs.add(newBlankTab());
        }
        select(0);
    }

    private void persistTabs() {
        if (store == null || !storeInitialized) return;
        JSONArray arr = new JSONArray();
        for (Tab t : tabs) {
            if (!BrowserUrls.allowed(t.url)) continue;
            try {
                arr.put(new JSONObject().put("url", t.url).put("title", t.title == null ? "" : t.title));
            } catch (Exception ignored) { }
        }
        store.writeSavedTabs(arr);
    }

    private Tab newBlankTab() {
        Tab tab = new Tab();
        tab.view = new WebView(this);
        configure(tab);
        tab.view.setWebViewClient(client(tab));
        tab.view.setWebChromeClient(chromeClient(tab));
        tab.view.setVisibility(View.GONE);
        attachStartScripts(tab);
        viewport.addView(tab.view, new FrameLayout.LayoutParams(-1, -1));
        return tab;
    }

    private Tab newTab(String url, boolean foreground) {
        if (tabs.size() >= MAX_TABS) { toast("最多同时打开 " + MAX_TABS + " 个标签页"); return null; }
        Tab tab = newBlankTab();
        tabs.add(tab);
        if (url != null && !url.isEmpty()) {
            String target;
            try { target = BrowserUrls.network(url); }
            catch (RuntimeException ex) {
                tabs.remove(tab);
                destroyTab(tab);
                toast(ex.getMessage());
                return null;
            }
            tab.url = target;
            tab.view.loadUrl(target);
        }
        if (foreground) select(tabs.size() - 1); else syncTabs();
        return tab;
    }

    private void select(int index) {
        if (index < 0 || index >= tabs.size()) return;
        active = index;
        if (address != null && address.hasFocus()) address.clearFocus();
        for (int i = 0; i < tabs.size(); i++) {
            Tab tab = tabs.get(i);
            if (tab.view != null) tab.view.setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
        Tab tab = current();
        boolean blank = tab == null || tab.url.isEmpty();
        if (blank) {
            rebuildStartPage();
            startPage.bringToFront();
        }
        startPage.setVisibility(blank ? View.VISIBLE : View.GONE);
        progress.setVisibility(tab != null && tab.loading ? View.VISIBLE : View.INVISIBLE);
        closeFindBar();
        syncAddress();
        syncNav();
        syncTabs();
        syncActionGlyph();
        syncScriptBadge();
        hideKeyboard();
    }

    private void syncTabs() { if (tabCount != null) tabCount.setText(String.valueOf(Math.max(1, tabs.size()))); }

    private void syncNav() {
        Tab tab = current();
        boolean back = tab != null && tab.view != null && tab.view.canGoBack();
        boolean forward = tab != null && tab.view != null && tab.view.canGoForward();
        backGlyph.setAlpha(back ? 1f : 0.3f);
        forwardGlyph.setAlpha(forward ? 1f : 0.3f);
    }

    private void syncAddress() {
        if (address == null || address.hasFocus()) return;
        Tab tab = current();
        String label = tab == null || tab.url.isEmpty() ? "" : compact(tab.url);
        if (!label.contentEquals(address.getText())) address.setText(label);
    }

    private String compact(String url) {
        try {
            String value = BrowserUrls.network(url);
            int scheme = value.indexOf("://");
            String rest = scheme < 0 ? value : value.substring(scheme + 3);
            if (rest.startsWith("www.")) rest = rest.substring(4);
            String host = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest;
            String path = rest.substring(host.length());
            if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            String label = host + path;
            return label.length() > 64 ? label.substring(0, 63) + "…" : label;
        } catch (RuntimeException ex) { return url; }
    }

    private void closeTab(int index) {
        if (index < 0 || index >= tabs.size()) return;
        Tab tab = tabs.remove(index);
        destroyTab(tab);
        if (tabs.isEmpty()) {
            hideSheet();
            tabs.add(newBlankTab());
            active = 0;
            select(0);
            persistTabs();
            return;
        }
        if (index < active) active--;
        else if (index == active) active = Math.min(index, tabs.size() - 1);
        select(active);
        persistTabs();
        if (sheetHost.getVisibility() == View.VISIBLE) openTabs();
    }

    private void destroyTab(Tab tab) {
        WebView view = tab.view;
        tab.view = null;
        clearTabUserScripts(tab);
        if (view == null) return;
        try {
            view.stopLoading();
            view.removeJavascriptInterface("__pkBridge");
            WebSettings settings = view.getSettings();
            settings.setBlockNetworkLoads(true);
            settings.setJavaScriptEnabled(false);
            if (view.getParent() != null) ((ViewGroup) view.getParent()).removeView(view);
            view.setWebChromeClient(null);
            view.setWebViewClient(new WebViewClient());
            view.destroy();
        } catch (RuntimeException ignored) { }
    }

    private void focusAddress() {
        if (leaving) return;
        Tab tab = current();
        address.setText(tab == null || tab.url.isEmpty() ? "" : tab.url);
        address.requestFocus();
        address.setSelection(address.getText().length());
        address.setCursorVisible(true);
        InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (ime != null) ime.showSoftInput(address, InputMethodManager.SHOW_IMPLICIT);
    }

    private void hideKeyboard() {
        if (address == null) return;
        InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (ime != null) ime.hideSoftInputFromWindow(address.getWindowToken(), 0);
    }

    private void openUrl(String url) {
        Tab tab = current();
        if (tab == null) { newTab(url, true); return; }
        if (!BrowserUrls.allowed(url)) { toast("只支持 HTTP / HTTPS 网页"); return; }
        tab.url = url;
        startPage.setVisibility(View.GONE);
        tab.view.loadUrl(url);
        persistTabs();
    }

    private void navigate() {
        Tab tab = current();
        if (tab == null || leaving) return;
        openUrl(BrowserUrls.address(address.getText().toString()));
        address.clearFocus();
    }

    // ---------------------------------------------------------------- webview (persistent & script-friendly)

    @SuppressLint("SetJavaScriptEnabled")
    private void configure(Tab tab) {
        WebView view = tab.view;
        WebSettings s = view.getSettings();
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
        // Allow media autoplay / auto-resume without user gesture so video helper scripts work with sound.
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        tab.defaultUa = s.getUserAgentString();

        boolean allow3p = store == null || store.readSettings().optBoolean("allowThirdPartyCookies", true);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, allow3p);
        if (scriptBridge != null) view.addJavascriptInterface(scriptBridge, "__pkBridge");

        view.setFindListener((activeOrdinal, numberOfMatches, isDoneCounting) -> {
            if (findCount != null) findCount.setText(numberOfMatches > 0 ? ((activeOrdinal + 1) + "/" + numberOfMatches) : "0/0");
        });
        view.setOnLongClickListener(v -> {
            WebView.HitTestResult hit = view.getHitTestResult();
            if (hit == null) return false;
            int type = hit.getType();
            if (type != WebView.HitTestResult.SRC_ANCHOR_TYPE && type != WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) return false;
            String link = hit.getExtra();
            if (!BrowserUrls.allowed(link)) return false;
            showLinkActions(link);
            return true;
        });
    }

    private void applyDesktopMode(Tab tab, boolean desktop) {
        if (tab == null || tab.view == null) return;
        WebSettings s = tab.view.getSettings();
        if (desktop) {
            Matcher m = Pattern.compile("Chrome/(\\d+)").matcher(tab.defaultUa == null ? "" : tab.defaultUa);
            String major = m.find() ? m.group(1) : "124";
            s.setUserAgentString("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + major + ".0.0.0 Safari/537.36");
        } else {
            s.setUserAgentString(tab.defaultUa);
        }
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
    }

    private WebViewClient client(final Tab tab) {
        return new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                if (leaving) return true;
                boolean denied = !BrowserUrls.allowed(request.getUrl().toString());
                if (denied && request.isForMainFrame()) toast("已拦截外部应用或非网页链接");
                return denied;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                if ("file".equalsIgnoreCase(scheme) || "content".equalsIgnoreCase(scheme)) {
                    return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
                }
                return null;
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap icon) {
                if (v != tab.view || leaving) return;
                tab.version++;
                tab.loading = true;
                tab.url = url == null ? "" : url;
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runMatchingScripts(tab, BrowserScript.RUN_AT_START);
                }
                if (tab != current()) return;
                if (!tab.url.isEmpty()) startPage.setVisibility(View.GONE);
                syncAddress();
                syncNav();
                syncTabs();
                syncActionGlyph();
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (v != tab.view || leaving) return;
                tab.loading = false;
                String title = v.getTitle();
                if (title != null && !title.trim().isEmpty()) tab.title = title.trim();
                try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
                persistTabs();
                runMatchingScripts(tab, BrowserScript.RUN_AT_END);
                if (tab != current()) return;
                syncAddress();
                syncNav();
                syncTabs();
                syncActionGlyph();
            }
            @Override public void onReceivedSslError(WebView v, SslErrorHandler h, SslError error) {
                h.cancel();
                if (v == tab.view) tab.loading = false;
                if (v == tab.view && tab == current()) { syncActionGlyph(); toast("证书校验失败，已阻止访问"); }
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError error) {
                if (v == tab.view && request.isForMainFrame()) tab.loading = false;
                if (v == tab.view && request.isForMainFrame() && tab == current()) { syncActionGlyph(); toast("加载失败，请检查地址或网络"); }
            }
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail detail) {
                if (v == tab.view) {
                    int index = tabs.indexOf(tab);
                    toast("网页渲染进程已重启，已关闭该标签页");
                    if (index >= 0) closeTab(index);
                }
                return true;
            }
        };
    }

    private WebChromeClient chromeClient(final Tab tab) {
        return new WebChromeClient() {
            @Override public void onProgressChanged(WebView v, int value) {
                if (v != tab.view || leaving || tab != current()) return;
                progress.setProgress(value);
                progress.setVisibility(value < 100 ? View.VISIBLE : View.INVISIBLE);
            }
            @Override public void onReceivedTitle(WebView v, String title) {
                if (v == tab.view && title != null && !title.trim().isEmpty()) tab.title = title.trim();
            }
            @Override public boolean onCreateWindow(WebView v, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                if (!isUserGesture || leaving) return true;
                if (!(resultMsg.obj instanceof WebView.WebViewTransport)) return true;
                Tab opened = newTab(null, false);
                if (opened == null) return true;
                opened.opener = tab;
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(opened.view);
                resultMsg.sendToTarget();
                toast("已在后台标签页打开");
                return true;
            }
            @Override public void onCloseWindow(WebView window) {
                for (int i = 0; i < tabs.size(); i++) {
                    if (tabs.get(i).view == window) { closeTab(i); return; }
                }
            }
            @Override public boolean onJsAlert(WebView v, String url, String message, JsResult result) {
                new AlertDialog.Builder(ScriptBrowserActivity.this)
                        .setTitle("网页提示").setMessage(message)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }
            @Override public boolean onJsConfirm(WebView v, String url, String message, JsResult result) {
                new AlertDialog.Builder(ScriptBrowserActivity.this)
                        .setTitle("网页确认").setMessage(message)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }
            @Override public boolean onJsPrompt(WebView v, String url, String message, String defVal, JsPromptResult result) {
                EditText input = new EditText(ScriptBrowserActivity.this);
                input.setText(defVal);
                new AlertDialog.Builder(ScriptBrowserActivity.this)
                        .setTitle(message).setView(input)
                        .setPositiveButton("确定", (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }
            @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) { callback.invoke(origin, false, false); }
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<android.net.Uri[]> callback, FileChooserParams params) {
                callback.onReceiveValue(null);
                return true;
            }
        };
    }

    // ---------------------------------------------------------------- scripts

    private void reloadScriptsCache() {
        cachedScripts = store == null ? new ArrayList<>() : store.listScripts();
    }

    private void clearTabUserScripts(Tab tab) {
        for (ScriptHandler h : tab.userStartScripts) {
            try { h.remove(); } catch (RuntimeException ignored) { }
        }
        tab.userStartScripts.clear();
    }

    private void attachStartScripts(Tab tab) {
        clearTabUserScripts(tab);
        if (tab.view == null || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return;
        for (BrowserScript s : cachedScripts) {
            if (!s.enabled || !BrowserScript.RUN_AT_START.equals(BrowserScript.normalizeRunAt(s.runAt))) continue;
            String wrapped = BrowserScript.wrapExecutable("前台:" + s.name, "", buildMatchedGuard(s), true);
            try {
                tab.userStartScripts.add(WebViewCompat.addDocumentStartJavaScript(tab.view, wrapped, Collections.singleton("*")));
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

    private void runMatchingScripts(Tab tab, String runAt) {
        if (tab == null || tab.view == null || !BrowserUrls.allowed(tab.url)) return;
        if (BrowserScript.RUN_AT_START.equals(runAt)) {
            if (tab.lastStartVersion == tab.version) return;
            tab.lastStartVersion = tab.version;
        } else if (BrowserScript.RUN_AT_END.equals(runAt)) {
            if (tab.lastEndVersion == tab.version) return;
            tab.lastEndVersion = tab.version;
        }
        for (BrowserScript s : cachedScripts) {
            if (!s.enabled) continue;
            if (!runAt.equals(BrowserScript.normalizeRunAt(s.runAt))) continue;
            if (!s.matches(tab.url)) continue;
            executeScriptOnTab(tab, s);
        }
    }

    private void runIntervalScriptsOnTabs() {
        long now = SystemClock.elapsedRealtime();
        for (Tab tab : tabs) {
            if (tab.view == null || !BrowserUrls.allowed(tab.url) || tab.loading) continue;
            for (BrowserScript s : cachedScripts) {
                if (!s.enabled || !BrowserScript.RUN_AT_INTERVAL.equals(BrowserScript.normalizeRunAt(s.runAt))) continue;
                if (!s.matches(tab.url)) continue;
                long intervalMs = Math.max(3, s.intervalSec) * 1000L;
                Long last = tab.intervalLastRun.get(s.id);
                if (last == null || now - last >= intervalMs) {
                    tab.intervalLastRun.put(s.id, now);
                    executeScriptOnTab(tab, s);
                }
            }
        }
    }

    private void executeScriptOnTab(Tab tab, BrowserScript script) {
        if (tab == null || tab.view == null || script == null || !BrowserUrls.allowed(tab.url)) return;
        String wrapped = BrowserScript.wrapExecutable("前台:" + script.name, "", script.code, true);
        tab.view.evaluateJavascript(wrapped, null);
    }

    private void openScriptsManager(boolean quickAddTask, String initialTab) {
        Tab tab = current();
        Intent intent = new Intent(this, BrowserScriptsActivity.class);
        if (tab != null && BrowserUrls.allowed(tab.url)) {
            intent.putExtra(BrowserScriptsActivity.EXTRA_CURRENT_URL, tab.url);
            intent.putExtra(BrowserScriptsActivity.EXTRA_CURRENT_TITLE, tab.title);
        }
        if (initialTab != null) intent.putExtra(BrowserScriptsActivity.EXTRA_INITIAL_TAB, initialTab);
        if (quickAddTask) intent.putExtra(BrowserScriptsActivity.EXTRA_QUICK_ADD_TASK, true);
        startActivityForResult(intent, REQ_SCRIPTS);
    }

    private void openScriptsQuickSheet() {
        Tab tab = current();
        String url = tab == null ? "" : tab.url;
        List<Row> rows = new ArrayList<>();
        if (BrowserUrls.allowed(url)) {
            Row addBg = new Row("＋ 将当前页挂入后台任务", "切出浏览器或锁屏持续挂机（共享当前登录态）");
            addBg.highlight = true;
            addBg.run = () -> openScriptsManager(true, "tasks");
            rows.add(addBg);
        }
        Row manage = new Row("⚙ 管理脚本、后台任务与自启设置",
                BrowserProcessLock.isTaskServiceRunning() ? "后台挂机运行中 · 点击查看" : "新建 / AI 导入 / 电池优化白名单");
        manage.run = () -> openScriptsManager(false, BrowserProcessLock.isTaskServiceRunning() ? "tasks" : "scripts");
        rows.add(manage);

        reloadScriptsCache();
        for (BrowserScript s : cachedScripts) {
            boolean matched = BrowserUrls.allowed(url) && s.matches(url);
            String prefix = s.builtin ? "[内置] " : "";
            Row row = new Row("▶ " + prefix + s.name, (matched ? "匹配当前页 · " : "") + s.runAtLabel());
            row.highlight = s.enabled && matched;
            row.badgeText = s.enabled ? "已开" : "关闭";
            row.badgeOn = s.enabled;
            row.badgeClick = () -> {
                s.enabled = !s.enabled;
                try {
                    store.saveScript(s);
                    reloadScriptsCache();
                    for (Tab t : tabs) attachStartScripts(t);
                    if (s.enabled && tab != null && BrowserUrls.allowed(tab.url) && s.matches(tab.url)) {
                        executeScriptOnTab(tab, s);
                        toast("已启用并执行：" + s.name);
                    } else {
                        toast(s.enabled ? ("已启用：" + s.name) : ("已停用：" + s.name));
                    }
                    openScriptsQuickSheet();
                } catch (Exception ex) { toast(ex.getMessage()); }
            };
            row.run = () -> {
                if (tab == null || !BrowserUrls.allowed(tab.url)) { toast("请先打开网页"); return; }
                executeScriptOnTab(tab, s);
                toast("已在当前页执行：" + s.name);
            };
            rows.add(row);
        }
        showSheet("脚本快捷面板（点条目运行 · 点右侧开关启停）", rows);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SCRIPTS) {
            reloadScriptsCache();
            for (Tab t : tabs) attachStartScripts(t);
            syncScriptBadge();
            if (resultCode == RESULT_OK && data != null) {
                String runId = data.getStringExtra(BrowserScriptsActivity.EXTRA_RUN_SCRIPT_ID);
                if (runId != null && store != null) {
                    BrowserScript script = store.findScript(runId);
                    Tab tab = current();
                    if (script != null && tab != null && BrowserUrls.allowed(tab.url)) {
                        executeScriptOnTab(tab, script);
                        toast("已在当前页执行：" + script.name);
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- sheet / bookmarks / menu

    private void showSheet(String heading, List<Row> rows) {
        hideSheet();
        View scrim = new View(this);
        scrim.setBackgroundColor(Color.argb(150, 0, 0, 0));
        scrim.setOnClickListener(v -> hideSheet());
        sheetHost.addView(scrim, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ToolUi.fill(surface, dp(22), outline, dp(1)));
        panel.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView title = new TextView(this);
        title.setText(heading);
        ToolUi.text(title, ink, 15);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding(dp(6), dp(4), dp(6), dp(8));
        panel.addView(title, new LinearLayout.LayoutParams(-1, -2));

        for (Row row : rows) panel.addView(rowView(row), new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(panel);
        sheetHost.addView(scroll, new FrameLayout.LayoutParams(-1, -1, Gravity.BOTTOM));
        sheetHost.setVisibility(View.VISIBLE);

        int width = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight() - dp(16);
        if (width <= 0) width = getResources().getDisplayMetrics().widthPixels - dp(16);
        panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int limit = Math.round(getResources().getDisplayMetrics().heightPixels * 0.68f);
        FrameLayout.LayoutParams sheetLayout = new FrameLayout.LayoutParams(-1, Math.min(panel.getMeasuredHeight() + dp(12), limit), Gravity.BOTTOM);
        sheetLayout.setMargins(dp(8), 0, dp(8), dp(8));
        scroll.setLayoutParams(sheetLayout);
    }

    private View rowView(final Row row) {
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(dp(10), dp(10), dp(8), dp(10));
        line.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText(row.title);
        ToolUi.text(label, row.highlight ? accent : ink, 14);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(label, new LinearLayout.LayoutParams(-1, -2));
        if (row.subtitle != null && !row.subtitle.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(row.subtitle);
            ToolUi.text(sub, muted, 12);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(sub, new LinearLayout.LayoutParams(-1, -2));
        }
        line.addView(text, new LinearLayout.LayoutParams(0, -2, 1));

        if (row.badgeText != null && row.badgeClick != null) {
            TextView badge = new TextView(this);
            badge.setText(row.badgeText);
            ToolUi.text(badge, row.badgeOn ? ToolUi.onAccentColor(accent) : muted, 12);
            badge.setGravity(Gravity.CENTER);
            badge.setPadding(dp(10), dp(5), dp(10), dp(5));
            badge.setBackground(ToolUi.ripple(this, row.badgeOn ? accent : base, dp(10), outline, row.badgeOn ? 0 : dp(1)));
            badge.setOnClickListener(v -> row.badgeClick.run());
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.leftMargin = dp(8);
            line.addView(badge, bLp);
        }

        if (row.close != null) {
            TextView close = new TextView(this);
            close.setText("✕");
            close.setContentDescription("关闭标签页");
            ToolUi.text(close, muted, 14);
            close.setGravity(Gravity.CENTER);
            close.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(16), Color.TRANSPARENT, 0));
            close.setOnClickListener(v -> row.close.run());
            line.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        line.setOnClickListener(v -> { hideSheet(); if (row.run != null) row.run.run(); });
        return line;
    }

    private void hideSheet() {
        if (sheetHost != null) {
            sheetHost.removeAllViews();
            sheetHost.setVisibility(View.GONE);
        }
    }

    private void openTabs() {
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < tabs.size(); i++) {
            Tab tab = tabs.get(i);
            final int index = i;
            String label = tab.title == null || tab.title.trim().isEmpty()
                    ? (tab.url.isEmpty() ? "新建标签页" : tab.url) : tab.title;
            Row row = new Row(label, tab.url.isEmpty() ? "空白页" : compact(tab.url));
            row.highlight = i == active;
            row.run = () -> select(index);
            if (tabs.size() > 1 || !tab.url.isEmpty()) row.close = () -> closeTab(index);
            rows.add(row);
        }
        Row add = new Row("＋ 新标签页", "打开空白页");
        add.run = () -> { if (newTab(null, true) != null) focusAddress(); };
        rows.add(add);
        showSheet("标签页 · " + tabs.size(), rows);
    }

    private void openBookmarks() {
        List<Row> rows = new ArrayList<>();
        Row add = new Row("＋ 收藏当前页", "");
        add.run = this::saveBookmark;
        rows.add(add);
        if (store != null) {
            JSONArray items = store.readBookmarks();
            for (int i = 0; i < items.length(); i++) {
                JSONObject entry = items.optJSONObject(i);
                if (entry == null) continue;
                final int index = i;
                final String bUrl = entry.optString("url", "");
                Row row = new Row(entry.optString("title", "未命名"), bUrl);
                row.run = () -> {
                    try { openUrl(BrowserUrls.network(bUrl)); }
                    catch (Exception ex) { toast(ex.getMessage()); }
                };
                row.close = () -> confirmDeleteBookmark(index);
                rows.add(row);
            }
        }
        showSheet("书签夹", rows);
    }

    private void confirmDeleteBookmark(int index) {
        new AlertDialog.Builder(this).setTitle("删除此书签？")
                .setMessage("不会影响已保存的登录状态。")
                .setPositiveButton("删除", (d, w) -> {
                    try {
                        JSONArray items = store.readBookmarks();
                        items.remove(index);
                        store.writeBookmarks(items);
                        openBookmarks();
                    } catch (Exception ex) { toast(ex.getMessage()); }
                }).setNegativeButton("取消", null).show();
    }

    private void saveBookmark() {
        Tab tab = current();
        if (tab == null || !BrowserUrls.allowed(tab.url)) { toast("先打开网页再收藏"); return; }
        final String original = BrowserUrls.network(tab.url);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(6), dp(20), dp(6));
        EditText title = new EditText(this);
        title.setHint("标题");
        title.setSingleLine(true);
        title.setText(tab.title);
        form.addView(title);
        EditText url = new EditText(this);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setSingleLine(true);
        url.setText(original);
        form.addView(url);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("加入书签").setView(form)
                .setPositiveButton("保存", null).setNegativeButton("取消", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                String target = BrowserUrls.network(url.getText().toString());
                String name = title.getText().toString().trim();
                JSONObject entry = new JSONObject().put("title", name.isEmpty() ? target : name).put("url", target);
                JSONArray items = store.readBookmarks();
                boolean replaced = false;
                for (int i = 0; i < items.length(); i++) {
                    if (target.equals(items.getJSONObject(i).optString("url"))) { items.put(i, entry); replaced = true; break; }
                }
                if (!replaced) items.put(entry);
                store.writeBookmarks(items);
                dialog.dismiss();
                toast("已收藏");
            } catch (Exception ex) { url.setError(ex.getMessage()); }
        }));
        dialog.show();
    }

    private void showLinkActions(final String link) {
        String[] actions = {"新标签页打开", "后台标签页打开", "复制链接地址"};
        new AlertDialog.Builder(this)
                .setTitle(compact(link))
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        Tab opened = newTab(link, true);
                        if (opened != null) opened.opener = current();
                    } else if (which == 1) {
                        Tab opened = newTab(link, false);
                        if (opened != null) {
                            opened.opener = current();
                            toast("已在后台标签页打开");
                        }
                    } else {
                        copyText(link, "已复制链接");
                    }
                }).show();
    }

    private void copyText(String value, String toastMsg) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && value != null) {
            cm.setPrimaryClip(ClipData.newPlainText("网址", value));
            toast(toastMsg);
        }
    }

    private void showMenu() {
        Tab tab = current();
        boolean live = tab != null && BrowserUrls.allowed(tab.url);
        PopupMenu popup = new PopupMenu(this, menuGlyph);
        popup.getMenu().add("新标签页");
        popup.getMenu().add("标签页");
        if (live) {
            popup.getMenu().add("刷新");
            popup.getMenu().add("脚本快捷面板");
            popup.getMenu().add("挂入后台任务");
            popup.getMenu().add("网页查找");
            popup.getMenu().add(tab.desktopMode ? "桌面版网页 ✓" : "桌面版网页");
            popup.getMenu().add("复制网址");
            popup.getMenu().add("收藏当前页");
        }
        popup.getMenu().add("脚本、后台任务与自启");
        popup.getMenu().add("书签夹");
        if (tabs.size() > 1) popup.getMenu().add("关闭当前标签页");
        popup.getMenu().add("清除登录态与缓存");
        popup.getMenu().add("退出界面");
        popup.getMenu().add("说明");
        popup.setOnMenuItemClickListener(item -> {
            String label = String.valueOf(item.getTitle());
            if ("新标签页".equals(label)) { newTab(null, true); focusAddress(); }
            else if ("标签页".equals(label)) openTabs();
            else if ("刷新".equals(label)) { Tab t = current(); if (t != null) t.view.reload(); }
            else if ("脚本快捷面板".equals(label)) openScriptsQuickSheet();
            else if ("挂入后台任务".equals(label)) openScriptsManager(true, "tasks");
            else if ("脚本、后台任务与自启".equals(label)) openScriptsManager(false, BrowserProcessLock.isTaskServiceRunning() ? "tasks" : "scripts");
            else if ("网页查找".equals(label)) openFindBar();
            else if (label.startsWith("桌面版网页")) {
                Tab t = current();
                if (t != null && t.view != null) {
                    t.desktopMode = !t.desktopMode;
                    applyDesktopMode(t, t.desktopMode);
                    t.view.reload();
                    toast(t.desktopMode ? "已切换桌面版网页" : "已恢复手机版网页");
                }
            }
            else if ("复制网址".equals(label)) { Tab t = current(); if (t != null) copyText(t.url, "已复制当前网址"); }
            else if ("收藏当前页".equals(label)) saveBookmark();
            else if ("书签夹".equals(label)) openBookmarks();
            else if ("关闭当前标签页".equals(label)) closeTab(active);
            else if ("清除登录态与缓存".equals(label)) confirmClearSiteData();
            else if ("退出界面".equals(label)) finish();
            else if ("说明".equals(label)) explain();
            return true;
        });
        popup.show();
    }

    private void confirmClearSiteData() {
        new AlertDialog.Builder(this)
                .setTitle("清除登录态与缓存？")
                .setMessage("将清除脚本浏览器保存的 Cookie、本地存储与网页缓存（不会删除脚本、任务与书签）。")
                .setPositiveButton("清除", (d, w) -> {
                    try {
                        CookieManager cm = CookieManager.getInstance();
                        cm.removeAllCookies(null);
                        cm.flush();
                        WebStorage.getInstance().deleteAllData();
                        for (Tab t : tabs) if (t.view != null) t.view.clearCache(true);
                        toast("已清除脚本浏览器登录态与缓存");
                    } catch (Exception ex) { toast("清除失败：" + ex.getMessage()); }
                })
                .setNegativeButton("取消", null).show();
    }

    private void explain() {
        new AlertDialog.Builder(this).setTitle("脚本浏览器")
                .setMessage("• 独立持久化进程（与无痕浏览彻底隔离），登录态与标签页自动保留。\n"
                        + "• 内置视频助手、防切后台暂停、解除复制限制等通用脚本，可点地址栏 ⚡ 一键开关。\n"
                        + "• 后台挂机与当前浏览器共享登录态；建议在「脚本、后台任务与自启」中将拾用加入电池优化白名单以防系统杀后台。")
                .setPositiveButton("知道了", null).show();
    }

    // ---------------------------------------------------------------- lifecycle

    private void back() {
        if (sheetHost != null && sheetHost.getVisibility() == View.VISIBLE) { hideSheet(); return; }
        if (findBar != null && findBar.getVisibility() == View.VISIBLE) { closeFindBar(); return; }
        if (address != null && address.hasFocus()) { address.clearFocus(); return; }
        Tab tab = current();
        if (tab != null && tab.view != null && tab.view.canGoBack()) { tab.view.goBack(); return; }
        if (tab != null && tab.opener != null && tabs.contains(tab.opener)) {
            Tab parent = tab.opener;
            closeTab(active);
            int idx = tabs.indexOf(parent);
            if (idx >= 0) select(idx);
            return;
        }
        finish();
    }

    @SuppressLint("GestureBackNavigation") @Override public void onBackPressed() { back(); }

    @android.annotation.TargetApi(33)
    private static final class Api33Back {
        static Object register(ScriptBrowserActivity activity) {
            android.window.OnBackInvokedCallback callback = activity::back;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            return callback;
        }
        static void unregister(ScriptBrowserActivity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) callback);
        }
    }

    @Override protected void onPause() {
        resumed = false;
        handler.removeCallbacks(scriptIntervalTick);
        persistTabs();
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
        if (!BrowserProcessLock.isTaskServiceRunning()) {
            for (Tab tab : tabs) if (tab.view != null) tab.view.onPause();
        }
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (store != null && storeInitialized) {
            reloadScriptsCache();
            for (Tab t : tabs) attachStartScripts(t);
            Tab cur = current();
            if (cur != null && cur.url.isEmpty()) rebuildStartPage();
        }
        for (Tab tab : tabs) if (tab.view != null) tab.view.onResume();
        syncScriptBadge();
        handler.removeCallbacks(scriptIntervalTick);
        handler.postDelayed(scriptIntervalTick, 1000L);
    }

    @Override public void finish() {
        leaving = true;
        persistTabs();
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
        if (BrowserProcessLock.isTaskServiceRunning()) {
            toast("后台挂机任务继续运行");
        }
        super.finish();
    }

    @Override protected void onDestroy() {
        resumed = false;
        leaving = true;
        handler.removeCallbacks(scriptIntervalTick);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) Api33Back.unregister(this, backCallback);
        persistTabs();
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
        for (Tab tab : new ArrayList<>(tabs)) destroyTab(tab);
        tabs.clear();
        if (uiCounted) {
            uiCounted = false;
            BrowserProcessLock.uiClosed();
        }
        if (scriptBridge != null) scriptBridge.shutdown();
        handler.removeCallbacksAndMessages(null);
        if (isFinishing()) {
            BrowserProcessLock.requestIdleShutdown(this);
        }
        super.onDestroy();
    }

    private void toast(String text) { Toast.makeText(this, text == null ? "操作未完成" : text, Toast.LENGTH_SHORT).show(); }
}
