package cn.xianhua.pocketkit;

import org.junit.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import cn.xianhua.pocketkit.core.LedgerBook;
import cn.xianhua.pocketkit.core.MoneyTool;
import cn.xianhua.pocketkit.core.ToolException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pure JVM JUnit 4 tests for B05 AA bill splitting, multi-payer debt simplification,
 * personal ledger search/filter/charts/budgets, and home search keyword discovery.
 */
public final class MoneyToolSplitAndLedgerTest {

    @Test
    public void toIntExactHandlesBoundaryValuesAndThrowsOnOverflow() {
        assertEquals(0, MoneyTool.toIntExact(BigInteger.ZERO));
        assertEquals(1, MoneyTool.toIntExact(BigInteger.ONE));
        assertEquals(-1, MoneyTool.toIntExact(BigInteger.valueOf(-1)));
        assertEquals(Integer.MIN_VALUE, MoneyTool.toIntExact(BigInteger.valueOf(Integer.MIN_VALUE)));
        assertEquals(Integer.MAX_VALUE, MoneyTool.toIntExact(BigInteger.valueOf(Integer.MAX_VALUE)));

        BigInteger aboveMax = BigInteger.valueOf(Integer.MAX_VALUE).add(BigInteger.ONE);
        try {
            MoneyTool.toIntExact(aboveMax);
            fail("Expected ArithmeticException for Integer.MAX_VALUE + 1");
        } catch (ArithmeticException expected) {
            // Expected overflow behavior matching BigInteger#intValueExact().
        }

        BigInteger belowMin = BigInteger.valueOf(Integer.MIN_VALUE).subtract(BigInteger.ONE);
        try {
            MoneyTool.toIntExact(belowMin);
            fail("Expected ArithmeticException for Integer.MIN_VALUE - 1");
        } catch (ArithmeticException expected) {
            // Expected overflow behavior matching BigInteger#intValueExact().
        }
    }

    @Test
    public void equalSplitConservesExactCents() throws Exception {
        BigDecimal total = new BigDecimal("100.00");
        BigDecimal[] shares = MoneyTool.split(total, 7);
        assertEquals(7, shares.length);
        BigDecimal sum = BigDecimal.ZERO;
        for (BigDecimal s : shares) {
            assertEquals(2, s.scale());
            sum = sum.add(s);
        }
        assertEquals(0, total.compareTo(sum));
        // 10000 / 7 = 1428 rem 4 => first 4 get 14.29, last 3 get 14.28
        assertEquals("14.29", shares[0].toPlainString());
        assertEquals("14.29", shares[3].toPlainString());
        assertEquals("14.28", shares[4].toPlainString());
        assertEquals("14.28", shares[6].toPlainString());
    }

    @Test
    public void weightedSplitUsesLargestRemainderWithZeroDrift() throws Exception {
        BigDecimal total = new BigDecimal("100.00");
        List<BigDecimal> weights = Arrays.asList(
                new BigDecimal("1"), new BigDecimal("2"), new BigDecimal("3"));
        BigDecimal[] shares = MoneyTool.splitWeighted(total, weights);
        assertEquals(3, shares.length);
        assertEquals("16.67", shares[0].toPlainString());
        assertEquals("33.33", shares[1].toPlainString());
        assertEquals("50.00", shares[2].toPlainString());
        assertEquals(0, total.compareTo(shares[0].add(shares[1]).add(shares[2])));

        // Decimal weights + zero weight member (non-participating)
        List<BigDecimal> decWeights = Arrays.asList(
                new BigDecimal("1.5"), new BigDecimal("0"), new BigDecimal("2.5"));
        BigDecimal[] decShares = MoneyTool.splitWeighted(new BigDecimal("10.01"), decWeights);
        assertEquals("0.00", decShares[1].toPlainString());
        assertEquals(0, new BigDecimal("10.01").compareTo(
                decShares[0].add(decShares[1]).add(decShares[2])));
    }

    @Test
    public void percentAndExactSplitsValidateAndConserveCents() throws Exception {
        BigDecimal[] pctShares = MoneyTool.splitByPercent(
                new BigDecimal("99.99"),
                Arrays.asList(new BigDecimal("33.34"), new BigDecimal("33.33"), new BigDecimal("33.33")));
        assertEquals(0, new BigDecimal("99.99").compareTo(
                pctShares[0].add(pctShares[1]).add(pctShares[2])));

        BigDecimal[] exactShares = MoneyTool.splitExact(
                new BigDecimal("50.00"),
                Arrays.asList(new BigDecimal("12.30"), new BigDecimal("37.70")));
        assertEquals("12.30", exactShares[0].toPlainString());
        assertEquals("37.70", exactShares[1].toPlainString());
    }

