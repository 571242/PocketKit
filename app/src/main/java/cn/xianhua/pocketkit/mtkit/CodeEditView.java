package cn.xianhua.pocketkit.mtkit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;

import androidx.appcompat.widget.AppCompatEditText;

import java.util.Arrays;

/**
 * MT 风格带自适应左侧行号栏、当前光标行高亮与视口增量语法染色的代码编辑视图。
 * 精确区分逻辑换行与自动折行续行，折行续行不重复编号，且仅绘制屏幕可见视觉行以保证高帧率流畅度。
 */
public final class CodeEditView extends ScrollView {
    private final MtTheme theme;
    private final GutterEditText editor;
    private final HorizontalScrollView horizontalWrap;
    private final UndoRedoStack undoStack = new UndoRedoStack();

    private SyntaxHighlighter.Language language = SyntaxHighlighter.Language.PLAIN;
    private boolean wordWrap = true;
    private boolean suppressRecord = false;
    private float textSizeSp = 13.5f;
    private int[] newlineOffsets = new int[0];

    private StatusListener statusListener;
    private final Runnable deferredHighlight = this::highlightVisibleViewport;

    public interface StatusListener {
        void onEditorStateChanged(int cursorLine, int cursorCol, int totalLines, boolean modified);
    }

    public CodeEditView(Context context, MtTheme theme) {
        super(context);
        this.theme = theme;
        setFillViewport(true);
        setBackgroundColor(theme.base);
        setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);

        editor = new GutterEditText(context);
        editor.setBackground(null);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextColor(theme.ink);
        editor.setHintTextColor(theme.muted);
        editor.setTextSize(textSizeSp);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setIncludeFontPadding(false);
        editor.setLineSpacing(MtTheme.dp(context, 2.5f), 1.0f);
        editor.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        horizontalWrap = new HorizontalScrollView(context);
        horizontalWrap.setFillViewport(true);

        applyWrapStructure();

