package cn.xianhua.pocketkit.proxy;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import cn.xianhua.pocketkit.ToolUi;

/**
 * 嵌入主页面的紧凑型代理快捷控制卡片，支持一键开关、折叠/展开、模式切换、实时吞吐概览与测速台直达。
 */
public final class ProxyQuickPanel extends LinearLayout implements ProxyState.StateListener {
    public static final int REQ_VPN_PERMISSION = 2048;

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int ink, muted, surface, accent, outline;

    private View statusDot;
    private TextView statusText;
    private TextView expandBtn;
    private LinearLayout detailsContainer;
    private TextView ipText;
    private Switch toggleSwitch;
    private TextView btnRule, btnGlobal, btnDirect;
    private TextView speedText;
    private TextView totalText;

    private boolean expanded = false;
    private boolean isUpdatingUi = false;
    private boolean attached = false;
    private boolean windowVisible = false;
    private boolean listenerRegistered = false;

    public ProxyQuickPanel(Activity activity, int ink, int muted, int surface, int accent) {
        super(activity);
        this.activity = activity;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;
        this.outline = ToolUi.relativeLuminance(surface) < 0.30
                ? Color.parseColor("#40516C")
                : Color.parseColor("#D7E0ED");
        initView();
    }

    public boolean isExpanded() {
        return expanded;
    }

    public void setExpanded(boolean nextExpanded) {
        if (this.expanded == nextExpanded) return;
        this.expanded = nextExpanded;
        if (detailsContainer != null) {
            detailsContainer.setVisibility(expanded ? View.VISIBLE : View.GONE);
        }
        if (expandBtn != null) {
            expandBtn.setText(expanded ? "▴" : "▾");
            expandBtn.setContentDescription(expanded ? "收起代理控制面板" : "展开代理控制面板");
        }
        setPadding(dp(14), dp(6), dp(12), dp(expanded ? 12 : 6));
    }

    private void initView() {
        setOrientation(VERTICAL);
        setPadding(dp(14), dp(6), dp(12), dp(6));
        setBackground(ToolUi.fill(surface, dp(18), outline, dp(1)));
        setElevation(dp(2));
        setFocusable(true);

        // 顶部紧凑状态栏（折叠时总高 <= 64dp）：呼吸灯 + 状态文本 + 展开按钮 + 主开关
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setMinimumHeight(dp(48));

        statusDot = new View(activity);
        updateDot(ProxyState.get().getStatus());
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.setMargins(0, 0, dp(8), 0);
        headerRow.addView(statusDot, dotLp);

        statusText = new TextView(activity);
        statusText.setTextColor(ink);
        statusText.setTextSize(14.5f);
        statusText.setTypeface(null, Typeface.BOLD);
        statusText.setSingleLine(true);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        statusText.setGravity(Gravity.CENTER_VERTICAL);
        statusText.setMinHeight(dp(48));
        statusText.setText(ProxyState.get().getMode().label + " · 未连接");
        headerRow.addView(statusText, new LinearLayout.LayoutParams(0, dp(48), 1));

        expandBtn = new TextView(activity);
        expandBtn.setText("▾");
        expandBtn.setTextSize(16);
        expandBtn.setTextColor(muted);
        expandBtn.setGravity(Gravity.CENTER);
        expandBtn.setMinWidth(dp(48));
        expandBtn.setMinHeight(dp(48));
        ToolUi.touch(expandBtn, dp(48));
        expandBtn.setBackground(ToolUi.ripple(activity, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        expandBtn.setContentDescription("展开代理控制面板");
        expandBtn.setOnClickListener(v -> setExpanded(!expanded));
        headerRow.addView(expandBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

        toggleSwitch = new Switch(activity);
        toggleSwitch.setContentDescription("代理总开关");
        toggleSwitch.setMinWidth(dp(48));
        toggleSwitch.setMinHeight(dp(48));
        toggleSwitch.setChecked(ProxyState.get().getStatus() == ProxyState.Status.CONNECTED);
        toggleSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isUpdatingUi) return;
            handleToggle(isChecked);
        });
        headerRow.addView(toggleSwitch, new LinearLayout.LayoutParams(-2, dp(48)));
        addView(headerRow, new LinearLayout.LayoutParams(-1, dp(48)));

        // 可折叠详情区：出口 IP 检测 + 模式切换 + 测速台 + 实时吞吐
        detailsContainer = new LinearLayout(activity);
        detailsContainer.setOrientation(VERTICAL);
        detailsContainer.setVisibility(View.GONE);

        // 分割线
        View div = new View(activity);
        div.setBackgroundColor(Color.argb(24, 128, 128, 128));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, dp(1));
        divLp.setMargins(0, dp(4), 0, dp(2));
        detailsContainer.addView(div, divLp);

