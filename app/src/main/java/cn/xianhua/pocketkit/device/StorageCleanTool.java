package cn.xianhua.pocketkit.device;


import cn.xianhua.pocketkit.UiLifecycle;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import cn.xianhua.pocketkit.SafGrantRegistry;
import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.core.SizeFmt;

/** 共享存储与授权目录安全清理：支持按体积排序、逐项勾选预览、全选反选及二次确认后精准删除。 */
public final class StorageCleanTool {
    private static final int MAX_RENDER_ROWS = 200;

    private StorageCleanTool() {}

    public static boolean supports(String id) {
        return "074".equals(id) || "076".equals(id) || "078".equals(id) || "079".equals(id);
    }

    public static String limitation(String id) {
        return supports(id) ? "扫描授权存储并逐项勾选预览后确认删除；大文件与安装包默认不勾选以防误删。" : "";
    }

    public static void build(Ui ui, String id) {
        boolean defaultCheck = "078".equals(id) || "079".equals(id);
        ui.note("扫描手机中的安装包、大文件（≥50 MB）或空项；支持逐项勾选确认后再删除，系统受保护目录自动跳过。");
        if (!defaultCheck) {
            ui.note("安全保护：大文件与安装包默认全部不勾选，请核对路径与体积后手动勾选要清理的条目。");
        }
        TextView status = ui.note("尚未扫描");
        ScanSession session = new ScanSession();
        Preview preview = new Preview();
        final Uri[] selected = {null};
        final Uri[] ownedSelection = {null};
        for (android.content.UriPermission permission : ui.activity().getContentResolver().getPersistedUriPermissions()) {
            if (permission.isReadPermission() && DocumentsContract.isTreeUri(permission.getUri())) {
                selected[0] = permission.getUri();
                break;
            }
        }

        LinearLayout actionRow1 = new LinearLayout(ui.activity());
        actionRow1.setOrientation(LinearLayout.HORIZONTAL);
        Button scanPhoneBtn = smallButton(ui, "扫描全机存储", true);
        Button pickDirBtn = smallButton(ui, "选择文件夹", false);
        LinearLayout.LayoutParams halfLeft = new LinearLayout.LayoutParams(0, -2, 1);
        halfLeft.rightMargin = ui.dp(6);
        LinearLayout.LayoutParams halfRight = new LinearLayout.LayoutParams(0, -2, 1);
        actionRow1.addView(scanPhoneBtn, halfLeft);
        actionRow1.addView(pickDirBtn, halfRight);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.topMargin = ui.dp(6);
        ui.body().addView(actionRow1, rowLp);

        LinearLayout actionRow2 = new LinearLayout(ui.activity());
        actionRow2.setOrientation(LinearLayout.HORIZONTAL);
        Button scanPickedBtn = smallButton(ui, "重扫已选目录", false);
        Button stopBtn = smallButton(ui, "停止扫描", false);
        LinearLayout.LayoutParams halfLeft2 = new LinearLayout.LayoutParams(0, -2, 1);
        halfLeft2.rightMargin = ui.dp(6);
        LinearLayout.LayoutParams halfRight2 = new LinearLayout.LayoutParams(0, -2, 1);
        actionRow2.addView(scanPickedBtn, halfLeft2);
        actionRow2.addView(stopBtn, halfRight2);
        LinearLayout.LayoutParams rowLp2 = new LinearLayout.LayoutParams(-1, -2);
        rowLp2.topMargin = ui.dp(8);
        ui.body().addView(actionRow2, rowLp2);

        EditText filterInput = ui.field("按名称或路径筛选结果（留空显示全部）", "例如 Download 或 .apk");

        LinearLayout selectBar = new LinearLayout(ui.activity());
        selectBar.setOrientation(LinearLayout.HORIZONTAL);
        selectBar.setGravity(Gravity.CENTER_VERTICAL);
        Button btnAll = chipButton(ui, "全选当前");
        Button btnInvert = chipButton(ui, "反选当前");
        Button btnClear = chipButton(ui, "清空勾选");
        selectBar.addView(btnAll);
        selectBar.addView(btnInvert);
        selectBar.addView(btnClear);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, -2);
        barLp.topMargin = ui.dp(8);
        ui.body().addView(selectBar, barLp);

        TextView summaryView = ui.note("扫描完成后将在此列出可勾选项。");
        summaryView.setTextColor(ui.accent());

