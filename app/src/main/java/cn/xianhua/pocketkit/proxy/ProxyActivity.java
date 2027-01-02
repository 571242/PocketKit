package cn.xianhua.pocketkit.proxy;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import cn.xianhua.pocketkit.BaseToolActivity;
import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.update.UpdateManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 代理与专业测速工作台（三段式视图）：
 * <ol>
 *   <li>节点与订阅：多订阅套餐额度展示、剪贴板一键导入、全协议 HTTP 204 并发测速、抖动分级与一键优选；</li>
 *   <li>专业测速台：纯 Canvas 240° 速率表盘、实时双通道波形、Ping/Jitter/下行/上行与省流硬上限保护；</li>
 *   <li>分流与诊断：离线/DNS 联机规则命中模拟、双路出口对比、6 大站点连通握手矩阵。</li>
 * </ol>
 */
public final class ProxyActivity extends BaseToolActivity implements ProxyState.StateListener {
    public static boolean supports(String id) { return "P01".equals(id); }
    public static String limitation(String id) { return ""; }

    private static final int COLOR_GREEN = 0xFF10B981;
    private static final int COLOR_AMBER = 0xFFF59E0B;
    private static final int COLOR_RED = 0xFFEF4444;
    private static final int COLOR_PURPLE = 0xFF8B5CF6;
    private static final int COLOR_GRAY = 0xFF9CA3AF;

    private static final int REQ_VPN_PERMISSION = 1024;
    private static final int REQ_IMPORT_LOCAL_FILE = 1025;
    private static final int MAX_LOCAL_FILE_BYTES = 8 * 1024 * 1024;

    private static final class NodeRowHolder {
        final LinearLayout item;
        final TextView nameTv, protoTv, badge, jitterTv;

        NodeRowHolder(LinearLayout item, TextView nameTv, TextView protoTv, TextView badge, TextView jitterTv) {
            this.item = item;
            this.nameTv = nameTv;
            this.protoTv = protoTv;
            this.badge = badge;
            this.jitterTv = jitterTv;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ProxyProfileManager profileManager;
    private ProxyNodeTester nodeTester;
    private SpeedTestEngine speedTestEngine;
    private ProxyDiagnostics diagnostics;

    // 顶部英雄卡片
    private View statusBadge;
    private TextView tvStatusTitle, tvStatusSubtitle, tvProtocolBadge;
    private TextView tvOutboundIp, tvTrafficSpeed, tvTrafficTotal;
    private Button btnMainToggle;

    // 三段式导航栏与三块视图
    private int currentTab = 0;
    private final TextView[] tabButtons = new TextView[3];
    private LinearLayout tabNodesPanel, tabSpeedPanel, tabDiagPanel;

    // Tab 0：节点与订阅
    private LinearLayout modeContainer, subsContainer, subFilterContainer, nodesContainer;
    private TextView tvNodePoolHeader, btnBypass;
    private TextView btnTestMode, btnBatchTest, btnSortDelay, btnPickBest;
    private EditText etNodeSearch;
    private String searchQuery = "";
    private String activeSubFilter = ""; // ""=全部, "__reachable__"=仅可用, 其他为 subId
    private boolean sortByDelay = false;
    private String preferredProbeMode = ProxyNodeTester.MODE_HTTP204;
    private String liveProbeMode = "";
    private final Map<String, int[]> liveProbeCache = new LinkedHashMap<>();
    private final Map<String, String> liveProbeModes = new LinkedHashMap<>();
    private final Map<String, NodeRowHolder> nodeRowHolders = new LinkedHashMap<>();
    private final List<String> renderedOrderKeys = new ArrayList<>();
    private boolean isTestingNodes = false;
    private String pendingLocalReplaceSubId = "";
    private String cachedHeroNodeKey = "";
    private String cachedHeroProto = "";
    private boolean heroProtoCacheValid = false;

    // Tab 1：专业测速台
    private SpeedTestGaugeView gaugeView;
    private TextView tvSpeedRouteHint, tvSpeedPing, tvSpeedJitter, tvSpeedDown, tvSpeedUp;
    private TextView tvBudgetStatus, tvSpeedSummary;
    private ProgressBar pbBudget;
    private Button btnSpeedStart;
    private LinearLayout presetRow, channelRow, budgetRow;
    private SpeedTestEngine.SourcePreset selectedPreset = SpeedTestEngine.SourcePreset.CLOUDFLARE;
    private SpeedTestEngine.RouteChannel selectedChannel = SpeedTestEngine.RouteChannel.FOLLOW_CURRENT;
    private int selectedBudgetMb = 50;
    private String lastSpeedReport = "";

    // Tab 2：分流与诊断
    private TextView tvRulesDiagStatus, btnRulesUpdate, btnRulesReset;
    private Switch swDnsFilter, swTrafficAlert;
    private TextView tvDnsFilterStatus, btnDnsFilterUpdate, btnDnsFilterWhitelist, btnDnsFilterClear;
    private TextView tvTrafficAlertStatus, tvTrafficAlertHistory;
    private EditText etRuleTarget;
    private TextView tvRuleSimResult;
    private TextView tvDirectExitIp, tvDirectExitMeta, tvProxyExitIp, tvProxyExitMeta;
    private TextView btnDualExit, btnSiteMatrix;
    private LinearLayout siteMatrixContainer;

    private boolean isStarted;

    private final Runnable durationTicker = new Runnable() {
        @Override public void run() {
            if (!isStarted) return;
            refreshHeroHeader();
            if (isStarted && ProxyState.get().getStatus() == ProxyState.Status.CONNECTED) {
                handler.postDelayed(this, 1000L);
            }
        }
    };

    private TextView text(String value, int color, float size, boolean bold) {
        TextView v = new TextView(this);
        v.setText(value);
        ToolUi.text(v, color, size);
        if (bold) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        return v;
    }

    private int tint(int color) {
        return tint(color, 0.14f);
    }

    private int tint(int color, float weight) {
        return Color.rgb(
                Math.round(Color.red(surface) * (1f - weight) + Color.red(color) * weight),
                Math.round(Color.green(surface) * (1f - weight) + Color.green(color) * weight),
                Math.round(Color.blue(surface) * (1f - weight) + Color.blue(color) * weight)
        );
    }

    @Override
    protected void onCreate(Bundle state) {
        if (!getIntent().hasExtra("tool_id")) getIntent().putExtra("tool_id", "P01");
        getIntent().putExtra("title", "代理与测速");
        super.onCreate(state);

        profileManager = new ProxyProfileManager(this);
        nodeTester = new ProxyNodeTester(this);
        speedTestEngine = new SpeedTestEngine(this);
        diagnostics = new ProxyDiagnostics(this);
        ProxyState.get().init(this);

        int requestedTab = getIntent().getIntExtra("initial_tab", 0);
        currentTab = Math.max(0, Math.min(2, requestedTab));

        initUi();
        switchTab(currentTab);
    }

    private void initUi() {
        body.removeAllViews();
        body.setPadding(0, dp(10), 0, dp(32));

        buildHeroCard();
        buildSegmentedTabs();

        tabNodesPanel = new LinearLayout(this);
        tabNodesPanel.setOrientation(LinearLayout.VERTICAL);
        buildNodesTab(tabNodesPanel);
        body.addView(tabNodesPanel);

        tabSpeedPanel = new LinearLayout(this);
        tabSpeedPanel.setOrientation(LinearLayout.VERTICAL);
        buildSpeedTab(tabSpeedPanel);
        body.addView(tabSpeedPanel);

        tabDiagPanel = new LinearLayout(this);
        tabDiagPanel.setOrientation(LinearLayout.VERTICAL);
        buildDiagTab(tabDiagPanel);
        body.addView(tabDiagPanel);
    }

    // ---------------------------------------------------------------- 1. 顶部全局状态英雄卡

    private void buildHeroCard() {
        LinearLayout heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        heroCard.setPadding(dp(18), dp(16), dp(18), dp(16));
        heroCard.setBackground(ToolUi.fill(surface, dp(22), Color.TRANSPARENT, 0));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        statusBadge = new View(this);
        updateDot(ProxyState.get().getStatus());
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(12), dp(12));
        badgeLp.setMargins(0, 0, dp(10), 0);
        topRow.addView(statusBadge, badgeLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        tvStatusTitle = text(ProxyState.get().getMode().label, ink, 17, true);
        titleCol.addView(tvStatusTitle);

        tvStatusSubtitle = text("未连接 · 点击右侧启动", muted, 12.5f, false);
        tvStatusSubtitle.setSingleLine(true);
        titleCol.addView(tvStatusSubtitle);

        tvProtocolBadge = text("", accent, 11, true);
        tvProtocolBadge.setSingleLine(true);
        tvProtocolBadge.setVisibility(View.GONE);
        titleCol.addView(tvProtocolBadge);

        topRow.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

        btnMainToggle = new Button(this);
        btnMainToggle.setText("启动");
        ToolUi.text(btnMainToggle, ToolUi.onAccentColor(accent), 13.5f);
        btnMainToggle.setAllCaps(false);
        btnMainToggle.setBackground(ToolUi.ripple(this, accent, dp(14), Color.TRANSPARENT, 0));
        btnMainToggle.setPadding(dp(16), dp(6), dp(16), dp(6));
        btnMainToggle.setOnClickListener(v -> toggleConnection());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-2, dp(48));
        btnLp.setMargins(dp(8), 0, 0, 0);
        topRow.addView(btnMainToggle, btnLp);
        heroCard.addView(topRow);

        View div = new View(this);
        div.setBackgroundColor(Color.argb(18, 128, 128, 128));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, dp(1));
        divLp.setMargins(0, dp(12), 0, dp(10));
        heroCard.addView(div, divLp);

        LinearLayout statsRow = new LinearLayout(this);
        statsRow.setOrientation(LinearLayout.HORIZONTAL);
        statsRow.setGravity(Gravity.CENTER_VERTICAL);

        tvOutboundIp = text("出口 IP: " + ProxyState.get().getOutboundIp() + " (点击刷新)", muted, 12, false);
        tvOutboundIp.setSingleLine(true);
        tvOutboundIp.setOnClickListener(v -> OutboundIpDetector.refresh());
        statsRow.addView(tvOutboundIp, new LinearLayout.LayoutParams(0, -2, 1));

        tvTrafficSpeed = text("↑ 0 B/s  ↓ 0 B/s", accent, 12, true);
        statsRow.addView(tvTrafficSpeed, new LinearLayout.LayoutParams(-2, -2));
        heroCard.addView(statsRow);

        tvTrafficTotal = text("本次累计: 0 MB · 峰值 ↓ 0 B/s", muted, 11.5f, false);
        tvTrafficTotal.setPadding(0, dp(4), 0, 0);
        heroCard.addView(tvTrafficTotal);

        body.addView(heroCard);
    }

    private void buildSegmentedTabs() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        bar.setBackground(ToolUi.fill(surface, dp(16), Color.TRANSPARENT, 0));

