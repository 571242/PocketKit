package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import cn.xianhua.pocketkit.idphoto.IdPhotoBackgroundReplacer;
import cn.xianhua.pocketkit.idphoto.IdPhotoCropView;
import cn.xianhua.pocketkit.idphoto.IdPhotoLayoutMath;
import cn.xianhua.pocketkit.idphoto.IdPhotoSheetView;
import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.ImageIo;
import cn.xianhua.pocketkit.media.MediaIo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dedicated offline ID photo studio: standard 300 DPI size presets, interactive pan-and-zoom
 * framing with head-and-shoulder guides, optional pure-Java edge flood-fill background color
 * replacement, live 4R (6-inch) print-sheet preview, and SAF JPG/PNG export.
 */
public final class IdPhotoActivity extends Activity {
    private static final int TAB_CROP = 0;
    private static final int TAB_SHEET = 1;

    private static final int REQ_PICK_PHOTO = 9401;
    private static final int REQ_SAVE_FILE = 9402;

    private static final int PREVIEW_MAX_DIM = 960;
    private static final int JPEG_QUALITY = 95;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger bgSeq = new AtomicInteger();
    private final AtomicInteger sheetSeq = new AtomicInteger();

    private ToolUi.Palette palette;
    private int lastNightMode;
    private int ink, muted, accent, surface, base, outline;
    private boolean dark;
    private LinearLayout root;
    private final java.util.List<View> surfacePanels = new java.util.ArrayList<>();
    private final java.util.List<TextView> inkTexts = new java.util.ArrayList<>();
    private final java.util.List<TextView> mutedTexts = new java.util.ArrayList<>();
    private final java.util.LinkedHashMap<Button, Boolean> buttonPrimaryStates = new java.util.LinkedHashMap<>();
    private final java.util.List<Spinner> themedSpinners = new java.util.ArrayList<>();

    private final Button[] tabBtns = new Button[2];
    private final View[] tabPanels = new View[2];
    private int currentTab = TAB_CROP;

    // --- Tab 1: Crop & Background ---
    private IdPhotoCropView cropView;
    private TextView cropHint;
    private TextView tolLabel;
    private TextView bgNote;
    private LinearLayout tolRow;
    private final Button[] bgBtns = new Button[4];
    private IdPhotoLayoutMath.Preset currentPreset = IdPhotoLayoutMath.PRESETS.get(0);
    private int bgMode = IdPhotoBackgroundReplacer.BG_ORIGINAL;
    private int bgTolerance = 28;

    // --- Tab 2: 4R Print Sheet ---
    private IdPhotoSheetView sheetView;
    private TextView sheetInfo;
    private TextView gapLabel;
    private boolean showCutLines = true;
    private int sheetGapPx = IdPhotoLayoutMath.DEFAULT_SHEET_GAP_PX;

    // --- Bitmaps & Export State (mutated on UI thread unless noted) ---
    private Bitmap fullSourceBitmap;
    private Bitmap workSourceBitmap;
    private int[] workSourcePixels;
    private int workW, workH;
    private Bitmap workPreviewBitmap;
    private Bitmap croppedTileBitmap;

    private File preparedExport;
    private String preparedTitle;

    public static boolean supports(String id) {
        return "I04".equals(id);
    }

    public static String limitation(String id) {
        return "纯本机离线证件照制作：支持 300 DPI 标准尺寸裁剪、人像头肩辅助线、纯色边缘泛洪换底（白/蓝/红）与 4R（6寸）排版导出，不上传照片且不修改原图。换底算法为离线边缘泛洪，在纯色/均匀背景上效果最佳；复杂杂乱背景或发丝与背景接近时边缘精度有限，建议使用「原底」。";
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Configuration config = getResources().getConfiguration();
        lastNightMode = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        applyPaletteTokens(ToolUi.Palette.from(config));
        buildUi();
        switchTab(TAB_CROP);
        updateCropHint();
        updateSheetHeader();
    }

