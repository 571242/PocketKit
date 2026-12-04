package cn.xianhua.pocketkit.mtkit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.Locale;

/**
 * 纯 Canvas 高性能十六进制三栏对齐网格视图（8 位偏移 + 16 列 Hex + 16 列 ASCII）。
 * 支持点选任意字节、高亮搜索命中区间、脏字节橙色标记以及高/低半字节编辑焦点指示。
 */
final class HexGridView extends View {
    static final int BYTES_PER_ROW = 16;

    interface OnByteSelectedListener {
        void onByteSelected(long absoluteOffset);
    }

    private final MtTheme theme;
    private final Paint offsetPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hexPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint asciiPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF highlightRect = new RectF();

    private HexBuffer buffer;
    private long pageStartOffset = 0L;
    private byte[] pageData = new byte[0];
    private long selectedOffset = -1L;
    private long searchHighlightStart = -1L;
    private int searchHighlightLen = 0;
    private boolean editingLowNibble = false;
    private OnByteSelectedListener selectionListener;

    private float rowHeight;
    private float headerHeight;
    private float textBaselineOffset;
    private float padH;
    private float offsetColX;
    private float hexStartX;
    private float hexCellW;
    private float hexMidGap;
    private float asciiStartX;
    private float asciiCharW;

    HexGridView(Context context, MtTheme theme) {
        super(context);
        this.theme = theme;
        setBackgroundColor(theme.base);

        float sp = context.getResources().getDisplayMetrics().scaledDensity;
        float dp = context.getResources().getDisplayMetrics().density;
        float fontSize = 11.5f * sp;

        Typeface mono = Typeface.MONOSPACE;
        offsetPaint.setTypeface(mono);
        offsetPaint.setTextSize(fontSize);
        offsetPaint.setColor(theme.hexOffset);

        hexPaint.setTypeface(mono);
        hexPaint.setTextSize(fontSize);
        hexPaint.setColor(theme.ink);

        asciiPaint.setTypeface(mono);
        asciiPaint.setTextSize(fontSize);
        asciiPaint.setColor(theme.hexAscii);

        linePaint.setColor(theme.outline);
        linePaint.setStrokeWidth(Math.max(1f, dp * 0.75f));

        Paint.FontMetrics fm = hexPaint.getFontMetrics();
        float textH = fm.descent - fm.ascent;
        this.rowHeight = Math.max(textH + 10f * dp, 26f * dp);
        this.headerHeight = Math.max(textH + 8f * dp, 24f * dp);
        this.textBaselineOffset = (rowHeight - textH) / 2f - fm.ascent;
        this.padH = 8f * dp;
    }

    void setOnByteSelectedListener(OnByteSelectedListener listener) {
        this.selectionListener = listener;
    }

    void bindPage(HexBuffer buffer, long pageStartOffset, byte[] data) {
        this.buffer = buffer;
        this.pageStartOffset = Math.max(0L, pageStartOffset);
        this.pageData = data == null ? new byte[0] : data;
        requestLayout();
        invalidate();
    }

    void setSelectedOffset(long offset, boolean lowNibble) {
        this.selectedOffset = offset;
        this.editingLowNibble = lowNibble;
        invalidate();
    }

    void setSearchHighlight(long start, int length) {
        this.searchHighlightStart = start;
        this.searchHighlightLen = Math.max(0, length);
        invalidate();
    }

    /** 根据选中偏移返回视图内垂直像素位置，便于外部 ScrollView 自动滚动定位 */
    int getRowTopForOffset(long offset) {
        if (offset < pageStartOffset || offset >= pageStartOffset + pageData.length) {
            return 0;
        }
        int row = (int) ((offset - pageStartOffset) / BYTES_PER_ROW);
        return (int) (headerHeight + row * rowHeight);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        if (width <= 0) {
            width = getResources().getDisplayMetrics().widthPixels;
        }
        computeColumns(width);
        int rows = Math.max(1, (pageData.length + BYTES_PER_ROW - 1) / BYTES_PER_ROW);
        int height = (int) Math.ceil(headerHeight + rows * rowHeight + padH * 2f);
        setMeasuredDimension(width, height);
    }