        String[] names = {"节点与订阅", "专业测速台", "分流与诊断"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView tv = text(names[i], muted, 13, true);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(8), dp(10), dp(8), dp(10));
            tv.setOnClickListener(v -> switchTab(idx));
            tabButtons[i] = tv;
            bar.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(12), 0, dp(12));
        body.addView(bar, lp);
    }

    private void switchTab(int idx) {
        currentTab = idx;
        for (int i = 0; i < 3; i++) {
            boolean active = (i == idx);
            tabButtons[i].setTextColor(active ? ToolUi.onAccentColor(accent) : muted);
            tabButtons[i].setBackground(active ? ToolUi.fill(accent, dp(12), Color.TRANSPARENT, 0) : null);
        }
        tabNodesPanel.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        tabSpeedPanel.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        tabDiagPanel.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        if (idx == 1) refreshSpeedRouteHint();
        else if (idx == 2) {
            renderRulesStatus();
            renderDnsFilterCard();
            renderTrafficAlertCard();
        }
    }

    // ---------------------------------------------------------------- 2. Tab 0：节点与订阅

    private void buildNodesTab(LinearLayout parent) {
        // 分流模式与应用绕过
        LinearLayout modeHeader = new LinearLayout(this);
        modeHeader.setOrientation(LinearLayout.HORIZONTAL);
        modeHeader.setGravity(Gravity.CENTER_VERTICAL);
        modeHeader.setPadding(0, dp(4), 0, dp(8));
        modeHeader.addView(text("分流模式", ink, 15.5f, true), new LinearLayout.LayoutParams(0, -2, 1));

        btnBypass = text("应用绕过", accent, 12.5f, true);
        btnBypass.setGravity(Gravity.CENTER);
        btnBypass.setMinHeight(dp(48));
        btnBypass.setPadding(dp(12), dp(6), dp(12), dp(6));
        btnBypass.setBackground(ToolUi.ripple(this, tint(accent), dp(10), Color.TRANSPARENT, 0));
        btnBypass.setOnClickListener(v -> ProxyBypassDialog.show(this, workers, this::renderBypassButton));
        modeHeader.addView(btnBypass);
        parent.addView(modeHeader);
        renderBypassButton();

        modeContainer = new LinearLayout(this);
        modeContainer.setOrientation(LinearLayout.HORIZONTAL);
        modeContainer.setGravity(Gravity.CENTER_VERTICAL);
        renderModeButtons();
        parent.addView(modeContainer);

        // 订阅管理区
        LinearLayout subHeaderRow = new LinearLayout(this);
        subHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
        subHeaderRow.setGravity(Gravity.CENTER_VERTICAL);
        subHeaderRow.setPadding(0, dp(16), 0, dp(8));
        subHeaderRow.addView(text("订阅管理", ink, 15.5f, true), new LinearLayout.LayoutParams(0, -2, 1));

        TextView btnClipImport = chipAction("剪贴板", accent, v -> importFromClipboard());
        subHeaderRow.addView(btnClipImport);

        TextView btnAddSub = chipAction("+ 添加", accent, v -> showAddSubscriptionChooser());
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(-2, -2);
        addLp.setMargins(dp(6), 0, dp(6), 0);
        subHeaderRow.addView(btnAddSub, addLp);

        TextView btnSyncAll = chipAction("全部更新", accent, v -> syncAllSubscriptions());
        subHeaderRow.addView(btnSyncAll);
        parent.addView(subHeaderRow);

        subsContainer = new LinearLayout(this);
        subsContainer.setOrientation(LinearLayout.VERTICAL);
        parent.addView(subsContainer);

        // 节点池标题与工具栏
        LinearLayout nodeHeaderRow = new LinearLayout(this);
        nodeHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
        nodeHeaderRow.setGravity(Gravity.CENTER_VERTICAL);
        nodeHeaderRow.setPadding(0, dp(16), 0, dp(8));
        tvNodePoolHeader = text("节点池", ink, 15.5f, true);
        nodeHeaderRow.addView(tvNodePoolHeader, new LinearLayout.LayoutParams(0, -2, 1));

        btnTestMode = chipAction("HTTP 204 真连接", COLOR_PURPLE, v -> {
            preferredProbeMode = ProxyNodeTester.MODE_HTTP204.equals(preferredProbeMode)
                    ? ProxyNodeTester.MODE_TCP : ProxyNodeTester.MODE_HTTP204;
            updateTestModeLabel();
        });
        nodeHeaderRow.addView(btnTestMode);
        parent.addView(nodeHeaderRow);

        // 操作按钮条：并发测速 / 排序 / 一键优选
        LinearLayout actionBar = new LinearLayout(this);
        actionBar.setOrientation(LinearLayout.HORIZONTAL);
        actionBar.setGravity(Gravity.CENTER_VERTICAL);

        btnBatchTest = text("并发测速", ToolUi.onAccentColor(accent), 12.5f, true);
        btnBatchTest.setGravity(Gravity.CENTER);
        btnBatchTest.setPadding(dp(12), dp(9), dp(12), dp(9));
        btnBatchTest.setBackground(ToolUi.ripple(this, accent, dp(12), Color.TRANSPARENT, 0));
        btnBatchTest.setOnClickListener(v -> toggleBatchTest());
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(0, -2, 1.25f);
        testLp.setMargins(0, 0, dp(6), 0);
        actionBar.addView(btnBatchTest, testLp);

        btnSortDelay = text("按延迟排序", ink, 12.5f, true);
        btnSortDelay.setGravity(Gravity.CENTER);
        btnSortDelay.setPadding(dp(10), dp(9), dp(10), dp(9));
        btnSortDelay.setBackground(ToolUi.ripple(this, surface, dp(12), Color.TRANSPARENT, 0));
        btnSortDelay.setOnClickListener(v -> {
            sortByDelay = !sortByDelay;
            updateSortButtonStyle();
            renderNodes();
        });
        LinearLayout.LayoutParams sortLp = new LinearLayout.LayoutParams(0, -2, 1f);
        sortLp.setMargins(0, 0, dp(6), 0);
        actionBar.addView(btnSortDelay, sortLp);

        btnPickBest = text("⚡ 一键优选", COLOR_GREEN, 12.5f, true);
        btnPickBest.setGravity(Gravity.CENTER);
        btnPickBest.setPadding(dp(10), dp(9), dp(10), dp(9));
        btnPickBest.setBackground(ToolUi.ripple(this, tint(COLOR_GREEN), dp(12), Color.TRANSPARENT, 0));
        btnPickBest.setOnClickListener(v -> pickFastestNode());
        actionBar.addView(btnPickBest, new LinearLayout.LayoutParams(0, -2, 1f));
        parent.addView(actionBar);

        // 搜索栏
        etNodeSearch = new EditText(this);
        etNodeSearch.setHint("搜索节点名称、地区、协议或服务器…");
        etNodeSearch.setTextColor(ink);
        etNodeSearch.setHintTextColor(muted);
        etNodeSearch.setTextSize(13.5f);
        etNodeSearch.setSingleLine(true);
        etNodeSearch.setPadding(dp(14), dp(10), dp(14), dp(10));
        etNodeSearch.setBackground(ToolUi.fill(surface, dp(14), Color.TRANSPARENT, 0));
        etNodeSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) {
                searchQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                renderNodes();
            }
        });
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(-1, -2);
        searchLp.setMargins(0, dp(10), 0, dp(8));
        parent.addView(etNodeSearch, searchLp);

        // 订阅过滤胶囊条
        HorizontalScrollView filterScroll = new HorizontalScrollView(this);
        filterScroll.setHorizontalScrollBarEnabled(false);
        subFilterContainer = new LinearLayout(this);
        subFilterContainer.setOrientation(LinearLayout.HORIZONTAL);
        filterScroll.addView(subFilterContainer);
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(-1, -2);
        fLp.setMargins(0, 0, 0, dp(10));
        parent.addView(filterScroll, fLp);

        nodesContainer = new LinearLayout(this);
        nodesContainer.setOrientation(LinearLayout.VERTICAL);
        parent.addView(nodesContainer);

        updateTestModeLabel();
        updateSortButtonStyle();
        renderSubscriptions();
        renderNodes();
    }

    private TextView chipAction(String label, int color, View.OnClickListener listener) {
        TextView tv = text(label, color, 11.5f, true);
        tv.setSingleLine(true);
        tv.setPadding(dp(9), dp(6), dp(9), dp(6));
        tv.setBackground(ToolUi.ripple(this, tint(color), dp(10), Color.TRANSPARENT, 0));
        tv.setOnClickListener(listener);
        return tv;
    }

    private void updateTestModeLabel() {
        boolean isHttp = ProxyNodeTester.MODE_HTTP204.equals(preferredProbeMode);
        btnTestMode.setText(isHttp ? "测速: HTTP 204" : "测速: 物理握手");
        btnTestMode.setTextColor(isHttp ? COLOR_PURPLE : accent);
        btnTestMode.setBackground(ToolUi.ripple(this, tint(isHttp ? COLOR_PURPLE : accent), dp(10), Color.TRANSPARENT, 0));
    }

    private void updateSortButtonStyle() {
        btnSortDelay.setText(sortByDelay ? "延迟升序 ✓" : "按延迟排序");
        btnSortDelay.setTextColor(sortByDelay ? accent : ink);
        btnSortDelay.setBackground(ToolUi.ripple(this, sortByDelay ? tint(accent) : surface, dp(12),
                sortByDelay ? accent : Color.TRANSPARENT, sortByDelay ? dp(1) : 0));
    }

    private void renderBypassButton() {
        if (btnBypass != null) btnBypass.setText("应用绕过 · " + ProxyBypass.load(ProxyBypass.preferences(this)).size());
    }

    private void renderRulesStatus() {
        if (tvRulesDiagStatus == null) return;
        workers.execute(() -> {
            String summary = new ProxyRulesStore(this).statusLine();
            handler.post(() -> {
                if (!isFinishing() && !isDestroyed() && tvRulesDiagStatus != null) {
                    tvRulesDiagStatus.setText(summary);
                }
            });
        });
    }

    private void renderModeButtons() {
        modeContainer.removeAllViews();
        ProxyState.Mode current = ProxyState.get().getMode();
        ProxyState.Mode[] modes = ProxyState.Mode.values();
        for (int i = 0; i < modes.length; i++) {
            ProxyState.Mode m = modes[i];
            boolean active = m == current;
            TextView btn = new TextView(this);
            btn.setText(m.label);
            btn.setTextSize(13);
            btn.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            btn.setGravity(Gravity.CENTER);
            btn.setTextColor(active ? ToolUi.onAccentColor(accent) : muted);
            btn.setBackground(ToolUi.fill(active ? accent : surface, dp(13), Color.TRANSPARENT, 0));
            btn.setPadding(dp(12), dp(10), dp(12), dp(10));
            btn.setOnClickListener(v -> {
                ProxyState.get().setMode(m, this);
                renderModeButtons();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i < modes.length - 1) lp.setMargins(0, 0, dp(6), 0);
            modeContainer.addView(btn, lp);
        }
    }

    private void renderSubscriptions() {
        subsContainer.removeAllViews();
        List<ProxyProfileManager.Subscription> subs = profileManager.getSubscriptions();

        if (subs.isEmpty()) {
            LinearLayout emptyCard = new LinearLayout(this);
            emptyCard.setOrientation(LinearLayout.VERTICAL);
            emptyCard.setPadding(dp(16), dp(20), dp(16), dp(20));
            emptyCard.setGravity(Gravity.CENTER);
            emptyCard.setBackground(ToolUi.fill(surface, dp(16), Color.TRANSPARENT, 0));
            emptyCard.addView(text("暂无订阅或节点，可点击右上角「剪贴板导入」或「+ 添加」", muted, 13, false));
            subsContainer.addView(emptyCard);
            renderSubFilterChips(subs);
            return;
        }

        SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        for (ProxyProfileManager.Subscription s : subs) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(14), dp(12), dp(14), dp(12));
            card.setBackground(ToolUi.fill(surface, dp(16), Color.TRANSPARENT, 0));
            card.setAlpha(s.enabled ? 1f : 0.62f);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);

            String title = s.name + " (" + s.nodeCount + ")" + (s.enabled ? "" : " · 已停用");
            infoCol.addView(text(title, ink, 14, true));

            String timeStr = s.lastUpdated > 0 ? "更新于 " + sdf.format(new Date(s.lastUpdated)) : "尚未拉取";
            String hostSummary = summarizeSource(s);
            TextView subMeta = text(timeStr + " · " + hostSummary, muted, 11.5f, false);
            subMeta.setSingleLine(true);
            infoCol.addView(subMeta);
            row.addView(infoCol, new LinearLayout.LayoutParams(0, -2, 1));

            TextView btnEnable = text(s.enabled ? "启用中" : "已停用", s.enabled ? COLOR_GREEN : muted, 11, true);
            btnEnable.setPadding(dp(8), dp(4), dp(8), dp(4));
            btnEnable.setBackground(ToolUi.ripple(this, s.enabled ? tint(COLOR_GREEN) : Color.argb(18, 128, 128, 128), dp(8), Color.TRANSPARENT, 0));
            btnEnable.setOnClickListener(v -> {
                profileManager.setSubscriptionEnabled(s.id, !s.enabled);
                renderSubscriptions();
                renderNodes();
            });
            row.addView(btnEnable);
            card.addView(row);

            // 机场套餐用量与到期信息（来自 Subscription-Userinfo 响应头）
            if (s.totalBytes > 0 || s.expireEpochSec > 0) {
                LinearLayout quotaBox = new LinearLayout(this);
                quotaBox.setOrientation(LinearLayout.VERTICAL);
                quotaBox.setPadding(0, dp(8), 0, dp(2));

                StringBuilder qLine = new StringBuilder();
                int pct = 0;
                if (s.totalBytes > 0) {
                    long used = Math.max(0, s.usedBytes);
                    pct = (int) Math.min(100, Math.round(used * 100.0 / s.totalBytes));
                    qLine.append("流量 ").append(ProxyState.formatBytes(used))
                            .append(" / ").append(ProxyState.formatBytes(s.totalBytes))
                            .append(" (").append(pct).append("%)");
                }
                if (s.expireEpochSec > 0) {
                    if (qLine.length() > 0) qLine.append(" · ");
                    long expireMs = s.expireEpochSec * 1000L;
                    long daysLeft = (expireMs - System.currentTimeMillis()) / (24L * 3600L * 1000L);
                    qLine.append("到期 ").append(dayFmt.format(new Date(expireMs)));
                    if (daysLeft >= 0) qLine.append(" (剩 ").append(daysLeft).append(" 天)");
                    else qLine.append(" (已过期)");
                }
                quotaBox.addView(text(qLine.toString(), pct >= 90 ? COLOR_RED : muted, 11, false));

                if (s.totalBytes > 0) {
                    ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                    bar.setMax(100);
                    bar.setProgress(pct);
                    LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(-1, dp(5));
                    pLp.setMargins(0, dp(4), 0, 0);
                    quotaBox.addView(bar, pLp);
                }
                card.addView(quotaBox);
            }

            // 订阅操作行（区分远端订阅与本地导入文件分组）
            LinearLayout ops = new LinearLayout(this);
            ops.setOrientation(LinearLayout.HORIZONTAL);
            ops.setGravity(Gravity.END);
            ops.setPadding(0, dp(6), 0, 0);

            if (s.isLocalFile()) {
                TextView btnReimport = text("重选文件", accent, 12, true);
                btnReimport.setPadding(dp(10), dp(4), dp(10), dp(4));
                btnReimport.setOnClickListener(v -> launchLocalFilePicker(s.id));
                ops.addView(btnReimport);

                TextView btnRename = text("改名", ink, 12, false);
                btnRename.setPadding(dp(10), dp(4), dp(10), dp(4));
                btnRename.setOnClickListener(v -> showRenameLocalGroupDialog(s));
                ops.addView(btnRename);
            } else {
                TextView btnRefresh = text("刷新", accent, 12, true);
                btnRefresh.setPadding(dp(10), dp(4), dp(10), dp(4));
                btnRefresh.setOnClickListener(v -> syncSingleSubscription(s));
                ops.addView(btnRefresh);

                TextView btnEdit = text("编辑", ink, 12, false);
                btnEdit.setPadding(dp(10), dp(4), dp(10), dp(4));
                btnEdit.setOnClickListener(v -> showSubscriptionEditorDialog(s));
                ops.addView(btnEdit);
            }

            TextView btnDel = text("删除", COLOR_RED, 12, false);
            btnDel.setPadding(dp(10), dp(4), dp(10), dp(4));
            btnDel.setOnClickListener(v -> confirmDeleteSubscription(s));
            ops.addView(btnDel);

            card.addView(ops);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(0, 0, 0, dp(8));
            subsContainer.addView(card, lp);
        }
        renderSubFilterChips(subs);
    }

    private void renderSubFilterChips(List<ProxyProfileManager.Subscription> subs) {
        subFilterContainer.removeAllViews();
        addFilterChip("全部启用", "");
        addFilterChip("仅看可用", "__reachable__");
        for (ProxyProfileManager.Subscription s : subs) {
            if (!s.enabled) continue;
            addFilterChip(s.name + " (" + s.nodeCount + ")", s.id);
        }
    }

    private void addFilterChip(String label, String key) {
        boolean active = key.equals(activeSubFilter);
        TextView tv = text(label, active ? ToolUi.onAccentColor(accent) : muted, 12, active);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        tv.setBackground(ToolUi.ripple(this, active ? accent : surface, dp(14), Color.TRANSPARENT, 0));
        tv.setOnClickListener(v -> {
            activeSubFilter = key;
            renderSubFilterChips(profileManager.getSubscriptions());
            renderNodes();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, 0, dp(6), 0);
        subFilterContainer.addView(tv, lp);
    }

    private List<ProxyProfileManager.Node> filteredNodes() {
        List<ProxyProfileManager.Node> base = profileManager.getEnabledNodes();
        List<ProxyProfileManager.Node> out = new ArrayList<>();
        for (ProxyProfileManager.Node n : base) {
            if ("__reachable__".equals(activeSubFilter)) {
                int d = effectiveDelay(n);
                if (!n.usable() || d <= 0) continue;
            } else if (!activeSubFilter.isEmpty() && !activeSubFilter.equals(n.subId)) {
                continue;
            }
            if (!searchQuery.isEmpty()) {
                String hay = (n.name + " " + n.type + " " + n.server + " " + n.subName).toLowerCase(Locale.ROOT);
                if (!hay.contains(searchQuery)) continue;
            }
            out.add(n);
        }
        if (sortByDelay && !isTestingNodes) {
            Collections.sort(out, Comparator.comparingInt(this::sortScore));
        }
        return out;
    }

    private int sortScore(ProxyProfileManager.Node n) {
        if (!n.usable()) return Integer.MAX_VALUE;
        int d = effectiveDelay(n);
        if (d > 0) return d;
        if (d == 0) return 500_000;
        if (d == -1) return 800_000;
        return 1_000_000;
    }

    private int effectiveDelay(ProxyProfileManager.Node n) {
        int[] live = liveProbeCache.get(n.uniqueKey());
        return live != null ? live[0] : n.delayMs;
    }

    private int effectiveJitter(ProxyProfileManager.Node n) {
        int[] live = liveProbeCache.get(n.uniqueKey());
        return live != null && live.length > 1 ? live[1] : n.jitterMs;
    }

    private String effectiveDelayMode(ProxyProfileManager.Node n) {
        String key = n.uniqueKey();
        String liveMode = liveProbeModes.get(key);
        if (liveMode != null && !liveMode.isEmpty()) return liveMode;
        return liveProbeCache.containsKey(key) && !liveProbeMode.isEmpty() ? liveProbeMode : n.delayMode;
    }

    private void renderNodes() {
        List<ProxyProfileManager.Node> nodes = filteredNodes();
        String currentProxyName = ProxyState.get().getSelectedProxy();
        boolean autoSelected = ProxyConfig.AUTO_SELECT_NAME.equals(currentProxyName);
        ProxyProfileManager.Node activeNode = autoSelected ? null : profileManager.resolveSelectedNode(currentProxyName);
        String selectedKey = activeNode != null ? activeNode.uniqueKey() : "";

        int okCount = 0;
        int usableCount = 0;
        for (ProxyProfileManager.Node n : nodes) {
            if (n.usable()) usableCount++;
            if (effectiveDelay(n) > 0) okCount++;
        }
        tvNodePoolHeader.setText(okCount > 0
                ? "节点池 (" + nodes.size() + " · 可用 " + okCount + ")"
                : "节点池 (" + nodes.size() + ")");

        if (nodes.isEmpty()) {
            nodesContainer.removeAllViews();
            nodeRowHolders.clear();
            renderedOrderKeys.clear();
            LinearLayout emptyCard = new LinearLayout(this);
            emptyCard.setOrientation(LinearLayout.VERTICAL);
            emptyCard.setPadding(dp(16), dp(22), dp(16), dp(22));
            emptyCard.setGravity(Gravity.CENTER);
            emptyCard.setBackground(ToolUi.fill(surface, dp(16), Color.TRANSPARENT, 0));
            String tipText = profileManager.getNodes().isEmpty()
                    ? "节点池为空。导入订阅、本地文件或节点链接后即可测速与连接。"
                    : "当前筛选条件下暂无匹配节点，请清空搜索或切换分组。";
            emptyCard.addView(text(tipText, muted, 13, false));
            nodesContainer.addView(emptyCard);
            return;
        }

        boolean showAutoCard = usableCount >= 2 && searchQuery.isEmpty();
        int expectedChildCount = nodes.size() + (showAutoCard ? 1 : 0);

        // 若渲染列表顺序与现有子视图完全一致，直接走零重建增量原地刷新，彻底避免测速 120ms 回调掉帧卡顿
        boolean canPatchInPlace = nodesContainer.getChildCount() == expectedChildCount
                && renderedOrderKeys.size() == expectedChildCount
                && (!showAutoCard || ProxyConfig.AUTO_SELECT_TAG.equals(renderedOrderKeys.get(0)));
        if (canPatchInPlace) {
            int offset = showAutoCard ? 1 : 0;
            for (int i = 0; i < nodes.size(); i++) {
                if (!renderedOrderKeys.get(i + offset).equals(nodes.get(i).uniqueKey())) {
                    canPatchInPlace = false;
                    break;
                }
            }
        }
        if (canPatchInPlace) {
            if (showAutoCard) {
                NodeRowHolder autoHolder = nodeRowHolders.get(ProxyConfig.AUTO_SELECT_TAG);
                if (autoHolder != null) bindAutoSelectRow(autoHolder, autoSelected, usableCount);
            }
            for (ProxyProfileManager.Node node : nodes) {
                NodeRowHolder holder = nodeRowHolders.get(node.uniqueKey());
                if (holder != null) {
                    bindNodeRow(holder, node, !autoSelected && node.uniqueKey().equals(selectedKey));
                }
            }
            return;
        }

        nodesContainer.removeAllViews();
        nodeRowHolders.clear();
        renderedOrderKeys.clear();

        if (showAutoCard) {
            LinearLayout autoItem = new LinearLayout(this);
            autoItem.setOrientation(LinearLayout.HORIZONTAL);
            autoItem.setGravity(Gravity.CENTER_VERTICAL);
            autoItem.setPadding(dp(14), dp(11), dp(14), dp(11));

            LinearLayout autoInfo = new LinearLayout(this);
            autoInfo.setOrientation(LinearLayout.VERTICAL);
            TextView autoName = text("", ink, 14, false);
            autoName.setSingleLine(true);
            autoInfo.addView(autoName);
            TextView autoDesc = text("", muted, 11, false);
            autoDesc.setSingleLine(true);
            autoInfo.addView(autoDesc);
            autoItem.addView(autoInfo, new LinearLayout.LayoutParams(0, -2, 1));

            TextView autoBadge = new TextView(this);
            autoBadge.setTextSize(11.5f);
            autoBadge.setTypeface(null, Typeface.BOLD);
            autoBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
            TextView autoSub = text("", muted, 10, false);
            autoSub.setVisibility(View.GONE);
            autoItem.addView(autoBadge);

            NodeRowHolder autoHolder = new NodeRowHolder(autoItem, autoName, autoDesc, autoBadge, autoSub);
            bindAutoSelectRow(autoHolder, autoSelected, usableCount);
            nodeRowHolders.put(ProxyConfig.AUTO_SELECT_TAG, autoHolder);
            renderedOrderKeys.add(ProxyConfig.AUTO_SELECT_TAG);

            LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(-1, -2);
            autoLp.setMargins(0, 0, 0, dp(7));
            nodesContainer.addView(autoItem, autoLp);
        }

        for (ProxyProfileManager.Node node : nodes) {
            String key = node.uniqueKey();
            boolean isSelected = !autoSelected && key.equals(selectedKey);

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(14), dp(11), dp(14), dp(11));

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);

            TextView nameTv = text("", ink, 14, false);
            nameTv.setSingleLine(true);
            infoCol.addView(nameTv);

            TextView protoTv = text("", muted, 11, false);
            protoTv.setSingleLine(true);
            infoCol.addView(protoTv);

            item.addView(infoCol, new LinearLayout.LayoutParams(0, -2, 1));

            LinearLayout delayCol = new LinearLayout(this);
            delayCol.setOrientation(LinearLayout.VERTICAL);
            delayCol.setGravity(Gravity.END);
            LinearLayout.LayoutParams dColLp = new LinearLayout.LayoutParams(-2, -2);
            dColLp.setMargins(dp(8), 0, 0, 0);

            TextView badge = new TextView(this);
            badge.setTextSize(11.5f);
            badge.setTypeface(null, Typeface.BOLD);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            delayCol.addView(badge);

            TextView jitterTv = text("", muted, 10, false);
            jitterTv.setPadding(0, dp(2), dp(2), 0);
            delayCol.addView(jitterTv);
            item.addView(delayCol, dColLp);

            NodeRowHolder holder = new NodeRowHolder(item, nameTv, protoTv, badge, jitterTv);
            bindNodeRow(holder, node, isSelected);
            nodeRowHolders.put(key, holder);
            renderedOrderKeys.add(key);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(0, 0, 0, dp(7));
            nodesContainer.addView(item, lp);
        }
    }

    /** 渲染「自动选优」卡片：由 sing-box 原生 urltest 每 5 分钟自动择优与故障切换。 */
    private void bindAutoSelectRow(NodeRowHolder holder, boolean isSelected, int usableCount) {
        holder.item.setBackground(ToolUi.ripple(this, isSelected ? tint(accent) : surface, dp(15),
                isSelected ? accent : Color.TRANSPARENT, isSelected ? dp(1) : 0));
        holder.nameTv.setText((isSelected ? "● " : "") + ProxyConfig.AUTO_SELECT_NAME);
        holder.nameTv.setTextColor(isSelected ? accent : ink);
        holder.nameTv.setTypeface(null, isSelected ? Typeface.BOLD : Typeface.NORMAL);
        holder.protoTv.setText("内核自动择优 · 覆盖 " + usableCount + " 个可用节点 · 故障自动切换");
        holder.badge.setText("URLTest");
        holder.badge.setTextColor(isSelected ? accent : COLOR_GREEN);
        holder.badge.setBackground(ToolUi.fill(tint(isSelected ? accent : COLOR_GREEN, 0.14f), dp(10), Color.TRANSPARENT, 0));
        holder.item.setOnClickListener(v -> {
            profileManager.rememberSelectedNode(null);
            invalidateHeroProtoCache();
            ProxyState.get().setSelectedNode(ProxyConfig.AUTO_SELECT_NAME, null, this);
            renderNodes();
            refreshHeroHeader();
        });
    }

    /** 绑定或增量刷新单行节点视图，避免全量销毁重建引起的布局抖动。 */
    private void bindNodeRow(NodeRowHolder holder, ProxyProfileManager.Node node, boolean isSelected) {
        int delay = effectiveDelay(node);
        int jitter = effectiveJitter(node);
        String mode = effectiveDelayMode(node);

        holder.item.setBackground(ToolUi.ripple(this, isSelected ? tint(accent) : surface, dp(15),
                isSelected ? accent : Color.TRANSPARENT, isSelected ? dp(1) : 0));
        holder.nameTv.setText((isSelected ? "● " : "") + node.name);
        holder.nameTv.setTextColor(isSelected ? accent : ink);
        holder.nameTv.setTypeface(null, isSelected ? Typeface.BOLD : Typeface.NORMAL);

        String origin = (node.subName != null && !node.subName.isEmpty()) ? "[" + node.subName + "] " : "";
        String protoSummary = node.usable()
                ? origin + ProxyConfig.describeOutbound(node.outboundJson)
                : "不可用 · " + (node.rejectReason == null ? "请重新同步订阅" : node.rejectReason);
        holder.protoTv.setText(protoSummary);

        int badgeColor;
        if (delay > 0) {
            holder.badge.setText(delay + " ms");
            if (delay < 150) badgeColor = COLOR_GREEN;
            else if (delay <= 350) badgeColor = COLOR_AMBER;
            else badgeColor = COLOR_RED;
            holder.badge.setTextColor(badgeColor);
            holder.badge.setBackground(ToolUi.fill(tint(badgeColor, 0.16f), dp(10), Color.TRANSPARENT, 0));
        } else if (delay == -2) {
            holder.badge.setText("超时");
            holder.badge.setTextColor(COLOR_RED);
            holder.badge.setBackground(ToolUi.fill(tint(COLOR_RED, 0.14f), dp(10), Color.TRANSPARENT, 0));
        } else if (delay == 0) {
            holder.badge.setText("测速中…");
            holder.badge.setTextColor(accent);
            holder.badge.setBackground(ToolUi.fill(tint(accent, 0.14f), dp(10), Color.TRANSPARENT, 0));
        } else {
            holder.badge.setText("未测试");
            holder.badge.setTextColor(muted);
            holder.badge.setBackground(ToolUi.fill(Color.argb(18, 128, 128, 128), dp(10), Color.TRANSPARENT, 0));
        }

        if (delay > 0) {
            String modeTag = ProxyNodeTester.MODE_HTTP204.equals(mode) ? "204"
                    : (ProxyNodeTester.MODE_TCP.equals(mode) ? "TCP" : "");
            String sub = jitter >= 0
                    ? "±" + jitter + "ms" + (modeTag.isEmpty() ? "" : " · " + modeTag)
                    : modeTag;
            if (!sub.isEmpty()) {
                holder.jitterTv.setText(sub);
                holder.jitterTv.setVisibility(View.VISIBLE);
            } else {
                holder.jitterTv.setVisibility(View.GONE);
            }
        } else {
            holder.jitterTv.setVisibility(View.GONE);
        }

        holder.item.setOnClickListener(v -> {
            if (!node.usable()) {
                Toast.makeText(this, node.rejectReason == null ? "请重新同步订阅" : node.rejectReason, Toast.LENGTH_LONG).show();
                return;
            }
            profileManager.rememberSelectedNode(node);
            invalidateHeroProtoCache();
            ProxyState.get().setSelectedNode(node.name, node, this);
            renderNodes();
            refreshHeroHeader();
        });
        holder.item.setOnLongClickListener(v -> {
            showNodeContextMenu(node);
            return true;
        });
    }

    private void showNodeContextMenu(ProxyProfileManager.Node node) {
        String[] actions = {"单独真延迟测速", "查看节点脱敏详情", "删除该节点"};
        new AlertDialog.Builder(this)
                .setTitle(node.name)
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        runNodeProbe(Collections.singletonList(node));
                    } else if (which == 1) {
                        String detail = "节点名称：" + node.name + "\n"
                                + "所属订阅：" + (node.subName.isEmpty() ? "手动导入" : node.subName) + "\n"
                                + "服务器：" + node.server + ":" + node.port + "\n"
                                + "传输特征：" + ProxyConfig.describeOutbound(node.outboundJson) + "\n"
                                + "最近延迟：" + (node.delayMs > 0 ? node.delayMs + " ms" : "未测/超时")
                                + (node.jitterMs >= 0 ? "（抖动 ±" + node.jitterMs + " ms）" : "");
                        new AlertDialog.Builder(this)
                                .setTitle("节点传输详情（已脱敏）")
                                .setMessage(detail)
                                .setPositiveButton("知道了", null)
                                .show();
                    } else if (which == 2) {
                        ProxyProfileManager.Node cur = profileManager.resolveSelectedNode(ProxyState.get().getSelectedProxy());
                        boolean wasSelected = cur != null && cur.uniqueKey().equals(node.uniqueKey());
                        profileManager.removeNode(node);
                        liveProbeCache.remove(node.uniqueKey());
                        liveProbeModes.remove(node.uniqueKey());
                        invalidateHeroProtoCache();
                        reconcileSelection(wasSelected);
                        renderSubscriptions();
                        renderNodes();
                        refreshHeroHeader();
                    }
                })
                .show();
    }

    private void toggleBatchTest() {
        if (isTestingNodes) {
            nodeTester.cancel();
            isTestingNodes = false;
            liveProbeMode = "";
            liveProbeCache.clear();
            liveProbeModes.clear();
            btnBatchTest.setText("并发测速");
            btnBatchTest.setBackground(ToolUi.ripple(this, accent, dp(12), Color.TRANSPARENT, 0));
            renderNodes();
            return;
        }
        List<ProxyProfileManager.Node> targets = filteredNodes();
        if (targets.isEmpty()) {
            Toast.makeText(this, "当前没有可测速节点", Toast.LENGTH_SHORT).show();
            return;
        }
        runNodeProbe(targets);
    }

    private void runNodeProbe(List<ProxyProfileManager.Node> targets) {
        isTestingNodes = true;
        liveProbeMode = preferredProbeMode;
        liveProbeCache.clear();
        liveProbeModes.clear();
        for (ProxyProfileManager.Node n : targets) {
            if (n.usable()) liveProbeCache.put(n.uniqueKey(), new int[]{0, -1});
        }
        btnBatchTest.setText("停止测速 (0/" + targets.size() + ")");
        btnBatchTest.setBackground(ToolUi.ripple(this, COLOR_RED, dp(12), Color.TRANSPARENT, 0));
        renderNodes();

        nodeTester.testNodes(targets, preferredProbeMode, profileManager, new ProxyNodeTester.Callback() {
            @Override
            public void onProgress(int finished, int total, int reachable, Map<String, int[]> partialResults) {
                onProgress(finished, total, reachable, partialResults, null);
            }

            @Override
            public void onProgress(int finished, int total, int reachable,
                                   Map<String, int[]> partialResults, Map<String, String> partialModes) {
                liveProbeCache.putAll(partialResults);
                if (partialModes != null) {
                    liveProbeModes.putAll(partialModes);
                }
                btnBatchTest.setText("停止 (" + finished + "/" + total + ")");
                renderNodes();
            }

            @Override
            public void onCompleted(int total, int reachable, Map<String, int[]> finalResults, String modeUsed, boolean cancelled) {
                isTestingNodes = false;
                liveProbeMode = "";
                liveProbeCache.clear();
                liveProbeModes.clear();
                btnBatchTest.setText("并发测速");
                btnBatchTest.setBackground(ToolUi.ripple(ProxyActivity.this, accent, dp(12), Color.TRANSPARENT, 0));
                renderNodes();
                String modeName = ProxyNodeTester.MODE_HTTP204.equals(modeUsed) ? "HTTP 204 真连接" : "物理直连握手";
                Toast.makeText(ProxyActivity.this,
                        cancelled ? "测速已取消（已完成 " + finalResults.size() + " 个）"
                                : modeName + "测速完成：可用 " + reachable + " / " + total,
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void pickFastestNode() {
        List<ProxyProfileManager.Node> candidates = filteredNodes();
        boolean hasHttp204 = false;
        for (ProxyProfileManager.Node n : candidates) {
            int d = effectiveDelay(n);
            if (n.usable() && d > 0 && ProxyNodeTester.MODE_HTTP204.equals(effectiveDelayMode(n))) {
                hasHttp204 = true;
                break;
            }
        }
        ProxyProfileManager.Node best = null;
        long bestScore = Long.MAX_VALUE;
        int bestDelay = Integer.MAX_VALUE;
        for (ProxyProfileManager.Node n : candidates) {
            int d = effectiveDelay(n);
            if (!n.usable() || d <= 0) continue;
            if (hasHttp204 && !ProxyNodeTester.MODE_HTTP204.equals(effectiveDelayMode(n))) continue;
            int j = effectiveJitter(n);
            long score = d + (j >= 0 ? Math.round(j * 0.5) : 0L);
            if (score < bestScore || (score == bestScore && d < bestDelay)) {
                bestScore = score;
                bestDelay = d;
                best = n;
            }
        }
        if (best == null) {
            if (candidates.isEmpty()) {
                Toast.makeText(this, "当前没有可选节点，请先添加订阅或导入文件", Toast.LENGTH_SHORT).show();
            } else {
                new AlertDialog.Builder(this)
                        .setTitle("暂无有效测速结果")
                        .setMessage("当前列表还没有有效测速延迟数据，是否立即执行并发测速？")
                        .setPositiveButton("立即测速", (d, w) -> runNodeProbe(candidates))
                        .setNegativeButton("取消", null)
                        .show();
            }
            return;
        }
        profileManager.rememberSelectedNode(best);
        invalidateHeroProtoCache();
        ProxyState.get().setSelectedNode(best.name, best, this);
        sortByDelay = true;
        updateSortButtonStyle();
        renderNodes();
        refreshHeroHeader();
        int j = effectiveJitter(best);
        String jitterHint = j >= 0 ? " · ±" + j + " ms" : "";
        Toast.makeText(this, "已优选最快节点：" + best.name + " (" + bestDelay + " ms" + jitterHint + ")", Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------- 3. Tab 1：专业测速台

    private void buildSpeedTab(LinearLayout parent) {
        tvSpeedRouteHint = text("", muted, 12, false);
        tvSpeedRouteHint.setPadding(dp(4), 0, dp(4), dp(8));
        parent.addView(tvSpeedRouteHint);

        // 仪表盘卡片
        LinearLayout gaugeCard = new LinearLayout(this);
        gaugeCard.setOrientation(LinearLayout.VERTICAL);
        gaugeCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        gaugeCard.setBackground(ToolUi.fill(surface, dp(20), Color.TRANSPARENT, 0));
        gaugeView = new SpeedTestGaugeView(this, dark, ink, muted, surface, accent);
        gaugeCard.addView(gaugeView, new LinearLayout.LayoutParams(-1, -2));
        parent.addView(gaugeCard);

        // 四项指标卡片（2x2）
        LinearLayout metricsRow1 = new LinearLayout(this);
        metricsRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mr1Lp = new LinearLayout.LayoutParams(-1, -2);
        mr1Lp.setMargins(0, dp(10), 0, dp(8));

        tvSpeedPing = createMetricCard(metricsRow1, "延迟 Ping", "-- ms", accent, true);
        tvSpeedJitter = createMetricCard(metricsRow1, "抖动 Jitter", "-- ms", COLOR_AMBER, false);
        parent.addView(metricsRow1, mr1Lp);

        LinearLayout metricsRow2 = new LinearLayout(this);
        metricsRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mr2Lp = new LinearLayout.LayoutParams(-1, -2);
        mr2Lp.setMargins(0, 0, 0, dp(12));

        tvSpeedDown = createMetricCard(metricsRow2, "下行速率", "-- Mbps\n-- MB/s", COLOR_GREEN, true);
        tvSpeedUp = createMetricCard(metricsRow2, "上行速率", "-- Mbps\n-- MB/s", COLOR_PURPLE, false);
        parent.addView(metricsRow2, mr2Lp);

        // 参数配置卡片
        LinearLayout cfgCard = new LinearLayout(this);
        cfgCard.setOrientation(LinearLayout.VERTICAL);
        cfgCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        cfgCard.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));

        cfgCard.addView(text("测速源", ink, 13, true));
        presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(0, dp(6), 0, dp(10));
        cfgCard.addView(presetRow);

        cfgCard.addView(text("路由通道", ink, 13, true));
        channelRow = new LinearLayout(this);
        channelRow.setOrientation(LinearLayout.HORIZONTAL);
        channelRow.setPadding(0, dp(6), 0, dp(10));
        cfgCard.addView(channelRow);

        cfgCard.addView(text("省流安全硬上限（触顶毫秒级熔断）", ink, 13, true));
        budgetRow = new LinearLayout(this);
        budgetRow.setOrientation(LinearLayout.HORIZONTAL);
        budgetRow.setPadding(0, dp(6), 0, dp(10));
        cfgCard.addView(budgetRow);

        tvBudgetStatus = text("本次测速消耗：0.0 MB / 50 MB", muted, 11.5f, false);
        cfgCard.addView(tvBudgetStatus);

        pbBudget = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pbBudget.setMax(100);
        pbBudget.setProgress(0);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(-1, dp(6));
        pbLp.setMargins(0, dp(4), 0, dp(12));
        cfgCard.addView(pbBudget, pbLp);

        btnSpeedStart = new Button(this);
        btnSpeedStart.setText("开始专业测速");
        btnSpeedStart.setAllCaps(false);
        ToolUi.text(btnSpeedStart, ToolUi.onAccentColor(accent), 15);
        btnSpeedStart.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        btnSpeedStart.setBackground(ToolUi.ripple(this, accent, dp(14), Color.TRANSPARENT, 0));
        btnSpeedStart.setOnClickListener(v -> toggleSpeedTest());
        cfgCard.addView(btnSpeedStart, new LinearLayout.LayoutParams(-1, dp(48)));

        parent.addView(cfgCard);

        // 结果报告与一键复制
        tvSpeedSummary = text("点击上方按钮手动测速；应用切换后台时会自动急停以防偷跑流量。", muted, 12, false);
        tvSpeedSummary.setPadding(dp(14), dp(12), dp(14), dp(12));
        tvSpeedSummary.setBackground(ToolUi.fill(surface, dp(14), Color.TRANSPARENT, 0));
        tvSpeedSummary.setOnClickListener(v -> {
            if (!lastSpeedReport.isEmpty()) copyToClipboard("测速报告", lastSpeedReport);
        });
        LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(-1, -2);
        sumLp.setMargins(0, dp(10), 0, 0);
        parent.addView(tvSpeedSummary, sumLp);

        renderSpeedOptions();
        refreshSpeedRouteHint();
    }

    private TextView createMetricCard(LinearLayout row, String title, String initVal, int color, boolean marginRight) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        box.setBackground(ToolUi.fill(surface, dp(15), Color.TRANSPARENT, 0));
        box.addView(text(title, muted, 11.5f, false));
        TextView val = text(initVal, color, 15, true);
        val.setPadding(0, dp(4), 0, 0);
        box.addView(val);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (marginRight) lp.setMargins(0, 0, dp(8), 0);
        row.addView(box, lp);
        return val;
    }

    private void renderSpeedOptions() {
        presetRow.removeAllViews();
        String[] presetShort = {"Cloudflare", "海外 CDN", "国内直连"};
        SpeedTestEngine.SourcePreset[] presets = SpeedTestEngine.SourcePreset.values();
        for (int i = 0; i < presets.length; i++) {
            final SpeedTestEngine.SourcePreset p = presets[i];
            boolean active = p == selectedPreset;
            TextView tv = optionPill(presetShort[i], active, i < presets.length - 1);
            tv.setOnClickListener(v -> {
                if (speedTestEngine.isRunning()) return;
                selectedPreset = p;
                renderSpeedOptions();
            });
            presetRow.addView(tv);
        }

        channelRow.removeAllViews();
        String[] chanShort = {"跟随当前", "强制代理", "物理直连"};
        SpeedTestEngine.RouteChannel[] channels = SpeedTestEngine.RouteChannel.values();
        for (int i = 0; i < channels.length; i++) {
            final SpeedTestEngine.RouteChannel c = channels[i];
            boolean active = c == selectedChannel;
            TextView tv = optionPill(chanShort[i], active, i < channels.length - 1);
            tv.setOnClickListener(v -> {
                if (speedTestEngine.isRunning()) return;
                selectedChannel = c;
                renderSpeedOptions();
                refreshSpeedRouteHint();
            });
            channelRow.addView(tv);
        }

        budgetRow.removeAllViews();
        int[] caps = {20, 50, 100, 200};
        for (int i = 0; i < caps.length; i++) {
            final int mb = caps[i];
            boolean active = mb == selectedBudgetMb;
            TextView tv = optionPill(mb + " MB", active, i < caps.length - 1);
            tv.setOnClickListener(v -> {
                if (speedTestEngine.isRunning()) return;
                selectedBudgetMb = mb;
                tvBudgetStatus.setText("本次测速消耗：0.0 MB / " + selectedBudgetMb + " MB");
                renderSpeedOptions();
            });
            budgetRow.addView(tv);
        }
    }

    private TextView optionPill(String label, boolean active, boolean marginRight) {
        TextView tv = text(label, active ? ToolUi.onAccentColor(accent) : muted, 12, active);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(8), dp(8), dp(8), dp(8));
        tv.setBackground(ToolUi.fill(active ? accent : Color.argb(18, 128, 128, 128), dp(10), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (marginRight) lp.setMargins(0, 0, dp(6), 0);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void refreshSpeedRouteHint() {
        if (tvSpeedRouteHint == null) return;
        boolean connected = ProxyState.get().getStatus() == ProxyState.Status.CONNECTED;
        String activeNode = ProxyState.get().getSelectedProxy();
        if (selectedChannel == SpeedTestEngine.RouteChannel.FORCE_DIRECT) {
            tvSpeedRouteHint.setText("当前测速路径：强制绕过代理，走本机物理网卡直连");
        } else if (selectedChannel == SpeedTestEngine.RouteChannel.FORCE_PROXY) {
            tvSpeedRouteHint.setText(connected
                    ? "当前测速路径：强制经代理隧道（节点：" + activeNode + "）"
                    : "提示：当前代理未开启，开启代理后方可使用「强制代理」通道");
        } else {
            tvSpeedRouteHint.setText(connected
                    ? "当前测速路径：跟随代理（" + ProxyState.get().getMode().label + " · " + activeNode + "）"
                    : "当前测速路径：本机直连（代理未开启）");
        }
    }

    private void toggleSpeedTest() {
        if (speedTestEngine.isRunning()) {
            speedTestEngine.stop();
            btnSpeedStart.setText("正在急停…");
            btnSpeedStart.setEnabled(false);
            return;
        }
        gaugeView.reset();
        tvSpeedPing.setText("探测中…");
        tvSpeedJitter.setText("探测中…");
        tvSpeedDown.setText("等待中…\n-- MB/s");
        tvSpeedUp.setText("等待中…\n-- MB/s");
        pbBudget.setProgress(0);
        tvBudgetStatus.setText("本次测速消耗：0.0 MB / " + selectedBudgetMb + " MB");
        btnSpeedStart.setText("⏹ 立即停止测速");
        btnSpeedStart.setTextColor(ToolUi.onAccentColor(COLOR_RED));
        btnSpeedStart.setBackground(ToolUi.ripple(this, COLOR_RED, dp(14), Color.TRANSPARENT, 0));

        speedTestEngine.start(selectedPreset, selectedChannel, selectedBudgetMb, new SpeedTestEngine.Listener() {
            @Override
            public void onPhaseUpdate(String phaseLabel, double liveMbps, boolean isUpload, boolean appendSample,
                                      double pingMs, double jitterMs, long bytesUsed, long budgetBytes) {
                gaugeView.updateLive(phaseLabel, (float) liveMbps, isUpload, appendSample);
                if (pingMs >= 0) tvSpeedPing.setText(String.format(Locale.ROOT, "%.1f ms", pingMs));
                if (jitterMs >= 0) tvSpeedJitter.setText(String.format(Locale.ROOT, "%.1f ms", jitterMs));
                if (appendSample) {
                    String formatted = String.format(Locale.ROOT, "%.1f Mbps\n%.2f MB/s", liveMbps, liveMbps / 8.0);
                    if (isUpload) tvSpeedUp.setText(formatted);
                    else tvSpeedDown.setText(formatted);
                }
                double usedMb = bytesUsed / (1024.0 * 1024.0);
                double capMb = Math.max(1.0, budgetBytes / (1024.0 * 1024.0));
                tvBudgetStatus.setText(String.format(Locale.ROOT, "本次测速消耗：%.1f MB / %.0f MB", usedMb, capMb));
                pbBudget.setProgress((int) Math.min(100, Math.round(usedMb * 100.0 / capMb)));
            }

            @Override
            public void onFinished(SpeedTestEngine.Summary summary) {
                btnSpeedStart.setEnabled(true);
                btnSpeedStart.setText("开始专业测速");
                btnSpeedStart.setTextColor(ToolUi.onAccentColor(accent));
                btnSpeedStart.setBackground(ToolUi.ripple(ProxyActivity.this, accent, dp(14), Color.TRANSPARENT, 0));
                gaugeView.updateLive(summary.cancelled ? "已停止" : "测速完成", (float) summary.downloadMbps, false, false);

                tvSpeedPing.setText(summary.pingMs >= 0 ? String.format(Locale.ROOT, "%.1f ms", summary.pingMs) : "超时");
                tvSpeedJitter.setText(summary.jitterMs >= 0 ? String.format(Locale.ROOT, "%.1f ms", summary.jitterMs) : "--");
                tvSpeedDown.setText(String.format(Locale.ROOT, "%.1f Mbps\n%.2f MB/s", summary.downloadMbps, summary.downloadMbps / 8.0));
                tvSpeedUp.setText(String.format(Locale.ROOT, "%.1f Mbps\n%.2f MB/s", summary.uploadMbps, summary.uploadMbps / 8.0));

                double usedMb = summary.totalBytesUsed / (1024.0 * 1024.0);
                lastSpeedReport = String.format(Locale.ROOT,
                        "测速报告（%s）\nPing: %.1f ms | Jitter: %.1f ms\n下行: %.1f Mbps (%.2f MB/s)\n上行: %.1f Mbps (%.2f MB/s)\n消耗流量: %.1f MB",
                        summary.note, Math.max(0, summary.pingMs), Math.max(0, summary.jitterMs),
                        summary.downloadMbps, summary.downloadMbps / 8.0,
                        summary.uploadMbps, summary.uploadMbps / 8.0, usedMb);
                tvSpeedSummary.setText(lastSpeedReport + "\n（点击此卡片复制完整报告）");
            }

            @Override
            public void onError(String message) {
                btnSpeedStart.setEnabled(true);
                btnSpeedStart.setText("开始专业测速");
                btnSpeedStart.setTextColor(ToolUi.onAccentColor(accent));
                btnSpeedStart.setBackground(ToolUi.ripple(ProxyActivity.this, accent, dp(14), Color.TRANSPARENT, 0));
                gaugeView.updateLive("测速中断", 0f, false, false);
                tvSpeedSummary.setText(message);
                Toast.makeText(ProxyActivity.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    // ---------------------------------------------------------------- 4. Tab 2：分流与诊断

    private void buildDiagTab(LinearLayout parent) {
        // 卡片 0：分流规则库状态与手工更新/内置兜底重置
        LinearLayout rulesCard = new LinearLayout(this);
        rulesCard.setOrientation(LinearLayout.VERTICAL);
        rulesCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        rulesCard.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams rulesCardLp = new LinearLayout.LayoutParams(-1, -2);
        rulesCardLp.setMargins(0, 0, 0, dp(12));

        LinearLayout rulesHeader = new LinearLayout(this);
        rulesHeader.setOrientation(LinearLayout.HORIZONTAL);
        rulesHeader.setGravity(Gravity.CENTER_VERTICAL);
        rulesHeader.addView(text("分流规则库", ink, 15.5f, true), new LinearLayout.LayoutParams(0, -2, 1));

        btnRulesUpdate = chipAction("更新规则", accent, v -> triggerManualRulesUpdate());
        LinearLayout.LayoutParams ruLp = new LinearLayout.LayoutParams(-2, -2);
        ruLp.setMargins(0, 0, dp(6), 0);
        rulesHeader.addView(btnRulesUpdate, ruLp);

        btnRulesReset = chipAction("恢复兜底", COLOR_AMBER, v -> confirmResetRulesToBuiltIn());
        rulesHeader.addView(btnRulesReset);
        rulesCard.addView(rulesHeader);

        tvRulesDiagStatus = text("正在读取规则状态…", muted, 12, false);
        tvRulesDiagStatus.setPadding(0, dp(8), 0, 0);
        rulesCard.addView(tvRulesDiagStatus);
        parent.addView(rulesCard, rulesCardLp);
        renderRulesStatus();

        // 卡片 0.5：本地 DNS 过滤与防追踪（寄生于现有 VPN 内核，零新增常驻服务/线程）
        LinearLayout filterCard = new LinearLayout(this);
        filterCard.setOrientation(LinearLayout.VERTICAL);
        filterCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        filterCard.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(-1, -2);
        fcLp.setMargins(0, 0, 0, dp(12));

        LinearLayout filterHeader = new LinearLayout(this);
        filterHeader.setOrientation(LinearLayout.HORIZONTAL);
        filterHeader.setGravity(Gravity.CENTER_VERTICAL);
        filterHeader.addView(text("本地 DNS 过滤与防追踪", ink, 15.5f, true), new LinearLayout.LayoutParams(0, -2, 1));
        swDnsFilter = new Switch(this);
        swDnsFilter.setContentDescription("本地 DNS 过滤与防追踪开关");
        swDnsFilter.setMinWidth(dp(48));
        swDnsFilter.setMinHeight(dp(48));
        ProxyRulesStore initStore = new ProxyRulesStore(this);
        swDnsFilter.setChecked(initStore.isDnsFilterEnabled());
        swDnsFilter.setOnCheckedChangeListener((btn, checked) -> {
            new ProxyRulesStore(this).setDnsFilterEnabled(checked);
            renderDnsFilterCard();
            if (ProxyState.get().getStatus() == ProxyState.Status.CONNECTED) {
                PocketVpnService.reload(this);
                Toast.makeText(this, checked ? "已开启 DNS 过滤，正在热重载规则" : "已关闭 DNS 过滤，正在热重载规则",
                        Toast.LENGTH_SHORT).show();
            }
        });
        filterHeader.addView(swDnsFilter);
        filterCard.addView(filterHeader);

        tvDnsFilterStatus = text("正在读取过滤状态…", muted, 12, false);
        tvDnsFilterStatus.setPadding(0, dp(6), 0, dp(10));
        filterCard.addView(tvDnsFilterStatus);

        LinearLayout filterBtns = new LinearLayout(this);
        filterBtns.setOrientation(LinearLayout.HORIZONTAL);
        btnDnsFilterUpdate = chipAction("拉取增强包", accent, v -> triggerAdsRuleSetUpdate());
        LinearLayout.LayoutParams dfuLp = new LinearLayout.LayoutParams(-2, -2);
        dfuLp.setMargins(0, 0, dp(6), 0);
        filterBtns.addView(btnDnsFilterUpdate, dfuLp);

        btnDnsFilterWhitelist = chipAction("放行白名单", COLOR_PURPLE, v -> showDnsWhitelistDialog());
        LinearLayout.LayoutParams dfwLp = new LinearLayout.LayoutParams(-2, -2);
        dfwLp.setMargins(0, 0, dp(6), 0);
        filterBtns.addView(btnDnsFilterWhitelist, dfwLp);

        btnDnsFilterClear = chipAction("清除增强包", COLOR_AMBER, v -> confirmClearAdsRuleSet());
        filterBtns.addView(btnDnsFilterClear);
        filterCard.addView(filterBtns);

        TextView filterNote = text("仅在 VPN 开启时由内核 0ms 拒绝广告/追踪域；代理关闭时零后台占用。增强包按需拉取，不后台静默更新。", muted, 11, false);
        filterNote.setPadding(0, dp(8), 0, 0);
        filterCard.addView(filterNote);
        parent.addView(filterCard, fcLp);
        renderDnsFilterCard();

        // 卡片 0.8：轻量流量异常告警（复用既有 1 秒状态回调，零新增订阅/线程）
        LinearLayout alertCard = new LinearLayout(this);
        alertCard.setOrientation(LinearLayout.VERTICAL);
        alertCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        alertCard.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(-1, -2);
        acLp.setMargins(0, 0, 0, dp(12));

        LinearLayout alertHeader = new LinearLayout(this);
        alertHeader.setOrientation(LinearLayout.HORIZONTAL);
        alertHeader.setGravity(Gravity.CENTER_VERTICAL);
        alertHeader.addView(text("流量异常告警", ink, 15.5f, true), new LinearLayout.LayoutParams(0, -2, 1));
        swTrafficAlert = new Switch(this);
        swTrafficAlert.setContentDescription("流量异常告警开关");
        swTrafficAlert.setMinWidth(dp(48));
        swTrafficAlert.setMinHeight(dp(48));
        swTrafficAlert.setChecked(TrafficAlertMonitor.isEnabled(this));
        swTrafficAlert.setOnCheckedChangeListener((btn, checked) -> {
            TrafficAlertMonitor.setEnabled(this, checked);
            renderTrafficAlertCard();
            Toast.makeText(this, checked ? "已开启流量异常告警（即时生效）" : "已关闭流量异常告警",
                    Toast.LENGTH_SHORT).show();
        });
        alertHeader.addView(swTrafficAlert);
        alertCard.addView(alertHeader);

        tvTrafficAlertStatus = text("正在读取告警阈值…", muted, 12, false);
        tvTrafficAlertStatus.setPadding(0, dp(6), 0, dp(10));
        alertCard.addView(tvTrafficAlertStatus);

        LinearLayout alertBtns = new LinearLayout(this);
        alertBtns.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnAlertConfig = chipAction("设置阈值", accent, v -> showTrafficAlertConfigDialog());
        LinearLayout.LayoutParams abcLp = new LinearLayout.LayoutParams(-2, -2);
        abcLp.setMargins(0, 0, dp(6), 0);
        alertBtns.addView(btnAlertConfig, abcLp);

        TextView btnAlertClear = chipAction("清空记录", COLOR_AMBER, v -> {
            TrafficAlertMonitor.clearAlerts();
            renderTrafficAlertCard();
        });
        alertBtns.addView(btnAlertClear);
        alertCard.addView(alertBtns);

        tvTrafficAlertHistory = text("暂无告警记录。", muted, 11.5f, false);
        tvTrafficAlertHistory.setPadding(dp(10), dp(8), dp(10), dp(8));
        tvTrafficAlertHistory.setBackground(ToolUi.fill(Color.argb(14, 128, 128, 128), dp(10), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams ahLp = new LinearLayout.LayoutParams(-1, -2);
        ahLp.setMargins(0, dp(8), 0, 0);
        alertCard.addView(tvTrafficAlertHistory, ahLp);
        parent.addView(alertCard, acLp);
        renderTrafficAlertCard();

        // 卡片 1：分流规则命中模拟器
        LinearLayout simCard = new LinearLayout(this);
        simCard.setOrientation(LinearLayout.VERTICAL);
        simCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        simCard.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));

        simCard.addView(text("分流规则命中模拟器", ink, 15.5f, true));
        TextView simHint = text("按当前生效模式与云规则逐步推演路由与 DNS 决策链，支持离线秒查或联机实测国内 DNS 精算 CN 网段。", muted, 11.5f, false);
        simHint.setPadding(0, dp(3), 0, dp(10));
        simCard.addView(simHint);

        etRuleTarget = new EditText(this);
        etRuleTarget.setHint("输入域名、网址或 IP，如 github.com / 192.168.1.1");
        etRuleTarget.setTextColor(ink);
        etRuleTarget.setHintTextColor(muted);
        etRuleTarget.setTextSize(13.5f);
        etRuleTarget.setSingleLine(true);
        etRuleTarget.setPadding(dp(12), dp(10), dp(12), dp(10));
        etRuleTarget.setBackground(ToolUi.fill(Color.argb(18, 128, 128, 128), dp(12), Color.TRANSPARENT, 0));
        simCard.addView(etRuleTarget);

        // 快捷样例胶囊
        HorizontalScrollView sampleScroll = new HorizontalScrollView(this);
        sampleScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout sampleRow = new LinearLayout(this);
        sampleRow.setOrientation(LinearLayout.HORIZONTAL);
        sampleRow.setPadding(0, dp(8), 0, dp(10));
        for (String sample : new String[]{"google.com", "github.com", "bilibili.com", "apple.com", "192.168.1.1", "114.114.114.114"}) {
            TextView chip = text(sample, accent, 11.5f, false);
            chip.setPadding(dp(10), dp(5), dp(10), dp(5));
            chip.setBackground(ToolUi.ripple(this, tint(accent), dp(10), Color.TRANSPARENT, 0));
            chip.setOnClickListener(v -> {
                etRuleTarget.setText(sample);
                runRuleSimulation(false);
            });
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
            cLp.setMargins(0, 0, dp(6), 0);
            sampleRow.addView(chip, cLp);
        }
        sampleScroll.addView(sampleRow);
        simCard.addView(sampleScroll);

        LinearLayout simBtns = new LinearLayout(this);
        simBtns.setOrientation(LinearLayout.HORIZONTAL);

        TextView btnOfflineSim = text("离线秒查规则", ToolUi.onAccentColor(accent), 13, true);
        btnOfflineSim.setGravity(Gravity.CENTER);
        btnOfflineSim.setPadding(dp(12), dp(10), dp(12), dp(10));
        btnOfflineSim.setBackground(ToolUi.ripple(this, accent, dp(12), Color.TRANSPARENT, 0));
        btnOfflineSim.setOnClickListener(v -> runRuleSimulation(false));
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, -2, 1);
        b1Lp.setMargins(0, 0, dp(8), 0);
        simBtns.addView(btnOfflineSim, b1Lp);

        TextView btnDnsSim = text("实测国内 DNS 精算", COLOR_PURPLE, 13, true);
        btnDnsSim.setGravity(Gravity.CENTER);
        btnDnsSim.setPadding(dp(12), dp(10), dp(12), dp(10));
        btnDnsSim.setBackground(ToolUi.ripple(this, tint(COLOR_PURPLE), dp(12), Color.TRANSPARENT, 0));
        btnDnsSim.setOnClickListener(v -> runRuleSimulation(true));
        simBtns.addView(btnDnsSim, new LinearLayout.LayoutParams(0, -2, 1));
        simCard.addView(simBtns);

        tvRuleSimResult = text("尚未查询，可输入目标或点击上方样例立即验证。", muted, 12, false);
        tvRuleSimResult.setPadding(dp(12), dp(10), dp(12), dp(10));
        tvRuleSimResult.setBackground(ToolUi.fill(Color.argb(14, 128, 128, 128), dp(12), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
        rLp.setMargins(0, dp(10), 0, 0);
        simCard.addView(tvRuleSimResult, rLp);
        parent.addView(simCard);

        // 卡片 2：双路出口对比（手动触发）
        LinearLayout exitCard = new LinearLayout(this);
        exitCard.setOrientation(LinearLayout.VERTICAL);
        exitCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        exitCard.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams ecLp = new LinearLayout.LayoutParams(-1, -2);
        ecLp.setMargins(0, dp(12), 0, 0);

        LinearLayout exitHeader = new LinearLayout(this);
        exitHeader.setOrientation(LinearLayout.HORIZONTAL);
        exitHeader.setGravity(Gravity.CENTER_VERTICAL);
        exitHeader.addView(text("双路出口对比", ink, 15.5f, true), new LinearLayout.LayoutParams(0, -2, 1));
        btnDualExit = chipAction("开始对比探测", accent, v -> runDualExitProbe());
        exitHeader.addView(btnDualExit);
        exitCard.addView(exitHeader);

        LinearLayout exitCols = new LinearLayout(this);
        exitCols.setOrientation(LinearLayout.HORIZONTAL);
        exitCols.setPadding(0, dp(10), 0, 0);

        LinearLayout directBox = createExitCol("物理直连出口", COLOR_GREEN);
        tvDirectExitIp = (TextView) directBox.getChildAt(1);
        tvDirectExitMeta = (TextView) directBox.getChildAt(2);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, -2, 1);
        dLp.setMargins(0, 0, dp(8), 0);
        exitCols.addView(directBox, dLp);

        LinearLayout proxyBox = createExitCol("代理隧道落地", accent);
        tvProxyExitIp = (TextView) proxyBox.getChildAt(1);
        tvProxyExitMeta = (TextView) proxyBox.getChildAt(2);
        exitCols.addView(proxyBox, new LinearLayout.LayoutParams(0, -2, 1));
        exitCard.addView(exitCols);
        parent.addView(exitCard, ecLp);

        // 卡片 3：6 大代表站点连通矩阵（手动触发）
        LinearLayout matrixCard = new LinearLayout(this);
        matrixCard.setOrientation(LinearLayout.VERTICAL);
        matrixCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        matrixCard.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(-1, -2);
        mcLp.setMargins(0, dp(12), 0, 0);

        LinearLayout matrixHeader = new LinearLayout(this);
        matrixHeader.setOrientation(LinearLayout.HORIZONTAL);
        matrixHeader.setGravity(Gravity.CENTER_VERTICAL);
        matrixHeader.addView(text("常用站点连通矩阵", ink, 15.5f, true), new LinearLayout.LayoutParams(0, -2, 1));
        btnSiteMatrix = chipAction("开始矩阵探测", accent, v -> runSiteMatrixProbe());
        matrixHeader.addView(btnSiteMatrix);
        matrixCard.addView(matrixHeader);

        siteMatrixContainer = new LinearLayout(this);
        siteMatrixContainer.setOrientation(LinearLayout.VERTICAL);
        siteMatrixContainer.setPadding(0, dp(8), 0, 0);
        siteMatrixContainer.addView(text("点击右上角按钮手动并发探测 6 个国内外代表站点（绝不后台静默发包）。", muted, 12, false));
        matrixCard.addView(siteMatrixContainer);
        parent.addView(matrixCard, mcLp);
    }

    private void renderDnsFilterCard() {
        if (tvDnsFilterStatus == null) return;
        ProxyRulesStore store = new ProxyRulesStore(this);
        tvDnsFilterStatus.setText(store.dnsFilterStatusSummary());
        if (btnDnsFilterClear != null) {
            btnDnsFilterClear.setVisibility(store.hasAdsRuleSet() ? View.VISIBLE : View.GONE);
        }
    }

    private void triggerAdsRuleSetUpdate() {
        if (btnDnsFilterUpdate == null) return;
        btnDnsFilterUpdate.setEnabled(false);
        btnDnsFilterUpdate.setText("拉取中…");
        workers.execute(() -> {
            ProxyRulesStore store = new ProxyRulesStore(this);
            try {
                int entries = store.downloadAdsRuleSet(
                        (rules, dnsFilter) -> PocketVpnService.candidateAccepted(this, rules, dnsFilter));
                handler.post(() -> {
                    btnDnsFilterUpdate.setEnabled(true);
                    btnDnsFilterUpdate.setText("拉取增强包");
                    renderDnsFilterCard();
                    Toast.makeText(this, "已更新增强规则包（" + entries + " 条）", Toast.LENGTH_SHORT).show();
                    if (store.isDnsFilterEnabled() && ProxyState.get().getStatus() == ProxyState.Status.CONNECTED) {
                        PocketVpnService.reload(this);
                    }
                });
            } catch (IOException error) {
                String msg = error.getMessage() == null ? "网络不可达" : error.getMessage();
                handler.post(() -> {
                    btnDnsFilterUpdate.setEnabled(true);
                    btnDnsFilterUpdate.setText("拉取增强包");
                    Toast.makeText(this, "拉取失败：" + msg, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void confirmClearAdsRuleSet() {
        new AlertDialog.Builder(this)
                .setTitle("清除增强规则包")
                .setMessage("清除后将仅保留内置保守追踪域列表（不会影响核心分流规则库）。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除", (d, w) -> {
                    if (btnDnsFilterClear != null) {
                        btnDnsFilterClear.setEnabled(false);
                    }
                    workers.execute(() -> {
                        ProxyRulesStore store = new ProxyRulesStore(this);
                        store.clearAdsRuleSet();
                        handler.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (btnDnsFilterClear != null) {
                                btnDnsFilterClear.setEnabled(true);
                            }
                            renderDnsFilterCard();
                            if (store.isDnsFilterEnabled() && ProxyState.get().getStatus() == ProxyState.Status.CONNECTED) {
                                PocketVpnService.reload(this);
                            }
                            Toast.makeText(this, "已清除增强规则包", Toast.LENGTH_SHORT).show();
                        });
                    });
                })
                .show();
    }

    private void showDnsWhitelistDialog() {
        ProxyRulesStore store = new ProxyRulesStore(this);
        EditText input = new EditText(this);
        input.setHint("每行一个域名，如 example.com");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(4);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setText(store.getDnsFilterWhitelistRaw());
        input.setPadding(dp(16), dp(12), dp(16), dp(12));
        new AlertDialog.Builder(this)
                .setTitle("DNS 过滤放行白名单")
                .setMessage("命中白名单的域名会跳过拦截，继续按正常规则/全局/直连分流。")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    store.setDnsFilterWhitelistRaw(input.getText().toString());
                    renderDnsFilterCard();
                    if (store.isDnsFilterEnabled() && ProxyState.get().getStatus() == ProxyState.Status.CONNECTED) {
                        PocketVpnService.reload(this);
                    }
                    Toast.makeText(this, "已保存白名单", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private void renderTrafficAlertCard() {
        if (tvTrafficAlertStatus == null || tvTrafficAlertHistory == null) return;
        tvTrafficAlertStatus.setText(TrafficAlertMonitor.summaryLine(this));
        List<TrafficAlertMonitor.AlertRecord> alerts = TrafficAlertMonitor.getRecentAlerts();
        if (alerts.isEmpty()) {
            tvTrafficAlertHistory.setText("暂无告警记录（同类速率告警冷却 15 分钟）。");
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < alerts.size(); i++) {
                if (i > 0) sb.append('\n');
                sb.append("• ").append(alerts.get(i).formatLine());
            }
            tvTrafficAlertHistory.setText(sb.toString());
        }
    }

    private void showTrafficAlertConfigDialog() {
        TrafficAlertMonitor.Settings cur = TrafficAlertMonitor.loadSettings(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));

        EditText etUp = addNumericField(box, "持续上行阈值（MB/s，0 关闭）", cur.upThresholdMbPerSec);
        EditText etDown = addNumericField(box, "持续下行阈值（MB/s，0 关闭）", cur.downThresholdMbPerSec);
        EditText etSession = addNumericField(box, "单次连接累计上限（MB，0 关闭）", cur.sessionLimitMb);
        EditText etSustain = addNumericField(box, "超限持续秒数（2~60 秒）", cur.sustainSeconds);

        new AlertDialog.Builder(this)
                .setTitle("流量异常告警阈值")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    TrafficAlertMonitor.Settings next = new TrafficAlertMonitor.Settings(
                            TrafficAlertMonitor.isEnabled(this),
                            parseNonNegInt(etUp.getText().toString(), cur.upThresholdMbPerSec),
                            parseNonNegInt(etDown.getText().toString(), cur.downThresholdMbPerSec),
                            parseNonNegInt(etSession.getText().toString(), cur.sessionLimitMb),
                            parseNonNegInt(etSustain.getText().toString(), cur.sustainSeconds));
                    TrafficAlertMonitor.saveSettings(this, next);
                    renderTrafficAlertCard();
                    Toast.makeText(this, "已更新阈值，即时生效", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private EditText addNumericField(LinearLayout parent, String label, int value) {
        TextView tv = text(label, muted, 12, false);
        tv.setPadding(0, dp(8), 0, dp(2));
        parent.addView(tv);
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setSingleLine(true);
        et.setText(String.valueOf(value));
        parent.addView(et);
        return et;
    }

    private static int parseNonNegInt(String raw, int fallback) {
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private LinearLayout createExitCol(String title, int color) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), dp(10), dp(12), dp(10));
        col.setBackground(ToolUi.fill(Color.argb(14, 128, 128, 128), dp(12), Color.TRANSPARENT, 0));
        col.addView(text(title, color, 12, true));
        TextView ip = text("未探测", ink, 13.5f, true);
        ip.setPadding(0, dp(4), 0, dp(2));
        col.addView(ip);
        col.addView(text("点击右上角开始对比", muted, 11, false));
        return col;
    }

    private void runRuleSimulation(boolean withLiveDns) {
        String raw = etRuleTarget.getText().toString().trim();
        if (raw.isEmpty()) {
            Toast.makeText(this, "请先输入域名、网址或 IP", Toast.LENGTH_SHORT).show();
            return;
        }
        ProxyState.Mode mode = ProxyState.get().getMode();
        tvRuleSimResult.setText(withLiveDns ? "正在加载规则并实测国内 DNS (223.5.5.5)…" : "正在推演分流规则…");
        workers.execute(() -> {
            ProxyRules rules = new ProxyRulesStore(this).load();
            if (!withLiveDns) {
                try {
                    ProxyRules.Decision dec = ProxyRules.simulate(rules, raw, mode.coreValue);
                    String out = formatDecision(dec, null);
                    handler.post(() -> tvRuleSimResult.setText(out));
                } catch (IllegalArgumentException ex) {
                    handler.post(() -> tvRuleSimResult.setText("输入错误：" + ex.getMessage()));
                }
                return;
            }
            String host = ProxyRules.normalizeHost(raw);
            if (host.isEmpty()) {
                handler.post(() -> tvRuleSimResult.setText("请输入有效的域名、网址或 IP"));
                return;
            }
            diagnostics.resolveDomainForSimulation(host, dns -> {
                workers.execute(() -> {
                    try {
                        String ip = (dns.directDnsIp != null && !dns.directDnsIp.isEmpty()) ? dns.directDnsIp : dns.systemDnsIp;
                        ProxyRules.Decision dec = ProxyRules.simulate(rules, raw, mode.coreValue, ip.isEmpty() ? null : ip);
                        String out = formatDecision(dec, dns);
                        handler.post(() -> tvRuleSimResult.setText(out));
                    } catch (IllegalArgumentException ex) {
                        handler.post(() -> tvRuleSimResult.setText("输入错误：" + ex.getMessage()));
                    }
                });
            });
        });
    }

    private String formatDecision(ProxyRules.Decision d, ProxyDiagnostics.DnsResolveResult dns) {
        StringBuilder sb = new StringBuilder();
        sb.append("目标：").append(d.host).append("\n");
        sb.append("最终出站：").append(d.proxied() ? "走代理隧道 (proxy)" : "本机直连 (direct)").append("\n");
        sb.append("DNS 解析：").append(d.dnsLabel()).append("\n");
        sb.append("命中依据：").append(d.rule).append("\n");
        if (dns != null) {
            sb.append("国内 DNS (223.5.5.5)：")
                    .append(dns.directDnsIp.isEmpty() ? "超时/无记录" : dns.directDnsIp + " (" + dns.directDnsMs + " ms)")
                    .append("\n系统 DNS：")
                    .append(dns.systemDnsIp.isEmpty() ? "失败" : dns.systemDnsIp + " (" + dns.systemDnsMs + " ms)")
                    .append("\n");
        }
        sb.append("\n判定链路：");
        for (String step : d.steps) {
            sb.append("\n• ").append(step);
        }
        if (d.needsResolve && dns == null) {
            sb.append("\n\n提示：点击「实测国内 DNS 精算」可进一步确认是否落入 CN 直连网段。");
        }
        return sb.toString();
    }

    private void runDualExitProbe() {
        btnDualExit.setEnabled(false);
        btnDualExit.setText("探测中…");
        tvDirectExitIp.setText("探测中…");
        tvDirectExitMeta.setText("通过物理网卡发起请求");
        tvProxyExitIp.setText("探测中…");
        tvProxyExitMeta.setText("通过代理通道发起请求");

        diagnostics.probeDualExits(result -> {
            btnDualExit.setEnabled(true);
            btnDualExit.setText("重新对比");
            tvDirectExitIp.setText(result.direct.ip);
            tvDirectExitMeta.setText((result.direct.location.isEmpty() ? "" : result.direct.location + " · ")
                    + (result.direct.latencyMs > 0 ? result.direct.latencyMs + " ms" : "不可达"));
            tvProxyExitIp.setText(result.proxy.ip);
            tvProxyExitMeta.setText((result.proxy.location.isEmpty() ? "" : result.proxy.location + " · ")
                    + (result.proxy.latencyMs > 0 ? result.proxy.latencyMs + " ms" : "未连接/不可达"));
        });
    }

    private void runSiteMatrixProbe() {
        btnSiteMatrix.setEnabled(false);
        btnSiteMatrix.setText("探测中…");
        siteMatrixContainer.removeAllViews();
        siteMatrixContainer.addView(text("正在并发握手 6 大代表站点…", muted, 12, false));

        ProxyState.Mode mode = ProxyState.get().getMode();
        workers.execute(() -> {
            ProxyRules rules = new ProxyRulesStore(this).load();
            diagnostics.probeSiteMatrix(rules, mode, list -> {
                btnSiteMatrix.setEnabled(true);
                btnSiteMatrix.setText("重新探测");
                siteMatrixContainer.removeAllViews();
                for (ProxyDiagnostics.SiteProbeResult item : list) {
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), dp(8), dp(10), dp(8));
                    row.setBackground(ToolUi.fill(Color.argb(12, 128, 128, 128), dp(10), Color.TRANSPARENT, 0));

                    LinearLayout left = new LinearLayout(this);
                    left.setOrientation(LinearLayout.VERTICAL);
                    left.addView(text(item.name + "  [" + item.expectedRoute + "]", ink, 13, true));
                    left.addView(text(item.host, muted, 11, false));
                    row.addView(left, new LinearLayout.LayoutParams(0, -2, 1));

                    String status = item.ok
                            ? "HTTP " + item.statusCode + " · " + item.latencyMs + " ms"
                            : "连接失败/超时";
                    int color = !item.ok ? COLOR_RED : (item.latencyMs < 300 ? COLOR_GREEN : COLOR_AMBER);
                    row.addView(text(status, color, 12, true));

                    LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
                    rLp.setMargins(0, 0, 0, dp(6));
                    siteMatrixContainer.addView(row, rLp);
                }
            });
        });
    }

    private void triggerManualRulesUpdate() {
        btnRulesUpdate.setEnabled(false);
        btnRulesUpdate.setText("更新中…");
        UpdateManager.get().check(this, true, (hasUpdate, message) -> {
            if (isFinishing() || isDestroyed()) return;
            btnRulesUpdate.setEnabled(true);
            btnRulesUpdate.setText("更新规则");
            renderRulesStatus();
        });
    }

    private void confirmResetRulesToBuiltIn() {
        new AlertDialog.Builder(this)
                .setTitle("恢复内置兜底规则")
                .setMessage("将清除云端缓存并切回随包内置的 Mihomo Geo (.srs) 核心包（private / cn / geolocation-!cn），确认继续？")
                .setPositiveButton("恢复兜底", (d, w) -> {
                    btnRulesReset.setEnabled(false);
                    workers.execute(() -> {
                        boolean ok = new ProxyRulesStore(this).resetToBuiltIn();
                        handler.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            btnRulesReset.setEnabled(true);
                            renderRulesStatus();
                            if (ok) {
                                if (ProxyState.get().getMode() == ProxyState.Mode.RULE) {
                                    PocketVpnService.reload(this);
                                }
                                Toast.makeText(this, "已恢复随包内置核心规则", Toast.LENGTH_SHORT).show();
                            } else {
                                Toast.makeText(this, "恢复兜底失败，请重试", Toast.LENGTH_SHORT).show();
                            }
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------- 5. 订阅增改删、本地导入与剪贴板

    private void showAddSubscriptionChooser() {
        String[] choices = {
                "添加订阅链接 / 粘贴节点文本",
                "导入本地节点文件 (.txt / .yaml / .json)"
        };
        new AlertDialog.Builder(this)
                .setTitle("添加节点来源")
                .setItems(choices, (d, which) -> {
                    if (which == 0) showSubscriptionEditorDialog(null);
                    else launchLocalFilePicker("");
                })
                .show();
    }

    private void launchLocalFilePicker(String replaceSubId) {
        pendingLocalReplaceSubId = replaceSubId == null ? "" : replaceSubId;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "text/*", "application/json", "application/x-yaml", "text/yaml", "application/octet-stream"
        });
        try {
            startActivityForResult(intent, REQ_IMPORT_LOCAL_FILE);
        } catch (RuntimeException error) {
            pendingLocalReplaceSubId = "";
            Toast.makeText(this, "未找到可用的系统文件选择器", Toast.LENGTH_LONG).show();
        }
    }

    private void handleLocalFileImport(Uri uri, String replaceSubId) {
        String fileName = queryDisplayName(uri);
        Toast.makeText(this, "正在读取「" + fileName + "」…", Toast.LENGTH_SHORT).show();
        workers.execute(() -> {
            String content;
            try {
                content = readUriTextBounded(uri);
            } catch (IOException error) {
                String msg = error.getMessage() == null ? "读取文件失败" : error.getMessage();
                handler.post(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                return;
            }
            ProxyProfileManager.LocalImportResult result =
                    profileManager.importLocalNodes(replaceSubId, null, fileName, content);
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (result.ok) {
                    invalidateHeroProtoCache();
                    ProxyProfileManager.Node current =
                            profileManager.resolveSelectedNode(ProxyState.get().getSelectedProxy());
                    if (current == null && !result.firstUsableName.isEmpty()) {
                        for (ProxyProfileManager.Node node : profileManager.getEnabledNodes()) {
                            if (result.firstUsableKey.equals(node.uniqueKey())) {
                                profileManager.rememberSelectedNode(node);
                                break;
                            }
                        }
                        ProxyState.get().setSelectedProxy(result.firstUsableName, this);
                    } else if (replaceSubId != null && !replaceSubId.isEmpty()
                            && current != null && replaceSubId.equals(current.subId)) {
                        PocketVpnService.reload(this);
                    }
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                }
                renderSubscriptions();
                renderNodes();
                refreshHeroHeader();
            });
        });
    }

    private String queryDisplayName(Uri uri) {
        if (uri == null) return "nodes.txt";
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.trim().isEmpty()) return name.trim();
                }
            }
        } catch (RuntimeException ignored) { }
        String segment = uri.getLastPathSegment();
        if (segment != null && !segment.trim().isEmpty()) {
            int slash = segment.lastIndexOf('/');
            return slash >= 0 ? segment.substring(slash + 1) : segment;
        }
        return "nodes.txt";
    }

    private String readUriTextBounded(Uri uri) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开所选文件");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > MAX_LOCAL_FILE_BYTES) {
                    throw new IOException("文件超过 8 MB 上限，无法导入");
                }
                out.write(buf, 0, n);
            }
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        }
    }

    private void showRenameLocalGroupDialog(ProxyProfileManager.Subscription sub) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(6));
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(sub.name);
        et.setTextColor(ink);
        et.setHint("分组名称");
        box.addView(et);
        new AlertDialog.Builder(this)
                .setTitle("重命名本地分组")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    String name = et.getText().toString().trim();
                    if (name.isEmpty()) {
                        Toast.makeText(this, "分组名称不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (profileManager.renameSubscription(sub.id, name)) {
                        renderSubscriptions();
                        renderNodes();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void importFromClipboard() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm == null || !cm.hasPrimaryClip()) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            Toast.makeText(this, "剪贴板无文本内容", Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence cs = clip.getItemAt(0).coerceToText(this);
        String raw = cs == null ? "" : cs.toString().trim();
        if (raw.isEmpty()) {
            Toast.makeText(this, "剪贴板无有效文本", Toast.LENGTH_SHORT).show();
            return;
        }
        String autoName = raw.startsWith("http://") || raw.startsWith("https://")
                ? "剪贴板订阅" : "剪贴板节点";
        showSubscriptionEditorDialog(new ProxyProfileManager.Subscription("", autoName, raw));
    }

    private void showSubscriptionEditorDialog(ProxyProfileManager.Subscription editing) {
        boolean isExisting = editing != null && editing.id != null && !editing.id.isEmpty();
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(14), dp(20), dp(10));

        EditText etName = new EditText(this);
        etName.setHint("订阅名称 (例如: 主力节点)");
        etName.setTextColor(ink);
        etName.setTextSize(14);
        if (editing != null) etName.setText(editing.name);
        layout.addView(etName);

        EditText etUrl = new EditText(this);
        etUrl.setHint("HTTP(S) 订阅链接，或直接粘贴 vless/vmess/trojan/ss/hy2 节点链接（可多行）");
        etUrl.setTextColor(ink);
        etUrl.setTextSize(13.5f);
        etUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etUrl.setSingleLine(false);
        etUrl.setMinLines(3);
        etUrl.setMaxLines(6);
        if (editing != null) etUrl.setText(editing.url);
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(-1, -2);
        urlLp.setMargins(0, dp(10), 0, 0);
        layout.addView(etUrl, urlLp);

        new AlertDialog.Builder(this)
                .setTitle(isExisting ? "编辑订阅/节点" : "添加订阅/节点")
                .setView(layout)
                .setPositiveButton(isExisting ? "保存并刷新" : "添加并导入", (dialog, which) -> {
                    String name = etName.getText().toString().trim();
                    String url = etUrl.getText().toString().trim();
                    if (url.isEmpty()) {
                        Toast.makeText(this, "订阅地址或节点链接不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (isExisting) {
                        if (profileManager.updateSubscription(editing.id, name, url)) {
                            renderSubscriptions();
                            for (ProxyProfileManager.Subscription s : profileManager.getSubscriptions()) {
                                if (editing.id.equals(s.id)) {
                                    syncSingleSubscription(s);
                                    break;
                                }
                            }
                        }
                    } else {
                        profileManager.addSubscription(name, url);
                        renderSubscriptions();
                        List<ProxyProfileManager.Subscription> list = profileManager.getSubscriptions();
                        if (!list.isEmpty()) {
                            syncSingleSubscription(list.get(list.size() - 1));
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDeleteSubscription(ProxyProfileManager.Subscription s) {
        new AlertDialog.Builder(this)
                .setTitle("删除订阅")
                .setMessage("确定要删除订阅「" + s.name + "」及其全部节点吗？")
                .setPositiveButton("删除", (d, w) -> {
                    ProxyProfileManager.Node current =
                            profileManager.resolveSelectedNode(ProxyState.get().getSelectedProxy());
                    boolean removedSelection = current != null && s.id.equals(current.subId);
                    if (s.id.equals(activeSubFilter)) activeSubFilter = "";
                    profileManager.removeSubscription(s.id);
                    invalidateHeroProtoCache();
                    reconcileSelection(removedSelection);
                    renderSubscriptions();
                    renderNodes();
                    refreshHeroHeader();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void syncSingleSubscription(ProxyProfileManager.Subscription sub) {
        Toast.makeText(this, "正在导入「" + sub.name + "」…", Toast.LENGTH_SHORT).show();
        workers.execute(() -> {
            boolean ok = profileManager.fetchAndParseSubscription(sub);
            handler.post(() -> {
                invalidateHeroProtoCache();
                if (ok) {
                    Toast.makeText(this, "「" + sub.name + "」导入成功 (" + sub.nodeCount + " 个节点)", Toast.LENGTH_SHORT).show();
                    if (profileManager.resolveSelectedNode(ProxyState.get().getSelectedProxy()) == null) {
                        for (ProxyProfileManager.Node node : profileManager.getEnabledNodes()) {
                            if (node.usable()) {
                                profileManager.rememberSelectedNode(node);
                                ProxyState.get().setSelectedProxy(node.name, this);
                                break;
                            }
                        }
                    }
                    PocketVpnService.reload(this);
                } else {
                    String error = profileManager.getLastError();
                    Toast.makeText(this, error == null ? "订阅更新失败，已保留原节点" : error, Toast.LENGTH_LONG).show();
                }
                renderSubscriptions();
                renderNodes();
                refreshHeroHeader();
            });
        });
    }

    private void syncAllSubscriptions() {
        List<ProxyProfileManager.Subscription> subs = profileManager.getSubscriptions();
        if (subs.isEmpty()) {
            Toast.makeText(this, "暂无订阅，请先点击「+ 添加」", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "正在并发拉取启用中的远程订阅…", Toast.LENGTH_SHORT).show();
        workers.execute(() -> {
            ProxyProfileManager.BatchSyncResult res = profileManager.syncAllEnabledSubscriptions();
            handler.post(() -> {
                invalidateHeroProtoCache();
                if (res.attempted == 0 && res.skippedLocal > 0) {
                    Toast.makeText(this, "当前仅有本地文件分组，如需更新请点击「重选文件」", Toast.LENGTH_SHORT).show();
                } else {
                    String extra = res.skippedLocal > 0 ? "（已跳过 " + res.skippedLocal + " 个本地分组）" : "";
                    Toast.makeText(this, "更新完成：成功 " + res.succeeded + " / " + res.attempted + extra, Toast.LENGTH_SHORT).show();
                }
                if (res.succeeded > 0) {
                    if (profileManager.resolveSelectedNode(ProxyState.get().getSelectedProxy()) == null) {
                        for (ProxyProfileManager.Node node : profileManager.getEnabledNodes()) {
                            if (node.usable()) {
                                profileManager.rememberSelectedNode(node);
                                ProxyState.get().setSelectedProxy(node.name, this);
                                break;
                            }
                        }
                    }
                    PocketVpnService.reload(this);
                }
                renderSubscriptions();
                renderNodes();
                refreshHeroHeader();
            });
        });
    }

    /** 脱敏展示订阅源：区分本地文件、域名主机与手动文本，绝不把携带 token 的完整 URL 明文印在界面卡片上。 */
    private static String summarizeSource(ProxyProfileManager.Subscription sub) {
        if (sub == null) return "未知来源";
        if (sub.isLocalFile()) {
            String file = sub.localFileName();
            return file.isEmpty() ? "本地节点文件" : "本地节点文件 · " + file;
        }
        String raw = sub.url;
        if (raw == null || raw.trim().isEmpty()) return "未知来源";
        String trimmed = raw.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            try {
                URL u = new URL(trimmed);
                return u.getHost() != null && !u.getHost().isEmpty() ? u.getHost() : "HTTP 订阅";
            } catch (Exception ignored) {
                return "HTTP 订阅";
            }
        }
        return "手动节点/配置";
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, "已复制" + label, Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------- 6. 连接控制与状态联动

    private void reconcileSelection(boolean removedSelection) {
        ProxyState state = ProxyState.get();
        ProxyProfileManager.Node resolved = profileManager.resolveSelectedNode(state.getSelectedProxy());
        if (resolved != null && !removedSelection) return;

        ProxyProfileManager.Node replacement = pickReplacementNode(profileManager.getEnabledNodes());
        if (replacement == null) {
            replacement = pickReplacementNode(profileManager.getNodes());
        }
        boolean activeTunnel = state.getStatus() == ProxyState.Status.CONNECTED
                || state.getStatus() == ProxyState.Status.CONNECTING;
        if (replacement == null) {
            profileManager.rememberSelectedNode(null);
            invalidateHeroProtoCache();
            if (state.getMode() != ProxyState.Mode.DIRECT && activeTunnel) {
                PocketVpnService.stop(this);
                Toast.makeText(this, "已无可用节点，代理已断开", Toast.LENGTH_SHORT).show();
            }
            if (!"未选择节点".equals(state.getSelectedProxy())) {
                state.restoreSelection(state.getMode(), "未选择节点", this);
            }
            return;
        }

        profileManager.rememberSelectedNode(replacement);
        invalidateHeroProtoCache();
        if (state.getMode() != ProxyState.Mode.DIRECT && activeTunnel) {
            state.setSelectedNode(replacement.name, replacement, this);
            Toast.makeText(this, "原节点已移除，已自动切换至「" + replacement.name + "」", Toast.LENGTH_SHORT).show();
        } else {
            state.restoreSelection(state.getMode(), replacement.name, this);
        }
    }

    private static ProxyProfileManager.Node pickReplacementNode(List<ProxyProfileManager.Node> pool) {
        ProxyProfileManager.Node bestDelayed = null;
        int bestDelay = Integer.MAX_VALUE;
        ProxyProfileManager.Node firstUsable = null;
        for (ProxyProfileManager.Node node : pool) {
            if (node == null || !node.usable()) continue;
            if (firstUsable == null) firstUsable = node;
            if (node.delayMs > 0 && node.delayMs < bestDelay) {
                bestDelay = node.delayMs;
                bestDelayed = node;
            }
        }
        return bestDelayed != null ? bestDelayed : firstUsable;
    }

    private void toggleConnection() {
        ProxyState.Status status = ProxyState.get().getStatus();
        if (status == ProxyState.Status.DISCONNECTING) return;
        if (status == ProxyState.Status.CONNECTED || status == ProxyState.Status.CONNECTING) {
            PocketVpnService.stop(this);
        } else {
            if (ProxyState.get().getMode() != ProxyState.Mode.DIRECT
                    && profileManager.resolveSelectedNode(ProxyState.get().getSelectedProxy()) == null) {
                ProxyProfileManager.Node fallback = pickReplacementNode(profileManager.getEnabledNodes());
                if (fallback == null) fallback = pickReplacementNode(profileManager.getNodes());
                if (fallback == null) {
                    Toast.makeText(this, "请先添加订阅或导入可用节点后再启动代理", Toast.LENGTH_LONG).show();
                    return;
                }
                profileManager.rememberSelectedNode(fallback);
                ProxyState.get().setSelectedProxy(fallback.name, this);
            }
            Intent vpnPrepareIntent = VpnService.prepare(this);
            if (vpnPrepareIntent != null) {
                cn.xianhua.pocketkit.UiLifecycle.startActivityForResultSafe(
                        this,
                        vpnPrepareIntent,
                        REQ_VPN_PERMISSION,
                        null,
                        ex -> {
                            ProxyState.get().setError(ex.getMessage());
                            ProxyState.get().refreshStatus();
                            Toast.makeText(this, ex.getMessage(), Toast.LENGTH_LONG).show();
                        });
            } else {
                PocketVpnService.start(this);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                PocketVpnService.start(this);
            } else {
                ProxyState.get().setError("已取消 VPN 授权，未连接");
                ProxyState.get().refreshStatus();
                Toast.makeText(this, "已取消 VPN 授权", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_IMPORT_LOCAL_FILE) {
            String replaceSubId = pendingLocalReplaceSubId;
            pendingLocalReplaceSubId = "";
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                handleLocalFileImport(data.getData(), replaceSubId);
            }
        }
    }

    private void updateDot(ProxyState.Status status) {
        int color;
        switch (status) {
            case CONNECTED: color = COLOR_GREEN; break;
            case CONNECTING:
            case DISCONNECTING: color = COLOR_AMBER; break;
            default: color = COLOR_GRAY; break;
        }
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(color);
        statusBadge.setBackground(shape);
    }

    private void invalidateHeroProtoCache() {
        heroProtoCacheValid = false;
    }

    private void refreshHeroHeader() {
        ProxyState st = ProxyState.get();
        ProxyState.Status status = st.getStatus();
        String modeLabel = st.getMode().label;
        if (status == ProxyState.Status.CONNECTED && st.getConnectedSinceMs() > 0) {
            long dur = System.currentTimeMillis() - st.getConnectedSinceMs();
            tvStatusTitle.setText(modeLabel + " · " + ProxyState.formatDuration(dur));
        } else {
            tvStatusTitle.setText(modeLabel);
        }

        if (st.getMode() == ProxyState.Mode.DIRECT) {
            tvProtocolBadge.setVisibility(View.GONE);
            return;
        }
        String selected = st.getSelectedProxy();
        if (ProxyConfig.AUTO_SELECT_NAME.equals(selected)) {
            tvProtocolBadge.setText("URLTest · 自动择优与故障切换");
            tvProtocolBadge.setVisibility(View.VISIBLE);
            return;
        }
        String cacheKey = selected + "|" + profileManager.getRememberedNodeKey();
        if (!heroProtoCacheValid || !cacheKey.equals(cachedHeroNodeKey)) {
            ProxyProfileManager.Node node = profileManager.resolveSelectedNode(selected);
            cachedHeroProto = (node != null && node.usable())
                    ? ProxyConfig.describeOutbound(node.outboundJson) : "";
            cachedHeroNodeKey = cacheKey;
            heroProtoCacheValid = true;
        }
        if (cachedHeroProto.isEmpty()) {
            tvProtocolBadge.setVisibility(View.GONE);
        } else {
            tvProtocolBadge.setText(cachedHeroProto);
            tvProtocolBadge.setVisibility(View.VISIBLE);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        isStarted = true;
        reconcileSelection(false);
        ProxyState.get().addListener(this);
        if (ProxyState.get().getStatus() == ProxyState.Status.CONNECTED) {
            OutboundIpDetector.refresh();
            handler.removeCallbacks(durationTicker);
            handler.post(durationTicker);
        }
        renderRulesStatus();
        renderBypassButton();
        refreshHeroHeader();
        refreshSpeedRouteHint();
    }

    @Override
    protected void onStop() {
        isStarted = false;
        handler.removeCallbacks(durationTicker);
        ProxyState.get().removeListener(this);
        // 切入后台立即急停带宽测速，严防后台偷跑流量
        if (speedTestEngine != null && speedTestEngine.isRunning()) {
            speedTestEngine.stop();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (nodeTester != null) nodeTester.release();
        if (speedTestEngine != null) speedTestEngine.release();
        if (diagnostics != null) diagnostics.release();
        super.onDestroy();
    }

    @Override
    public void onStatusChanged(ProxyState.Status status) {
        handler.post(() -> {
            if (!isStarted) return;
            updateDot(status);
            btnMainToggle.setEnabled(status != ProxyState.Status.DISCONNECTING);
            handler.removeCallbacks(durationTicker);
            switch (status) {
                case CONNECTED:
                    tvStatusSubtitle.setText("已连接 · " + ProxyState.get().getSelectedProxy());
                    btnMainToggle.setText("断开");
                    btnMainToggle.setTextColor(ToolUi.onAccentColor(COLOR_RED));
                    btnMainToggle.setBackground(ToolUi.ripple(this, COLOR_RED, dp(14), Color.TRANSPARENT, 0));
                    if (isStarted) handler.post(durationTicker);
                    break;
                case CONNECTING:
                    tvStatusSubtitle.setText("正在建立代理隧道…");
                    btnMainToggle.setText("取消");
                    btnMainToggle.setTextColor(ToolUi.onAccentColor(COLOR_AMBER));
                    btnMainToggle.setBackground(ToolUi.ripple(this, COLOR_AMBER, dp(14), Color.TRANSPARENT, 0));
                    break;
                case DISCONNECTING:
                    tvStatusSubtitle.setText("正在断开…");
                    btnMainToggle.setText("断开中");
                    break;
                default:
                    tvStatusSubtitle.setText(ProxyState.get().getLastError().isEmpty()
                            ? "未连接 · 点击右侧启动" : ProxyState.get().getLastError());
                    btnMainToggle.setText("启动");
                    btnMainToggle.setTextColor(ToolUi.onAccentColor(accent));
                    btnMainToggle.setBackground(ToolUi.ripple(this, accent, dp(14), Color.TRANSPARENT, 0));
                    break;
            }
            refreshHeroHeader();
            refreshSpeedRouteHint();
        });
    }

    @Override
    public void onTrafficUpdated(long uploadSpeedBps, long downloadSpeedBps, long totalUpload, long totalDownload) {
        handler.post(() -> {
            tvTrafficSpeed.setText("↑ " + ProxyState.formatSpeed(uploadSpeedBps) + "  ↓ " + ProxyState.formatSpeed(downloadSpeedBps));
            long peakDown = ProxyState.get().getPeakDownloadBps();
            tvTrafficTotal.setText("本次累计: " + ProxyState.formatBytes(totalUpload + totalDownload)
                    + " · 峰值 ↓ " + ProxyState.formatSpeed(peakDown));
            if (currentTab == 2) renderTrafficAlertCard();
        });
    }

    @Override
    public void onOutboundIpUpdated(String ip, String location) {
        handler.post(() -> {
            if (location.isEmpty()) tvOutboundIp.setText("出口 IP: " + ip);
            else tvOutboundIp.setText("出口 IP: " + ip + " (" + location + ")");
        });
    }

    @Override
    public void onModeChanged(ProxyState.Mode mode) {
        handler.post(() -> {
            renderModeButtons();
            refreshHeroHeader();
            refreshSpeedRouteHint();
        });
    }

    @Override
    public void onSelectedProxyChanged(String proxyName) {
        handler.post(() -> {
            invalidateHeroProtoCache();
            renderNodes();
            refreshHeroHeader();
            refreshSpeedRouteHint();
        });
    }
}
