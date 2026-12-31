package cn.xianhua.pocketkit.packs;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.core.SizeFmt;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 扩展工具包管理弹窗（纯 Java 17 原生 Android Views + AlertDialog，遵循 LabsSheet 架构）。
 *
 * <p>集中管理可选扩展包的单包静默安装、多包批量安装、实时进度与错误重试、磁盘字节统计与一键卸载。
 */
public final class ToolPackManagerSheet {
    public static final String DATA_SAFE_NOTE = "你的本地文件和个人数据未被删除。";
    private static final int ERROR_COLOR = 0xFFB3261E;
    private static final int INSTALLED_BADGE_COLOR = 0xFF167E72;

    private static final class RowHolder {
        final PackCatalog.PackSpec spec;
        final LinearLayout container;
        final CheckBox selectBox;
        final TextView meta;
        final TextView statusText;
        final ProgressBar progressBar;
        final TextView errorText;
        final TextView actionBtn;

        RowHolder(PackCatalog.PackSpec spec, LinearLayout container, CheckBox selectBox,
                  TextView meta, TextView statusText, ProgressBar progressBar,
                  TextView errorText, TextView actionBtn) {
            this.spec = spec;
            this.container = container;
            this.selectBox = selectBox;
            this.meta = meta;
            this.statusText = statusText;
            this.progressBar = progressBar;
            this.errorText = errorText;
            this.actionBtn = actionBtn;
        }
    }

    private final Activity activity;
    private final PackInstallCoordinator coordinator;
    private final List<PackCatalog.PackSpec> catalog;
    private final int ink, muted, surface, accent;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, RowHolder> rows = new HashMap<>();
    private final Set<String> selectedPackIds = new HashSet<>();

    private TextView summaryTitle;
    private TextView summaryBytes;
    private TextView batchStatus;
    private TextView batchInstallBtn;
    private TextView installSelectedBtn;
    private ScrollView scrollView;
    private boolean updatingChecks;

    public ToolPackManagerSheet(Activity activity, PackInstallCoordinator coordinator,
                                int ink, int muted, int surface, int accent) {
        this(activity, coordinator, PackCatalog.all(), ink, muted, surface, accent);
    }

    public ToolPackManagerSheet(Activity activity, PackInstallCoordinator coordinator,
                                List<PackCatalog.PackSpec> catalog,
                                int ink, int muted, int surface, int accent) {
        this.activity = activity;
        this.coordinator = coordinator;
        this.catalog = catalog == null ? PackCatalog.all() : catalog;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;
    }

    public void show() {
        show(null);
    }

    public void show(String focusToolId) {
        if (!alive()) return;
        rows.clear();
        selectedPackIds.clear();

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(8), dp(20), dp(14));

        body.addView(caption(
                "未安装的可选扩展包不会出现在首页目录中，保持主界面清爽。可在此按需单包或批量静默安装，也可随时一键卸载回收空间。"
                        + DATA_SAFE_NOTE,
                muted, 13, false));

        // Top storage summary card
        LinearLayout summaryCard = new LinearLayout(activity);
        summaryCard.setOrientation(LinearLayout.VERTICAL);
        summaryCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        summaryCard.setBackground(ToolUi.fill(surface, dp(14), Color.TRANSPARENT, 0));

        summaryTitle = caption("扩展包存储统计", ink, 15, true);
        summaryCard.addView(summaryTitle);
        summaryBytes = caption("正在统计已占用空间…", muted, 12, false);
        summaryBytes.setPadding(0, dp(3), 0, 0);
        summaryCard.addView(summaryBytes);

        batchStatus = caption("", accent, 12, true);
        batchStatus.setPadding(0, dp(6), 0, 0);
        batchStatus.setVisibility(View.GONE);
        summaryCard.addView(batchStatus);

        LinearLayout batchActions = new LinearLayout(activity);
        batchActions.setOrientation(LinearLayout.HORIZONTAL);
        batchInstallBtn = actionButton("安装全部未安装", accent, Color.WHITE, v -> installAllUninstalled());
        installSelectedBtn = actionButton("安装所选 (0)", surface, accent, v -> installSelected());
        batchActions.addView(batchInstallBtn, weight(1, 0));
        batchActions.addView(installSelectedBtn, weight(1, 8));
        summaryCard.addView(batchActions, gapTop(10));

        body.addView(summaryCard, gapTop(12));

        body.addView(caption("可选扩展工具包（" + catalog.size() + "）", ink, 14, true), gapTop(16));

        RowHolder focusHolder = null;
        for (PackCatalog.PackSpec spec : catalog) {
            boolean focused = focusToolId != null && (focusToolId.equals(spec.toolId) || focusToolId.equals(spec.packId));
            RowHolder holder = buildRow(spec, focused);
            rows.put(spec.packId, holder);
            body.addView(holder.container, gapTop(10));
            if (focused) focusHolder = holder;
        }

