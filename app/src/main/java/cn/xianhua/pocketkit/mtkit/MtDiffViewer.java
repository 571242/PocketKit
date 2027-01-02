package cn.xianhua.pocketkit.mtkit;


import cn.xianhua.pocketkit.UiLifecycle;
import android.app.Activity;
import android.app.Dialog;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import cn.xianhua.pocketkit.ToolUi;

/**
 * MT 风格双窗文件差异对比查看器。
 * 支持自动识别左右编码（含二进制 AXML 自动反编译对比）、统一单栏 / 左右双栏切换、
 * 只看差异块折叠、忽略空白差异、行内字符级二次高亮、▲上一处/▼下一处差异跳转及 Unified .patch 导出。
 */
public final class MtDiffViewer {
    private static final int MAX_DIFF_FILE_BYTES = 4 * 1024 * 1024;

    private MtDiffViewer() {}

    /** 对比两个通用文件数据源 */
    public static void open(Activity host, MtSource leftSource, MtSource rightSource) {
        if (!MtTheme.alive(host) || leftSource == null || rightSource == null) return;
        MtTheme theme = MtTheme.of(host);
        ExecutorService loader = Executors.newSingleThreadExecutor();
        loader.execute(() -> {
            try {
                byte[] leftRaw = MtSources.readBounded(leftSource, MAX_DIFF_FILE_BYTES);
                byte[] rightRaw = MtSources.readBounded(rightSource, MAX_DIFF_FILE_BYTES);

                String leftText = decodeOrDecompile(leftRaw);
                String rightText = decodeOrDecompile(rightRaw);

                UiLifecycle.runIfAlive(host, () -> {
                    if (!MtTheme.alive(host)) return;
                    new Session(host, theme, leftSource.name(), leftText, rightSource.name(), rightText).show();
                });
            } catch (Throwable ex) {
                UiLifecycle.runIfAlive(host, () -> MtTheme.showError(host, "无法进行文件差异对比", ex));
            } finally {
                loader.shutdown();
            }
        });
    }

    /** 直接对比两段内存文本 */
    public static void openText(Activity host, String leftTitle, String leftText,
                                String rightTitle, String rightText) {
        if (!MtTheme.alive(host)) return;
        MtTheme theme = MtTheme.of(host);
        new Session(host, theme,
                leftTitle == null ? "左侧文本" : leftTitle, leftText == null ? "" : leftText,
                rightTitle == null ? "右侧文本" : rightTitle, rightText == null ? "" : rightText).show();
    }

    private static String decodeOrDecompile(byte[] raw) throws Exception {
        if (AxmlDecompiler.isBinaryXml(raw)) {
            return AxmlDecompiler.decompile(raw);
        }
        return CharsetCodec.detectAndDecode(raw).text;
    }

    private static final class Session {
        private final Activity host;
        private final MtTheme theme;
        private final String leftTitle;
        private final String leftText;
        private final String rightTitle;
        private final String rightText;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();

        private Dialog dialog;
        private MtTheme.TopBar topBar;
        private TextView statsBanner;
        private ListView listView;
        private Button modeBtn;
        private Button foldBtn;
        private Button wsBtn;
        private TextView navIndicator;

        private boolean sideBySide = false;
        private boolean onlyChanges = false;
        private boolean ignoreWhitespace = false;

        private MyersDiffEngine.Result lastResult;
        private List<MyersDiffEngine.DiffRow> visibleRows = new ArrayList<>();
        private List<Integer> visibleHunkIndices = new ArrayList<>();
        private int currentHunk = -1;
        private DiffAdapter adapter;

        Session(Activity host, MtTheme theme, String leftTitle, String leftText,
                String rightTitle, String rightText) {
            this.host = host;
            this.theme = theme;
            this.leftTitle = leftTitle;
            this.leftText = leftText;
            this.rightTitle = rightTitle;
            this.rightText = rightText;
            buildUi();
            recomputeAsync();
        }

        void show() {
            dialog.show();
        }

