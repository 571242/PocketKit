package cn.xianhua.pocketkit.mtkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import cn.xianhua.pocketkit.ToolUi;

/**
 * MT 风格全屏代码 / 文本编辑器控制器。
 * 集成行号栏、多语言视口语法高亮、UTF-8/GBK/UTF-16 自动识别与转码、查找与正则替换、
 * JSON/XML 一键格式化、合并式撤销重做、.bak 备份保存、大文件只读保护与二进制 AXML 自动反编译预览。
 */
public final class MtCodeEditor {
    private static final int EDITABLE_AUTO_LIMIT = 512 * 1024;       // <= 512KB 默认直接可编辑
    private static final int UNLOCKABLE_LIMIT = 2 * 1024 * 1024;     // 512KB ~ 2MB 默认只读保护，允许手动解锁编辑
    private static final int STREAM_PREVIEW_LIMIT = 16 * 1024 * 1024; // > 16MB 引导走 Hex 查看器
    private static final String PREF_NAME = "mtkit_code_editor_prefs";
    private static final String PREF_BACKUP = "create_bak_on_save";
    private static final String PREF_FONT_SP = "editor_font_sp";
    private static final String PREF_WRAP = "editor_word_wrap";

    private static final String[][] QUICK_SYMBOLS = {
            {"Tab", "    "}, {"{}", "{}"}, {"()", "()"}, {"[]", "[]"}, {"<>", "<>"},
            {"\"\"", "\"\""}, {"''", "''"}, {"=", "="}, {":", ":"}, {";", ";"},
            {"/", "/"}, {"\\", "\\"}, {"$", "$"}, {"_", "_"}, {"-", "-"},
            {"|", "|"}, {"&", "&"}, {"!", "!"}, {"#", "#"}, {"@", "@"}
    };

    /** 专用搜索高亮背景 Span，与语法颜色 Span 互不干扰 */
    private static final class SearchHighlightSpan extends BackgroundColorSpan {
        SearchHighlightSpan(int color) {
            super(color);
        }
    }

    private MtCodeEditor() {}

    public static void open(Activity host, MtSource source,
                            MtKit.OnSavedListener onSaved, MtKit.SaveAsHandler saveAs) {
        if (!MtTheme.alive(host) || source == null) return;

        // 超大文件前置拦截：引导打开十六进制编辑器
        if (source.size() > STREAM_PREVIEW_LIMIT) {
            new AlertDialog.Builder(host)
                    .setTitle("大文件保护提示")
                    .setMessage("「" + source.name() + "」体积为 " + MtTheme.formatSize(source.size())
                            + "，超过纯文本编辑器安全加载上限（16 MB）。\n建议使用增强型 Hex 十六进制查看器按需分页秒开。")
                    .setPositiveButton("用 Hex 打开", (d, w) -> MtHexEditor.open(host, source, onSaved, saveAs))
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }

        final ExecutorService worker = Executors.newSingleThreadExecutor();
        MtTheme theme = MtTheme.of(host);
        worker.execute(() -> {
            try {
                boolean truncatedPreview = false;
                byte[] rawBytes;
                if (source.size() > UNLOCKABLE_LIMIT) {
                    rawBytes = MtSources.peekHeader(source, UNLOCKABLE_LIMIT);
                    truncatedPreview = (rawBytes.length >= UNLOCKABLE_LIMIT);
                } else {
                    rawBytes = MtSources.readBounded(source, UNLOCKABLE_LIMIT);
                }

                // 若打开的是 APK/res 下的编译态二进制 AXML，自动反编译为可读 XML 展示！
                boolean autoDecompiledAxml = false;
                CharsetCodec.DecodedText decoded;
                if (AxmlDecompiler.isBinaryXml(rawBytes)) {
                    String xml = AxmlDecompiler.decompile(rawBytes);
                    decoded = new CharsetCodec.DecodedText(
                            xml, CharsetCodec.Encoding.UTF_8, CharsetCodec.LineEnding.LF, false);
                    autoDecompiledAxml = true;
                } else {
                    decoded = CharsetCodec.detectAndDecode(rawBytes);
                }

                final byte[] loadedBytes = rawBytes;
                final CharsetCodec.DecodedText initDecoded = decoded;
                final boolean isAxml = autoDecompiledAxml;
                final boolean isTruncated = truncatedPreview;
                host.runOnUiThread(() -> {
                    if (!MtTheme.alive(host)) return;
                    showEditorSession(host, theme, source, loadedBytes, initDecoded, isAxml, isTruncated, onSaved, saveAs);
                });
            } catch (Throwable ex) {
                host.runOnUiThread(() -> MtTheme.showError(host, "无法打开文本文件", ex));
            } finally {
                worker.shutdown();
            }
        });
    }

