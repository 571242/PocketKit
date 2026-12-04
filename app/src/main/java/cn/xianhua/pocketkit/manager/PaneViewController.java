package cn.xianhua.pocketkit.manager;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.ToolUi;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * MT 风格单侧文件窗口视图控制器。
 * 负责绘制顶部激活态高亮指示条、窗口快速工具栏（位置/书签、上级、同步对侧）、
 * 可点击分段路径面包屑、点击输入/复制路径、列表绑定与底部紧凑统计栏。
 */
public final class PaneViewController {

    public interface PaneActions {
        void onActivatePane(int paneIndex);
        void onOpenSources(int paneIndex);
        void onGoUp(int paneIndex);
        void onSyncOpposite(int paneIndex);
        void onBreadcrumbNavigate(int paneIndex, ManagerStore.Node ancestor);
        void onJumpManualLocalPath(int paneIndex, File dir);
        void onIconClick(int paneIndex, int position, ManagerStore.Node node);
        void onBodyClick(int paneIndex, int position, ManagerStore.Node node);
        void onItemLongClick(int paneIndex, int position, ManagerStore.Node node);
    }

    private final Activity activity;
    private final int ink, muted, surface, accent;
    private final boolean dark;
    private final PaneActions actions;

    public PaneViewController(Activity activity, int ink, int muted, int surface, int accent,
                              boolean dark, PaneActions actions) {
        this.activity = activity;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;
        this.dark = dark;
        this.actions = actions;
    }

    /** 构建并绑定单侧窗口的完整视图层级，将句柄写入 {@link PaneState}，并将按钮收集至 {@code controls}。 */
    public LinearLayout createPaneColumn(PaneState pane, List<Button> controls) {
        final int idx = pane.index;
        int dp2 = ToolUi.dp(activity, 2);
        int dp4 = ToolUi.dp(activity, 4);
        int dp6 = ToolUi.dp(activity, 6);

        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp2, 0, dp2, 0);

