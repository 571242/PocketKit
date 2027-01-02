package cn.xianhua.pocketkit.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 金额与比价的纯计算。
 * 所有金额用 BigDecimal 且保留两位小数，绝不用 double 累加钱。
 *
 * 明确边界：不涉及任何货币汇率换算，只做同一货币下的单位价格比较与金额运算。
 */
public final class MoneyTool {

    /** 金额统一保留 2 位，四舍五入。 */
    public static final int SCALE = 2;
    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);
    private static final BigInteger INT_MIN = BigInteger.valueOf(Integer.MIN_VALUE);
    private static final BigInteger INT_MAX = BigInteger.valueOf(Integer.MAX_VALUE);

    private MoneyTool() {
    }

    /** API 26 安全的 int 精确转换，替代 API 31 才引入的 BigInteger#intValueExact()。 */
    public static int toIntExact(BigInteger value) {
        if (value.compareTo(INT_MIN) < 0 || value.compareTo(INT_MAX) > 0) {
            throw new ArithmeticException("BigInteger out of int range");
        }
        return value.intValue();
    }

    /** 解析金额文本，给出可操作错误。接受千分位与全角逗号。 */
    public static BigDecimal parse(String text, String fieldLabel) throws ToolException {
        if (text == null || text.trim().isEmpty()) {
            throw new ToolException(fieldLabel + "没有填写。请输入金额，例如 19.90。");
        }
        String s = text.trim().replace(",", "").replace("，", "")
                .replace(" ", "").replace("　", "");
        if (s.startsWith("¥") || s.startsWith("￥") || s.startsWith("$")) {
            s = s.substring(1);
        }
        BigDecimal v;
        try {
            v = new BigDecimal(s);
        } catch (NumberFormatException e) {
            throw new ToolException(fieldLabel + "「" + text.trim() + "」不是数字。"
                    + "请输入金额，例如 19.90。");
        }
        return v.setScale(SCALE, RoundingMode.HALF_UP);
    }

    public static BigDecimal round(BigDecimal v) {
        return v.setScale(SCALE, RoundingMode.HALF_UP);
    }

    /** 展示用：固定两位小数，带货币符号。 */
    public static String display(BigDecimal v) {
        return "¥" + round(v).toPlainString();
    }

    /** 展示用：不带符号。 */
    public static String plain(BigDecimal v) {
        return round(v).toPlainString();
    }

    // ---------- 单位价格比价（B02） ----------

    public static final class Offer {
        /** 商品描述，例如「A 超市 500g 装」。 */
        public final String label;
        public final BigDecimal price;
        /** 数量，必须 &gt; 0。 */
        public final BigDecimal amount;
        /** 单位名，例如 g / ml / 片。 */
        public final String unit;

        public Offer(String label, BigDecimal price, BigDecimal amount, String unit) {
            this.label = label;
            this.price = price;
            this.amount = amount;
            this.unit = unit;
        }
    }

    public static final class Comparison {
        public final Offer best;
        public final Offer worst;
        /** 每个报价的单价（每 1 个 unit）。 */
        public final BigDecimal[] unitPrices;
        /** 相对最优方案，最差方案贵出的百分比；只有一个报价时为 0。 */
        public final BigDecimal worstExtraPercent;
        /** 按最优单价购买基准数量需要多少钱。 */
        public final BigDecimal baselineTotal;

        Comparison(Offer best, Offer worst, BigDecimal[] unitPrices,
                   BigDecimal worstExtraPercent, BigDecimal baselineTotal) {
            this.best = best;
            this.worst = worst;
            this.unitPrices = unitPrices;
            this.worstExtraPercent = worstExtraPercent;
            this.baselineTotal = baselineTotal;
        }
    }

    /**
     * 比价：算出每个报价的单位价格并排序。
     * 单位不同会直接报错，因为把「每 100g」和「每片」放在一起比是没有意义的。
     */
    public static Comparison compare(java.util.List<Offer> offers) throws ToolException {
        if (offers == null || offers.isEmpty()) {
            throw new ToolException("没有可比较的报价。至少填写一条商品的价格和数量。");
        }
        String unit = offers.get(0).unit;
        for (Offer o : offers) {
            if (o.price == null || o.price.signum() < 0) {
                throw new ToolException("「" + o.label + "」的价格不能是负数。");
            }
            if (o.amount == null || o.amount.signum() <= 0) {
                throw new ToolException("「" + o.label + "」的数量必须大于 0。"
                        + "数量为 0 时算不出单价。");
            }
            if (!o.unit.equals(unit)) {
                throw new ToolException("「" + o.label + "」的单位是「" + o.unit + "」，"
                        + "与「" + unit + "」不同，不能直接比价。"
                        + "请先换算成同一个单位再比较。");
            }
        }
        BigDecimal[] unitPrices = new BigDecimal[offers.size()];
        int bestIdx = 0;
        int worstIdx = 0;
        for (int i = 0; i < offers.size(); i++) {
            Offer o = offers.get(i);
            unitPrices[i] = o.price.divide(o.amount, 8, RoundingMode.HALF_UP);
            if (unitPrices[i].compareTo(unitPrices[bestIdx]) < 0) {
                bestIdx = i;
            }
            if (unitPrices[i].compareTo(unitPrices[worstIdx]) > 0) {
                worstIdx = i;
            }
        }
        BigDecimal extra = BigDecimal.ZERO;
        if (offers.size() > 1 && unitPrices[bestIdx].signum() > 0) {
            extra = unitPrices[worstIdx].subtract(unitPrices[bestIdx])
                    .divide(unitPrices[bestIdx], 6, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100))
                    .setScale(1, RoundingMode.HALF_UP);
        }
        // 以最优单价买「最便宜方案的那个数量」需要多少钱 —— 让比较有直观金额。
        Offer b = offers.get(bestIdx);
        BigDecimal baseline = unitPrices[bestIdx].multiply(b.amount).setScale(SCALE, RoundingMode.HALF_UP);
        return new Comparison(offers.get(bestIdx), offers.get(worstIdx), unitPrices, extra, baseline);
    }

    /** 单价展示：每 100 g/ml 这类常用口径比每 1 单位更好读。 */
    public static BigDecimal perHundred(BigDecimal unitPrice) {
        return unitPrice.multiply(BigDecimal.valueOf(100)).setScale(4, RoundingMode.HALF_UP);
    }

    // ---------- 拆分与均摊 ----------

    /** 把总额按权重均摊到 n 份，余数分给前几份，保证分毫不丢。 */
    public static BigDecimal[] split(BigDecimal total, int parts) throws ToolException {
        if (parts <= 0) {
            throw new ToolException("要分成的份数必须大于 0。");
        }
        if (total == null) {
            throw new ToolException("没有可拆分的金额。");
        }
        BigDecimal cents = total.movePointRight(2).setScale(0, RoundingMode.HALF_UP);
        java.math.BigInteger totalCents = cents.toBigIntegerExact();
        java.math.BigInteger[] out = totalCents.divideAndRemainder(java.math.BigInteger.valueOf(parts));
        java.math.BigInteger base = out[0];
        int remainder = out[1].abs().intValue();
        boolean negative = totalCents.signum() < 0;
        BigDecimal[] result = new BigDecimal[parts];
        for (int i = 0; i < parts; i++) {
            java.math.BigInteger centsPart = base;
            if (i < remainder) {
                centsPart = negative ? base.subtract(java.math.BigInteger.ONE)
                        : base.add(java.math.BigInteger.ONE);
            }
            result[i] = new BigDecimal(centsPart).movePointLeft(2).setScale(SCALE);
        }
        return result;
    }

    /** AA 分账方式。 */
    public enum SplitMode {
        EQUAL("平均分摊"),
        WEIGHTED("按份数/权重"),
        PERCENT("按百分比"),
        EXACT("按指定金额");

        public final String label;

        SplitMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /**
     * 按权重/份数进行分毫精准分摊（最大余数法 / Hamilton）。
     * 所有权重必须 &gt;= 0 且总权重 &gt; 0；返回值总和严格等于 round(total)。
     */
    public static BigDecimal[] splitWeighted(BigDecimal total, List<BigDecimal> weights)
            throws ToolException {
        if (total == null) {
            throw new ToolException("没有可拆分的金额。");
        }
        if (weights == null || weights.isEmpty()) {
            throw new ToolException("请至少提供 1 项权重。");
        }
        int n = weights.size();
        int maxScale = 0;
        for (int i = 0; i < n; i++) {
            BigDecimal w = weights.get(i);
            if (w == null || w.signum() < 0) {
                throw new ToolException("第 " + (i + 1) + " 项权重不能为负数。");
            }
            if (w.scale() > maxScale) {
                maxScale = w.scale();
            }
        }
        BigInteger[] scaledWeights = new BigInteger[n];
        BigInteger totalWeight = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            scaledWeights[i] = weights.get(i).movePointRight(maxScale).toBigIntegerExact();
            totalWeight = totalWeight.add(scaledWeights[i]);
        }
        if (totalWeight.signum() <= 0) {
            throw new ToolException("权重合计必须大于 0。");
        }

        BigInteger totalCentsSigned = total.movePointRight(2)
                .setScale(0, RoundingMode.HALF_UP).toBigIntegerExact();
        boolean negative = totalCentsSigned.signum() < 0;
        BigInteger totalCents = totalCentsSigned.abs();

        BigInteger[] floors = new BigInteger[n];
        BigInteger[] remainders = new BigInteger[n];
        BigInteger allocated = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            BigInteger num = totalCents.multiply(scaledWeights[i]);
            BigInteger[] qr = num.divideAndRemainder(totalWeight);
            floors[i] = qr[0];
            remainders[i] = qr[1];
            allocated = allocated.add(qr[0]);
        }
        int leftover = toIntExact(totalCents.subtract(allocated));
        List<Integer> order = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            order.add(i);
        }
        order.sort((a, b) -> {
            int cmp = remainders[b].compareTo(remainders[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        for (int i = 0; i < leftover; i++) {
            int idx = order.get(i);
            floors[idx] = floors[idx].add(BigInteger.ONE);
        }

        BigDecimal[] result = new BigDecimal[n];
        for (int i = 0; i < n; i++) {
            BigInteger c = negative ? floors[i].negate() : floors[i];
            result[i] = new BigDecimal(c).movePointLeft(2).setScale(SCALE);
        }
        return result;
    }

    /** 按百分比分摊（合计必须等于 100.00%）。 */
    public static BigDecimal[] splitByPercent(BigDecimal total, List<BigDecimal> percents)
            throws ToolException {
        if (percents == null || percents.isEmpty()) {
            throw new ToolException("请至少填写 1 项百分比。");
        }
        BigDecimal sum = BigDecimal.ZERO;
        List<BigDecimal> normalized = new ArrayList<>(percents.size());
        for (int i = 0; i < percents.size(); i++) {
            BigDecimal p = percents.get(i);
            if (p == null || p.signum() < 0) {
                throw new ToolException("第 " + (i + 1) + " 项百分比不能为负数。");
            }
            BigDecimal rounded = round(p);
            sum = sum.add(rounded);
            normalized.add(rounded);
        }
        BigDecimal hundred = new BigDecimal("100.00");
        if (sum.compareTo(hundred) != 0) {
            throw new ToolException("百分比合计必须等于 100%，当前合计为 " + plain(sum) + "%。");
        }
        return splitWeighted(total, normalized);
    }

    /** 按指定金额分摊（各项之和必须等于总额）。 */
    public static BigDecimal[] splitExact(BigDecimal total, List<BigDecimal> exactAmounts)
            throws ToolException {
        if (total == null) {
            throw new ToolException("没有可拆分的金额。");
        }
        if (exactAmounts == null || exactAmounts.isEmpty()) {
            throw new ToolException("请至少填写 1 项指定金额。");
        }
        BigDecimal expected = round(total);
        BigDecimal[] result = new BigDecimal[exactAmounts.size()];
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = 0; i < exactAmounts.size(); i++) {
            BigDecimal v = exactAmounts.get(i);
            if (v == null || v.signum() < 0) {
                throw new ToolException("第 " + (i + 1) + " 项指定金额不能为负数。");
            }
            result[i] = round(v);
            sum = sum.add(result[i]);
        }
        if (sum.compareTo(expected) != 0) {
            BigDecimal diff = expected.subtract(sum);
            throw new ToolException("指定金额合计（" + display(sum) + "）与总金额（"
                    + display(expected) + "）不一致，差额 " + display(diff) + "。");
        }
        return result;
    }

    // ---------- 多人垫付结算与最少转账（B05 AA 分账） ----------

    /** 单个参与者的实付、应付和净额（净额 &gt; 0 应收，&lt; 0 应付）。 */
    public static final class Participant {
        public final String name;
        public final BigDecimal paid;
        public final BigDecimal share;
        public final BigDecimal net;

        public Participant(String name, BigDecimal paid, BigDecimal share) {
            this.name = name;
            this.paid = round(paid);
            this.share = round(share);
            this.net = round(this.paid.subtract(this.share));
        }
    }

    /** 一笔结算转账建议：from 应向 to 转账 amount。 */
    public static final class Transfer {
        public final String from;
        public final String to;
        public final BigDecimal amount;

        public Transfer(String from, String to, BigDecimal amount) {
            this.from = from;
            this.to = to;
            this.amount = round(amount);
        }
    }

    /** 完整分账结算结果。 */
    public static final class Settlement {
        public final BigDecimal total;
        public final List<Participant> participants;
        public final List<Transfer> transfers;

        public Settlement(BigDecimal total, List<Participant> participants, List<Transfer> transfers) {
            this.total = round(total);
            this.participants = Collections.unmodifiableList(new ArrayList<>(participants));
            this.transfers = Collections.unmodifiableList(new ArrayList<>(transfers));
        }

        /** 生成可直接复制到群聊的纯文本结算单。 */
        public String formatSummary(String title) {
            StringBuilder sb = new StringBuilder();
            String heading = (title == null || title.trim().isEmpty()) ? "AA 分账结算单" : title.trim();
            sb.append("【").append(heading).append("】\n");
            sb.append("总金额：").append(display(total))
                    .append("（共 ").append(participants.size()).append(" 人）\n\n");
            sb.append("成员明细：\n");
            for (Participant p : participants) {
                sb.append("· ").append(p.name)
                        .append("  实付 ").append(display(p.paid))
                        .append("  应付 ").append(display(p.share))
                        .append("  ");
                if (p.net.signum() > 0) {
                    sb.append("应收 +").append(display(p.net));
                } else if (p.net.signum() < 0) {
                    sb.append("应付 -").append(display(p.net.abs()));
                } else {
                    sb.append("已平账");
                }
                sb.append('\n');
            }
            sb.append('\n');
            if (transfers.isEmpty()) {
                sb.append("结算方案：所有人已结平，无需转账。\n");
            } else {
                sb.append("最少转账方案（共 ").append(transfers.size()).append(" 笔）：\n");
                for (int i = 0; i < transfers.size(); i++) {
                    Transfer t = transfers.get(i);
                    sb.append(i + 1).append(". ")
                            .append(t.from).append(" → ").append(t.to)
                            .append("  ").append(display(t.amount)).append('\n');
                }
            }
            return sb.toString().trim();
        }
    }

    /** 群组多笔账单中的单笔记录。 */
    public static final class GroupExpense {
        public final String id;
        public final String title;
        public final String date;
        public final SplitMode mode;
        public final List<String> names;
        public final List<BigDecimal> paidAmounts;
        public final List<BigDecimal> modeValues;

        public GroupExpense(String id, String title, String date, SplitMode mode,
                            List<String> names, List<BigDecimal> paidAmounts,
                            List<BigDecimal> modeValues) {
            this.id = id == null ? "" : id;
            this.title = title == null ? "" : title;
            this.date = date == null ? "" : date;
            this.mode = mode == null ? SplitMode.EQUAL : mode;
            this.names = Collections.unmodifiableList(new ArrayList<>(names));
            this.paidAmounts = Collections.unmodifiableList(new ArrayList<>(paidAmounts));
            this.modeValues = modeValues == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(modeValues));
        }
    }

    /**
     * 计算单笔多人分账与最少转账方案。
     * 均摊模式直接复用 {@link #split(BigDecimal, int)} 保证分毫不丢。
     */
    public static Settlement settle(List<String> names, List<BigDecimal> paidAmounts,
                                    SplitMode mode, List<BigDecimal> modeValues)
            throws ToolException {
        if (names == null || paidAmounts == null || names.size() != paidAmounts.size()) {
            throw new ToolException("参与者列表与付款金额数量不一致。");
        }
        int n = names.size();
        if (n < 2) {
            throw new ToolException("AA 分账至少需要 2 位参与者。");
        }
        List<String> cleanNames = new ArrayList<>(n);
        BigDecimal total = BigDecimal.ZERO;
        List<BigDecimal> cleanPaid = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String rawName = names.get(i) == null ? "" : names.get(i).trim();
            String name = rawName.isEmpty() ? ("成员 " + (i + 1)) : rawName;
            if (cleanNames.contains(name)) {
                throw new ToolException("成员名称「" + name + "」重复，请区分不同成员。");
            }
            cleanNames.add(name);
            BigDecimal paid = paidAmounts.get(i);
            if (paid == null || paid.signum() < 0) {
                throw new ToolException("「" + name + "」的付款金额不能为负数。");
            }
            BigDecimal rp = round(paid);
            cleanPaid.add(rp);
            total = total.add(rp);
        }
        total = round(total);
        if (total.signum() <= 0) {
            throw new ToolException("总付款金额必须大于 0，请至少为一位成员填写实付金额。");
        }

        SplitMode effectiveMode = mode == null ? SplitMode.EQUAL : mode;
        BigDecimal[] shares;
        switch (effectiveMode) {
            case EQUAL:
                shares = split(total, n);
                break;
            case WEIGHTED:
                if (modeValues == null || modeValues.size() != n) {
                    throw new ToolException("按份数分摊时，每位成员都需要填写权重/份数。");
                }
                shares = splitWeighted(total, modeValues);
                break;
            case PERCENT:
                if (modeValues == null || modeValues.size() != n) {
                    throw new ToolException("按百分比分摊时，每位成员都需要填写百分比。");
                }
                shares = splitByPercent(total, modeValues);
                break;
            case EXACT:
                if (modeValues == null || modeValues.size() != n) {
                    throw new ToolException("按指定金额分摊时，每位成员都需要填写应付金额。");
                }
                shares = splitExact(total, modeValues);
                break;
            default:
                shares = split(total, n);
        }

        List<Participant> participants = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            participants.add(new Participant(cleanNames.get(i), cleanPaid.get(i), shares[i]));
        }
        List<Transfer> transfers = minimizeTransfers(participants);
        return new Settlement(total, participants, transfers);
    }

    /**
     * 贪心债权重构：给定每位成员的净额（合计必须为 0），输出不超过 N-1 笔的最少转账方案。
     * 先匹配金额完全相等的债权/债务对，再按最大债权人与最大债务人配对消除。
     */
    public static List<Transfer> minimizeTransfers(List<Participant> participants) throws ToolException {
        if (participants == null || participants.isEmpty()) {
            return Collections.emptyList();
        }
        BigDecimal netSum = BigDecimal.ZERO;
        List<BalanceNode> creditors = new ArrayList<>();
        List<BalanceNode> debtors = new ArrayList<>();
        for (int i = 0; i < participants.size(); i++) {
            Participant p = participants.get(i);
            netSum = netSum.add(p.net);
            if (p.net.signum() > 0) {
                creditors.add(new BalanceNode(p.name, p.net, i));
            } else if (p.net.signum() < 0) {
                debtors.add(new BalanceNode(p.name, p.net.abs(), i));
            }
        }
        if (round(netSum).signum() != 0) {
            throw new ToolException("净额合计不为 0（差额 " + display(netSum) + "），无法结算。");
        }

        List<Transfer> transfers = new ArrayList<>();
        // 第一轮：优先抵消金额完全相等的债务人与债权人，进一步减少转账笔数
        for (BalanceNode d : debtors) {
            if (d.amount.signum() == 0) {
                continue;
            }
            for (BalanceNode c : creditors) {
                if (c.amount.signum() > 0 && d.amount.compareTo(c.amount) == 0) {
                    transfers.add(new Transfer(d.name, c.name, d.amount));
                    d.amount = BigDecimal.ZERO;
                    c.amount = BigDecimal.ZERO;
                    break;
                }
            }
        }

        // 第二轮：贪心匹配最大债务人与最大债权人，最多产生剩余非零节点数 - 1 笔转账
        while (true) {
            BalanceNode maxDebtor = pickMax(debtors);
            BalanceNode maxCreditor = pickMax(creditors);
            if (maxDebtor == null || maxCreditor == null) {
                break;
            }
            BigDecimal pay = maxDebtor.amount.min(maxCreditor.amount);
            transfers.add(new Transfer(maxDebtor.name, maxCreditor.name, pay));
            maxDebtor.amount = round(maxDebtor.amount.subtract(pay));
            maxCreditor.amount = round(maxCreditor.amount.subtract(pay));
        }
        return transfers;
    }

    /**
     * 群组多笔账单合并结算（Splitwise / Tricount 风格）：
     * 汇总所有账单的实付/应付，并扣减已记录的结清转账，输出全局最少转账方案。
     */
    public static Settlement settleGroup(List<GroupExpense> expenses, List<Transfer> settledPayments)
            throws ToolException {
        if (expenses == null || expenses.isEmpty()) {
            throw new ToolException("群组里还没有任何账单。");
        }
        Map<String, BigDecimal> totalPaid = new LinkedHashMap<>();
        Map<String, BigDecimal> totalShare = new LinkedHashMap<>();
        BigDecimal grandTotal = BigDecimal.ZERO;

        for (GroupExpense exp : expenses) {
            Settlement s = settle(exp.names, exp.paidAmounts, exp.mode, exp.modeValues);
            grandTotal = grandTotal.add(s.total);
            for (Participant p : s.participants) {
                totalPaid.put(p.name, round(totalPaid.getOrDefault(p.name, BigDecimal.ZERO).add(p.paid)));
                totalShare.put(p.name, round(totalShare.getOrDefault(p.name, BigDecimal.ZERO).add(p.share)));
            }
        }

        if (settledPayments != null) {
            for (Transfer t : settledPayments) {
                if (t == null || t.amount == null || t.amount.signum() <= 0) {
                    continue;
                }
                BigDecimal amt = round(t.amount);
                // from 已经转给 to 一笔钱，等价于 from 多付了 amt，to 少垫了 amt（计入 share 侧保持总账平衡）
                totalPaid.put(t.from, round(totalPaid.getOrDefault(t.from, BigDecimal.ZERO).add(amt)));
                totalShare.put(t.to, round(totalShare.getOrDefault(t.to, BigDecimal.ZERO).add(amt)));
                if (!totalShare.containsKey(t.from)) {
                    totalShare.put(t.from, BigDecimal.ZERO.setScale(SCALE));
                }
                if (!totalPaid.containsKey(t.to)) {
                    totalPaid.put(t.to, BigDecimal.ZERO.setScale(SCALE));
                }
            }
        }

        List<Participant> merged = new ArrayList<>(totalPaid.size());
        for (String name : totalPaid.keySet()) {
            merged.add(new Participant(name,
                    totalPaid.getOrDefault(name, BigDecimal.ZERO),
                    totalShare.getOrDefault(name, BigDecimal.ZERO)));
        }
        List<Transfer> transfers = minimizeTransfers(merged);
        return new Settlement(grandTotal, merged, transfers);
    }

    private static final class BalanceNode {
        final String name;
        BigDecimal amount;
        final int order;

        BalanceNode(String name, BigDecimal amount, int order) {
            this.name = name;
            this.amount = round(amount);
            this.order = order;
        }
    }

    private static BalanceNode pickMax(List<BalanceNode> nodes) {
        BalanceNode best = null;
        for (BalanceNode n : nodes) {
            if (n.amount.signum() <= 0) {
                continue;
            }
            if (best == null) {
                best = n;
            } else {
                int cmp = n.amount.compareTo(best.amount);
                if (cmp > 0 || (cmp == 0 && n.order < best.order)) {
                    best = n;
                }
            }
        }
        return best;
    }
}