        private void buildUi() {
            LinearLayout root = new LinearLayout(host);
            root.setOrientation(LinearLayout.VERTICAL);

            // 1. 顶部标题栏
            topBar = theme.buildTopBar(host, "文件差异对比", leftTitle + "  ⇄  " + rightTitle,
                    () -> dialog.dismiss());
            Button exportBtn = theme.actionButton(host, "复制补丁", true, () -> {
                if (lastResult == null) return;
                String patch = MyersDiffEngine.toUnifiedPatch(leftTitle, rightTitle, lastResult);
                MtTheme.copyText(host, "Unified Patch 补丁", patch);
            });
            topBar.actions.addView(exportBtn);
            root.addView(topBar.container);
            root.addView(theme.divider(host));

            // 2. 控制选项条
            HorizontalScrollView ctrlScroll = new HorizontalScrollView(host);
            ctrlScroll.setHorizontalScrollBarEnabled(false);
            ctrlScroll.setBackgroundColor(theme.surface);
            LinearLayout ctrl = new LinearLayout(host);
            ctrl.setOrientation(LinearLayout.HORIZONTAL);
            int p = MtTheme.dp(host, 8);
            ctrl.setPadding(p, MtTheme.dp(host, 5), p, MtTheme.dp(host, 5));

            modeBtn = addChip(ctrl, "视图：统一单栏", () -> {
                sideBySide = !sideBySide;
                modeBtn.setText(sideBySide ? "视图：左右双栏" : "视图：统一单栏");
                if (adapter != null) adapter.notifyDataSetChanged();
            });
            foldBtn = addChip(ctrl, "显示：全文", () -> {
                onlyChanges = !onlyChanges;
                foldBtn.setText(onlyChanges ? "显示：仅差异块" : "显示：全文");
                applyVisibilityFilter();
            });
            wsBtn = addChip(ctrl, "空白：严格", () -> {
                ignoreWhitespace = !ignoreWhitespace;
                wsBtn.setText(ignoreWhitespace ? "空白：忽略" : "空白：严格");
                recomputeAsync();
            });
            ctrlScroll.addView(ctrl);
            root.addView(ctrlScroll);

            // 3. 统计横幅
            statsBanner = new TextView(host);
            ToolUi.text(statsBanner, theme.muted, 12f);
            statsBanner.setBackgroundColor(theme.surfaceAlt);
            statsBanner.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 5), MtTheme.dp(host, 10), MtTheme.dp(host, 5));
            statsBanner.setText("正在计算差异…");
            root.addView(statsBanner);
            root.addView(theme.divider(host));