        scrollView = new ScrollView(activity);
        scrollView.addView(body);

        PackInstallCoordinator.Listener listener = new PackInstallCoordinator.Listener() {
            @Override
            public void onStateChanged(PackInstallCoordinator.PackState state) {
                main.post(() -> {
                    if (!alive()) return;
                    RowHolder holder = rows.get(state.packId);
                    if (holder != null) bindRow(holder, state);
                    refreshSummary();
                });
            }

            @Override
            public void onBatchChanged(PackInstallCoordinator.BatchSummary summary) {
                main.post(() -> {
                    if (!alive()) return;
                    bindBatchSummary(summary);
                });
            }

            @Override
            public void onCatalogMutated(List<PackStore.InstalledPack> installed) {
                main.post(() -> {
                    if (!alive()) return;
                    refreshSummary();
                });
            }
        };

        coordinator.addListener(listener);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("扩展工具包管理")
                .setView(scrollView)
                .setPositiveButton("关闭", null)
                .create();
        dialog.setOnDismissListener(d -> coordinator.removeListener(listener));
        dialog.show();

        // Bind initial cached states immediately, then refresh exact disk bytes off the main thread.
        for (PackCatalog.PackSpec spec : catalog) {
            RowHolder holder = rows.get(spec.packId);
            if (holder != null) bindRow(holder, coordinator.stateOf(spec));
        }
        bindBatchSummary(coordinator.batchSummary());
        refreshSummary();

        coordinator.refreshFromDiskAsync(catalog, () -> main.post(() -> {
            if (!alive()) return;
            for (PackCatalog.PackSpec spec : catalog) {
                RowHolder holder = rows.get(spec.packId);
                if (holder != null) bindRow(holder, coordinator.stateOf(spec));
            }
            refreshSummary();
        }));