        // 顶部激活态指示色条（3dp，激活窗亮色高亮，非激活窗暗淡）
        View accentStrip = new View(activity);
        accentStrip.setBackgroundColor(accent);
        column.addView(accentStrip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ToolUi.dp(activity, 3)));
        pane.headerAccentStrip = accentStrip;

        // 窗头卡片容器
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp4, dp2, dp4, dp4);
        header.setOnClickListener(v -> actions.onActivatePane(idx));
        column.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pane.headerContainer = header;

        // 顶部快捷行：[位置/★] [上级] [⇄同步]
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addMiniBtn(topBar, controls, "位置", () -> actions.onOpenSources(idx));
        addMiniBtn(topBar, controls, "上级", () -> actions.onGoUp(idx));
        addMiniBtn(topBar, controls, "⇄同步", () -> actions.onSyncOpposite(idx));

        // 可滚动分段路径面包屑芯片栏
        HorizontalScrollView crumbScroll = new HorizontalScrollView(activity);
        crumbScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout crumbRow = new LinearLayout(activity);
        crumbRow.setOrientation(LinearLayout.HORIZONTAL);
        crumbRow.setGravity(Gravity.CENTER_VERTICAL);
        crumbScroll.addView(crumbRow);
        header.addView(crumbScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pane.breadcrumbRow = crumbRow;

        // 紧凑物理路径展示行（保留完整路径在视图树中以满足自动化与用户直觉，支持点击复制/手输直跳）
        TextView pathView = new TextView(activity);
        ToolUi.text(pathView, muted, 10.5f);
        pathView.setSingleLine(true);
        pathView.setEllipsize(TextUtils.TruncateAt.START);
        pathView.setPadding(dp4, dp2, dp4, dp2);
        pathView.setOnClickListener(v -> {
            actions.onActivatePane(idx);
            showPathQuickDialog(pane);
        });
        header.addView(pathView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pane.path = pathView;

        // 文件列表
        ListView list = new ListView(activity);
        list.setDividerHeight(ToolUi.dp(activity, 0.5f));
        list.setBackgroundColor(surface);
        list.setFastScrollEnabled(true);
        pane.list = list;
        pane.adapter = new FileListAdapter(activity, pane, ink, muted, surface, accent, dark,
                new FileListAdapter.ItemInteraction() {
                    @Override
                    public void onIconClick(int position, ManagerStore.Node node) {
                        actions.onIconClick(idx, position, node);
                    }

                    @Override
                    public void onBodyClick(int position, ManagerStore.Node node) {
                        actions.onBodyClick(idx, position, node);
                    }

                    @Override
                    public void onItemLongClick(int position, ManagerStore.Node node) {
                        actions.onItemLongClick(idx, position, node);
                    }
                });
        list.setAdapter(pane.adapter);
        column.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部紧凑统计条
        TextView summary = new TextView(activity);
        ToolUi.text(summary, muted, 11f);
        summary.setSingleLine(true);
        summary.setEllipsize(TextUtils.TruncateAt.END);
        summary.setPadding(dp6, dp4, dp6, dp4);
        summary.setBackgroundColor(dark ? Color.parseColor("#152235") : Color.parseColor("#EAF0F8"));
        summary.setOnClickListener(v -> actions.onActivatePane(idx));
        column.addView(summary, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pane.summaryBar = summary;

        return column;
    }

    /** 刷新单窗激活态、路径面包屑与统计栏 */
    public void renderPaneHeader(PaneState pane, boolean isActive) {
        if (pane == null || pane.dir == null) return;
        pane.headerAccentStrip.setBackgroundColor(isActive ? accent : Color.argb(40, 128, 128, 128));
        pane.headerContainer.setBackground(ToolUi.fill(
                surface, ToolUi.dp(activity, 6),
                isActive ? accent : Color.TRANSPARENT,
                ToolUi.dp(activity, isActive ? 1.5f : 0f)));

        String tag = (isActive ? "● " : "") + (pane.index == 0 ? "左" : "右");
        pane.path.setText(tag + " · " + pane.dir.displayPath());
        pane.path.setTextColor(isActive ? ink : muted);

        rebuildBreadcrumbs(pane, isActive);
        pane.summaryBar.setText(pane.formatSummaryText());
        pane.summaryBar.setTextColor(pane.selected.isEmpty() ? muted : accent);
    }

    private void rebuildBreadcrumbs(PaneState pane, boolean isActive) {
        LinearLayout row = pane.breadcrumbRow;
        if (row == null || pane.dir == null) return;
        row.removeAllViews();

        List<ManagerStore.Node> chain = new ArrayList<>();
        for (ManagerStore.Node cur = pane.dir; cur != null; cur = cur.parent) {
            chain.add(cur);
            if (chain.size() >= 16) break;
        }
        Collections.reverse(chain);

        int dp4 = ToolUi.dp(activity, 4);
        int dp6 = ToolUi.dp(activity, 6);
        for (int i = 0; i < chain.size(); i++) {
            final ManagerStore.Node node = chain.get(i);
            final boolean isLast = (i == chain.size() - 1);
            if (i > 0) {
                TextView sep = new TextView(activity);
                sep.setText("▸");
                ToolUi.text(sep, muted, 11f);
                sep.setPadding(ToolUi.dp(activity, 2), 0, ToolUi.dp(activity, 2), 0);
                row.addView(sep);
            }
            TextView chip = new TextView(activity);
            String label = node.name == null || node.name.isEmpty() ? "/" : node.name;
            if (node.archive != null && (node.entry == null || node.entry.isEmpty())) {
                label = "📦 " + label;
            }
            chip.setText(label);
            ToolUi.text(chip, isLast ? (isActive ? accent : ink) : muted, 11.5f);
            chip.setTypeface(null, isLast ? Typeface.BOLD : Typeface.NORMAL);
            chip.setPadding(dp6, dp4, dp6, dp4);
            if (isLast) {
                chip.setBackground(ToolUi.fill(
                        Color.argb(dark ? 45 : 24, Color.red(accent), Color.green(accent), Color.blue(accent)),
                        ToolUi.dp(activity, 6), Color.TRANSPARENT, 0));
            }
            chip.setOnClickListener(v -> {
                if (!isLast) {
                    actions.onBreadcrumbNavigate(pane.index, node);
                } else {
                    actions.onActivatePane(pane.index);
                    showPathQuickDialog(pane);
                }
            });
            row.addView(chip);
        }
        if (row.getParent() instanceof HorizontalScrollView) {
            HorizontalScrollView hsv = (HorizontalScrollView) row.getParent();
            hsv.post(() -> hsv.fullScroll(View.FOCUS_RIGHT));
        }
    }

    private void showPathQuickDialog(PaneState pane) {
        if (pane.dir == null) return;
        String currentPath = pane.dir.displayPath();
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setText(currentPath);
        input.setSelection(currentPath.length());

        new AlertDialog.Builder(activity)
                .setTitle("当前路径 / 手动跳转")
                .setView(input)
                .setPositiveButton("跳转本地路径", (d, w) -> {
                    String raw = input.getText().toString().trim();
                    if (raw.isEmpty()) return;
                    File f = new File(raw);
                    if (f.isDirectory() && f.canRead()) {
                        actions.onJumpManualLocalPath(pane.index, f);
                    } else {
                        Toast.makeText(activity, "目录不存在或无访问权限：" + raw, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("复制路径", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("路径", currentPath));
                        Toast.makeText(activity, "已复制路径", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void addMiniBtn(LinearLayout row, List<Button> controls, String label, Runnable onClick) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(ToolUi.dp(activity, 34));
        b.setMinimumHeight(ToolUi.dp(activity, 34));
        b.setPadding(ToolUi.dp(activity, 6), 0, ToolUi.dp(activity, 6), 0);
        b.setStateListAnimator(null);
        ToolUi.text(b, accent, 12f);
        b.setBackground(ToolUi.ripple(activity, Color.TRANSPARENT, ToolUi.dp(activity, 6), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> onClick.run());
        row.addView(b, new LinearLayout.LayoutParams(0, ToolUi.dp(activity, 34), 1f));
        controls.add(b);
    }
}