        ipText = new TextView(activity);
        ipText.setTextColor(muted);
        ipText.setTextSize(12.5f);
        ipText.setSingleLine(true);
        ipText.setEllipsize(TextUtils.TruncateAt.END);
        ipText.setGravity(Gravity.CENTER_VERTICAL);
        ipText.setMinHeight(dp(48));
        ToolUi.touch(ipText, dp(48));
        ipText.setText("出口 IP: 未检测 (点击检测)");
        ipText.setOnClickListener(v -> OutboundIpDetector.refresh());
        detailsContainer.addView(ipText, new LinearLayout.LayoutParams(-1, dp(48)));

        // 模式切换胶囊 + 测速台快捷胶囊（全部 >= 48dp 触控高度）
        LinearLayout middleRow = new LinearLayout(activity);
        middleRow.setOrientation(HORIZONTAL);
        middleRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout modePill = new LinearLayout(activity);
        modePill.setOrientation(HORIZONTAL);
        modePill.setBackground(ToolUi.fill(Color.argb(24, 128, 128, 128), dp(14), Color.TRANSPARENT, 0));
        modePill.setPadding(dp(2), dp(2), dp(2), dp(2));

        btnRule = createModeButton("规则", ProxyState.Mode.RULE);
        btnGlobal = createModeButton("全局", ProxyState.Mode.GLOBAL);
        btnDirect = createModeButton("直连", ProxyState.Mode.DIRECT);

        modePill.addView(btnRule);
        modePill.addView(btnGlobal);
        modePill.addView(btnDirect);
        middleRow.addView(modePill);

        View spacer = new View(activity);
        middleRow.addView(spacer, new LinearLayout.LayoutParams(0, 0, 1));

        // 直达专业测速台胶囊按钮
        TextView btnSpeedTab = new TextView(activity);
        btnSpeedTab.setText("测速台");
        btnSpeedTab.setTextSize(12.5f);
        btnSpeedTab.setTypeface(null, Typeface.BOLD);
        btnSpeedTab.setTextColor(accent);
        btnSpeedTab.setGravity(Gravity.CENTER);
        btnSpeedTab.setMinWidth(dp(48));
        btnSpeedTab.setMinHeight(dp(48));
        ToolUi.touch(btnSpeedTab, dp(48));
        btnSpeedTab.setPadding(dp(12), 0, dp(12), 0);
        btnSpeedTab.setBackground(ToolUi.ripple(activity, Color.argb(22, Color.red(accent), Color.green(accent), Color.blue(accent)), dp(12), Color.TRANSPARENT, 0));
        btnSpeedTab.setOnClickListener(v -> {
            Intent intent = new Intent(activity, ProxyActivity.class)
                    .putExtra("tool_id", "P01")
                    .putExtra("initial_tab", 1);
            activity.startActivity(intent);
        });
        LinearLayout.LayoutParams speedBtnLp = new LinearLayout.LayoutParams(-2, dp(48));
        speedBtnLp.setMargins(dp(8), 0, 0, 0);
        middleRow.addView(btnSpeedTab, speedBtnLp);
        detailsContainer.addView(middleRow);

        // 实时吞吐与本次流量
        LinearLayout statsRow = new LinearLayout(activity);
        statsRow.setOrientation(HORIZONTAL);
        statsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(-1, -2);
        statsLp.setMargins(0, dp(8), 0, 0);

        speedText = new TextView(activity);
        speedText.setTextColor(accent);
        speedText.setTextSize(12);
        speedText.setTypeface(null, Typeface.BOLD);
        speedText.setSingleLine(true);
        speedText.setText("↑ 0 B/s  ↓ 0 B/s");
        statsRow.addView(speedText, new LinearLayout.LayoutParams(0, -2, 1));

