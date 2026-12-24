package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode;
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.ImageIo;
import cn.xianhua.pocketkit.media.MediaIo;
import cn.xianhua.pocketkit.stamp.SignaturePadView;
import cn.xianhua.pocketkit.stamp.StampComposeView;
import cn.xianhua.pocketkit.stamp.StampCutout;
import cn.xianhua.pocketkit.stamp.StampCutoutView;
import cn.xianhua.pocketkit.stamp.StampLibrary;
import cn.xianhua.pocketkit.stamp.StampPdfMath;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unified local studio for extracting transparent seals/signatures/cutouts,
 * drawing handwritten signatures, storing a reusable stamp vault, and stamping PDFs or images.
 */
public final class StampStudioActivity extends Activity {
    private static final int TAB_CUTOUT = 0;
    private static final int TAB_SIGN = 1;
    private static final int TAB_COMPOSE = 2;

    private static final int REQ_PICK_CUTOUT = 9301;
    private static final int REQ_PICK_BASE_IMAGE = 9302;
    private static final int REQ_PICK_BASE_PDF = 9303;
    private static final int REQ_PICK_DIRECT_STAMP = 9304;
    private static final int REQ_SAVE_FILE = 9305;

    private static final int WORK_MAX_DIM = 1400;
    private static final long MAX_PIXELS = 8_000_000L;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger cutoutSeq = new AtomicInteger();

    private int ink, muted, accent, surface, base, outline;
    private boolean dark;
    private boolean syncingSliders;

    private final Button[] tabBtns = new Button[3];
    private final View[] tabPanels = new View[3];
    private int currentTab = TAB_CUTOUT;

    // --- Tab 1: Cutout ---
    private StampCutoutView cutoutView;
    private TextView cutoutHint, threshLabel, featherLabel, brushLabel;
    private Spinner modeSpinner, tintSpinner;
    private SeekBar threshBar, featherBar, brushBar;
    private CheckBox edgeOnlyBox, denoiseBox, autoTrimBox;
    private View colorSwatch;
    private final Button[] toolBtns = new Button[5];
    private Button compareBtn, applyCropBtn, resetCropBtn, undoBrushBtn;
    private final StampCutout.Options cutoutOpts = new StampCutout.Options();
    private Uri cutoutSourceUri;
    private Bitmap fullCropSource;
    private Bitmap workSource;
    private int[] workSrcPixels;
    private Bitmap workPreview;
    private int[] lastCutPixels;
    private int workW, workH;

    // --- Tab 2: Signature ---
    private SignaturePadView signPad;
    private TextView signHint;
    private SeekBar penWidthBar;

    // --- Tab 3: Compose ---
    private StampComposeView composeView;
    private TextView pageInfo, composeHint, opacityLabel, sizeLabel, rotLabel;
    private LinearLayout pdfPager, stampInspector;
    private SeekBar opacityBar, sizeBar, rotBar;
    private CheckBox multiplyBox;
    private Button exportBtn;
    private boolean baseIsPdf;
    private File basePdfFile;
    private int pdfPageCount;
    private int currentPageIndex;
    private Bitmap currentBaseBitmap;
    private Bitmap fullBaseImage;
    private File preparedExport;
    private String preparedMime;
    private String preparedTitle;
    private final List<Bitmap> ownedStampBitmaps = new ArrayList<>();