        LinearLayout listBox = new LinearLayout(ui.activity());
        listBox.setOrientation(LinearLayout.VERTICAL);
        ui.body().addView(listBox, new LinearLayout.LayoutParams(-1, -2));

        Runnable updateSummary = () -> {
            int checkedCount = preview.checkedIndices.size();
            long checkedBytes = 0;
            for (Integer idx : preview.checkedIndices) {
                if (idx >= 0 && idx < preview.items.size()) {
                    long sz = preview.items.get(idx).size;
                    if (sz > 0) checkedBytes += sz;
                }
            }
            if (preview.items.isEmpty()) {
                summaryView.setText("当前无扫描结果条目。");
            } else {
                summaryView.setText(String.format(Locale.CHINA,
                        "共扫出 %d 项 · 已勾选 %d 项（预计释放 %s）",
                        preview.items.size(), checkedCount, SizeFmt.bytes(checkedBytes)));
            }
        };

        Runnable renderList = () -> {
            listBox.removeAllViews();
            updateSummary.run();
            if (preview.items.isEmpty()) return;
            String q = filterInput.getText().toString().trim().toLowerCase(Locale.ROOT);
            int shown = 0;
            int matchedTotal = 0;
            int outline = Color.argb(55, 128, 145, 175);
            int surfaceColor = Color.luminance(ui.ink()) > 0.5f ? Color.parseColor("#1B293E") : Color.WHITE;
            for (int i = 0; i < preview.items.size(); i++) {
                CleanItem item = preview.items.get(i);
                if (!q.isEmpty() && !item.relativePath.toLowerCase(Locale.ROOT).contains(q)) continue;
                matchedTotal++;
                if (shown >= MAX_RENDER_ROWS) continue;
                final int itemIndex = i;
                LinearLayout row = new LinearLayout(ui.activity());
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(ui.dp(10), ui.dp(8), ui.dp(12), ui.dp(8));
                row.setBackground(ToolUi.fill(surfaceColor, ui.dp(12), outline, ui.dp(1)));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                rlp.topMargin = ui.dp(6);

                CheckBox cb = new CheckBox(ui.activity());
                cb.setContentDescription("选择清理项：" + item.relativePath + (item.directory ? "/" : ""));
                cb.setMinWidth(ui.dp(48));
                cb.setMinHeight(ui.dp(48));
                cb.setChecked(preview.checkedIndices.contains(itemIndex));
                cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (isChecked) preview.checkedIndices.add(itemIndex);
                    else preview.checkedIndices.remove(itemIndex);
                    updateSummary.run();
                });
                row.addView(cb, new LinearLayout.LayoutParams(-2, -2));

                LinearLayout info = new LinearLayout(ui.activity());
                info.setOrientation(LinearLayout.VERTICAL);
                info.setPadding(ui.dp(6), 0, 0, 0);

                TextView pathTv = new TextView(ui.activity());
                pathTv.setText(item.relativePath + (item.directory ? "/" : ""));
                ToolUi.text(pathTv, ui.ink(), 14);
                info.addView(pathTv);

