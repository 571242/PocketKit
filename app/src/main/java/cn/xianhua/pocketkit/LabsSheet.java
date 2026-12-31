package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 实验室 / 归档工具弹窗（纯 Java 17 原生 Android Views）。
 *
 * <p>集中展示被归档降级的低频离线小工具，允许按需临时打开，并提供「在搜索中显示归档工具」开关。
 */
public final class LabsSheet {
    public static final String PREF_SHOW_LABS_IN_SEARCH = "show_labs_in_search";

    public interface Listener {
        void onOpenArchivedTool(ToolRegistry.Entry entry);
        void onShowInSearchChanged(boolean enabled);
    }

    private final Activity activity;
    private final SharedPreferences prefs;
    private final List<ToolRegistry.Entry> allTools;
    private final int ink, muted, surface, accent;
    private final Listener listener;
    private final Runnable openToolPacks;

    public LabsSheet(Activity activity, SharedPreferences prefs, List<ToolRegistry.Entry> allTools,
                     int ink, int muted, int surface, int accent, Listener listener) {
        this(activity, prefs, allTools, ink, muted, surface, accent, listener, null);
    }

    public LabsSheet(Activity activity, SharedPreferences prefs, List<ToolRegistry.Entry> allTools,
                     int ink, int muted, int surface, int accent, Listener listener, Runnable openToolPacks) {
        this.activity = activity;
        this.prefs = prefs;
        this.allTools = allTools;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;
        this.listener = listener;
        this.openToolPacks = openToolPacks;
    }

    public void show() {
        List<ToolRegistry.Entry> archived = new ArrayList<>();
        if (allTools != null) {
            for (ToolRegistry.Entry e : allTools) {
                if (e.ready && ToolCatalog.archived(e.id) && !ToolCatalog.isAlias(e.id)) {
                    archived.add(e);
                }
            }
        }
        archived.sort(Comparator.comparingInt((ToolRegistry.Entry e) -> ToolCatalog.order(e.category))
                .thenComparing(e -> e.id));

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(8), dp(20), dp(12));

        body.addView(caption(
                "这里收纳了 " + archived.size() + " 个低频离线小工具，默认不显示在主目录中以保持清爽。你随时可以在这里直接打开，或开启下方开关在首页搜索中一并检索。",
                muted, 13, false));

        LinearLayout toggleRow = new LinearLayout(activity);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        toggleRow.setPadding(dp(12), dp(10), dp(12), dp(10));
        toggleRow.setBackground(ToolUi.fill(surface, dp(12), Color.TRANSPARENT, 0));

        LinearLayout toggleCopy = new LinearLayout(activity);
        toggleCopy.setOrientation(LinearLayout.VERTICAL);
        toggleCopy.addView(caption("在搜索中显示归档工具", ink, 15, true));
        toggleCopy.addView(caption("开启后，首页搜索框也会匹配这里的工具", muted, 12, false));
        toggleRow.addView(toggleCopy, new LinearLayout.LayoutParams(0, -2, 1));

        Switch showInSearch = new Switch(activity);
        showInSearch.setChecked(prefs != null && prefs.getBoolean(PREF_SHOW_LABS_IN_SEARCH, false));
        showInSearch.setContentDescription("在搜索中显示归档工具");
        showInSearch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (prefs != null) {
                prefs.edit().putBoolean(PREF_SHOW_LABS_IN_SEARCH, isChecked).apply();
            }
            if (listener != null) {
                listener.onShowInSearchChanged(isChecked);
            }
        });
        toggleRow.addView(showInSearch);
        body.addView(toggleRow, gapTop(12));

        final AlertDialog[] dialogRef = new AlertDialog[1];
        if (openToolPacks != null) {
            LinearLayout packRow = new LinearLayout(activity);
            packRow.setOrientation(LinearLayout.VERTICAL);
            packRow.setPadding(dp(14), dp(12), dp(14), dp(12));
            packRow.setFocusable(true);
            packRow.setBackground(ToolUi.ripple(activity, surface, dp(12), Color.TRANSPARENT, 0));
            packRow.addView(caption("扩展工具包管理", accent, 15, true));
            TextView packSub = caption("安装、更新或卸载可选扩展包，并查看磁盘占用", muted, 12, false);
            packSub.setPadding(0, dp(3), 0, 0);
            packRow.addView(packSub);
            packRow.setOnClickListener(v -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                openToolPacks.run();
            });
            body.addView(packRow, gapTop(12));
        }

        body.addView(caption("已归档离线工具（" + archived.size() + "）", ink, 14, true), gapTop(16));
        if (archived.isEmpty()) {
            body.addView(caption("暂无归档工具。", muted, 13, false), gapTop(8));
        } else {
            for (ToolRegistry.Entry entry : archived) {
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(14), dp(12), dp(14), dp(12));
                row.setFocusable(true);
                row.setBackground(ToolUi.ripple(activity, surface, dp(12), Color.TRANSPARENT, 0));

                TextView title = caption(entry.name + "  ·  " + entry.id, ink, 15, true);
                row.addView(title);
                TextView sub = caption(entry.category + " · " + ToolDescriptions.get(entry), muted, 12, false);
                sub.setPadding(0, dp(3), 0, 0);
                row.addView(sub);

                row.setOnClickListener(v -> {
                    if (dialogRef[0] != null) dialogRef[0].dismiss();
                    if (listener != null) listener.onOpenArchivedTool(entry);
                });
                body.addView(row, gapTop(8));
            }
        }

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);
        dialogRef[0] = new AlertDialog.Builder(activity)
                .setTitle("实验室 / 归档工具")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show();
    }

    private int dp(float value) {
        return ToolUi.dp(activity, value);
    }

    private LinearLayout.LayoutParams gapTop(int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(gap);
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
}
