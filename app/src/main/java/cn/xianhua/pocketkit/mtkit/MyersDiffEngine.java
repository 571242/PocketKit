package cn.xianhua.pocketkit.mtkit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 高性能行级 + 行内字符级差异对比引擎。
 * 采用「首尾公共行剥离 + 行哈希降维 + Myers 最短编辑路径（超大规模自动锚点分块回退）」，
 * 彻底突破传统二维 DP 矩阵 1600 行内存爆炸上限，轻松处理数万行源码/配置对比，
 * 并对相邻替换行自动执行字符级二次高亮定位与标准 Unified .patch 补丁导出。
 */
final class MyersDiffEngine {
    private static final int MAX_MYERS_D = 1800;
    private static final int MAX_INTRALINE_CHARS = 600;

    enum RowKind {
        EQUAL,
        DELETE,
        INSERT,
        MODIFY,
        FOLDED
    }

    /** 字符级差异区间 [start, end) */
    static final class CharRange {
        final int start;
        final int end;

        CharRange(int start, int end) {
            this.start = start;
            this.end = end;
        }
    }

    /** 对齐后的单行展示模型（同时服务统一单栏与左右双栏视图） */
    static final class DiffRow {
        final RowKind kind;
        final int leftLine;   // 1-based，无对应行时为 -1
        final int rightLine;  // 1-based，无对应行时为 -1
        final String leftText;
        final String rightText;
        final List<CharRange> leftHighlights;
        final List<CharRange> rightHighlights;
        final int foldedCount;

        DiffRow(RowKind kind, int leftLine, int rightLine, String leftText, String rightText,
                List<CharRange> leftHighlights, List<CharRange> rightHighlights, int foldedCount) {
            this.kind = kind;
            this.leftLine = leftLine;
            this.rightLine = rightLine;
            this.leftText = leftText;
            this.rightText = rightText;
            this.leftHighlights = leftHighlights;
            this.rightHighlights = rightHighlights;
            this.foldedCount = foldedCount;
        }
    }

    /** 差异对比结果总览 */
    static final class Result {
        final List<DiffRow> rows;
        final List<Integer> hunkStartIndices;
        final int addedLines;
        final int deletedLines;
        final int modifiedLines;
        final int equalLines;

        Result(List<DiffRow> rows, List<Integer> hunkStartIndices,
               int addedLines, int deletedLines, int modifiedLines, int equalLines) {
            this.rows = rows;
            this.hunkStartIndices = hunkStartIndices;
            this.addedLines = addedLines;
            this.deletedLines = deletedLines;
            this.modifiedLines = modifiedLines;
            this.equalLines = equalLines;
        }
    }

    private enum OpKind { EQUAL, DELETE, INSERT }

    private static final class RawOp {
        final OpKind kind;
        final int leftIdx;
        final int rightIdx;

        RawOp(OpKind kind, int leftIdx, int rightIdx) {
            this.kind = kind;
            this.leftIdx = leftIdx;
            this.rightIdx = rightIdx;
        }
    }

    private MyersDiffEngine() {}

