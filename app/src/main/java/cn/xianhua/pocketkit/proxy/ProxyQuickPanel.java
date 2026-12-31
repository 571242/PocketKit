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
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import cn.xianhua.pocketkit.ToolUi;

/**
 * 嵌入主页面的紧凑型代理快捷控制卡片，支持一键开关、模式切换、实时吞吐概览与测速台直达。
 */
public final class ProxyQuickPanel extends LinearLayout implements ProxyState.StateListener {
    public static final int REQ_VPN_PERMISSION = 2048;

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int ink, muted, surface, accent;

    private View statusDot;
    private TextView statusText;
    private TextView ipText;
    private Switch toggleSwitch;
    private TextView btnRule, btnGlobal, btnDirect;
    private TextView speedText;
    private TextView totalText;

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
        initView();
    }

    private void initView() {
        setOrientation(VERTICAL);
        setPadding(dp(16), dp(14), dp(16), dp(14));
        setBackground(ToolUi.fill(surface, dp(20), Color.TRANSPARENT, 0));
        setFocusable(true);

        // 顶部状态栏：呼吸灯 + 模式/节点状态 + 出口 IP + 主开关
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        statusDot = new View(activity);
        updateDot(ProxyState.get().getStatus());
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.setMargins(0, 0, dp(8), 0);
        headerRow.addView(statusDot, dotLp);

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(VERTICAL);
        statusText = new TextView(activity);
        statusText.setTextColor(ink);
        statusText.setTextSize(15);
        statusText.setTypeface(null, Typeface.BOLD);
        statusText.setSingleLine(true);
        statusText.setText(ProxyState.get().getMode().label + " · 未连接");
        titleCol.addView(statusText);

        ipText = new TextView(activity);
        ipText.setTextColor(muted);
        ipText.setTextSize(12);
        ipText.setSingleLine(true);
        ipText.setText("出口 IP: 未检测 (点击检测)");
        ipText.setOnClickListener(v -> OutboundIpDetector.refresh());
        titleCol.addView(ipText);
        headerRow.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

        toggleSwitch = new Switch(activity);
        toggleSwitch.setChecked(ProxyState.get().getStatus() == ProxyState.Status.CONNECTED);
        toggleSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isUpdatingUi) return;
            handleToggle(isChecked);
        });
        headerRow.addView(toggleSwitch, new LinearLayout.LayoutParams(-2, -2));
        addView(headerRow);

        // 分割线
        View div = new View(activity);
        div.setBackgroundColor(Color.argb(20, 128, 128, 128));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, dp(1));
        divLp.setMargins(0, dp(10), 0, dp(10));
        addView(div, divLp);

        // 中部行：模式切换胶囊 + 测速台快捷胶囊 + 实时速度/流量
        LinearLayout middleRow = new LinearLayout(activity);
        middleRow.setOrientation(HORIZONTAL);
        middleRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout modePill = new LinearLayout(activity);
        modePill.setOrientation(HORIZONTAL);
        modePill.setBackground(ToolUi.fill(Color.argb(24, 128, 128, 128), dp(12), Color.TRANSPARENT, 0));
        modePill.setPadding(dp(2), dp(2), dp(2), dp(2));

        btnRule = createModeButton("规则", ProxyState.Mode.RULE);
        btnGlobal = createModeButton("全局", ProxyState.Mode.GLOBAL);
        btnDirect = createModeButton("直连", ProxyState.Mode.DIRECT);

        modePill.addView(btnRule);
        modePill.addView(btnGlobal);
        modePill.addView(btnDirect);
        middleRow.addView(modePill);

        // 直达专业测速台胶囊按钮
        TextView btnSpeedTab = new TextView(activity);
        btnSpeedTab.setText("测速台");
        btnSpeedTab.setTextSize(11.5f);
        btnSpeedTab.setTypeface(null, Typeface.BOLD);
        btnSpeedTab.setTextColor(accent);
        btnSpeedTab.setPadding(dp(9), dp(5), dp(9), dp(5));
        btnSpeedTab.setBackground(ToolUi.ripple(activity, Color.argb(22, Color.red(accent), Color.green(accent), Color.blue(accent)), dp(10), Color.TRANSPARENT, 0));
        btnSpeedTab.setOnClickListener(v -> {
            Intent intent = new Intent(activity, ProxyActivity.class)
                    .putExtra("tool_id", "P01")
                    .putExtra("initial_tab", 1);
            activity.startActivity(intent);
        });
        LinearLayout.LayoutParams speedBtnLp = new LinearLayout.LayoutParams(-2, -2);
        speedBtnLp.setMargins(dp(8), 0, 0, 0);
        middleRow.addView(btnSpeedTab, speedBtnLp);

        View spacer = new View(activity);
        middleRow.addView(spacer, new LinearLayout.LayoutParams(0, 0, 1));

        // 实时吞吐与本次流量
        LinearLayout statsCol = new LinearLayout(activity);
        statsCol.setOrientation(VERTICAL);
        statsCol.setGravity(Gravity.END);

        speedText = new TextView(activity);
        speedText.setTextColor(accent);
        speedText.setTextSize(11.5f);
        speedText.setTypeface(null, Typeface.BOLD);
        speedText.setText("↑ 0 B/s  ↓ 0 B/s");
        statsCol.addView(speedText);

        totalText = new TextView(activity);
        totalText.setTextColor(muted);
        totalText.setTextSize(11);
        totalText.setText("累计: 0 MB · 管理 >");
        statsCol.addView(totalText);

        middleRow.addView(statsCol);
        addView(middleRow);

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
        tv.setTextSize(12);
        tv.setPadding(dp(9), dp(4), dp(9), dp(4));
        tv.setGravity(Gravity.CENTER);
        tv.setOnClickListener(v -> ProxyState.get().setMode(targetMode, activity));
        return tv;
    }

    private void updateModeButtons(ProxyState.Mode current) {
        btnRule.setBackground(current == ProxyState.Mode.RULE ? ToolUi.fill(accent, dp(10), Color.TRANSPARENT, 0) : null);
        btnRule.setTextColor(current == ProxyState.Mode.RULE ? Color.WHITE : muted);

        btnGlobal.setBackground(current == ProxyState.Mode.GLOBAL ? ToolUi.fill(accent, dp(10), Color.TRANSPARENT, 0) : null);
        btnGlobal.setTextColor(current == ProxyState.Mode.GLOBAL ? Color.WHITE : muted);

        btnDirect.setBackground(current == ProxyState.Mode.DIRECT ? ToolUi.fill(accent, dp(10), Color.TRANSPARENT, 0) : null);
        btnDirect.setTextColor(current == ProxyState.Mode.DIRECT ? Color.WHITE : muted);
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
                activity.startActivityForResult(vpnPrepareIntent, REQ_VPN_PERMISSION);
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