            // 4. 差异列表视图
            listView = new ListView(host);
            listView.setDivider(null);
            listView.setDividerHeight(0);
            listView.setBackgroundColor(theme.base);
            adapter = new DiffAdapter();
            listView.setAdapter(adapter);
            root.addView(listView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            // 5. 底部差异块跳转栏
            root.addView(theme.divider(host));
            LinearLayout navBar = new LinearLayout(host);
            navBar.setOrientation(LinearLayout.HORIZONTAL);
            navBar.setGravity(Gravity.CENTER_VERTICAL);
            navBar.setBackgroundColor(theme.surface);
            navBar.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 6), MtTheme.dp(host, 10), MtTheme.dp(host, 6));

            Button prevBtn = theme.chipButton(host, "▲ 上一处差异", () -> jumpHunk(-1));
            Button nextBtn = theme.chipButton(host, "▼ 下一处差异", () -> jumpHunk(1));
            navIndicator = new TextView(host);
            ToolUi.text(navIndicator, theme.muted, 12.5f);
            navIndicator.setGravity(Gravity.CENTER);

            navBar.addView(prevBtn);
            navBar.addView(navIndicator, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            navBar.addView(nextBtn);
            root.addView(navBar);

            dialog = theme.createFullscreenDialog(host, root, worker::shutdownNow);
        }

        private Button addChip(LinearLayout bar, String label, Runnable onClick) {
            Button btn = theme.chipButton(host, label, onClick);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = MtTheme.dp(host, 6);
            bar.addView(btn, lp);
            return btn;
        }

        private void recomputeAsync() {
            statsBanner.setText("正在执行 Myers 差异对比…");
            final boolean ignoreWs = ignoreWhitespace;
            worker.execute(() -> {
                MyersDiffEngine.Result res = MyersDiffEngine.compute(leftText, rightText, ignoreWs);
                UiLifecycle.runIfAlive(host, () -> {
                    if (!MtTheme.alive(host)) return;
                    lastResult = res;
                    if (res.hunkStartIndices.isEmpty()) {
                        statsBanner.setText(String.format(Locale.ROOT,
                                "两文件内容完全一致（共 %d 行）", res.equalLines));
                    } else {
                        statsBanner.setText(String.format(Locale.ROOT,
                                "共 %d 处差异块 · +%d 新增 · -%d 删除 · ~%d 修改 · %d 行相同",
                                res.hunkStartIndices.size(), res.addedLines, res.deletedLines,
                                res.modifiedLines, res.equalLines));
                    }
                    applyVisibilityFilter();
                });
            });
        }

        private void applyVisibilityFilter() {
            if (lastResult == null) return;
            visibleRows = onlyChanges
                    ? MyersDiffEngine.foldContext(lastResult.rows, 3)
                    : lastResult.rows;
            visibleHunkIndices = new ArrayList<>();
            boolean inHunk = false;
            for (int i = 0; i < visibleRows.size(); i++) {
                MyersDiffEngine.RowKind k = visibleRows.get(i).kind;
                boolean isDiff = (k == MyersDiffEngine.RowKind.DELETE
                        || k == MyersDiffEngine.RowKind.INSERT
                        || k == MyersDiffEngine.RowKind.MODIFY);
                if (isDiff && !inHunk) {
                    visibleHunkIndices.add(i);
                    inHunk = true;
                } else if (!isDiff) {
                    inHunk = false;
                }
            }
            currentHunk = visibleHunkIndices.isEmpty() ? -1 : 0;
            updateNavIndicator();
            adapter.notifyDataSetChanged();
        }

        private void jumpHunk(int delta) {
            if (visibleHunkIndices.isEmpty()) {
                Toast.makeText(host, "没有可跳转的差异块", Toast.LENGTH_SHORT).show();
                return;
            }
            int size = visibleHunkIndices.size();
            if (currentHunk < 0) {
                currentHunk = 0;
            } else {
                currentHunk = (currentHunk + delta + size) % size;
            }
            int targetPos = visibleHunkIndices.get(currentHunk);
            listView.setSelectionFromTop(targetPos, MtTheme.dp(host, 24));
            updateNavIndicator();
        }

        private void updateNavIndicator() {
            if (visibleHunkIndices.isEmpty()) {
                navIndicator.setText("0 处差异");
            } else {
                navIndicator.setText("差异 " + (currentHunk + 1) + " / " + visibleHunkIndices.size());
            }
        }

        private final class DiffAdapter extends BaseAdapter {
            @Override
            public int getCount() {
                return visibleRows.size();
            }

            @Override
            public Object getItem(int position) {
                return visibleRows.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                MyersDiffEngine.DiffRow row = visibleRows.get(position);
                if (row.kind == MyersDiffEngine.RowKind.FOLDED) {
                    return buildFoldedView(row);
                }
                return sideBySide ? buildSideBySideRow(row) : buildUnifiedRow(row);
            }

            private View buildFoldedView(MyersDiffEngine.DiffRow row) {
                TextView tv = new TextView(host);
                tv.setText("⋯ 已折叠 " + row.foldedCount + " 行相同内容（切换「显示：全文」展开） ⋯");
                ToolUi.text(tv, theme.accent, 11.5f);
                tv.setGravity(Gravity.CENTER);
                tv.setBackgroundColor(theme.diffHunkBg);
                int p = MtTheme.dp(host, 6);
                tv.setPadding(p, p, p, p);
                return tv;
            }

            private View buildUnifiedRow(MyersDiffEngine.DiffRow row) {
                LinearLayout box = new LinearLayout(host);
                box.setOrientation(LinearLayout.VERTICAL);
                if (row.kind == MyersDiffEngine.RowKind.MODIFY) {
                    box.addView(singleCodeLine(row.leftLine, -1, "− ", row.leftText,
                            theme.diffDelBg, theme.diffDelStrongBg, theme.diffDelText, row.leftHighlights));
                    box.addView(singleCodeLine(-1, row.rightLine, "+ ", row.rightText,
                            theme.diffAddBg, theme.diffAddStrongBg, theme.diffAddText, row.rightHighlights));
                } else if (row.kind == MyersDiffEngine.RowKind.DELETE) {
                    box.addView(singleCodeLine(row.leftLine, -1, "− ", row.leftText,
                            theme.diffDelBg, theme.diffDelStrongBg, theme.diffDelText, null));
                } else if (row.kind == MyersDiffEngine.RowKind.INSERT) {
                    box.addView(singleCodeLine(-1, row.rightLine, "+ ", row.rightText,
                            theme.diffAddBg, theme.diffAddStrongBg, theme.diffAddText, null));
                } else {
                    box.addView(singleCodeLine(row.leftLine, row.rightLine, "  ", row.leftText,
                            theme.base, 0, theme.ink, null));
                }
                return box;
            }

            private View singleCodeLine(int leftNo, int rightNo, String prefix, String text,
                                        int bg, int strongBg, int fg, List<MyersDiffEngine.CharRange> ranges) {
                LinearLayout line = new LinearLayout(host);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setBackgroundColor(bg);
                int pv = MtTheme.dp(host, 2);
                int ph = MtTheme.dp(host, 6);
                line.setPadding(ph, pv, ph, pv);

                TextView gutter = new TextView(host);
                gutter.setTypeface(Typeface.MONOSPACE);
                ToolUi.text(gutter, theme.gutterText, 10.5f);
                String lStr = leftNo > 0 ? String.format(Locale.ROOT, "%4d", leftNo) : "    ";
                String rStr = rightNo > 0 ? String.format(Locale.ROOT, "%4d", rightNo) : "    ";
                gutter.setText(lStr + " " + rStr + " ");
                line.addView(gutter);

                TextView code = new TextView(host);
                code.setTypeface(Typeface.MONOSPACE);
                ToolUi.text(code, fg, 11.5f);
                code.setText(applyIntraHighlights(prefix, text, strongBg, ranges));
                line.addView(code, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                return line;
            }

            private View buildSideBySideRow(MyersDiffEngine.DiffRow row) {
                LinearLayout pair = new LinearLayout(host);
                pair.setOrientation(LinearLayout.HORIZONTAL);

                int lBg = (row.kind == MyersDiffEngine.RowKind.DELETE || row.kind == MyersDiffEngine.RowKind.MODIFY)
                        ? theme.diffDelBg : theme.base;
                int rBg = (row.kind == MyersDiffEngine.RowKind.INSERT || row.kind == MyersDiffEngine.RowKind.MODIFY)
                        ? theme.diffAddBg : theme.base;
                int lFg = (lBg == theme.base) ? theme.ink : theme.diffDelText;
                int rFg = (rBg == theme.base) ? theme.ink : theme.diffAddText;

                pair.addView(halfCell(row.leftLine, row.leftText, lBg, theme.diffDelStrongBg, lFg, row.leftHighlights),
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                View sep = new View(host);
                sep.setBackgroundColor(theme.outline);
                pair.addView(sep, new LinearLayout.LayoutParams(Math.max(1, MtTheme.dp(host, 1)), ViewGroup.LayoutParams.MATCH_PARENT));
                pair.addView(halfCell(row.rightLine, row.rightText, rBg, theme.diffAddStrongBg, rFg, row.rightHighlights),
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                return pair;
            }

            private View halfCell(int lineNo, String text, int bg, int strongBg, int fg,
                                  List<MyersDiffEngine.CharRange> ranges) {
                LinearLayout cell = new LinearLayout(host);
                cell.setOrientation(LinearLayout.HORIZONTAL);
                cell.setBackgroundColor(bg);
                int ph = MtTheme.dp(host, 4);
                int pv = MtTheme.dp(host, 2);
                cell.setPadding(ph, pv, ph, pv);

                TextView no = new TextView(host);
                no.setTypeface(Typeface.MONOSPACE);
                ToolUi.text(no, theme.gutterText, 10f);
                no.setText(lineNo > 0 ? String.format(Locale.ROOT, "%4d ", lineNo) : "     ");
                cell.addView(no);

                TextView code = new TextView(host);
                code.setTypeface(Typeface.MONOSPACE);
                ToolUi.text(code, fg, 11f);
                code.setEllipsize(TextUtils.TruncateAt.END);
                code.setText(applyIntraHighlights("", text == null ? "" : text, strongBg, ranges));
                cell.addView(code, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                return cell;
            }

            private CharSequence applyIntraHighlights(String prefix, String text, int strongBg,
                                                      List<MyersDiffEngine.CharRange> ranges) {
                if (ranges == null || ranges.isEmpty() || strongBg == 0) {
                    return prefix + text;
                }
                SpannableStringBuilder ssb = new SpannableStringBuilder(prefix);
                int baseOff = prefix.length();
                ssb.append(text);
                for (MyersDiffEngine.CharRange r : ranges) {
                    int s = Math.max(0, Math.min(text.length(), r.start));
                    int e = Math.max(s, Math.min(text.length(), r.end));
                    if (e > s) {
                        ssb.setSpan(new BackgroundColorSpan(strongBg),
                                baseOff + s, baseOff + e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
                return ssb;
            }
        }
    }
}
