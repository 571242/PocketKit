package cn.xianhua.pocketkit.mtkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.xianhua.pocketkit.ToolUi;

/**
 * MT 风格增强型十六进制查看 / 编辑器。
 * 支持按需随机分页（上一页/下一页/首页/末页）、十进制/0x十六进制/百分比偏移跳转、
 * 后台流式 Hex 与多编码字符串搜索、选中字节多进制实时数值检查器、内置 0-9 A-F 快捷键盘、
 * 撤销重做以及安全原位补丁写回（可选 .bak 备份）或另存导出。
 */
public final class MtHexEditor {
    private static final int PAGE_SIZE = 4096; // 每页 256 行 × 16 字节，滑动丝滑零卡顿
    private static final long MAX_SAVE_AS_BYTES = 16L * 1024 * 1024;
    private static final String[] HEX_KEYS = {
            "0", "1", "2", "3", "4", "5", "6", "7",
            "8", "9", "A", "B", "C", "D", "E", "F"
    };

    private MtHexEditor() {}

    public static void open(Activity host, MtSource source,
                            MtKit.OnSavedListener onSaved, MtKit.SaveAsHandler saveAs) {
        if (!MtTheme.alive(host) || source == null) return;
        MtTheme theme = MtTheme.of(host);
        ExecutorService loader = Executors.newSingleThreadExecutor();
        loader.execute(() -> {
            try {
                HexBuffer buffer = HexBuffer.open(host, source);
                byte[] firstPage = buffer.readSlice(0L, PAGE_SIZE);
                host.runOnUiThread(() -> {
                    if (!MtTheme.alive(host)) {
                        buffer.close();
                        return;
                    }
                    new Session(host, theme, source, buffer, firstPage, onSaved, saveAs).show();
                });
            } catch (Throwable ex) {
                host.runOnUiThread(() -> MtTheme.showError(host, "无法打开十六进制编辑器", ex));
            } finally {
                loader.shutdown();
            }
        });
    }

    private static final class Session {
        private final Activity host;
        private final MtTheme theme;
        private final MtSource source;
        private final HexBuffer buffer;
        private final MtKit.OnSavedListener onSaved;
        private final MtKit.SaveAsHandler saveAs;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final AtomicBoolean searchCancel = new AtomicBoolean(false);

        private Dialog dialog;
        private MtTheme.TopBar topBar;
        private ScrollView gridScroll;
        private HexGridView gridView;
        private TextView pageInfo;
        private TextView inspectorText;
        private LinearLayout keypadPanel;
        private Button editModeBtn;
        private Button undoBtn;
        private Button redoBtn;
        private Button saveBtn;

        private long pageOffset = 0L;
        private long selectedOffset = 0L;
        private boolean editMode = false;
        private boolean waitingLowNibble = false;
        private int pendingHighNibble = 0;
        private byte[] lastSearchPattern = null;
        private long lastSearchOffset = -1L;

        Session(Activity host, MtTheme theme, MtSource source, HexBuffer buffer, byte[] firstPage,
                MtKit.OnSavedListener onSaved, MtKit.SaveAsHandler saveAs) {
            this.host = host;
            this.theme = theme;
            this.source = source;
            this.buffer = buffer;
            this.onSaved = onSaved;
            this.saveAs = saveAs;
            if (buffer.length() == 0) {
                selectedOffset = -1L;
            }
            buildUi(firstPage);
        }

        void show() {
            dialog.show();
        }