                TextView metaTv = new TextView(ui.activity());
                String meta = item.directory ? "空文件夹" : SizeFmt.bytes(Math.max(0, item.size));
                if (item.lastModified > 0) {
                    meta += " · " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(item.lastModified));
                }
                metaTv.setText(meta);
                ToolUi.text(metaTv, ui.muted(), 12);
                info.addView(metaTv);

                row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
                row.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));
                listBox.addView(row, rlp);
                shown++;
            }
            if (matchedTotal > MAX_RENDER_ROWS) {
                TextView capNote = new TextView(ui.activity());
                capNote.setText("匹配共 " + matchedTotal + " 项，为保证流畅仅展示前 " + MAX_RENDER_ROWS + " 项，可用上方筛选框精确过滤。");
                ToolUi.text(capNote, ui.muted(), 12);
                capNote.setPadding(0, ui.dp(6), 0, ui.dp(6));
                listBox.addView(capNote);
            }
        };

        filterInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { renderList.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });

        btnAll.setOnClickListener(v -> {
            String q = filterInput.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (int i = 0; i < preview.items.size(); i++) {
                if (q.isEmpty() || preview.items.get(i).relativePath.toLowerCase(Locale.ROOT).contains(q)) {
                    preview.checkedIndices.add(i);
                }
            }
            renderList.run();
        });
        btnInvert.setOnClickListener(v -> {
            String q = filterInput.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (int i = 0; i < preview.items.size(); i++) {
                if (q.isEmpty() || preview.items.get(i).relativePath.toLowerCase(Locale.ROOT).contains(q)) {
                    if (!preview.checkedIndices.add(i)) preview.checkedIndices.remove(i);
                }
            }
            renderList.run();
        });
        btnClear.setOnClickListener(v -> {
            preview.checkedIndices.clear();
            renderList.run();
        });

        Runnable cancel = () -> {
            session.cancel();
            preview.clear();
            listBox.removeAllViews();
            updateSummary.run();
        };
        ui.onStopAction(cancel);
        ui.addCleanup(() -> {
            cancel.run();
            SafGrantRegistry.clearToolSlot(SafGrantRegistry.SLOT_STORAGE_CLEAN);
        });

        scanPhoneBtn.setOnClickListener(v -> ensureDirectPermission(ui, () -> {
            ScanSession.Token token = session.start();
            preview.clear();
            listBox.removeAllViews();
            status.setText("正在扫描手机存储…");
            ui.background(() -> {
                StorageScanner.Result result = StorageScanner.scan(ui.activity(), entry -> matches(id, entry), token::isCancelled);
                UiLifecycle.runIfAlive(ui.activity(), () -> {
                    if (!session.isCurrent(token) || result.cancelled) return;
                    if (result.error != null) { ui.fail(new IllegalStateException(result.error)); return; }
                    preview.populateDirect(result, token, defaultCheck);
                    status.setText("扫描完成：找到 " + result.entries.size() + " 项"
                            + (result.skipped > 0 ? "（跳过受保护目录 " + result.skipped + " 个）" : ""));
                    renderList.run();
                    ui.show(renderSummaryReport(preview));
                });
            });
        }));

        pickDirBtn.setOnClickListener(v -> {
            cancel.run();
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            ui.requestActivityResult(pick, (code, data) -> {
                if (code != android.app.Activity.RESULT_OK || data == null || data.getData() == null) return;
                Uri next = data.getData();
                Uri previousOwned = ownedSelection[0];
                ownedSelection[0] = next;
                selected[0] = next;
                SafGrantRegistry.setToolSlot(SafGrantRegistry.SLOT_STORAGE_CLEAN, next);
                if (previousOwned != null && !previousOwned.equals(next)) {
                    SafGrantRegistry.releaseOrDefer(ui.activity(), previousOwned);
                }
                scanFolder(ui, id, selected[0], session, preview, status, defaultCheck, renderList);
            });
        });

        scanPickedBtn.setOnClickListener(v -> {
            if (selected[0] == null) { ui.show("请先点击「选择文件夹」授权目录。"); return; }
            scanFolder(ui, id, selected[0], session, preview, status, defaultCheck, renderList);
        });

        stopBtn.setOnClickListener(v -> {
            cancel.run();
            status.setText("扫描已停止");
            ui.show("扫描已停止，如需清理请重新扫描。");
        });

        ui.button("删除已勾选条目", () -> {
            if (!session.isCurrent(preview.token)) {
                ui.show("请先完成扫描，并勾选需要删除的条目。");
                return;
            }
            if (preview.checkedIndices.isEmpty()) {
                ui.show("当前未勾选任何条目，请在上方列表中勾选确认要删除的文件后再试。");
                return;
            }
            confirmDelete(ui, id, session, preview, status, renderList);
        });
    }

    private static Button smallButton(Ui ui, String label, boolean primary) {
        Button b = new Button(ui.activity());
        b.setText(label);
        b.setAllCaps(false);
        int surfaceColor = Color.luminance(ui.ink()) > 0.5f ? Color.parseColor("#1B293E") : Color.WHITE;
        int outline = Color.argb(65, 128, 145, 175);
        ToolUi.text(b, primary ? surfaceColor : ui.accent(), 14);
        b.setMinHeight(ui.dp(48));
        b.setBackground(ToolUi.ripple(ui.activity(), primary ? ui.accent() : surfaceColor, ui.dp(14),
                primary ? Color.TRANSPARENT : outline, primary ? 0 : ui.dp(1)));
        return b;
    }

    private static Button chipButton(Ui ui, String label) {
        Button b = new Button(ui.activity());
        b.setText(label);
        b.setAllCaps(false);
        int surfaceColor = Color.luminance(ui.ink()) > 0.5f ? Color.parseColor("#1B293E") : Color.WHITE;
        int outline = Color.argb(65, 128, 145, 175);
        ToolUi.text(b, ui.accent(), 13);
        b.setMinHeight(ui.dp(48));
        b.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        b.setBackground(ToolUi.ripple(ui.activity(), surfaceColor, ui.dp(12), outline, ui.dp(1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, ui.dp(48));
        lp.rightMargin = ui.dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private static void scanFolder(Ui ui, String id, Uri tree, ScanSession session, Preview preview,
                                   TextView status, boolean defaultCheck, Runnable renderList) {
        ScanSession.Token token = session.start();
        preview.clear();
        renderList.run();
        status.setText("正在扫描所选文件夹…");
        final long leaseId = SafGrantRegistry.acquireLease(tree);
        final android.content.Context appContext = ui.activity().getApplicationContext();
        ui.background(() -> {
            SafScanner.Result result;
            try {
                result = SafScanner.scan(ui.activity(), tree, entry -> matches(id, entry), token::isCancelled);
            } finally {
                SafGrantRegistry.releaseLease(leaseId, appContext);
            }
            UiLifecycle.runIfAlive(ui.activity(), () -> {
                if (!session.isCurrent(token)) return;
                if (result.error != null) { ui.fail(new IllegalStateException(result.error)); return; }
                preview.populateSaf(result, tree, token, defaultCheck);
                status.setText("文件夹扫描完成：找到 " + result.entries.size() + " 项"
                        + (result.truncated ? "（部分深层子目录未完全遍历）" : ""));
                renderList.run();
                ui.show(renderSummaryReport(preview));
            });
        });
    }

    private static void ensureDirectPermission(Ui ui, Runnable action) {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) { action.run(); return; }
            ui.note("扫描全机存储需要在系统设置开启「所有文件访问权限」（也可直接点「选择文件夹」按目录授权）。");
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + ui.activity().getPackageName()));
                ui.requestActivityResult(intent, (code, data) -> {
                    if (Environment.isExternalStorageManager()) action.run();
                    else ui.show("未开启所有文件访问权限；你仍可点击「选择文件夹」扫描指定目录。");
                });
            } catch (android.content.ActivityNotFoundException ex) {
                ui.show("系统未提供该授权页，请使用「选择文件夹」扫描。");
            }
        } else {
            ui.ensurePermission("android.permission.READ_EXTERNAL_STORAGE", "扫描手机文件需要读取存储权限。", () ->
                ui.ensurePermission("android.permission.WRITE_EXTERNAL_STORAGE", "删除已确认文件需要写入存储权限。", action));
        }
    }

    static boolean matches(String id, StorageScanner.Entry e) {
        if ("074".equals(id)) return !e.directory && FileRules.isApk(e.file);
        if ("076".equals(id)) return !e.directory && FileRules.isBigFile(e.size, FileRules.BIG_FILE_BYTES);
        if ("078".equals(id)) return e.directory && FileRules.isEmptyDir(e.childCount);
        return "079".equals(id) && !e.directory && FileRules.isEmptyFile(e.size);
    }

    static boolean matches(String id, SafScanner.Entry e) {
        if ("074".equals(id)) return !e.directory && FileRules.isApk(e.name);
        if ("076".equals(id)) return !e.directory && FileRules.isBigFile(e.size, FileRules.BIG_FILE_BYTES);
        if ("078".equals(id)) return e.directory && FileRules.isEmptyDir(e.childCount);
        return "079".equals(id) && !e.directory && FileRules.isEmptyFile(e.size);
    }

    private static String renderSummaryReport(Preview preview) {
        long totalBytes = 0;
        for (CleanItem item : preview.items) {
            if (item.size > 0) totalBytes += item.size;
        }
        return "扫描汇总：共发现 " + preview.items.size() + " 项，总体积 " + SizeFmt.bytes(totalBytes)
                + "。\n请在上方列表中核对勾选后点击「删除已勾选条目」。";
    }

    private static void confirmDelete(Ui ui, String id, ScanSession session, Preview preview,
                                      TextView status, Runnable renderList) {
        List<CleanItem> targets = new ArrayList<>();
        long releaseBytes = 0;
        List<Integer> sortedIdx = new ArrayList<>(preview.checkedIndices);
        Collections.sort(sortedIdx);
        for (Integer idx : sortedIdx) {
            if (idx >= 0 && idx < preview.items.size()) {
                CleanItem it = preview.items.get(idx);
                targets.add(it);
                if (it.size > 0) releaseBytes += it.size;
            }
        }
        if (targets.isEmpty()) {
            ui.show("没有勾选需要删除的条目。");
            return;
        }
        StringBuilder msg = new StringBuilder();
        msg.append("即将永久删除已勾选的 ").append(targets.size()).append(" 项（预计释放 ")
                .append(SizeFmt.bytes(releaseBytes)).append("），删除后无法恢复：\n\n");
        int previewLines = Math.min(5, targets.size());
        for (int i = 0; i < previewLines; i++) {
            CleanItem it = targets.get(i);
            msg.append("• ").append(it.relativePath)
                    .append(it.directory ? "/" : " (" + SizeFmt.bytes(Math.max(0, it.size)) + ")")
                    .append('\n');
        }
        if (targets.size() > previewLines) {
            msg.append("…等共 ").append(targets.size()).append(" 项");
        }

        Uri tree = preview.tree;
        ScanSession.Token token = preview.token;
        new AlertDialog.Builder(ui.activity())
                .setTitle("确认永久删除这 " + targets.size() + " 项？")
                .setMessage(msg.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", (dialog, which) -> {
                    if (!session.isCurrent(token)) {
                        ui.show("扫描结果已过期，请重新扫描后再操作。");
                        return;
                    }
                    preview.clear();
                    renderList.run();
                    ui.background(() -> {
                        int deleted = 0, attempted = 0;
                        long freed = 0;
                        StringBuilder failures = new StringBuilder();
                        for (int i = 0; i < targets.size() && session.isCurrent(token); i++) {
                            CleanItem it = targets.get(i);
                            String error = it.directEntry != null
                                    ? StorageScanner.delete(it.directEntry, id)
                                    : SafScanner.delete(ui.activity(), tree, it.safEntry, id);
                            attempted++;
                            if (error == null) {
                                deleted++;
                                if (it.size > 0) freed += it.size;
                            } else if (failures.length() < 500) {
                                failures.append('\n').append(error);
                            }
                        }
                        final int done = deleted;
                        final int failed = attempted - deleted;
                        final long freedTotal = freed;
                        UiLifecycle.runIfAlive(ui.activity(), () -> {
                            if (!session.isCurrent(token)) return;
                            session.cancel();
                            status.setText("清理完成：已删除 " + done + " 项");
                            ui.show("已删除 " + done + " 项（释放 " + SizeFmt.bytes(freedTotal) + "），未删除 "
                                    + failed + " 项。" + failures);
                        });
                    });
                }).show();
    }

    private static final class CleanItem {
        final String relativePath;
        final boolean directory;
        final long size;
        final long lastModified;
        final StorageScanner.Entry directEntry;
        final SafScanner.Entry safEntry;

        CleanItem(StorageScanner.Entry e) {
            this.relativePath = e.relativePath;
            this.directory = e.directory;
            this.size = e.size;
            this.lastModified = e.file == null ? 0L : e.file.lastModified();
            this.directEntry = e;
            this.safEntry = null;
        }

        CleanItem(SafScanner.Entry e) {
            this.relativePath = e.relativePath;
            this.directory = e.directory;
            this.size = e.size;
            this.lastModified = 0L;
            this.directEntry = null;
            this.safEntry = e;
        }
    }

    private static final class Preview {
        final List<CleanItem> items = new ArrayList<>();
        final Set<Integer> checkedIndices = new HashSet<>();
        Uri tree;
        ScanSession.Token token;

        void populateDirect(StorageScanner.Result result, ScanSession.Token tok, boolean checkAll) {
            clear();
            this.token = tok;
            for (StorageScanner.Entry e : result.entries) items.add(new CleanItem(e));
            sortAndInitChecks(checkAll);
        }

        void populateSaf(SafScanner.Result result, Uri treeUri, ScanSession.Token tok, boolean checkAll) {
            clear();
            this.tree = treeUri;
            this.token = tok;
            for (SafScanner.Entry e : result.entries) items.add(new CleanItem(e));
            sortAndInitChecks(checkAll);
        }

        private void sortAndInitChecks(boolean checkAll) {
            items.sort((a, b) -> {
                int cmp = Long.compare(b.size, a.size);
                return cmp != 0 ? cmp : a.relativePath.compareToIgnoreCase(b.relativePath);
            });
            if (checkAll) {
                for (int i = 0; i < items.size(); i++) checkedIndices.add(i);
            }
        }

        void clear() {
            items.clear();
            checkedIndices.clear();
            tree = null;
            token = null;
        }
    }
}