    @Test
    public void multiPayerSettlementProducesMinimalTransfersAndZeroDrift() throws Exception {
        List<String> names = Arrays.asList("张三", "李四", "王五", "赵六");
        List<BigDecimal> paid = Arrays.asList(
                new BigDecimal("240.00"),
                new BigDecimal("60.00"),
                BigDecimal.ZERO,
                new BigDecimal("100.00"));
        MoneyTool.Settlement s = MoneyTool.settle(names, paid, MoneyTool.SplitMode.EQUAL, null);
        assertEquals("400.00", s.total.toPlainString());
        // Each owes 100.00 => nets: 张三 +140, 李四 -40, 王五 -100, 赵六 0
        assertTrue("Transfers must be <= N - 1", s.transfers.size() <= names.size() - 1);
        assertEquals(2, s.transfers.size());

        // Verify applying transfers settles every participant to 0.00
        Map<String, BigDecimal> balances = new HashMap<>();
        for (MoneyTool.Participant p : s.participants) {
            balances.put(p.name, p.net);
        }
        for (MoneyTool.Transfer t : s.transfers) {
            assertTrue(t.amount.signum() > 0);
            balances.put(t.from, balances.get(t.from).add(t.amount));
            balances.put(t.to, balances.get(t.to).subtract(t.amount));
        }
        for (BigDecimal b : balances.values()) {
            assertEquals("Balance must settle to 0", 0, b.compareTo(BigDecimal.ZERO));
        }

        String summary = s.formatSummary("周末聚餐");
        assertTrue(summary.contains("【周末聚餐】"));
        assertTrue(summary.contains("¥400.00"));
        assertTrue(summary.contains("→"));
    }

    @Test
    public void alreadyBalancedGroupNeedsZeroTransfers() throws Exception {
        MoneyTool.Settlement s = MoneyTool.settle(
                Arrays.asList("A", "B", "C"),
                Arrays.asList(new BigDecimal("30"), new BigDecimal("30"), new BigDecimal("30")),
                MoneyTool.SplitMode.EQUAL, null);
        assertTrue(s.transfers.isEmpty());
        assertTrue(s.formatSummary("").contains("无需转账"));
    }

    @Test
    public void groupMultiBillDebtSimplificationWithSettleRecords() throws Exception {
        MoneyTool.GroupExpense dinner = new MoneyTool.GroupExpense(
                "g1", "晚饭", "2026-12-01", MoneyTool.SplitMode.EQUAL,
                Arrays.asList("甲", "乙", "丙"),
                Arrays.asList(new BigDecimal("300"), BigDecimal.ZERO, BigDecimal.ZERO),
                Collections.emptyList());
        MoneyTool.GroupExpense taxi = new MoneyTool.GroupExpense(
                "g2", "打车", "2026-12-01", MoneyTool.SplitMode.EQUAL,
                Arrays.asList("甲", "乙", "丙"),
                Arrays.asList(BigDecimal.ZERO, new BigDecimal("90"), BigDecimal.ZERO),
                Collections.emptyList());

        // Total 390 => each owes 130. Paid: 甲=300 (+170), 乙=90 (-40), 丙=0 (-130)
        MoneyTool.Settlement before = MoneyTool.settleGroup(Arrays.asList(dinner, taxi), null);
        assertEquals("390.00", before.total.toPlainString());
        assertEquals(2, before.transfers.size());

        // Record partial settle-up: 乙 -> 甲 40.00
        List<MoneyTool.Transfer> settled = Collections.singletonList(
                new MoneyTool.Transfer("乙", "甲", new BigDecimal("40.00")));
        MoneyTool.Settlement after = MoneyTool.settleGroup(Arrays.asList(dinner, taxi), settled);
        assertEquals(1, after.transfers.size());
        assertEquals("丙", after.transfers.get(0).from);
        assertEquals("甲", after.transfers.get(0).to);
        assertEquals("130.00", after.transfers.get(0).amount.toPlainString());

        // Serialization round-trip of GroupExpense & SettleRecord
        String encodedExp = LedgerBook.encodeGroupExpense(dinner);
        MoneyTool.GroupExpense decodedExp = LedgerBook.decodeGroupExpense(encodedExp);
        assertEquals(dinner.title, decodedExp.title);
        assertEquals(dinner.names, decodedExp.names);
        assertEquals(dinner.mode, decodedExp.mode);

        LedgerBook.SettleRecord sr = new LedgerBook.SettleRecord(
                "sr1", "2026-12-02", "乙", "甲", new BigDecimal("40"), "结清晚饭");
        LedgerBook.SettleRecord srBack = LedgerBook.decodeSettleRecord(LedgerBook.encode(sr));
        assertEquals("乙", srBack.from);
        assertEquals("甲", srBack.to);
        assertEquals("40.00", srBack.amount.toPlainString());
    }