    /** 执行全量行级与字符级对比 */
    static Result compute(String leftContent, String rightContent, boolean ignoreWhitespace) {
        String[] leftLines = splitLines(leftContent);
        String[] rightLines = splitLines(rightContent);

        int[] leftKeys = hashLines(leftLines, ignoreWhitespace);
        int[] rightKeys = hashLines(rightLines, ignoreWhitespace);

        // 1. 首尾公共行快速剥离，大幅缩减核心对比窗口
        int prefix = 0;
        int minLen = Math.min(leftKeys.length, rightKeys.length);
        while (prefix < minLen && keysEqual(leftKeys[prefix], rightKeys[prefix],
                leftLines[prefix], rightLines[prefix], ignoreWhitespace)) {
            prefix++;
        }

        int leftEnd = leftKeys.length;
        int rightEnd = rightKeys.length;
        while (leftEnd > prefix && rightEnd > prefix
                && keysEqual(leftKeys[leftEnd - 1], rightKeys[rightEnd - 1],
                leftLines[leftEnd - 1], rightLines[rightEnd - 1], ignoreWhitespace)) {
            leftEnd--;
            rightEnd--;
        }

        List<RawOp> ops = new ArrayList<>(leftLines.length + rightLines.length);
        for (int i = 0; i < prefix; i++) {
            ops.add(new RawOp(OpKind.EQUAL, i, i));
        }

        int midLeftLen = leftEnd - prefix;
        int midRightLen = rightEnd - prefix;
        if (midLeftLen > 0 || midRightLen > 0) {
            List<RawOp> middle = computeMiddleOps(
                    leftLines, rightLines, leftKeys, rightKeys,
                    prefix, leftEnd, prefix, rightEnd, ignoreWhitespace);
            ops.addAll(middle);
        }

        int tailCount = leftKeys.length - leftEnd;
        for (int i = 0; i < tailCount; i++) {
            ops.add(new RawOp(OpKind.EQUAL, leftEnd + i, rightEnd + i));
        }

        // 2. 合并相邻 DELETE + INSERT 为成对 MODIFY 并计算行内字符级高亮
        List<DiffRow> rows = new ArrayList<>(ops.size());
        int added = 0;
        int deleted = 0;
        int modified = 0;
        int equal = 0;

        int i = 0;
        while (i < ops.size()) {
            RawOp op = ops.get(i);
            if (op.kind == OpKind.EQUAL) {
                rows.add(new DiffRow(RowKind.EQUAL, op.leftIdx + 1, op.rightIdx + 1,
                        leftLines[op.leftIdx], rightLines[op.rightIdx], null, null, 0));
                equal++;
                i++;
                continue;
            }
            List<RawOp> dels = new ArrayList<>();
            List<RawOp> ins = new ArrayList<>();
            while (i < ops.size() && ops.get(i).kind != OpKind.EQUAL) {
                if (ops.get(i).kind == OpKind.DELETE) dels.add(ops.get(i));
                else ins.add(ops.get(i));
                i++;
            }
            int pairs = Math.min(dels.size(), ins.size());
            for (int p = 0; p < pairs; p++) {
                int li = dels.get(p).leftIdx;
                int ri = ins.get(p).rightIdx;
                String lt = leftLines[li];
                String rt = rightLines[ri];
                List<CharRange>[] hl = computeIntraLineDiff(lt, rt);
                rows.add(new DiffRow(RowKind.MODIFY, li + 1, ri + 1, lt, rt, hl[0], hl[1], 0));
                modified++;
            }
            for (int p = pairs; p < dels.size(); p++) {
                int li = dels.get(p).leftIdx;
                rows.add(new DiffRow(RowKind.DELETE, li + 1, -1, leftLines[li], "", null, null, 0));
                deleted++;
            }
            for (int p = pairs; p < ins.size(); p++) {
                int ri = ins.get(p).rightIdx;
                rows.add(new DiffRow(RowKind.INSERT, -1, ri + 1, "", rightLines[ri], null, null, 0));
                added++;
            }
        }

        // 3. 记录所有差异块起始索引，供「▲上一处 / ▼下一处」秒跳
        List<Integer> hunks = new ArrayList<>();
        boolean inHunk = false;
        for (int idx = 0; idx < rows.size(); idx++) {
            boolean diff = rows.get(idx).kind != RowKind.EQUAL;
            if (diff && !inHunk) {
                hunks.add(idx);
                inHunk = true;
            } else if (!diff) {
                inHunk = false;
            }
        }
        return new Result(rows, hunks, added, deleted, modified, equal);
    }

    /** 过滤出「只看差异块（前后保留 contextLines 行上下文，中间折叠）」视图列表 */
    static List<DiffRow> foldContext(List<DiffRow> allRows, int contextLines) {
        if (allRows.isEmpty()) return allRows;
        boolean[] keep = new boolean[allRows.size()];
        for (int i = 0; i < allRows.size(); i++) {
            if (allRows.get(i).kind != RowKind.EQUAL) {
                int from = Math.max(0, i - contextLines);
                int to = Math.min(allRows.size() - 1, i + contextLines);
                for (int j = from; j <= to; j++) {
                    keep[j] = true;
                }
            }
        }
        List<DiffRow> folded = new ArrayList<>();
        int idx = 0;
        while (idx < allRows.size()) {
            if (keep[idx]) {
                folded.add(allRows.get(idx));
                idx++;
            } else {
                int start = idx;
                while (idx < allRows.size() && !keep[idx]) idx++;
                int skipped = idx - start;
                folded.add(new DiffRow(RowKind.FOLDED, -1, -1, "", "", null, null, skipped));
            }
        }
        return folded;
    }