        editor.addTextChangedListener(new TextWatcher() {
            private int changeStart;
            private String beforeSlice = "";

            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                if (!suppressRecord && !undoStack.isApplying()) {
                    changeStart = start;
                    beforeSlice = count > 0 ? s.subSequence(start, start + count).toString() : "";
                }
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!suppressRecord && !undoStack.isApplying()) {
                    String afterSlice = count > 0 ? s.subSequence(start, start + count).toString() : "";
                    undoStack.record(changeStart, beforeSlice, afterSlice);
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
                rebuildLineIndex(s);
                editor.updateGutterPadding();
                scheduleViewportHighlight(35);
                dispatchStatus();
            }
        });

        setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            if (Math.abs(scrollY - oldScrollY) > MtTheme.dp(context, 24)) {
                scheduleViewportHighlight(40);
            }
        });
    }

    private void applyWrapStructure() {
        removeAllViews();
        horizontalWrap.removeAllViews();
        if (editor.getParent() instanceof ViewGroup) {
            ((ViewGroup) editor.getParent()).removeView(editor);
        }
        editor.setHorizontallyScrolling(!wordWrap);
        if (wordWrap) {
            addView(editor, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            horizontalWrap.addView(editor, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            addView(horizontalWrap, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        editor.updateGutterPadding();
        requestLayout();
    }

    public EditText editText() {
        return editor;
    }

    public UndoRedoStack undoStack() {
        return undoStack;
    }

    public void setStatusListener(StatusListener listener) {
        this.statusListener = listener;
    }

    /** 装载初始文档文本，不计入修改与撤销栈 */
    public void loadContent(String content, SyntaxHighlighter.Language lang, boolean editable) {
        this.language = lang == null ? SyntaxHighlighter.Language.PLAIN : lang;
        suppressRecord = true;
        try {
            undoStack.clear();
            editor.setText(content == null ? "" : content);
            editor.setSelection(0);
        } finally {
            suppressRecord = false;
        }
        setEditableMode(editable);
        post(() -> {
            scrollTo(0, 0);
            highlightVisibleViewport();
            dispatchStatus();
        });
    }

    /** 在保留撤销栈的前提下整体替换全文（如格式化代码或全部替换） */
    public void replaceAllWithUndo(String newContent) {
        Editable ed = editor.getText();
        if (ed == null) return;
        String current = ed.toString();
        if (current.equals(newContent)) return;
        int cursor = Math.min(newContent.length(), Math.max(0, editor.getSelectionStart()));
        ed.replace(0, ed.length(), newContent);
        editor.setSelection(cursor);
    }

    /** 切换只读预览模式或可编辑模式 */
    public void setEditableMode(boolean editable) {
        editor.setFocusable(true);
        editor.setFocusableInTouchMode(editable);
        editor.setCursorVisible(editable);
        editor.setLongClickable(true);
        editor.setTextIsSelectable(!editable);
        if (editable) {
            editor.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        } else {
            editor.setKeyListener(null);
        }
    }

    public void setLanguage(SyntaxHighlighter.Language lang) {
        this.language = lang == null ? SyntaxHighlighter.Language.PLAIN : lang;
        Editable ed = editor.getText();
        if (ed != null) {
            SyntaxHighlighter.clearAll(ed);
        }
        highlightVisibleViewport();
        dispatchStatus();
    }

    public SyntaxHighlighter.Language language() {
        return language;
    }

    public boolean isWordWrap() {
        return wordWrap;
    }

    public void setWordWrap(boolean wrap) {
        if (this.wordWrap == wrap) return;
        this.wordWrap = wrap;
        applyWrapStructure();
        post(this::highlightVisibleViewport);
    }

    public float textSizeSp() {
        return textSizeSp;
    }

    public void setEditorTextSize(float sp) {
        this.textSizeSp = Math.max(10f, Math.min(22f, sp));
        editor.setTextSize(this.textSizeSp);
        editor.updateGutterPadding();
        scheduleViewportHighlight(20);
    }

    /** 在当前光标位置插入快捷符号 */
    public void insertSymbol(String symbol) {
        Editable ed = editor.getText();
        if (ed == null || editor.getKeyListener() == null) return;
        int start = Math.max(0, editor.getSelectionStart());
        int end = Math.max(0, editor.getSelectionEnd());
        int min = Math.min(start, end);
        int max = Math.max(start, end);
        ed.replace(min, max, symbol);
        // 成对括号自动把光标居中
        if (("{}".equals(symbol) || "()".equals(symbol) || "[]".equals(symbol)
                || "\"\"".equals(symbol) || "''".equals(symbol) || "<>".equals(symbol))
                && min + 1 <= ed.length()) {
            editor.setSelection(min + 1);
        }
    }

    /** 滚动跳转到指定逻辑行号（从 1 开始） */
    public boolean jumpToLogicalLine(int targetLine1Based) {
        int total = totalLogicalLines();
        int clamped = Math.max(1, Math.min(targetLine1Based, total));
        int charOffset = clamped == 1 ? 0 : (newlineOffsets[clamped - 2] + 1);
        Editable ed = editor.getText();
        if (ed != null) {
            int safeOffset = Math.min(ed.length(), charOffset);
            editor.requestFocus();
            editor.setSelection(safeOffset);
            scrollOffsetIntoView(safeOffset);
            return true;
        }
        return false;
    }

    /** 将指定字符偏移平滑滚动进屏幕视野中央 */
    public void scrollOffsetIntoView(int charOffset) {
        post(() -> {
            Layout layout = editor.getLayout();
            if (layout == null) return;
            int safe = Math.max(0, Math.min(charOffset, editor.length()));
            int vLine = layout.getLineForOffset(safe);
            int y = layout.getLineTop(vLine) + editor.getPaddingTop() - getHeight() / 3;
            smoothScrollTo(0, Math.max(0, y));
            scheduleViewportHighlight(20);
        });
    }

    public int totalLogicalLines() {
        return newlineOffsets.length + 1;
    }

    private void rebuildLineIndex(CharSequence s) {
        if (s == null || s.length() == 0) {
            newlineOffsets = new int[0];
            return;
        }
        int count = 0;
        final int len = s.length();
        for (int i = 0; i < len; i++) {
            if (s.charAt(i) == '\n') count++;
        }
        int[] offsets = new int[count];
        int idx = 0;
        for (int i = 0; i < len; i++) {
            if (s.charAt(i) == '\n') {
                offsets[idx++] = i;
            }
        }
        this.newlineOffsets = offsets;
    }

    /** 根据字符偏移二分查找逻辑行号（从 1 开始） */
    int logicalLineForOffset(int charOffset) {
        if (newlineOffsets.length == 0 || charOffset <= 0) return 1;
        int idx = Arrays.binarySearch(newlineOffsets, charOffset);
        if (idx >= 0) {
            // charOffset 恰好指向换行符，它仍属于该换行符所在行
            return idx + 1;
        }
        int insertionPoint = -idx - 1;
        return insertionPoint + 1;
    }

    private void scheduleViewportHighlight(long delayMs) {
        removeCallbacks(deferredHighlight);
        postDelayed(deferredHighlight, delayMs);
    }

    public void highlightVisibleViewport() {
        Editable ed = editor.getText();
        Layout layout = editor.getLayout();
        if (ed == null || ed.length() == 0) return;
        if (layout == null) {
            SyntaxHighlighter.highlightWindow(ed, language, theme, 0, Math.min(ed.length(), 4000));
            return;
        }
        int scrollY = getScrollY();
        int viewH = Math.max(getHeight(), MtTheme.dp(getContext(), 640));
        int topVLine = layout.getLineForVertical(Math.max(0, scrollY - viewH / 2));
        int botVLine = layout.getLineForVertical(scrollY + viewH + viewH / 2);
        int startChar = Math.max(0, layout.getLineStart(topVLine) - 512);
        int endChar = Math.min(ed.length(), layout.getLineEnd(botVLine) + 512);
        SyntaxHighlighter.highlightWindow(ed, language, theme, startChar, endChar);
    }

    private void dispatchStatus() {
        if (statusListener == null) return;
        int sel = Math.max(0, editor.getSelectionStart());
        int line = logicalLineForOffset(sel);
        int lineStartOffset = (line <= 1) ? 0 : (newlineOffsets[line - 2] + 1);
        int col = Math.max(1, sel - lineStartOffset + 1);
        statusListener.onEditorStateChanged(line, col, totalLogicalLines(), undoStack.canUndo());
    }

    /** 内嵌行号绘制与当前行底色高亮的 EditText */
    private final class GutterEditText extends AppCompatEditText {
        private final Paint gutterBgPaint = new Paint();
        private final Paint gutterLinePaint = new Paint();
        private final Paint lineNumPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint activeRowPaint = new Paint();
        private final Rect lineBounds = new Rect();
        private int gutterWidthPx;

        GutterEditText(Context context) {
            super(context);
            gutterBgPaint.setColor(theme.gutterBg);
            gutterLinePaint.setColor(theme.outline);
            gutterLinePaint.setStrokeWidth(Math.max(1f, MtTheme.dp(context, 0.8f)));
            lineNumPaint.setColor(theme.gutterText);
            lineNumPaint.setTypeface(Typeface.MONOSPACE);
            lineNumPaint.setTextAlign(Paint.Align.RIGHT);
            activeRowPaint.setColor(theme.activeLineBg);
            updateGutterPadding();
        }

        void updateGutterPadding() {
            int digits = Math.max(3, Integer.toString(totalLogicalLines()).length());
            lineNumPaint.setTextSize(getTextSize() * 0.86f);
            float charW = lineNumPaint.measureText("8");
            int padH = MtTheme.dp(getContext(), 8);
            int newGutter = Math.round(digits * charW + padH * 2);
            int textGap = MtTheme.dp(getContext(), 8);
            int topBottom = MtTheme.dp(getContext(), 10);
            if (newGutter != gutterWidthPx || getPaddingLeft() != newGutter + textGap) {
                gutterWidthPx = newGutter;
                setPadding(gutterWidthPx + textGap, topBottom, MtTheme.dp(getContext(), 12), topBottom + MtTheme.dp(getContext(), 40));
            }
        }

        @Override
        protected void onSelectionChanged(int selStart, int selEnd) {
            super.onSelectionChanged(selStart, selEnd);
            invalidate();
            dispatchStatus();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int scrollX = getScrollX();
            int gutterLeft = scrollX;
            int gutterRight = scrollX + gutterWidthPx;

            Layout layout = getLayout();
            CharSequence text = getText();
            if (layout != null && text != null) {
                // 1. 绘制当前光标所在视觉行的高亮背景条
                int sel = Math.max(0, getSelectionStart());
                if (sel <= text.length() && getSelectionStart() == getSelectionEnd()) {
                    int curVLine = layout.getLineForOffset(sel);
                    getLineBounds(curVLine, lineBounds);
                    canvas.drawRect(gutterRight, lineBounds.top, Math.max(getWidth(), layout.getWidth() + getPaddingLeft()),
                            lineBounds.bottom, activeRowPaint);
                }
            }

            // 2. 先绘制正文内容
            super.onDraw(canvas);

            // 3. 覆盖绘制左侧固定行号栏背景与分割线
            int topVisible = Math.max(0, CodeEditView.this.getScrollY() - MtTheme.dp(getContext(), 32));
            int bottomVisible = Math.min(getHeight(),
                    CodeEditView.this.getScrollY() + CodeEditView.this.getHeight() + MtTheme.dp(getContext(), 32));
            canvas.drawRect(gutterLeft, 0, gutterRight, Math.max(getHeight(), bottomVisible), gutterBgPaint);
            canvas.drawLine(gutterRight, 0, gutterRight, Math.max(getHeight(), bottomVisible), gutterLinePaint);

            if (layout == null || text == null) return;

            // 4. 仅遍历可见垂直区域绘制逻辑行号（自动折行续行不重复绘号）
            int firstVLine = layout.getLineForVertical(Math.max(0, topVisible - getPaddingTop()));
            int lastVLine = layout.getLineForVertical(Math.max(0, bottomVisible - getPaddingTop()));
            float numX = gutterRight - MtTheme.dp(getContext(), 6);

            for (int vLine = firstVLine; vLine <= lastVLine; vLine++) {
                int lineStart = layout.getLineStart(vLine);
                if (lineStart == 0 || text.charAt(lineStart - 1) == '\n') {
                    int logicalNum = logicalLineForOffset(lineStart);
                    int baseline = getLineBounds(vLine, lineBounds);
                    canvas.drawText(Integer.toString(logicalNum), numX, baseline, lineNumPaint);
                }
            }
        }
    }
}
