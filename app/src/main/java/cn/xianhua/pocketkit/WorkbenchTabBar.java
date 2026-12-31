package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * 纯 Java 17 合并工作台子功能切换栏（无 XML、无第三方依赖）。
 *
 * <p>当某个工具归属于多标签合并工作台时，在页面顶部渲染横向胶囊标签栏；切换子功能时通过
 * 无动画 Activity 切换（{@link Intent#FLAG_ACTIVITY_NO_ANIMATION} + {@code finish()}）
 * 确保原工具的传感器、音频、SAF 与取消回调完整释放，不发生跨模式状态泄漏。
 */
public final class WorkbenchTabBar {
    public static final String EXTRA_ANCHOR = "workbench_anchor";
    public static final String EXTRA_HIDE_TABS = "workbench_hide_tabs";

    private WorkbenchTabBar() { }

    /**
     * 为当前工具构建横向可滚动子功能切换栏；若当前工具不属于多标签工作台则返回 {@code null}。
     */
    public static HorizontalScrollView create(
            Activity activity,
            String currentToolId,
            int surface,
            int accent,
            int muted) {
        List<ToolCatalog.TabSpec> tabs = ToolCatalog.tabsFor(currentToolId);
        if (tabs.size() <= 1) return null;

        final String anchorId = ToolCatalog.canonicalId(currentToolId);
        final String activeTabKey = ToolCatalog.tabKeyFor(currentToolId);
        final float density = activity.getResources().getDisplayMetrics().density;
        final int padH = Math.round(14 * density);
        final int padV = Math.round(8 * density);
        final int radius = Math.round(16 * density);
        final int gap = Math.round(8 * density);
        final int minHeight = Math.round(44 * density);

        HorizontalScrollView scroll = new HorizontalScrollView(activity);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Math.round(4 * density), 0, Math.round(6 * density));

        TextView activePill = null;
        for (ToolCatalog.TabSpec tab : tabs) {
            boolean active = tab.id.equals(activeTabKey);
            TextView pill = new TextView(activity);
            pill.setText(tab.label);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(padH, padV, padH, padV);
            pill.setMinHeight(minHeight);
            pill.setFocusable(true);
            pill.setSelected(active);
            ToolUi.text(pill, active ? surface : muted, 14);
            pill.setTypeface(active
                    ? Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    : Typeface.DEFAULT);
            pill.setBackground(ToolUi.ripple(
                    activity,
                    active ? accent : surface,
                    radius,
                    Color.TRANSPARENT,
                    0));
            pill.setContentDescription(tab.label + (active ? "，当前功能" : "，切换子功能"));
            if (!active) {
                pill.setOnClickListener(v -> switchTo(activity, anchorId, tab));
            } else {
                activePill = pill;
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, gap, 0);
            row.addView(pill, lp);
        }

        scroll.addView(row);
        if (activePill != null) {
            final TextView target = activePill;
            final int scrollOffset = Math.round(12 * density);
            target.post(() -> scroll.scrollTo(Math.max(0, target.getLeft() - scrollOffset), 0));
        }
        return scroll;
    }

    /** 切换到同一工作台内的目标子功能标签，平滑替换当前页面并释放旧页面资源。 */
    public static void switchTo(Activity activity, String anchorId, ToolCatalog.TabSpec tab) {
        try {
            Class<?> targetClass = Class.forName("cn.xianhua.pocketkit." + tab.module);
            Intent intent = new Intent(activity, targetClass)
                    .putExtra("tool_id", tab.id)
                    .putExtra("title", ToolCatalog.name(anchorId, tab.label))
                    .putExtra(EXTRA_ANCHOR, anchorId)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
            activity.startActivity(intent);
            activity.overridePendingTransition(0, 0);
            activity.finish();
            activity.overridePendingTransition(0, 0);
        } catch (Exception ex) {
            Toast.makeText(activity, "切换子功能失败：" + ex.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }
}
