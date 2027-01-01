package cn.xianhua.pocketkit.local;

import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import cn.xianhua.pocketkit.LocalToolsActivity;
import cn.xianhua.pocketkit.core.ChineseNumber;
import cn.xianhua.pocketkit.core.LedgerBook;
import cn.xianhua.pocketkit.core.MoneyTool;
import cn.xianhua.pocketkit.core.ToolException;

/** B02 单位价格比价、B05 极简记账 / 收据报销 / 周期付款。 */
public final class MoneyTools implements LocalTool {

    @Override public String[] ids() {
        return new String[]{"B02", "B05"};
    }

    @Override public Map<String, String> limitations() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("B02", "只做同一货币下的单位价格比较。单位不同会直接拒绝比较，"
                + "因为「每 100g」和「每片」放在一起没有意义。"
                + "金额全部用 BigDecimal 且保留两位小数，不用 double 算钱。"
                + "不做汇率换算（那是 052 的范围）。");
        m.put("B05", "数据只存在本机（SharedPreferences），不上传、不联网、不需要账号。"
                + "支持记账增删改查、分类/账户筛选、分类占比图表、月度预算、报销状态、周期付款，"
                + "以及多人 AA 分账（均摊/份数/百分比/指定金额、多笔群组债务简化、最少转账与结清记录）。"
                + "周期付款只做「还有几天到期」的记录与计算：不会在后台提醒、不会自动扣款、不发起任何网络请求。"
                + "CSV 导出做了公式注入防护（以 = + - @ 开头的内容会被加上单引号）。"
                + "删除与清空必须先确认。");
        return m;
    }

    @Override public void install(LocalToolsActivity host) {
        if ("B02".equals(host.toolIdOf())) {
            installCompare(host);
        } else {
            installLedger(host);
        }
    }

    // ---------- B02 比价 ----------

    private void installCompare(LocalToolsActivity host) {
        host.uiNote("同一种商品，不同规格/不同店家，谁更划算？"
                + "所有报价必须用同一个单位（例如都用 g），否则无法比较。");

        EditText unit = host.uiField("单位（所有报价必须一致）", "g");
        unit.setText("g");

        List<EditText[]> rows = new ArrayList<>();
        LinearLayout rowBox = new LinearLayout(host);
        rowBox.setOrientation(LinearLayout.VERTICAL);
        host.uiAdd(rowBox);

        for (int i = 0; i < 3; i++) {
            addOfferRow(host, rowBox, rows, i);
        }

        host.uiButton("再加一行报价", () -> addOfferRow(host, rowBox, rows, rows.size()));

        host.uiButton("开始比价", () -> {
            try {
                String u = unit.getText().toString().trim();
                if (u.isEmpty()) {
                    throw new ToolException("请填写单位，例如 g、ml、片。");
                }
                List<MoneyTool.Offer> offers = new ArrayList<>();
                for (int i = 0; i < rows.size(); i++) {
                    EditText[] r = rows.get(i);
                    String label = r[0].getText().toString().trim();
                    String priceText = r[1].getText().toString().trim();
                    String amountText = r[2].getText().toString().trim();
                    if (priceText.isEmpty() && amountText.isEmpty()) {
                        continue;
                    }
                    if (label.isEmpty()) {
                        label = "第 " + (i + 1) + " 个报价";
                    }
                    BigDecimal price = MoneyTool.parse(priceText, label + "的价格");
                    BigDecimal amount = MoneyTool.parse(amountText, label + "的数量");
                    if (amount.signum() <= 0) {
                        throw new ToolException(label + "的数量必须大于 0。");
                    }
                    offers.add(new MoneyTool.Offer(label, price, amount, u));
                }
                if (offers.size() < 2) {
                    throw new ToolException("至少填写两条报价才能比价。"
                            + "现在只读到 " + offers.size() + " 条。");
                }
                MoneyTool.Comparison c = MoneyTool.compare(offers);
                StringBuilder sb = new StringBuilder();
                sb.append("单价（每 1 ").append(u).append("）：\n");
                List<Integer> order = new ArrayList<>();
                for (int i = 0; i < offers.size(); i++) {
                    order.add(i);
                }
                final BigDecimal[] prices = c.unitPrices;
                order.sort((x, y) -> Double.compare(prices[x].doubleValue(), prices[y].doubleValue()));
                for (int rank = 0; rank < order.size(); rank++) {
                    int i = order.get(rank);
                    MoneyTool.Offer o = offers.get(i);
                    BigDecimal per = prices[i];
                    sb.append(rank == 0 ? "★ " : "  ");
                    sb.append(o.label).append("  ").append(MoneyTool.display(o.price))
                            .append(" / ").append(MoneyTool.plain(o.amount)).append(u)
                            .append("   →  每 100").append(u).append(" 约 ")
                            .append(MoneyTool.plain(MoneyTool.perHundred(per))).append(" 元\n");
                }
                sb.append('\n');
                sb.append("最划算：").append(c.best.label)
                        .append("（").append(MoneyTool.display(c.best.price)).append("）\n");
                if (offers.size() > 1) {
                    sb.append("最不划算：").append(c.worst.label)
                            .append("，单价比最划算的贵 ").append(c.worstExtraPercent.toPlainString())
                            .append("%\n");
                }
                sb.append("\n按最划算的单价买 ").append(MoneyTool.plain(c.best.amount)).append(u)
                        .append(" 需要 ").append(MoneyTool.display(c.baselineTotal)).append('\n');
                sb.append("\n金额用 BigDecimal 计算并保留两位小数，不用浮点。");
                host.uiShow(sb.toString());
            } catch (ToolException e) {
                host.uiFail(e);
            }
        });
    }

    private void addOfferRow(LocalToolsActivity host, LinearLayout box,
                             List<EditText[]> rows, int index) {
        int outline = android.graphics.Color.argb(60, 128, 145, 175);
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(host.uiDp(12), host.uiDp(10), host.uiDp(12), host.uiDp(10));
        card.setBackground(cn.xianhua.pocketkit.ToolUi.fill(host.uiSurface(), host.uiDp(14), outline, host.uiDp(1)));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = host.uiDp(8);

        TextView title = new TextView(host);
        title.setText("报价 " + (index + 1));
        title.setTextColor(host.uiAccent());
        title.setTextSize(13);
        card.addView(title);

        EditText label = styledOfferInput(host, "名称或店家（如：超市大袋装）", android.text.InputType.TYPE_CLASS_TEXT, outline);
        EditText price = styledOfferInput(host, "总价格，例如 19.90",
                android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL, outline);
        EditText amount = styledOfferInput(host, "总数量，例如 500",
                android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL, outline);
        card.addView(label);
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, -2, 1);
        leftLp.rightMargin = host.uiDp(6);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, -2, 1);
        row.addView(price, leftLp);
        row.addView(amount, rightLp);
        card.addView(row);
        box.addView(card, cardLp);
        rows.add(new EditText[]{label, price, amount});
    }

    private EditText styledOfferInput(LocalToolsActivity host, String hint, int inputType, int outline) {
        EditText et = new EditText(host);
        et.setHint(hint);
        et.setTextColor(host.uiInk());
        et.setHintTextColor(host.uiMuted());
        et.setTextSize(15);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setPadding(host.uiDp(12), host.uiDp(10), host.uiDp(12), host.uiDp(10));
        et.setBackground(cn.xianhua.pocketkit.ToolUi.fill(host.uiSurface(), host.uiDp(10), outline, host.uiDp(1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = host.uiDp(6);
        et.setLayoutParams(lp);
        return et;
    }

    // ---------- B05 记账与 AA 分账 ----------

    private void installLedger(LocalToolsActivity host) {
        LedgerWorkbenchUi.install(host);
    }

    static LedgerBook.Cycle cycleOf(int index) {
        switch (index) {
            case 0: return LedgerBook.Cycle.MONTHLY;
            case 1: return LedgerBook.Cycle.QUARTERLY;
            case 2: return LedgerBook.Cycle.YEARLY;
            case 3: return LedgerBook.Cycle.WEEKLY;
            default: return LedgerBook.Cycle.DAILY;
        }
    }

    static String summaryText(LocalStore store) {
        List<LedgerBook.Entry> entries = store.entries();
        LedgerBook.Summary s = LedgerBook.summarize(entries);
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(s.entryCount).append(" 条记录\n");
        sb.append("支出 ").append(MoneyTool.display(s.expense))
                .append("    收入 ").append(MoneyTool.display(s.income)).append('\n');
        sb.append("结余 ").append(MoneyTool.display(s.balance)).append('\n');
        sb.append("待报销 ").append(MoneyTool.display(s.pendingReimbursement)).append('\n');
        int bad = store.refreshCorruptedCount();
        if (bad > 0) {
            sb.append("注意：有 ").append(bad).append(" 条记录读不出来（数据损坏或来自旧版本），"
                    + "已跳过不参与统计。可以先导出备份再排查。\n");
        }
        if (entries.isEmpty()) {
            sb.append("\n还没有记录。\n");
            return sb.toString();
        }
        sb.append("\n最近记录（编号 / 日期 / 金额 / 分类 / 备注 / 报销）：\n");
        int n = 0;
        for (LedgerBook.Entry e : entries) {
            sb.append(e.id).append("  ").append(e.date).append("  ")
                    .append(MoneyTool.plain(e.amount)).append("  ")
                    .append(e.category.isEmpty() ? "（无分类）" : e.category).append("  ")
                    .append(e.note.isEmpty() ? "" : e.note).append("  ")
                    .append(e.reimbursed ? "已报销" : "未报销");
            if (!e.receipt.isEmpty()) {
                sb.append("  收据:").append(e.receipt);
            }
            sb.append('\n');
            if (++n >= 30) {
                sb.append("…（只显示最近 30 条）\n");
                break;
            }
        }
        sb.append("\n金额大写示例：" + moneyUpperHint(s.expense));
        return sb.toString();
    }

    private static String moneyUpperHint(BigDecimal v) {
        try {
            return MoneyTool.display(v) + " —— " + ChineseNumber.moneyUpper(v);
        } catch (ToolException e) {
            return MoneyTool.display(v);
        }
    }

    static String recurringText(LocalStore store) {
        List<LedgerBook.Recurring> plans = store.recurring();
        if (plans.isEmpty()) {
            return "还没有周期付款计划。\n"
                    + "添加后可以在这里看到「还有几天到期」，但本工具不会在后台提醒你。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("周期付款（只记录与计算，不做后台提醒、不自动扣款）：\n\n");
        LocalDate today = LocalDate.now();
        BigDecimal monthlyTotal = BigDecimal.ZERO;
        for (LedgerBook.Recurring p : plans) {
            sb.append(p.name).append("  ").append(MoneyTool.display(p.amount))
                    .append("  ").append(p.cycle.label)
                    .append("  从 ").append(p.startDate).append('\n');
            try {
                LedgerBook.Due due = LedgerBook.computeDue(p, today, 500);
                sb.append("   下一次：").append(due.text);
                if (due.missedCount > 0) {
                    sb.append("；此前已有 ").append(due.missedCount).append(" 期到期未记录");
                }
                sb.append('\n');
                sb.append("   折合每月约 ").append(MoneyTool.display(
                        LedgerBook.monthlyEquivalent(p))).append('\n');
                monthlyTotal = monthlyTotal.add(LedgerBook.monthlyEquivalent(p));
            } catch (ToolException e) {
                sb.append("   无法计算：").append(e.getMessage()).append('\n');
            }
        }
        sb.append("\n全部周期项目折合每月约 ").append(MoneyTool.display(monthlyTotal)).append('\n');
        sb.append("需要主动来做的是「记录已付」——这个工具不会提醒你。");
        return sb.toString();
    }
}
