package cn.xianhua.pocketkit.local;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import cn.xianhua.pocketkit.LocalToolsActivity;
import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.core.DateDiff;
import cn.xianhua.pocketkit.core.LedgerBook;
import cn.xianhua.pocketkit.core.MoneyTool;
import cn.xianhua.pocketkit.core.ToolException;

/**
 * B05 全功能离线账本与多人 AA 分账工作台（纯 Java 17 原生 Android Views）。
 * 顶层双标签页：「记账与周期」与「AA 分账」，切换时隐藏/显示独立容器以保留输入状态。
 */
final class LedgerWorkbenchUi {

    private static final String[] TOP_TABS = {"记账与周期", "AA 分账"};
    private static final String[] LEDGER_SUB_TABS = {"快速记账", "流水筛选", "统计预算", "周期付款"};
    private static final String[] QUICK_CATEGORIES = {
            "餐饮", "交通", "购物", "住房", "娱乐", "医疗", "订阅", "工资", "报销", "其他"
    };
    private static final String[] QUICK_ACCOUNTS = {"微信", "支付宝", "银行卡", "现金", "信用卡"};
    private static final int[] CHART_COLORS = {
            0xFF4C8BF5, 0xFFE57373, 0xFF66BB6A, 0xFFFFB74D,
            0xFFAB47BC, 0xFF26C6DA, 0xFFFF8A65, 0xFF78909C
    };

    private final LocalToolsActivity host;
    private final LocalStore store;
    private final boolean dark;
    private final int outlineColor;
    private final int chipBgColor;
    private final int onAccentText;
    private final int expenseColor;
    private final int incomeColor;
    private final int warnColor;

    // 仪表盘与刷新回调
    private LinearLayout dashboardBox;
    private Runnable refreshEntriesList;
    private Runnable refreshStatsPanel;
    private Runnable refreshRecurringList;

    // AA 分账状态
    private MoneyTool.SplitMode activeSplitMode = MoneyTool.SplitMode.EQUAL;
    private MoneyTool.Settlement lastSettlement;
    private String lastSplitTitle = "AA 分账";

    private LedgerWorkbenchUi(LocalToolsActivity host) {
        this.host = host;
        this.store = new LocalStore(host);
        this.dark = Color.luminance(host.uiSurface()) < 0.25f;
        this.outlineColor = dark ? Color.parseColor("#354764") : Color.parseColor("#D7E0ED");
        this.chipBgColor = dark ? Color.parseColor("#24354F") : Color.parseColor("#EAF0FA");
        this.onAccentText = dark ? Color.parseColor("#0D1B2A") : Color.WHITE;
        this.expenseColor = dark ? Color.parseColor("#FF8A80") : Color.parseColor("#C62828");
        this.incomeColor = dark ? Color.parseColor("#69F0AE") : Color.parseColor("#1B873F");
        this.warnColor = dark ? Color.parseColor("#FFB74D") : Color.parseColor("#E65100");
    }

    static void install(LocalToolsActivity host) {
        new LedgerWorkbenchUi(host).build();
    }

    private void build() {
        // 顶层双标签栏（复刻 DevWorkbenchTool 风格）
        LinearLayout tabBar = new LinearLayout(host);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabBar.setBackground(ToolUi.fill(host.uiSurface(), dp(14), outlineColor, dp(1)));
        host.uiAdd(tabBar);

        TextView[] topButtons = new TextView[TOP_TABS.length];
        LinearLayout[] topPanels = new LinearLayout[TOP_TABS.length];
        for (int i = 0; i < TOP_TABS.length; i++) {
            final int idx = i;
            TextView tv = new TextView(host);
            tv.setText(TOP_TABS[i]);
            tv.setTextSize(14f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(6), dp(10), dp(6), dp(10));
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            topButtons[i] = tv;
            tabBar.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));

