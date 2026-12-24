package cn.xianhua.pocketkit;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import cn.xianhua.pocketkit.automation.AdSkipController;
import cn.xianhua.pocketkit.automation.JumpReturnController;
import cn.xianhua.pocketkit.device.AppInfoTool;
import cn.xianhua.pocketkit.device.TicketTapService;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class AdSkipToolsActivity extends BaseToolActivity {
    private Switch enabled;
    private TextView serviceState, resultState, diagnostic;
    private EditText exclusions;
    private TextView jrState, jrLogs;
    private Button jrArmBtn;
    private Switch jrRomDialog, jrShareBounce;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable update = new Runnable() {
        public void run() {
            refresh();
            main.postDelayed(this, 750);
        }
    };

    public static boolean supports(String id) { return "C02".equals(id); }
    public static String limitation(String id) { return "通用无障碍开屏跳过：支持倒计时组合、主流广告 SDK 控件与角标跳过，防误触。"; }

    @Override protected void onCreate(Bundle state) {
        getIntent().putExtra("title", "开屏广告跳过");
        super.onCreate(state);
        note("监听 → 匹配 → 点击 → 确认。需同时打开下方开关与系统无障碍服务。通用适配带倒计时跳过、穿山甲/优量汇/快手等主流开屏 SDK 按钮及右上/右下角跳过胶囊。所有处理在本机完成。");
        enabled = new Switch(this);
        enabled.setText("自动跳过开屏广告");
        enabled.setTextColor(ink);
        enabled.setMinHeight(dp(52));
        enabled.setChecked(AdSkipController.isEnabled(this));
        enabled.setOnCheckedChangeListener((b, checked) -> {
            AdSkipController.setEnabled(this, checked);
            refresh();
        });
        body.addView(enabled);
        serviceState = note("");
        resultState = note("");
        resultState.setTextColor(accent);
        button("打开无障碍设置", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        exclusions = field("排除应用包名（每行一个）", "com.example.app");
        exclusions.setText(AdSkipController.exclusions(this));
        button("从已装应用勾选排除", this::pickExcludedApps);
        button("保存排除应用", () -> {
            AdSkipController.setExclusions(this, exclusions.getText().toString());
            show("已保存排除应用");
        });
        note("不会点击系统权限、支付或密码页面，不匹配泛化关闭/叉号。节点点击被拒绝时只对重新确认的目标节点做手势点击；连点器运行时让路。按钮未暴露无障碍节点时会记录未命中，不盲点屏幕。");
        note("如果没有反应：开启后退出这里，重新进入哔哩哔哩或网易云，待广告出现再返回。下方会显示是否收到了事件、规则是否匹配、点击是否被拒绝。更新安装后若仍无事件，请关闭并重新开启系统无障碍服务。");
        diagnostic = note("");
        diagnostic.setTextIsSelectable(true);
        button("复制诊断", () -> {
            ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                    .setPrimaryClip(android.content.ClipData.newPlainText("开屏跳过诊断", AdSkipController.diagnostics(this)));
            show("诊断已复制");
        });
        button("导出诊断", () -> startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "PocketKit-adskip-diagnostic.txt"), 7401));
        buildJumpReturnCard();
        refresh();
    }

    private void buildJumpReturnCard() {
        int outline = Color.parseColor(dark ? "#40516C" : "#D7E0ED");
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(ToolUi.fill(surface, dp(16), outline, dp(1)));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(18);
        body.addView(card, cardLp);

        TextView title = new TextView(this);
        title.setText("分享秒回（防跳出）");
        ToolUi.text(title, ink, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(title);

        TextView desc = new TextView(this);
        desc.setText("复用同一个无障碍服务，平时未武装时零节点遍历。建议在下拉控制中心添加「分享秒回」磁贴，就在当前 App 点一下直接锁定源应用；从这里武装会等你切到目标 App 后再锁定。");
        ToolUi.text(desc, muted, 13);
        desc.setPadding(0, dp(6), 0, dp(6));
        card.addView(desc);

        jrState = new TextView(this);
        ToolUi.text(jrState, accent, 14);
        jrState.setPadding(0, dp(2), 0, dp(8));
        card.addView(jrState);

        jrArmBtn = new Button(this);
        jrArmBtn.setAllCaps(false);
        ToolUi.text(jrArmBtn, surface, 15);
        jrArmBtn.setMinHeight(dp(48));
        jrArmBtn.setStateListAnimator(null);
        jrArmBtn.setBackground(ToolUi.ripple(this, accent, dp(14), Color.TRANSPARENT, 0));
        jrArmBtn.setOnClickListener(v -> {
            if (!TicketTapService.isEnabled()) {
                show("请先打开系统无障碍服务");
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                return;
            }
            JumpReturnController.toggle(this, false);
            refresh();
        });
        card.addView(jrArmBtn, new LinearLayout.LayoutParams(-1, -2));

        String[] modes = {"单次（60 秒，回弹一次即关）", "限时连发（3 分钟）"};
        Spinner modeSpinner = cardSpinner(card, "武装模式", modes, outline);
        modeSpinner.setSelection(JumpReturnController.MODE_BURST.equals(JumpReturnController.getMode(this)) ? 1 : 0);
        modeSpinner.setOnItemSelectedListener(simpleSelected(pos ->
                JumpReturnController.setMode(this, pos == 1 ? JumpReturnController.MODE_BURST : JumpReturnController.MODE_SINGLE)));

        String[] strategies = {"返回键优先（保原页，800ms 后兜底拉回）", "压桌面再拉回（防闪屏/凑离场时长）"};
        Spinner stratSpinner = cardSpinner(card, "回弹策略", strategies, outline);
        stratSpinner.setSelection(JumpReturnController.STRATEGY_HOME_THEN_LAUNCH.equals(JumpReturnController.getStrategy(this)) ? 1 : 0);
        stratSpinner.setOnItemSelectedListener(simpleSelected(pos ->
                JumpReturnController.setStrategy(this, pos == 1
                        ? JumpReturnController.STRATEGY_HOME_THEN_LAUNCH
                        : JumpReturnController.STRATEGY_BACK_THEN_LAUNCH)));

        int[] delayValues = {JumpReturnController.DELAY_FAST_MS, JumpReturnController.DELAY_SAFE_MS, JumpReturnController.DELAY_CONSERVATIVE_MS};
        String[] delayLabels = {"极速 0.3s", "稳妥 1.0s（默认）", "保守 2.5s"};
        Spinner delaySpinner = cardSpinner(card, "离场延迟", delayLabels, outline);
        int curDelay = JumpReturnController.getDelayMs(this);
        delaySpinner.setSelection(curDelay == delayValues[0] ? 0 : (curDelay == delayValues[2] ? 2 : 1));
        delaySpinner.setOnItemSelectedListener(simpleSelected(pos ->
                JumpReturnController.setDelayMs(this, delayValues[Math.max(0, Math.min(2, pos))])));

        jrRomDialog = new Switch(this);
        jrRomDialog.setText("ROM「允许打开」弹窗自动点取消（默认关）");
        jrRomDialog.setTextColor(ink);
        jrRomDialog.setMinHeight(dp(48));
        jrRomDialog.setChecked(JumpReturnController.isAutoCancelRomDialog(this));
        jrRomDialog.setOnCheckedChangeListener((b, checked) -> JumpReturnController.setAutoCancelRomDialog(this, checked));
        card.addView(jrRomDialog);

        jrShareBounce = new Switch(this);
        jrShareBounce.setText("启用系统分享替身入口「拾用·分享秒回」（默认关）");
        jrShareBounce.setTextColor(ink);
        jrShareBounce.setMinHeight(dp(48));
        jrShareBounce.setChecked(JumpReturnController.isShareBounceEnabled(this));
        jrShareBounce.setOnCheckedChangeListener((b, checked) -> {
            JumpReturnController.setShareBounceEnabled(this, checked);
            show(checked ? "已启用系统分享替身入口" : "已隐藏系统分享替身入口");
        });
        card.addView(jrShareBounce);

        TextView logHeader = new TextView(this);
        logHeader.setText("最近 5 条回弹记录");
        ToolUi.text(logHeader, muted, 13);
        logHeader.setPadding(0, dp(8), 0, dp(2));
        card.addView(logHeader);

        jrLogs = new TextView(this);
        ToolUi.text(jrLogs, ink, 13);
        jrLogs.setTextIsSelectable(true);
        card.addView(jrLogs);
    }

    private Spinner cardSpinner(LinearLayout card, String label, String[] items, int outline) {
        TextView tv = new TextView(this);
        tv.setText(label);
        ToolUi.text(tv, muted, 13);
        tv.setPadding(0, dp(10), 0, dp(4));
        card.addView(tv);
        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int p, View convert, android.view.ViewGroup parent) {
                TextView view = (TextView) super.getView(p, convert, parent);
                ToolUi.text(view, ink, 14);
                return view;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setBackground(ToolUi.ripple(this, surface, dp(12), outline, dp(1)));
        spinner.setPadding(dp(10), 0, dp(10), 0);
        card.addView(spinner, new LinearLayout.LayoutParams(-1, dp(46)));
        return spinner;
    }

    private interface IntConsumer { void accept(int index); }

    private static AdapterView.OnItemSelectedListener simpleSelected(IntConsumer onPick) {
        return new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                onPick.accept(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        };
    }

    private void pickExcludedApps() {
        show("正在读取本机已安装应用列表…");
        background(() -> {
            List<AppInfoTool.AppEntry> apps = AppInfoTool.collect(this);
            Set<String> current = new LinkedHashSet<>();
            for (String line : exclusions.getText().toString().split("[\\r\\n]+")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) current.add(trimmed);
            }
            List<AppInfoTool.AppEntry> selectable = new ArrayList<>();
            for (AppInfoTool.AppEntry entry : apps) {
                if (!getPackageName().equals(entry.packageName)) selectable.add(entry);
            }
            String[] labels = new String[selectable.size()];
            boolean[] checked = new boolean[selectable.size()];
            for (int i = 0; i < selectable.size(); i++) {
                AppInfoTool.AppEntry entry = selectable.get(i);
                labels[i] = entry.label + "\n" + entry.packageName;
                checked[i] = current.contains(entry.packageName);
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (selectable.isEmpty()) {
                    show("未读取到可选桌面应用，请手动输入包名。");
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("勾选不执行跳过的应用")
                        .setMultiChoiceItems(labels, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                        .setPositiveButton("应用并保存", (dialog, which) -> {
                            Set<String> merged = new LinkedHashSet<>(current);
                            for (int i = 0; i < selectable.size(); i++) {
                                String pkg = selectable.get(i).packageName;
                                if (checked[i]) merged.add(pkg);
                                else merged.remove(pkg);
                            }
                            StringBuilder sb = new StringBuilder();
                            for (String pkg : merged) {
                                if (sb.length() > 0) sb.append('\n');
                                sb.append(pkg);
                            }
                            String text = sb.toString();
                            exclusions.setText(text);
                            AdSkipController.setExclusions(this, text);
                            show("已更新排除列表（共 " + merged.size() + " 个应用）");
                        })
                        .setNegativeButton("取消", null)
                        .show();
            });
        });
    }

    @Override protected void onResume() {
        super.onResume();
        if (enabled != null) enabled.setChecked(AdSkipController.isEnabled(this));
        if (jrRomDialog != null) jrRomDialog.setChecked(JumpReturnController.isAutoCancelRomDialog(this));
        if (jrShareBounce != null) jrShareBounce.setChecked(JumpReturnController.isShareBounceEnabled(this));
        main.removeCallbacks(update);
        main.post(update);
    }

    @Override protected void onPause() {
        main.removeCallbacks(update);
        super.onPause();
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void refresh() {
        if (serviceState == null) return;
        serviceState.setText("系统无障碍服务：" + (TicketTapService.isEnabled() ? "已连接" : "未连接"));
        resultState.setText(AdSkipController.status());
        if (diagnostic != null) diagnostic.setText(AdSkipController.diagnostics(this));
        if (jrState != null) {
            boolean armed = JumpReturnController.isArmed();
            String svc = TicketTapService.isEnabled() ? "无障碍已连接" : "无障碍未连接";
            String detail = JumpReturnController.status();
            if (armed) detail += "（剩余 " + JumpReturnController.remainingSeconds() + "s）";
            jrState.setText(svc + " · " + detail);
            if (jrArmBtn != null) jrArmBtn.setText(armed ? "取消武装" : "立即武装（切到目标 App 后生效）");
        }
        if (jrLogs != null) jrLogs.setText(JumpReturnController.recentLogsText(this));
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != 7401 || result != RESULT_OK || data == null || data.getData() == null) return;
        android.net.Uri uri = data.getData();
        String report = AdSkipController.diagnostics(this);
        background(() -> {
            try (java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new java.io.IOException("无法写入诊断文件");
                out.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            show("诊断已导出");
        });
    }
}