        private void buildUi(byte[] firstPage) {
            LinearLayout root = new LinearLayout(host);
            root.setOrientation(LinearLayout.VERTICAL);

            // 1. 顶部栏
            topBar = theme.buildTopBar(host, source.name(),
                    "HEX · " + MtTheme.formatSize(buffer.length()) + (buffer.writable() ? " · 可编辑" : " · 只读"),
                    this::attemptClose);
            saveBtn = theme.actionButton(host, buffer.writable() ? "保存" : "另存", true, this::handleSaveOrExport);
            topBar.actions.addView(saveBtn);
            root.addView(topBar.container);
            root.addView(theme.divider(host));

            // 2. 快捷操作条（翻页、跳转、搜索、撤销/重做、编辑开关）
            HorizontalScrollView toolbarScroll = new HorizontalScrollView(host);
            toolbarScroll.setHorizontalScrollBarEnabled(false);
            toolbarScroll.setBackgroundColor(theme.surface);
            LinearLayout toolbar = new LinearLayout(host);
            toolbar.setOrientation(LinearLayout.HORIZONTAL);
            toolbar.setGravity(Gravity.CENTER_VERTICAL);
            int p = MtTheme.dp(host, 6);
            toolbar.setPadding(p, MtTheme.dp(host, 4), p, MtTheme.dp(host, 4));

            addToolbarChip(toolbar, "首页", () -> jumpToPage(0L));
            addToolbarChip(toolbar, "上一页", () -> jumpToPage(Math.max(0L, pageOffset - PAGE_SIZE)));
            addToolbarChip(toolbar, "下一页", () -> {
                long next = pageOffset + PAGE_SIZE;
                if (next < buffer.length()) jumpToPage(next);
            });
            addToolbarChip(toolbar, "跳转", this::showGotoDialog);
            addToolbarChip(toolbar, "搜索", this::showSearchDialog);
            addToolbarChip(toolbar, "下一个", this::searchNext);
            undoBtn = addToolbarChip(toolbar, "撤销", this::doUndo);
            redoBtn = addToolbarChip(toolbar, "重做", this::doRedo);
            editModeBtn = addToolbarChip(toolbar, "改字节", this::toggleEditMode);
            if (!buffer.writable() && saveAs == null) {
                editModeBtn.setEnabled(false);
                editModeBtn.setAlpha(0.45f);
            }
            toolbarScroll.addView(toolbar);
            root.addView(toolbarScroll);
            root.addView(theme.divider(host));

            // 3. 页码状态栏
            pageInfo = new TextView(host);
            ToolUi.text(pageInfo, theme.muted, 11.5f);
            pageInfo.setTypeface(Typeface.MONOSPACE);
            pageInfo.setBackgroundColor(theme.surfaceAlt);
            pageInfo.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 4), MtTheme.dp(host, 10), MtTheme.dp(host, 4));
            root.addView(pageInfo);

            // 4. 中央十六进制三栏网格
            gridScroll = new ScrollView(host);
            gridView = new HexGridView(host, theme);
            gridView.bindPage(buffer, 0L, firstPage);
            gridView.setSelectedOffset(selectedOffset, false);
            gridView.setOnByteSelectedListener(offset -> {
                selectedOffset = offset;
                waitingLowNibble = false;
                gridView.setSelectedOffset(offset, false);
                updateInspector();
            });
            gridScroll.addView(gridView, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(gridScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            // 5. 底部数据检查器（Int8/16/32 LE/BE, Float, Bin, UTF-8）
            root.addView(theme.divider(host));
            inspectorText = new TextView(host);
            ToolUi.text(inspectorText, theme.ink, 11.5f);
            inspectorText.setTypeface(Typeface.MONOSPACE);
            inspectorText.setBackgroundColor(theme.surface);
            inspectorText.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 6), MtTheme.dp(host, 10), MtTheme.dp(host, 6));
            inspectorText.setOnClickListener(v -> {
                if (selectedOffset >= 0) {
                    MtTheme.copyText(host, "字节检查信息", inspectorText.getText().toString());
                }
            });
            root.addView(inspectorText);

            // 6. 内置 0-9 A-F 快捷十六进制编辑键盘（默认收起，点击「改字节」展开）
            keypadPanel = buildHexKeypad();
            keypadPanel.setVisibility(View.GONE);
            root.addView(keypadPanel);

