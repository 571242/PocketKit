package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import cn.xianhua.pocketkit.mocklocation.MockLocationBridge;

/**
 * L01 修改定位 / L02 模拟足迹。
 *
 * 为什么用 WebView 而不是原生表单：选点天然是地图交互，用原生控件自己画一遍等于重写
 * 一个地图。这里复用系统 WebView + 高德栅格瓦片（不引入任何第三方地图 SDK），
 * 原生只负责「注入坐标」这件事，边界清楚。
 *
 * 两个工具共用这一页：固定模式只允许一个点，足迹模式按顺序连成路线。
 */
public final class MockLocationActivity extends Activity {

    public static boolean supports(String id) {
        return "L01".equals(id) || "L02".equals(id);
    }

    public static String limitation(String id) {
        if (!"L01".equals(id) && !"L02".equals(id)) {
            return "";
        }
        return "需要先在系统「开发者选项 → 选择模拟位置信息应用」里选上「拾用」；"
                + "模拟位置对所有应用生效并被标记为 mock，银行、打车、考勤类应用可能直接拒绝。"
                + "本工具尚未真机验收。";
    }

    private ToolUi.Palette palette;
    private int lastNightMode;
    private String toolId;
    private LinearLayout root;
    private Button backBtn;
    private TextView headingView;
    private LinearLayout tabBarSlot;
    private int ink;
    private int base;
    private WebView web;
    private MockLocationBridge bridge;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        android.content.res.Configuration config = getResources().getConfiguration();
        lastNightMode = config.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        palette = ToolUi.Palette.from(config);
        boolean dark = palette.dark;
        ink = palette.ink;
        int muted = palette.muted;
        int surface = palette.surface;
        int accent = palette.accent;
        base = palette.base;

        toolId = getIntent().getStringExtra("tool_id");
        if (toolId == null) {
            toolId = "L02";
        }
        String mode = getIntent().getStringExtra("mode");
        if (mode == null) {
            mode = "L01".equals(toolId) ? "fixed" : "footprint";
        }
        String title = getIntent().getStringExtra("title");
        if (title == null || title.trim().isEmpty()) {
            title = "footprint".equals(mode) ? "模拟足迹" : "修改定位";
        }
        // 上一次会话如果被系统强杀，测试 Provider 会留在系统里，全机定位就停在假点。
        // 每次打开页面先扫一遍（有活会话时它自己会跳过）。
        cn.xianhua.pocketkit.mocklocation.MockLocationSession.sweepStale(this);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(base);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets edge = WindowInsetsHelper.edgeInsets(insets, true);
            v.setPadding(dp(12) + edge.left, edge.top, dp(12) + edge.right, edge.bottom);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        backBtn = new Button(this);
        backBtn.setText("返回");
        ToolUi.text(backBtn, accent, 15);
        ToolUi.touch(backBtn, dp(48));
        backBtn.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        backBtn.setOnClickListener(v -> finish());
        header.addView(backBtn, new LinearLayout.LayoutParams(dp(72), dp(52)));
        headingView = new TextView(this);
        headingView.setText(title);
        ToolUi.text(headingView, ink, 21);
        headingView.setTypeface(null, Typeface.BOLD);
        header.addView(headingView, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(header);
        if (!getIntent().getBooleanExtra(WorkbenchTabBar.EXTRA_HIDE_TABS, false)) {
            tabBarSlot = new LinearLayout(this);
            tabBarSlot.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(-1, -2);
            tabLp.setMargins(0, dp(2), 0, dp(6));
            root.addView(tabBarSlot, tabLp);
            mountWorkbenchTabBar(surface, accent, muted);
        }

        web = new WebView(this);
        web.setBackgroundColor(base);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setLoadWithOverviewMode(false);
        settings.setUseWideViewPort(false);
        // 页面内容全部来自本地 assets，只通过网络加载瓦片图片和地点搜索。
        settings.setBlockNetworkLoads(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // 页面自己会跟随系统深浅色（见 mock_location.html 的 dark 类），这里只处理
        // Android 13+ 的「按系统主题自动变暗」，避免系统再对已经深色的页面二次反色。
        if (Build.VERSION.SDK_INT >= 33) {
            settings.setAlgorithmicDarkeningAllowed(false);
        }
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                // 页面只加载本地 assets；任何外部跳转都不该把这个 WebView 带走。
                android.net.Uri uri = request.getUrl();
                return uri == null || !"file".equals(uri.getScheme());
            }
        });
        bridge = new MockLocationBridge(this, web);
        web.addJavascriptInterface(bridge, "ToolboxMock");
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
        }
        root.requestApplyInsets();
        web.loadUrl("file:///android_asset/mock_location.html?mode=" + mode + (dark ? "&dark=1" : ""));

        // 前台服务的通知在 Android 13+ 需要用户授权；不给也能跑，但通知栏里的
        // 「暂停 / 停止」就没了。只在第一次进页面时问一次，避免每次进来都弹。
        android.content.SharedPreferences prefs = getSharedPreferences("mock_location", MODE_PRIVATE);
        if (Build.VERSION.SDK_INT >= 33
                && !prefs.getBoolean("asked_notifications", false)) {
            prefs.edit().putBoolean("asked_notifications", true).apply();
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 81);
            }
        }
    }

    private void mountWorkbenchTabBar(int surface, int accent, int muted) {
        if (tabBarSlot == null) return;
        tabBarSlot.removeAllViews();
        HorizontalScrollView tabBar = WorkbenchTabBar.create(this, toolId, surface, accent, muted);
        if (tabBar != null) {
            tabBarSlot.addView(tabBar, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig == null) return;
        int nightMode = newConfig.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        if (nightMode == lastNightMode) return;
        lastNightMode = nightMode;
        palette = ToolUi.Palette.from(newConfig);
        ink = palette.ink;
        base = palette.base;
        if (root != null) root.setBackgroundColor(base);
        if (backBtn != null) {
            backBtn.setTextColor(palette.accent);
            backBtn.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        }
        if (headingView != null) headingView.setTextColor(ink);
        mountWorkbenchTabBar(palette.surface, palette.accent, palette.muted);
        if (web != null) {
            web.setBackgroundColor(base);
            web.evaluateJavascript(
                    "if(document.body){document.body.classList.toggle('dark'," + palette.dark + ");}",
                    null);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !palette.dark);
        }
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onResume() {
        super.onResume();
        // 用户可能刚从开发者选项回来：让页面重新读一次权限状态。
        if (web != null) {
            web.evaluateJavascript("window.MockUI&&MockUI.refreshPermission()", null);
        }
    }

    @Override protected void onDestroy() {
        if (bridge != null) {
            bridge.close();
            bridge = null;
        }
        if (web != null) {
            web.removeJavascriptInterface("ToolboxMock");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
