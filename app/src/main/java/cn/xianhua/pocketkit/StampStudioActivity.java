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
import android.text.InputType;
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

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.ImageIo;
import cn.xianhua.pocketkit.media.MediaIo;
import cn.xianhua.pocketkit.stamp.PdfSecurityCore;
import cn.xianhua.pocketkit.stamp.PdfStampOps;
import cn.xianhua.pocketkit.stamp.SignaturePadView;
import cn.xianhua.pocketkit.stamp.StampComposeView;
import cn.xianhua.pocketkit.stamp.StampCutout;
import cn.xianhua.pocketkit.stamp.StampCutoutView;
import cn.xianhua.pocketkit.stamp.StampLibrary;
import cn.xianhua.pocketkit.stamp.StampPdfMath;
import cn.xianhua.pocketkit.stamp.WatermarkRenderer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unified offline studio for extracting transparent seals/signatures/cutouts, drawing handwritten
 * signatures, applying stamps/signatures/watermarks onto images and PDFs, PDF AES encryption &
 * unlocking, and layer/metadata extraction, removal, and verification.
 */
public final class StampStudioActivity extends Activity {
    private static final int TAB_CUTOUT = 0;
    private static final int TAB_SIGN = 1;
    private static final int TAB_COMPOSE = 2;
    private static final int TAB_SECURITY = 3;

    private static final int REQ_PICK_CUTOUT = 9301;
    private static final int REQ_PICK_BASE_IMAGE = 9302;
    private static final int REQ_PICK_BASE_PDF = 9303;
    private static final int REQ_PICK_DIRECT_STAMP = 9304;
    private static final int REQ_SAVE_FILE = 9305;
    private static final int REQ_PICK_SEC_PDF = 9306;
    private static final int REQ_PICK_INSPECT_PDF = 9307;
    private static final int REQ_PICK_INSPECT_IMG = 9308;

    private static final int WORK_MAX_DIM = 1400;
    private static final long MAX_PIXELS = 8_000_000L;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger cutoutSeq = new AtomicInteger();

    private ToolUi.Palette palette;
    private int lastNightMode;
    private int ink, muted, accent, surface, base, outline;
    private boolean dark;
    private boolean syncingSliders;
    private LinearLayout root;
    private final List<View> surfacePanels = new ArrayList<>();
    private final List<View> surfaceCards = new ArrayList<>();
    private final List<TextView> inkTexts = new ArrayList<>();
    private final List<TextView> mutedTexts = new ArrayList<>();
    private final List<EditText> themedInputs = new ArrayList<>();
    private final java.util.LinkedHashMap<Button, Boolean> buttonPrimaryStates = new java.util.LinkedHashMap<>();
    private final List<Spinner> themedSpinners = new ArrayList<>();

    private final Button[] tabBtns = new Button[4];
    private final View[] tabPanels = new View[4];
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
    private Button exportBtn, watermarkBtn;
    private PdfSecurityCore.WatermarkSpec watermarkSpec;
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

    // --- Tab 4: PDF Security & Extract/Verify ---
    private TextView secPdfLabel, inspectReportView;
    private EditText secUserPwdInput, secOwnerPwdInput;
    private CheckBox secAllowPrintBox, secAllowCopyBox, secAllowModifyBox;
    private Spinner secAesSpinner;
    private Button extractLayersBtn, removeLayersBtn;
    private Uri secPdfUri;
    private String secPdfName;
    private boolean inspectIsPdf;
    private File inspectScratchFile;
    private Uri inspectImageUri;
    private String inspectPassword;
    private String inspectDisplayName;
    private PdfStampOps.InspectionReport lastPdfReport;
    private boolean lastImgHasMeta;