    private static void showEditorSession(Activity host, MtTheme theme, MtSource source,
                                          byte[] initialRawBytes, CharsetCodec.DecodedText initialDecoded,
                                          boolean isDecompiledAxml, boolean isTruncatedLargeFile,
                                          MtKit.OnSavedListener onSaved, MtKit.SaveAsHandler saveAs) {
        final ExecutorService ioWorker = Executors.newSingleThreadExecutor();
        SharedPreferences prefs = host.getSharedPreferences(PREF_NAME, 0);

        final byte[][] originalBytesRef = {initialRawBytes};
        final CharsetCodec.Encoding[] currentEncoding = {initialDecoded.encoding};
        final CharsetCodec.LineEnding[] currentLineEnding = {initialDecoded.lineEnding};
        final boolean[] createBakOnSave = {prefs.getBoolean(PREF_BACKUP, false)};
        final boolean[] dirty = {false};

        boolean canWriteOrigin = source.writable() && !isDecompiledAxml && !isTruncatedLargeFile;
        final boolean[] editableNow = {
                canWriteOrigin && initialRawBytes.length <= EDITABLE_AUTO_LIMIT && !initialDecoded.likelyBinary
        };

        LinearLayout root = new LinearLayout(host);
        root.setOrientation(LinearLayout.VERTICAL);

        final Dialog[] dialogHolder = {null};
        final CodeEditView codeView = new CodeEditView(host, theme);
        codeView.setWordWrap(prefs.getBoolean(PREF_WRAP, true));
        codeView.setEditorTextSize(prefs.getFloat(PREF_FONT_SP, 13.5f));

        Runnable tryClose = () -> {
            if (!dirty[0]) {
                if (dialogHolder[0] != null) dialogHolder[0].dismiss();
                return;
            }
            AlertDialog.Builder b = new AlertDialog.Builder(host)
                    .setTitle("存在未保存的修改")
                    .setMessage("文件「" + source.name() + "」已修改，是否在关闭前保存？")
                    .setNegativeButton("放弃修改", (d, w) -> {
                        dirty[0] = false;
                        if (dialogHolder[0] != null) dialogHolder[0].dismiss();
                    })
                    .setNeutralButton("继续编辑", null);
            if (canWriteOrigin) {
                b.setPositiveButton("保存并关闭", (d, w) -> performSave(
                        host, ioWorker, source, codeView, originalBytesRef,
                        currentEncoding[0], currentLineEnding[0], createBakOnSave[0],
                        dirty, onSaved, () -> {
                            if (dialogHolder[0] != null) dialogHolder[0].dismiss();
                        }));
            }
            b.show();
        };

        MtTheme.TopBar topBar = theme.buildTopBar(host, source.name(), "", tryClose);
        Button undoBtn = theme.actionButton(host, "↶", false, () -> {
            int pos = codeView.undoStack().undo(codeView.editText().getText());
            if (pos >= 0) {
                codeView.editText().setSelection(pos);
                dirty[0] = codeView.undoStack().canUndo();
            }
        });
        Button redoBtn = theme.actionButton(host, "↷", false, () -> {
            int pos = codeView.undoStack().redo(codeView.editText().getText());
            if (pos >= 0) {
                codeView.editText().setSelection(pos);
                dirty[0] = true;
            }
        });
        topBar.actions.addView(undoBtn);
        topBar.actions.addView(redoBtn);

        // 搜索面板与按钮
        LinearLayout searchPanel = new LinearLayout(host);
        Button findToggleBtn = theme.actionButton(host, "查找", false, () -> {
            boolean show = searchPanel.getVisibility() != View.VISIBLE;
            searchPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            if (!show) clearSearchSpans(codeView.editText().getText());
        });
        topBar.actions.addView(findToggleBtn);

        Button saveBtn = theme.actionButton(host, canWriteOrigin ? "保存" : "导出", true, () -> {
            if (canWriteOrigin) {
                performSave(host, ioWorker, source, codeView, originalBytesRef,
                        currentEncoding[0], currentLineEnding[0], createBakOnSave[0], dirty, onSaved, null);
            } else {
                performExport(host, source.name(), codeView, currentEncoding[0], currentLineEnding[0], saveAs);
            }
        });
        topBar.actions.addView(saveBtn);

        final LinearLayout[] symbolStripHolder = {null};
        Button moreBtn = theme.actionButton(host, "更多 ⋮", false, () -> showMoreMenu(
                host, prefs, source, codeView, originalBytesRef, currentEncoding, currentLineEnding,
                createBakOnSave, editableNow, canWriteOrigin, isDecompiledAxml, isTruncatedLargeFile,
                dirty, symbolStripHolder[0], onSaved, saveAs, dialogHolder[0]));
        topBar.actions.addView(moreBtn);

        root.addView(topBar.container);
        root.addView(theme.divider(host));

        // 顶部只读/二进制/AXML 状态提示横幅
        if (isDecompiledAxml || isTruncatedLargeFile || initialDecoded.likelyBinary || (!editableNow[0] && canWriteOrigin)) {
            LinearLayout banner = new LinearLayout(host);
            banner.setOrientation(LinearLayout.HORIZONTAL);
            banner.setGravity(Gravity.CENTER_VERTICAL);
            banner.setBackgroundColor(theme.surfaceAlt);
            int p8 = MtTheme.dp(host, 8);
            banner.setPadding(MtTheme.dp(host, 12), p8, MtTheme.dp(host, 12), p8);

            TextView hintTv = new TextView(host);
            ToolUi.text(hintTv, theme.warn, 12);
            if (isDecompiledAxml) {
                hintTv.setText("已自动将二进制 AXML 反编译为可读 XML（只读模式，支持查找与导出）");
            } else if (isTruncatedLargeFile) {
                hintTv.setText("文件超过 2 MB，当前已开启前 2 MB 大文件只读保护预览，防卡顿防溢出");
            } else if (initialDecoded.likelyBinary) {
                hintTv.setText("检测到非文本控制字节，疑似二进制文件（当前已只读保护）");
            } else {
                hintTv.setText("文件大于 512 KB，默认开启流畅只读模式，可点击右侧解锁编辑");
            }
            banner.addView(hintTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (initialDecoded.likelyBinary || isTruncatedLargeFile) {
                Button toHex = theme.chipButton(host, "转 Hex 打开", () -> {
                    if (dialogHolder[0] != null) dialogHolder[0].dismiss();
                    MtHexEditor.open(host, source, onSaved, saveAs);
                });
                banner.addView(toHex);
            } else if (!editableNow[0] && canWriteOrigin) {
                Button unlock = theme.chipButton(host, "解锁编辑", () -> {
                    editableNow[0] = true;
                    codeView.setEditableMode(true);
                    if (symbolStripHolder[0] != null) symbolStripHolder[0].setVisibility(View.VISIBLE);
                    banner.setVisibility(View.GONE);
                    Toast.makeText(host, "已解锁编辑模式", Toast.LENGTH_SHORT).show();
                });
                banner.addView(unlock);
            }
            root.addView(banner);
            root.addView(theme.divider(host));
        }

        // 构建可折叠的查找与正则替换面板
        setupSearchPanel(host, theme, searchPanel, codeView, editableNow, dirty);
        searchPanel.setVisibility(View.GONE);
        root.addView(searchPanel);

        // 主编辑区
        SyntaxHighlighter.Language detectedLang = isDecompiledAxml
                ? SyntaxHighlighter.Language.XML
                : SyntaxHighlighter.detectLanguage(source.name(), initialDecoded.text);
        root.addView(codeView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部 MT 快捷符号输入栏
        LinearLayout symbolBar = buildQuickSymbolBar(host, theme, codeView);
        symbolStripHolder[0] = symbolBar;
        symbolBar.setVisibility(editableNow[0] ? View.VISIBLE : View.GONE);
        root.addView(symbolBar);

        // 实时状态更新（标题星号 + 行列号 + 编码 + 语言）
        codeView.setStatusListener((line, col, totalLines, hasUndo) -> {
            if (editableNow[0] && hasUndo) {
                dirty[0] = true;
            }
            undoBtn.setEnabled(codeView.undoStack().canUndo());
            redoBtn.setEnabled(codeView.undoStack().canRedo());
            undoBtn.setAlpha(undoBtn.isEnabled() ? 1.0f : 0.38f);
            redoBtn.setAlpha(redoBtn.isEnabled() ? 1.0f : 0.38f);

            topBar.title.setText((dirty[0] ? "● " : "") + source.name());
            String modeTag = editableNow[0] ? "" : " · 只读";
            topBar.setSubtitle(String.format(Locale.ROOT,
                    "行 %d:%d / 共 %d 行 · %s · %s%s",
                    line, col, totalLines, currentEncoding[0].label, codeView.language().label, modeTag));
        });

        codeView.loadContent(initialDecoded.text, detectedLang, editableNow[0]);

        Dialog dialog = theme.createFullscreenDialog(host, root, ioWorker::shutdownNow);
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                if (searchPanel.getVisibility() == View.VISIBLE) {
                    searchPanel.setVisibility(View.GONE);
                    clearSearchSpans(codeView.editText().getText());
                    return true;
                }
                if (dirty[0]) {
                    tryClose.run();
                    return true;
                }
            }
            return false;
        });
        dialogHolder[0] = dialog;
        dialog.show();
    }

    private static void setupSearchPanel(Activity host, MtTheme theme, LinearLayout panel,
                                         CodeEditView codeView, boolean[] editableNow, boolean[] dirty) {
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(theme.surface);
        int p8 = MtTheme.dp(host, 8);
        panel.setPadding(MtTheme.dp(host, 10), p8, MtTheme.dp(host, 10), p8);

        LinearLayout row1 = new LinearLayout(host);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        EditText findInput = new EditText(host);
        findInput.setHint("查找内容…");
        findInput.setHintTextColor(theme.muted);
        ToolUi.text(findInput, theme.ink, 13.5f);
        findInput.setSingleLine(true);
        findInput.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 6), MtTheme.dp(host, 10), MtTheme.dp(host, 6));
        findInput.setBackground(ToolUi.fill(theme.base, MtTheme.dp(host, 8), theme.outline, 1));
        row1.addView(findInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView matchStat = new TextView(host);
        ToolUi.text(matchStat, theme.muted, 12);
        matchStat.setPadding(MtTheme.dp(host, 8), 0, MtTheme.dp(host, 4), 0);
        matchStat.setText("0/0");
        row1.addView(matchStat);

        final List<int[]> hits = new ArrayList<>();
        final int[] currentHitIdx = {-1};
        final CheckBox regexCheck = new CheckBox(host);
        regexCheck.setText("正则");
        ToolUi.text(regexCheck, theme.ink, 12);
        final CheckBox caseCheck = new CheckBox(host);
        caseCheck.setText("Aa");
        ToolUi.text(caseCheck, theme.ink, 12);

        Runnable applyHighlightsAndJump = () -> {
            Editable ed = codeView.editText().getText();
            if (ed == null) return;
            clearSearchSpans(ed);
            if (hits.isEmpty()) {
                matchStat.setText("0/0");
                return;
            }
            if (currentHitIdx[0] < 0 || currentHitIdx[0] >= hits.size()) {
                currentHitIdx[0] = 0;
            }
            // 为避免超大匹配数卡顿，最多渲染前 400 个高亮背景
            int limit = Math.min(hits.size(), 400);
            for (int i = 0; i < limit; i++) {
                int[] range = hits.get(i);
                if (range[0] >= 0 && range[1] <= ed.length() && range[0] < range[1]) {
                    int color = (i == currentHitIdx[0]) ? theme.searchCurrentBg : theme.searchHitBg;
                    ed.setSpan(new SearchHighlightSpan(color), range[0], range[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            int[] focus = hits.get(currentHitIdx[0]);
            if (currentHitIdx[0] >= limit && focus[0] < focus[1] && focus[1] <= ed.length()) {
                ed.setSpan(new SearchHighlightSpan(theme.searchCurrentBg), focus[0], focus[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            matchStat.setText((currentHitIdx[0] + 1) + "/" + hits.size());
            codeView.scrollOffsetIntoView(focus[0]);
        };

        Runnable recomputeHits = () -> {
            hits.clear();
            currentHitIdx[0] = -1;
            Editable ed = codeView.editText().getText();
            String query = findInput.getText().toString();
            if (ed == null || query.isEmpty()) {
                if (ed != null) clearSearchSpans(ed);
                matchStat.setText("0/0");
                return;
            }
            try {
                int flags = caseCheck.isChecked() ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                Pattern p = regexCheck.isChecked()
                        ? Pattern.compile(query, flags | Pattern.MULTILINE)
                        : Pattern.compile(Pattern.quote(query), flags);
                Matcher m = p.matcher(ed.toString());
                while (m.find()) {
                    if (m.end() > m.start()) {
                        hits.add(new int[]{m.start(), m.end()});
                        if (hits.size() >= 5000) break;
                    }
                }
                if (!hits.isEmpty()) currentHitIdx[0] = 0;
                applyHighlightsAndJump.run();
            } catch (Exception badRegex) {
                matchStat.setText("语法错误");
            }
        };

        Button prevBtn = theme.actionButton(host, "▲", false, () -> {
            if (hits.isEmpty()) { recomputeHits.run(); return; }
            currentHitIdx[0] = (currentHitIdx[0] - 1 + hits.size()) % hits.size();
            applyHighlightsAndJump.run();
        });
        Button nextBtn = theme.actionButton(host, "▼", false, () -> {
            if (hits.isEmpty()) { recomputeHits.run(); return; }
            currentHitIdx[0] = (currentHitIdx[0] + 1) % hits.size();
            applyHighlightsAndJump.run();
        });
        row1.addView(prevBtn);
        row1.addView(nextBtn);
        panel.addView(row1);

        // 第二行：替换框 + 正则/大小写开关 + 替换/全替
        LinearLayout row2 = new LinearLayout(host);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.setPadding(0, MtTheme.dp(host, 6), 0, 0);

        EditText replaceInput = new EditText(host);
        replaceInput.setHint("替换为…");
        replaceInput.setHintTextColor(theme.muted);
        ToolUi.text(replaceInput, theme.ink, 13f);
        replaceInput.setSingleLine(true);
        replaceInput.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 6), MtTheme.dp(host, 10), MtTheme.dp(host, 6));
        replaceInput.setBackground(ToolUi.fill(theme.base, MtTheme.dp(host, 8), theme.outline, 1));
        row2.addView(replaceInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row2.addView(regexCheck);
        row2.addView(caseCheck);

        Button repOneBtn = theme.actionButton(host, "替换", false, () -> {
            if (!editableNow[0]) {
                Toast.makeText(host, "当前处于只读模式，无法替换", Toast.LENGTH_SHORT).show();
                return;
            }
            if (hits.isEmpty()) recomputeHits.run();
            if (hits.isEmpty() || currentHitIdx[0] < 0) return;
            Editable ed = codeView.editText().getText();
            if (ed == null) return;
            int[] range = hits.get(currentHitIdx[0]);
            String rep = replaceInput.getText().toString();
            try {
                String actualRep = rep;
                if (regexCheck.isChecked()) {
                    int flags = caseCheck.isChecked() ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                    Pattern p = Pattern.compile(findInput.getText().toString(), flags | Pattern.MULTILINE);
                    String matchedSlice = ed.subSequence(range[0], range[1]).toString();
                    actualRep = p.matcher(matchedSlice).replaceFirst(rep);
                }
                ed.replace(range[0], range[1], actualRep);
                dirty[0] = true;
                recomputeHits.run();
            } catch (Exception ex) {
                MtTheme.showError(host, "替换表达式无效", ex);
            }
        });

        Button repAllBtn = theme.actionButton(host, "全替", false, () -> {
            if (!editableNow[0]) {
                Toast.makeText(host, "当前处于只读模式，无法替换", Toast.LENGTH_SHORT).show();
                return;
            }
            String query = findInput.getText().toString();
            if (query.isEmpty()) return;
            Editable ed = codeView.editText().getText();
            if (ed == null) return;
            try {
                int flags = caseCheck.isChecked() ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                Pattern p = regexCheck.isChecked()
                        ? Pattern.compile(query, flags | Pattern.MULTILINE)
                        : Pattern.compile(Pattern.quote(query), flags);
                String src = ed.toString();
                Matcher m = p.matcher(src);
                int count = 0;
                StringBuffer sb = new StringBuffer(src.length());
                String rep = replaceInput.getText().toString();
                while (m.find()) {
                    m.appendReplacement(sb, regexCheck.isChecked() ? rep : Matcher.quoteReplacement(rep));
                    count++;
                }
                m.appendTail(sb);
                if (count == 0) {
                    Toast.makeText(host, "未找到可替换项", Toast.LENGTH_SHORT).show();
                    return;
                }
                codeView.replaceAllWithUndo(sb.toString());
                dirty[0] = true;
                recomputeHits.run();
                Toast.makeText(host, "已全部替换 " + count + " 处（可点 ↶ 撤销）", Toast.LENGTH_SHORT).show();
            } catch (Exception ex) {
                MtTheme.showError(host, "正则替换失败", ex);
            }
        });

        row2.addView(repOneBtn);
        row2.addView(repAllBtn);
        panel.addView(row2);
        panel.addView(theme.divider(host));

        findInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { recomputeHits.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        regexCheck.setOnCheckedChangeListener((b, c) -> recomputeHits.run());
        caseCheck.setOnCheckedChangeListener((b, c) -> recomputeHits.run());
    }

    private static LinearLayout buildQuickSymbolBar(Activity host, MtTheme theme, CodeEditView codeView) {
        LinearLayout wrapper = new LinearLayout(host);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setBackgroundColor(theme.surface);
        wrapper.addView(theme.divider(host));

        HorizontalScrollView hsv = new HorizontalScrollView(host);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(host);
        row.setPadding(MtTheme.dp(host, 6), MtTheme.dp(host, 4), MtTheme.dp(host, 6), MtTheme.dp(host, 4));
        for (String[] pair : QUICK_SYMBOLS) {
            final String label = pair[0];
            final String insert = pair[1];
            Button b = new Button(host);
            b.setText(label);
            b.setAllCaps(false);
            b.setTypeface(Typeface.MONOSPACE);
            b.setMinWidth(MtTheme.dp(host, 36));
            b.setMinimumWidth(MtTheme.dp(host, 36));
            b.setMinHeight(MtTheme.dp(host, 34));
            b.setMinimumHeight(MtTheme.dp(host, 34));
            b.setPadding(MtTheme.dp(host, 8), 0, MtTheme.dp(host, 8), 0);
            b.setStateListAnimator(null);
            ToolUi.text(b, theme.ink, 13);
            b.setBackground(ToolUi.ripple(host, theme.surfaceAlt, MtTheme.dp(host, 6), theme.outline, 1));
            b.setOnClickListener(v -> codeView.insertSymbol(insert));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, MtTheme.dp(host, 34));
            lp.rightMargin = MtTheme.dp(host, 5);
            row.addView(b, lp);
        }
        hsv.addView(row);
        wrapper.addView(hsv);
        return wrapper;
    }

    private static void showMoreMenu(Activity host, SharedPreferences prefs, MtSource source,
                                     CodeEditView codeView, byte[][] originalBytesRef,
                                     CharsetCodec.Encoding[] currentEncoding,
                                     CharsetCodec.LineEnding[] currentLineEnding,
                                     boolean[] createBakOnSave, boolean[] editableNow,
                                     boolean canWriteOrigin, boolean isDecompiledAxml, boolean isTruncatedLargeFile,
                                     boolean[] dirty, View symbolStrip,
                                     MtKit.OnSavedListener onSaved, MtKit.SaveAsHandler saveAs,
                                     Dialog parentDialog) {
        List<String> items = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        items.add("格式化 / 压缩 JSON 或 XML");
        actions.add(() -> showFormatMenu(host, codeView, editableNow, dirty));

        items.add("跳转到指定行号…");
        actions.add(() -> promptLineJump(host, codeView));

        items.add("切换语法高亮（当前：" + codeView.language().label + "）");
        actions.add(() -> showLanguagePicker(host, codeView));

        if (!isDecompiledAxml) {
            items.add("以其他编码重新解码原文件（当前：" + currentEncoding[0].label + "）");
            actions.add(() -> showReopenEncodingPicker(host, originalBytesRef[0], codeView, currentEncoding, currentLineEnding, dirty));
        }

        items.add("设置保存目标编码（当前：" + currentEncoding[0].label + "）");
        actions.add(() -> showTargetEncodingPicker(host, codeView, currentEncoding, dirty));

        items.add("切换换行符格式（当前：" + currentLineEnding[0].label + "）");
        actions.add(() -> {
            currentLineEnding[0] = (currentLineEnding[0] == CharsetCodec.LineEnding.LF)
                    ? CharsetCodec.LineEnding.CRLF : CharsetCodec.LineEnding.LF;
            dirty[0] = editableNow[0];
            codeView.editText().invalidate();
            Toast.makeText(host, "换行符已设为：" + currentLineEnding[0].label, Toast.LENGTH_SHORT).show();
        });

        items.add("自动换行：" + (codeView.isWordWrap() ? "开启 ✓" : "关闭"));
        actions.add(() -> {
            boolean next = !codeView.isWordWrap();
            codeView.setWordWrap(next);
            prefs.edit().putBoolean(PREF_WRAP, next).apply();
        });

        items.add("调节字号（当前：" + Math.round(codeView.textSizeSp()) + " sp）");
        actions.add(() -> showFontSizePicker(host, prefs, codeView));

        if (source.supportsBackup() && canWriteOrigin) {
            items.add("保存时自动生成 .bak 备份：" + (createBakOnSave[0] ? "开启 ✓" : "关闭"));
            actions.add(() -> {
                createBakOnSave[0] = !createBakOnSave[0];
                prefs.edit().putBoolean(PREF_BACKUP, createBakOnSave[0]).apply();
                Toast.makeText(host, createBakOnSave[0] ? "已开启保存前 .bak 备份" : "已关闭保存前 .bak 备份", Toast.LENGTH_SHORT).show();
            });
        }

        if (canWriteOrigin && !isTruncatedLargeFile) {
            items.add(editableNow[0] ? "锁定为只读防误触模式" : "解锁进入编辑模式");
            actions.add(() -> {
                editableNow[0] = !editableNow[0];
                codeView.setEditableMode(editableNow[0]);
                if (symbolStrip != null) {
                    symbolStrip.setVisibility(editableNow[0] ? View.VISIBLE : View.GONE);
                }
            });
        }

        items.add("复制全文到剪贴板");
        actions.add(() -> {
            Editable ed = codeView.editText().getText();
            MtTheme.copyText(host, source.name(), ed == null ? "" : ed.toString());
        });

        items.add("另存为 / 导出副本");
        actions.add(() -> performExport(host, source.name(), codeView, currentEncoding[0], currentLineEnding[0], saveAs));

        items.add("切换为 Hex 十六进制模式打开");
        actions.add(() -> {
            if (parentDialog != null) parentDialog.dismiss();
            MtHexEditor.open(host, source, onSaved, saveAs);
        });

        new AlertDialog.Builder(host)
                .setTitle("编辑器工具箱")
                .setItems(items.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .show();
    }

    private static void showFormatMenu(Activity host, CodeEditView codeView, boolean[] editableNow, boolean[] dirty) {
        if (!editableNow[0]) {
            Toast.makeText(host, "当前为只读模式；若要格式化并复制，请先解锁或另存", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] opts = {"JSON 美化（4 空格缩进）", "JSON 美化（2 空格缩进）", "JSON 压缩为单行", "XML 标签缩进美化（4 空格）"};
        new AlertDialog.Builder(host)
                .setTitle("代码格式化")
                .setItems(opts, (d, which) -> {
                    Editable ed = codeView.editText().getText();
                    if (ed == null) return;
                    try {
                        String src = ed.toString();
                        String formatted;
                        switch (which) {
                            case 0: formatted = CodeFormatter.formatJson(src, 4); break;
                            case 1: formatted = CodeFormatter.formatJson(src, 2); break;
                            case 2: formatted = CodeFormatter.minifyJson(src); break;
                            default: formatted = CodeFormatter.formatXml(src, 4); break;
                        }
                        codeView.replaceAllWithUndo(formatted);
                        dirty[0] = true;
                        Toast.makeText(host, "格式化完成（可点 ↶ 撤销）", Toast.LENGTH_SHORT).show();
                    } catch (Exception ex) {
                        MtTheme.showError(host, "格式化校验未通过", ex);
                    }
                })
                .show();
    }

    private static void promptLineJump(Activity host, CodeEditView codeView) {
        EditText input = new EditText(host);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint("1 ~ " + codeView.totalLogicalLines());
        int p16 = MtTheme.dp(host, 16);
        input.setPadding(p16, MtTheme.dp(host, 12), p16, MtTheme.dp(host, 12));
        new AlertDialog.Builder(host)
                .setTitle("跳转到行号")
                .setView(input)
                .setPositiveButton("跳转", (d, w) -> {
                    try {
                        int line = Integer.parseInt(input.getText().toString().trim());
                        codeView.jumpToLogicalLine(line);
                    } catch (NumberFormatException ignored) {
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void showLanguagePicker(Activity host, CodeEditView codeView) {
        SyntaxHighlighter.Language[] langs = SyntaxHighlighter.Language.values();
        String[] names = new String[langs.length];
        int checked = 0;
        for (int i = 0; i < langs.length; i++) {
            names[i] = langs[i].label;
            if (langs[i] == codeView.language()) checked = i;
        }
        new AlertDialog.Builder(host)
                .setTitle("选择语法高亮语言")
                .setSingleChoiceItems(names, checked, (d, which) -> {
                    d.dismiss();
                    codeView.setLanguage(langs[which]);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void showReopenEncodingPicker(Activity host, byte[] rawBytes, CodeEditView codeView,
                                                 CharsetCodec.Encoding[] currentEncoding,
                                                 CharsetCodec.LineEnding[] currentLineEnding,
                                                 boolean[] dirty) {
        CharsetCodec.Encoding[] encs = CharsetCodec.Encoding.values();
        String[] labels = new String[encs.length];
        int checked = 0;
        for (int i = 0; i < encs.length; i++) {
            labels[i] = encs[i].label;
            if (encs[i] == currentEncoding[0]) checked = i;
        }
        new AlertDialog.Builder(host)
                .setTitle("用指定编码重读原文件字节")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    CharsetCodec.DecodedText re = CharsetCodec.decodeWith(rawBytes, encs[which]);
                    currentEncoding[0] = encs[which];
                    currentLineEnding[0] = re.lineEnding;
                    dirty[0] = false;
                    codeView.loadContent(re.text, codeView.language(), codeView.editText().getKeyListener() != null);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void showTargetEncodingPicker(Activity host, CodeEditView codeView,
                                                 CharsetCodec.Encoding[] currentEncoding, boolean[] dirty) {
        CharsetCodec.Encoding[] encs = CharsetCodec.Encoding.values();
        String[] labels = new String[encs.length];
        int checked = 0;
        for (int i = 0; i < encs.length; i++) {
            labels[i] = encs[i].label;
            if (encs[i] == currentEncoding[0]) checked = i;
        }
        new AlertDialog.Builder(host)
                .setTitle("设置保存输出字符编码（转码保存）")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    if (currentEncoding[0] != encs[which]) {
                        currentEncoding[0] = encs[which];
                        dirty[0] = true;
                        codeView.editText().invalidate();
                        Toast.makeText(host, "目标保存编码已设为：" + encs[which].label + "，点「保存」生效", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void showFontSizePicker(Activity host, SharedPreferences prefs, CodeEditView codeView) {
        final float[] sizes = {11f, 12.5f, 13.5f, 15f, 17f, 19f};
        String[] labels = new String[sizes.length];
        int checked = 2;
        for (int i = 0; i < sizes.length; i++) {
            labels[i] = sizes[i] + " sp";
            if (Math.abs(sizes[i] - codeView.textSizeSp()) < 0.4f) checked = i;
        }
        new AlertDialog.Builder(host)
                .setTitle("代码字号")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    codeView.setEditorTextSize(sizes[which]);
                    prefs.edit().putFloat(PREF_FONT_SP, sizes[which]).apply();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void performSave(Activity host, ExecutorService ioWorker, MtSource source,
                                    CodeEditView codeView, byte[][] originalBytesRef,
                                    CharsetCodec.Encoding encoding, CharsetCodec.LineEnding ending,
                                    boolean writeBackup, boolean[] dirty,
                                    MtKit.OnSavedListener onSaved, Runnable afterSaveUi) {
        Editable ed = codeView.editText().getText();
        final String content = ed == null ? "" : ed.toString();
        final byte[] prevBytes = originalBytesRef[0];
        ioWorker.execute(() -> {
            try {
                byte[] encoded = CharsetCodec.encode(content, encoding, ending);
                if (writeBackup && source.supportsBackup() && prevBytes != null) {
                    source.writeBackup(prevBytes);
                }
                try (OutputStream out = source.openWrite()) {
                    out.write(encoded);
                    out.flush();
                }
                originalBytesRef[0] = encoded;
                host.runOnUiThread(() -> {
                    if (!MtTheme.alive(host)) return;
                    dirty[0] = false;
                    codeView.undoStack().clear();
                    codeView.editText().invalidate();
                    Toast.makeText(host, "已保存（" + MtTheme.formatSize(encoded.length)
                            + (writeBackup && source.supportsBackup() ? "，已生成 .bak 备份" : "") + "）",
                            Toast.LENGTH_SHORT).show();
                    if (onSaved != null) {
                        onSaved.onSaved(encoded.length);
                    }
                    if (afterSaveUi != null) {
                        afterSaveUi.run();
                    }
                });
            } catch (Throwable ex) {
                host.runOnUiThread(() -> MtTheme.showError(host, "保存文件失败", ex));
            }
        });
    }

    private static void performExport(Activity host, String defaultName, CodeEditView codeView,
                                      CharsetCodec.Encoding encoding, CharsetCodec.LineEnding ending,
                                      MtKit.SaveAsHandler saveAs) {
        Editable ed = codeView.editText().getText();
        byte[] bytes = CharsetCodec.encode(ed == null ? "" : ed.toString(), encoding, ending);
        if (saveAs != null) {
            EditText nameInput = new EditText(host);
            nameInput.setSingleLine(true);
            nameInput.setText(defaultName);
            int p16 = MtTheme.dp(host, 16);
            nameInput.setPadding(p16, MtTheme.dp(host, 12), p16, MtTheme.dp(host, 12));
            new AlertDialog.Builder(host)
                    .setTitle("另存 / 导出文件名")
                    .setView(nameInput)
                    .setPositiveButton("导出", (d, w) -> {
                        String rawName = nameInput.getText().toString().trim();
                        final String finalName = rawName.isEmpty() ? defaultName : rawName;
                        saveAs.saveAs(finalName, bytes,
                                () -> Toast.makeText(host, "已导出：" + finalName, Toast.LENGTH_SHORT).show());
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        ApkInspector.exportBytes(host, null, defaultName, bytes, "text/plain");
    }

    private static void clearSearchSpans(Editable ed) {
        if (ed == null) return;
        SearchHighlightSpan[] spans = ed.getSpans(0, ed.length(), SearchHighlightSpan.class);
        for (SearchHighlightSpan s : spans) {
            ed.removeSpan(s);
        }
    }
}