    @Test
    public void invalidSplitInputsThrowToolException() {
        expectToolException("至少需要 2 位", () -> MoneyTool.settle(
                Collections.singletonList("独行侠"),
                Collections.singletonList(new BigDecimal("50")),
                MoneyTool.SplitMode.EQUAL, null));

        expectToolException("不能为负数", () -> MoneyTool.settle(
                Arrays.asList("A", "B"),
                Arrays.asList(new BigDecimal("-10"), new BigDecimal("20")),
                MoneyTool.SplitMode.EQUAL, null));

        expectToolException("必须大于 0", () -> MoneyTool.settle(
                Arrays.asList("A", "B"),
                Arrays.asList(BigDecimal.ZERO, BigDecimal.ZERO),
                MoneyTool.SplitMode.EQUAL, null));

        expectToolException("重复", () -> MoneyTool.settle(
                Arrays.asList("小明", "小明"),
                Arrays.asList(new BigDecimal("10"), BigDecimal.ZERO),
                MoneyTool.SplitMode.EQUAL, null));

        expectToolException("100%", () -> MoneyTool.splitByPercent(
                new BigDecimal("100"),
                Arrays.asList(new BigDecimal("40"), new BigDecimal("40"))));

        expectToolException("不一致", () -> MoneyTool.splitExact(
                new BigDecimal("100"),
                Arrays.asList(new BigDecimal("40"), new BigDecimal("50"))));

        expectToolException("权重合计必须大于 0", () -> MoneyTool.splitWeighted(
                new BigDecimal("100"),
                Arrays.asList(BigDecimal.ZERO, BigDecimal.ZERO)));
    }

    @Test
    public void ledgerFilterCategoryBreakdownAndBudgetEvaluation() throws Exception {
        List<LedgerBook.Entry> entries = Arrays.asList(
                new LedgerBook.Entry("e1", "2026-12-01", new BigDecimal("120.00"), "餐饮", "聚餐", false, "r1", false),
                new LedgerBook.Entry("e2", "2026-12-02", new BigDecimal("80.00"), "交通", "打车", true, "", false),
                new LedgerBook.Entry("e3", "2026-12-03", new BigDecimal("-500.00"), "工资", "兼职", false, "", false),
                new LedgerBook.Entry("e4", "2026-11-28", new BigDecimal("50.00"), "餐饮", "午饭", false, "", false)
        );
        Map<String, String> accounts = new HashMap<>();
        accounts.put("e1", "微信");
        accounts.put("e2", "支付宝");

        List<LedgerBook.Entry> dec = LedgerBook.filter(entries, accounts,
                new LedgerBook.Filter("", "2026-12", "", "", LedgerBook.EntryType.ALL));
        assertEquals(3, dec.size());

        List<LedgerBook.Entry> pending = LedgerBook.filter(entries, accounts,
                new LedgerBook.Filter("微信", "2026-12", "", "", LedgerBook.EntryType.PENDING_REIMBURSE));
        assertEquals(1, pending.size());
        assertEquals("e1", pending.get(0).id);

        List<LedgerBook.CategoryStat> stats = LedgerBook.categoryBreakdown(dec, true);
        assertEquals(2, stats.size());
        assertEquals("餐饮", stats.get(0).category);
        assertEquals("60.0", stats.get(0).percent.toPlainString());
        assertEquals("交通", stats.get(1).category);
        assertEquals("40.0", stats.get(1).percent.toPlainString());

        LedgerBook.BudgetStatus okBudget = LedgerBook.evaluateBudget("", new BigDecimal("300"), dec);
        assertFalse(okBudget.overBudget);
        assertEquals("200.00", okBudget.spent.toPlainString());
        assertEquals("100.00", okBudget.remaining.toPlainString());

        LedgerBook.BudgetStatus overBudget = LedgerBook.evaluateBudget("餐饮", new BigDecimal("100"), dec);
        assertTrue(overBudget.overBudget);
        assertEquals("-20.00", overBudget.remaining.toPlainString());
        assertEquals("120.0", overBudget.percentUsed.toPlainString());
    }

    @Test
    public void b05SearchKeywordsIncludeAaAndSplit() {
        String kw = ToolCatalog.keywords("B05").toLowerCase(Locale.ROOT);
        assertTrue("B05 keywords must match AA", kw.contains("aa"));
        assertTrue("B05 keywords must match 分账", kw.contains("分账"));
        assertTrue("B05 keywords must match 预算", kw.contains("预算"));
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void expectToolException(String expectedSubstring, ThrowingRunnable action) {
        try {
            action.run();
            fail("Expected ToolException containing: " + expectedSubstring);
        } catch (ToolException ex) {
            assertTrue("Unexpected message: " + ex.getMessage(),
                    ex.getMessage() != null && ex.getMessage().contains(expectedSubstring));
        } catch (Exception other) {
            fail("Expected ToolException, got " + other);
        }
    }
}