    private void applyPaletteTokens(ToolUi.Palette next) {
        palette = next;
        dark = next.dark;
        ink = next.ink;
        muted = next.muted;
        accent = next.accent;
        surface = next.surface;
        base = next.base;
        outline = next.outline;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig == null) return;
        int nightMode = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (nightMode == lastNightMode) return;
        lastNightMode = nightMode;
        applyPaletteTokens(ToolUi.Palette.from(newConfig));
        applyThemeToViews();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !palette.dark);
        }
    }

    private void applyThemeToViews() {
        if (root != null) root.setBackgroundColor(base);
        for (View panel : surfacePanels) panel.setBackgroundColor(surface);
        for (TextView tv : inkTexts) tv.setTextColor(ink);
        for (TextView tv : mutedTexts) tv.setTextColor(muted);
        for (java.util.Map.Entry<Button, Boolean> entry : buttonPrimaryStates.entrySet()) {
            applyButtonStyle(entry.getKey(), Boolean.TRUE.equals(entry.getValue()));
        }
        for (Spinner spinner : themedSpinners) {
            spinner.setBackground(ToolUi.ripple(this, surface, dp(10), outline, dp(1)));
            if (spinner.getAdapter() instanceof ArrayAdapter<?>) {
                ((ArrayAdapter<?>) spinner.getAdapter()).notifyDataSetChanged();
            }
        }
    }

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(base);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets edge = WindowInsetsHelper.edgeInsets(insets, false);
            v.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }

        // Header
        LinearLayout header = row();
        header.setPadding(dp(8), dp(2), dp(8), dp(2));
        Button back = btn("返回", false);
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(60), dp(44)));

        TextView title = new TextView(this);
        ToolUi.text(title, ink, 18);
        inkTexts.add(title);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setText("证件照制作");
        title.setPadding(dp(8), 0, dp(8), 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        Button pick = btn("选择照片", true);
        pick.setOnClickListener(v -> pickPhoto());
        header.addView(pick, new LinearLayout.LayoutParams(dp(84), dp(42)));
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(50)));

        // Tabs
        LinearLayout tabs = row();
        tabs.setPadding(dp(8), dp(2), dp(8), dp(6));
        String[] tabNames = {"人像裁剪", "6寸排版 (4R)"};
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            Button b = btn(tabNames[i], false);
            b.setOnClickListener(v -> switchTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1);
            if (i > 0) lp.leftMargin = dp(6);
            tabs.addView(b, lp);
            tabBtns[i] = b;
        }
        root.addView(tabs);

        tabPanels[TAB_CROP] = buildCropTab();
        tabPanels[TAB_SHEET] = buildSheetTab();
        for (View panel : tabPanels) {
            root.addView(panel, new LinearLayout.LayoutParams(-1, 0, 1));
        }

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
        }
        root.requestApplyInsets();
    }

    private View buildCropTab() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        cropHint = label("", muted, 12);
        cropHint.setPadding(dp(12), 0, dp(12), dp(4));
        container.addView(cropHint);

        cropView = new IdPhotoCropView(this);
        cropView.setPreset(currentPreset);
        cropView.setListener(state -> {
            if (currentTab == TAB_SHEET) {
                refreshSheetPreview();
            }
        });
        container.addView(cropView, new LinearLayout.LayoutParams(-1, 0, 1));

        ScrollView ctrlScroll = new ScrollView(this);
        ctrlScroll.setBackgroundColor(surface);
        surfacePanels.add(ctrlScroll);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(8), dp(10), dp(10));
        ctrlScroll.addView(panel);

        // Preset selector row
        LinearLayout presetRow = row();
        TextView presetLbl = label("尺寸规格", ink, 12.5f);
        presetRow.addView(presetLbl, new LinearLayout.LayoutParams(dp(64), -2));

        List<IdPhotoLayoutMath.Preset> presets = IdPhotoLayoutMath.PRESETS;
        String[] presetLabels = new String[presets.size()];
        for (int i = 0; i < presets.size(); i++) {
            presetLabels[i] = presets.get(i).displayLabel();
        }
        Spinner presetSpinner = compactSpinner(presetLabels);
        presetSpinner.setOnItemSelectedListener(onSelect(pos -> {
            if (pos >= 0 && pos < presets.size()) {
                currentPreset = presets.get(pos);
                cropView.setPreset(currentPreset);
                updateCropHint();
                updateSheetHeader();
                if (fullSourceBitmap != null) {
                    refreshSheetPreview();
                }
            }
        }));
        presetRow.addView(presetSpinner, new LinearLayout.LayoutParams(0, dp(38), 1));
        panel.addView(presetRow);

        // Guide toggle & reset row
        LinearLayout guideRow = row();
        guideRow.setPadding(0, dp(6), 0, 0);
        CheckBox guideBox = check("显示头肩辅助线", true, checked -> cropView.setShowGuides(checked));
        guideRow.addView(guideBox, new LinearLayout.LayoutParams(0, -2, 1));
        Button resetBtn = btn("重置构图", false);
        resetBtn.setOnClickListener(v -> cropView.resetCrop());
        guideRow.addView(resetBtn, new LinearLayout.LayoutParams(dp(84), dp(34)));
        panel.addView(guideRow);

        // Background replacement chips
        LinearLayout bgRow = row();
        bgRow.setPadding(0, dp(6), 0, 0);
        TextView bgLbl = label("换底色", ink, 12.5f);
        bgRow.addView(bgLbl, new LinearLayout.LayoutParams(dp(56), -2));
        String[] bgNames = {"原底", "纯白", "证件蓝", "证件红"};
        for (int i = 0; i < 4; i++) {
            final int mode = i;
            Button b = btn(bgNames[i], mode == bgMode);
            b.setOnClickListener(v -> selectBgMode(mode));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(34), 1);
            if (i > 0) lp.leftMargin = dp(4);
            bgRow.addView(b, lp);
            bgBtns[i] = b;
        }
        panel.addView(bgRow);

        // Tolerance slider (shown when bg replacement is active)
        tolRow = sliderRow("边缘容差", bgTolerance, 100, val -> {
            bgTolerance = val;
            tolLabel.setText("边缘容差 " + val);
            recomputeBackgroundPreview();
        });
        tolLabel = (TextView) tolRow.getChildAt(0);
        tolRow.setVisibility(View.GONE);
        panel.addView(tolRow);

        bgNote = label("离线边缘泛洪换底：纯色/均匀背景效果最佳，复杂背景建议使用「原底」。", muted, 11);
        bgNote.setPadding(0, dp(3), 0, 0);
        bgNote.setVisibility(View.GONE);
        panel.addView(bgNote);

        // Single-photo export buttons
        LinearLayout exportRow = row();
        exportRow.setPadding(0, dp(8), 0, 0);
        weighted(exportRow, "导出单张 JPG", true, () -> exportSinglePhoto(false));
        weighted(exportRow, "导出单张 PNG", false, () -> exportSinglePhoto(true));
        panel.addView(exportRow);

        container.addView(ctrlScroll, new LinearLayout.LayoutParams(-1, -2));
        return container;
    }

    private View buildSheetTab() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        sheetInfo = label("", muted, 12);
        sheetInfo.setPadding(dp(12), 0, dp(12), dp(4));
        container.addView(sheetInfo);

        sheetView = new IdPhotoSheetView(this);
        container.addView(sheetView, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(surface);
        surfacePanels.add(panel);
        panel.setPadding(dp(10), dp(8), dp(10), dp(10));

        LinearLayout optRow = row();
        CheckBox cutBox = check("显示裁剪虚线", showCutLines, checked -> {
            showCutLines = checked;
            sheetView.setShowCutLines(checked);
        });
        optRow.addView(cutBox, new LinearLayout.LayoutParams(0, -2, 1));
        panel.addView(optRow);

        LinearLayout gapRow = sliderRow("照片间距", sheetGapPx, 48, val -> {
            sheetGapPx = val;
            gapLabel.setText("照片间距 " + val);
            updateSheetHeader();
            sheetView.setPreview(croppedTileBitmap, currentSheetLayout(), showCutLines);
        });
        gapLabel = (TextView) gapRow.getChildAt(0);
        panel.addView(gapRow);

        LinearLayout exportRow = row();
        exportRow.setPadding(0, dp(8), 0, 0);
        weighted(exportRow, "导出 4R 排版 JPG", true, () -> exportPrintSheet(false));
        weighted(exportRow, "导出 4R 排版 PNG", false, () -> exportPrintSheet(true));
        panel.addView(exportRow);

        container.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        return container;
    }

    private void switchTab(int tab) {
        currentTab = tab;
        for (int i = 0; i < 2; i++) {
            tabPanels[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
            styleButton(tabBtns[i], i == tab);
        }
        if (tab == TAB_SHEET) {
            updateSheetHeader();
            refreshSheetPreview();
        }
    }

    private void selectBgMode(int mode) {
        bgMode = mode;
        for (int i = 0; i < bgBtns.length; i++) {
            styleButton(bgBtns[i], i == mode);
        }
        boolean replacing = mode != IdPhotoBackgroundReplacer.BG_ORIGINAL;
        tolRow.setVisibility(replacing ? View.VISIBLE : View.GONE);
        bgNote.setVisibility(replacing ? View.VISIBLE : View.GONE);
        recomputeBackgroundPreview();
    }

    private void updateCropHint() {
        cropHint.setText(String.format(Locale.ROOT,
                "300 DPI · %s · 单指拖动位置，双指缩放对齐头肩辅助线",
                currentPreset.displayLabel()));
    }

    private IdPhotoLayoutMath.PrintSheetLayout currentSheetLayout() {
        return IdPhotoLayoutMath.compute4RLayout(
                currentPreset, IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX, sheetGapPx);
    }

    private void updateSheetHeader() {
        IdPhotoLayoutMath.PrintSheetLayout layout = currentSheetLayout();
        String rotTag = layout.rotated ? " · 自动旋转90°" : "";
        sheetInfo.setText(String.format(Locale.ROOT,
                "4R / 6寸相纸 (%d×%dpx @300DPI) · %s · 共 %d 张 (%d列×%d行)%s",
                layout.sheetWidth, layout.sheetHeight, currentPreset.name,
                layout.count(), layout.cols, layout.rows, rotTag));
    }

    // ------------------------------------------------------------ Photo Loading & Processing

    private void pickPhoto() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_PICK_PHOTO);
        } catch (RuntimeException ex) {
            toast("没有可用的图片选择器");
        }
    }

    private void loadPhoto(Uri uri) {
        toast("正在载入照片…");
        worker.execute(() -> {
            Bitmap decoded = null;
            Bitmap previewSrc = null;
            try {
                decoded = ImageIo.decode(this, uri, ImageIo.DEFAULT_MAX_PIXELS, true, false, new Cancel());
                int sw = decoded.getWidth();
                int sh = decoded.getHeight();
                int maxDim = Math.max(sw, sh);
                if (maxDim > PREVIEW_MAX_DIM) {
                    float scale = PREVIEW_MAX_DIM / (float) maxDim;
                    int pw = Math.max(1, Math.round(sw * scale));
                    int ph = Math.max(1, Math.round(sh * scale));
                    previewSrc = Bitmap.createScaledBitmap(decoded, pw, ph, true);
                } else {
                    previewSrc = decoded.copy(Bitmap.Config.ARGB_8888, false);
                }
                int pw = previewSrc.getWidth();
                int ph = previewSrc.getHeight();
                int[] pixels = new int[pw * ph];
                previewSrc.getPixels(pixels, 0, pw, 0, 0, pw, ph);

                final Bitmap finalDecoded = decoded;
                final Bitmap finalPreviewSrc = previewSrc;
                decoded = null;
                previewSrc = null;

                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        recycleSafely(finalDecoded);
                        recycleSafely(finalPreviewSrc);
                        return;
                    }
                    Bitmap oldFull = fullSourceBitmap;
                    Bitmap oldWorkSrc = workSourceBitmap;
                    Bitmap oldWorkPreview = workPreviewBitmap;

                    fullSourceBitmap = finalDecoded;
                    workSourceBitmap = finalPreviewSrc;
                    workSourcePixels = pixels;
                    workW = pw;
                    workH = ph;
                    workPreviewBitmap = null;

                    cropView.setBitmap(workSourceBitmap, true);
                    recycleOnWorker(oldFull);
                    recycleSafely(oldWorkSrc);
                    recycleSafely(oldWorkPreview);

                    if (bgMode != IdPhotoBackgroundReplacer.BG_ORIGINAL) {
                        recomputeBackgroundPreview();
                    }
                    if (currentTab == TAB_SHEET) {
                        refreshSheetPreview();
                    }
                });
            } catch (Throwable ex) {
                recycleSafely(decoded);
                recycleSafely(previewSrc);
                reportError(ex);
            }
        });
    }

    private void recomputeBackgroundPreview() {
        if (workSourceBitmap == null || workSourcePixels == null) return;
        int token = bgSeq.incrementAndGet();
        final int mode = bgMode;
        final int tol = bgTolerance;
        if (mode == IdPhotoBackgroundReplacer.BG_ORIGINAL) {
            Bitmap oldPreview = workPreviewBitmap;
            workPreviewBitmap = null;
            cropView.setBitmap(workSourceBitmap, false);
            recycleSafely(oldPreview);
            if (currentTab == TAB_SHEET) refreshSheetPreview();
            return;
        }
        final int[] srcPixels = workSourcePixels;
        final int w = workW;
        final int h = workH;
        final int argb = IdPhotoBackgroundReplacer.backgroundArgb(mode);
        worker.execute(() -> {
            if (token != bgSeq.get()) return;
            Bitmap rendered = null;
            try {
                int[] outPixels = IdPhotoBackgroundReplacer.replaceBackground(srcPixels, w, h, argb, tol);
                if (token != bgSeq.get()) return;
                rendered = Bitmap.createBitmap(outPixels, w, h, Bitmap.Config.ARGB_8888);
                final Bitmap ready = rendered;
                rendered = null;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || token != bgSeq.get()) {
                        recycleSafely(ready);
                        return;
                    }
                    Bitmap oldPreview = workPreviewBitmap;
                    workPreviewBitmap = ready;
                    cropView.setBitmap(workPreviewBitmap, false);
                    recycleSafely(oldPreview);
                    if (currentTab == TAB_SHEET) refreshSheetPreview();
                });
            } catch (Throwable ex) {
                recycleSafely(rendered);
                reportError(ex);
            }
        });
    }

    private void refreshSheetPreview() {
        final Bitmap src = fullSourceBitmap;
        if (src == null || src.isRecycled()) {
            sheetView.setPreview(null, currentSheetLayout(), showCutLines);
            return;
        }
        int token = sheetSeq.incrementAndGet();
        final IdPhotoLayoutMath.Preset preset = currentPreset;
        final IdPhotoLayoutMath.CropState state = cropView.getCropState();
        final int mode = bgMode;
        final int tol = bgTolerance;
        final IdPhotoLayoutMath.PrintSheetLayout layout = currentSheetLayout();

        worker.execute(() -> {
            if (token != sheetSeq.get()) return;
            Bitmap tile = null;
            try {
                tile = renderCroppedIdPhoto(src, preset, state, mode, tol);
                if (token != sheetSeq.get()) {
                    recycleSafely(tile);
                    return;
                }
                final Bitmap ready = tile;
                tile = null;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || token != sheetSeq.get()) {
                        recycleSafely(ready);
                        return;
                    }
                    Bitmap oldTile = croppedTileBitmap;
                    croppedTileBitmap = ready;
                    sheetView.setPreview(croppedTileBitmap, layout, showCutLines);
                    recycleSafely(oldTile);
                });
            } catch (Throwable ex) {
                recycleSafely(tile);
                reportError(ex);
            }
        });
    }

    // ------------------------------------------------------------ Rendering & SAF Export

    private Bitmap renderCroppedIdPhoto(Bitmap src, IdPhotoLayoutMath.Preset preset,
                                        IdPhotoLayoutMath.CropState state,
                                        int mode, int tol) {
        int outW = preset.widthPx;
        int outH = preset.heightPx;
        IdPhotoLayoutMath.CropRect rect = IdPhotoLayoutMath.computeCropRect(
                src.getWidth(), src.getHeight(), preset.aspectRatio(), state);

        Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(Color.WHITE);

        Rect srcRect = new Rect(
                Math.max(0, Math.round(rect.left)),
                Math.max(0, Math.round(rect.top)),
                Math.min(src.getWidth(), Math.max(1, Math.round(rect.right))),
                Math.min(src.getHeight(), Math.max(1, Math.round(rect.bottom))));
        RectF dstRect = new RectF(0, 0, outW, outH);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        canvas.drawBitmap(src, srcRect, dstRect, paint);

        if (mode != IdPhotoBackgroundReplacer.BG_ORIGINAL) {
            int[] pixels = new int[outW * outH];
            out.getPixels(pixels, 0, outW, 0, 0, outW, outH);
            int[] replaced = IdPhotoBackgroundReplacer.replaceBackground(
                    pixels, outW, outH, IdPhotoBackgroundReplacer.backgroundArgb(mode), tol);
            out.setPixels(replaced, 0, outW, 0, 0, outW, outH);
        }
        return out;
    }

    private Bitmap render4RPrintSheet(Bitmap tile, IdPhotoLayoutMath.PrintSheetLayout layout,
                                      boolean drawCutLines) {
        Bitmap sheet = Bitmap.createBitmap(layout.sheetWidth, layout.sheetHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(sheet);
        canvas.drawColor(Color.WHITE);

        Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        Paint cutPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        cutPaint.setColor(Color.parseColor("#94A3B8"));
        cutPaint.setStyle(Paint.Style.STROKE);
        cutPaint.setStrokeWidth(2f);
        cutPaint.setPathEffect(new DashPathEffect(new float[]{12f, 8f}, 0f));

        Matrix m = new Matrix();
        for (IdPhotoLayoutMath.TileRect t : layout.tiles) {
            RectF dst = new RectF(t.left, t.top, t.right, t.bottom);
            if (!layout.rotated) {
                canvas.drawBitmap(tile, null, dst, bmpPaint);
            } else {
                m.reset();
                int bw = Math.max(1, tile.getWidth());
                int bh = Math.max(1, tile.getHeight());
                m.postRotate(90f);
                m.postTranslate(bh, 0f);
                m.postScale(dst.width() / bh, dst.height() / bw);
                m.postTranslate(dst.left, dst.top);
                canvas.drawBitmap(tile, m, bmpPaint);
            }
            if (drawCutLines) {
                canvas.drawRect(dst, cutPaint);
            }
        }
        return sheet;
    }

    private void exportSinglePhoto(boolean png) {
        final Bitmap src = fullSourceBitmap;
        if (src == null || src.isRecycled()) {
            toast("请先选择一张人像照片");
            return;
        }
        final IdPhotoLayoutMath.Preset preset = currentPreset;
        final IdPhotoLayoutMath.CropState state = cropView.getCropState();
        final int mode = bgMode;
        final int tol = bgTolerance;
        toast("正在生成 300 DPI 证件照…");

        worker.execute(() -> {
            Bitmap rendered = null;
            File tmp = null;
            try {
                rendered = renderCroppedIdPhoto(src, preset, state, mode, tol);
                tmp = writeBitmapToScratch(rendered, png);
                String ext = png ? "png" : "jpg";
                String mime = png ? "image/png" : "image/jpeg";
                String filename = String.format(Locale.ROOT, "证件照_%s_%dx%d.%s",
                        preset.id, preset.widthPx, preset.heightPx, ext);
                launchSafSave(tmp, mime, filename);
                tmp = null;
            } catch (Throwable ex) {
                if (tmp != null) tmp.delete();
                reportError(ex);
            } finally {
                recycleSafely(rendered);
            }
        });
    }

    private void exportPrintSheet(boolean png) {
        final Bitmap src = fullSourceBitmap;
        if (src == null || src.isRecycled()) {
            toast("请先在「人像裁剪」中选择一张照片");
            return;
        }
        final IdPhotoLayoutMath.Preset preset = currentPreset;
        final IdPhotoLayoutMath.CropState state = cropView.getCropState();
        final int mode = bgMode;
        final int tol = bgTolerance;
        final IdPhotoLayoutMath.PrintSheetLayout layout = currentSheetLayout();
        final boolean cut = showCutLines;
        toast("正在生成 4R (1205×1795) 排版图…");

        worker.execute(() -> {
            Bitmap tile = null;
            Bitmap sheet = null;
            File tmp = null;
            try {
                tile = renderCroppedIdPhoto(src, preset, state, mode, tol);
                sheet = render4RPrintSheet(tile, layout, cut);
                tmp = writeBitmapToScratch(sheet, png);
                String ext = png ? "png" : "jpg";
                String mime = png ? "image/png" : "image/jpeg";
                String filename = String.format(Locale.ROOT, "证件照_6寸排版_%s_%dx%d.%s",
                        preset.id, layout.sheetWidth, layout.sheetHeight, ext);
                launchSafSave(tmp, mime, filename);
                tmp = null;
            } catch (Throwable ex) {
                if (tmp != null) tmp.delete();
                reportError(ex);
            } finally {
                recycleSafely(tile);
                recycleSafely(sheet);
            }
        });
    }

    private File writeBitmapToScratch(Bitmap bmp, boolean png) throws IOException {
        File tmp = MediaIo.scratch(this, png ? ".png" : ".jpg");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            Bitmap.CompressFormat fmt = png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
            int quality = png ? 100 : JPEG_QUALITY;
            if (!bmp.compress(fmt, quality, fos)) {
                throw new IOException("图片编码失败");
            }
            fos.flush();
        }
        return tmp;
    }

    private void launchSafSave(File tmp, String mime, String filename) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                tmp.delete();
                return;
            }
            discardPreparedExport();
            preparedExport = tmp;
            preparedTitle = filename;
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_TITLE, filename);
            try {
                startActivityForResult(intent, REQ_SAVE_FILE);
            } catch (RuntimeException ex) {
                discardPreparedExport();
                toast("没有可用的文件保存器");
            }
        });
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) {
            if (request == REQ_SAVE_FILE) discardPreparedExport();
            return;
        }
        Uri uri = data.getData();
        if (request == REQ_PICK_PHOTO) {
            loadPhoto(uri);
        } else if (request == REQ_SAVE_FILE) {
            File file = preparedExport;
            String name = preparedTitle;
            preparedExport = null;
            if (file == null) return;
            worker.execute(() -> {
                try {
                    MediaIo.publish(this, uri, file);
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) {
                            toast("已保存：" + name + "（原文件未修改）");
                        }
                    });
                } catch (Exception ex) {
                    reportError(ex);
                } finally {
                    file.delete();
                }
            });
        }
    }

    private void discardPreparedExport() {
        if (preparedExport != null) {
            preparedExport.delete();
            preparedExport = null;
        }
    }

    @Override
    protected void onDestroy() {
        discardPreparedExport();
        if (cropView != null) cropView.setBitmap(null, false);
        if (sheetView != null) sheetView.setPreview(null, null, false);
        final Bitmap fullToRecycle = fullSourceBitmap;
        final Bitmap workSrcToRecycle = workSourceBitmap;
        final Bitmap workPreviewToRecycle = workPreviewBitmap;
        final Bitmap tileToRecycle = croppedTileBitmap;
        fullSourceBitmap = null;
        workSourceBitmap = null;
        workPreviewBitmap = null;
        croppedTileBitmap = null;
        workSourcePixels = null;
        bgSeq.incrementAndGet();
        sheetSeq.incrementAndGet();
        try {
            worker.execute(() -> {
                recycleSafely(fullToRecycle);
                recycleSafely(workSrcToRecycle);
                recycleSafely(workPreviewToRecycle);
                recycleSafely(tileToRecycle);
            });
        } catch (RuntimeException ignored) {
            recycleSafely(fullToRecycle);
            recycleSafely(workSrcToRecycle);
            recycleSafely(workPreviewToRecycle);
            recycleSafely(tileToRecycle);
        }
        worker.shutdown();
        super.onDestroy();
    }

    private void recycleOnWorker(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return;
        try {
            worker.execute(() -> recycleSafely(bmp));
        } catch (RuntimeException ignored) {
            recycleSafely(bmp);
        }
    }

    private static void recycleSafely(Bitmap bmp) {
        if (bmp != null && !bmp.isRecycled()) {
            bmp.recycle();
        }
    }

    // ------------------------------------------------------------ Small UI Helpers

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private TextView label(String text, int color, float sp) {
        TextView tv = new TextView(this);
        tv.setText(text);
        ToolUi.text(tv, color, sp);
        if (color == ink) inkTexts.add(tv);
        else if (color == muted) mutedTexts.add(tv);
        return tv;
    }

    private Button btn(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setStateListAnimator(null);
        styleButton(b, primary);
        return b;
    }

    private void styleButton(Button b, boolean primary) {
        buttonPrimaryStates.put(b, primary);
        applyButtonStyle(b, primary);
    }

    private void applyButtonStyle(Button b, boolean primary) {
        ToolUi.text(b, primary ? palette.onAccent : ink, 12.5f);
        b.setBackground(ToolUi.ripple(this, primary ? accent : surface, dp(10),
                primary ? Color.TRANSPARENT : outline, primary ? 0 : dp(1)));
    }

    private Button weighted(LinearLayout parent, String text, boolean primary, Runnable action) {
        Button b = btn(text, primary);
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1);
        lp.setMargins(dp(3), 0, dp(3), 0);
        parent.addView(b, lp);
        return b;
    }

    private Spinner compactSpinner(String[] items) {
        Spinner s = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int p, View convert, android.view.ViewGroup parent) {
                TextView tv = (TextView) super.getView(p, convert, parent);
                ToolUi.text(tv, ink, 12.5f);
                tv.setSingleLine(true);
                return tv;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(adapter);
        s.setBackground(ToolUi.ripple(this, surface, dp(10), outline, dp(1)));
        s.setPadding(dp(6), 0, dp(6), 0);
        themedSpinners.add(s);
        return s;
    }

    private interface IntCb { void accept(int val); }

    private LinearLayout sliderRow(String title, int initial, int max, IntCb onChange) {
        LinearLayout r = row();
        r.setPadding(0, dp(4), 0, 0);
        TextView tv = label(title + " " + initial, ink, 12);
        r.addView(tv, new LinearLayout.LayoutParams(dp(84), -2));
        SeekBar bar = new SeekBar(this);
        bar.setMax(max);
        bar.setProgress(initial);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) onChange.accept(progress);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        r.addView(bar, new LinearLayout.LayoutParams(0, dp(32), 1));
        return r;
    }

    private interface BoolCb { void accept(boolean checked); }

    private CheckBox check(String text, boolean checked, BoolCb cb) {
        CheckBox box = new CheckBox(this);
        box.setText(text);
        box.setTextColor(ink);
        box.setTextSize(12f);
        box.setChecked(checked);
        box.setOnCheckedChangeListener((b, c) -> cb.accept(c));
        return box;
    }

    private static AdapterView.OnItemSelectedListener onSelect(IntCb cb) {
        return new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                cb.accept(pos);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        };
    }

    private void reportError(Throwable ex) {
        String msg = ex instanceof OutOfMemoryError ? "图片过大，内存不足，请换一张小图" : ex.getMessage();
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            toast("未完成：" + (msg == null || msg.trim().isEmpty() ? ex.getClass().getSimpleName() : msg));
        });
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private int dp(float v) {
        return ToolUi.dp(this, v);
    }
}