    public static boolean supports(String id) { return "I03".equals(id); }
    public static String limitation(String id) {
        return "纯本机透明抠章、手写签名与 PDF/图片盖章：不上传文件，不覆盖原图或原 PDF；红章、黑字签名、任意色提取与边缘去背均支持。";
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ink = Color.parseColor(dark ? "#E7EEFC" : "#172D4D");
        muted = Color.parseColor(dark ? "#A8B8D1" : "#61718A");
        accent = Color.parseColor(dark ? "#9BBCFF" : "#2264DC");
        surface = Color.parseColor(dark ? "#1B293E" : "#FFFFFF");
        base = Color.parseColor(dark ? "#101B2B" : "#F3F6FB");
        outline = Color.parseColor(dark ? "#40516C" : "#D7E0ED");
        buildUi();
        switchTab(TAB_CUTOUT);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(base);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                l = bars.left; t = bars.top; r = bars.right; b = bars.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft(); t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight(); b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, b);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        LinearLayout header = row();
        header.setPadding(dp(8), dp(2), dp(8), dp(2));
        Button back = btn("返回", false);
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(60), dp(44)));
        TextView title = new TextView(this);
        ToolUi.text(title, ink, 18);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setText("透明抠章与盖章");
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button vault = btn("图章库", false);
        vault.setOnClickListener(v -> showLibraryDialog(false));
        header.addView(vault, new LinearLayout.LayoutParams(dp(72), dp(42)));
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(50)));

        LinearLayout tabs = row();
        tabs.setPadding(dp(8), dp(2), dp(8), dp(6));
        String[] tabNames = {"抠图提章", "手写签名", "盖章导出"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button b = btn(tabNames[i], false);
            b.setOnClickListener(v -> switchTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1);
            if (i > 0) lp.leftMargin = dp(6);
            tabs.addView(b, lp);
            tabBtns[i] = b;
        }
        root.addView(tabs);

        tabPanels[TAB_CUTOUT] = buildCutoutTab();
        tabPanels[TAB_SIGN] = buildSignTab();
        tabPanels[TAB_COMPOSE] = buildComposeTab();
        for (View panel : tabPanels) {
            root.addView(panel, new LinearLayout.LayoutParams(-1, 0, 1));
        }

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController() != null) {
            getWindow().getInsetsController().setSystemBarsAppearance(dark ? 0 :
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        }
        root.requestApplyInsets();
    }

    // ------------------------------------------------------------ Tab 1: Universal transparent cutout

    private View buildCutoutTab() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        cutoutHint = label("选一张图（红章、白纸签名或普通纯色底图），在棋盘格预览里调滑块即可实时抠出透明底。", muted, 12);
        cutoutHint.setPadding(dp(12), 0, dp(12), dp(4));
        container.addView(cutoutHint);

        cutoutView = new StampCutoutView(this);
        cutoutView.setListener(new StampCutoutView.Listener() {
            @Override public void onColorPicked(int rgb) {
                cutoutOpts.targetColor = rgb;
                cutoutOpts.hasTargetColor = true;
                colorSwatch.setBackgroundColor(0xFF000000 | rgb);
                if (cutoutOpts.mode != StampCutout.MODE_COLOR_INK && cutoutOpts.mode != StampCutout.MODE_CHROMA_BG) {
                    cutoutOpts.mode = StampCutout.MODE_CHROMA_BG;
                    modeSpinner.setSelection(StampCutout.MODE_CHROMA_BG);
                }
                toast(String.format("已取色 #%06X", rgb));
                selectCutoutTool(StampCutoutView.TOOL_PAN);
                recomputeCutout();
            }
            @Override public void onOverrideStroke() {
                updateUndoButton();
                recomputeCutout();
            }
            @Override public void onCropChanged(RectF normRect) {
                toast("拖动四角微调后点「应用裁剪」");
            }
        });
        container.addView(cutoutView, new LinearLayout.LayoutParams(-1, 0, 1));

        // Scrollable compact controls below canvas.
        ScrollView ctrlScroll = new ScrollView(this);
        ctrlScroll.setBackgroundColor(surface);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(6), dp(10), dp(10));
        ctrlScroll.addView(panel);

        // Action row
        LinearLayout topActs = row();
        Button pick = weighted(topActs, "选图抠取", true, () -> pickDocument("image/*", REQ_PICK_CUTOUT));
        pick.setContentDescription("选择需要抠图的图片");
        compareBtn = weighted(topActs, "看原图", false, this::toggleCompare);
        weighted(topActs, "存图章库", false, () -> finishCutout(ACTION_SAVE_LIB));
        weighted(topActs, "去盖章", true, () -> finishCutout(ACTION_SEND_COMPOSE));
        weighted(topActs, "存PNG", false, () -> finishCutout(ACTION_EXPORT_PNG));
        panel.addView(topActs);

        // Tool row
        LinearLayout toolRow = row();
        toolRow.setPadding(0, dp(6), 0, 0);
        String[] tNames = {"移动", "吸管", "橡皮", "恢复", "裁剪"};
        for (int i = 0; i < 5; i++) {
            final int tool = i;
            Button tb = btn(tNames[i], false);
            tb.setOnClickListener(v -> selectCutoutTool(tool));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1);
            if (i > 0) lp.leftMargin = dp(4);
            toolRow.addView(tb, lp);
            toolBtns[i] = tb;
        }
        panel.addView(toolRow);

        // Sub-row for crop / brush undo
        LinearLayout subRow = row();
        subRow.setPadding(0, dp(4), 0, 0);
        applyCropBtn = weighted(subRow, "应用裁剪", true, this::applyCutoutCrop);
        resetCropBtn = weighted(subRow, "重置原图", false, this::resetCutoutCrop);
        undoBrushBtn = weighted(subRow, "撤销笔刷", false, () -> cutoutView.undoBrush());
        weighted(subRow, "重置缩放", false, () -> cutoutView.resetView());
        panel.addView(subRow);

        // Mode & Tint row
        LinearLayout modeRow = row();
        modeRow.setPadding(0, dp(6), 0, 0);
        String[] modes = {"红章 / 朱红印章", "黑字 / 深色签名（去阴影）", "指定色（蓝章/吸管色）", "纯色去背（通用抠图）", "浅字 / 白底反抠"};
        modeSpinner = compactSpinner(modes);
        modeSpinner.setOnItemSelectedListener(onSelect(pos -> {
            cutoutOpts.mode = pos;
            updateCutoutControlVisibility();
            recomputeCutout();
        }));
        modeRow.addView(modeSpinner, new LinearLayout.LayoutParams(0, dp(40), 1.45f));

        String[] tints = {"保留原色", "转纯黑", "转签字蓝", "转印泥红"};
        tintSpinner = compactSpinner(tints);
        tintSpinner.setOnItemSelectedListener(onSelect(pos -> {
            cutoutOpts.tint = pos;
            recomputeCutout();
        }));
        LinearLayout.LayoutParams tintLp = new LinearLayout.LayoutParams(0, dp(40), 0.9f);
        tintLp.leftMargin = dp(6);
        modeRow.addView(tintSpinner, tintLp);

        colorSwatch = new View(this);
        colorSwatch.setBackgroundColor(0xFF000000 | cutoutOpts.targetColor);
        colorSwatch.setOnClickListener(v -> {
            selectCutoutTool(StampCutoutView.TOOL_PICK);
            toast("请点击画布里的目标颜色进行取样");
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        swLp.leftMargin = dp(6);
        modeRow.addView(colorSwatch, swLp);
        panel.addView(modeRow);

        // Sliders
        LinearLayout tRow = sliderRow("阈值/敏感", 48, 100, val -> {
            cutoutOpts.threshold = val;
            threshLabel.setText("敏感度 " + val);
            recomputeCutout();
        });
        threshLabel = (TextView) tRow.getChildAt(0);
        threshBar = (SeekBar) tRow.getChildAt(1);
        threshLabel.setText("敏感度 48");
        panel.addView(tRow);

        LinearLayout fRow = sliderRow("边缘羽化", 30, 100, val -> {
            cutoutOpts.feather = val;
            featherLabel.setText("羽化 " + val);
            recomputeCutout();
        });
        featherLabel = (TextView) fRow.getChildAt(0);
        featherBar = (SeekBar) fRow.getChildAt(1);
        featherLabel.setText("羽化 30");
        panel.addView(fRow);

        LinearLayout bRow = sliderRow("笔刷大小", 30, 100, val -> {
            cutoutView.setBrushFraction(0.01f + val * 0.001f);
            brushLabel.setText("笔刷 " + val);
        });
        brushLabel = (TextView) bRow.getChildAt(0);
        brushBar = (SeekBar) bRow.getChildAt(1);
        brushLabel.setText("笔刷 30");
        cutoutView.setBrushFraction(0.04f);
        panel.addView(bRow);

        // Checkboxes
        LinearLayout optRow = row();
        edgeOnlyBox = check("仅去外圈背景", cutoutOpts.edgeConnectedOnly, c -> {
            cutoutOpts.edgeConnectedOnly = c;
            recomputeCutout();
        });
        denoiseBox = check("去噪点", cutoutOpts.denoise, c -> {
            cutoutOpts.denoise = c;
            recomputeCutout();
        });
        autoTrimBox = check("自动裁边", true, c -> { });
        optRow.addView(edgeOnlyBox, new LinearLayout.LayoutParams(0, -2, 1.25f));
        optRow.addView(denoiseBox, new LinearLayout.LayoutParams(0, -2, 0.85f));
        optRow.addView(autoTrimBox, new LinearLayout.LayoutParams(0, -2, 0.9f));
        panel.addView(optRow);

        container.addView(ctrlScroll, new LinearLayout.LayoutParams(-1, dp(248)));
        selectCutoutTool(StampCutoutView.TOOL_PAN);
        updateCutoutControlVisibility();
        updateUndoButton();
        return container;
    }

    private void updateCutoutControlVisibility() {
        boolean isChroma = cutoutOpts.mode == StampCutout.MODE_CHROMA_BG;
        boolean usesColor = isChroma || cutoutOpts.mode == StampCutout.MODE_COLOR_INK;
        if (edgeOnlyBox != null) edgeOnlyBox.setEnabled(isChroma);
        if (edgeOnlyBox != null) edgeOnlyBox.setAlpha(isChroma ? 1f : 0.4f);
        if (colorSwatch != null) colorSwatch.setAlpha(usesColor ? 1f : 0.35f);
    }

    private void selectCutoutTool(int tool) {
        cutoutView.setTool(tool);
        for (int i = 0; i < toolBtns.length; i++) {
            if (toolBtns[i] == null) continue;
            styleButton(toolBtns[i], i == tool);
        }
        boolean crop = tool == StampCutoutView.TOOL_CROP;
        applyCropBtn.setEnabled(crop && fullCropSource != null);
        applyCropBtn.setAlpha(applyCropBtn.isEnabled() ? 1f : 0.4f);
        brushBar.setEnabled(tool == StampCutoutView.TOOL_ERASE || tool == StampCutoutView.TOOL_RESTORE);
    }

    private void toggleCompare() {
        boolean next = compareBtn.getText().toString().equals("看原图");
        cutoutView.setShowOriginal(next);
        compareBtn.setText(next ? "看抠图" : "看原图");
        styleButton(compareBtn, next);
    }

    private void updateUndoButton() {
        boolean can = cutoutView != null && cutoutView.canUndoBrush();
        if (undoBrushBtn != null) {
            undoBrushBtn.setEnabled(can);
            undoBrushBtn.setAlpha(can ? 1f : 0.4f);
        }
    }

    private void loadCutoutImage(Uri uri) {
        toast("正在读取图片…");
        worker.execute(() -> {
            Bitmap decoded = null;
            try {
                decoded = ImageIo.decode(this, uri, MAX_PIXELS, true, false, new Cancel());
                Bitmap ready = decoded;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) { ready.recycle(); return; }
                    cutoutSourceUri = uri;
                    replaceFullCropSource(ready);
                    rebuildWorkSource(true);
                    cutoutHint.setText("双指缩放看边缘；有废纸边可先点「裁剪」；细小杂点用「橡皮」抹掉。");
                    if (compareBtn.getText().toString().equals("看抠图")) toggleCompare();
                });
            } catch (Exception | OutOfMemoryError ex) {
                if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                reportError(ex);
            }
        });
    }

    private void replaceFullCropSource(Bitmap next) {
        if (fullCropSource != null && fullCropSource != next && !fullCropSource.isRecycled()) {
            fullCropSource.recycle();
        }
        fullCropSource = next;
    }

    private void rebuildWorkSource(boolean resetView) {
        if (fullCropSource == null || fullCropSource.isRecycled()) return;
        int fw = fullCropSource.getWidth();
        int fh = fullCropSource.getHeight();
        int maxSide = Math.max(fw, fh);
        Bitmap nextWork;
        if (maxSide > WORK_MAX_DIM) {
            float k = WORK_MAX_DIM / (float) maxSide;
            nextWork = Bitmap.createScaledBitmap(fullCropSource, Math.max(1, Math.round(fw * k)), Math.max(1, Math.round(fh * k)), true);
        } else {
            nextWork = fullCropSource.copy(Bitmap.Config.ARGB_8888, false);
        }
        if (workSource != null && !workSource.isRecycled()) workSource.recycle();
        workSource = nextWork;
        workW = workSource.getWidth();
        workH = workSource.getHeight();
        workSrcPixels = new int[workW * workH];
        workSource.getPixels(workSrcPixels, 0, workW, 0, 0, workW, workH);
        cutoutView.setImages(workSource, null, resetView);
        updateUndoButton();
        recomputeCutout();
    }

    private void applyCutoutCrop() {
        if (fullCropSource == null || fullCropSource.isRecycled()) return;
        RectF r = cutoutView.getCropNorm();
        int fw = fullCropSource.getWidth();
        int fh = fullCropSource.getHeight();
        int left = Math.max(0, Math.min(fw - 1, Math.round(r.left * fw)));
        int top = Math.max(0, Math.min(fh - 1, Math.round(r.top * fh)));
        int right = Math.max(left + 1, Math.min(fw, Math.round(r.right * fw)));
        int bottom = Math.max(top + 1, Math.min(fh, Math.round(r.bottom * fh)));
        Bitmap cropped = Bitmap.createBitmap(fullCropSource, left, top, right - left, bottom - top);
        replaceFullCropSource(cropped);
        selectCutoutTool(StampCutoutView.TOOL_PAN);
        rebuildWorkSource(true);
        toast("已裁剪为 " + (right - left) + " × " + (bottom - top));
    }

    private void resetCutoutCrop() {
        if (cutoutSourceUri == null) { toast("还没选图"); return; }
        loadCutoutImage(cutoutSourceUri);
    }

    private void recomputeCutout() {
        if (workSrcPixels == null || workW <= 0 || workH <= 0) return;
        final int seq = cutoutSeq.incrementAndGet();
        final int[] src = workSrcPixels;
        final int w = workW, h = workH;
        final byte[] mask = cutoutView.getOverrideMask() == null ? null : cutoutView.getOverrideMask().clone();
        final StampCutout.Options opt = copyOptions(cutoutOpts);

        worker.execute(() -> {
            if (seq != cutoutSeq.get()) return;
            try {
                int[] outPixels = StampCutout.extract(src, w, h, opt, mask);
                if (seq != cutoutSeq.get()) return;
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.setPixels(outPixels, 0, w, 0, 0, w, h);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || seq != cutoutSeq.get()) {
                        bmp.recycle();
                        return;
                    }
                    Bitmap old = workPreview;
                    workPreview = bmp;
                    lastCutPixels = outPixels;
                    cutoutView.setResult(workPreview);
                    if (old != null && old != workPreview && !old.isRecycled()) old.recycle();
                });
            } catch (Exception | OutOfMemoryError ex) {
                reportError(ex);
            }
        });
    }

    private static StampCutout.Options copyOptions(StampCutout.Options o) {
        StampCutout.Options c = new StampCutout.Options();
        c.mode = o.mode;
        c.threshold = o.threshold;
        c.feather = o.feather;
        c.targetColor = o.targetColor;
        c.hasTargetColor = o.hasTargetColor;
        c.edgeConnectedOnly = o.edgeConnectedOnly;
        c.denoise = o.denoise;
        c.tint = o.tint;
        return c;
    }

    private static final int ACTION_SAVE_LIB = 1;
    private static final int ACTION_SEND_COMPOSE = 2;
    private static final int ACTION_EXPORT_PNG = 3;

    private void finishCutout(int action) {
        if (lastCutPixels == null || workW <= 0 || workH <= 0) {
            toast("请先选择图片并完成抠图");
            return;
        }
        Bitmap result = StampLibrary.trimmedBitmap(lastCutPixels, workW, workH, autoTrimBox.isChecked());
        if (result == null) {
            toast("抠图结果全透明了，调高「敏感度」或换个模式试试");
            return;
        }
        handleFinishedStamp(result, "抠图印章", action);
    }

    // ------------------------------------------------------------ Tab 2: Signature pad

    private View buildSignTab() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(12), dp(6), dp(12), dp(12));

        signHint = label("横握或单指在白板签名；导出和存库时会自动去除白底、紧致裁边。", muted, 13);
        signHint.setPadding(0, 0, 0, dp(8));
        container.addView(signHint);

        signPad = new SignaturePadView(this);
        signPad.setBackground(ToolUi.fill(Color.WHITE, dp(14), outline, dp(1)));
        container.addView(signPad, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout colorRow = row();
        colorRow.setPadding(0, dp(10), 0, 0);
        colorRow.addView(label("墨色", muted, 13), new LinearLayout.LayoutParams(dp(44), -2));
        int[] inks = {Color.parseColor("#111827"), Color.parseColor("#1D4ED8"), Color.parseColor("#C62828")};
        String[] inkNames = {"纯黑", "签字蓝", "印泥红"};
        for (int i = 0; i < 3; i++) {
            final int c = inks[i];
            Button cb = btn(inkNames[i], false);
            cb.setTextColor(c);
            cb.setOnClickListener(v -> {
                signPad.setInkColor(c);
                toast("已切换为" + inkNames[colorIndex(inks, c)]);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1);
            if (i > 0) lp.leftMargin = dp(6);
            colorRow.addView(cb, lp);
        }
        container.addView(colorRow);

        LinearLayout wRow = sliderRow("笔粗", 35, 100, val -> {
            signPad.setStrokeWidthDp(2f + val * 0.08f);
            ((TextView) ((LinearLayout) penWidthBar.getParent()).getChildAt(0)).setText("笔粗 " + val);
        });
        penWidthBar = (SeekBar) wRow.getChildAt(1);
        container.addView(wRow);

        LinearLayout actions = row();
        actions.setPadding(0, dp(6), 0, 0);
        weighted(actions, "撤销", false, () -> signPad.undo());
        weighted(actions, "清空", false, () -> signPad.clear());
        weighted(actions, "存图章库", false, () -> exportSignature(ACTION_SAVE_LIB));
        weighted(actions, "去盖章", true, () -> exportSignature(ACTION_SEND_COMPOSE));
        weighted(actions, "存PNG", false, () -> exportSignature(ACTION_EXPORT_PNG));
        container.addView(actions);
        return container;
    }

    private static int colorIndex(int[] arr, int target) {
        for (int i = 0; i < arr.length; i++) if (arr[i] == target) return i;
        return 0;
    }

    private void exportSignature(int action) {
        Bitmap bmp = signPad.exportTrimmedBitmap();
        if (bmp == null) { toast("画板还是空的，先写个签名吧"); return; }
        handleFinishedStamp(bmp, "手写签名", action);
    }

    private void handleFinishedStamp(Bitmap bmp, String defaultName, int action) {
        if (action == ACTION_SAVE_LIB) {
            promptNameAndSave(bmp, defaultName);
        } else if (action == ACTION_SEND_COMPOSE) {
            ownedStampBitmaps.add(bmp);
            composeView.addStamp(bmp, defaultName, 0.28f);
            switchTab(TAB_COMPOSE);
            if (currentBaseBitmap == null) {
                toast("签名已放好！点上方「选 PDF」或「选图片」载入底图即可定位导出");
            } else {
                toast("已贴到当前页面，拖动/缩放调整后点导出");
            }
        } else if (action == ACTION_EXPORT_PNG) {
            exportBitmapPng(bmp, defaultName + ".png", true);
        }
    }

    private void promptNameAndSave(Bitmap bmp, String defaultName) {
        EditText input = new EditText(this);
        input.setText(defaultName);
        input.setSelectAllOnFocus(true);
        input.setPadding(dp(18), dp(12), dp(18), dp(12));
        new AlertDialog.Builder(this)
                .setTitle("保存到本地图章库")
                .setView(input)
                .setNegativeButton("取消", (d, w) -> bmp.recycle())
                .setPositiveButton("保存", (d, w) -> {
                    String name = input.getText().toString().trim();
                    worker.execute(() -> {
                        try {
                            StampLibrary.save(this, name.isEmpty() ? defaultName : name, bmp);
                            runOnUiThread(() -> {
                                bmp.recycle();
                                toast("已保存到图章库，下次可直接点「盖章导出 → 贴图章」复用");
                            });
                        } catch (Exception ex) {
                            bmp.recycle();
                            reportError(ex);
                        }
                    });
                })
                .setOnCancelListener(d -> bmp.recycle())
                .show();
    }

    // ------------------------------------------------------------ Tab 3: Compose onto PDF or Image

    private View buildComposeTab() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // Top pick bar
        LinearLayout pickBar = row();
        pickBar.setPadding(dp(8), dp(2), dp(8), dp(4));
        weighted(pickBar, "选 PDF", true, () -> pickDocument("application/pdf", REQ_PICK_BASE_PDF));
        weighted(pickBar, "选图片", true, () -> pickDocument("image/*", REQ_PICK_BASE_IMAGE));
        weighted(pickBar, "贴图章", false, () -> showLibraryDialog(true));
        weighted(pickBar, "日期/字章", false, this::showTextStampDialog);
        exportBtn = weighted(pickBar, "导出", true, this::exportComposed);
        container.addView(pickBar);

        // PDF pager (hidden when image or empty)
        pdfPager = row();
        pdfPager.setPadding(dp(10), 0, dp(10), dp(4));
        pdfPager.setVisibility(View.GONE);
        Button prev = btn("上一页", false);
        prev.setOnClickListener(v -> showPdfPage(currentPageIndex - 1));
        pageInfo = label("1 / 1", ink, 14);
        pageInfo.setGravity(Gravity.CENTER);
        Button next = btn("下一页", false);
        next.setOnClickListener(v -> showPdfPage(currentPageIndex + 1));
        pdfPager.addView(prev, new LinearLayout.LayoutParams(dp(74), dp(36)));
        pdfPager.addView(pageInfo, new LinearLayout.LayoutParams(0, -2, 1));
        pdfPager.addView(next, new LinearLayout.LayoutParams(dp(74), dp(36)));
        container.addView(pdfPager);

        composeHint = label("单指拖动图章，右下角圆点或双指同时缩放和旋转；开启「正片叠底」后文字线条能从红章下面透出来。", muted, 12);
        composeHint.setPadding(dp(12), 0, dp(12), dp(4));
        container.addView(composeHint);

        composeView = new StampComposeView(this);
        composeView.setSelectionListener(this::syncInspector);
        container.addView(composeView, new LinearLayout.LayoutParams(-1, 0, 1));

        // Selected stamp inspector
        stampInspector = new LinearLayout(this);
        stampInspector.setOrientation(LinearLayout.VERTICAL);
        stampInspector.setPadding(dp(10), dp(6), dp(10), dp(10));
        stampInspector.setBackgroundColor(surface);
        stampInspector.setVisibility(View.GONE);

        LinearLayout opRow = sliderRow("不透明", 96, 100, val -> {
            if (syncingSliders || composeView.getSelected() == null) return;
            composeView.getSelected().alpha = Math.max(0.1f, val / 100f);
            opacityLabel.setText("透明 " + val + "%");
            composeView.invalidateOverlay();
        });
        opacityLabel = (TextView) opRow.getChildAt(0);
        opacityBar = (SeekBar) opRow.getChildAt(1);
        stampInspector.addView(opRow);

        LinearLayout szRow = sliderRow("大小", 28, 95, val -> {
            if (syncingSliders || composeView.getSelected() == null) return;
            composeView.getSelected().wNorm = Math.max(0.05f, val / 100f);
            sizeLabel.setText("大小 " + val + "%");
            composeView.invalidateOverlay();
        });
        sizeLabel = (TextView) szRow.getChildAt(0);
        sizeBar = (SeekBar) szRow.getChildAt(1);
        stampInspector.addView(szRow);

        LinearLayout rRow = sliderRow("角度", 180, 360, val -> {
            if (syncingSliders || composeView.getSelected() == null) return;
            int deg = val - 180;
            composeView.getSelected().rotationDeg = deg;
            rotLabel.setText("角度 " + deg + "°");
            composeView.invalidateOverlay();
        });
        rotLabel = (TextView) rRow.getChildAt(0);
        rotBar = (SeekBar) rRow.getChildAt(1);
        stampInspector.addView(rRow);

        LinearLayout insActs = row();
        multiplyBox = check("正片叠底（透线条）", true, checked -> {
            if (syncingSliders || composeView.getSelected() == null) return;
            composeView.getSelected().multiply = checked;
            composeView.invalidateOverlay();
        });
        insActs.addView(multiplyBox, new LinearLayout.LayoutParams(0, -2, 1.4f));
        Button dup = btn("复制", false);
        dup.setOnClickListener(v -> composeView.duplicateSelected());
        Button front = btn("置顶", false);
        front.setOnClickListener(v -> composeView.bringSelectedToFront());
        Button del = btn("删除", false);
        del.setTextColor(Color.parseColor("#B3261E"));
        del.setOnClickListener(v -> composeView.deleteSelected());
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(56), dp(36));
        bLp.leftMargin = dp(4);
        insActs.addView(dup, bLp);
        insActs.addView(front, bLp);
        insActs.addView(del, bLp);
        stampInspector.addView(insActs);

        container.addView(stampInspector);
        return container;
    }

    private void syncInspector(StampComposeView.PlacedStamp s) {
        if (s == null) {
            stampInspector.setVisibility(View.GONE);
            return;
        }
        stampInspector.setVisibility(View.VISIBLE);
        syncingSliders = true;
        int op = Math.max(10, Math.min(100, Math.round(s.alpha * 100)));
        opacityBar.setProgress(op);
        opacityLabel.setText("透明 " + op + "%");
        int sz = Math.max(5, Math.min(95, Math.round(s.wNorm * 100)));
        sizeBar.setProgress(sz);
        sizeLabel.setText("大小 " + sz + "%");
        int deg = Math.max(-180, Math.min(180, Math.round(s.rotationDeg)));
        rotBar.setProgress(deg + 180);
        rotLabel.setText("角度 " + deg + "°");
        multiplyBox.setChecked(s.multiply);
        syncingSliders = false;
    }

    private void loadBaseImage(Uri uri) {
        toast("正在读取底图…");
        worker.execute(() -> {
            Bitmap decoded = null;
            try {
                decoded = ImageIo.decode(this, uri, MAX_PIXELS, true, false, new Cancel());
                Bitmap full = decoded;
                int maxSide = Math.max(full.getWidth(), full.getHeight());
                Bitmap preview = maxSide > WORK_MAX_DIM
                        ? Bitmap.createScaledBitmap(full,
                                Math.max(1, Math.round(full.getWidth() * WORK_MAX_DIM / (float) maxSide)),
                                Math.max(1, Math.round(full.getHeight() * WORK_MAX_DIM / (float) maxSide)), true)
                        : full.copy(Bitmap.Config.ARGB_8888, false);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) { full.recycle(); preview.recycle(); return; }
                    clearBasePdf();
                    replaceFullBaseImage(full);
                    replaceCurrentBaseBitmap(preview);
                    baseIsPdf = false;
                    currentPageIndex = 0;
                    pdfPager.setVisibility(View.GONE);
                    composeView.setPage(0, currentBaseBitmap);
                    exportBtn.setText("存图片");
                    toast("已载入图片 " + full.getWidth() + " × " + full.getHeight());
                });
            } catch (Exception | OutOfMemoryError ex) {
                if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                reportError(ex);
            }
        });
    }

    private void loadBasePdf(Uri uri) {
        toast("正在打开 PDF…");
        worker.execute(() -> {
            File local = null;
            try {
                local = MediaIo.toScratch(this, uri, ".pdf", new Cancel());
                int pages;
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(local, ParcelFileDescriptor.MODE_READ_ONLY);
                     PdfRenderer renderer = new PdfRenderer(fd)) {
                    pages = renderer.getPageCount();
                }
                if (pages <= 0) throw new IOException("这份 PDF 没有页面");
                File ready = local;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) { ready.delete(); return; }
                    clearBasePdf();
                    replaceFullBaseImage(null);
                    basePdfFile = ready;
                    baseIsPdf = true;
                    pdfPageCount = pages;
                    currentPageIndex = 0;
                    pdfPager.setVisibility(pages > 1 ? View.VISIBLE : View.GONE);
                    exportBtn.setText("存PDF");
                    showPdfPage(0);
                });
            } catch (Exception ex) {
                if (local != null) local.delete();
                reportError(ex);
            }
        });
    }

    private void showPdfPage(int index) {
        if (!baseIsPdf || basePdfFile == null || pdfPageCount <= 0) return;
        int clamped = Math.max(0, Math.min(pdfPageCount - 1, index));
        final File pdf = basePdfFile;
        worker.execute(() -> {
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
                 PdfRenderer renderer = new PdfRenderer(fd);
                 PdfRenderer.Page page = renderer.openPage(clamped)) {
                int pw = Math.max(1, page.getWidth());
                int ph = Math.max(1, page.getHeight());
                float scale = Math.min(2.4f, 1300f / Math.max(pw, ph));
                int w = Math.max(1, Math.round(pw * scale));
                int h = Math.max(1, Math.round(ph * scale));
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                c.drawColor(Color.WHITE);
                page.render(bmp, new Rect(0, 0, w, h), null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) { bmp.recycle(); return; }
                    currentPageIndex = clamped;
                    replaceCurrentBaseBitmap(bmp);
                    pageInfo.setText("第 " + (clamped + 1) + " / " + pdfPageCount + " 页（本页 "
                            + composeView.stampsForPage(clamped).size() + " 枚章）");
                    composeView.setPage(clamped, currentBaseBitmap);
                });
            } catch (Exception | OutOfMemoryError ex) {
                reportError(ex);
            }
        });
    }

    private void showLibraryDialog(boolean pickMode) {
        List<StampLibrary.StampItem> items = StampLibrary.list(this);
        if (items.isEmpty() && !pickMode) {
            new AlertDialog.Builder(this)
                    .setTitle("本地图章库")
                    .setMessage("还没有保存的图章。你可以：\n· 在「抠图提章」从白纸红章/签名里抠出透明图\n· 在「手写签名」直接写一个\n· 或者点下方直接导入现成透明 PNG")
                    .setNegativeButton("关闭", null)
                    .setPositiveButton("导入现成图章", (d, w) -> pickDocument("image/*", REQ_PICK_DIRECT_STAMP))
                    .show();
            return;
        }
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(14), dp(8), dp(14), dp(8));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(pickMode ? "选择要贴的图章" : "本地图章库（" + items.size() + "）")
                .setNeutralButton("导入现成PNG", (d, w) -> pickDocument("image/*", REQ_PICK_DIRECT_STAMP))
                .setNegativeButton("关闭", null)
                .create();

        for (StampLibrary.StampItem item : items) {
            LinearLayout card = row();
            card.setPadding(dp(8), dp(8), dp(8), dp(8));
            card.setBackground(ToolUi.ripple(this, surface, dp(10), outline, dp(1)));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
            cardLp.bottomMargin = dp(6);

            ImageView thumb = new ImageView(this);
            thumb.setBackgroundColor(Color.parseColor("#E5E7EB"));
            thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
            Bitmap bmp = StampLibrary.loadBitmap(this, item);
            if (bmp != null) thumb.setImageBitmap(bmp);
            card.addView(thumb, new LinearLayout.LayoutParams(dp(56), dp(44)));

            LinearLayout meta = new LinearLayout(this);
            meta.setOrientation(LinearLayout.VERTICAL);
            meta.setPadding(dp(10), 0, dp(6), 0);
            meta.addView(label(item.name, ink, 15));
            meta.addView(label(item.width + " × " + item.height + " PNG", muted, 11));
            card.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));

            if (pickMode) {
                card.setOnClickListener(v -> {
                    Bitmap full = StampLibrary.loadBitmap(this, item);
                    if (full != null) {
                        ownedStampBitmaps.add(full);
                        composeView.addStamp(full, item.name, 0.25f);
                        dialog.dismiss();
                    } else {
                        toast("读取图章失败");
                    }
                });
            } else {
                Button use = btn("去盖章", true);
                use.setOnClickListener(v -> {
                    Bitmap full = StampLibrary.loadBitmap(this, item);
                    if (full != null) {
                        ownedStampBitmaps.add(full);
                        composeView.addStamp(full, item.name, 0.25f);
                        dialog.dismiss();
                        switchTab(TAB_COMPOSE);
                    }
                });
                card.addView(use, new LinearLayout.LayoutParams(dp(64), dp(34)));

                Button more = btn("更多", false);
                more.setOnClickListener(v -> {
                    dialog.dismiss();
                    showStampItemActions(item);
                });
                LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(dp(52), dp(34));
                mLp.leftMargin = dp(4);
                card.addView(more, mLp);
            }
            list.addView(card, cardLp);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        dialog.setView(scroll);
        dialog.show();
    }

    private void showStampItemActions(StampLibrary.StampItem item) {
        String[] choices = {"重命名", "导出透明 PNG", "删除"};
        new AlertDialog.Builder(this)
                .setTitle(item.name)
                .setItems(choices, (d, which) -> {
                    if (which == 0) {
                        EditText input = new EditText(this);
                        input.setText(item.name);
                        new AlertDialog.Builder(this)
                                .setTitle("重命名图章")
                                .setView(input)
                                .setNegativeButton("取消", null)
                                .setPositiveButton("确定", (dd, ww) -> {
                                    try {
                                        StampLibrary.rename(this, item.id, input.getText().toString());
                                        toast("已重命名");
                                    } catch (IOException ex) { toast(ex.getMessage()); }
                                }).show();
                    } else if (which == 1) {
                        Bitmap bmp = StampLibrary.loadBitmap(this, item);
                        if (bmp != null) exportBitmapPng(bmp, item.name + ".png", true);
                    } else if (which == 2) {
                        new AlertDialog.Builder(this)
                                .setMessage("确定删除「" + item.name + "」吗？")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("删除", (dd, ww) -> {
                                    try {
                                        StampLibrary.delete(this, item.id);
                                        toast("已删除");
                                    } catch (IOException ex) { toast(ex.getMessage()); }
                                }).show();
                    }
                })
                .show();
    }

    private void showTextStampDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(10), dp(18), dp(4));
        EditText input = new EditText(this);
        input.setText(StampLibrary.defaultDateLabel());
        input.setHint("如：2026年12月24日 或 仅供办理业务使用");
        box.addView(input);

        String[] colors = {"墨黑", "签字蓝", "印泥红"};
        Spinner colorSpin = compactSpinner(colors);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(-1, dp(42));
        spLp.topMargin = dp(8);
        box.addView(colorSpin, spLp);

        CheckBox framed = new CheckBox(this);
        framed.setText("带圆角印框");
        framed.setTextColor(ink);
        box.addView(framed);

        new AlertDialog.Builder(this)
                .setTitle("添加日期 / 文字印章")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("贴上", (d, w) -> {
                    int[] palette = {Color.parseColor("#111827"), Color.parseColor("#1D4ED8"), Color.parseColor("#C62828")};
                    int color = palette[Math.max(0, Math.min(2, colorSpin.getSelectedItemPosition()))];
                    Bitmap bmp = StampLibrary.renderTextStamp(input.getText().toString(), color, framed.isChecked());
                    ownedStampBitmaps.add(bmp);
                    composeView.addStamp(bmp, input.getText().toString(), 0.24f);
                }).show();
    }

    private void loadDirectStamp(Uri uri) {
        worker.execute(() -> {
            Bitmap decoded = null;
            try {
                decoded = ImageIo.decode(this, uri, 2_000_000L, true, false, new Cancel());
                Bitmap ready = decoded;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) { ready.recycle(); return; }
                    ownedStampBitmaps.add(ready);
                    composeView.addStamp(ready, "导入图章", 0.26f);
                    switchTab(TAB_COMPOSE);
                    toast("已作为透明图章贴上（如果底不透明，可先去「抠图提章」抠净）");
                });
            } catch (Exception | OutOfMemoryError ex) {
                if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                reportError(ex);
            }
        });
    }

    private void exportComposed() {
        List<StampComposeView.PlacedStamp> all = new ArrayList<>(composeView.allStamps());
        if (all.isEmpty()) { toast("还没有贴任何图章或签名"); return; }
        if (baseIsPdf) {
            if (basePdfFile == null) { toast("请先选择 PDF 文件"); return; }
            exportPdf(all);
        } else {
            if (fullBaseImage == null || fullBaseImage.isRecycled()) { toast("请先选择图片或 PDF"); return; }
            exportImageWithStamps(all);
        }
    }

    private void exportPdf(List<StampComposeView.PlacedStamp> all) {
        toast("正在合成 PDF…");
        final File srcPdf = basePdfFile;
        worker.execute(() -> {
            File out = null;
            try (PDDocument doc = PDDocument.load(srcPdf)) {
                int total = doc.getNumberOfPages();
                for (StampComposeView.PlacedStamp s : all) {
                    if (s.pageIndex < 0 || s.pageIndex >= total || s.bitmap.isRecycled()) continue;
                    PDPage page = doc.getPage(s.pageIndex);
                    PDRectangle box = page.getCropBox() != null ? page.getCropBox() : page.getMediaBox();
                    int rot = page.getRotation();
                    boolean swapped = rot == 90 || rot == 270;
                    float displayW = swapped ? box.getHeight() : box.getWidth();
                    float displayH = swapped ? box.getWidth() : box.getHeight();
                    float hNorm = s.heightNorm(displayW / Math.max(1f, displayH));
                    StampPdfMath.PdfPlacement placement = StampPdfMath.toPdfUserSpace(
                            box.getLowerLeftX(), box.getLowerLeftY(), box.getWidth(), box.getHeight(),
                            rot, s.cxNorm, s.cyNorm, s.wNorm, hNorm, s.rotationDeg);
                    float[] m = StampPdfMath.unitImageMatrix(placement);

                    PDImageXObject pdImage = LosslessFactory.createFromImage(doc, s.bitmap);
                    PDExtendedGraphicsState gs = new PDExtendedGraphicsState();
                    gs.setNonStrokingAlphaConstant(Math.max(0.05f, Math.min(1f, s.alpha)));
                    if (s.multiply) gs.setBlendMode(BlendMode.MULTIPLY);

                    // resetContext=true wraps original content in q..Q so stamp transforms never drift.
                    try (PDPageContentStream cs = new PDPageContentStream(
                            doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                        cs.saveGraphicsState();
                        cs.setGraphicsStateParameters(gs);
                        cs.transform(new com.tom_roush.pdfbox.util.Matrix(m[0], m[1], m[2], m[3], m[4], m[5]));
                        cs.drawImage(pdImage, 0f, 0f, 1f, 1f);
                        cs.restoreGraphicsState();
                    }
                }
                out = MediaIo.scratch(this, ".pdf");
                doc.save(out);
                final File ready = out;
                runOnUiThread(() -> launchSaveFile(ready, "application/pdf", "已盖章-" + StampLibrary.defaultDateLabel() + ".pdf"));
            } catch (Exception | OutOfMemoryError ex) {
                if (out != null) out.delete();
                reportError(ex);
            }
        });
    }

    private void exportImageWithStamps(List<StampComposeView.PlacedStamp> all) {
        toast("正在合成图片…");
        final Bitmap baseCopy = fullBaseImage;
        worker.execute(() -> {
            File out = null;
            Bitmap canvasBmp = null;
            try {
                int bw = baseCopy.getWidth();
                int bh = baseCopy.getHeight();
                canvasBmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(canvasBmp);
                canvas.drawBitmap(baseCopy, 0f, 0f, null);
                Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
                PorterDuffXfermode multiply = new PorterDuffXfermode(PorterDuff.Mode.MULTIPLY);
                Matrix matrix = new Matrix();
                for (StampComposeView.PlacedStamp s : all) {
                    if (s.pageIndex != 0 || s.bitmap.isRecycled()) continue;
                    float cx = s.cxNorm * bw;
                    float cy = s.cyNorm * bh;
                    float w = s.wNorm * bw;
                    float h = w * (s.bitmap.getHeight() / (float) Math.max(1, s.bitmap.getWidth()));
                    matrix.reset();
                    matrix.postScale(w / Math.max(1f, s.bitmap.getWidth()), h / Math.max(1f, s.bitmap.getHeight()));
                    matrix.postTranslate(-w * 0.5f, -h * 0.5f);
                    matrix.postRotate(s.rotationDeg);
                    matrix.postTranslate(cx, cy);
                    paint.setAlpha(Math.round(Math.max(0.05f, Math.min(1f, s.alpha)) * 255));
                    paint.setXfermode(s.multiply ? multiply : null);
                    canvas.drawBitmap(s.bitmap, matrix, paint);
                }
                paint.setXfermode(null);
                out = MediaIo.scratch(this, ".png");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    if (!canvasBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                        throw new IOException("PNG 编码失败");
                    }
                }
                final File ready = out;
                runOnUiThread(() -> launchSaveFile(ready, "image/png", "已盖章-" + StampLibrary.defaultDateLabel() + ".png"));
            } catch (Exception | OutOfMemoryError ex) {
                if (out != null) out.delete();
                reportError(ex);
            } finally {
                if (canvasBmp != null && !canvasBmp.isRecycled()) canvasBmp.recycle();
            }
        });
    }

    private void exportBitmapPng(Bitmap bmp, String fileName, boolean recycleAfter) {
        worker.execute(() -> {
            File out = null;
            try {
                out = MediaIo.scratch(this, ".png");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                        throw new IOException("PNG 编码失败");
                    }
                }
                final File ready = out;
                runOnUiThread(() -> launchSaveFile(ready, "image/png", fileName));
            } catch (Exception ex) {
                if (out != null) out.delete();
                reportError(ex);
            } finally {
                if (recycleAfter && !bmp.isRecycled()) bmp.recycle();
            }
        });
    }

    private void launchSaveFile(File file, String mime, String title) {
        if (isFinishing() || isDestroyed()) { file.delete(); return; }
        discardPreparedExport();
        preparedExport = file;
        preparedMime = mime;
        preparedTitle = title;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime)
                .putExtra(Intent.EXTRA_TITLE, title);
        try { startActivityForResult(intent, REQ_SAVE_FILE); }
        catch (RuntimeException ex) { discardPreparedExport(); toast("没有可用的文件保存器"); }
    }

    private void pickDocument(String mime, int reqCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(intent, reqCode); }
        catch (RuntimeException ex) { toast("没有可用的文件选择器"); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) {
            if (request == REQ_SAVE_FILE) discardPreparedExport();
            return;
        }
        Uri uri = data.getData();
        switch (request) {
            case REQ_PICK_CUTOUT: loadCutoutImage(uri); break;
            case REQ_PICK_BASE_IMAGE: loadBaseImage(uri); break;
            case REQ_PICK_BASE_PDF: loadBasePdf(uri); break;
            case REQ_PICK_DIRECT_STAMP: loadDirectStamp(uri); break;
            case REQ_SAVE_FILE: {
                File file = preparedExport;
                String name = preparedTitle;
                preparedExport = null;
                if (file == null) return;
                worker.execute(() -> {
                    try {
                        MediaIo.publish(this, uri, file);
                        runOnUiThread(() -> toast("已保存：" + name + "（原文件未修改）"));
                    } catch (Exception ex) {
                        reportError(ex);
                    } finally {
                        file.delete();
                    }
                });
                break;
            }
            default: break;
        }
    }

    private void switchTab(int tab) {
        currentTab = tab;
        for (int i = 0; i < 3; i++) {
            tabPanels[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
            styleButton(tabBtns[i], i == tab);
        }
    }

    private void discardPreparedExport() {
        if (preparedExport != null) preparedExport.delete();
        preparedExport = null;
    }

    private void clearBasePdf() {
        if (basePdfFile != null) {
            basePdfFile.delete();
            basePdfFile = null;
        }
        pdfPageCount = 0;
    }

    private void replaceFullBaseImage(Bitmap next) {
        if (fullBaseImage != null && fullBaseImage != next && !fullBaseImage.isRecycled()) {
            fullBaseImage.recycle();
        }
        fullBaseImage = next;
    }

    private void replaceCurrentBaseBitmap(Bitmap next) {
        if (currentBaseBitmap != null && currentBaseBitmap != next && !currentBaseBitmap.isRecycled()) {
            currentBaseBitmap.recycle();
        }
        currentBaseBitmap = next;
    }

    @Override protected void onDestroy() {
        discardPreparedExport();
        clearBasePdf();
        replaceFullCropSource(null);
        replaceFullBaseImage(null);
        replaceCurrentBaseBitmap(null);
        if (workSource != null && !workSource.isRecycled()) workSource.recycle();
        if (workPreview != null && !workPreview.isRecycled()) workPreview.recycle();
        for (Bitmap b : ownedStampBitmaps) {
            if (b != null && !b.isRecycled()) b.recycle();
        }
        ownedStampBitmaps.clear();
        worker.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------ Small UI helpers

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
        ToolUi.text(b, primary ? (dark ? base : Color.WHITE) : ink, 12.5f);
        b.setBackground(ToolUi.ripple(this, primary ? accent : surface, dp(10),
                primary ? Color.TRANSPARENT : outline, primary ? 0 : dp(1)));
    }

    private Button weighted(LinearLayout parent, String text, boolean primary, Runnable action) {
        Button b = btn(text, primary);
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1);
        lp.setMargins(dp(2), 0, dp(2), 0);
        parent.addView(b, lp);
        return b;
    }

    private Spinner compactSpinner(String[] items) {
        Spinner s = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int p, View convert, android.view.ViewGroup parent) {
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
        return s;
    }

    private interface IntCb { void accept(int val); }

    private LinearLayout sliderRow(String title, int initial, int max, IntCb onChange) {
        LinearLayout r = row();
        r.setPadding(0, dp(3), 0, 0);
        TextView tv = label(title + " " + initial, ink, 12);
        r.addView(tv, new LinearLayout.LayoutParams(dp(78), -2));
        SeekBar bar = new SeekBar(this);
        bar.setMax(max);
        bar.setProgress(initial);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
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
        box.setTextSize(11.5f);
        box.setChecked(checked);
        box.setOnCheckedChangeListener((b, c) -> cb.accept(c));
        return box;
    }

    private static AdapterView.OnItemSelectedListener onSelect(IntCb cb) {
        return new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) { cb.accept(pos); }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        };
    }

    private void reportError(Throwable ex) {
        String msg = ex instanceof OutOfMemoryError ? "图片过大，内存不足，请裁剪或换小图" : ex.getMessage();
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            toast("未完成：" + (msg == null || msg.trim().isEmpty() ? ex.getClass().getSimpleName() : msg));
        });
    }

    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }
    private int dp(float v) { return ToolUi.dp(this, v); }
}