    private void computeColumns(int viewWidth) {
        float dp = getResources().getDisplayMetrics().density;
        // 动态微调字号，保证窄屏手机也能清晰完整容纳 8位偏移 + 16列Hex + 16列ASCII
        float sp = getResources().getDisplayMetrics().scaledDensity;
        float targetSize = 11.5f * sp;
        for (int attempt = 0; attempt < 6; attempt++) {
            offsetPaint.setTextSize(targetSize);
            hexPaint.setTextSize(targetSize);
            asciiPaint.setTextSize(targetSize);
            float charW = hexPaint.measureText("0");
            float needed = padH * 2f + charW * 8f + 8f * dp
                    + (charW * 2.45f) * 16f + 6f * dp
                    + 8f * dp + charW * 16f;
            if (needed <= viewWidth || targetSize <= 8.5f * sp) {
                break;
            }
            targetSize -= 0.6f * sp;
        }
        Paint.FontMetrics fm = hexPaint.getFontMetrics();
        float textH = fm.descent - fm.ascent;
        rowHeight = Math.max(textH + 10f * dp, 24f * dp);
        headerHeight = Math.max(textH + 8f * dp, 22f * dp);
        textBaselineOffset = (rowHeight - textH) / 2f - fm.ascent;

        float charW = hexPaint.measureText("0");
        offsetColX = padH;
        float offsetColW = charW * 8.2f;
        hexStartX = offsetColX + offsetColW + 6f * dp;
        hexMidGap = 5f * dp;
        asciiCharW = charW * 1.02f;
        float asciiBlockW = asciiCharW * 16f;
        float availForHex = viewWidth - padH - asciiBlockW - 8f * dp - hexStartX - hexMidGap;
        hexCellW = Math.max(charW * 2.15f, availForHex / 16f);
        asciiStartX = hexStartX + hexCellW * 16f + hexMidGap + 6f * dp;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth();
        if (width <= 0) return;

        // 1. 顶部列头（00..0F 索引）
        bgPaint.setColor(theme.gutterBg);
        canvas.drawRect(0, 0, width, headerHeight, bgPaint);
        float headerBaseline = (headerHeight - (hexPaint.descent() - hexPaint.ascent())) / 2f - hexPaint.ascent();
        offsetPaint.setColor(theme.muted);
        canvas.drawText("OFFSET", offsetColX, headerBaseline, offsetPaint);
        offsetPaint.setColor(theme.hexOffset);
        hexPaint.setColor(theme.muted);
        for (int col = 0; col < BYTES_PER_ROW; col++) {
            float cx = colX(col);
            canvas.drawText(String.format(Locale.ROOT, "%02X", col), cx, headerBaseline, hexPaint);
        }
        canvas.drawText("ASCII", asciiStartX, headerBaseline, hexPaint);
        canvas.drawLine(0, headerHeight, width, headerHeight, linePaint);

        if (pageData.length == 0) {
            hexPaint.setColor(theme.muted);
            canvas.drawText("当前文件为空（0 字节）", offsetColX, headerHeight + textBaselineOffset, hexPaint);
            return;
        }

        // 2. 逐行渲染偏移、16 列 Hex、16 列 ASCII
        int rows = (pageData.length + BYTES_PER_ROW - 1) / BYTES_PER_ROW;
        float dp = getResources().getDisplayMetrics().density;
        float radius = 4f * dp;

        for (int r = 0; r < rows; r++) {
            float top = headerHeight + r * rowHeight;
            float baseline = top + textBaselineOffset;
            long rowOffset = pageStartOffset + (long) r * BYTES_PER_ROW;

            if ((r & 1) == 1) {
                bgPaint.setColor(theme.dark ? 0x12FFFFFF : 0x09000000);
                canvas.drawRect(0, top, width, top + rowHeight, bgPaint);
            }

            // 偏移地址
            canvas.drawText(String.format(Locale.ROOT, "%08X", rowOffset), offsetColX, baseline, offsetPaint);

            // 分隔竖线
            canvas.drawLine(hexStartX - 3f * dp, top, hexStartX - 3f * dp, top + rowHeight, linePaint);
            canvas.drawLine(asciiStartX - 3f * dp, top, asciiStartX - 3f * dp, top + rowHeight, linePaint);

            for (int c = 0; c < BYTES_PER_ROW; c++) {
                int idx = r * BYTES_PER_ROW + c;
                if (idx >= pageData.length) break;
                long absOff = pageStartOffset + idx;
                int b = pageData[idx] & 0xFF;
                boolean dirty = buffer != null && buffer.isByteDirty(absOff);
                boolean selected = absOff == selectedOffset;
                boolean searchHit = searchHighlightLen > 0
                        && absOff >= searchHighlightStart
                        && absOff < searchHighlightStart + searchHighlightLen;

                float hx = colX(c);
                float ax = asciiStartX + c * asciiCharW;

                if (selected) {
                    bgPaint.setColor(theme.hexSelectedBg);
                    highlightRect.set(hx - 2f, top + 2f, hx + hexCellW - 2f, top + rowHeight - 2f);
                    canvas.drawRoundRect(highlightRect, radius, radius, bgPaint);
                    highlightRect.set(ax - 1f, top + 2f, ax + asciiCharW + 1f, top + rowHeight - 2f);
                    canvas.drawRoundRect(highlightRect, radius, radius, bgPaint);
                    if (editingLowNibble) {
                        bgPaint.setColor(theme.accent);
                        canvas.drawRect(hx + hexPaint.measureText("0"), top + rowHeight - 3f * dp,
                                hx + hexPaint.measureText("00"), top + rowHeight - 1f * dp, bgPaint);
                    }
                } else if (searchHit) {
                    bgPaint.setColor(theme.searchHitBg);
                    highlightRect.set(hx - 2f, top + 2f, hx + hexCellW - 2f, top + rowHeight - 2f);
                    canvas.drawRoundRect(highlightRect, radius, radius, bgPaint);
                    highlightRect.set(ax - 1f, top + 2f, ax + asciiCharW + 1f, top + rowHeight - 2f);
                    canvas.drawRoundRect(highlightRect, radius, radius, bgPaint);
                }

                // Hex 文本颜色：脏字节橙红、0x00 弱化、普通高亮
                if (dirty) {
                    hexPaint.setColor(theme.hexDirty);
                    asciiPaint.setColor(theme.hexDirty);
                } else if (b == 0) {
                    hexPaint.setColor(theme.hexZero);
                    asciiPaint.setColor(theme.hexZero);
                } else {
                    hexPaint.setColor(theme.ink);
                    asciiPaint.setColor(theme.hexAscii);
                }

                canvas.drawText(String.format(Locale.ROOT, "%02X", b), hx, baseline, hexPaint);
                char ch = (b >= 32 && b < 127) ? (char) b : '.';
                canvas.drawText(String.valueOf(ch), ax, baseline, asciiPaint);
            }
        }
    }