            LinearLayout panel = host.uiContainer();
            panel.setPadding(0, dp(10), 0, 0);
            topPanels[i] = panel;
            tv.setOnClickListener(v -> selectTabs(topButtons, topPanels, idx));
        }

        buildLedgerTab(topPanels[0]);
        buildSplitTab(topPanels[1]);

        selectTabs(topButtons, topPanels, 0);
        refreshAllLedgerViews();
    }

    private void selectTabs(TextView[] buttons, LinearLayout[] panels, int active) {
        for (int i = 0; i < buttons.length; i++) {
            boolean on = (i == active);
            buttons[i].setTextColor(on ? onAccentText : host.uiMuted());
            buttons[i].setBackground(on ? ToolUi.fill(host.uiAccent(), dp(10), Color.TRANSPARENT, 0) : null);
            panels[i].setVisibility(on ? View.VISIBLE : View.GONE);
        }
    }

    private void refreshAllLedgerViews() {
        renderDashboard();
        if (refreshEntriesList != null) {
            refreshEntriesList.run();
        }
        if (refreshStatsPanel != null) {
            refreshStatsPanel.run();
        }
        if (refreshRecurringList != null) {
            refreshRecurringList.run();
        }
    }

    // ==================== Tab 0: 记账与周期 ====================

    private void buildLedgerTab(LinearLayout root) {
        dashboardBox = makeCard();
        root.addView(dashboardBox, topMarginLp(0));

        // 4 个二级功能胶囊
        LinearLayout subBar = new LinearLayout(host);
        subBar.setOrientation(LinearLayout.HORIZONTAL);
        subBar.setPadding(dp(3), dp(3), dp(3), dp(3));
        subBar.setBackground(ToolUi.fill(host.uiSurface(), dp(12), outlineColor, dp(1)));
        root.addView(subBar, topMarginLp(10));

        TextView[] subBtns = new TextView[LEDGER_SUB_TABS.length];
        LinearLayout[] subPanels = new LinearLayout[LEDGER_SUB_TABS.length];
        for (int i = 0; i < LEDGER_SUB_TABS.length; i++) {
            final int idx = i;
            TextView tv = new TextView(host);
            tv.setText(LEDGER_SUB_TABS[i]);
            tv.setTextSize(12.5f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(4), dp(8), dp(4), dp(8));
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            subBtns[i] = tv;
            subBar.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));

            LinearLayout panel = new LinearLayout(host);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(0, dp(10), 0, 0);
            root.addView(panel, new LinearLayout.LayoutParams(-1, -2));
            subPanels[i] = panel;

            tv.setOnClickListener(v -> {
                selectTabs(subBtns, subPanels, idx);
                if (idx == 1 && refreshEntriesList != null) {
                    refreshEntriesList.run();
                } else if (idx == 2 && refreshStatsPanel != null) {
                    refreshStatsPanel.run();
                } else if (idx == 3 && refreshRecurringList != null) {
                    refreshRecurringList.run();
                }
            });
        }

        buildQuickEntrySubPanel(subPanels[0]);
        buildEntriesFilterSubPanel(subPanels[1]);
        buildStatsBudgetSubPanel(subPanels[2]);
        buildRecurringSubPanel(subPanels[3]);

        selectTabs(subBtns, subPanels, 0);
    }

    private void renderDashboard() {
        if (dashboardBox == null) {
            return;
        }
        dashboardBox.removeAllViews();
        String curMonth = currentMonthPrefix();
        List<LedgerBook.Entry> all = store.entries();
        List<LedgerBook.Entry> monthList = LedgerBook.filter(all, null,
                new LedgerBook.Filter("", curMonth, "", "", LedgerBook.EntryType.ALL));
        LedgerBook.Summary mSum = LedgerBook.summarize(monthList);
        LedgerBook.Summary allSum = LedgerBook.summarize(all);

        LinearLayout headerRow = new LinearLayout(host);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = makeLabel("本月账本概览（" + curMonth + "）", host.uiInk(), 14f, true);
        headerRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView countBadge = makeLabel("累计 " + allSum.entryCount + " 笔", host.uiMuted(), 12f, false);
        headerRow.addView(countBadge);
        dashboardBox.addView(headerRow);

        LinearLayout metrics = new LinearLayout(host);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.addView(makeMetricCell("本月支出", MoneyTool.display(mSum.expense), expenseColor),
                new LinearLayout.LayoutParams(0, -2, 1));
        metrics.addView(makeMetricCell("本月收入", MoneyTool.display(mSum.income), incomeColor),
                new LinearLayout.LayoutParams(0, -2, 1));
        metrics.addView(makeMetricCell("本月结余", MoneyTool.display(mSum.balance), host.uiAccent()),
                new LinearLayout.LayoutParams(0, -2, 1));
        dashboardBox.addView(metrics, topMarginLp(8));

        if (allSum.pendingReimbursement.signum() > 0) {
            TextView pending = makeLabel("待报销合计：" + MoneyTool.display(allSum.pendingReimbursement),
                    warnColor, 12.5f, false);
            dashboardBox.addView(pending, topMarginLp(6));
        }

        // 若设置了月度总预算，在仪表盘展示紧凑进度条
        BigDecimal totalBudget = store.budgets().get(LocalStore.BUDGET_ALL_KEY);
        if (totalBudget != null && totalBudget.signum() > 0) {
            try {
                LedgerBook.BudgetStatus bs = LedgerBook.evaluateBudget("", totalBudget, monthList);
                addBudgetProgressRow(dashboardBox, "月度总预算", bs, true);
            } catch (ToolException ignored) {
                // ignore
            }
        }
    }

    private LinearLayout makeMetricCell(String label, String value, int valueColor) {
        LinearLayout cell = new LinearLayout(host);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.addView(makeLabel(label, host.uiMuted(), 12f, false));
        TextView val = makeLabel(value, valueColor, 16.5f, true);
        val.setFontFeatureSettings("tnum");
        cell.addView(val, topMarginLp(2));
        return cell;
    }

    // ---------- Sub-panel 0: 快速记账 ----------

    private void buildQuickEntrySubPanel(LinearLayout panel) {
        LinearLayout card = makeCard();
        panel.addView(card);

        // 支出 / 收入 一键切换
        final boolean[] isIncome = {false};
        LinearLayout typeRow = new LinearLayout(host);
        typeRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView expBtn = makePill("支出", true);
        TextView incBtn = makePill("收入", false);
        LinearLayout.LayoutParams leftP = new LinearLayout.LayoutParams(0, -2, 1);
        leftP.rightMargin = dp(6);
        typeRow.addView(expBtn, leftP);
        typeRow.addView(incBtn, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(typeRow);

        Runnable updateTypeStyle = () -> {
            stylePill(expBtn, !isIncome[0], expenseColor);
            stylePill(incBtn, isIncome[0], incomeColor);
        };
        expBtn.setOnClickListener(v -> {
            isIncome[0] = false;
            updateTypeStyle.run();
        });
        incBtn.setOnClickListener(v -> {
            isIncome[0] = true;
            updateTypeStyle.run();
        });
        updateTypeStyle.run();

        // 金额（大号易读）与日期
        EditText amountEt = makeStyledField("金额，例如 28.50",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        amountEt.setTextSize(20f);
        amountEt.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        amountEt.setFontFeatureSettings("tnum");
        card.addView(makeLabel("金额（元）", host.uiMuted(), 12.5f, false), topMarginLp(10));
        card.addView(amountEt, topMarginLp(4));

        // 分类快捷标签 + 输入框
        card.addView(makeLabel("分类（点选或自填）", host.uiMuted(), 12.5f, false), topMarginLp(10));
        EditText categoryEt = makeStyledField("如：餐饮 / 交通 / 工资", InputType.TYPE_CLASS_TEXT);
        categoryEt.setText("餐饮");
        card.addView(buildChipGrid(QUICK_CATEGORIES, "餐饮", selected -> categoryEt.setText(selected)), topMarginLp(4));
        card.addView(categoryEt, topMarginLp(6));

        // 账户快捷标签
        final String[] selectedAccount = {QUICK_ACCOUNTS[0]};
        card.addView(makeLabel("账户", host.uiMuted(), 12.5f, false), topMarginLp(10));
        card.addView(buildChipGrid(QUICK_ACCOUNTS, selectedAccount[0], acct -> selectedAccount[0] = acct), topMarginLp(4));

        // 日期 + 备注 + 收据
        LinearLayout metaRow = new LinearLayout(host);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText dateEt = makeStyledField(LedgerBook.todayIso(), InputType.TYPE_CLASS_TEXT);
        dateEt.setText(LedgerBook.todayIso());
        EditText noteEt = makeStyledField("备注（如：午饭）", InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, -2, 1);
        dLp.rightMargin = dp(6);
        metaRow.addView(dateEt, dLp);
        metaRow.addView(noteEt, new LinearLayout.LayoutParams(0, -2, 1.3f));
        card.addView(metaRow, topMarginLp(10));

        EditText receiptEt = makeStyledField("收据编号 / 文件名（选填）", InputType.TYPE_CLASS_TEXT);
        card.addView(receiptEt, topMarginLp(6));

        // 主按钮：记一笔
        card.addView(makeActionButton("记一笔", false, () -> {
            try {
                String d = dateEt.getText().toString().trim();
                if (d.isEmpty()) {
                    d = LedgerBook.todayIso();
                }
                LocalDate parsed = DateDiff.parse(d, "日期");
                BigDecimal rawAmt = MoneyTool.parse(amountEt.getText().toString(), "金额");
                if (rawAmt.signum() == 0) {
                    throw new ToolException("金额为 0 的记录没有意义，请填写实际金额。");
                }
                // 保持既有约定：正数=支出，负数=收入；若用户直接输了负数也尊重
                BigDecimal signedAmt = isIncome[0] ? rawAmt.abs().negate() : rawAmt;
                String id = LocalStore.newId();
                LedgerBook.Entry entry = new LedgerBook.Entry(
                        id, parsed.toString(), signedAmt,
                        categoryEt.getText().toString().trim(),
                        noteEt.getText().toString().trim(), false,
                        receiptEt.getText().toString().trim(), false);
                store.add(entry);
                store.setEntryAccount(id, selectedAccount[0]);
                amountEt.setText("");
                noteEt.setText("");
                receiptEt.setText("");
                refreshAllLedgerViews();
                host.uiShow("已记录（" + selectedAccount[0] + "）。\n" + MoneyTools.summaryText(store));
            } catch (ToolException ex) {
                host.uiFail(ex);
            }
        }), topMarginLp(12));

        // 便捷行：导出 CSV + 查看汇总
        LinearLayout utilRow = new LinearLayout(host);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        Button summaryBtn = makeSecondaryButton("查看全部汇总", () -> host.uiShow(MoneyTools.summaryText(store)));
        Button csvBtn = makeSecondaryButton("导出 CSV", () -> {
            try {
                String csv = store.exportCsv();
                host.uiShow(csv.length() > 4000
                        ? csv.substring(0, 4000) + "\n…（共 " + csv.length() + " 字符，可点右上角「复制结果」）"
                        : csv);
            } catch (ToolException ex) {
                host.uiFail(ex);
            }
        });
        LinearLayout.LayoutParams uLeft = new LinearLayout.LayoutParams(0, -2, 1);
        uLeft.rightMargin = dp(6);
        utilRow.addView(summaryBtn, uLeft);
        utilRow.addView(csvBtn, new LinearLayout.LayoutParams(0, -2, 1));
        panel.addView(utilRow, topMarginLp(8));
    }

    // ---------- Sub-panel 1: 流水筛选 ----------

    private void buildEntriesFilterSubPanel(LinearLayout panel) {
        LinearLayout filterCard = makeCard();
        panel.addView(filterCard);

        EditText searchEt = makeStyledField("搜索备注、分类、账户、收据或日期…", InputType.TYPE_CLASS_TEXT);
        filterCard.addView(searchEt);

        final LedgerBook.EntryType[] activeType = {LedgerBook.EntryType.ALL};
        final String[] activeMonth = {""}; // 空=全部月份

        // 类型筛选
        String[] typeLabels = {"全部", "仅支出", "仅收入", "待报销"};
        filterCard.addView(buildChipGrid(typeLabels, "全部", label -> {
            if ("仅支出".equals(label)) activeType[0] = LedgerBook.EntryType.EXPENSE;
            else if ("仅收入".equals(label)) activeType[0] = LedgerBook.EntryType.INCOME;
            else if ("待报销".equals(label)) activeType[0] = LedgerBook.EntryType.PENDING_REIMBURSE;
            else activeType[0] = LedgerBook.EntryType.ALL;
            if (refreshEntriesList != null) refreshEntriesList.run();
        }), topMarginLp(8));

        // 月份筛选
        String thisM = currentMonthPrefix();
        String lastM = lastMonthPrefix();
        String[] monthLabels = {"全部月份", "本月(" + thisM + ")", "上月(" + lastM + ")"};
        filterCard.addView(buildChipGrid(monthLabels, "全部月份", label -> {
            if (label.startsWith("本月")) activeMonth[0] = thisM;
            else if (label.startsWith("上月")) activeMonth[0] = lastM;
            else activeMonth[0] = "";
            if (refreshEntriesList != null) refreshEntriesList.run();
        }), topMarginLp(6));

        TextView countHint = makeLabel("", host.uiMuted(), 12.5f, false);
        panel.addView(countHint, topMarginLp(8));

        LinearLayout listBox = new LinearLayout(host);
        listBox.setOrientation(LinearLayout.VERTICAL);
        panel.addView(listBox, topMarginLp(4));

        refreshEntriesList = () -> {
            listBox.removeAllViews();
            List<LedgerBook.Entry> all = store.entries();
            Map<String, String> accounts = store.entryAccounts();
            LedgerBook.Filter f = new LedgerBook.Filter(
                    searchEt.getText().toString(), activeMonth[0], "", "", activeType[0]);
            List<LedgerBook.Entry> filtered = LedgerBook.filter(all, accounts, f);
            LedgerBook.Summary fs = LedgerBook.summarize(filtered);
            countHint.setText("匹配 " + filtered.size() + " 条 · 支出 " + MoneyTool.display(fs.expense)
                    + " · 收入 " + MoneyTool.display(fs.income));
            if (filtered.isEmpty()) {
                LinearLayout empty = makeCard();
                empty.addView(makeLabel("暂无符合条件的账目记录。", host.uiMuted(), 14f, false));
                listBox.addView(empty, topMarginLp(4));
                return;
            }
            int limit = Math.min(filtered.size(), 50);
            for (int i = 0; i < limit; i++) {
                LedgerBook.Entry e = filtered.get(i);
                String acct = accounts.getOrDefault(e.id, "");
                listBox.addView(makeEntryRowCard(e, acct), topMarginLp(6));
            }
            if (filtered.size() > limit) {
                listBox.addView(makeLabel("仅展示前 " + limit + " 条，完整记录请导出 CSV 或缩小筛选范围。",
                        host.uiMuted(), 12f, false), topMarginLp(6));
            }
        };

        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (refreshEntriesList != null) {
                    refreshEntriesList.run();
                }
            }
        });
    }

    private LinearLayout makeEntryRowCard(LedgerBook.Entry e, String account) {
        LinearLayout card = makeCard();
        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        String cat = e.category.isEmpty() ? "未分类" : e.category;
        StringBuilder meta = new StringBuilder(cat);
        if (!account.isEmpty()) {
            meta.append(" · ").append(account);
        }
        if (e.recurring) {
            meta.append(" · 周期");
        }
        TextView title = makeLabel(meta.toString(), host.uiInk(), 14.5f, true);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        boolean isExpense = e.amount.signum() > 0;
        String amtStr = (isExpense ? "-" : "+") + MoneyTool.display(e.amount.abs());
        TextView amtTv = makeLabel(amtStr, isExpense ? expenseColor : incomeColor, 16f, true);
        amtTv.setFontFeatureSettings("tnum");
        top.addView(amtTv);
        card.addView(top);

        StringBuilder sub = new StringBuilder(e.date);
        if (!e.note.isEmpty()) {
            sub.append("  ").append(e.note);
        }
        if (!e.receipt.isEmpty()) {
            sub.append("  [收据:").append(e.receipt).append("]");
        }
        card.addView(makeLabel(sub.toString(), host.uiMuted(), 12.5f, false), topMarginLp(3));

        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);

        if (isExpense) {
            TextView reimbBtn = makeSmallInlineBtn(e.reimbursed ? "已报销 ✓" : "标记报销",
                    e.reimbursed ? incomeColor : host.uiAccent());
            reimbBtn.setOnClickListener(v -> {
                try {
                    store.update(new LedgerBook.Entry(e.id, e.date, e.amount, e.category,
                            e.note, !e.reimbursed, e.receipt, e.recurring));
                    refreshAllLedgerViews();
                } catch (ToolException ex) {
                    host.uiFail(ex);
                }
            });
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-2, -2);
            rLp.rightMargin = dp(8);
            actions.addView(reimbBtn, rLp);
        }

        TextView delBtn = makeSmallInlineBtn("删除", expenseColor);
        delBtn.setOnClickListener(v -> new AlertDialog.Builder(host)
                .setTitle("确认删除")
                .setMessage("将删除：\n" + e.date + "  " + MoneyTool.display(e.amount)
                        + "  " + cat + "  " + e.note + "\n\n删除后无法恢复，要继续吗？")
                .setPositiveButton("删除", (d, w) -> {
                    try {
                        store.delete(e.id, true);
                        refreshAllLedgerViews();
                        host.uiShow("已删除记录。");
                    } catch (ToolException ex) {
                        host.uiFail(ex);
                    }
                })
                .setNegativeButton("取消", null)
                .show());
        actions.addView(delBtn);
        card.addView(actions, topMarginLp(6));
        return card;
    }

    // ---------- Sub-panel 2: 统计与预算 ----------

    private void buildStatsBudgetSubPanel(LinearLayout panel) {
        final String[] statsMonth = {currentMonthPrefix()};
        String thisM = currentMonthPrefix();
        String lastM = lastMonthPrefix();
        String[] rangeLabels = {"本月(" + thisM + ")", "上月(" + lastM + ")", "全部时间"};
        panel.addView(buildChipGrid(rangeLabels, rangeLabels[0], label -> {
            if (label.startsWith("本月")) statsMonth[0] = thisM;
            else if (label.startsWith("上月")) statsMonth[0] = lastM;
            else statsMonth[0] = "";
            if (refreshStatsPanel != null) refreshStatsPanel.run();
        }));

        LinearLayout chartCard = makeCard();
        panel.addView(chartCard, topMarginLp(8));

        LinearLayout budgetCard = makeCard();
        panel.addView(budgetCard, topMarginLp(10));

        // 预算设置表单
        LinearLayout budgetForm = makeCard();
        budgetForm.addView(makeLabel("设置月度预算（留空分类=总预算，填 0 可清除）", host.uiInk(), 13.5f, true));
        LinearLayout bRow = new LinearLayout(host);
        bRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText bCatEt = makeStyledField("分类（留空=总预算）", InputType.TYPE_CLASS_TEXT);
        EditText bAmtEt = makeStyledField("月度限额，如 3000",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1);
        blp.rightMargin = dp(6);
        bRow.addView(bCatEt, blp);
        bRow.addView(bAmtEt, new LinearLayout.LayoutParams(0, -2, 1));
        budgetForm.addView(bRow, topMarginLp(6));
        budgetForm.addView(makeActionButton("保存预算", false, () -> {
            try {
                String raw = bAmtEt.getText().toString().trim();
                BigDecimal limit = raw.isEmpty() ? BigDecimal.ZERO : MoneyTool.parse(raw, "预算金额");
                store.setBudget(bCatEt.getText().toString().trim(), limit);
                bAmtEt.setText("");
                refreshAllLedgerViews();
                host.uiShow(limit.signum() > 0 ? "预算已更新。" : "已清除该预算项。");
            } catch (ToolException ex) {
                host.uiFail(ex);
            }
        }), topMarginLp(8));
        panel.addView(budgetForm, topMarginLp(10));

        refreshStatsPanel = () -> {
            chartCard.removeAllViews();
            budgetCard.removeAllViews();
            String periodLabel = statsMonth[0].isEmpty() ? "全部时间" : statsMonth[0];
            List<LedgerBook.Entry> entries = LedgerBook.filter(store.entries(), null,
                    new LedgerBook.Filter("", statsMonth[0], "", "", LedgerBook.EntryType.ALL));
            List<LedgerBook.CategoryStat> stats = LedgerBook.categoryBreakdown(entries, true);

            chartCard.addView(makeLabel("支出分类占比图表（" + periodLabel + "）", host.uiInk(), 14f, true));
            if (stats.isEmpty()) {
                chartCard.addView(makeLabel("该时段暂无支出记录。", host.uiMuted(), 13f, false), topMarginLp(6));
            } else {
                for (int i = 0; i < stats.size(); i++) {
                    LedgerBook.CategoryStat st = stats.get(i);
                    int barColor = CHART_COLORS[i % CHART_COLORS.length];
                    addCategoryBarRow(chartCard, st, barColor);
                }
            }

            // 预算执行列表（默认按所选月份，若选「全部时间」则按本月评估）
            String budgetMonth = statsMonth[0].isEmpty() ? currentMonthPrefix() : statsMonth[0];
            List<LedgerBook.Entry> monthEntries = LedgerBook.filter(store.entries(), null,
                    new LedgerBook.Filter("", budgetMonth, "", "", LedgerBook.EntryType.ALL));
            Map<String, BigDecimal> budgets = store.budgets();
            budgetCard.addView(makeLabel("预算执行情况（" + budgetMonth + "）", host.uiInk(), 14f, true));
            if (budgets.isEmpty()) {
                budgetCard.addView(makeLabel("尚未设置月度预算，可在下方添加总预算或分类预算。",
                        host.uiMuted(), 13f, false), topMarginLp(6));
            } else {
                for (Map.Entry<String, BigDecimal> kv : budgets.entrySet()) {
                    String catKey = LocalStore.BUDGET_ALL_KEY.equals(kv.getKey()) ? "" : kv.getKey();
                    String label = catKey.isEmpty() ? "月度总预算" : (catKey + " 预算");
                    try {
                        LedgerBook.BudgetStatus bs = LedgerBook.evaluateBudget(catKey, kv.getValue(), monthEntries);
                        addBudgetProgressRow(budgetCard, label, bs, false);
                    } catch (ToolException ignored) {
                        // ignore
                    }
                }
            }
        };
    }

    private void addCategoryBarRow(LinearLayout parent, LedgerBook.CategoryStat st, int barColor) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView nameTv = makeLabel(st.category + "（" + st.count + "笔）", host.uiInk(), 13f, false);
        top.addView(nameTv, new LinearLayout.LayoutParams(0, -2, 1));
        TextView valTv = makeLabel(MoneyTool.display(st.amount) + "  " + st.percent.toPlainString() + "%",
                host.uiInk(), 13f, true);
        valTv.setFontFeatureSettings("tnum");
        top.addView(valTv);
        row.addView(top);

        // 原生进度条轨道 + 彩色填充
        LinearLayout track = new LinearLayout(host);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(ToolUi.fill(chipBgColor, dp(4), Color.TRANSPARENT, 0));
        float fillWeight = Math.max(2f, Math.min(100f, st.percent.floatValue()));
        View fill = new View(host);
        fill.setBackground(ToolUi.fill(barColor, dp(4), Color.TRANSPARENT, 0));
        track.addView(fill, new LinearLayout.LayoutParams(0, dp(8), fillWeight));
        if (fillWeight < 100f) {
            track.addView(new View(host), new LinearLayout.LayoutParams(0, dp(8), 100f - fillWeight));
        }
        row.addView(track, topMarginLp(4));
        parent.addView(row, topMarginLp(8));
    }

    private void addBudgetProgressRow(LinearLayout parent, String label,
                                      LedgerBook.BudgetStatus bs, boolean compact) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.VERTICAL);

        int barColor = bs.overBudget ? expenseColor
                : (bs.percentUsed.floatValue() >= 80f ? warnColor : incomeColor);
        String rightText = bs.overBudget
                ? ("超支 " + MoneyTool.display(bs.remaining.abs()))
                : ("剩余 " + MoneyTool.display(bs.remaining));

        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.addView(makeLabel(label + "  " + MoneyTool.display(bs.spent) + " / " + MoneyTool.display(bs.limit),
                host.uiInk(), compact ? 12f : 13f, false), new LinearLayout.LayoutParams(0, -2, 1));
        TextView rightTv = makeLabel(rightText + " (" + bs.percentUsed.toPlainString() + "%)",
                barColor, compact ? 12f : 13f, true);
        rightTv.setFontFeatureSettings("tnum");
        top.addView(rightTv);
        row.addView(top);

        LinearLayout track = new LinearLayout(host);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(ToolUi.fill(chipBgColor, dp(4), Color.TRANSPARENT, 0));
        float pct = Math.max(0f, Math.min(100f, bs.percentUsed.floatValue()));
        if (pct > 0f) {
            View fill = new View(host);
            fill.setBackground(ToolUi.fill(barColor, dp(4), Color.TRANSPARENT, 0));
            track.addView(fill, new LinearLayout.LayoutParams(0, dp(compact ? 6 : 8), pct));
        }
        if (pct < 100f) {
            track.addView(new View(host), new LinearLayout.LayoutParams(0, dp(compact ? 6 : 8), 100f - pct));
        }
        row.addView(track, topMarginLp(4));
        parent.addView(row, topMarginLp(8));
    }

    // ---------- Sub-panel 3: 周期付款 ----------

    private void buildRecurringSubPanel(LinearLayout panel) {
        LinearLayout formCard = makeCard();
        formCard.addView(makeLabel("添加周期付款（仅记录与计算到期日，不后台提醒/自动扣款）",
                host.uiMuted(), 12.5f, false));

        EditText rName = makeStyledField("周期项目名，如：房租 / 会员订阅", InputType.TYPE_CLASS_TEXT);
        EditText rAmount = makeStyledField("每次金额，如：2000",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText rStart = makeStyledField("首次到期日（YYYY-MM-DD）", InputType.TYPE_CLASS_TEXT);
        rStart.setText(LedgerBook.todayIso());
        formCard.addView(rName, topMarginLp(6));

        LinearLayout amtDateRow = new LinearLayout(host);
        amtDateRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, -2, 1);
        lpL.rightMargin = dp(6);
        amtDateRow.addView(rAmount, lpL);
        amtDateRow.addView(rStart, new LinearLayout.LayoutParams(0, -2, 1));
        formCard.addView(amtDateRow, topMarginLp(6));

        Spinner rCycle = makeSpinner("每月", "每季", "每年", "每周", "每天");
        Spinner rCat = makeSpinner("住房", "订阅", "保险", "教育", "其他");
        LinearLayout spinRow = new LinearLayout(host);
        spinRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams spL = new LinearLayout.LayoutParams(0, dp(48), 1);
        spL.rightMargin = dp(6);
        spinRow.addView(rCycle, spL);
        spinRow.addView(rCat, new LinearLayout.LayoutParams(0, dp(48), 1));
        formCard.addView(spinRow, topMarginLp(6));

        formCard.addView(makeActionButton("添加周期付款", false, () -> {
            try {
                String n = rName.getText().toString().trim();
                if (n.isEmpty()) {
                    throw new ToolException("请填写周期项目名。");
                }
                BigDecimal amt = MoneyTool.parse(rAmount.getText().toString(), "金额");
                if (amt.signum() <= 0) {
                    throw new ToolException("周期金额必须大于 0。");
                }
                LocalDate start = DateDiff.parse(rStart.getText().toString(), "首次到期日");
                LedgerBook.Cycle cycle = MoneyTools.cycleOf(rCycle.getSelectedItemPosition());
                store.addRecurring(new LedgerBook.Recurring(
                        LocalStore.newId(), n, amt, start.toString(), cycle,
                        String.valueOf(rCat.getSelectedItem()), true));
                rName.setText("");
                rAmount.setText("");
                refreshAllLedgerViews();
                host.uiShow("已添加周期计划。\n" + MoneyTools.recurringText(store));
            } catch (ToolException ex) {
                host.uiFail(ex);
            }
        }), topMarginLp(10));
        panel.addView(formCard);

        LinearLayout plansBox = new LinearLayout(host);
        plansBox.setOrientation(LinearLayout.VERTICAL);
        panel.addView(plansBox, topMarginLp(8));

        panel.addView(makeSecondaryButton("查看周期到期汇总文本",
                () -> host.uiShow(MoneyTools.recurringText(store))), topMarginLp(8));

        refreshRecurringList = () -> {
            plansBox.removeAllViews();
            List<LedgerBook.Recurring> plans = store.recurring();
            if (plans.isEmpty()) {
                LinearLayout empty = makeCard();
                empty.addView(makeLabel("还没有周期付款计划。", host.uiMuted(), 13.5f, false));
                plansBox.addView(empty);
                return;
            }
            LocalDate today = LocalDate.now();
            BigDecimal monthlyTotal = BigDecimal.ZERO;
            for (LedgerBook.Recurring p : plans) {
                LinearLayout card = makeCard();
                LinearLayout head = new LinearLayout(host);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.addView(makeLabel(p.name + "（" + p.cycle.label + " · " + p.category + "）",
                        host.uiInk(), 14f, true), new LinearLayout.LayoutParams(0, -2, 1));
                TextView amt = makeLabel(MoneyTool.display(p.amount), expenseColor, 15f, true);
                amt.setFontFeatureSettings("tnum");
                head.addView(amt);
                card.addView(head);

                try {
                    LedgerBook.Due due = LedgerBook.computeDue(p, today, 500);
                    BigDecimal monthly = LedgerBook.monthlyEquivalent(p);
                    monthlyTotal = monthlyTotal.add(monthly);
                    card.addView(makeLabel("下次到期：" + due.text + " · 折合每月约 " + MoneyTool.display(monthly),
                            host.uiMuted(), 12.5f, false), topMarginLp(4));
                } catch (ToolException ex) {
                    card.addView(makeLabel("到期计算失败：" + ex.getMessage(), warnColor, 12.5f, false), topMarginLp(4));
                }

                LinearLayout acts = new LinearLayout(host);
                acts.setOrientation(LinearLayout.HORIZONTAL);
                acts.setGravity(Gravity.END);
                TextView logPaid = makeSmallInlineBtn("记为本期已付", host.uiAccent());
                logPaid.setOnClickListener(v -> {
                    try {
                        String id = LocalStore.newId();
                        store.add(new LedgerBook.Entry(id, LedgerBook.todayIso(), p.amount,
                                p.category, p.name + "（周期付款）", false, "", true));
                        refreshAllLedgerViews();
                        host.uiShow("已将「" + p.name + "」" + MoneyTool.display(p.amount) + " 记入个人账本。");
                    } catch (ToolException ex) {
                        host.uiFail(ex);
                    }
                });
                LinearLayout.LayoutParams lpAct = new LinearLayout.LayoutParams(-2, -2);
                lpAct.rightMargin = dp(8);
                acts.addView(logPaid, lpAct);

                TextView delPlan = makeSmallInlineBtn("删除", expenseColor);
                delPlan.setOnClickListener(v -> new AlertDialog.Builder(host)
                        .setTitle("确认删除周期计划")
                        .setMessage("确定删除「" + p.name + "」（" + MoneyTool.display(p.amount) + "/" + p.cycle.label + "）吗？")
                        .setPositiveButton("删除", (d, w) -> {
                            try {
                                store.deleteRecurring(p.id, true);
                                refreshAllLedgerViews();
                            } catch (ToolException ex) {
                                host.uiFail(ex);
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show());
                acts.addView(delPlan);
                card.addView(acts, topMarginLp(6));
                plansBox.addView(card, topMarginLp(6));
            }
            plansBox.addView(makeLabel("全部周期项目折合每月约 " + MoneyTool.display(monthlyTotal),
                    host.uiAccent(), 13f, true), topMarginLp(6));
        };
    }

    // ==================== Tab 1: AA 分账（Splitwise / Tricount 风格） ====================

    private static final class ParticipantRowHolder {
        final LinearLayout container;
        final EditText nameEt;
        final EditText paidEt;
        final EditText modeValEt;
        final TextView removeBtn;

        ParticipantRowHolder(LinearLayout container, EditText nameEt, EditText paidEt,
                             EditText modeValEt, TextView removeBtn) {
            this.container = container;
            this.nameEt = nameEt;
            this.paidEt = paidEt;
            this.modeValEt = modeValEt;
            this.removeBtn = removeBtn;
        }
    }

    private void buildSplitTab(LinearLayout root) {
        LinearLayout formCard = makeCard();
        root.addView(formCard);

        formCard.addView(makeLabel("多人垫付 AA 分账 · 最少转账路径（BigDecimal 分毫精准）",
                host.uiMuted(), 12.5f, false));

        EditText titleEt = makeStyledField("账单名称，如：周五火锅 / 周末露营", InputType.TYPE_CLASS_TEXT);
        formCard.addView(titleEt, topMarginLp(6));

        // 4 种分摊模式选择
        String[] modeLabels = {"平均", "份数/权重", "百分比%", "指定金额"};
        List<ParticipantRowHolder> rows = new ArrayList<>();
        LinearLayout rowsBox = new LinearLayout(host);
        rowsBox.setOrientation(LinearLayout.VERTICAL);

        Runnable syncModeUi = () -> {
            boolean showExtra = activeSplitMode != MoneyTool.SplitMode.EQUAL;
            String extraHint = activeSplitMode == MoneyTool.SplitMode.WEIGHTED ? "份数(如1)"
                    : activeSplitMode == MoneyTool.SplitMode.PERCENT ? "占比%(和=100)"
                    : "应付金额¥";
            for (ParticipantRowHolder h : rows) {
                h.modeValEt.setVisibility(showExtra ? View.VISIBLE : View.GONE);
                h.modeValEt.setHint(extraHint);
                h.removeBtn.setVisibility(rows.size() > 2 ? View.VISIBLE : View.GONE);
            }
        };

        formCard.addView(buildChipGrid(modeLabels, modeLabels[0], selected -> {
            if ("份数/权重".equals(selected)) activeSplitMode = MoneyTool.SplitMode.WEIGHTED;
            else if ("百分比%".equals(selected)) activeSplitMode = MoneyTool.SplitMode.PERCENT;
            else if ("指定金额".equals(selected)) activeSplitMode = MoneyTool.SplitMode.EXACT;
            else activeSplitMode = MoneyTool.SplitMode.EQUAL;
            syncModeUi.run();
        }), topMarginLp(8));

        formCard.addView(rowsBox, topMarginLp(6));

        Runnable addRow = () -> {
            int idx = rows.size() + 1;
            String defaultName = idx == 1 ? "我" : ("成员 " + idx);
            ParticipantRowHolder holder = createParticipantRow(defaultName, rows, rowsBox, syncModeUi);
            rows.add(holder);
            rowsBox.addView(holder.container, topMarginLp(6));
            syncModeUi.run();
        };
        addRow.run();
        addRow.run();
        addRow.run();

        LinearLayout addRowBar = new LinearLayout(host);
        addRowBar.setOrientation(LinearLayout.HORIZONTAL);
        Button addMemberBtn = makeSecondaryButton("+ 添加成员", addRow);
        Button calcBtn = makeActionButton("立即计算分账", false, () -> { /* wired below */ });
        LinearLayout.LayoutParams lBtn = new LinearLayout.LayoutParams(0, -2, 0.9f);
        lBtn.rightMargin = dp(6);
        addRowBar.addView(addMemberBtn, lBtn);
        addRowBar.addView(calcBtn, new LinearLayout.LayoutParams(0, -2, 1.3f));
        formCard.addView(addRowBar, topMarginLp(10));

        // 结算可视化卡片（含成员净额、最少转账与「记入我的账本」按钮）
        LinearLayout resultCard = makeCard();
        resultCard.setVisibility(View.GONE);
        root.addView(resultCard, topMarginLp(10));

        // 多笔群组账单卡片（Splitwise / Tricount 风格）
        LinearLayout groupCard = makeCard();
        root.addView(groupCard, topMarginLp(10));
        Runnable[] refreshGroupRef = new Runnable[1];

        calcBtn.setOnClickListener(v -> {
            try {
                MoneyTool.GroupExpense parsed = parseSplitForm(titleEt, rows);
                MoneyTool.Settlement s = MoneyTool.settle(
                        parsed.names, parsed.paidAmounts, parsed.mode, parsed.modeValues);
                lastSettlement = s;
                lastSplitTitle = parsed.title.isEmpty() ? "AA 分账" : parsed.title;
                renderSettlementCard(resultCard, s, lastSplitTitle, false, refreshGroupRef);
                host.uiShow(s.formatSummary(lastSplitTitle));
            } catch (ToolException ex) {
                host.uiFail(ex);
            }
        });

        // 多笔群组账单操作区
        groupCard.addView(makeLabel("多笔群组账单 & 债务简化（旅行/聚会适用）", host.uiInk(), 14f, true));
        groupCard.addView(makeLabel("把多笔不同人垫付的账单加入群组，统一合并算出全局最少转账，并可记录已结清款项。",
                host.uiMuted(), 12.5f, false), topMarginLp(3));

        LinearLayout gBtns = new LinearLayout(host);
        gBtns.setOrientation(LinearLayout.HORIZONTAL);
        Button addGroupBtn = makeSecondaryButton("加入群组账单", () -> {
            try {
                MoneyTool.GroupExpense exp = parseSplitForm(titleEt, rows);
                // 先校验合法性
                MoneyTool.settle(exp.names, exp.paidAmounts, exp.mode, exp.modeValues);
                store.addGroupExpense(exp);
                if (refreshGroupRef[0] != null) refreshGroupRef[0].run();
                host.uiShow("已加入群组账单：「" + (exp.title.isEmpty() ? "未命名账单" : exp.title) + "」。");
            } catch (ToolException ex) {
                host.uiFail(ex);
            }
        });
        Button settleGroupBtn = makeActionButton("合并最优结算", false, () -> {
            try {
                List<MoneyTool.GroupExpense> exps = store.groupExpenses();
                List<LedgerBook.SettleRecord> records = store.settleRecords();
                List<MoneyTool.Transfer> paid = new ArrayList<>(records.size());
                for (LedgerBook.SettleRecord r : records) {
                    paid.add(new MoneyTool.Transfer(r.from, r.to, r.amount));
                }
                MoneyTool.Settlement s = MoneyTool.settleGroup(exps, paid);
                lastSettlement = s;
                lastSplitTitle = "群组合并结算（" + exps.size() + " 笔账单）";
                renderSettlementCard(resultCard, s, lastSplitTitle, true, refreshGroupRef);
                host.uiShow(s.formatSummary(lastSplitTitle));
            } catch (ToolException ex) {
                host.uiFail(ex);
            }
        });
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(0, -2, 1);
        gl.rightMargin = dp(6);
        gBtns.addView(addGroupBtn, gl);
        gBtns.addView(settleGroupBtn, new LinearLayout.LayoutParams(0, -2, 1));
        groupCard.addView(gBtns, topMarginLp(8));

        LinearLayout groupListBox = new LinearLayout(host);
        groupListBox.setOrientation(LinearLayout.VERTICAL);
        groupCard.addView(groupListBox, topMarginLp(8));

        refreshGroupRef[0] = () -> {
            groupListBox.removeAllViews();
            List<MoneyTool.GroupExpense> exps = store.groupExpenses();
            List<LedgerBook.SettleRecord> records = store.settleRecords();
            if (exps.isEmpty() && records.isEmpty()) {
                groupListBox.addView(makeLabel("当前群组暂无累计账单。", host.uiMuted(), 12.5f, false));
                return;
            }
            if (!exps.isEmpty()) {
                groupListBox.addView(makeLabel("已累计账单（" + exps.size() + " 笔）：", host.uiInk(), 13f, true));
                for (MoneyTool.GroupExpense e : exps) {
                    BigDecimal sum = BigDecimal.ZERO;
                    for (BigDecimal p : e.paidAmounts) sum = sum.add(p);
                    String label = "· " + (e.title.isEmpty() ? "未命名" : e.title)
                            + "  " + MoneyTool.display(sum) + "  (" + e.mode.label + " · " + e.names.size() + "人)";
                    groupListBox.addView(makeLabel(label, host.uiMuted(), 12.5f, false), topMarginLp(2));
                }
            }
            if (!records.isEmpty()) {
                groupListBox.addView(makeLabel("已结清记录（" + records.size() + " 笔）：",
                        incomeColor, 13f, true), topMarginLp(6));
                for (LedgerBook.SettleRecord r : records) {
                    groupListBox.addView(makeLabel("✓ " + r.date + "  " + r.from + " → " + r.to
                            + "  " + MoneyTool.display(r.amount), host.uiMuted(), 12.5f, false), topMarginLp(2));
                }
            }
            TextView clearBtn = makeSmallInlineBtn("清空群组账单与结清记录", expenseColor);
            clearBtn.setOnClickListener(v -> new AlertDialog.Builder(host)
                    .setTitle("确认清空群组")
                    .setMessage("将清空当前 " + exps.size() + " 笔群组账单与 " + records.size() + " 笔结清记录，无法恢复。")
                    .setPositiveButton("清空", (d, w) -> {
                        try {
                            store.clearGroupBook(true);
                            refreshGroupRef[0].run();
                            host.uiShow("已清空群组账单。");
                        } catch (ToolException ex) {
                            host.uiFail(ex);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show());
            groupListBox.addView(clearBtn, topMarginLp(8));
        };
        refreshGroupRef[0].run();
    }

    private ParticipantRowHolder createParticipantRow(String defaultName,
                                                      List<ParticipantRowHolder> rows,
                                                      LinearLayout rowsBox,
                                                      Runnable syncModeUi) {
        LinearLayout container = new LinearLayout(host);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);

        EditText nameEt = makeStyledField("姓名", InputType.TYPE_CLASS_TEXT);
        nameEt.setText(defaultName);
        EditText paidEt = makeStyledField("实付¥",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText modeValEt = makeStyledField("份数",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        modeValEt.setVisibility(View.GONE);

        TextView removeBtn = new TextView(host);
        removeBtn.setText("×");
        removeBtn.setContentDescription("移除成员");
        removeBtn.setTextColor(expenseColor);
        removeBtn.setTextSize(18f);
        removeBtn.setGravity(Gravity.CENTER);
        removeBtn.setMinWidth(dp(48));
        removeBtn.setMinHeight(dp(48));
        removeBtn.setPadding(dp(8), dp(4), dp(8), dp(4));

        LinearLayout.LayoutParams lpName = new LinearLayout.LayoutParams(0, -2, 1.0f);
        lpName.rightMargin = dp(5);
        LinearLayout.LayoutParams lpPaid = new LinearLayout.LayoutParams(0, -2, 1.0f);
        lpPaid.rightMargin = dp(5);
        LinearLayout.LayoutParams lpMode = new LinearLayout.LayoutParams(0, -2, 0.9f);
        lpMode.rightMargin = dp(4);

        container.addView(nameEt, lpName);
        container.addView(paidEt, lpPaid);
        container.addView(modeValEt, lpMode);
        container.addView(removeBtn, new LinearLayout.LayoutParams(-2, -2));

        ParticipantRowHolder holder = new ParticipantRowHolder(container, nameEt, paidEt, modeValEt, removeBtn);
        removeBtn.setOnClickListener(v -> {
            if (rows.size() > 2) {
                rows.remove(holder);
                rowsBox.removeView(container);
                syncModeUi.run();
            }
        });
        return holder;
    }

    private MoneyTool.GroupExpense parseSplitForm(EditText titleEt, List<ParticipantRowHolder> rows)
            throws ToolException {
        List<String> names = new ArrayList<>(rows.size());
        List<BigDecimal> paid = new ArrayList<>(rows.size());
        List<BigDecimal> vals = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            ParticipantRowHolder h = rows.get(i);
            String name = h.nameEt.getText().toString().trim();
            if (name.isEmpty()) {
                name = "成员 " + (i + 1);
            }
            names.add(name);
            String pText = h.paidEt.getText().toString().trim();
            BigDecimal pAmt = pText.isEmpty() ? BigDecimal.ZERO : MoneyTool.parse(pText, name + "的实付金额");
            paid.add(pAmt);

            if (activeSplitMode != MoneyTool.SplitMode.EQUAL) {
                String vText = h.modeValEt.getText().toString().trim();
                BigDecimal vAmt;
                if (activeSplitMode == MoneyTool.SplitMode.WEIGHTED) {
                    vAmt = vText.isEmpty() ? BigDecimal.ONE : MoneyTool.parse(vText, name + "的份数");
                } else {
                    vAmt = vText.isEmpty() ? BigDecimal.ZERO : MoneyTool.parse(vText, name + "的分摊数值");
                }
                vals.add(vAmt);
            }
        }
        String title = titleEt.getText().toString().trim();
        return new MoneyTool.GroupExpense(LocalStore.newId(), title, LedgerBook.todayIso(),
                activeSplitMode, names, paid, vals);
    }

    private void renderSettlementCard(LinearLayout card, MoneyTool.Settlement s, String title,
                                      boolean allowSettleRecord, Runnable[] refreshGroupRef) {
        card.removeAllViews();
        card.setVisibility(View.VISIBLE);

        card.addView(makeLabel(title + " · 总额 " + MoneyTool.display(s.total),
                host.uiInk(), 15f, true));

        for (MoneyTool.Participant p : s.participants) {
            LinearLayout row = new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(makeLabel(p.name + "（实付 " + MoneyTool.display(p.paid)
                    + " / 应付 " + MoneyTool.display(p.share) + "）", host.uiMuted(), 12.5f, false),
                    new LinearLayout.LayoutParams(0, -2, 1));
            String netStr = p.net.signum() > 0 ? ("+" + MoneyTool.display(p.net))
                    : p.net.signum() < 0 ? ("-" + MoneyTool.display(p.net.abs())) : "已平";
            int netColor = p.net.signum() > 0 ? incomeColor
                    : p.net.signum() < 0 ? expenseColor : host.uiMuted();
            TextView netTv = makeLabel(netStr, netColor, 13.5f, true);
            netTv.setFontFeatureSettings("tnum");
            row.addView(netTv);
            card.addView(row, topMarginLp(4));
        }

        card.addView(makeLabel(s.transfers.isEmpty()
                ? "所有成员已结平，无需转账。"
                : "最少转账方案（" + s.transfers.size() + " 笔）：", host.uiAccent(), 13.5f, true), topMarginLp(10));

        for (MoneyTool.Transfer t : s.transfers) {
            LinearLayout tr = new LinearLayout(host);
            tr.setOrientation(LinearLayout.HORIZONTAL);
            tr.setGravity(Gravity.CENTER_VERTICAL);
            TextView desc = makeLabel(t.from + "  →  " + t.to + "    " + MoneyTool.display(t.amount),
                    host.uiInk(), 14f, true);
            desc.setFontFeatureSettings("tnum");
            tr.addView(desc, new LinearLayout.LayoutParams(0, -2, 1));
            if (allowSettleRecord) {
                TextView markBtn = makeSmallInlineBtn("标记已结清", incomeColor);
                markBtn.setOnClickListener(v -> {
                    try {
                        store.addSettleRecord(new LedgerBook.SettleRecord(
                                LocalStore.newId(), LedgerBook.todayIso(),
                                t.from, t.to, t.amount, title));
                        if (refreshGroupRef[0] != null) refreshGroupRef[0].run();
                        host.uiShow("已记录结清：" + t.from + " → " + t.to + " " + MoneyTool.display(t.amount)
                                + "。\n可再次点击「合并最优结算」查看剩余余额。");
                    } catch (ToolException ex) {
                        host.uiFail(ex);
                    }
                });
                tr.addView(markBtn);
            }
            card.addView(tr, topMarginLp(5));
        }

        // 一键记入个人账本（只记自己的应付份额）
        card.addView(makeSecondaryButton("将我的份额记入 B05 个人账本", () -> promptLogMyShare(s, title)),
                topMarginLp(10));
    }

    private void promptLogMyShare(MoneyTool.Settlement s, String title) {
        if (s == null || s.participants.isEmpty()) {
            return;
        }
        String[] items = new String[s.participants.size()];
        for (int i = 0; i < s.participants.size(); i++) {
            MoneyTool.Participant p = s.participants.get(i);
            items[i] = p.name + "（应付 " + MoneyTool.display(p.share) + "）";
        }
        new AlertDialog.Builder(host)
                .setTitle("选择你在本次分账中的身份")
                .setItems(items, (dialog, which) -> {
                    MoneyTool.Participant chosen = s.participants.get(which);
                    if (chosen.share.signum() <= 0) {
                        host.uiShow(chosen.name + " 本次应付为 0，无需记入账本。");
                        return;
                    }
                    try {
                        String id = LocalStore.newId();
                        store.add(new LedgerBook.Entry(
                                id, LedgerBook.todayIso(), chosen.share,
                                "AA分账", title + "（" + chosen.name + "份额）",
                                false, "", false));
                        store.setEntryAccount(id, QUICK_ACCOUNTS[0]);
                        refreshAllLedgerViews();
                        host.uiShow("已将 " + chosen.name + " 的份额 " + MoneyTool.display(chosen.share)
                                + " 记入个人账本！\n\n" + s.formatSummary(title));
                    } catch (ToolException ex) {
                        host.uiFail(ex);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 原生 View 样式辅助 ====================

    private int dp(float n) {
        return host.uiDp(n);
    }

    private LinearLayout.LayoutParams topMarginLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        card.setBackground(ToolUi.fill(host.uiSurface(), dp(14), outlineColor, dp(1)));
        return card;
    }

    private TextView makeLabel(String text, int color, float sizeSp, boolean bold) {
        TextView tv = new TextView(host);
        tv.setText(text);
        ToolUi.text(tv, color, sizeSp);
        if (bold) {
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        }
        return tv;
    }

    private EditText makeStyledField(String hint, int inputType) {
        EditText et = new EditText(host);
        et.setHint(hint);
        et.setTextColor(host.uiInk());
        et.setHintTextColor(host.uiMuted());
        et.setTextSize(15f);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(ToolUi.fill(host.uiSurface(), dp(10), outlineColor, dp(1)));
        return et;
    }

    private Spinner makeSpinner(String... choices) {
        Spinner sp = new Spinner(host);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                host, android.R.layout.simple_spinner_item, choices) {
            @Override public View getView(int p, View convert, android.view.ViewGroup parent) {
                TextView v = (TextView) super.getView(p, convert, parent);
                ToolUi.text(v, host.uiInk(), 14.5f);
                return v;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(adapter);
        sp.setBackground(ToolUi.fill(host.uiSurface(), dp(10), outlineColor, dp(1)));
        sp.setPadding(dp(10), 0, dp(10), 0);
        return sp;
    }

    private TextView makePill(String text, boolean selected) {
        TextView tv = new TextView(host);
        tv.setText(text);
        tv.setTextSize(13.5f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        stylePill(tv, selected, host.uiAccent());
        return tv;
    }

    private void stylePill(TextView tv, boolean selected, int activeBg) {
        int activeText = Color.luminance(activeBg) > 0.45f ? Color.parseColor("#0D1B2A") : Color.WHITE;
        tv.setTextColor(selected ? activeText : host.uiMuted());
        tv.setBackground(ToolUi.fill(selected ? activeBg : chipBgColor, dp(10), Color.TRANSPARENT, 0));
    }

    private LinearLayout buildChipGrid(String[] labels, String initial, java.util.function.Consumer<String> onPick) {
        LinearLayout grid = new LinearLayout(host);
        grid.setOrientation(LinearLayout.VERTICAL);
        List<TextView> chips = new ArrayList<>(labels.length);
        int perRow = labels.length <= 4 ? labels.length : 5;
        LinearLayout row = null;
        for (int i = 0; i < labels.length; i++) {
            if (i % perRow == 0) {
                row = new LinearLayout(host);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                if (i > 0) rlp.topMargin = dp(5);
                grid.addView(row, rlp);
            }
            final String label = labels[i];
            TextView chip = new TextView(host);
            chip.setText(label);
            chip.setTextSize(12f);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setPadding(dp(4), dp(7), dp(4), dp(7));
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            chips.add(chip);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1);
            if ((i + 1) % perRow != 0 && i + 1 < labels.length) {
                clp.rightMargin = dp(5);
            }
            row.addView(chip, clp);

            boolean isInit = label.equals(initial);
            stylePill(chip, isInit, host.uiAccent());
            chip.setOnClickListener(v -> {
                for (TextView other : chips) {
                    stylePill(other, other == chip, host.uiAccent());
                }
                onPick.accept(label);
            });
        }
        return grid;
    }

    private Button makeActionButton(String label, boolean destructive, Runnable action) {
        Button b = new Button(host);
        b.setText(label);
        int bg = destructive ? Color.parseColor("#B3261E") : host.uiAccent();
        ToolUi.text(b, destructive ? Color.WHITE : onAccentText, 14.5f);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(host, bg, dp(12), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> {
            try {
                action.run();
            } catch (Exception | LinkageError ex) {
                host.uiFail(ex);
            }
        });
        return b;
    }

    private Button makeSecondaryButton(String label, Runnable action) {
        Button b = new Button(host);
        b.setText(label);
        ToolUi.text(b, host.uiAccent(), 13.5f);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(host, chipBgColor, dp(12), outlineColor, dp(1)));
        b.setOnClickListener(v -> {
            try {
                action.run();
            } catch (Exception | LinkageError ex) {
                host.uiFail(ex);
            }
        });
        return b;
    }

    private TextView makeSmallInlineBtn(String label, int color) {
        TextView tv = new TextView(host);
        tv.setText(label);
        ToolUi.text(tv, color, 12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
        tv.setBackground(ToolUi.fill(chipBgColor, dp(8), Color.TRANSPARENT, 0));
        return tv;
    }

    private static String currentMonthPrefix() {
        String today = LedgerBook.todayIso();
        return today.length() >= 7 ? today.substring(0, 7) : today;
    }

    private static String lastMonthPrefix() {
        LocalDate last = LocalDate.now().minusMonths(1);
        return LedgerBook.formatDate(last).substring(0, 7);
    }
}
