package cn.xianhua.pocketkit.manager;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import cn.xianhua.pocketkit.ManagerAlgorithms;
import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.ToolUi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * MT 风格高级多选（全选/反选/通配符与正则匹配/同扩展名全选）与异步递归深度文件搜索器。
 * 递归搜索支持按文件名（子串/通配符/正则）、最小体积、文本文件内容关键字流式检索，
 * 结果实时上屏，单击即可跳转并高亮定位到目标文件所在目录。
 */
public final class SearchSelectController {
    private static final int MAX_SEARCH_RESULTS = 400;
    private static final int MAX_SEARCH_DEPTH = 24;
    private static final long MAX_CONTENT_SCAN_BYTES = 1024L * 1024; // 单文件最多扫描前 1MB 文本

    public interface HostCallback {
        void onSelectionChanged();
        void onLocateSearchResult(ManagerStore.Node dir, ManagerStore.Node file);
    }

    private final Activity activity;
    private final ManagerStore store;
    private final int ink, muted, accent;
    private final HostCallback callback;

    public SearchSelectController(Activity activity, ManagerStore store, int ink, int muted, int accent,
                                  HostCallback callback) {
        this.activity = activity;
        this.store = store;
        this.ink = ink;
        this.muted = muted;
        this.accent = accent;
        this.callback = callback;
    }

