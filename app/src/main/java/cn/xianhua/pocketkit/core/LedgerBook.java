package cn.xianhua.pocketkit.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 极简记账 / 收据报销 / 周期付款（B05）的数据模型与纯计算。
 *
 * 只负责算，不负责存：存储由 local.LedgerStore 用 SharedPreferences 完成。
 * 所有金额是 BigDecimal 且固定两位小数。
 *
 * 明确边界：
 * - 本工具只记录与统计，不做任何后台提醒。周期付款只计算「已到期/还有几天到期」，
 *   不会在后台弹通知、不会自动扣款、不发起任何网络请求。
 */
public final class LedgerBook {

    /** 一条流水。 */
    public static final class Entry {
        public final String id;
        /** 日期，ISO yyyy-MM-dd。 */
        public final String date;
        /** 金额，正数表示支出，负数表示收入。 */
        public final BigDecimal amount;
        public final String category;
        public final String note;
        /** 是否已报销/已核销。 */
        public final boolean reimbursed;
        /** 关联的收据文件名或标识（可为空）。 */
        public final String receipt;
        /** 是否属于周期付款生成的记录。 */
        public final boolean recurring;

        public Entry(String id, String date, BigDecimal amount, String category,
                     String note, boolean reimbursed, String receipt, boolean recurring) {
            this.id = id;
            this.date = date;
            this.amount = MoneyTool.round(amount);
            this.category = category == null ? "" : category;
            this.note = note == null ? "" : note;
            this.reimbursed = reimbursed;
            this.receipt = receipt == null ? "" : receipt;
            this.recurring = recurring;
        }

        public LocalDate localDate() {
            return LocalDate.parse(date);
        }
    }

    /** 周期付款计划。 */
    public static final class Recurring {
        public final String id;
        public final String name;
        public final BigDecimal amount;
        /** 首次到期日。 */
        public final String startDate;
        public final Cycle cycle;
        public final String category;
        public final boolean active;