    private float colX(int col) {
        return hexStartX + col * hexCellW + (col >= 8 ? hexMidGap : 0f);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_UP) {
            float x = event.getX();
            float y = event.getY();
            if (y > headerHeight && pageData.length > 0) {
                int row = (int) ((y - headerHeight) / rowHeight);
                int col = resolveColumn(x);
                if (row >= 0 && col >= 0 && col < BYTES_PER_ROW) {
                    int idx = row * BYTES_PER_ROW + col;
                    if (idx >= 0 && idx < pageData.length) {
                        long absOff = pageStartOffset + idx;
                        selectedOffset = absOff;
                        editingLowNibble = false;
                        invalidate();
                        if (selectionListener != null) {
                            selectionListener.onByteSelected(absOff);
                        }
                        performClick();
                        return true;
                    }
                }
            }
        }
        return true;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private int resolveColumn(float x) {
        if (x >= hexStartX && x < asciiStartX) {
            float rel = x - hexStartX;
            float firstHalf = 8 * hexCellW;
            if (rel < firstHalf) {
                return Math.min(7, Math.max(0, (int) (rel / hexCellW)));
            }
            float secondRel = rel - firstHalf - hexMidGap;
            if (secondRel >= 0) {
                return Math.min(15, 8 + (int) (secondRel / hexCellW));
            }
            return 7;
        }
        if (x >= asciiStartX) {
            int col = (int) ((x - asciiStartX) / asciiCharW);
            return Math.min(15, Math.max(0, col));
        }
        return -1;
    }
}