    /** 弹出 MT 风格高级选择菜单 */
    public void showSelectMenu(PaneState pane) {
        if (pane == null) return;
        String[] items = {
                "全选当前列表 (" + pane.visible.size() + " 项)",
                "反选当前列表",
                "按通配符 / 正则匹配选择…",
                "选中同扩展名文件",
                "仅选择文件（排除文件夹）",
                "仅选择文件夹",
                "清除全部已选"
        };
        new AlertDialog.Builder(activity)
                .setTitle("高级选择")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            for (ManagerStore.Node n : pane.visible) pane.selected.add(n.location());
                            callback.onSelectionChanged();
                            break;
                        case 1:
                            for (ManagerStore.Node n : pane.visible) {
                                String loc = n.location();
                                if (!pane.selected.add(loc)) pane.selected.remove(loc);
                            }
                            callback.onSelectionChanged();
                            break;
                        case 2:
                            showPatternSelectDialog(pane);
                            break;
                        case 3:
                            selectSameExtension(pane);
                            break;
                        case 4:
                            pane.selected.clear();
                            for (ManagerStore.Node n : pane.visible) {
                                if (!n.directory) pane.selected.add(n.location());
                            }
                            callback.onSelectionChanged();
                            break;
                        case 5:
                            pane.selected.clear();
                            for (ManagerStore.Node n : pane.visible) {
                                if (n.directory) pane.selected.add(n.location());
                            }
                            callback.onSelectionChanged();
                            break;
                        case 6:
                            pane.selected.clear();
                            callback.onSelectionChanged();
                            break;
                    }
                })
                .show();
    }

    private void selectSameExtension(PaneState pane) {
        List<ManagerStore.Node> sel = pane.selectedNodes();
        String targetExt = null;
        for (ManagerStore.Node n : sel) {
            if (!n.directory) {
                targetExt = ManagerAlgorithms.extensionOf(n.name);
                if (!targetExt.isEmpty()) break;
            }
        }
        if (targetExt == null || targetExt.isEmpty()) {
            Toast.makeText(activity, "请先勾选至少一个带扩展名的参考文件", Toast.LENGTH_SHORT).show();
            return;
        }
        int matched = 0;
        for (ManagerStore.Node n : pane.visible) {
            if (!n.directory && targetExt.equalsIgnoreCase(ManagerAlgorithms.extensionOf(n.name))) {
                pane.selected.add(n.location());
                matched++;
            }
        }
        callback.onSelectionChanged();
        Toast.makeText(activity, "已选中 " + matched + " 个 ." + targetExt + " 文件", Toast.LENGTH_SHORT).show();
    }

    private void showPatternSelectDialog(PaneState pane) {
        int dp12 = ToolUi.dp(activity, 12);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp12, dp12, dp12, 0);

        EditText exprInput = new EditText(activity);
        exprInput.setSingleLine(true);
        exprInput.setHint("例：*.apk 或 ^IMG_\\d+\\.jpg$");
        box.addView(exprInput);

        CheckBox regexCb = new CheckBox(activity);
        regexCb.setText("使用正则表达式（不勾选则使用通配符 * / ?）");
        box.addView(regexCb);

        CheckBox caseCb = new CheckBox(activity);
        caseCb.setText("区分大小写");
        box.addView(caseCb);

        CheckBox includeDirCb = new CheckBox(activity);
        includeDirCb.setText("包含文件夹");
        includeDirCb.setChecked(true);
        box.addView(includeDirCb);

        new AlertDialog.Builder(activity)
                .setTitle("通配符 / 正则匹配选择")
                .setView(box)
                .setPositiveButton("匹配并选中", (d, w) -> {
                    String expr = exprInput.getText().toString().trim();
                    if (expr.isEmpty()) return;
                    try {
                        Pattern pat = ManagerAlgorithms.compileNamePattern(
                                expr, regexCb.isChecked(), caseCb.isChecked());
                        int count = 0;
                        for (ManagerStore.Node n : pane.visible) {
                            if (n.directory && !includeDirCb.isChecked()) continue;
                            if (n.name != null && pat.matcher(n.name).find()) {
                                pane.selected.add(n.location());
                                count++;
                            }
                        }
                        callback.onSelectionChanged();
                        Toast.makeText(activity, "匹配命中 " + count + " 项", Toast.LENGTH_SHORT).show();
                    } catch (Exception ex) {
                        Toast.makeText(activity, "表达式无效：" + ex.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 弹出深度异步递归文件搜索对话框（支持按文件名/正则/最小大小/文本内容检索） */
    public void showRecursiveSearchDialog(ManagerStore.Node startDir) {
        if (startDir == null) return;
        int dp12 = ToolUi.dp(activity, 12);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp12, dp12, dp12, 0);

        TextView scopeHint = new TextView(activity);
        ToolUi.text(scopeHint, muted, 12f);
        scopeHint.setSingleLine(true);
        scopeHint.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        scopeHint.setText("搜索范围：" + startDir.displayPath());
        box.addView(scopeHint);

        EditText nameInput = new EditText(activity);
        nameInput.setSingleLine(true);
        nameInput.setHint("文件名关键字 / 通配符（留空匹配全部，如 *.xml）");
        box.addView(nameInput);

        EditText contentInput = new EditText(activity);
        contentInput.setSingleLine(true);
        contentInput.setHint("文件内容包含文本（可选，仅检索 <= 1MB 文本文件）");
        box.addView(contentInput);

        EditText minKbInput = new EditText(activity);
        minKbInput.setSingleLine(true);
        minKbInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        minKbInput.setHint("最小文件体积 KB（可选，如 1024 表示 >= 1MB）");
        box.addView(minKbInput);

        CheckBox regexCb = new CheckBox(activity);
        regexCb.setText("文件名按正则表达式匹配");
        box.addView(regexCb);

        CheckBox caseCb = new CheckBox(activity);
        caseCb.setText("区分大小写");
        box.addView(caseCb);

        new AlertDialog.Builder(activity)
                .setTitle("递归搜索文件与内容")
                .setView(box)
                .setPositiveButton("开始搜索", (d, w) -> {
                    String nameExpr = nameInput.getText().toString().trim();
                    String contentExpr = contentInput.getText().toString().trim();
                    String minKbRaw = minKbInput.getText().toString().trim();
                    long minBytes = 0L;
                    if (!minKbRaw.isEmpty()) {
                        try {
                            minBytes = Math.max(0L, Long.parseLong(minKbRaw)) * 1024L;
                        } catch (NumberFormatException ignored) {}
                    }
                    if (nameExpr.isEmpty() && contentExpr.isEmpty() && minBytes <= 0) {
                        Toast.makeText(activity, "请至少填写文件名、内容关键字或最小体积中的一项", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Pattern namePat = null;
                    if (!nameExpr.isEmpty()) {
                        try {
                            String effective = regexCb.isChecked()
                                    ? nameExpr
                                    : (nameExpr.contains("*") || nameExpr.contains("?") ? nameExpr : "*" + nameExpr + "*");
                            namePat = ManagerAlgorithms.compileNamePattern(
                                    effective, regexCb.isChecked(), caseCb.isChecked());
                        } catch (Exception ex) {
                            Toast.makeText(activity, "文件名表达式无效：" + ex.getMessage(), Toast.LENGTH_LONG).show();
                            return;
                        }
                    }
                    runSearchResultsDialog(startDir, namePat, contentExpr, minBytes, caseCb.isChecked());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static final class SearchHit {
        final ManagerStore.Node parentDir;
        final ManagerStore.Node target;
        final String display;

        SearchHit(ManagerStore.Node parentDir, ManagerStore.Node target, String display) {
            this.parentDir = parentDir;
            this.target = target;
            this.display = display;
        }
    }

    private void runSearchResultsDialog(ManagerStore.Node startDir, Pattern namePat,
                                        String contentQuery, long minBytes, boolean caseSensitive) {
        int dp10 = ToolUi.dp(activity, 10);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp10, dp10, dp10, dp10);

        TextView progressView = new TextView(activity);
        ToolUi.text(progressView, muted, 12.5f);
        progressView.setText("正在递归扫描…");
        root.addView(progressView);

        List<SearchHit> hits = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1, labels);
        ListView listView = new ListView(activity);
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ToolUi.dp(activity, 380)));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        ExecutorService searchExec = Executors.newSingleThreadExecutor();

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("搜索结果（点击直接定位）")
                .setView(root)
                .setNegativeButton("停止 / 关闭", (d, w) -> cancelled.set(true))
                .create();
        dialog.setOnDismissListener(d -> {
            cancelled.set(true);
            searchExec.shutdownNow();
        });

        listView.setOnItemClickListener((av, v, pos, id) -> {
            if (pos >= 0 && pos < hits.size()) {
                SearchHit hit = hits.get(pos);
                cancelled.set(true);
                dialog.dismiss();
                callback.onLocateSearchResult(hit.parentDir, hit.target);
            }
        });
        dialog.show();

        final String contentNeedle = caseSensitive ? contentQuery : contentQuery.toLowerCase(Locale.ROOT);
        searchExec.execute(() -> {
            int[] scanned = {0};
            try {
                scanRecursive(startDir, namePat, contentNeedle, minBytes, caseSensitive, 0,
                        cancelled, scanned, hits, labels, adapter, progressView);
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        String tail = cancelled.get() ? "（已停止）"
                                : (hits.size() >= MAX_SEARCH_RESULTS ? "（已达 400 条展示上限）" : "（完成）");
                        progressView.setText("共扫描 " + scanned[0] + " 项，命中 " + hits.size() + " 项 " + tail);
                    }
                });
            } catch (Throwable ex) {
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        progressView.setText("搜索中断：" + ex.getMessage());
                    }
                });
            }
        });
    }

    private void scanRecursive(ManagerStore.Node dir, Pattern namePat, String contentNeedle,
                               long minBytes, boolean caseSensitive, int depth,
                               AtomicBoolean cancelled, int[] scanned,
                               List<SearchHit> hits, List<String> labels,
                               ArrayAdapter<String> adapter, TextView progressView) {
        if (cancelled.get() || depth > MAX_SEARCH_DEPTH || hits.size() >= MAX_SEARCH_RESULTS) return;
        List<ManagerStore.Node> children;
        try {
            children = store.list(dir);
        } catch (Exception ignored) {
            return;
        }
        for (ManagerStore.Node child : children) {
            if (cancelled.get() || hits.size() >= MAX_SEARCH_RESULTS) return;
            scanned[0]++;
            if ((scanned[0] & 63) == 0) {
                final int count = scanned[0];
                final int found = hits.size();
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        progressView.setText("已扫描 " + count + " 项 · 命中 " + found + " 项…");
                    }
                });
            }

            boolean nameOk = (namePat == null) || (child.name != null && namePat.matcher(child.name).find());
            boolean sizeOk = minBytes <= 0 || (!child.directory && child.size >= minBytes);
            boolean contentOk = contentNeedle.isEmpty();

            if (nameOk && sizeOk) {
                if (!contentOk) {
                    if (!child.directory && child.size > 0 && child.size <= MAX_CONTENT_SCAN_BYTES) {
                        contentOk = containsText(child, contentNeedle, caseSensitive);
                    }
                }
                if (contentOk) {
                    String prefix = child.directory ? "📁 " : "📄 ";
                    String meta = child.directory ? "文件夹" : ManagerAlgorithms.formatBytes(child.size);
                    String display = prefix + child.name + " (" + meta + ")\n" + dir.displayPath();
                    SearchHit hit = new SearchHit(dir, child, display);
                    activity.runOnUiThread(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            hits.add(hit);
                            labels.add(hit.display);
                            adapter.notifyDataSetChanged();
                        }
                    });
                }
            }

            if (child.directory && !child.symlink) {
                scanRecursive(child, namePat, contentNeedle, minBytes, caseSensitive, depth + 1,
                        cancelled, scanned, hits, labels, adapter, progressView);
            }
        }
    }

    private boolean containsText(ManagerStore.Node node, String needle, boolean caseSensitive) {
        try (InputStream in = store.input(node)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                // 快速跳过含大量零字节的二进制文件
                if (total == 0) {
                    int nul = 0;
                    for (int i = 0; i < Math.min(n, 512); i++) {
                        if (buf[i] == 0) nul++;
                    }
                    if (nul >= 4) return false;
                }
                out.write(buf, 0, n);
                total += n;
                if (total >= MAX_CONTENT_SCAN_BYTES) break;
            }
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            if (!caseSensitive) text = text.toLowerCase(Locale.ROOT);
            return text.contains(needle);
        } catch (IOException | RuntimeException ignored) {
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }
}