        totalText = new TextView(activity);
        totalText.setTextColor(muted);
        totalText.setTextSize(11.5f);
        totalText.setSingleLine(true);
        totalText.setGravity(Gravity.END);
        totalText.setText("累计: 0 MB · 管理 >");
        statsRow.addView(totalText, new LinearLayout.LayoutParams(-2, -2));

        detailsContainer.addView(statsRow, statsLp);
        addView(detailsContainer);

        // 整卡点击进入代理与测速工作台
        setOnClickListener(v -> {
            Intent intent = new Intent(activity, ProxyActivity.class).putExtra("tool_id", "P01");
            activity.startActivity(intent);
        });

        updateModeButtons(ProxyState.get().getMode());
    }

    private TextView createModeButton(String text, ProxyState.Mode targetMode) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(12.5f);
        tv.setPadding(dp(12), 0, dp(12), 0);
        tv.setMinWidth(dp(48));
        tv.setMinHeight(dp(48));
        ToolUi.touch(tv, dp(48));
        tv.setGravity(Gravity.CENTER);
        tv.setOnClickListener(v -> ProxyState.get().setMode(targetMode, activity));
        return tv;
    }

    private void updateModeButtons(ProxyState.Mode current) {
        int onAccent = ToolUi.onAccentColor(accent);
        btnRule.setBackground(current == ProxyState.Mode.RULE ? ToolUi.fill(accent, dp(12), Color.TRANSPARENT, 0) : null);
        btnRule.setTextColor(current == ProxyState.Mode.RULE ? onAccent : muted);

        btnGlobal.setBackground(current == ProxyState.Mode.GLOBAL ? ToolUi.fill(accent, dp(12), Color.TRANSPARENT, 0) : null);
        btnGlobal.setTextColor(current == ProxyState.Mode.GLOBAL ? onAccent : muted);

        btnDirect.setBackground(current == ProxyState.Mode.DIRECT ? ToolUi.fill(accent, dp(12), Color.TRANSPARENT, 0) : null);
        btnDirect.setTextColor(current == ProxyState.Mode.DIRECT ? onAccent : muted);
    }

    private void updateDot(ProxyState.Status status) {
        int color;
        switch (status) {
            case CONNECTED:
                color = Color.parseColor("#10B981");
                break;
            case CONNECTING:
            case DISCONNECTING:
                color = Color.parseColor("#F59E0B");
                break;
            case DISCONNECTED:
            default:
                color = Color.parseColor("#9CA3AF");
                break;
        }
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(color);
        statusDot.setBackground(shape);
    }

    private void handleToggle(boolean isChecked) {
        if (isChecked) {
            ProxyState.Mode mode = ProxyState.get().getMode();
            if (mode != ProxyState.Mode.DIRECT) {
                ProxyProfileManager profiles = new ProxyProfileManager(activity);
                String selectedName = ProxyState.get().getSelectedProxy();
                ProxyProfileManager.Node resolved = profiles.resolveSelectedNode(selectedName);
                if (resolved == null) {
                    ProxyProfileManager.Node fallback = null;
                    for (ProxyProfileManager.Node n : profiles.getEnabledNodes()) {
                        if (n != null && n.usable()) {
                            fallback = n;
                            break;
                        }
                    }
                    if (fallback == null) {
                        for (ProxyProfileManager.Node n : profiles.getNodes()) {
                            if (n != null && n.usable()) {
                                fallback = n;
                                break;
                            }
                        }
                    }
                    if (fallback == null) {
                        isUpdatingUi = true;
                        toggleSwitch.setChecked(false);
                        isUpdatingUi = false;
                        new AlertDialog.Builder(activity)
                                .setTitle("尚未配置可用节点")
                                .setMessage("当前处于「" + mode.label + "」，需先添加订阅或导入本地节点文件后才能启动代理。")
                                .setPositiveButton("前往配置", (d, w) -> {
                                    Intent intent = new Intent(activity, ProxyActivity.class).putExtra("tool_id", "P01");
                                    activity.startActivity(intent);
                                })
                                .setNegativeButton("取消", null)
                                .show();
                        return;
                    }
                    profiles.rememberSelectedNode(fallback);
                    ProxyState.get().setSelectedProxy(fallback.name, activity);
                }
            }
            Intent vpnPrepareIntent = VpnService.prepare(activity);
            if (vpnPrepareIntent != null) {
                cn.xianhua.pocketkit.UiLifecycle.startActivityForResultSafe(
                        activity,
                        vpnPrepareIntent,
                        REQ_VPN_PERMISSION,
                        null,
                        ex -> {
                            ProxyState.get().setError(ex.getMessage());
                            ProxyState.get().refreshStatus();
                            android.widget.Toast.makeText(activity, ex.getMessage(), android.widget.Toast.LENGTH_LONG).show();
                        });
            } else {
                PocketVpnService.start(activity);
            }
        } else {
            PocketVpnService.stop(activity);
        }
    }

    private void updateListenerRegistration() {
        boolean shouldListen = attached && windowVisible;
        if (shouldListen == listenerRegistered) return;
        listenerRegistered = shouldListen;
        if (shouldListen) {
            ProxyState.get().addListener(this);
            if (ProxyState.get().getStatus() == ProxyState.Status.CONNECTED
                    && ("未检测".equals(ProxyState.get().getOutboundIp()) || "未连接".equals(ProxyState.get().getOutboundIp()))) {
                OutboundIpDetector.refresh();
            }
        } else {
            ProxyState.get().removeListener(this);
            handler.removeCallbacksAndMessages(null);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        windowVisible = getWindowVisibility() == VISIBLE;
        updateListenerRegistration();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == VISIBLE;
        updateListenerRegistration();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        windowVisible = false;
        updateListenerRegistration();
        super.onDetachedFromWindow();
    }

    @Override
    public void onStatusChanged(ProxyState.Status status) {
        handler.post(() -> {
            isUpdatingUi = true;
            toggleSwitch.setEnabled(status != ProxyState.Status.DISCONNECTING);
            updateDot(status);
            switch (status) {
                case CONNECTED:
                    statusText.setText(ProxyState.get().getMode().label + " · 已开启 (" + ProxyState.get().getSelectedProxy() + ")");
                    toggleSwitch.setChecked(true);
                    break;
                case CONNECTING:
                    statusText.setText(ProxyState.get().getMode().label + " · 正在连接...");
                    toggleSwitch.setChecked(true);
                    break;
                case DISCONNECTING:
                    statusText.setText(ProxyState.get().getMode().label + " · 正在断开...");
                    toggleSwitch.setChecked(false);
                    break;
                case DISCONNECTED:
                default:
                    statusText.setText(ProxyState.get().getLastError().isEmpty() ? ProxyState.get().getMode().label + " · 未连接" : ProxyState.get().getLastError());
                    toggleSwitch.setChecked(false);
                    break;
            }
            isUpdatingUi = false;
        });
    }

    @Override
    public void onTrafficUpdated(long uploadSpeedBps, long downloadSpeedBps, long totalUpload, long totalDownload) {
        handler.post(() -> {
            speedText.setText("↑ " + ProxyState.formatSpeed(uploadSpeedBps) + "  ↓ " + ProxyState.formatSpeed(downloadSpeedBps));
            totalText.setText("累计: " + ProxyState.formatBytes(totalUpload + totalDownload) + " · 管理 >");
        });
    }

    @Override
    public void onOutboundIpUpdated(String ip, String location) {
        handler.post(() -> {
            if (location.isEmpty()) {
                ipText.setText("出口 IP: " + ip);
            } else {
                ipText.setText("出口 IP: " + ip + " (" + location + ")");
            }
        });
    }

    @Override
    public void onModeChanged(ProxyState.Mode mode) {
        handler.post(() -> {
            updateModeButtons(mode);
            onStatusChanged(ProxyState.get().getStatus());
        });
    }

    @Override
    public void onSelectedProxyChanged(String proxyName) {
        handler.post(() -> {
            if (ProxyState.get().getStatus() == ProxyState.Status.CONNECTED) {
                statusText.setText(ProxyState.get().getMode().label + " · 已开启 (" + proxyName + ")");
            }
        });
    }

    private int dp(float value) {
        return ToolUi.dp(activity, value);
    }
}