        if (focusHolder != null) {
            final View targetView = focusHolder.container;
            scrollView.post(() -> scrollView.smoothScrollTo(0, Math.max(0, targetView.getTop() - dp(12))));
        }
    }

    private RowHolder buildRow(PackCatalog.PackSpec spec, boolean focused) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(ToolUi.fill(surface, dp(14), focused ? accent : Color.TRANSPARENT, focused ? dp(2) : 0));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        CheckBox checkBox = new CheckBox(activity);
        checkBox.setContentDescription("选择安装 " + spec.name);
        checkBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (updatingChecks) return;
            if (isChecked) selectedPackIds.add(spec.packId);
            else selectedPackIds.remove(spec.packId);
            updateBatchButtons();
        });
        header.addView(checkBox, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout copy = new LinearLayout(activity);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setPadding(dp(4), 0, dp(8), 0);
        copy.addView(caption(spec.name + "  ·  " + spec.toolId, ink, 15, true));
        TextView desc = caption(spec.category + " · " + spec.description, muted, 12, false);
        desc.setPadding(0, dp(2), 0, 0);
        copy.addView(desc);
        header.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));

        TextView actionBtn = actionButton("安装", accent, Color.WHITE, null);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(dp(74), dp(40));
        header.addView(actionBtn, btnLp);
        card.addView(header);

        TextView meta = caption("", muted, 12, false);
        meta.setPadding(dp(4), dp(6), 0, 0);
        card.addView(meta);

        TextView statusText = caption("", accent, 12, true);
        statusText.setPadding(dp(4), dp(4), 0, 0);
        statusText.setVisibility(View.GONE);
        card.addView(statusText);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        card.addView(progressBar, gapTop(6));

        TextView errorText = caption("", ERROR_COLOR, 12, false);
        errorText.setPadding(dp(4), dp(4), 0, 0);
        errorText.setVisibility(View.GONE);
        card.addView(errorText);

        RowHolder holder = new RowHolder(spec, card, checkBox, meta, statusText, progressBar, errorText, actionBtn);
        actionBtn.setOnClickListener(v -> onRowActionClicked(holder));
        return holder;
    }

    private void onRowActionClicked(RowHolder holder) {
        PackInstallCoordinator.PackState state = coordinator.stateOf(holder.spec);
        if (state.isBusy()) return;
        if (state.status == PackInstallCoordinator.Status.INSTALLED) {
            coordinator.uninstall(holder.spec);
        } else {
            coordinator.installSingle(holder.spec);
        }
    }

    private void bindRow(RowHolder holder, PackInstallCoordinator.PackState state) {
        PackCatalog.PackSpec spec = holder.spec;
        updatingChecks = true;
        if (state.status == PackInstallCoordinator.Status.INSTALLED || state.isBusy()) {
            selectedPackIds.remove(spec.packId);
            holder.selectBox.setChecked(false);
            holder.selectBox.setEnabled(false);
        } else {
            holder.selectBox.setEnabled(true);
            holder.selectBox.setChecked(selectedPackIds.contains(spec.packId));
        }
        updatingChecks = false;

        switch (state.status) {
            case INSTALLED: {
                String version = state.installedVersion.isEmpty() ? spec.version : state.installedVersion;
                long footprint = state.diskBytes > 0 ? state.diskBytes : state.totalBytes;
                holder.meta.setText("已安装 v" + version + " · 占用 " + formatExactBytes(footprint));
                holder.meta.setTextColor(INSTALLED_BADGE_COLOR);
                holder.statusText.setVisibility(View.GONE);
                holder.progressBar.setVisibility(View.GONE);
                holder.errorText.setVisibility(View.GONE);
                styleButton(holder.actionBtn, "卸载", surface, ERROR_COLOR, true);
                break;
            }
            case QUEUED:
                holder.meta.setText("v" + spec.version + " · 预计 " + SizeFmt.bytes(spec.expectedBytes));
                holder.meta.setTextColor(muted);
                holder.statusText.setText("等待后台队列…");
                holder.statusText.setVisibility(View.VISIBLE);
                holder.progressBar.setIndeterminate(true);
                holder.progressBar.setVisibility(View.VISIBLE);
                holder.errorText.setVisibility(View.GONE);
                styleButton(holder.actionBtn, "排队中", surface, muted, false);
                break;
            case DOWNLOADING:
                holder.meta.setText("v" + spec.version + " · " + SizeFmt.bytes(state.bytesDownloaded)
                        + " / " + SizeFmt.bytes(state.totalBytes));
                holder.meta.setTextColor(muted);
                holder.statusText.setText("正在静默下载… " + state.progressPercent + "%");
                holder.statusText.setVisibility(View.VISIBLE);
                holder.progressBar.setIndeterminate(false);
                holder.progressBar.setProgress(state.progressPercent);
                holder.progressBar.setVisibility(View.VISIBLE);
                holder.errorText.setVisibility(View.GONE);
                styleButton(holder.actionBtn, state.progressPercent + "%", surface, muted, false);
                break;
            case VERIFYING:
                holder.meta.setText("v" + spec.version + " · SHA-256 与原子落盘校验");
                holder.meta.setTextColor(muted);
                holder.statusText.setText("正在校验并启用…");
                holder.statusText.setVisibility(View.VISIBLE);
                holder.progressBar.setIndeterminate(true);
                holder.progressBar.setVisibility(View.VISIBLE);
                holder.errorText.setVisibility(View.GONE);
                styleButton(holder.actionBtn, "校验中", surface, muted, false);
                break;
            case UNINSTALLING:
                holder.meta.setText("正在清理扩展包文件…");
                holder.meta.setTextColor(muted);
                holder.statusText.setText("正在卸载并回收空间…");
                holder.statusText.setVisibility(View.VISIBLE);
                holder.progressBar.setIndeterminate(true);
                holder.progressBar.setVisibility(View.VISIBLE);
                holder.errorText.setVisibility(View.GONE);
                styleButton(holder.actionBtn, "卸载中", surface, muted, false);
                break;
            case ERROR:
                holder.meta.setText("v" + spec.version + " · 预计 " + SizeFmt.bytes(spec.expectedBytes));
                holder.meta.setTextColor(muted);
                holder.statusText.setVisibility(View.GONE);
                holder.progressBar.setVisibility(View.GONE);
                holder.errorText.setText("安装失败：" + state.errorMessage);
                holder.errorText.setVisibility(View.VISIBLE);
                styleButton(holder.actionBtn, "重试", accent, Color.WHITE, true);
                break;
            case NOT_INSTALLED:
            default:
                holder.meta.setText("未安装 · v" + spec.version + " · 预计 " + SizeFmt.bytes(spec.expectedBytes));
                holder.meta.setTextColor(muted);
                holder.statusText.setVisibility(View.GONE);
                holder.progressBar.setVisibility(View.GONE);
                holder.errorText.setVisibility(View.GONE);
                styleButton(holder.actionBtn, "安装", accent, Color.WHITE, true);
                break;
        }
        updateBatchButtons();
    }

    private void refreshSummary() {
        int installedCount = 0;
        long totalBytes = 0L;
        for (PackCatalog.PackSpec spec : catalog) {
            PackInstallCoordinator.PackState state = coordinator.stateOf(spec);
            if (state.status == PackInstallCoordinator.Status.INSTALLED) {
                installedCount++;
                totalBytes += state.diskBytes > 0 ? state.diskBytes : state.totalBytes;
            }
        }
        if (summaryTitle != null) {
            summaryTitle.setText("已安装 " + installedCount + " / " + catalog.size() + " 个扩展包");
        }
        if (summaryBytes != null) {
            summaryBytes.setText("扩展包总占用：" + formatExactBytes(totalBytes));
        }
        updateBatchButtons();
    }

    private void bindBatchSummary(PackInstallCoordinator.BatchSummary summary) {
        if (batchStatus == null) return;
        if (summary.total == 0) {
            batchStatus.setVisibility(View.GONE);
            return;
        }
        batchStatus.setVisibility(View.VISIBLE);
        if (summary.active) {
            batchStatus.setTextColor(accent);
            batchStatus.setText(String.format(Locale.ROOT,
                    "批量安装中：已完成 %d / %d，进行中 %d，失败 %d",
                    summary.completed, summary.total, summary.inProgress, summary.failed));
        } else if (summary.failed > 0) {
            batchStatus.setTextColor(ERROR_COLOR);
            batchStatus.setText(String.format(Locale.ROOT,
                    "批量任务结束：成功 %d 个，失败 %d 个（可在对应行点击重试）",
                    summary.completed, summary.failed));
        } else {
            batchStatus.setTextColor(INSTALLED_BADGE_COLOR);
            batchStatus.setText(String.format(Locale.ROOT,
                    "批量安装完成：已成功启用 %d 个扩展包", summary.completed));
        }
    }

    private void updateBatchButtons() {
        int remaining = 0;
        for (PackCatalog.PackSpec spec : catalog) {
            PackInstallCoordinator.PackState state = coordinator.stateOf(spec);
            if (state.status == PackInstallCoordinator.Status.NOT_INSTALLED
                    || state.status == PackInstallCoordinator.Status.ERROR) {
                remaining++;
            }
        }
        if (batchInstallBtn != null) {
            boolean enabled = remaining > 0;
            styleButton(batchInstallBtn,
                    enabled ? ("安装全部 (" + remaining + ")") : "全部已安装",
                    enabled ? accent : surface,
                    enabled ? Color.WHITE : muted,
                    enabled);
        }
        if (installSelectedBtn != null) {
            int selected = selectedPackIds.size();
            boolean enabled = selected > 0;
            styleButton(installSelectedBtn,
                    "安装所选 (" + selected + ")",
                    surface,
                    enabled ? accent : muted,
                    enabled);
        }
    }

    private void installAllUninstalled() {
        List<PackCatalog.PackSpec> targets = new ArrayList<>();
        for (PackCatalog.PackSpec spec : catalog) {
            PackInstallCoordinator.PackState state = coordinator.stateOf(spec);
            if (state.status == PackInstallCoordinator.Status.NOT_INSTALLED
                    || state.status == PackInstallCoordinator.Status.ERROR) {
                targets.add(spec);
            }
        }
        coordinator.installBatch(targets);
    }

    private void installSelected() {
        if (selectedPackIds.isEmpty()) return;
        List<PackCatalog.PackSpec> targets = new ArrayList<>();
        for (PackCatalog.PackSpec spec : catalog) {
            if (selectedPackIds.contains(spec.packId)) {
                targets.add(spec);
            }
        }
        selectedPackIds.clear();
        coordinator.installBatch(targets);
    }

    private static String formatExactBytes(long bytes) {
        if (bytes <= 0L) return "0 B";
        if (bytes < 1024L) return bytes + " B";
        return SizeFmt.bytes(bytes) + "（" + bytes + " B）";
    }

    private boolean alive() {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private int dp(float value) {
        return ToolUi.dp(activity, value);
    }

    private LinearLayout.LayoutParams gapTop(int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(gap);
        return lp;
    }

    private LinearLayout.LayoutParams weight(int numerator, int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), numerator);
        lp.leftMargin = dp(leftMargin);
        return lp;
    }

    private TextView caption(String text, int color, float size, boolean bold) {
        TextView view = new TextView(activity);
        view.setText(text);
        ToolUi.text(view, color, size);
        view.setLineSpacing(dp(2), 1f);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private TextView actionButton(String label, int bg, int fg, View.OnClickListener click) {
        TextView view = new TextView(activity);
        view.setGravity(Gravity.CENTER);
        ToolUi.text(view, fg, 13);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setFocusable(true);
        view.setMinHeight(dp(40));
        view.setPadding(dp(10), 0, dp(10), 0);
        styleButton(view, label, bg, fg, true);
        if (click != null) view.setOnClickListener(click);
        return view;
    }

    private void styleButton(TextView view, String label, int bg, int fg, boolean enabled) {
        view.setText(label);
        view.setTextColor(fg);
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : 0.6f);
        view.setBackground(ToolUi.ripple(activity, bg, dp(12), Color.TRANSPARENT, 0));
    }
}