            dialog = theme.createFullscreenDialog(host, root, this::release);
            dialog.setOnKeyListener((d, keyCode, event) -> {
                if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    attemptClose();
                    return true;
                }
                return false;
            });

            refreshHeaderAndButtons();
            updateInspector();
        }

        private Button addToolbarChip(LinearLayout bar, String label, Runnable action) {
            Button btn = theme.chipButton(host, label, action);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = MtTheme.dp(host, 6);
            bar.addView(btn, lp);
            return btn;
        }

        private LinearLayout buildHexKeypad() {
            LinearLayout panel = new LinearLayout(host);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setBackgroundColor(theme.surfaceAlt);
            int pad = MtTheme.dp(host, 6);
            panel.setPadding(pad, pad, pad, pad);

            for (int row = 0; row < 2; row++) {
                LinearLayout line = new LinearLayout(host);
                line.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (row > 0) rowLp.topMargin = MtTheme.dp(host, 4);
                for (int col = 0; col < 8; col++) {
                    String hex = HEX_KEYS[row * 8 + col];
                    int nibble = row * 8 + col;
                    Button key = theme.chipButton(host, hex, () -> onHexNibblePressed(nibble));
                    key.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, MtTheme.dp(host, 38), 1f);
                    if (col > 0) lp.leftMargin = MtTheme.dp(host, 4);
                    line.addView(key, lp);
                }
                panel.addView(line, rowLp);
            }

            LinearLayout navRow = new LinearLayout(host);
            navRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            navLp.topMargin = MtTheme.dp(host, 4);

            Button prev = theme.chipButton(host, "◀ 前一字节", () -> moveSelection(-1));
            Button next = theme.chipButton(host, "后一字节 ▶", () -> moveSelection(1));
            Button asciiBtn = theme.chipButton(host, "填 ASCII 字符", this::showAsciiInput);
            Button hideBtn = theme.chipButton(host, "收起键盘", this::toggleEditMode);

            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(0, MtTheme.dp(host, 36), 1f);
            itemLp.rightMargin = MtTheme.dp(host, 4);
            navRow.addView(prev, itemLp);
            navRow.addView(next, new LinearLayout.LayoutParams(itemLp));
            navRow.addView(asciiBtn, new LinearLayout.LayoutParams(itemLp));
            navRow.addView(hideBtn, new LinearLayout.LayoutParams(0, MtTheme.dp(host, 36), 1f));
            panel.addView(navRow, navLp);
            return panel;
        }

        private void toggleEditMode() {
            editMode = !editMode;
            waitingLowNibble = false;
            keypadPanel.setVisibility(editMode ? View.VISIBLE : View.GONE);
            editModeBtn.setText(editMode ? "退出编辑" : "改字节");
            gridView.setSelectedOffset(selectedOffset, false);
        }

        private void onHexNibblePressed(int nibble) {
            if (selectedOffset < 0 || selectedOffset >= buffer.length()) return;
            try {
                if (!waitingLowNibble) {
                    int current = buffer.readByte(selectedOffset);
                    if (current < 0) return;
                    pendingHighNibble = (nibble & 0x0F) << 4;
                    int patched = pendingHighNibble | (current & 0x0F);
                    buffer.setByte(selectedOffset, (byte) patched);
                    waitingLowNibble = true;
                    reloadCurrentPage(false);
                    gridView.setSelectedOffset(selectedOffset, true);
                } else {
                    int patched = pendingHighNibble | (nibble & 0x0F);
                    buffer.setByte(selectedOffset, (byte) patched);
                    waitingLowNibble = false;
                    if (selectedOffset + 1 < buffer.length()) {
                        moveSelection(1);
                    } else {
                        reloadCurrentPage(false);
                        gridView.setSelectedOffset(selectedOffset, false);
                    }
                }
                refreshHeaderAndButtons();
                updateInspector();
            } catch (IOException ex) {
                MtTheme.showError(host, "修改字节失败", ex);
            }
        }

        private void showAsciiInput() {
            if (selectedOffset < 0 || selectedOffset >= buffer.length()) return;
            EditText input = new EditText(host);
            input.setHint("输入 ASCII 文本，从当前偏移连续覆盖写入");
            new AlertDialog.Builder(host)
                    .setTitle("从偏移 0x" + Long.toHexString(selectedOffset).toUpperCase(Locale.ROOT) + " 覆写文本")
                    .setView(input)
                    .setPositiveButton("写入", (d, w) -> {
                        String text = input.getText().toString();
                        if (text.isEmpty()) return;
                        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                        try {
                            long off = selectedOffset;
                            for (byte b : bytes) {
                                if (off >= buffer.length()) break;
                                buffer.setByte(off++, b);
                            }
                            selectedOffset = Math.min(buffer.length() - 1, off);
                            waitingLowNibble = false;
                            jumpToOffset(selectedOffset);
                            refreshHeaderAndButtons();
                        } catch (IOException ex) {
                            MtTheme.showError(host, "写入失败", ex);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        }

        private void moveSelection(int delta) {
            if (buffer.length() <= 0) return;
            long next = Math.max(0L, Math.min(buffer.length() - 1, selectedOffset + delta));
            selectedOffset = next;
            waitingLowNibble = false;
            if (next < pageOffset || next >= pageOffset + PAGE_SIZE) {
                long newPage = (next / PAGE_SIZE) * PAGE_SIZE;
                jumpToPage(newPage);
            } else {
                reloadCurrentPage(false);
                gridView.setSelectedOffset(selectedOffset, false);
            }
            updateInspector();
        }

        private void doUndo() {
            long off = buffer.undo();
            if (off >= 0) {
                selectedOffset = off;
                waitingLowNibble = false;
                jumpToOffset(off);
                refreshHeaderAndButtons();
            }
        }

        private void doRedo() {
            try {
                long off = buffer.redo();
                if (off >= 0) {
                    selectedOffset = off;
                    waitingLowNibble = false;
                    jumpToOffset(off);
                    refreshHeaderAndButtons();
                }
            } catch (IOException ex) {
                MtTheme.showError(host, "重做失败", ex);
            }
        }

        private void jumpToPage(long alignedOffset) {
            long total = buffer.length();
            if (total <= 0) {
                pageOffset = 0L;
                reloadCurrentPage(true);
                return;
            }
            long clamped = Math.max(0L, Math.min(alignedOffset, Math.max(0L, total - 1)));
            pageOffset = (clamped / HexGridView.BYTES_PER_ROW) * HexGridView.BYTES_PER_ROW;
            if (selectedOffset < pageOffset || selectedOffset >= pageOffset + PAGE_SIZE) {
                selectedOffset = pageOffset;
                waitingLowNibble = false;
            }
            reloadCurrentPage(true);
            refreshHeaderAndButtons();
            updateInspector();
        }

        private void jumpToOffset(long targetOffset) {
            if (buffer.length() <= 0) return;
            long clamped = Math.max(0L, Math.min(targetOffset, buffer.length() - 1));
            selectedOffset = clamped;
            waitingLowNibble = false;
            long targetPage = (clamped / PAGE_SIZE) * PAGE_SIZE;
            pageOffset = targetPage;
            reloadCurrentPage(false);
            gridView.setSelectedOffset(selectedOffset, false);
            gridScroll.post(() -> gridScroll.smoothScrollTo(0, Math.max(0, gridView.getRowTopForOffset(selectedOffset) - MtTheme.dp(host, 40))));
            refreshHeaderAndButtons();
            updateInspector();
        }

        private void reloadCurrentPage(boolean scrollTop) {
            try {
                byte[] slice = buffer.readSlice(pageOffset, PAGE_SIZE);
                gridView.bindPage(buffer, pageOffset, slice);
                gridView.setSelectedOffset(selectedOffset, waitingLowNibble);
                if (scrollTop) {
                    gridScroll.post(() -> gridScroll.scrollTo(0, 0));
                }
            } catch (IOException ex) {
                MtTheme.showError(host, "读取页面失败", ex);
            }
        }

        private void showGotoDialog() {
            EditText input = new EditText(host);
            input.setSingleLine(true);
            input.setHint("支持 0x1A00（十六进制）、4096（十进制）或 50%（百分比）");
            new AlertDialog.Builder(host)
                    .setTitle("跳转到指定偏移")
                    .setView(input)
                    .setPositiveButton("跳转", (d, w) -> {
                        String raw = input.getText().toString().trim();
                        if (raw.isEmpty()) return;
                        try {
                            long offset;
                            if (raw.endsWith("%")) {
                                double pct = Double.parseDouble(raw.substring(0, raw.length() - 1).trim());
                                pct = Math.max(0.0, Math.min(100.0, pct));
                                offset = (long) ((buffer.length() - 1) * (pct / 100.0));
                            } else if (raw.startsWith("0x") || raw.startsWith("0X")) {
                                offset = Long.parseLong(raw.substring(2), 16);
                            } else if (raw.matches(".*[A-Fa-f].*")) {
                                offset = Long.parseLong(raw, 16);
                            } else {
                                offset = Long.parseLong(raw, 10);
                            }
                            jumpToOffset(offset);
                        } catch (Exception ex) {
                            Toast.makeText(host, "偏移格式无效，请输入十进制、0x十六进制或百分比", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        }

        private void showSearchDialog() {
            LinearLayout box = new LinearLayout(host);
            box.setOrientation(LinearLayout.VERTICAL);
            int p = MtTheme.dp(host, 14);
            box.setPadding(p, p, p, 0);

            RadioGroup group = new RadioGroup(host);
            group.setOrientation(RadioGroup.HORIZONTAL);
            RadioButton rbHex = new RadioButton(host);
            rbHex.setText("Hex 字节");
            RadioButton rbUtf8 = new RadioButton(host);
            rbUtf8.setText("UTF-8 文本");
            RadioButton rbUtf16 = new RadioButton(host);
            rbUtf16.setText("UTF-16LE");
            group.addView(rbHex);
            group.addView(rbUtf8);
            group.addView(rbUtf16);
            rbHex.setChecked(true);
            box.addView(group);

            EditText input = new EditText(host);
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setHint("例：50 4B 03 04 或 AndroidManifest");
            box.addView(input);

            new AlertDialog.Builder(host)
                    .setTitle("搜索字节序列 / 字符串")
                    .setView(box)
                    .setPositiveButton("从当前偏移查找", (d, w) -> {
                        String raw = input.getText().toString();
                        byte[] pattern;
                        if (rbHex.isChecked()) {
                            pattern = HexBuffer.parseHexQuery(raw);
                            if (pattern == null) {
                                Toast.makeText(host, "Hex 格式无效（需偶数位十六进制字符，如 50 4B 03 04）", Toast.LENGTH_SHORT).show();
                                return;
                            }
                        } else if (rbUtf16.isChecked()) {
                            pattern = HexBuffer.parseTextQuery(raw, StandardCharsets.UTF_16LE);
                        } else {
                            pattern = HexBuffer.parseTextQuery(raw, StandardCharsets.UTF_8);
                        }
                        if (pattern == null || pattern.length == 0) {
                            Toast.makeText(host, "请输入要搜索的内容", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        lastSearchPattern = pattern;
                        lastSearchOffset = Math.max(0L, selectedOffset);
                        runSearch(pattern, lastSearchOffset);
                    })
                    .setNegativeButton("取消", null)
                    .show();
        }

        private void searchNext() {
            if (lastSearchPattern == null || lastSearchPattern.length == 0) {
                showSearchDialog();
                return;
            }
            long nextStart = Math.max(0L, (lastSearchOffset >= 0 ? lastSearchOffset + 1 : selectedOffset + 1));
            if (nextStart >= buffer.length()) nextStart = 0L;
            runSearch(lastSearchPattern, nextStart);
        }

        private void runSearch(byte[] pattern, long fromOffset) {
            searchCancel.set(false);
            Toast.makeText(host, "正在后台流式检索…", Toast.LENGTH_SHORT).show();
            worker.execute(() -> {
                try {
                    long hit = buffer.searchForward(pattern, fromOffset, searchCancel);
                    if (hit < 0 && fromOffset > 0 && !searchCancel.get()) {
                        hit = buffer.searchForward(pattern, 0L, searchCancel);
                    }
                    final long found = hit;
                    host.runOnUiThread(() -> {
                        if (!MtTheme.alive(host)) return;
                        if (found >= 0) {
                            lastSearchOffset = found;
                            gridView.setSearchHighlight(found, pattern.length);
                            jumpToOffset(found);
                            Toast.makeText(host, String.format(Locale.ROOT,
                                    "命中偏移 0x%08X (%d)", found, found), Toast.LENGTH_SHORT).show();
                        } else {
                            gridView.setSearchHighlight(-1L, 0);
                            Toast.makeText(host, "未找到匹配字节序列", Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (Throwable ex) {
                    host.runOnUiThread(() -> MtTheme.showError(host, "检索失败", ex));
                }
            });
        }

        private void handleSaveOrExport() {
            if (buffer.writable()) {
                if (!buffer.isDirty()) {
                    Toast.makeText(host, "当前没有未保存的字节修改", Toast.LENGTH_SHORT).show();
                    return;
                }
                CheckBox bakCheck = new CheckBox(host);
                bakCheck.setText("保存前自动创建 .bak 原始备份");
                bakCheck.setChecked(true);
                LinearLayout box = new LinearLayout(host);
                box.setPadding(MtTheme.dp(host, 18), MtTheme.dp(host, 8), MtTheme.dp(host, 18), 0);
                box.addView(bakCheck);

                new AlertDialog.Builder(host)
                        .setTitle("确认写入十六进制补丁")
                        .setMessage("即将写入 " + buffer.dirtyCount() + " 处字节修改到：\n" + source.displayPath())
                        .setView(box)
                        .setPositiveButton("确认写回", (d, w) -> {
                            boolean backup = bakCheck.isChecked();
                            worker.execute(() -> {
                                try {
                                    long newSize = buffer.save(backup);
                                    host.runOnUiThread(() -> {
                                        if (!MtTheme.alive(host)) return;
                                        reloadCurrentPage(false);
                                        refreshHeaderAndButtons();
                                        Toast.makeText(host, "已安全写回字节补丁", Toast.LENGTH_SHORT).show();
                                        if (onSaved != null) onSaved.onSaved(newSize);
                                    });
                                } catch (Throwable ex) {
                                    host.runOnUiThread(() -> MtTheme.showError(host, "写回失败", ex));
                                }
                            });
                        })
                        .setNegativeButton("取消", null)
                        .show();
            } else if (saveAs != null) {
                worker.execute(() -> {
                    try {
                        byte[] data = buffer.exportPatchedBytes(MAX_SAVE_AS_BYTES);
                        host.runOnUiThread(() -> saveAs.saveAs(source.name(), data,
                                () -> Toast.makeText(host, "已另存到目标目录", Toast.LENGTH_SHORT).show()));
                    } catch (Throwable ex) {
                        host.runOnUiThread(() -> MtTheme.showError(host, "导出失败", ex));
                    }
                });
            } else {
                Toast.makeText(host, "当前来源为只读模式", Toast.LENGTH_SHORT).show();
            }
        }

        private void attemptClose() {
            if (!buffer.isDirty()) {
                dialog.dismiss();
                return;
            }
            new AlertDialog.Builder(host)
                    .setTitle("放弃未保存的修改？")
                    .setMessage("还有 " + buffer.dirtyCount() + " 处字节修改尚未写回，确定直接退出吗？")
                    .setPositiveButton("保存并退出", (d, w) -> handleSaveOrExport())
                    .setNegativeButton("放弃退出", (d, w) -> dialog.dismiss())
                    .setNeutralButton("继续编辑", null)
                    .show();
        }

        private void refreshHeaderAndButtons() {
            long total = buffer.length();
            long end = Math.min(total, pageOffset + PAGE_SIZE);
            long pageNum = (pageOffset / PAGE_SIZE) + 1;
            long totalPages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
            String dirtyTag = buffer.isDirty() ? (" · 已改 " + buffer.dirtyCount() + " 字节*") : "";
            topBar.setSubtitle("HEX · " + MtTheme.formatSize(total) + dirtyTag);
            pageInfo.setText(String.format(Locale.ROOT,
                    "第 %d/%d 页 · 区间 0x%08X - 0x%08X · 共 %,d 字节",
                    pageNum, totalPages, pageOffset, Math.max(0L, end - 1), total));
            undoBtn.setEnabled(buffer.canUndo());
            undoBtn.setAlpha(buffer.canUndo() ? 1f : 0.45f);
            redoBtn.setEnabled(buffer.canRedo());
            redoBtn.setAlpha(buffer.canRedo() ? 1f : 0.45f);
            saveBtn.setText(buffer.writable() ? (buffer.isDirty() ? "保存*" : "保存") : "另存");
        }

        private void updateInspector() {
            inspectorText.setText(buffer.inspectAt(selectedOffset) + "\n（点此复制当前字节解码信息）");
        }

        private void release() {
            searchCancel.set(true);
            worker.shutdownNow();
            buffer.close();
        }
    }
}