    public static boolean supports(String id) { return "I03".equals(id) || "015".equals(id); }
    public static String limitation(String id) {
        return "纯本机离线签章、水印与 PDF 安全工作台：不上传文件、不覆盖原文件；"
                + "支持红章/黑字签名透明抠取、手写签名、图片与 PDF 盖章加文字水印、"
                + "PDF AES-128/256 密码加密与解密、以及 PDF 嵌入图层/图片提取、PocketKit 标记图层移除与元数据验真。"
                + "非 PocketKit 标记或已栅格化烤死的水印无法分离，界面会如实提示。";
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Configuration config = getResources().getConfiguration();
        lastNightMode = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        applyPaletteTokens(ToolUi.Palette.from(config));
        buildUi();
        String launchedId = getIntent() != null ? getIntent().getStringExtra("tool_id") : null;
        switchTab("015".equals(launchedId) ? TAB_COMPOSE : TAB_CUTOUT);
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
        for (View card : surfaceCards) card.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));
        for (TextView tv : inkTexts) tv.setTextColor(ink);
        for (TextView tv : mutedTexts) tv.setTextColor(muted);
        for (EditText et : themedInputs) {
            et.setTextColor(ink);
            et.setHintTextColor(muted);
        }
        for (java.util.Map.Entry<Button, Boolean> entry : buttonPrimaryStates.entrySet()) {
            applyButtonStyle(entry.getKey(), Boolean.TRUE.equals(entry.getValue()));
        }
        for (Spinner spinner : themedSpinners) {
            spinner.setBackground(ToolUi.ripple(this, surface, dp(10), outline, dp(1)));
            if (spinner.getAdapter() instanceof ArrayAdapter<?>) {
                ((ArrayAdapter<?>) spinner.getAdapter()).notifyDataSetChanged();
            }
        }
        if (signPad != null) {
            signPad.setBackground(ToolUi.fill(Color.WHITE, dp(14), outline, dp(1)));
        }
        if (inspectReportView != null) {
            inspectReportView.setBackground(ToolUi.fill(base, dp(10), outline, dp(1)));
        }
    }

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(base);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets edge = WindowInsetsHelper.edgeInsets(insets, true);
            v.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        LinearLayout header = row();
        header.setPadding(dp(8), dp(2), dp(8), dp(2));
        Button back = btn("返回", false);
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(60), dp(48)));
        TextView title = new TextView(this);
        ToolUi.text(title, ink, 17);
        inkTexts.add(title);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setText("签章水印与 PDF 安全");
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button vault = btn("图章库", false);
        vault.setOnClickListener(v -> showLibraryDialog(false));
        header.addView(vault, new LinearLayout.LayoutParams(dp(72), dp(48)));
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(52)));

        LinearLayout tabs = row();
        tabs.setPadding(dp(8), dp(2), dp(8), dp(6));
        String[] tabNames = {"抠图提章", "手写签名", "盖章水印", "安全提取"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            Button b = btn(tabNames[i], false);
            b.setOnClickListener(v -> switchTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
            if (i > 0) lp.leftMargin = dp(4);
            tabs.addView(b, lp);
            tabBtns[i] = b;
        }
        root.addView(tabs);

        tabPanels[TAB_CUTOUT] = buildCutoutTab();
        tabPanels[TAB_SIGN] = buildSignTab();
        tabPanels[TAB_COMPOSE] = buildComposeTab();
        tabPanels[TAB_SECURITY] = buildSecurityTab();
        for (View panel : tabPanels) {
            root.addView(panel, new LinearLayout.LayoutParams(-1, 0, 1));
        }

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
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
        surfacePanels.add(ctrlScroll);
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
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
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
        modeRow.addView(modeSpinner, new LinearLayout.LayoutParams(0, dp(48), 1.45f));

        String[] tints = {"保留原色", "转纯黑", "转签字蓝", "转印泥红"};
        tintSpinner = compactSpinner(tints);
        tintSpinner.setOnItemSelectedListener(onSelect(pos -> {
            cutoutOpts.tint = pos;
            recomputeCutout();
        }));
        LinearLayout.LayoutParams tintLp = new LinearLayout.LayoutParams(0, dp(48), 0.9f);
        tintLp.leftMargin = dp(6);
        modeRow.addView(tintSpinner, tintLp);

        colorSwatch = new View(this);
        colorSwatch.setContentDescription("吸管取样目标颜色");
        colorSwatch.setBackgroundColor(0xFF000000 | cutoutOpts.targetColor);
        colorSwatch.setOnClickListener(v -> {
            selectCutoutTool(StampCutoutView.TOOL_PICK);
            toast("请点击画布里的目标颜色进行取样");
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        swLp.leftMargin = dp(6);
        modeRow.addView(colorSwatch, swLp);
        ToolUi.expandTouchTarget(modeRow, colorSwatch, ToolUi.MIN_TOUCH_DP, ToolUi.MIN_TOUCH_DP);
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
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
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
                            UiLifecycle.runIfAlive(StampStudioActivity.this, () -> {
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

        // Top pick bar (row 1: file & export; row 2: stamp, date, watermark)
        LinearLayout pickBar = row();
        pickBar.setPadding(dp(8), dp(2), dp(8), dp(3));
        weighted(pickBar, "选 PDF", true, () -> pickDocument("application/pdf", REQ_PICK_BASE_PDF));
        weighted(pickBar, "选图片", true, () -> pickDocument("image/*", REQ_PICK_BASE_IMAGE));
        exportBtn = weighted(pickBar, "导出", true, this::exportComposed);
        container.addView(pickBar);

        LinearLayout overlayBar = row();
        overlayBar.setPadding(dp(8), 0, dp(8), dp(4));
        weighted(overlayBar, "贴图章", false, () -> showLibraryDialog(true));
        weighted(overlayBar, "日期/字章", false, this::showTextStampDialog);
        watermarkBtn = weighted(overlayBar, "文字水印", false, this::showWatermarkDialog);
        container.addView(overlayBar);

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
        pdfPager.addView(prev, new LinearLayout.LayoutParams(dp(74), dp(48)));
        pdfPager.addView(pageInfo, new LinearLayout.LayoutParams(0, -2, 1));
        pdfPager.addView(next, new LinearLayout.LayoutParams(dp(74), dp(48)));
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
        surfacePanels.add(stampInspector);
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
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(56), dp(48));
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
                    syncWatermarkPreview();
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
            } catch (SecurityException sec) {
                if (local != null) {
                    final File locked = local;
                    UiLifecycle.runIfAlive(StampStudioActivity.this, () -> promptPasswordToOpenBasePdf(locked));
                } else {
                    reportError(sec);
                }
            } catch (Exception ex) {
                if (local != null) local.delete();
                reportError(ex);
            }
        });
    }

    private void promptPasswordToOpenBasePdf(File lockedPdf) {
        if (isFinishing() || isDestroyed()) { lockedPdf.delete(); return; }
        EditText input = passwordField("输入打开密码");
        new AlertDialog.Builder(this)
                .setTitle("该 PDF 已加密")
                .setMessage("输入密码在本地临时解密后即可盖章/加水印（原文件不会被修改）：")
                .setView(input)
                .setNegativeButton("取消", (d, w) -> lockedPdf.delete())
                .setOnCancelListener(d -> lockedPdf.delete())
                .setPositiveButton("解密打开", (d, w) -> {
                    String pwd = input.getText().toString();
                    worker.execute(() -> {
                        File unlocked = null;
                        try {
                            unlocked = MediaIo.scratch(this, ".pdf");
                            int pages = PdfStampOps.unlockPdf(lockedPdf, unlocked, pwd);
                            if (pages <= 0) throw new IOException("这份 PDF 没有页面");
                            final File ready = unlocked;
                            unlocked = null;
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
                                toast("已临时解密打开（共 " + pages + " 页）");
                                showPdfPage(0);
                            });
                        } catch (Exception ex) {
                            if (unlocked != null) unlocked.delete();
                            reportError(ex);
                        } finally {
                            lockedPdf.delete();
                        }
                    });
                })
                .show();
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
                    syncWatermarkPreview();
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
            thumb.setContentDescription("图章预览：" + item.name);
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
                card.addView(use, new LinearLayout.LayoutParams(dp(64), dp(48)));

                Button more = btn("更多", false);
                more.setOnClickListener(v -> {
                    dialog.dismiss();
                    showStampItemActions(item);
                });
                LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(dp(52), dp(48));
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
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(-1, dp(48));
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

    private void showWatermarkDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(10), dp(18), dp(4));

        EditText textInput = new EditText(this);
        textInput.setHint("如：仅供办理业务使用 / CONFIDENTIAL");
        textInput.setText(watermarkSpec != null ? watermarkSpec.text : "");
        box.addView(textInput);

        String[] layouts = {"整图斜向平铺（防盗图）", "正中斜向", "右下角", "左下角", "右上角", "左上角"};
        Spinner layoutSpin = compactSpinner(layouts);
        if (watermarkSpec != null) {
            layoutSpin.setSelection(watermarkSpec.tiled ? 0 : (watermarkSpec.position + 1));
        }
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(-1, dp(48));
        spLp.topMargin = dp(8);
        box.addView(layoutSpin, spLp);

        String[] opacities = {"不透明度 20%", "不透明度 35%", "不透明度 50%", "不透明度 70%", "不透明度 90%"};
        final float[] opVals = {0.20f, 0.35f, 0.50f, 0.70f, 0.90f};
        Spinner opSpin = compactSpinner(opacities);
        opSpin.setSelection(1);
        if (watermarkSpec != null) {
            int best = 1;
            float bestDiff = 99f;
            for (int i = 0; i < opVals.length; i++) {
                float d = Math.abs(opVals[i] - watermarkSpec.opacity);
                if (d < bestDiff) { bestDiff = d; best = i; }
            }
            opSpin.setSelection(best);
        }
        box.addView(opSpin, spLp);

        String[] colors = {"白色（带黑描边）", "中灰", "墨黑", "印泥红", "签字蓝"};
        final int[] colorVals = {Color.WHITE, 0xFF6B7280, 0xFF111827, 0xFFC62828, 0xFF1D4ED8};
        Spinner colorSpin = compactSpinner(colors);
        colorSpin.setSelection(1);
        if (watermarkSpec != null) {
            if (watermarkSpec.whiteWithOutline) {
                colorSpin.setSelection(0);
            } else {
                for (int i = 1; i < colorVals.length; i++) {
                    if (colorVals[i] == watermarkSpec.colorArgb) colorSpin.setSelection(i);
                }
            }
        }
        box.addView(colorSpin, spLp);

        String[] scales = {"字号：小 (2.5%)", "字号：标准 (4.5%)", "字号：偏大 (7%)", "字号：大号 (10%)"};
        final float[] scaleVals = {0.025f, 0.045f, 0.07f, 0.10f};
        Spinner scaleSpin = compactSpinner(scales);
        scaleSpin.setSelection(1);
        if (watermarkSpec != null) {
            int best = 1;
            float bestDiff = 99f;
            for (int i = 0; i < scaleVals.length; i++) {
                float d = Math.abs(scaleVals[i] - watermarkSpec.fontScale);
                if (d < bestDiff) { bestDiff = d; best = i; }
            }
            scaleSpin.setSelection(best);
        }
        box.addView(scaleSpin, spLp);

        EditText rangeInput = new EditText(this);
        rangeInput.setHint("PDF 页码范围（留空=全部页，如 1,3-5）");
        rangeInput.setText(watermarkSpec != null ? watermarkSpec.pageRangeSpec : "");
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
        rLp.topMargin = dp(8);
        box.addView(rangeInput, rLp);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("设置文字水印（图片 & PDF 通用）")
                .setView(scroll)
                .setNeutralButton("清除水印", (d, w) -> {
                    watermarkSpec = null;
                    syncWatermarkPreview();
                    toast("已清除文字水印");
                })
                .setNegativeButton("取消", null)
                .setPositiveButton("应用", (d, w) -> {
                    String txt = textInput.getText().toString().trim();
                    if (txt.isEmpty()) {
                        watermarkSpec = null;
                        syncWatermarkPreview();
                        toast("水印文字为空，已关闭水印");
                        return;
                    }
                    String rangeSpec = rangeInput.getText().toString().trim();
                    if (baseIsPdf && pdfPageCount > 0 && !rangeSpec.isEmpty()) {
                        try {
                            PdfSecurityCore.parsePageRanges(rangeSpec, pdfPageCount);
                        } catch (IllegalArgumentException ex) {
                            toast(ex.getMessage());
                            return;
                        }
                    }
                    int lPos = layoutSpin.getSelectedItemPosition();
                    boolean tiled = lPos == 0;
                    int pos = tiled ? PdfSecurityCore.POS_CENTER : Math.max(0, lPos - 1);
                    float angle = (tiled || pos == PdfSecurityCore.POS_CENTER) ? -30f : 0f;
                    int cIdx = Math.max(0, Math.min(colorVals.length - 1, colorSpin.getSelectedItemPosition()));
                    boolean whiteOutline = cIdx == 0;
                    watermarkSpec = new PdfSecurityCore.WatermarkSpec(
                            txt,
                            tiled,
                            pos,
                            opVals[Math.max(0, Math.min(opVals.length - 1, opSpin.getSelectedItemPosition()))],
                            colorVals[cIdx],
                            whiteOutline,
                            scaleVals[Math.max(0, Math.min(scaleVals.length - 1, scaleSpin.getSelectedItemPosition()))],
                            angle,
                            rangeSpec);
                    syncWatermarkPreview();
                    toast("已启用文字水印：" + txt);
                }).show();
    }

    private void syncWatermarkPreview() {
        boolean active = watermarkSpec != null && watermarkSpec.isActive();
        if (watermarkBtn != null) {
            watermarkBtn.setText(active ? "水印✓" : "文字水印");
            styleButton(watermarkBtn, active);
        }
        boolean visibleOnPage = active;
        if (active && baseIsPdf && pdfPageCount > 0 && !watermarkSpec.pageRangeSpec.isEmpty()) {
            try {
                visibleOnPage = PdfSecurityCore.parsePageRanges(watermarkSpec.pageRangeSpec, pdfPageCount)
                        .contains(currentPageIndex);
            } catch (IllegalArgumentException ex) {
                visibleOnPage = false;
            }
        }
        if (composeView != null) {
            composeView.setWatermark(watermarkSpec, visibleOnPage);
        }
    }

    private void exportComposed() {
        List<StampComposeView.PlacedStamp> all = new ArrayList<>(composeView.allStamps());
        boolean hasWatermark = watermarkSpec != null && watermarkSpec.isActive();
        if (all.isEmpty() && !hasWatermark) {
            toast("还没有贴图章/签名，也未设置文字水印");
            return;
        }
        if (baseIsPdf) {
            if (basePdfFile == null) { toast("请先选择 PDF 文件"); return; }
            promptPdfExportOptions(all, watermarkSpec);
        } else {
            if (fullBaseImage == null || fullBaseImage.isRecycled()) { toast("请先选择图片或 PDF"); return; }
            exportImageWithStampsAndWatermark(all, watermarkSpec);
        }
    }

    private void promptPdfExportOptions(List<StampComposeView.PlacedStamp> all,
                                        PdfSecurityCore.WatermarkSpec wm) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(10), dp(18), dp(4));

        CheckBox encBox = check("导出时同时用 AES-256 密码加密", false, c -> { });
        EditText pwdInput = passwordField("打开密码（勾选加密时填写）");
        pwdInput.setEnabled(false);
        encBox.setOnCheckedChangeListener((b, c) -> pwdInput.setEnabled(c));
        box.addView(encBox);
        box.addView(pwdInput);

        new AlertDialog.Builder(this)
                .setTitle("导出 PDF")
                .setMessage("将为添加的签章/水印写入 PocketKit 标记与校验信息（原 PDF 不修改）。")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("导出", (d, w) -> {
                    PdfSecurityCore.EncryptOptions encOpts = null;
                    if (encBox.isChecked()) {
                        try {
                            encOpts = PdfSecurityCore.validateEncryptOptions(
                                    pwdInput.getText().toString(), "", true, false, false, 256);
                        } catch (IllegalArgumentException ex) {
                            toast(ex.getMessage());
                            return;
                        }
                    }
                    exportPdf(all, wm, encOpts);
                })
                .show();
    }

    private void exportPdf(List<StampComposeView.PlacedStamp> all,
                           PdfSecurityCore.WatermarkSpec wm,
                           PdfSecurityCore.EncryptOptions encOpts) {
        toast("正在合成 PDF…");
        final File srcPdf = basePdfFile;
        worker.execute(() -> {
            File out = null;
            try {
                out = MediaIo.scratch(this, ".pdf");
                PdfStampOps.applyStampsAndWatermarkToPdf(srcPdf, out, null, all, wm, encOpts);
                final File ready = out;
                String prefix = encOpts != null ? "已签章加密-" : "已签章水印-";
                UiLifecycle.runIfAlive(StampStudioActivity.this, () -> launchSaveFile(ready, "application/pdf",
                        prefix + StampLibrary.defaultDateLabel() + ".pdf"));
            } catch (Exception | OutOfMemoryError ex) {
                if (out != null) out.delete();
                reportError(ex);
            }
        });
    }

    private void exportImageWithStampsAndWatermark(List<StampComposeView.PlacedStamp> all,
                                                   PdfSecurityCore.WatermarkSpec wm) {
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
                List<String> labels = new ArrayList<>();
                int appliedStamps = 0;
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
                    appliedStamps++;
                    if (s.label != null && !s.label.trim().isEmpty()) labels.add(s.label.trim());
                }
                paint.setXfermode(null);
                if (wm != null && wm.isActive()) {
                    WatermarkRenderer.drawWatermark(canvas, bw, bh, wm);
                }

                ByteArrayOutputStream pngBuf = new ByteArrayOutputStream();
                if (!canvasBmp.compress(Bitmap.CompressFormat.PNG, 100, pngBuf)) {
                    throw new IOException("PNG 编码失败");
                }
                byte[] rawPng = pngBuf.toByteArray();
                String pixelSha = PdfSecurityCore.sha256Hex(rawPng);
                PdfSecurityCore.StampMeta meta = new PdfSecurityCore.StampMeta(
                        1,
                        System.currentTimeMillis(),
                        labels,
                        wm != null && wm.isActive() ? wm.text : "",
                        appliedStamps,
                        wm != null && wm.isActive() ? 1 : 0,
                        pixelSha);
                byte[] taggedPng = PdfSecurityCore.injectPngTextChunk(
                        rawPng, PdfSecurityCore.PNG_TEXT_KEY, meta.toAsciiJson());

                out = MediaIo.scratch(this, ".png");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(taggedPng);
                }
                final File ready = out;
                UiLifecycle.runIfAlive(StampStudioActivity.this, () -> launchSaveFile(ready, "image/png",
                        "已签章水印-" + StampLibrary.defaultDateLabel() + ".png"));
            } catch (Exception | OutOfMemoryError ex) {
                if (out != null) out.delete();
                reportError(ex);
            } finally {
                if (canvasBmp != null && !canvasBmp.isRecycled()) canvasBmp.recycle();
            }
        });
    }

    // ------------------------------------------------------------ Tab 4: PDF Security & Extraction/Verification

    private View buildSecurityTab() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(10), dp(6), dp(10), dp(16));
        scroll.addView(content);

        // Card 1: PDF Password Encrypt / Unlock
        LinearLayout encCard = card();
        TextView encTitle = label("PDF 密码加密与解密（纯离线 AES）", ink, 15);
        encTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        encCard.addView(encTitle);
        encCard.addView(label("不修改原文件，加密或解密后的副本均通过系统文件保存器另存。", muted, 12));

        LinearLayout pickSecRow = row();
        pickSecRow.setPadding(0, dp(8), 0, dp(4));
        weighted(pickSecRow, "选择 PDF", true, () -> pickDocument("application/pdf", REQ_PICK_SEC_PDF));
        secPdfLabel = label("未选择 PDF", muted, 12);
        secPdfLabel.setPadding(dp(8), 0, 0, 0);
        pickSecRow.addView(secPdfLabel, new LinearLayout.LayoutParams(0, -2, 1.8f));
        encCard.addView(pickSecRow);

        secUserPwdInput = passwordField("打开密码（加密必填 / 解密输入此密码）");
        encCard.addView(secUserPwdInput);
        secOwnerPwdInput = passwordField("所有者密码（加密可选，留空同打开密码）");
        encCard.addView(secOwnerPwdInput);

        LinearLayout permRow = row();
        permRow.setPadding(0, dp(4), 0, dp(4));
        secAllowPrintBox = check("允许打印", true, c -> { });
        secAllowCopyBox = check("允许复制文本", false, c -> { });
        secAllowModifyBox = check("允许修改", false, c -> { });
        permRow.addView(secAllowPrintBox, new LinearLayout.LayoutParams(0, -2, 1));
        permRow.addView(secAllowCopyBox, new LinearLayout.LayoutParams(0, -2, 1.1f));
        permRow.addView(secAllowModifyBox, new LinearLayout.LayoutParams(0, -2, 1));
        encCard.addView(permRow);

        String[] aesOpts = {"加密强度：AES-256（推荐）", "加密强度：AES-128（高兼容）"};
        secAesSpinner = compactSpinner(aesOpts);
        LinearLayout.LayoutParams aesLp = new LinearLayout.LayoutParams(-1, dp(48));
        aesLp.bottomMargin = dp(8);
        encCard.addView(secAesSpinner, aesLp);

        LinearLayout secBtns = row();
        weighted(secBtns, "加密并另存 PDF", true, this::runEncryptPdf);
        weighted(secBtns, "解密并另存 PDF", false, this::runUnlockPdf);
        encCard.addView(secBtns);
        content.addView(encCard);

        // Card 2: Extraction, Removal & Verification
        LinearLayout extCard = card();
        LinearLayout.LayoutParams extLp = new LinearLayout.LayoutParams(-1, -2);
        extLp.topMargin = dp(10);
        extCard.setLayoutParams(extLp);

        TextView extTitle = label("签章 / 水印提取、移除与验真", ink, 15);
        extTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        extCard.addView(extTitle);
        extCard.addView(label("检查 PDF 数字签名、PocketKit 签章/水印标记与 SHA-256 摘要；支持提取 PDF 内嵌图片/印章、移除 PocketKit 标记图层，或清除 PNG 嵌入校验信息。", muted, 12));

        LinearLayout pickExtRow = row();
        pickExtRow.setPadding(0, dp(8), 0, dp(6));
        weighted(pickExtRow, "检查 PDF", true, () -> pickDocument("application/pdf", REQ_PICK_INSPECT_PDF));
        weighted(pickExtRow, "检查图片", false, () -> pickDocument("image/*", REQ_PICK_INSPECT_IMG));
        extCard.addView(pickExtRow);

        inspectReportView = label("请选择 PDF 或图片开始检查与验真。", ink, 12.5f);
        inspectReportView.setPadding(dp(10), dp(10), dp(10), dp(10));
        inspectReportView.setBackground(ToolUi.fill(base, dp(10), outline, dp(1)));
        inspectReportView.setTextIsSelectable(true);
        extCard.addView(inspectReportView, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout extActs = row();
        extActs.setPadding(0, dp(8), 0, 0);
        extractLayersBtn = weighted(extActs, "提取图层/印章", false, this::runExtractAction);
        removeLayersBtn = weighted(extActs, "移除标记/元数据", false, this::runRemoveAction);
        extractLayersBtn.setEnabled(false);
        extractLayersBtn.setAlpha(0.4f);
        removeLayersBtn.setEnabled(false);
        removeLayersBtn.setAlpha(0.4f);
        extCard.addView(extActs);

        content.addView(extCard);
        return scroll;
    }

    private void runEncryptPdf() {
        if (secPdfUri == null) { toast("请先选择要加密的 PDF 文件"); return; }
        final PdfSecurityCore.EncryptOptions opts;
        try {
            int bits = secAesSpinner.getSelectedItemPosition() == 1 ? 128 : 256;
            opts = PdfSecurityCore.validateEncryptOptions(
                    secUserPwdInput.getText().toString(),
                    secOwnerPwdInput.getText().toString(),
                    secAllowPrintBox.isChecked(),
                    secAllowCopyBox.isChecked(),
                    secAllowModifyBox.isChecked(),
                    bits);
        } catch (IllegalArgumentException ex) {
            toast(ex.getMessage());
            return;
        }
        final Uri srcUri = secPdfUri;
        final String baseName = stripExtension(secPdfName != null ? secPdfName : "document");
        toast("正在加密 PDF…");
        worker.execute(() -> {
            File local = null;
            File out = null;
            try {
                local = MediaIo.toScratch(this, srcUri, ".pdf", new Cancel());
                out = MediaIo.scratch(this, ".pdf");
                PdfStampOps.encryptPdf(local, out, null, opts);
                final File ready = out;
                out = null;
                UiLifecycle.runIfAlive(StampStudioActivity.this, () -> launchSaveFile(ready, "application/pdf", baseName + "-encrypted.pdf"));
            } catch (Exception ex) {
                if (out != null) out.delete();
                reportError(ex);
            } finally {
                if (local != null) local.delete();
            }
        });
    }

    private void runUnlockPdf() {
        if (secPdfUri == null) { toast("请先选择要解密的 PDF 文件"); return; }
        final String pwd = secUserPwdInput.getText().toString();
        if (pwd.isEmpty()) { toast("请在「打开密码」栏输入该 PDF 的密码"); return; }
        final Uri srcUri = secPdfUri;
        final String baseName = stripExtension(secPdfName != null ? secPdfName : "document");
        toast("正在解密 PDF…");
        worker.execute(() -> {
            File local = null;
            File out = null;
            try {
                local = MediaIo.toScratch(this, srcUri, ".pdf", new Cancel());
                out = MediaIo.scratch(this, ".pdf");
                int pages = PdfStampOps.unlockPdf(local, out, pwd);
                final File ready = out;
                out = null;
                UiLifecycle.runIfAlive(StampStudioActivity.this, () -> {
                    toast("解密成功（共 " + pages + " 页），请选择保存位置");
                    launchSaveFile(ready, "application/pdf", baseName + "-unlocked.pdf");
                });
            } catch (Exception ex) {
                if (out != null) out.delete();
                reportError(ex);
            } finally {
                if (local != null) local.delete();
            }
        });
    }

    private void loadInspectPdf(Uri uri) {
        String name = MediaIo.displayName(this, uri);
        toast("正在检查 PDF…");
        worker.execute(() -> {
            File local = null;
            try {
                local = MediaIo.toScratch(this, uri, ".pdf", new Cancel());
                inspectPdfFileWithPassword(local, name, null);
            } catch (Exception ex) {
                if (local != null) local.delete();
                reportError(ex);
            }
        });
    }

    private void inspectPdfFileWithPassword(File pdfFile, String name, String password) {
        try {
            PdfStampOps.InspectionReport report = PdfStampOps.inspectPdf(pdfFile, password);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) { pdfFile.delete(); return; }
                clearInspectScratch();
                inspectScratchFile = pdfFile;
                inspectImageUri = null;
                inspectIsPdf = true;
                inspectPassword = password;
                inspectDisplayName = name;
                lastPdfReport = report;
                lastImgHasMeta = false;
                inspectReportView.setText(formatPdfReport(name, report));
                updateInspectButtons();
            });
        } catch (IOException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("已加密")) {
                UiLifecycle.runIfAlive(StampStudioActivity.this, () -> promptPasswordToInspectPdf(pdfFile, name));
            } else {
                pdfFile.delete();
                reportError(ex);
            }
        }
    }

    private void promptPasswordToInspectPdf(File pdfFile, String name) {
        if (isFinishing() || isDestroyed()) { pdfFile.delete(); return; }
        EditText input = passwordField("输入 PDF 打开密码");
        new AlertDialog.Builder(this)
                .setTitle("PDF 已加密")
                .setMessage("输入密码后即可检查签章、水印与内嵌图层：")
                .setView(input)
                .setNegativeButton("取消", (d, w) -> pdfFile.delete())
                .setOnCancelListener(d -> pdfFile.delete())
                .setPositiveButton("确定", (d, w) -> {
                    String pwd = input.getText().toString();
                    worker.execute(() -> inspectPdfFileWithPassword(pdfFile, name, pwd));
                })
                .show();
    }

    private void loadInspectImage(Uri uri) {
        String name = MediaIo.displayName(this, uri);
        toast("正在检查图片…");
        worker.execute(() -> {
            File local = null;
            try {
                local = MediaIo.toScratch(this, uri, ".img", new Cancel());
                byte[] bytes = Files.readAllBytes(local.toPath());
                String fileSha = PdfSecurityCore.sha256Hex(bytes);
                android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                boolean isPng = PdfSecurityCore.isPng(bytes);
                String rawMeta = isPng ? PdfSecurityCore.readPngTextChunk(bytes, PdfSecurityCore.PNG_TEXT_KEY) : null;
                PdfSecurityCore.StampMeta meta = PdfSecurityCore.StampMeta.fromAsciiJson(rawMeta);
                boolean integrityOk = false;
                if (meta != null && isPng && !meta.payloadSha256.isEmpty()) {
                    byte[] stripped = PdfSecurityCore.stripPngTextChunk(bytes, PdfSecurityCore.PNG_TEXT_KEY);
                    integrityOk = meta.payloadSha256.equalsIgnoreCase(PdfSecurityCore.sha256Hex(stripped));
                }
                String report = formatImageReport(name, opts.outWidth, opts.outHeight,
                        opts.outMimeType, fileSha, isPng, meta, integrityOk);
                final File ready = local;
                local = null;
                final boolean hasMeta = meta != null;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) { ready.delete(); return; }
                    clearInspectScratch();
                    inspectScratchFile = ready;
                    inspectImageUri = uri;
                    inspectIsPdf = false;
                    inspectPassword = null;
                    inspectDisplayName = name;
                    lastPdfReport = null;
                    lastImgHasMeta = hasMeta;
                    inspectReportView.setText(report);
                    updateInspectButtons();
                });
            } catch (Exception ex) {
                if (local != null) local.delete();
                reportError(ex);
            }
        });
    }

    private void updateInspectButtons() {
        boolean canExtract = inspectIsPdf
                ? (lastPdfReport != null && !lastPdfReport.embeddedImages.isEmpty())
                : (inspectImageUri != null);
        boolean canRemove = inspectIsPdf
                ? (lastPdfReport != null && (lastPdfReport.pocketKitStampLayers > 0 || lastPdfReport.pocketKitWatermarkLayers > 0))
                : lastImgHasMeta;
        extractLayersBtn.setEnabled(canExtract);
        extractLayersBtn.setAlpha(canExtract ? 1f : 0.4f);
        extractLayersBtn.setText(inspectIsPdf ? "提取内嵌图层/图片" : "送去抠图提章");
        removeLayersBtn.setEnabled(canRemove);
        removeLayersBtn.setAlpha(canRemove ? 1f : 0.4f);
        removeLayersBtn.setText(inspectIsPdf ? "移除标记图层" : "清除嵌入元数据");
    }

    private void runExtractAction() {
        if (!inspectIsPdf) {
            if (inspectImageUri != null) {
                switchTab(TAB_CUTOUT);
                loadCutoutImage(inspectImageUri);
            }
            return;
        }
        if (lastPdfReport == null || lastPdfReport.embeddedImages.isEmpty() || inspectScratchFile == null) {
            toast("该 PDF 未检测到可提取的嵌入式图片/印章图层");
            return;
        }
        List<PdfStampOps.ExtractedImageRef> imgs = lastPdfReport.embeddedImages;
        String[] labels = new String[imgs.size()];
        for (int i = 0; i < imgs.size(); i++) {
            PdfStampOps.ExtractedImageRef ref = imgs.get(i);
            labels[i] = "第 " + (ref.pageIndex + 1) + " 页 · " + ref.resourceName
                    + " (" + ref.width + "×" + ref.height + (ref.hasAlpha ? ", 透明层" : "") + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("选择要提取的 PDF 图层/图片（" + imgs.size() + "）")
                .setItems(labels, (d, which) -> extractChosenPdfImage(imgs.get(which)))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void extractChosenPdfImage(PdfStampOps.ExtractedImageRef ref) {
        final File pdf = inspectScratchFile;
        final String pwd = inspectPassword;
        if (pdf == null) return;
        toast("正在提取 " + ref.resourceName + "…");
        worker.execute(() -> {
            try {
                Bitmap bmp = PdfStampOps.extractPdfImage(pdf, pwd, ref.pageIndex, ref.resourceName);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) { bmp.recycle(); return; }
                    String[] actions = {"保存到本地图章库", "送去「抠图提章」继续精修", "导出透明 PNG"};
                    new AlertDialog.Builder(this)
                            .setTitle("已提取：" + ref.resourceName + " (" + bmp.getWidth() + "×" + bmp.getHeight() + ")")
                            .setItems(actions, (dd, w) -> {
                                if (w == 0) {
                                    handleFinishedStamp(bmp, "PDF提取-" + ref.resourceName, ACTION_SAVE_LIB);
                                } else if (w == 1) {
                                    replaceFullCropSource(bmp);
                                    rebuildWorkSource(true);
                                    switchTab(TAB_CUTOUT);
                                    toast("已载入抠图画布，可继续去背或裁边");
                                } else {
                                    exportBitmapPng(bmp, "extract-p" + (ref.pageIndex + 1) + "-" + ref.resourceName + ".png", true);
                                }
                            })
                            .setNegativeButton("取消", (dd, w) -> bmp.recycle())
                            .setOnCancelListener(dd -> bmp.recycle())
                            .show();
                });
            } catch (Exception | OutOfMemoryError ex) {
                reportError(ex);
            }
        });
    }

    private void runRemoveAction() {
        if (inspectScratchFile == null) return;
        if (inspectIsPdf) {
            final File pdf = inspectScratchFile;
            final String pwd = inspectPassword;
            final String baseName = stripExtension(inspectDisplayName != null ? inspectDisplayName : "document");
            toast("正在移除 PocketKit 标记图层…");
            worker.execute(() -> {
                File out = null;
                try {
                    out = MediaIo.scratch(this, ".pdf");
                    PdfStampOps.RemoveResult res = PdfStampOps.removeMarkedLayersFromPdf(pdf, out, pwd, true, true);
                    if (res.removedBlocks == 0) {
                        out.delete();
                        UiLifecycle.runIfAlive(StampStudioActivity.this, () -> toast("未找到可移除的 PocketKit 标记图层"));
                        return;
                    }
                    final File ready = out;
                    out = null;
                    UiLifecycle.runIfAlive(StampStudioActivity.this, () -> {
                        toast("已移除 " + res.removedBlocks + " 个标记图层（涉及 " + res.modifiedPages + " 页）");
                        launchSaveFile(ready, "application/pdf", baseName + "-cleaned.pdf");
                    });
                } catch (Exception ex) {
                    if (out != null) out.delete();
                    reportError(ex);
                }
            });
        } else if (lastImgHasMeta) {
            final File img = inspectScratchFile;
            final String baseName = stripExtension(inspectDisplayName != null ? inspectDisplayName : "image");
            toast("正在清除嵌入元数据…");
            worker.execute(() -> {
                File out = null;
                try {
                    byte[] raw = Files.readAllBytes(img.toPath());
                    byte[] cleaned = PdfSecurityCore.stripPngTextChunk(raw, PdfSecurityCore.PNG_TEXT_KEY);
                    out = MediaIo.scratch(this, ".png");
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(cleaned);
                    }
                    final File ready = out;
                    out = null;
                    UiLifecycle.runIfAlive(StampStudioActivity.this, () -> launchSaveFile(ready, "image/png", baseName + "-cleaned.png"));
                } catch (Exception ex) {
                    if (out != null) out.delete();
                    reportError(ex);
                }
            });
        }
    }

    private static String formatPdfReport(String name, PdfStampOps.InspectionReport r) {
        StringBuilder sb = new StringBuilder();
        sb.append("文件：").append(name).append('\n');
        sb.append("页数：").append(r.pageCount).append(" 页  |  加密状态：").append(r.encrypted ? "已加密" : "未加密").append('\n');
        sb.append("SHA-256：").append(PdfSecurityCore.shortSha256(r.fileSha256)).append('\n');
        if (!r.title.isEmpty() || !r.author.isEmpty()) {
            sb.append("文档信息：").append(r.title).append(r.author.isEmpty() ? "" : " / " + r.author).append('\n');
        }
        sb.append("\n【数字签名域】");
        if (r.signatures.isEmpty()) {
            sb.append("无标准 PDF 数字签名域\n");
        } else {
            sb.append("检测到 ").append(r.signatures.size()).append(" 个：\n");
            for (PdfStampOps.SignatureSummary s : r.signatures) {
                sb.append("  · ").append(s.name.isEmpty() ? "未命名签名" : s.name);
                if (!s.signTime.isEmpty()) sb.append(" (").append(s.signTime).append(')');
                if (!s.filter.isEmpty()) sb.append(" [").append(s.filter).append(']');
                sb.append('\n');
            }
        }
        sb.append("\n【PocketKit 签章/水印验真】\n");
        sb.append("  · 标记图层：签章 ").append(r.pocketKitStampLayers)
                .append(" 处，水印 ").append(r.pocketKitWatermarkLayers).append(" 页\n");
        if (r.pocketKitMeta != null) {
            String time = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                    .format(new Date(r.pocketKitMeta.timestampMs));
            sb.append("  · 元数据记录：").append(time);
            if (!r.pocketKitMeta.watermarkText.isEmpty()) {
                sb.append("，水印「").append(r.pocketKitMeta.watermarkText).append('」');
            }
            if (!r.pocketKitMeta.stampLabels.isEmpty()) {
                sb.append("，图章 ").append(r.pocketKitMeta.stampLabels);
            }
            sb.append('\n');
            sb.append("  · 完整性核验：").append(r.pocketKitLayersMatchMeta ? "✓ 标记图层与元数据一致" : "⚠ 标记图层数与记录不一致（可能被修改）").append('\n');
        } else {
            sb.append("  · 未检测到 PocketKit 嵌入元数据（若是外部工具生成的已烤死水印/印章，无法自动移除，但可尝试提取内嵌图片）\n");
        }
        sb.append("\n【可提取内嵌图片/图层】共 ").append(r.embeddedImages.size()).append(" 项");
        return sb.toString();
    }

    private static String formatImageReport(String name, int w, int h, String mime,
                                            String fileSha, boolean isPng,
                                            PdfSecurityCore.StampMeta meta, boolean integrityOk) {
        StringBuilder sb = new StringBuilder();
        sb.append("文件：").append(name).append('\n');
        sb.append("尺寸：").append(w).append(" × ").append(h)
                .append("  |  格式：").append(mime == null ? "未知" : mime).append('\n');
        sb.append("SHA-256：").append(PdfSecurityCore.shortSha256(fileSha)).append('\n');
        sb.append("\n【PocketKit 签章/水印验真】\n");
        if (meta != null) {
            String time = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                    .format(new Date(meta.timestampMs));
            sb.append("  · 嵌入时间：").append(time).append('\n');
            sb.append("  · 记录图章：").append(meta.stampCount).append(" 枚 ")
                    .append(meta.stampLabels.isEmpty() ? "" : meta.stampLabels.toString()).append('\n');
            if (!meta.watermarkText.isEmpty()) {
                sb.append("  · 记录水印：「").append(meta.watermarkText).append("」\n");
            }
            sb.append("  · 像素哈希核验：").append(integrityOk ? "✓ 图像数据完整未篡改" : "⚠ 图像内容已被重新编辑或压缩").append('\n');
        } else if (isPng) {
            sb.append("  · 未检测到 PocketKit-StampMeta 块（像素水印已融合，可通过「送去抠图提章」提取红章或签名）。\n");
        } else {
            sb.append("  · 非 PNG 格式不含 PocketKit tEXt 校验块（可通过「送去抠图提章」提取红章或签名）。\n");
        }
        return sb.toString();
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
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
                UiLifecycle.runIfAlive(StampStudioActivity.this, () -> launchSaveFile(ready, "image/png", fileName));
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
            case REQ_PICK_SEC_PDF: {
                secPdfUri = uri;
                secPdfName = MediaIo.displayName(this, uri);
                secPdfLabel.setText("已选：" + secPdfName);
                break;
            }
            case REQ_PICK_INSPECT_PDF: loadInspectPdf(uri); break;
            case REQ_PICK_INSPECT_IMG: loadInspectImage(uri); break;
            case REQ_SAVE_FILE: {
                File file = preparedExport;
                String name = preparedTitle;
                preparedExport = null;
                if (file == null) return;
                worker.execute(() -> {
                    try {
                        MediaIo.publish(this, uri, file);
                        UiLifecycle.runIfAlive(StampStudioActivity.this, () -> toast("已保存：" + name + "（原文件未修改）"));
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
        for (int i = 0; i < 4; i++) {
            tabPanels[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
            styleButton(tabBtns[i], i == tab);
        }
    }

    private void clearInspectScratch() {
        if (inspectScratchFile != null) {
            inspectScratchFile.delete();
            inspectScratchFile = null;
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
        clearInspectScratch();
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

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(12), dp(12), dp(12), dp(12));
        c.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));
        surfaceCards.add(c);
        return c;
    }

    private EditText passwordField(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(muted);
        et.setTextColor(ink);
        et.setTextSize(13.5f);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        themedInputs.add(et);
        return et;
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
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
        themedSpinners.add(s);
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
        r.addView(bar, new LinearLayout.LayoutParams(0, dp(48), 1));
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