        public Recurring(String id, String name, BigDecimal amount, String startDate,
                         Cycle cycle, String category, boolean active) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.amount = MoneyTool.round(amount);
            this.startDate = startDate;
            this.cycle = cycle;
            this.category = category == null ? "" : category;
            this.active = active;
        }
    }

    /** 周期。按月与按年需要日期算术，不能简单加天数。 */
    public enum Cycle {
        DAILY("每天", 0),
        WEEKLY("每周", 0),
        MONTHLY("每月", 0),
        QUARTERLY("每季", 0),
        YEARLY("每年", 0);

        public final String label;
        /** 保留字段，实际推进逻辑在 nextDue 里。 */
        public final int days;

        Cycle(String label, int days) {
            this.label = label;
            this.days = days;
        }

        @Override
        public String toString() {
            return label;
        }

        public LocalDate next(LocalDate from) {
            switch (this) {
                case DAILY:
                    return from.plusDays(1);
                case WEEKLY:
                    return from.plusWeeks(1);
                case MONTHLY:
                    return from.plusMonths(1);
                case QUARTERLY:
                    return from.plusMonths(3);
                case YEARLY:
                    return from.plusYears(1);
                default:
                    return from.plusMonths(1);
            }
        }
    }

    public static final class Summary {
        public final BigDecimal expense;
        public final BigDecimal income;
        public final BigDecimal balance;
        /** 未报销的支出合计。 */
        public final BigDecimal pendingReimbursement;
        public final int entryCount;
        public final List<String> categories;

        Summary(BigDecimal expense, BigDecimal income, BigDecimal balance,
                BigDecimal pendingReimbursement, int entryCount, List<String> categories) {
            this.expense = expense;
            this.income = income;
            this.balance = balance;
            this.pendingReimbursement = pendingReimbursement;
            this.entryCount = entryCount;
            this.categories = categories;
        }
    }

    private LedgerBook() {
    }

    /** 统计一批流水。支出取正数之和，收入取负数绝对值之和。 */
    public static Summary summarize(List<Entry> entries) {
        BigDecimal expense = BigDecimal.ZERO;
        BigDecimal income = BigDecimal.ZERO;
        BigDecimal pending = BigDecimal.ZERO;
        List<String> categories = new ArrayList<>();
        if (entries != null) {
            for (Entry e : entries) {
                if (e.amount.signum() > 0) {
                    expense = expense.add(e.amount);
                    if (!e.reimbursed) {
                        pending = pending.add(e.amount);
                    }
                } else {
                    income = income.add(e.amount.abs());
                }
                if (!e.category.isEmpty() && !categories.contains(e.category)) {
                    categories.add(e.category);
                }
            }
        }
        return new Summary(MoneyTool.round(expense), MoneyTool.round(income),
                MoneyTool.round(income.subtract(expense)), MoneyTool.round(pending),
                entries == null ? 0 : entries.size(), categories);
    }

    // ---------- 周期付款：只算到期，不提醒 ----------

    /** 一个周期的到期情况。 */
    public static final class Due {
        public final Recurring plan;
        /** 下一个未到期的日期。 */
        public final LocalDate nextDue;
        /** 按「今天」结算，已经过了几次未记录。 */
        public final int missedCount;
        /** 距离下次到期还有几天（负数表示已过期）。 */
        public final long daysUntilNext;
        /** 下次到期的说明文本。 */
        public final String text;

        Due(Recurring plan, LocalDate nextDue, int missedCount, long daysUntilNext, String text) {
            this.plan = plan;
            this.nextDue = nextDue;
            this.missedCount = missedCount;
            this.daysUntilNext = daysUntilNext;
            this.text = text;
        }
    }

    /**
     * 只做计算：给出下一次到期日与已经错过几次。
     * 不写任何存储、不安排任何后台任务。
     */
    public static Due computeDue(Recurring plan, LocalDate today, int graceLimit) throws ToolException {
        if (plan == null) {
            throw new ToolException("没有可计算的周期计划。");
        }
        LocalDate start;
        try {
            start = LocalDate.parse(plan.startDate);
        } catch (RuntimeException e) {
            throw new ToolException("周期计划「" + plan.name + "」的起始日期「"
                    + plan.startDate + "」不是有效日期。请用 2026-10-13 格式。");
        }
        if (plan.cycle == null) {
            throw new ToolException("周期计划「" + plan.name + "」没有设置周期。");
        }
        LocalDate cursor = start;
        int guard = 0;
        // 从起始日一路推进到第一个 >= today 的日期；plan 很久以前的记录会走很多步，
        // 因此给一个上限，避免界面卡死。
        while (cursor.isBefore(today)) {
            cursor = plan.cycle.next(cursor);
            if (++guard > 200000) {
                throw new ToolException("周期计划「" + plan.name + "」的起始日期太早，"
                        + "无法在合理步数内推算。请把起始日期改近一些。");
            }
        }
        // 往回数已经错过的次数
        int missed = 0;
        LocalDate back = cursor;
        while (missed < graceLimit) {
            LocalDate prev = previous(back, plan.cycle);
            if (prev.isBefore(start) || prev.isBefore(today)) {
                break;
            }
            back = prev;
            missed++;
        }
        long days = java.time.temporal.ChronoUnit.DAYS.between(today, cursor);
        String text = days == 0 ? "今天到期"
                : days > 0 ? "还有 " + days + " 天到期（" + cursor + "）"
                : "已过期 " + (-days) + " 天（" + cursor + "）";
        return new Due(plan, cursor, missed, days, text);
    }

    /** 上一个到期日（next 的逆运算，用于回溯已错过的期数）。 */
    private static LocalDate previous(LocalDate d, Cycle c) {
        switch (c) {
            case DAILY:
                return d.minusDays(1);
            case WEEKLY:
                return d.minusWeeks(1);
            case MONTHLY:
                return d.minusMonths(1);
            case QUARTERLY:
                return d.minusMonths(3);
            case YEARLY:
                return d.minusYears(1);
            default:
                return d.minusMonths(1);
        }
    }

    /** 按周期把金额摊到每个月，用于年度预算估算。 */
    public static BigDecimal monthlyEquivalent(Recurring plan) throws ToolException {
        if (plan == null || plan.cycle == null) {
            throw new ToolException("没有可换算的周期计划。");
        }
        BigDecimal perMonth;
        switch (plan.cycle) {
            case DAILY:
                perMonth = plan.amount.multiply(new BigDecimal("30.4375"));
                break;
            case WEEKLY:
                perMonth = plan.amount.multiply(new BigDecimal("52")).divide(new BigDecimal("12"), 8,
                        java.math.RoundingMode.HALF_UP);
                break;
            case MONTHLY:
                perMonth = plan.amount;
                break;
            case QUARTERLY:
                perMonth = plan.amount.divide(new BigDecimal("3"), 8, java.math.RoundingMode.HALF_UP);
                break;
            case YEARLY:
                perMonth = plan.amount.divide(new BigDecimal("12"), 8, java.math.RoundingMode.HALF_UP);
                break;
            default:
                perMonth = plan.amount;
        }
        return MoneyTool.round(perMonth);
    }

    // ---------- 序列化：给 local.LedgerStore 用，不依赖 Android ----------

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE;

    /** 转成一行文本，字段间用 \u0001 分隔以避免与内容里的逗号/竖线冲突。 */
    public static String encode(Entry e) {
        return String.join("\u0001", e.id, e.date, e.amount.toPlainString(),
                esc(e.category), esc(e.note), e.reimbursed ? "1" : "0",
                esc(e.receipt), e.recurring ? "1" : "0");
    }

    public static Entry decodeEntry(String line) throws ToolException {
        String[] f = line.split("\u0001", -1);
        if (f.length < 8) {
            throw new ToolException("账目记录格式不正确（字段数 " + f.length + "，应为 8）。"
                    + "这条记录可能来自损坏或旧版本的数据。");
        }
        try {
            return new Entry(f[0], f[1], new BigDecimal(f[2]), unesc(f[3]), unesc(f[4]),
                    "1".equals(f[5]), unesc(f[6]), "1".equals(f[7]));
        } catch (NumberFormatException ex) {
            throw new ToolException("账目记录里的金额「" + f[2] + "」不是数字，无法读取。");
        }
    }

    public static String encode(Recurring r) {
        return String.join("\u0001", r.id, esc(r.name), r.amount.toPlainString(), r.startDate,
                r.cycle.name(), esc(r.category), r.active ? "1" : "0");
    }

    public static Recurring decodeRecurring(String line) throws ToolException {
        String[] f = line.split("\u0001", -1);
        if (f.length < 7) {
            throw new ToolException("周期付款记录格式不正确（字段数 " + f.length + "，应为 7）。");
        }
        try {
            return new Recurring(f[0], unesc(f[1]), new BigDecimal(f[2]), f[3],
                    Cycle.valueOf(f[4]), unesc(f[5]), "1".equals(f[6]));
        } catch (IllegalArgumentException ex) {
            throw new ToolException("周期付款记录里的周期「" + f[4] + "」无法识别。");
        }
    }

    /** 字段内可能含分隔符，统一转义，保证读回来一字不差。 */
    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\u0001", "\\u0001")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String unesc(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 'n') {
                    sb.append('\n');
                } else if (n == 'r') {
                    sb.append('\r');
                } else if (n == 'u' && s.startsWith("0001", i + 1)) {
                    // esc 写出的是「\u0001」这 6 个字符，此处 i 指向 'u'，后面还有 4 位数字。
                    sb.append('\u0001');
                    i += 4;
                } else {
                    sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 今天（ISO）。放在这里让上层不直接依赖 java.time 的静态调用，便于测试。 */
    public static String todayIso() {
        return LocalDate.now().format(ISO);
    }

    public static String formatDate(LocalDate d) {
        return d.format(ISO);
    }

    // ---------- 搜索筛选 / 分类统计 / 月度预算 / 群组结清记录 ----------

    /** 流水类型筛选条件。 */
    public enum EntryType {
        ALL("全部"),
        EXPENSE("仅支出"),
        INCOME("仅收入"),
        PENDING_REIMBURSE("待报销");

        public final String label;

        EntryType(String label) {
            this.label = label;
        }
    }

    /** 离线搜索与多维筛选条件。 */
    public static final class Filter {
        public final String keyword;
        public final String monthPrefix;
        public final String category;
        public final String account;
        public final EntryType type;

        public Filter(String keyword, String monthPrefix, String category,
                      String account, EntryType type) {
            this.keyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
            this.monthPrefix = monthPrefix == null ? "" : monthPrefix.trim();
            this.category = category == null ? "" : category.trim();
            this.account = account == null ? "" : account.trim();
            this.type = type == null ? EntryType.ALL : type;
        }
    }

    /** 按关键词、月份、分类、账户与收支类型筛选账目。 */
    public static List<Entry> filter(List<Entry> entries, Map<String, String> entryAccounts, Filter f) {
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        if (f == null) {
            return new ArrayList<>(entries);
        }
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (!f.monthPrefix.isEmpty() && !e.date.startsWith(f.monthPrefix)) {
                continue;
            }
            if (!f.category.isEmpty() && !f.category.equals(e.category)) {
                continue;
            }
            String acct = entryAccounts == null ? "" : entryAccounts.getOrDefault(e.id, "");
            if (!f.account.isEmpty() && !f.account.equals(acct)) {
                continue;
            }
            if (f.type == EntryType.EXPENSE && e.amount.signum() <= 0) {
                continue;
            }
            if (f.type == EntryType.INCOME && e.amount.signum() >= 0) {
                continue;
            }
            if (f.type == EntryType.PENDING_REIMBURSE && (e.amount.signum() <= 0 || e.reimbursed)) {
                continue;
            }
            if (!f.keyword.isEmpty()) {
                String hay = (e.id + " " + e.date + " " + e.category + " " + e.note + " "
                        + e.receipt + " " + acct).toLowerCase(Locale.ROOT);
                if (!hay.contains(f.keyword)) {
                    continue;
                }
            }
            out.add(e);
        }
        return out;
    }

    /** 单个分类的聚合统计，用于横向条形图与占比分析。 */
    public static final class CategoryStat {
        public final String category;
        public final BigDecimal amount;
        /** 占总支出/总收入的百分比（0.0 ~ 100.0）。 */
        public final BigDecimal percent;
        public final int count;

        public CategoryStat(String category, BigDecimal amount, BigDecimal percent, int count) {
            this.category = category;
            this.amount = MoneyTool.round(amount);
            this.percent = percent.setScale(1, RoundingMode.HALF_UP);
            this.count = count;
        }
    }

    /** 按分类汇总支出或收入并按金额降序排列。 */
    public static List<CategoryStat> categoryBreakdown(List<Entry> entries, boolean expenseOnly) {
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, BigDecimal> sums = new LinkedHashMap<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Entry e : entries) {
            boolean match = expenseOnly ? (e.amount.signum() > 0) : (e.amount.signum() < 0);
            if (!match) {
                continue;
            }
            String cat = e.category.isEmpty() ? "未分类" : e.category;
            BigDecimal abs = e.amount.abs();
            sums.put(cat, sums.getOrDefault(cat, BigDecimal.ZERO).add(abs));
            counts.put(cat, counts.getOrDefault(cat, 0) + 1);
            total = total.add(abs);
        }
        if (total.signum() <= 0) {
            return Collections.emptyList();
        }
        List<CategoryStat> stats = new ArrayList<>(sums.size());
        BigDecimal hundred = BigDecimal.valueOf(100);
        for (Map.Entry<String, BigDecimal> kv : sums.entrySet()) {
            BigDecimal pct = kv.getValue().multiply(hundred)
                    .divide(total, 1, RoundingMode.HALF_UP);
            stats.add(new CategoryStat(kv.getKey(), kv.getValue(), pct, counts.get(kv.getKey())));
        }
        stats.sort((a, b) -> {
            int cmp = b.amount.compareTo(a.amount);
            return cmp != 0 ? cmp : a.category.compareTo(b.category);
        });
        return stats;
    }

    /** 月度预算执行状态。 */
    public static final class BudgetStatus {
        /** 空字符串代表总预算，否则为指定分类预算。 */
        public final String category;
        public final BigDecimal limit;
        public final BigDecimal spent;
        public final BigDecimal remaining;
        public final BigDecimal percentUsed;
        public final boolean overBudget;

        public BudgetStatus(String category, BigDecimal limit, BigDecimal spent,
                            BigDecimal remaining, BigDecimal percentUsed, boolean overBudget) {
            this.category = category == null ? "" : category;
            this.limit = MoneyTool.round(limit);
            this.spent = MoneyTool.round(spent);
            this.remaining = MoneyTool.round(remaining);
            this.percentUsed = percentUsed.setScale(1, RoundingMode.HALF_UP);
            this.overBudget = overBudget;
        }
    }

    /** 计算指定月份（或全部流水）下的预算消耗。 */
    public static BudgetStatus evaluateBudget(String category, BigDecimal limit, List<Entry> monthEntries)
            throws ToolException {
        if (limit == null || limit.signum() <= 0) {
            throw new ToolException("预算限额必须大于 0。");
        }
        String cat = category == null ? "" : category.trim();
        BigDecimal spent = BigDecimal.ZERO;
        if (monthEntries != null) {
            for (Entry e : monthEntries) {
                if (e.amount.signum() <= 0) {
                    continue;
                }
                if (cat.isEmpty() || cat.equals(e.category)) {
                    spent = spent.add(e.amount);
                }
            }
        }
        spent = MoneyTool.round(spent);
        BigDecimal roundedLimit = MoneyTool.round(limit);
        BigDecimal remaining = MoneyTool.round(roundedLimit.subtract(spent));
        BigDecimal pct = spent.multiply(BigDecimal.valueOf(100))
                .divide(roundedLimit, 1, RoundingMode.HALF_UP);
        return new BudgetStatus(cat, roundedLimit, spent, remaining, pct, spent.compareTo(roundedLimit) > 0);
    }

    /** 群组 AA 分账的结清记录。 */
    public static final class SettleRecord {
        public final String id;
        public final String date;
        public final String from;
        public final String to;
        public final BigDecimal amount;
        public final String note;

        public SettleRecord(String id, String date, String from, String to,
                            BigDecimal amount, String note) {
            this.id = id == null ? "" : id;
            this.date = date == null ? "" : date;
            this.from = from == null ? "" : from;
            this.to = to == null ? "" : to;
            this.amount = MoneyTool.round(amount);
            this.note = note == null ? "" : note;
        }
    }

    public static String encode(SettleRecord r) {
        return String.join("\u0001", r.id, r.date, esc(r.from), esc(r.to),
                r.amount.toPlainString(), esc(r.note));
    }

    public static SettleRecord decodeSettleRecord(String line) throws ToolException {
        String[] f = line.split("\u0001", -1);
        if (f.length < 6) {
            throw new ToolException("结清记录格式不正确（字段数 " + f.length + "，应为 6）。");
        }
        try {
            return new SettleRecord(f[0], f[1], unesc(f[2]), unesc(f[3]),
                    new BigDecimal(f[4]), unesc(f[5]));
        } catch (NumberFormatException ex) {
            throw new ToolException("结清记录里的金额「" + f[4] + "」不是数字。");
        }
    }

    /** 群组多笔账单序列化（使用 \u0001 分隔主字段，\u0002 分隔成员数组）。 */
    public static String encodeGroupExpense(MoneyTool.GroupExpense exp) {
        StringBuilder namesSb = new StringBuilder();
        StringBuilder paidSb = new StringBuilder();
        StringBuilder valsSb = new StringBuilder();
        for (int i = 0; i < exp.names.size(); i++) {
            if (i > 0) {
                namesSb.append('\u0002');
                paidSb.append('\u0002');
            }
            namesSb.append(escGroup(exp.names.get(i)));
            paidSb.append(MoneyTool.round(exp.paidAmounts.get(i)).toPlainString());
        }
        for (int i = 0; i < exp.modeValues.size(); i++) {
            if (i > 0) {
                valsSb.append('\u0002');
            }
            valsSb.append(MoneyTool.round(exp.modeValues.get(i)).toPlainString());
        }
        return String.join("\u0001", exp.id, esc(exp.title), exp.date, exp.mode.name(),
                namesSb.toString(), paidSb.toString(), valsSb.toString());
    }

    public static MoneyTool.GroupExpense decodeGroupExpense(String line) throws ToolException {
        String[] f = line.split("\u0001", -1);
        if (f.length < 7) {
            throw new ToolException("群组账单格式不正确（字段数 " + f.length + "，应为 7）。");
        }
        try {
            MoneyTool.SplitMode mode = MoneyTool.SplitMode.valueOf(f[3]);
            String[] rawNames = f[4].isEmpty() ? new String[0] : f[4].split("\u0002", -1);
            String[] rawPaid = f[5].isEmpty() ? new String[0] : f[5].split("\u0002", -1);
            String[] rawVals = f[6].isEmpty() ? new String[0] : f[6].split("\u0002", -1);
            List<String> names = new ArrayList<>(rawNames.length);
            for (String n : rawNames) {
                names.add(unescGroup(n));
            }
            List<BigDecimal> paid = new ArrayList<>(rawPaid.length);
            for (String p : rawPaid) {
                paid.add(new BigDecimal(p));
            }
            List<BigDecimal> vals = new ArrayList<>(rawVals.length);
            for (String v : rawVals) {
                vals.add(new BigDecimal(v));
            }
            return new MoneyTool.GroupExpense(f[0], unesc(f[1]), f[2], mode, names, paid, vals);
        } catch (IllegalArgumentException ex) {
            throw new ToolException("群组账单记录解析失败：" + ex.getMessage());
        }
    }

    private static String escGroup(String s) {
        return esc(s).replace("\u0002", "\\u0002");
    }

    private static String unescGroup(String s) {
        return unesc(s.replace("\\u0002", "\u0002"));
    }
}