    /** 导出标准 Unified Diff (.patch) 文本 */
    static String toUnifiedPatch(String leftTitle, String rightTitle, Result result) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- ").append(leftTitle == null ? "left" : leftTitle).append('\n');
        sb.append("+++ ").append(rightTitle == null ? "right" : rightTitle).append('\n');
        List<DiffRow> folded = foldContext(result.rows, 3);
        for (DiffRow row : folded) {
            if (row.kind == RowKind.FOLDED) {
                sb.append("@@ ... 折叠 ").append(row.foldedCount).append(" 行相同内容 ... @@\n");
            } else if (row.kind == RowKind.EQUAL) {
                sb.append(' ').append(row.leftText).append('\n');
            } else if (row.kind == RowKind.DELETE) {
                sb.append('-').append(row.leftText).append('\n');
            } else if (row.kind == RowKind.INSERT) {
                sb.append('+').append(row.rightText).append('\n');
            } else if (row.kind == RowKind.MODIFY) {
                sb.append('-').append(row.leftText).append('\n');
                sb.append('+').append(row.rightText).append('\n');
            }
        }
        return sb.toString();
    }

    /** Myers 有界最短编辑脚本；若差异步数超上限则平滑降级为基于稀有行锚点的贪心对齐 */
    private static List<RawOp> computeMiddleOps(
            String[] left, String[] right, int[] lk, int[] rk,
            int lStart, int lEnd, int rStart, int rEnd, boolean ignoreWs) {
        int n = lEnd - lStart;
        int m = rEnd - rStart;
        if (n == 0) {
            List<RawOp> out = new ArrayList<>(m);
            for (int j = 0; j < m; j++) out.add(new RawOp(OpKind.INSERT, -1, rStart + j));
            return out;
        }
        if (m == 0) {
            List<RawOp> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) out.add(new RawOp(OpKind.DELETE, lStart + i, -1));
            return out;
        }

        int maxD = Math.min(n + m, MAX_MYERS_D);
        int offset = maxD;
        int[] v = new int[2 * maxD + 1];
        Arrays.fill(v, -1);
        v[offset + 1] = 0;
        List<int[]> trace = new ArrayList<>();

        for (int d = 0; d <= maxD; d++) {
            trace.add(v.clone());
            for (int k = -d; k <= d; k += 2) {
                int x;
                if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                    x = v[offset + k + 1];
                } else {
                    x = v[offset + k - 1] + 1;
                }
                int y = x - k;
                while (x < n && y < m && keysEqual(
                        lk[lStart + x], rk[rStart + y],
                        left[lStart + x], right[rStart + y], ignoreWs)) {
                    x++;
                    y++;
                }
                v[offset + k] = x;
                if (x >= n && y >= m) {
                    return backtrackMyers(trace, offset, lStart, rStart, n, m);
                }
            }
        }

        // 超大差异文件优雅降级：按唯一公共行锚点分段贪心对齐，绝不 OOM / 绝不报错拒绝
        return fallbackAnchorAlign(left, right, lk, rk, lStart, lEnd, rStart, rEnd, ignoreWs);
    }

    private static List<RawOp> backtrackMyers(List<int[]> trace, int offset,
                                              int lStart, int rStart, int n, int m) {
        List<RawOp> rev = new ArrayList<>(n + m);
        int x = n;
        int y = m;
        for (int d = trace.size() - 1; d > 0; d--) {
            int[] prev = trace.get(d);
            int k = x - y;
            int prevK;
            if (k == -d || (k != d && prev[offset + k - 1] < prev[offset + k + 1])) {
                prevK = k + 1;
            } else {
                prevK = k - 1;
            }
            int prevX = prev[offset + prevK];
            int prevY = prevX - prevK;
            while (x > prevX && y > prevY) {
                x--;
                y--;
                rev.add(new RawOp(OpKind.EQUAL, lStart + x, rStart + y));
            }
            if (x == prevX) {
                y--;
                rev.add(new RawOp(OpKind.INSERT, -1, rStart + y));
            } else {
                x--;
                rev.add(new RawOp(OpKind.DELETE, lStart + x, -1));
            }
        }
        while (x > 0 && y > 0) {
            x--;
            y--;
            rev.add(new RawOp(OpKind.EQUAL, lStart + x, rStart + y));
        }
        List<RawOp> ordered = new ArrayList<>(rev.size());
        for (int i = rev.size() - 1; i >= 0; i--) {
            ordered.add(rev.get(i));
        }
        return ordered;
    }

    private static List<RawOp> fallbackAnchorAlign(
            String[] left, String[] right, int[] lk, int[] rk,
            int lStart, int lEnd, int rStart, int rEnd, boolean ignoreWs) {
        Map<Integer, Integer> rightIndex = new HashMap<>();
        for (int j = rStart; j < rEnd; j++) {
            Integer existing = rightIndex.get(rk[j]);
            if (existing == null) rightIndex.put(rk[j], j);
            else rightIndex.put(rk[j], -1); // 非唯一行不作为锚点
        }
        List<RawOp> out = new ArrayList<>();
        int li = lStart;
        int ri = rStart;
        for (int i = lStart; i < lEnd; i++) {
            Integer match = rightIndex.get(lk[i]);
            if (match != null && match >= ri && keysEqual(lk[i], rk[match], left[i], right[match], ignoreWs)) {
                while (li < i) out.add(new RawOp(OpKind.DELETE, li++, -1));
                while (ri < match) out.add(new RawOp(OpKind.INSERT, -1, ri++));
                out.add(new RawOp(OpKind.EQUAL, li++, ri++));
            }
        }
        while (li < lEnd) out.add(new RawOp(OpKind.DELETE, li++, -1));
        while (ri < rEnd) out.add(new RawOp(OpKind.INSERT, -1, ri++));
        return out;
    }

    /** 对修改行计算首尾公共字符之外的差异区间（极速 O(L) 行内高亮） */
    @SuppressWarnings("unchecked")
    private static List<CharRange>[] computeIntraLineDiff(String a, String b) {
        List<CharRange> leftHl = new ArrayList<>(1);
        List<CharRange> rightHl = new ArrayList<>(1);
        if (a.length() <= MAX_INTRALINE_CHARS && b.length() <= MAX_INTRALINE_CHARS) {
            int prefix = 0;
            int min = Math.min(a.length(), b.length());
            while (prefix < min && a.charAt(prefix) == b.charAt(prefix)) {
                prefix++;
            }
            int aEnd = a.length();
            int bEnd = b.length();
            while (aEnd > prefix && bEnd > prefix && a.charAt(aEnd - 1) == b.charAt(bEnd - 1)) {
                aEnd--;
                bEnd--;
            }
            if (aEnd > prefix) leftHl.add(new CharRange(prefix, aEnd));
            if (bEnd > prefix) rightHl.add(new CharRange(prefix, bEnd));
        }
        return new List[]{leftHl, rightHl};
    }

    private static String[] splitLines(String text) {
        if (text == null || text.isEmpty()) return new String[0];
        String norm = text.replace("\r\n", "\n").replace('\r', '\n');
        return norm.split("\n", -1);
    }

    private static int[] hashLines(String[] lines, boolean ignoreWs) {
        int[] hashes = new int[lines.length];
        for (int i = 0; i < lines.length; i++) {
            hashes[i] = normalize(lines[i], ignoreWs).hashCode();
        }
        return hashes;
    }

    private static boolean keysEqual(int h1, int h2, String s1, String s2, boolean ignoreWs) {
        if (h1 != h2) return false;
        return normalize(s1, ignoreWs).equals(normalize(s2, ignoreWs));
    }

    private static String normalize(String line, boolean ignoreWs) {
        if (!ignoreWs) return line;
        return line.trim().replaceAll("\\s+", " ");
    }
}
