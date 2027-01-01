package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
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
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;

import cn.xianhua.pocketkit.vault.CredentialFieldSuggester;
import cn.xianhua.pocketkit.vault.GitHubVaultSyncTransport;
import cn.xianhua.pocketkit.vault.PasswordGenerator;
import cn.xianhua.pocketkit.vault.Pkv1Header;
import cn.xianhua.pocketkit.vault.SecureNoteLineEditor;
import cn.xianhua.pocketkit.vault.SensitiveClipboardHelper;
import cn.xianhua.pocketkit.vault.TotpConfig;
import cn.xianhua.pocketkit.vault.TotpCountdownRingView;
import cn.xianhua.pocketkit.vault.TotpEngine;
import cn.xianhua.pocketkit.vault.VaultBiometricKeyStore;
import cn.xianhua.pocketkit.vault.VaultBiometricPrompt;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultDocumentImporter;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultFilter;
import cn.xianhua.pocketkit.vault.VaultImportParser;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultSessionManager;
import cn.xianhua.pocketkit.vault.VaultStore;
import cn.xianhua.pocketkit.vault.VaultSyncEngine;
import cn.xianhua.pocketkit.vault.WebDavVaultSyncTransport;
import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.OtpAuthUriParser;
import cn.xianhua.pocketkit.vault.totp.TotpSpec;

/**
 * Canonical standalone zero-knowledge offline password &amp; secure-note vault Activity ({@code D06}).
 *
 * <p>Built with pure Java 17 native Android Views (zero XML layouts), protected by
 * {@link WindowManager.LayoutParams#FLAG_SECURE} on the activity window and every dialog,
 * coordinated through the process-wide {@link VaultSessionManager}, and backed by the versioned
 * {@code PKV1} ({@code Argon2id + AES-256-GCM}) {@link VaultStore}. Static initializers perform
 * zero Android runtime or native calls so host JDK 17 reflection probes succeed.
 */
public final class VaultActivity extends Activity {

    public static final String TOOL_ID_VAULT = "D06";
    public static final String TOOL_ID_TOTP = "S02";

    public static boolean supports(String id) {
        return TOOL_ID_VAULT.equals(id) || TOOL_ID_TOTP.equals(id);
    }

    public static String limitation(String id) {
        if (TOOL_ID_VAULT.equals(id)) {
            return "完全离线零知识加密（Argon2id + AES-256-GCM）；主密码本地加密，可选硬件绑定生物识别解锁（Android 9+）；云同步仅通过 HTTPS 传输 PKV1 密文，不落盘明文口令或令牌。";
        }
        if (TOOL_ID_TOTP.equals(id)) {
            return "完全离线 TOTP 6/8 位动态口令验证器，与离线密码保险库共享同一本地 PKV1 加密存储，支持离线扫码、otpauth 链接导入与敏感剪贴板自动清理。";
        }
        return "";
    }

    private static final int REQ_EXPORT_BACKUP = 4101;
    private static final int REQ_IMPORT_BACKUP = 4102;
    private static final int REQ_PICK_DOCUMENT = 4103;
    private static final int REQ_SCAN_TOTP_QR = 4104;
    private static final long TOTP_TICK_INTERVAL_MS = 250L;

    private static final String SYNC_META_PREFS = "vault_sync_meta";
    private static final String KEY_WEBDAV_URL = "webdav_url";
    private static final String KEY_WEBDAV_USER = "webdav_user";
    private static final String KEY_GH_REPO = "gh_repo";
    private static final String KEY_GH_BRANCH = "gh_branch";
    private static final String KEY_GH_PATH = "gh_path";
    private static final String KEY_GRACE_PERIOD_MS = "grace_period_ms";

    private static final long[] GRACE_OPTIONS_MS = {
            VaultSessionManager.GRACE_IMMEDIATE_MS,
            VaultSessionManager.GRACE_15_SECONDS_MS,
            VaultSessionManager.GRACE_30_SECONDS_MS,
            VaultSessionManager.GRACE_60_SECONDS_MS
    };
    private static final String[] GRACE_LABELS = {
            "切到后台立即锁定",
            "后台 15 秒后锁定",
            "后台 30 秒后锁定（默认）",
            "后台 60 秒后锁定"
    };

    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private VaultSessionManager sessionManager;
    private VaultStore vaultStore;
    private VaultBiometricKeyStore biometricKeyStore;
    private CancellationSignal activeBiometricCancel;

    private boolean dark;
    private int ink;
    private int muted;
    private int surface;
    private int accent;
    private int baseBg;
    private int outline;
    private int danger;
    private int selectedLineBg;
    private int markedLineBg;

    private LinearLayout root;
    private LinearLayout lockContainer;
    private LinearLayout workspaceContainer;
    private Button lockBtn;
    private Button settingsBtn;
    private TextView statusBanner;
    private EditText searchInput;
    private Button clearSearchBtn;
    private LinearLayout scopeTabRow;
    private HorizontalScrollView categoryChipScroll;
    private LinearLayout categoryChipRow;
    private LinearLayout entryListContainer;
    private TextView emptyHintView;

    private VaultDocument currentDocument;
    private String launchToolId = TOOL_ID_VAULT;
    private VaultFilter.Scope activeScope = VaultFilter.Scope.ALL;
    private String selectedCategory = "";
    private String searchQuery = "";
    private VaultDocumentImporter.StagedDocument pendingStagedDocument;
    private boolean busy;

    private final List<TotpCardBinding> activeTotpBindings = new ArrayList<>();
    private Handler totpTickerHandler;
    private boolean totpTickerRunning;
    private final Runnable totpTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!totpTickerRunning || isFinishing() || isDestroyed()) {
                return;
            }
            refreshVisibleTotpCards();
            if (totpTickerHandler != null) {
                totpTickerHandler.postDelayed(this, TOTP_TICK_INTERVAL_MS);
            }
        }
    };

    private static final class TotpCardBinding {
        final VaultEntry entry;
        final TextView codeView;
        final TotpCountdownRingView ringView;
        String currentRawCode = "";

        TotpCardBinding(VaultEntry entry, TextView codeView, TotpCountdownRingView ringView) {
            this.entry = entry;
            this.codeView = codeView;
            this.ringView = ringView;
        }
    }

    private static final class TotpDraft {
        final String issuer;
        final String account;
        final String secret;
        final TotpEngine.Algorithm algorithm;
        final int digits;
        final int periodSeconds;

        TotpDraft(String issuer, String account, String secret,
                  TotpEngine.Algorithm algorithm, int digits, int periodSeconds) {
            this.issuer = issuer == null ? "" : issuer;
            this.account = account == null ? "" : account;
            this.secret = secret == null ? "" : secret;
            this.algorithm = algorithm == null ? TotpEngine.Algorithm.SHA1 : algorithm;
            this.digits = (digits == 8) ? 8 : TotpEngine.DEFAULT_DIGITS;
            this.periodSeconds = periodSeconds > 0 ? periodSeconds : TotpEngine.DEFAULT_PERIOD_SECONDS;
        }
    }

    private final VaultSessionManager.SessionListener sessionListener =
            new VaultSessionManager.SessionListener() {
                @Override
                public void onDocumentUpdated(VaultDocument document) {
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        currentDocument = document;
                        if (workspaceContainer != null && workspaceContainer.getVisibility() == View.VISIBLE) {
                            refreshTabsAndList();
                        }
                    });
                }

                @Override
                public void onVaultLocked(VaultSessionManager.LockReason reason) {
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        String msg = reason == VaultSessionManager.LockReason.BACKGROUND_IMMEDIATE
                                || reason == VaultSessionManager.LockReason.BACKGROUND_TIMEOUT
                                ? "已自动锁定保险库并清零内存密钥"
                                : "保险库已锁定";
                        handleLockedUi(msg);
                    });
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Never restore sensitive vault UI state from savedInstanceState.
        super.onCreate(null);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        sessionManager = VaultSessionManager.forContext(this);
        vaultStore = sessionManager.getStore();
        biometricKeyStore = VaultBiometricKeyStore.forContext(this);
        totpTickerHandler = new Handler(Looper.getMainLooper());

        String extraToolId = getIntent() == null ? null : getIntent().getStringExtra("tool_id");
        launchToolId = TOOL_ID_TOTP.equals(extraToolId) ? TOOL_ID_TOTP : TOOL_ID_VAULT;
        activeScope = TOOL_ID_TOTP.equals(launchToolId) ? VaultFilter.Scope.TOTP : VaultFilter.Scope.ALL;

        SharedPreferences prefs = getSharedPreferences(SYNC_META_PREFS, MODE_PRIVATE);
        if (prefs.contains(KEY_GRACE_PERIOD_MS)) {
            sessionManager.setGracePeriodMs(
                    prefs.getLong(KEY_GRACE_PERIOD_MS, VaultSessionManager.DEFAULT_GRACE_PERIOD_MS));
        }

        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ink = Color.parseColor(dark ? "#E7EEFC" : "#172D4D");
        muted = Color.parseColor(dark ? "#A8B8D1" : "#61718A");
        surface = Color.parseColor(dark ? "#1B293E" : "#FFFFFF");
        accent = Color.parseColor(dark ? "#9BBCFF" : "#2264DC");
        baseBg = Color.parseColor(dark ? "#101B2B" : "#F3F6FB");
        outline = Color.parseColor(dark ? "#40516C" : "#D7E0ED");
        danger = Color.parseColor("#B3261E");
        selectedLineBg = dark ? Color.argb(80, 155, 188, 255) : Color.argb(45, 34, 100, 220);
        markedLineBg = dark ? Color.argb(42, 168, 184, 209) : Color.argb(28, 97, 113, 138);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(baseBg);
        root.setPadding(dp(16), 0, dp(16), 0);
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        root.setSaveFromParentEnabled(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets edge = WindowInsetsHelper.edgeInsets(insets, true);
            v.setPadding(dp(16) + edge.left, edge.top, dp(16) + edge.right, edge.bottom);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }

        root.addView(buildHeader());

        statusBanner = new TextView(this);
        ToolUi.text(statusBanner, muted, 13);
        statusBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        statusBanner.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));
        statusBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(-1, -2);
        bannerLp.bottomMargin = dp(8);
        root.addView(statusBanner, bannerLp);

        lockContainer = new LinearLayout(this);
        lockContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(lockContainer, new LinearLayout.LayoutParams(-1, 0, 1));

        workspaceContainer = buildWorkspace();
        workspaceContainer.setVisibility(View.GONE);
        root.addView(workspaceContainer, new LinearLayout.LayoutParams(-1, 0, 1));

        syncUiWithSession();

        setContentView(root);
        // Must obtain WindowInsetsController strictly after setContentView and before requestApplyInsets.
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
        }
        root.requestApplyInsets();
    }

    @Override
    protected void onStart() {
        super.onStart();
        sessionManager.addListener(sessionListener);
        sessionManager.onForegroundActivityStarted(this);
        syncUiWithSession();
        if (workspaceContainer != null && workspaceContainer.getVisibility() == View.VISIBLE) {
            startTotpTicker();
        }
    }

    @Override
    protected void onStop() {
        stopTotpTicker();
        cancelActiveBiometric();
        sessionManager.removeListener(sessionListener);
        sessionManager.onForegroundActivityStopped(this, isChangingConfigurations());
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        // Intentionally do not save sensitive vault UI state into the instance bundle.
    }

    @Override
    protected void onDestroy() {
        stopTotpTicker();
        activeTotpBindings.clear();
        cancelActiveBiometric();
        sessionManager.removeListener(sessionListener);
        pendingStagedDocument = null;
        currentDocument = null;
        workers.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SCAN_TOTP_QR) {
            if (resultCode != RESULT_OK || data == null) {
                return;
            }
            String fallback = data.getStringExtra(TotpQrScannerActivity.EXTRA_FALLBACK_ACTION);
            if (TotpQrScannerActivity.FALLBACK_PASTE_URI.equals(fallback)) {
                openTotpEditor(null, null, true);
                return;
            }
            if (TotpQrScannerActivity.FALLBACK_MANUAL.equals(fallback)) {
                openTotpEditor(null, null, false);
                return;
            }
            String secret = data.getStringExtra(TotpQrScannerActivity.EXTRA_SECRET);
            if (secret != null && !secret.trim().isEmpty()) {
                TotpDraft draft = new TotpDraft(
                        data.getStringExtra(TotpQrScannerActivity.EXTRA_ISSUER),
                        data.getStringExtra(TotpQrScannerActivity.EXTRA_ACCOUNT),
                        secret,
                        TotpEngine.Algorithm.fromNameOrDefault(
                                data.getStringExtra(TotpQrScannerActivity.EXTRA_ALGORITHM)),
                        data.getIntExtra(TotpQrScannerActivity.EXTRA_DIGITS, TotpEngine.DEFAULT_DIGITS),
                        data.getIntExtra(TotpQrScannerActivity.EXTRA_PERIOD, TotpEngine.DEFAULT_PERIOD_SECONDS)
                );
                openTotpEditor(null, draft, false);
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_BACKUP) {
            performBackupExport(uri);
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            promptBackupImportPassword(uri);
        } else if (requestCode == REQ_PICK_DOCUMENT) {
            importStagedDocumentFromUri(uri);
        }
    }

    private void syncUiWithSession() {
        if (sessionManager.isUnlocked()) {
            try {
                enterWorkspace(sessionManager.getDocument());
            } catch (VaultException ex) {
                handleLockedUi(null);
            }
        } else {
            handleLockedUi(null);
        }
    }

    // ---------------- Header & Top-Level Layout ----------------

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, dp(4), 0, dp(6));

        Button back = new Button(this);
        back.setText("返回");
        back.setAllCaps(false);
        ToolUi.text(back, accent, 15);
        ToolUi.touch(back, dp(48));
        back.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(68), dp(48)));

        TextView title = new TextView(this);
        String pageTitle = getIntent() == null ? null : getIntent().getStringExtra("title");
        if (pageTitle == null || pageTitle.trim().isEmpty()) {
            pageTitle = "离线密码保险库";
        }
        title.setText(pageTitle);
        ToolUi.text(title, ink, 20);
        title.setTypeface(null, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        lockBtn = makeOutlineButton("锁定");
        lockBtn.setVisibility(View.GONE);
        lockBtn.setOnClickListener(v -> sessionManager.lock(VaultSessionManager.LockReason.MANUAL));
        LinearLayout.LayoutParams lockLp = new LinearLayout.LayoutParams(-2, dp(38));
        lockLp.rightMargin = dp(6);
        header.addView(lockBtn, lockLp);

        settingsBtn = makeOutlineButton("设置/同步");
        settingsBtn.setVisibility(View.GONE);
        settingsBtn.setOnClickListener(v -> openSettingsSheet());
        header.addView(settingsBtn, new LinearLayout.LayoutParams(-2, dp(38)));

        return header;
    }

    private LinearLayout buildWorkspace() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // Instant local search bar
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setPadding(dp(12), dp(4), dp(8), dp(4));
        searchRow.setBackground(ToolUi.fill(surface, dp(16), outline, dp(1)));

        searchInput = new EditText(this);
        searchInput.setHint("即时搜索标题、账号、网址、分类、备注或自定义字段…");
        searchInput.setTextColor(ink);
        searchInput.setHintTextColor(muted);
        searchInput.setBackground(null);
        searchInput.setSingleLine(true);
        searchInput.setSaveEnabled(false);
        searchInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        ToolUi.text(searchInput, ink, 15);
        searchInput.setMinHeight(dp(44));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s == null ? "" : s.toString();
                if (clearSearchBtn != null) {
                    clearSearchBtn.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                }
                refreshEntryList();
            }
        });
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(0, -2, 1));

        clearSearchBtn = makeOutlineButton("清除");
        clearSearchBtn.setVisibility(View.GONE);
        clearSearchBtn.setOnClickListener(v -> searchInput.setText(""));
        searchRow.addView(clearSearchBtn, new LinearLayout.LayoutParams(-2, dp(34)));

        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(-1, -2);
        searchLp.bottomMargin = dp(8);
        container.addView(searchRow, searchLp);

        // Filter scope tabs
        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        scopeTabRow = new LinearLayout(this);
        scopeTabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabScroll.addView(scopeTabRow);
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(-1, -2);
        tabLp.bottomMargin = dp(6);
        container.addView(tabScroll, tabLp);

        // Dynamic category chips (shown when Category tab is selected)
        categoryChipScroll = new HorizontalScrollView(this);
        categoryChipScroll.setHorizontalScrollBarEnabled(false);
        categoryChipScroll.setVisibility(View.GONE);
        categoryChipRow = new LinearLayout(this);
        categoryChipRow.setOrientation(LinearLayout.HORIZONTAL);
        categoryChipScroll.addView(categoryChipRow);
        LinearLayout.LayoutParams catLp = new LinearLayout.LayoutParams(-1, -2);
        catLp.bottomMargin = dp(8);
        container.addView(categoryChipScroll, catLp);

        // Scrollable entry list
        ScrollView listScroll = new ScrollView(this);
        listScroll.setFillViewport(true);
        LinearLayout listWrapper = new LinearLayout(this);
        listWrapper.setOrientation(LinearLayout.VERTICAL);
        listWrapper.setPadding(0, dp(4), 0, dp(16));

        entryListContainer = new LinearLayout(this);
        entryListContainer.setOrientation(LinearLayout.VERTICAL);
        listWrapper.addView(entryListContainer, new LinearLayout.LayoutParams(-1, -2));

        emptyHintView = new TextView(this);
        ToolUi.text(emptyHintView, muted, 14);
        emptyHintView.setGravity(Gravity.CENTER);
        emptyHintView.setPadding(dp(16), dp(32), dp(16), dp(32));
        emptyHintView.setVisibility(View.GONE);
        listWrapper.addView(emptyHintView, new LinearLayout.LayoutParams(-1, -2));

        listScroll.addView(listWrapper);
        container.addView(listScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // Bottom primary action bar
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setPadding(0, dp(8), 0, dp(8));

        Button newEntryBtn = makePrimaryButton("+ 新建条目");
        newEntryBtn.setOnClickListener(v -> openEntryEditor(null));
        LinearLayout.LayoutParams newLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
        newLp.rightMargin = dp(6);
        bottomBar.addView(newEntryBtn, newLp);

        Button newTotpBtn = makeOutlineButton("+ TOTP");
        newTotpBtn.setMinHeight(dp(48));
        newTotpBtn.setOnClickListener(v -> openTotpEditor(null, null, false));
        LinearLayout.LayoutParams totpLp = new LinearLayout.LayoutParams(0, -2, 0.85f);
        totpLp.rightMargin = dp(6);
        bottomBar.addView(newTotpBtn, totpLp);

        Button stageNoteBtn = makeOutlineButton("导入笔记");
        stageNoteBtn.setMinHeight(dp(48));
        stageNoteBtn.setOnClickListener(v -> showImportSourceChooser());
        bottomBar.addView(stageNoteBtn, new LinearLayout.LayoutParams(0, -2, 0.85f));

        container.addView(bottomBar, new LinearLayout.LayoutParams(-1, -2));

        return container;
    }

    // ---------------- Lock / Unlock Gate (Password + Biometric API 28+) ----------------

    private void renderLockGate() {
        lockContainer.removeAllViews();
        lockContainer.setVisibility(View.VISIBLE);
        workspaceContainer.setVisibility(View.GONE);
        lockBtn.setVisibility(View.GONE);
        settingsBtn.setVisibility(View.GONE);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(20), dp(18), dp(20));
        card.setBackground(ToolUi.fill(surface, dp(18), outline, dp(1)));

        boolean exists = vaultStore.exists();

        TextView heading = new TextView(this);
        heading.setText(exists ? "解锁离线密码保险库" : "创建离线密码保险库");
        ToolUi.text(heading, ink, 19);
        heading.setTypeface(null, Typeface.BOLD);
        card.addView(heading);

        TextView desc = new TextView(this);
        desc.setText(exists
                ? "请输入主密码以解密本地 PKV1 保险库（Argon2id + AES-256-GCM）。防截屏保护已开启。"
                : "设置一个强主密码来初始化本地零知识保险库。本工具仅使用主密码加密，不设恢复码，请务必牢记主密码。");
        ToolUi.text(desc, muted, 14);
        desc.setPadding(0, dp(8), 0, dp(14));
        card.addView(desc);

        EditText masterField = makePasswordField("主密码");
        card.addView(masterField, marginTop(8));

        EditText confirmField = exists ? null : makePasswordField("确认主密码");
        if (confirmField != null) {
            card.addView(confirmField, marginTop(10));
        }

        CheckBox showPwd = new CheckBox(this);
        showPwd.setText("显示密码");
        showPwd.setSaveEnabled(false);
        ToolUi.text(showPwd, muted, 14);
        showPwd.setOnCheckedChangeListener((btn, checked) -> {
            setPasswordVisible(masterField, checked);
            if (confirmField != null) setPasswordVisible(confirmField, checked);
        });
        card.addView(showPwd, marginTop(6));

        Button submit = makePrimaryButton(exists ? "解锁保险库" : "创建并进入保险库");
        submit.setOnClickListener(v -> {
            if (busy) return;
            char[] pwd = extractAndClear(masterField);
            if (pwd.length == 0) {
                VaultKeyDerivation.wipe(pwd);
                showBanner("请输入主密码", true);
                return;
            }
            if (!exists) {
                char[] confirm = extractAndClear(confirmField);
                boolean match = Arrays.equals(pwd, confirm);
                VaultKeyDerivation.wipe(confirm);
                if (!match) {
                    VaultKeyDerivation.wipe(pwd);
                    showBanner("两次输入的主密码不一致", true);
                    return;
                }
                if (pwd.length < 8) {
                    VaultKeyDerivation.wipe(pwd);
                    showBanner("主密码长度至少需要 8 位", true);
                    return;
                }
                createVaultAsync(pwd);
            } else {
                unlockVaultAsync(pwd);
            }
        });
        card.addView(submit, marginTop(14));

        if (exists) {
            if (VaultBiometricPrompt.isApiSupported()) {
                if (biometricKeyStore.isBiometricEnrolledForVault()) {
                    Button bioBtn = makeOutlineButton("使用生物识别解锁");
                    bioBtn.setMinHeight(dp(46));
                    bioBtn.setOnClickListener(v -> handleBiometricUnlock());
                    card.addView(bioBtn, marginTop(10));
                }
            } else {
                TextView apiNotice = new TextView(this);
                apiNotice.setText(VaultBiometricPrompt.apiLimitationNotice());
                ToolUi.text(apiNotice, muted, 12);
                apiNotice.setPadding(0, dp(10), 0, 0);
                card.addView(apiNotice);
            }
        }

        Button importBtn = makeOutlineButton(exists ? "从 .pkv1 加密备份恢复" : "导入已有 .pkv1 加密备份");
        importBtn.setOnClickListener(v -> launchImportBackupPicker());
        card.addView(importBtn, marginTop(10));

        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(0, dp(12), 0, dp(24));
        wrapper.addView(card, new LinearLayout.LayoutParams(-1, -2));
        scroll.addView(wrapper);
        lockContainer.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
    }

    private void createVaultAsync(char[] pwd) {
        setBusy(true, "正在使用 Argon2id 初始化加密保险库…");
        workers.execute(() -> {
            try {
                biometricKeyStore.clearEnrollment();
                sessionManager.createAndUnlock(VaultDocument.createEmpty(), pwd);
                VaultDocument doc = sessionManager.getDocument();
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        enterWorkspace(doc);
                        showBanner("保险库已创建（PKV1 · Argon2id + AES-256-GCM）", false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(pwd);
            }
        });
    }

    private void unlockVaultAsync(char[] pwd) {
        setBusy(true, "正在验证主密码并解密保险库…");
        workers.execute(() -> {
            try {
                sessionManager.unlock(pwd);
                VaultDocument doc = sessionManager.getDocument();
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        enterWorkspace(doc);
                        showBanner("已解锁 · 共 " + doc.getActiveEntries().size() + " 条加密记录（版本 #" + doc.getRevision() + "）", false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(pwd);
            }
        });
    }

    private void handleBiometricUnlock() {
        if (busy || !VaultBiometricPrompt.isApiSupported()) {
            return;
        }
        byte[] salt = null;
        try {
            Pkv1Header header = vaultStore.inspectLocalHeader();
            salt = header.getSalt();
            VaultBiometricKeyStore.PrepareResult prepared = biometricKeyStore.prepareUnwrapCipher(salt);
            if (prepared.status != VaultBiometricKeyStore.PrepareStatus.READY) {
                String msg = prepared.status == VaultBiometricKeyStore.PrepareStatus.KEY_INVALIDATED
                        ? "检测到生物识别信息变更，已停用生物识别解锁，请使用主密码。"
                        : "生物识别密钥已失效，请使用主密码解锁。";
                showBanner(msg, true);
                renderLockGate();
                return;
            }
            cancelActiveBiometric();
            activeBiometricCancel = VaultBiometricPrompt.authenticate(
                    this,
                    prepared.cipher,
                    "解锁密码保险库",
                    "验证生物识别以解封本地保险库密钥",
                    "使用主密码",
                    new VaultBiometricPrompt.CryptoAuthCallback() {
                        @Override
                        public void onSucceeded(Cipher authenticatedCipher) {
                            activeBiometricCancel = null;
                            completeBiometricUnwrap(authenticatedCipher, prepared);
                        }

                        @Override
                        public void onFallbackToPassword(
                                VaultBiometricPrompt.FallbackReason reason, String userMessage) {
                            activeBiometricCancel = null;
                            showBanner(userMessage, false);
                        }
                    });
        } catch (VaultException ex) {
            showBanner("无法读取保险库头部，请使用主密码解锁。", true);
        } finally {
            VaultKeyDerivation.wipe(salt);
        }
    }

    private void completeBiometricUnwrap(
            Cipher authenticatedCipher,
            VaultBiometricKeyStore.PrepareResult prepared) {
        setBusy(true, "正在通过生物识别解封保险库…");
        workers.execute(() -> {
            byte[] unwrappedKey = null;
            try {
                unwrappedKey = biometricKeyStore.finishUnwrap(authenticatedCipher, prepared);
                sessionManager.unlockWithMasterKey(unwrappedKey);
                VaultDocument doc = sessionManager.getDocument();
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        enterWorkspace(doc);
                        showBanner("生物识别已解锁 · 共 " + doc.getActiveEntries().size() + " 条加密记录", false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner("生物识别解封失败，请使用主密码解锁。", true);
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(unwrappedKey);
            }
        });
    }

    private void cancelActiveBiometric() {
        CancellationSignal signal = activeBiometricCancel;
        activeBiometricCancel = null;
        if (signal != null && !signal.isCanceled()) {
            try {
                signal.cancel();
            } catch (RuntimeException ignored) {
                // Ignore cancellation race on older OEM biometric frameworks.
            }
        }
    }

    private void enterWorkspace(VaultDocument doc) {
        this.currentDocument = doc;
        lockContainer.setVisibility(View.GONE);
        lockContainer.removeAllViews();
        workspaceContainer.setVisibility(View.VISIBLE);
        lockBtn.setVisibility(View.VISIBLE);
        settingsBtn.setVisibility(View.VISIBLE);
        refreshTabsAndList();
        startTotpTicker();
    }

    private void handleLockedUi(String message) {
        stopTotpTicker();
        activeTotpBindings.clear();
        cancelActiveBiometric();
        pendingStagedDocument = null;
        currentDocument = null;
        searchQuery = "";
        activeScope = TOOL_ID_TOTP.equals(launchToolId) ? VaultFilter.Scope.TOTP : VaultFilter.Scope.ALL;
        selectedCategory = "";
        if (searchInput != null) {
            searchInput.setText("");
        }
        if (entryListContainer != null) {
            entryListContainer.removeAllViews();
        }
        renderLockGate();
        if (message != null && !message.isEmpty()) {
            showBanner(message, false);
        }
    }

    private void startTotpTicker() {
        if (totpTickerRunning || totpTickerHandler == null) {
            return;
        }
        totpTickerRunning = true;
        refreshVisibleTotpCards();
        totpTickerHandler.postDelayed(totpTickRunnable, TOTP_TICK_INTERVAL_MS);
    }

    private void stopTotpTicker() {
        totpTickerRunning = false;
        if (totpTickerHandler != null) {
            totpTickerHandler.removeCallbacks(totpTickRunnable);
        }
    }

    private void refreshVisibleTotpCards() {
        if (activeTotpBindings.isEmpty()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        for (TotpCardBinding binding : activeTotpBindings) {
            int period = binding.entry.getTotpPeriodSeconds();
            int digits = binding.entry.getTotpDigits();
            TotpEngine.Algorithm alg = binding.entry.getTotpAlgorithm();
            String secret = binding.entry.getTotpSecret();
            String rawCode;
            try {
                rawCode = TotpEngine.generateCode(secret, nowMs, period, digits, alg);
            } catch (IllegalArgumentException ex) {
                rawCode = "";
            }
            binding.currentRawCode = rawCode;
            binding.codeView.setText(rawCode.isEmpty() ? "密钥无效" : TotpEngine.formatGrouped(rawCode));
            int remaining = TotpEngine.remainingSeconds(nowMs, period);
            float fraction = TotpEngine.remainingFraction(nowMs, period);
            binding.ringView.updateProgress(fraction, remaining);
        }
    }

    // ---------------- Workspace Rendering ----------------

    private List<VaultEntry> activeEntries() {
        return currentDocument == null ? new ArrayList<>() : currentDocument.getActiveEntries();
    }

    private void refreshTabsAndList() {
        renderScopeTabs();
        renderCategoryChips();
        refreshEntryList();
    }

    private void renderScopeTabs() {
        scopeTabRow.removeAllViews();
        List<VaultEntry> all = activeEntries();
        int totpCount = 0;
        int credCount = 0;
        int noteCount = 0;
        for (VaultEntry e : all) {
            if (e.getType() == VaultEntry.Type.TOTP) {
                totpCount++;
            } else if (e.getType() == VaultEntry.Type.CREDENTIAL) {
                credCount++;
            } else if (e.getType() == VaultEntry.Type.SECURE_NOTE) {
                noteCount++;
            }
        }
        List<String> cats = VaultFilter.extractCategories(all);

        addScopePill("全部 (" + all.size() + ")", VaultFilter.Scope.ALL);
        addScopePill("TOTP 验证码 (" + totpCount + ")", VaultFilter.Scope.TOTP);
        addScopePill("账号密码 (" + credCount + ")", VaultFilter.Scope.CREDENTIALS);
        addScopePill("安全笔记 (" + noteCount + ")", VaultFilter.Scope.SECURE_NOTES);
        addScopePill("分类/文件夹 (" + cats.size() + ")", VaultFilter.Scope.CATEGORY);
    }

    private void addScopePill(String label, VaultFilter.Scope scope) {
        boolean active = activeScope == scope;
        Button pill = makePillButton(label, active);
        pill.setOnClickListener(v -> {
            activeScope = scope;
            if (scope == VaultFilter.Scope.CATEGORY && selectedCategory.isEmpty() && currentDocument != null) {
                List<String> cats = VaultFilter.extractCategories(activeEntries());
                if (!cats.isEmpty()) {
                    selectedCategory = cats.get(0);
                }
            }
            refreshTabsAndList();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(36));
        lp.rightMargin = dp(8);
        scopeTabRow.addView(pill, lp);
    }

    private void renderCategoryChips() {
        categoryChipRow.removeAllViews();
        if (activeScope != VaultFilter.Scope.CATEGORY || currentDocument == null) {
            categoryChipScroll.setVisibility(View.GONE);
            return;
        }
        List<String> cats = VaultFilter.extractCategories(activeEntries());
        if (cats.isEmpty()) {
            categoryChipScroll.setVisibility(View.GONE);
            return;
        }
        if (!selectedCategory.isEmpty() && !cats.contains(selectedCategory)) {
            selectedCategory = cats.get(0);
        }
        categoryChipScroll.setVisibility(View.VISIBLE);
        for (String cat : cats) {
            Button chip = makePillButton(cat, cat.equals(selectedCategory));
            chip.setOnClickListener(v -> {
                selectedCategory = cat;
                renderCategoryChips();
                refreshEntryList();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(32));
            lp.rightMargin = dp(6);
            categoryChipRow.addView(chip, lp);
        }
    }

    private void refreshEntryList() {
        entryListContainer.removeAllViews();
        activeTotpBindings.clear();
        if (currentDocument == null) {
            return;
        }
        List<VaultEntry> all = activeEntries();
        List<VaultEntry> filtered = VaultFilter.filter(all, activeScope, selectedCategory, searchQuery);
        if (filtered.isEmpty()) {
            emptyHintView.setVisibility(View.VISIBLE);
            if (activeScope == VaultFilter.Scope.TOTP) {
                emptyHintView.setText("暂无 TOTP 动态口令。点击下方「+ TOTP」通过离线扫码、粘贴 otpauth:// 链接或手动输入 Base32 密钥绑定。");
            } else {
                emptyHintView.setText(all.isEmpty()
                        ? "保险库为空。点击下方「+ 新建条目」添加账号密码、「+ TOTP」绑定动态口令，或点击「导入笔记」暂存文档后逐行提取。"
                        : "没有匹配当前筛选或搜索条件的条目。");
            }
            return;
        }
        emptyHintView.setVisibility(View.GONE);
        for (VaultEntry entry : filtered) {
            if (entry.getType() == VaultEntry.Type.TOTP) {
                entryListContainer.addView(buildTotpCard(entry), marginBottom(8));
            } else {
                entryListContainer.addView(buildEntryCard(entry), marginBottom(8));
            }
        }
        refreshVisibleTotpCards();
    }

    private View buildTotpCard(VaultEntry entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(12), dp(12), dp(12));
        card.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1)));

        TotpCountdownRingView ring = new TotpCountdownRingView(this);
        ring.setPalette(accent, danger, outline, ink);
        LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        ringLp.rightMargin = dp(12);
        card.addView(ring, ringLp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(this);
        badge.setText("TOTP");
        ToolUi.text(badge, accent, 11);
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        badge.setBackground(ToolUi.fill(Color.argb(dark ? 45 : 24, 34, 100, 220), dp(6), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
        badgeLp.rightMargin = dp(8);
        titleRow.addView(badge, badgeLp);

        String issuerLabel = entry.getIssuer().isEmpty() ? "未命名 TOTP" : entry.getIssuer();
        TextView issuerView = new TextView(this);
        issuerView.setText(issuerLabel);
        ToolUi.text(issuerView, ink, 15);
        issuerView.setTypeface(null, Typeface.BOLD);
        issuerView.setSingleLine(true);
        titleRow.addView(issuerView, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(titleRow);

        String accountLabel = entry.getAccountName();
        if (!accountLabel.isEmpty()) {
            TextView acctView = new TextView(this);
            acctView.setText(accountLabel);
            ToolUi.text(acctView, muted, 12);
            acctView.setSingleLine(true);
            acctView.setPadding(0, dp(2), 0, 0);
            info.addView(acctView);
        }

        TextView codeView = new TextView(this);
        codeView.setText("------");
        ToolUi.text(codeView, accent, 22);
        codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeView.setPadding(0, dp(4), 0, 0);
        info.addView(codeView);

        String meta = "";
        if (!entry.getCategory().isEmpty()) {
            meta = "分类：" + entry.getCategory();
        }
        if (!entry.getTags().isEmpty()) {
            meta = meta.isEmpty() ? "标签：" + entry.getTags() : meta + " · " + entry.getTags();
        }
        if (!meta.isEmpty()) {
            TextView metaView = new TextView(this);
            metaView.setText(meta);
            ToolUi.text(metaView, muted, 11);
            metaView.setSingleLine(true);
            metaView.setPadding(0, dp(2), 0, 0);
            info.addView(metaView);
        }

        card.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        TotpCardBinding binding = new TotpCardBinding(entry, codeView, ring);
        activeTotpBindings.add(binding);

        Runnable copyCodeAction = () -> {
            if (binding.currentRawCode.isEmpty()) {
                Toast.makeText(this, "当前 TOTP 密钥无效，请编辑后重试", Toast.LENGTH_SHORT).show();
            } else {
                copyToClipboard("TOTP 动态口令", binding.currentRawCode, true);
            }
        };
        card.setOnClickListener(v -> copyCodeAction.run());
        card.setOnLongClickListener(v -> {
            openEntryDetail(entry);
            return true;
        });

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setGravity(Gravity.END);

        Button copyBtn = makeOutlineButton("复制");
        copyBtn.setOnClickListener(v -> copyCodeAction.run());
        actions.addView(copyBtn, new LinearLayout.LayoutParams(-2, dp(34)));

        Button editBtn = makeOutlineButton("编辑");
        editBtn.setOnClickListener(v -> openTotpEditor(entry, null, false));
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(-2, dp(34));
        editLp.topMargin = dp(6);
        actions.addView(editBtn, editLp);

        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(-2, -2);
        actLp.leftMargin = dp(8);
        card.addView(actions, actLp);

        return card;
    }

    private View buildEntryCard(VaultEntry entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(12), dp(12), dp(12));
        card.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1)));
        card.setOnClickListener(v -> openEntryDetail(entry));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(this);
        badge.setText(entryTypeBadge(entry.getType()));
        ToolUi.text(badge, accent, 11);
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        badge.setBackground(ToolUi.fill(Color.argb(dark ? 45 : 24, 34, 100, 220), dp(6), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
        badgeLp.rightMargin = dp(8);
        titleRow.addView(badge, badgeLp);

        TextView titleView = new TextView(this);
        titleView.setText(entry.getTitle().isEmpty() ? "未命名条目" : entry.getTitle());
        ToolUi.text(titleView, ink, 16);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setSingleLine(true);
        titleRow.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));

        info.addView(titleRow);

        String sub = buildEntrySubtitle(entry);
        if (!sub.isEmpty()) {
            TextView subView = new TextView(this);
            subView.setText(sub);
            ToolUi.text(subView, muted, 13);
            subView.setSingleLine(true);
            subView.setPadding(0, dp(3), 0, 0);
            info.addView(subView);
        }

        if (!entry.getCategory().isEmpty()) {
            TextView catView = new TextView(this);
            catView.setText("分类：" + entry.getCategory());
            ToolUi.text(catView, muted, 12);
            catView.setPadding(0, dp(2), 0, 0);
            info.addView(catView);
        }

        card.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        if (entry.getType() == VaultEntry.Type.CREDENTIAL) {
            Button copyBtn = makeOutlineButton("复制密码");
            copyBtn.setOnClickListener(v -> {
                if (entry.getPassword().isEmpty()) {
                    Toast.makeText(this, "该条目未填写密码", Toast.LENGTH_SHORT).show();
                } else {
                    copyToClipboard("保险库密码", entry.getPassword(), true);
                }
            });
            LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(-2, dp(36));
            copyLp.leftMargin = dp(8);
            card.addView(copyBtn, copyLp);
        } else if (entry.getType() == VaultEntry.Type.SECURE_NOTE) {
            Button extractBtn = makeOutlineButton("逐行提取");
            extractBtn.setOnClickListener(v -> openSecureNoteLineExtractor(entry));
            LinearLayout.LayoutParams extLp = new LinearLayout.LayoutParams(-2, dp(36));
            extLp.leftMargin = dp(8);
            card.addView(extractBtn, extLp);
        }

        return card;
    }

    private static String entryTypeBadge(VaultEntry.Type type) {
        if (type == VaultEntry.Type.CREDENTIAL) return "账号";
        if (type == VaultEntry.Type.TOTP) return "TOTP";
        return "笔记";
    }

    private static String entryTypeLabel(VaultEntry.Type type) {
        if (type == VaultEntry.Type.CREDENTIAL) return "账号密码";
        if (type == VaultEntry.Type.TOTP) return "两步验证 (TOTP)";
        return "安全笔记";
    }

    private String buildEntrySubtitle(VaultEntry entry) {
        if (entry.getType() == VaultEntry.Type.CREDENTIAL || entry.getType() == VaultEntry.Type.TOTP) {
            if (!entry.getUsername().isEmpty() && !entry.getUrl().isEmpty()) {
                return entry.getUsername() + " · " + entry.getUrl();
            }
            if (!entry.getUsername().isEmpty()) return entry.getUsername();
            if (!entry.getUrl().isEmpty()) return entry.getUrl();
        }
        String notes = entry.getNotes();
        if (!notes.isEmpty()) {
            int nl = notes.indexOf('\n');
            return nl >= 0 ? notes.substring(0, nl) : notes;
        }
        return "";
    }

    // ---------------- Entry Detail Dialog ----------------

    private void openEntryDetail(VaultEntry entry) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(14), dp(18), dp(14));
        box.setBackgroundColor(baseBg);

        addDetailRow(box, "类型", entryTypeLabel(entry.getType()), false, false);
        if (!entry.getCategory().isEmpty()) {
            addDetailRow(box, "分类", entry.getCategory(), false, false);
        }
        if (!entry.getUsername().isEmpty()) {
            addDetailRow(box, "账号 / 用户名", entry.getUsername(), true, false);
        }
        if (!entry.getPassword().isEmpty()) {
            addMaskedPasswordRow(box, entry.getPassword());
        }
        if (!entry.getUrl().isEmpty()) {
            addDetailRow(box, "网址 / URL", entry.getUrl(), true, false);
        }
        if (!entry.getNotes().isEmpty()) {
            addDetailRow(box, entry.getType() == VaultEntry.Type.SECURE_NOTE ? "安全笔记正文" : "备注",
                    entry.getNotes(), true, true);
        }
        for (Map.Entry<String, String> cf : entry.getCustomFields().entrySet()) {
            addDetailRow(box, cf.getKey(), cf.getValue(), true, true);
        }

        final AlertDialog[] detailRef = new AlertDialog[1];
        if (entry.getType() == VaultEntry.Type.SECURE_NOTE && !entry.getNotes().isEmpty()) {
            Button lineExtractBtn = makePrimaryButton("逐行选择并提取为凭证条目");
            lineExtractBtn.setOnClickListener(v -> {
                if (detailRef[0] != null) detailRef[0].dismiss();
                openSecureNoteLineExtractor(entry);
            });
            box.addView(lineExtractBtn, marginTop(8));
        }

        scroll.addView(box);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(entry.getTitle().isEmpty() ? "条目详情" : entry.getTitle())
                .setView(scroll)
                .setNeutralButton("删除", (d, w) -> confirmDeleteEntry(entry))
                .setNegativeButton("关闭", null);
        if (entry.getType() == VaultEntry.Type.TOTP) {
            builder.setPositiveButton("编辑", (d, w) -> openTotpEditor(entry, null, false));
        } else {
            builder.setPositiveButton("编辑", (d, w) -> openEntryEditor(entry));
        }
        AlertDialog dialog = builder.create();
        detailRef[0] = dialog;
        showSecureDialog(dialog);
    }

    private void openTotpEditor(VaultEntry existing, TotpDraft draft, boolean focusUriPaste) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(14), dp(18), dp(14));
        box.setBackgroundColor(baseBg);

        final AlertDialog[] dialogRef = new AlertDialog[1];

        if (existing == null) {
            Button scanBtn = makePrimaryButton("离线相机扫码绑定 (otpauth://)");
            scanBtn.setOnClickListener(v -> {
                if (dialogRef[0] != null) {
                    dialogRef[0].dismiss();
                }
                startActivityForResult(new Intent(this, TotpQrScannerActivity.class), REQ_SCAN_TOTP_QR);
            });
            box.addView(scanBtn, marginBottom(10));
        }

        box.addView(makeLabel("粘贴 otpauth://totp/ 链接（可选，自动填充下方字段）"));
        LinearLayout uriRow = new LinearLayout(this);
        uriRow.setOrientation(LinearLayout.HORIZONTAL);
        uriRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText uriInput = makeTextField("otpauth://totp/Issuer:account?secret=...", "");
        uriRow.addView(uriInput, new LinearLayout.LayoutParams(0, -2, 1));
        Button parseUriBtn = makeOutlineButton("解析");
        LinearLayout.LayoutParams parseLp = new LinearLayout.LayoutParams(-2, dp(42));
        parseLp.leftMargin = dp(6);
        uriRow.addView(parseUriBtn, parseLp);
        box.addView(uriRow, marginBottom(10));

        String initIssuer = existing != null ? existing.getIssuer() : (draft != null ? draft.issuer : "");
        String initAccount = existing != null ? existing.getAccountName() : (draft != null ? draft.account : "");
        String initSecret = existing != null ? existing.getTotpSecret() : (draft != null ? draft.secret : "");
        String initCategory = existing != null ? existing.getCategory() : "";
        String initTags = existing != null ? existing.getTags() : "";
        String initNotes = existing != null ? existing.getNotes() : "";
        TotpEngine.Algorithm initAlg = existing != null
                ? existing.getTotpAlgorithm()
                : (draft != null ? draft.algorithm : TotpEngine.Algorithm.SHA1);
        int initDigits = existing != null
                ? existing.getTotpDigits()
                : (draft != null ? draft.digits : TotpEngine.DEFAULT_DIGITS);
        int initPeriod = existing != null
                ? existing.getTotpPeriodSeconds()
                : (draft != null ? draft.periodSeconds : TotpEngine.DEFAULT_PERIOD_SECONDS);

        box.addView(makeLabel("服务名称 / 签发方（如 GitHub）*"));
        EditText issuerInput = makeTextField("GitHub / Google / Cloudflare", initIssuer);
        box.addView(issuerInput, marginBottom(8));

        box.addView(makeLabel("账号名 / 邮箱"));
        EditText accountInput = makeTextField("user@example.com", initAccount);
        box.addView(accountInput, marginBottom(8));

        box.addView(makeLabel("Base32 密钥 *"));
        EditText secretInput = makeTextField("JBSWY3DPEHPK3PXP", initSecret);
        secretInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(secretInput, marginBottom(8));

        box.addView(makeLabel("哈希算法"));
        RadioGroup algGroup = new RadioGroup(this);
        algGroup.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton rbSha1 = new RadioButton(this);
        rbSha1.setText("SHA1");
        ToolUi.text(rbSha1, ink, 13);
        RadioButton rbSha256 = new RadioButton(this);
        rbSha256.setText("SHA256");
        ToolUi.text(rbSha256, ink, 13);
        RadioButton rbSha512 = new RadioButton(this);
        rbSha512.setText("SHA512");
        ToolUi.text(rbSha512, ink, 13);
        algGroup.addView(rbSha1);
        algGroup.addView(rbSha256);
        algGroup.addView(rbSha512);
        if (initAlg == TotpEngine.Algorithm.SHA256) {
            rbSha256.setChecked(true);
        } else if (initAlg == TotpEngine.Algorithm.SHA512) {
            rbSha512.setChecked(true);
        } else {
            rbSha1.setChecked(true);
        }
        box.addView(algGroup, marginBottom(8));

        box.addView(makeLabel("动态口令位数"));
        RadioGroup digitsGroup = new RadioGroup(this);
        digitsGroup.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton rb6 = new RadioButton(this);
        rb6.setText("6 位（默认）");
        ToolUi.text(rb6, ink, 13);
        RadioButton rb8 = new RadioButton(this);
        rb8.setText("8 位");
        ToolUi.text(rb8, ink, 13);
        digitsGroup.addView(rb6);
        digitsGroup.addView(rb8);
        if (initDigits == 8) {
            rb8.setChecked(true);
        } else {
            rb6.setChecked(true);
        }
        box.addView(digitsGroup, marginBottom(8));

        box.addView(makeLabel("刷新周期（秒，默认 30）"));
        EditText periodInput = makeTextField("30", Integer.toString(initPeriod));
        periodInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(periodInput, marginBottom(8));

        box.addView(makeLabel("分类（可选）"));
        EditText catInput = makeTextField("开发 / 金融 / 个人", initCategory);
        box.addView(catInput, marginBottom(8));

        box.addView(makeLabel("标签（可选，逗号分隔）"));
        EditText tagsInput = makeTextField("2FA, 工作", initTags);
        box.addView(tagsInput, marginBottom(8));

        box.addView(makeLabel("备注（可选）"));
        EditText notesInput = makeTextField("恢复说明或备注", initNotes);
        box.addView(notesInput, marginBottom(8));

        parseUriBtn.setOnClickListener(v -> {
            String rawUri = uriInput.getText().toString().trim();
            if (rawUri.isEmpty()) {
                Toast.makeText(this, "请先粘贴 otpauth://totp/ 链接", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                TotpSpec spec = OtpAuthUriParser.parse(rawUri);
                byte[] secretBytes = spec.getSecret();
                String encodedSecret;
                try {
                    encodedSecret = Base32Codec.encode(secretBytes, false);
                } finally {
                    Base32Codec.wipe(secretBytes);
                }
                if (!spec.getIssuer().isEmpty()) {
                    issuerInput.setText(spec.getIssuer());
                } else if (!spec.getAccountName().isEmpty() && issuerInput.getText().toString().trim().isEmpty()) {
                    issuerInput.setText(spec.getAccountName());
                }
                accountInput.setText(spec.getAccountName());
                secretInput.setText(encodedSecret);
                if (spec.getAlgorithm() == cn.xianhua.pocketkit.vault.totp.TotpAlgorithm.SHA256) {
                    rbSha256.setChecked(true);
                } else if (spec.getAlgorithm() == cn.xianhua.pocketkit.vault.totp.TotpAlgorithm.SHA512) {
                    rbSha512.setChecked(true);
                } else {
                    rbSha1.setChecked(true);
                }
                if (spec.getDigits() == 8) {
                    rb8.setChecked(true);
                } else {
                    rb6.setChecked(true);
                }
                periodInput.setText(Integer.toString(spec.getPeriodSeconds()));
                uriInput.setText("");
                Toast.makeText(this, "已解析 otpauth 链接", Toast.LENGTH_SHORT).show();
            } catch (IllegalArgumentException ex) {
                Toast.makeText(this, "无法解析链接：" + ex.getMessage(), Toast.LENGTH_LONG).show();
            }
        });

        scroll.addView(box);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "添加 TOTP 动态口令" : "编辑 TOTP 动态口令")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dialogRef[0] = dialog;
        showSecureDialog(dialog);

        if (focusUriPaste) {
            uriInput.requestFocus();
        }

        Button saveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        saveBtn.setOnClickListener(v -> {
            String issuer = issuerInput.getText().toString().trim();
            String account = accountInput.getText().toString().trim();
            String secret = secretInput.getText().toString().trim();
            if (issuer.isEmpty() && account.isEmpty()) {
                Toast.makeText(this, "请填写服务名称或账号名", Toast.LENGTH_SHORT).show();
                return;
            }
            if (issuer.isEmpty()) {
                issuer = account;
            }
            if (secret.isEmpty()) {
                Toast.makeText(this, "请填写 Base32 密钥", Toast.LENGTH_SHORT).show();
                return;
            }
            TotpEngine.Algorithm alg = rbSha256.isChecked()
                    ? TotpEngine.Algorithm.SHA256
                    : (rbSha512.isChecked() ? TotpEngine.Algorithm.SHA512 : TotpEngine.Algorithm.SHA1);
            int digits = rb8.isChecked() ? 8 : 6;
            int period = parseIntSafe(periodInput.getText().toString().trim(), TotpEngine.DEFAULT_PERIOD_SECONDS);
            if (period < TotpConfig.MIN_PERIOD_SECONDS || period > TotpConfig.MAX_PERIOD_SECONDS) {
                Toast.makeText(this, "刷新周期需在 " + TotpConfig.MIN_PERIOD_SECONDS
                        + " ~ " + TotpConfig.MAX_PERIOD_SECONDS + " 秒之间", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                TotpEngine.generateCode(secret, System.currentTimeMillis(), period, digits, alg);
            } catch (IllegalArgumentException ex) {
                Toast.makeText(this, "Base32 密钥格式无效", Toast.LENGTH_SHORT).show();
                return;
            }
            long now = System.currentTimeMillis();
            VaultEntry.Builder entryBuilder = existing != null
                    ? existing.toBuilder().title(issuer).issuer(issuer)
                    : VaultEntry.newTotp(issuer).createdAtEpochMs(now);
            VaultEntry savedEntry = entryBuilder
                    .account(account)
                    .username(account)
                    .totpSecret(secret)
                    .totpAlgorithm(alg)
                    .totpDigits(digits)
                    .totpPeriodSeconds(period)
                    .category(catInput.getText().toString().trim())
                    .tags(tagsInput.getText().toString().trim())
                    .notes(notesInput.getText().toString())
                    .updatedAtEpochMs(now)
                    .build();
            saveEntryAsync(savedEntry, existing != null);
            dialog.dismiss();
        });
    }

    private void addDetailRow(LinearLayout parent, String label, String value, boolean copyable, boolean sensitive) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView lbl = new TextView(this);
        lbl.setText(label);
        ToolUi.text(lbl, muted, 12);
        top.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));

        if (copyable) {
            Button copy = makeOutlineButton("复制");
            copy.setOnClickListener(v -> copyToClipboard(label, value, sensitive));
            top.addView(copy, new LinearLayout.LayoutParams(-2, dp(32)));
        }
        row.addView(top);

        TextView val = new TextView(this);
        val.setText(value);
        ToolUi.text(val, ink, 15);
        val.setTextIsSelectable(true);
        val.setPadding(0, dp(4), 0, 0);
        row.addView(val);

        parent.addView(row, marginBottom(8));
    }

    private void addMaskedPasswordRow(LinearLayout parent, String password) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));

        final boolean[] revealed = {false};

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView lbl = new TextView(this);
        lbl.setText("密码");
        ToolUi.text(lbl, muted, 12);
        top.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));

        TextView val = new TextView(this);
        val.setText("••••••••••••");
        val.setTypeface(Typeface.MONOSPACE);
        ToolUi.text(val, ink, 15);
        val.setTextIsSelectable(true);
        val.setPadding(0, dp(4), 0, 0);

        Button toggleBtn = makeOutlineButton("显示");
        toggleBtn.setOnClickListener(v -> {
            revealed[0] = !revealed[0];
            val.setText(revealed[0] ? password : "••••••••••••");
            toggleBtn.setText(revealed[0] ? "隐藏" : "显示");
        });
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(-2, dp(32));
        toggleLp.rightMargin = dp(6);
        top.addView(toggleBtn, toggleLp);

        Button copyBtn = makeOutlineButton("复制");
        copyBtn.setOnClickListener(v -> copyToClipboard("密码", password, true));
        top.addView(copyBtn, new LinearLayout.LayoutParams(-2, dp(32)));

        row.addView(top);
        row.addView(val);
        parent.addView(row, marginBottom(8));
    }

    private void confirmDeleteEntry(VaultEntry entry) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("删除条目")
                .setMessage("确定要删除「" + entry.getTitle() + "」吗？")
                .setPositiveButton("确认删除", (d, w) -> deleteEntryAsync(entry))
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void deleteEntryAsync(VaultEntry target) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在加密并保存删除操作…");
        workers.execute(() -> {
            try {
                VaultDocument saved = sessionManager.deleteEntry(target.getId(), System.currentTimeMillis());
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = saved;
                        refreshTabsAndList();
                        showBanner("已删除条目 · 版本 #" + saved.getRevision(), false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            }
        });
    }

    // ---------------- Secure Note Staging & Interactive Line Extraction (PR #60) ----------------

    private void showImportSourceChooser() {
        if (!sessionManager.isUnlocked()) {
            showBanner("请先解锁保险库", true);
            return;
        }
        String[] options = new String[] {
                "选择本地文档 (.txt / .md / .docx) 暂存为安全笔记",
                "直接粘贴文本暂存为安全笔记"
        };
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("导入为加密安全笔记")
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        launchDocumentPicker();
                    } else {
                        showDirectPasteDialog();
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void launchDocumentPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, VaultDocumentImporter.pickerMimeTypes())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_PICK_DOCUMENT);
        } catch (RuntimeException ex) {
            showBanner("无法打开系统文件选择器", true);
        }
    }

    private void importStagedDocumentFromUri(Uri uri) {
        if (!sessionManager.isUnlocked()) {
            showBanner("保险库已锁定，请重新解锁后再导入", true);
            return;
        }
        String displayName = resolveDisplayName(uri);
        setBusy(true, "正在内存中解析文档（不写入临时明文文件）…");
        workers.execute(() -> {
            byte[] rawBytes = null;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    throw new IOException("无法读取所选文件");
                }
                rawBytes = readBoundedBytes(in, VaultDocumentImporter.MAX_IMPORT_BYTES);
                VaultDocumentImporter.StagedDocument staged = VaultDocumentImporter.decodeFile(displayName, rawBytes);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed() && sessionManager.isUnlocked()) {
                        showBanner(null, false);
                        showMandatoryImportPreviewDialog(staged);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner("导入失败：" + describeError(ex), true);
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(rawBytes);
            }
        });
    }

    private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("文件大小超过限制（最大 " + (maxBytes / (1024 * 1024)) + " MB）");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            VaultKeyDerivation.wipe(buf);
        }
    }

    private void showDirectPasteDialog() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(12));
        layout.setBackgroundColor(baseBg);

        EditText titleInput = makeTextField("安全笔记标题（选填）", "");
        layout.addView(titleInput, marginBottom(8));

        EditText textInput = makeMultilineField("在此粘贴原始密码文档或敏感备忘…", "");
        textInput.setMinLines(6);
        layout.addView(textInput);
        scroll.addView(layout);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("粘贴文本暂存为安全笔记")
                .setView(scroll)
                .setNegativeButton("取消", (d, w) -> textInput.setText(""))
                .setPositiveButton("下一步：预览确认", (d, w) -> {
                    String title = textInputOf(titleInput);
                    String raw = textInputOf(textInput);
                    textInput.setText("");
                    try {
                        VaultDocumentImporter.StagedDocument staged = VaultDocumentImporter.fromPastedText(title, raw);
                        showMandatoryImportPreviewDialog(staged);
                    } catch (IOException ex) {
                        showBanner(describeError(ex), true);
                    }
                })
                .create();
        showSecureDialog(dialog);
    }

    private void showMandatoryImportPreviewDialog(VaultDocumentImporter.StagedDocument staged) {
        if (!sessionManager.isUnlocked()) {
            return;
        }
        pendingStagedDocument = staged;

        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(12));
        layout.setBackgroundColor(baseBg);

        TextView meta = new TextView(this);
        meta.setText("格式：" + staged.getSourceFormat()
                + " · 编码：" + staged.getDetectedCharset()
                + "\n字符数：" + staged.getCharacterCount()
                + " · 行数：" + staged.getLineCount()
                + "\n整份文档将作为单条加密安全笔记保存，不会自动拆分或静默分类。");
        ToolUi.text(meta, muted, 13);
        meta.setPadding(0, 0, 0, dp(10));
        layout.addView(meta);

        layout.addView(makeLabel("安全笔记标题"));
        EditText titleField = makeTextField("输入标题", staged.getSuggestedTitle());
        layout.addView(titleField, marginBottom(8));

        layout.addView(makeLabel("分类"));
        EditText categoryField = makeTextField("输入分类", VaultDocumentImporter.DEFAULT_STAGED_CATEGORY);
        layout.addView(categoryField, marginBottom(8));

        layout.addView(makeLabel("解码文本预览（确认无乱码后再加密保存）"));
        TextView preview = new TextView(this);
        preview.setText(staged.getDecodedText());
        ToolUi.text(preview, ink, 13);
        preview.setTypeface(Typeface.MONOSPACE);
        preview.setPadding(dp(10), dp(10), dp(10), dp(10));
        preview.setBackground(ToolUi.fill(surface, dp(10), outline, dp(1)));
        layout.addView(preview);
        scroll.addView(layout);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("确认加密暂存为安全笔记")
                .setView(scroll)
                .setNegativeButton("取消", (d, w) -> {
                    pendingStagedDocument = null;
                    showBanner("已取消导入，未写入保险库", false);
                })
                .setPositiveButton("确认加密保存", (d, w) -> {
                    String title = textInputOf(titleField);
                    String category = textInputOf(categoryField);
                    VaultDocumentImporter.StagedDocument current = pendingStagedDocument;
                    pendingStagedDocument = null;
                    if (current == null || !sessionManager.isUnlocked()) {
                        return;
                    }
                    setBusy(true, "正在加密写入安全笔记…");
                    workers.execute(() -> {
                        try {
                            VaultDocument saved = sessionManager.stageSecureNote(
                                    title, category, current.getDecodedText(), current.getSourceFormat());
                            VaultEntry created = saved.getEntries().get(saved.getEntries().size() - 1);
                            runOnUiThread(() -> {
                                setBusy(false, null);
                                if (!isFinishing() && !isDestroyed() && sessionManager.isUnlocked()) {
                                    currentDocument = saved;
                                    refreshTabsAndList();
                                    showBanner("已加密暂存为安全笔记：" + created.getTitle(), false);
                                    openSecureNoteLineExtractor(created);
                                }
                            });
                        } catch (Exception ex) {
                            runOnUiThread(() -> {
                                setBusy(false, null);
                                if (!isFinishing() && !isDestroyed()) {
                                    showBanner("保存失败：" + describeError(ex), true);
                                }
                            });
                        }
                    });
                })
                .create();
        dialog.setOnCancelListener(d -> pendingStagedDocument = null);
        showSecureDialog(dialog);
    }

    private void openSecureNoteLineExtractor(VaultEntry initialNote) {
        if (!sessionManager.isUnlocked()) {
            return;
        }
        VaultEntry freshNote = currentDocument != null ? currentDocument.findEntryById(initialNote.getId()) : initialNote;
        final VaultEntry note = freshNote != null ? freshNote : initialNote;

        List<String> lines = SecureNoteLineEditor.splitLines(note.getNotes());
        int markedCount = SecureNoteLineEditor.countMarkedLines(lines);
        TreeSet<Integer> selectedLineIndices = new TreeSet<>();

        ScrollView scroll = new ScrollView(this);
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(14), dp(10), dp(14), dp(14));
        container.setBackgroundColor(baseBg);

        TextView meta = new TextView(this);
        String cat = note.getCategory().isEmpty() ? "未分类" : note.getCategory();
        meta.setText("分类：" + cat + " · 共 " + lines.size() + " 行 · 已提取 " + markedCount
                + " 行\n点击下方任意行高亮选中，再点击「提取为凭证条目」。");
        ToolUi.text(meta, muted, 13);
        meta.setPadding(0, 0, 0, dp(8));
        container.addView(meta);

        TextView selectionStatus = new TextView(this);
        ToolUi.text(selectionStatus, ink, 14);
        selectionStatus.setTypeface(null, Typeface.BOLD);
        container.addView(selectionStatus, marginBottom(6));

        LinearLayout selActions = new LinearLayout(this);
        selActions.setOrientation(LinearLayout.HORIZONTAL);

        Button extractBtn = makePrimaryButton("提取为凭证条目");
        LinearLayout.LayoutParams extLp = new LinearLayout.LayoutParams(0, -2, 1.5f);
        extLp.rightMargin = dp(6);
        selActions.addView(extractBtn, extLp);

        Button fillRangeBtn = makeOutlineButton("连选区间");
        LinearLayout.LayoutParams rangeLp = new LinearLayout.LayoutParams(0, -2, 1f);
        rangeLp.rightMargin = dp(6);
        selActions.addView(fillRangeBtn, rangeLp);

        Button clearSelBtn = makeOutlineButton("清除");
        selActions.addView(clearSelBtn, new LinearLayout.LayoutParams(-2, -2));

        container.addView(selActions, marginBottom(10));

        LinearLayout linesCard = new LinearLayout(this);
        linesCard.setOrientation(LinearLayout.VERTICAL);
        linesCard.setPadding(dp(8), dp(8), dp(8), dp(8));
        linesCard.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));
        List<LinearLayout> rowViews = new ArrayList<>(lines.size());

        Runnable refreshSelectionUi = () -> {
            int count = selectedLineIndices.size();
            if (count == 0) {
                selectionStatus.setText("未选中任何行（点击下方行开始选择）");
            } else {
                int first = selectedLineIndices.first() + 1;
                int last = selectedLineIndices.last() + 1;
                selectionStatus.setText("已选 " + count + " 行（第 " + first + "–" + last + " 行）");
            }
            extractBtn.setEnabled(count > 0);
            extractBtn.setAlpha(count > 0 ? 1.0f : 0.45f);
            fillRangeBtn.setEnabled(count >= 2);
            clearSelBtn.setEnabled(count > 0);

            for (int i = 0; i < rowViews.size(); i++) {
                boolean isSel = selectedLineIndices.contains(i);
                boolean isMarked = SecureNoteLineEditor.isLineMarkedExtracted(lines.get(i));
                int bg = isSel ? selectedLineBg : (isMarked ? markedLineBg : Color.TRANSPARENT);
                rowViews.get(i).setBackground(ToolUi.fill(
                        bg, dp(8), isSel ? accent : Color.TRANSPARENT, isSel ? dp(1) : 0));
            }
        };

        for (int i = 0; i < lines.size(); i++) {
            final int lineIdx = i;
            String lineText = lines.get(i);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            row.setPadding(dp(8), dp(7), dp(8), dp(7));
            ToolUi.touch(row, dp(36));

            TextView numView = new TextView(this);
            numView.setText(String.format(Locale.US, "%3d", i + 1));
            ToolUi.text(numView, muted, 12);
            numView.setTypeface(Typeface.MONOSPACE);
            LinearLayout.LayoutParams numLp = new LinearLayout.LayoutParams(dp(34), -2);
            numLp.rightMargin = dp(8);
            row.addView(numView, numLp);

            TextView textView = new TextView(this);
            textView.setText(lineText.isEmpty() ? " " : lineText);
            boolean isMarked = SecureNoteLineEditor.isLineMarkedExtracted(lineText);
            ToolUi.text(textView, isMarked ? muted : ink, 14);
            textView.setTypeface(Typeface.MONOSPACE);
            row.addView(textView, new LinearLayout.LayoutParams(0, -2, 1));

            row.setOnClickListener(v -> {
                if (selectedLineIndices.contains(lineIdx)) {
                    selectedLineIndices.remove(lineIdx);
                } else {
                    selectedLineIndices.add(lineIdx);
                }
                refreshSelectionUi.run();
            });

            rowViews.add(row);
            linesCard.addView(row, marginBottom(2));
        }

        fillRangeBtn.setOnClickListener(v -> {
            if (selectedLineIndices.size() >= 2) {
                int start = selectedLineIndices.first();
                int end = selectedLineIndices.last();
                for (int idx = start; idx <= end; idx++) {
                    selectedLineIndices.add(idx);
                }
                refreshSelectionUi.run();
            }
        });

        clearSelBtn.setOnClickListener(v -> {
            selectedLineIndices.clear();
            refreshSelectionUi.run();
        });

        final AlertDialog[] viewerRef = new AlertDialog[1];
        extractBtn.setOnClickListener(v -> {
            if (selectedLineIndices.isEmpty()) {
                return;
            }
            List<String> selectedLines = SecureNoteLineEditor.extractSelectedLines(lines, selectedLineIndices);
            Set<Integer> indicesCopy = new TreeSet<>(selectedLineIndices);
            if (viewerRef[0] != null) viewerRef[0].dismiss();
            showExtractionReviewDialog(note, selectedLines, indicesCopy);
        });

        refreshSelectionUi.run();
        container.addView(linesCard);
        scroll.addView(container);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(note.getTitle().isEmpty() ? "安全笔记 · 逐行提取" : note.getTitle())
                .setView(scroll)
                .setNeutralButton("编辑原文", (d, w) -> openEntryEditor(note))
                .setNegativeButton("关闭", null)
                .create();
        viewerRef[0] = dialog;
        showSecureDialog(dialog);
    }

    private void showExtractionReviewDialog(
            VaultEntry sourceNote,
            List<String> selectedLines,
            Set<Integer> selectedIndices) {
        if (!sessionManager.isUnlocked()) {
            return;
        }
        CredentialFieldSuggester.Suggestion suggestion = CredentialFieldSuggester.suggest(selectedLines);

        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(12));
        layout.setBackgroundColor(baseBg);

        layout.addView(makeLabel("原始选中行（仅对以下选中内容进行字段建议）"));
        TextView rawBox = new TextView(this);
        rawBox.setText(suggestion.getRawSelection());
        ToolUi.text(rawBox, muted, 12);
        rawBox.setTypeface(Typeface.MONOSPACE);
        rawBox.setPadding(dp(10), dp(8), dp(10), dp(8));
        rawBox.setBackground(ToolUi.fill(surface, dp(10), outline, dp(1)));
        layout.addView(rawBox, marginBottom(10));

        layout.addView(makeLabel("标题"));
        EditText titleField = makeTextField("例如：GitHub / 公司邮箱", suggestion.getTitle());
        layout.addView(titleField, marginBottom(8));

        layout.addView(makeLabel("用户名 / 账号"));
        EditText usernameField = makeTextField("账号 / 邮箱 / 手机号", suggestion.getUsername());
        layout.addView(usernameField, marginBottom(8));

        layout.addView(makeLabel("密码"));
        EditText passwordField = makeTextField("密码", suggestion.getPassword());
        layout.addView(passwordField, marginBottom(8));

        layout.addView(makeLabel("网址 / URL"));
        EditText urlField = makeTextField("https://...", suggestion.getUrl());
        layout.addView(urlField, marginBottom(8));

        layout.addView(makeLabel("分类"));
        EditText categoryField = makeTextField("例如：工作 / 金融 / 个人", suggestion.getCategory());
        layout.addView(categoryField, marginBottom(8));

        layout.addView(makeLabel("备注"));
        EditText notesField = makeMultilineField("备注信息", suggestion.getNotes());
        layout.addView(notesField, marginBottom(8));

        layout.addView(makeLabel("自定义字段（每行一项，格式：字段名: 值）"));
        EditText customFieldsInput = makeMultilineField(
                "例如：\n2FA: 123456\n密保问题: 答案",
                formatCustomFields(suggestion.getCustomFields()));
        layout.addView(customFieldsInput, marginBottom(10));

        layout.addView(makeLabel("保存凭证后对原安全笔记选中行的处理"));
        RadioGroup postActionGroup = new RadioGroup(this);
        postActionGroup.setOrientation(RadioGroup.VERTICAL);

        RadioButton markBtn = new RadioButton(this);
        markBtn.setId(View.generateViewId());
        markBtn.setText("标记为已提取（添加 [已提取] 前缀，推荐）");
        ToolUi.text(markBtn, ink, 14);
        postActionGroup.addView(markBtn);

        RadioButton removeBtn = new RadioButton(this);
        removeBtn.setId(View.generateViewId());
        removeBtn.setText("从原安全笔记中移除已提取行");
        ToolUi.text(removeBtn, ink, 14);
        postActionGroup.addView(removeBtn);

        RadioButton keepBtn = new RadioButton(this);
        keepBtn.setId(View.generateViewId());
        keepBtn.setText("保持原安全笔记不变");
        ToolUi.text(keepBtn, ink, 14);
        postActionGroup.addView(keepBtn);

        postActionGroup.check(markBtn.getId());
        layout.addView(postActionGroup);
        scroll.addView(layout);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("人工核对并提取凭证")
                .setView(scroll)
                .setNegativeButton("取消", (d, w) -> {
                    clearFields(titleField, usernameField, passwordField, urlField, categoryField, notesField, customFieldsInput);
                    showBanner("已取消提取，安全笔记与保险库未作任何修改", false);
                })
                .setPositiveButton("确认保存凭证", (d, w) -> {
                    String title = textInputOf(titleField);
                    String username = textInputOf(usernameField);
                    String password = textInputOf(passwordField);
                    String url = textInputOf(urlField);
                    String category = textInputOf(categoryField);
                    String notes = textInputOf(notesField);
                    Map<String, String> customFields = parseCustomFields(textInputOf(customFieldsInput));
                    clearFields(titleField, usernameField, passwordField, urlField, categoryField, notesField, customFieldsInput);

                    SecureNoteLineEditor.PostExtractAction action;
                    int checkedId = postActionGroup.getCheckedRadioButtonId();
                    if (checkedId == removeBtn.getId()) {
                        action = SecureNoteLineEditor.PostExtractAction.REMOVE_LINES;
                    } else if (checkedId == keepBtn.getId()) {
                        action = SecureNoteLineEditor.PostExtractAction.KEEP_UNCHANGED;
                    } else {
                        action = SecureNoteLineEditor.PostExtractAction.MARK_EXTRACTED;
                    }

                    String resolvedTitle = title.isEmpty() ? "未命名凭证" : title;
                    VaultEntry confirmed = VaultEntry.newCredential(resolvedTitle)
                            .username(username)
                            .password(password)
                            .url(url)
                            .category(category)
                            .notes(notes)
                            .customFields(customFields)
                            .build();

                    setBusy(true, "正在加密保存新凭证…");
                    workers.execute(() -> {
                        try {
                            VaultDocument updated = sessionManager.confirmExtractCredential(
                                    sourceNote.getId(), selectedIndices, confirmed, action);
                            runOnUiThread(() -> {
                                setBusy(false, null);
                                if (!isFinishing() && !isDestroyed() && sessionManager.isUnlocked()) {
                                    currentDocument = updated;
                                    refreshTabsAndList();
                                    showBanner("已保存凭证「" + confirmed.getTitle() + "」"
                                            + (action == SecureNoteLineEditor.PostExtractAction.MARK_EXTRACTED ? "并标记原笔记行"
                                            : action == SecureNoteLineEditor.PostExtractAction.REMOVE_LINES ? "并移除原笔记行"
                                            : "（原笔记保持不变）"), false);
                                    VaultEntry refreshedNote = updated.findEntryById(sourceNote.getId());
                                    if (refreshedNote != null) {
                                        openSecureNoteLineExtractor(refreshedNote);
                                    }
                                }
                            });
                        } catch (Exception ex) {
                            runOnUiThread(() -> {
                                setBusy(false, null);
                                if (!isFinishing() && !isDestroyed()) {
                                    showBanner("保存凭证失败：" + describeError(ex), true);
                                }
                            });
                        }
                    });
                })
                .create();
        showSecureDialog(dialog);
    }

    // ---------------- Entry Editor Modal ----------------

    private static final class CustomFieldRow {
        final LinearLayout view;
        final EditText keyInput;
        final EditText valueInput;

        CustomFieldRow(LinearLayout view, EditText keyInput, EditText valueInput) {
            this.view = view;
            this.keyInput = keyInput;
            this.valueInput = valueInput;
        }
    }

    private void openEntryEditor(VaultEntry existing) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(12), dp(16), dp(16));
        form.setBackgroundColor(baseBg);

        final VaultEntry.Type[] selectedType = {
                existing == null ? VaultEntry.Type.CREDENTIAL : existing.getType()
        };

        LinearLayout typeRow = new LinearLayout(this);
        typeRow.setOrientation(LinearLayout.HORIZONTAL);
        Button credTab = makePillButton("账号密码", selectedType[0] == VaultEntry.Type.CREDENTIAL);
        Button noteTab = makePillButton("安全笔记", selectedType[0] == VaultEntry.Type.SECURE_NOTE);
        typeRow.addView(credTab, new LinearLayout.LayoutParams(0, dp(38), 1));
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(0, dp(38), 1);
        noteLp.leftMargin = dp(8);
        typeRow.addView(noteTab, noteLp);
        form.addView(typeRow, marginBottom(10));

        EditText titleInput = makeTextField("标题（必填，如 GitHub / 路由器配置）", existing == null ? "" : existing.getTitle());
        form.addView(makeLabel("标题"));
        form.addView(titleInput, marginBottom(8));

        LinearLayout credSection = new LinearLayout(this);
        credSection.setOrientation(LinearLayout.VERTICAL);

        EditText userInput = makeTextField("账号 / 用户名 / 邮箱", existing == null ? "" : existing.getUsername());
        credSection.addView(makeLabel("账号 / 用户名"));
        credSection.addView(userInput, marginBottom(8));

        credSection.addView(makeLabel("密码"));
        LinearLayout pwdRow = new LinearLayout(this);
        pwdRow.setOrientation(LinearLayout.HORIZONTAL);
        pwdRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText pwdInput = makePasswordField("输入或生成强密码");
        if (existing != null) pwdInput.setText(existing.getPassword());
        pwdRow.addView(pwdInput, new LinearLayout.LayoutParams(0, -2, 1));

        final boolean[] pwdShown = {false};
        Button togglePwdBtn = makeOutlineButton("显示");
        togglePwdBtn.setOnClickListener(v -> {
            pwdShown[0] = !pwdShown[0];
            setPasswordVisible(pwdInput, pwdShown[0]);
            togglePwdBtn.setText(pwdShown[0] ? "隐藏" : "显示");
        });
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(-2, dp(42));
        tLp.leftMargin = dp(6);
        pwdRow.addView(togglePwdBtn, tLp);
        credSection.addView(pwdRow, marginBottom(6));

        LinearLayout genPanel = buildInlinePasswordGenerator(pwdInput);
        genPanel.setVisibility(View.GONE);
        Button genToggleBtn = makeOutlineButton("打开内置随机密码生成器（SecureRandom）");
        genToggleBtn.setOnClickListener(v -> {
            boolean show = genPanel.getVisibility() != View.VISIBLE;
            genPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            genToggleBtn.setText(show ? "收起随机密码生成器" : "打开内置随机密码生成器（SecureRandom）");
        });
        credSection.addView(genToggleBtn, marginBottom(6));
        credSection.addView(genPanel, marginBottom(8));

        EditText urlInput = makeTextField("网址（如 https://github.com）", existing == null ? "" : existing.getUrl());
        credSection.addView(makeLabel("网址 / URL"));
        credSection.addView(urlInput, marginBottom(8));

        form.addView(credSection);

        EditText categoryInput = makeTextField("分类 / 文件夹（如 工作、金融、服务器）", existing == null ? "" : existing.getCategory());
        form.addView(makeLabel("分类 / 文件夹"));
        form.addView(categoryInput, marginBottom(6));

        if (currentDocument != null) {
            List<String> existingCats = VaultFilter.extractCategories(activeEntries());
            List<String> realCats = new ArrayList<>();
            for (String c : existingCats) {
                if (!VaultFilter.UNCATEGORIZED_LABEL.equals(c)) realCats.add(c);
            }
            if (!realCats.isEmpty()) {
                HorizontalScrollView catScroll = new HorizontalScrollView(this);
                catScroll.setHorizontalScrollBarEnabled(false);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (String c : realCats) {
                    Button chip = makePillButton(c, false);
                    chip.setOnClickListener(v -> categoryInput.setText(c));
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, dp(30));
                    clp.rightMargin = dp(6);
                    row.addView(chip, clp);
                }
                catScroll.addView(row);
                form.addView(catScroll, marginBottom(8));
            }
        }

        EditText notesInput = makeMultilineField("备注或安全笔记内容", existing == null ? "" : existing.getNotes());
        form.addView(makeLabel("备注 / 安全笔记"));
        form.addView(notesInput, marginBottom(10));

        form.addView(makeLabel("自定义字段（键值对）"));
        LinearLayout customFieldsContainer = new LinearLayout(this);
        customFieldsContainer.setOrientation(LinearLayout.VERTICAL);
        List<CustomFieldRow> customRows = new ArrayList<>();
        if (existing != null) {
            for (Map.Entry<String, String> cf : existing.getCustomFields().entrySet()) {
                addCustomFieldRow(customFieldsContainer, customRows, cf.getKey(), cf.getValue());
            }
        }
        form.addView(customFieldsContainer);

        Button addFieldBtn = makeOutlineButton("+ 添加自定义字段");
        addFieldBtn.setOnClickListener(v -> addCustomFieldRow(customFieldsContainer, customRows, "", ""));
        form.addView(addFieldBtn, marginTop(4));

        Runnable syncTypeUi = () -> {
            boolean isCred = selectedType[0] == VaultEntry.Type.CREDENTIAL;
            stylePillButton(credTab, isCred);
            stylePillButton(noteTab, !isCred);
            credSection.setVisibility(isCred ? View.VISIBLE : View.GONE);
        };
        credTab.setOnClickListener(v -> {
            selectedType[0] = VaultEntry.Type.CREDENTIAL;
            syncTypeUi.run();
        });
        noteTab.setOnClickListener(v -> {
            selectedType[0] = VaultEntry.Type.SECURE_NOTE;
            syncTypeUi.run();
        });
        syncTypeUi.run();

        scroll.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "新建保险库条目" : "编辑条目")
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String title = titleInput.getText().toString().trim();
            if (title.isEmpty()) {
                Toast.makeText(this, "请填写条目标题", Toast.LENGTH_SHORT).show();
                return;
            }
            Map<String, String> customMap = new LinkedHashMap<>();
            for (CustomFieldRow r : customRows) {
                String k = r.keyInput.getText().toString().trim();
                String val = r.valueInput.getText().toString();
                if (!k.isEmpty()) {
                    customMap.put(k, val);
                }
            }
            long now = System.currentTimeMillis();
            VaultEntry.Builder builder = selectedType[0] == VaultEntry.Type.CREDENTIAL
                    ? VaultEntry.newCredential(title)
                    : VaultEntry.newSecureNote(title);
            if (existing != null) {
                builder.id(existing.getId())
                        .createdAtEpochMs(existing.getCreatedAtEpochMs())
                        .revision(existing.getRevision() + 1L);
                if (existing.getTotp() != null) {
                    builder.totp(existing.getTotp());
                }
            }
            builder.username(selectedType[0] == VaultEntry.Type.CREDENTIAL ? userInput.getText().toString().trim() : "")
                    .password(selectedType[0] == VaultEntry.Type.CREDENTIAL ? pwdInput.getText().toString() : "")
                    .url(selectedType[0] == VaultEntry.Type.CREDENTIAL ? urlInput.getText().toString().trim() : "")
                    .category(categoryInput.getText().toString().trim())
                    .notes(notesInput.getText().toString())
                    .customFields(customMap)
                    .updatedAtEpochMs(now);
            VaultEntry savedEntry = builder.build();
            saveEntryAsync(savedEntry, existing != null);
            dialog.dismiss();
        });
    }

    private LinearLayout buildInlinePasswordGenerator(EditText targetPwdInput) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(10), dp(12), dp(10));
        panel.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));

        LinearLayout lenRow = new LinearLayout(this);
        lenRow.setOrientation(LinearLayout.HORIZONTAL);
        lenRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView lenLbl = new TextView(this);
        lenLbl.setText("密码长度 (8~64)：");
        ToolUi.text(lenLbl, ink, 14);
        lenRow.addView(lenLbl, new LinearLayout.LayoutParams(0, -2, 1));

        EditText lenInput = makeTextField("16", String.valueOf(PasswordGenerator.DEFAULT_LENGTH));
        lenInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        lenRow.addView(lenInput, new LinearLayout.LayoutParams(dp(84), -2));
        panel.addView(lenRow);

        CheckBox cbUpper = makeCheck("大写字母 (A-Z)", true);
        CheckBox cbLower = makeCheck("小写字母 (a-z)", true);
        CheckBox cbDigits = makeCheck("数字 (0-9)", true);
        CheckBox cbSymbols = makeCheck("常用符号 (!@#...)", true);
        CheckBox cbNoAmb = makeCheck("排除易混字符 (0/O/1/l/I)", true);
        panel.addView(cbUpper);
        panel.addView(cbLower);
        panel.addView(cbDigits);
        panel.addView(cbSymbols);
        panel.addView(cbNoAmb);

        TextView entropyView = new TextView(this);
        ToolUi.text(entropyView, muted, 13);
        entropyView.setPadding(0, dp(4), 0, dp(6));
        panel.addView(entropyView);

        Button generateBtn = makePrimaryButton("生成强密码并填入");
        generateBtn.setOnClickListener(v -> {
            int len = parseIntSafe(lenInput.getText().toString(), PasswordGenerator.DEFAULT_LENGTH);
            try {
                PasswordGenerator.Result result = PasswordGenerator.generate(new PasswordGenerator.Options(
                        len,
                        cbUpper.isChecked(),
                        cbLower.isChecked(),
                        cbDigits.isChecked(),
                        cbSymbols.isChecked(),
                        cbNoAmb.isChecked()));
                targetPwdInput.setText(result.password);
                entropyView.setText(String.format(Locale.US,
                        "字符池：%d · 长度：%d · 信息熵：%.1f bits（%s）",
                        result.poolSize, len, result.entropyBits, result.strengthLabel));
                entropyView.setTextColor(accent);
            } catch (IllegalArgumentException ex) {
                entropyView.setText(ex.getMessage());
                entropyView.setTextColor(danger);
            }
        });
        panel.addView(generateBtn);
        return panel;
    }

    private void addCustomFieldRow(
            LinearLayout container,
            List<CustomFieldRow> rows,
            String key,
            String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        EditText keyInput = makeTextField("字段名", key);
        EditText valInput = makeTextField("字段值", value);
        Button removeBtn = makeOutlineButton("×");

        LinearLayout.LayoutParams kLp = new LinearLayout.LayoutParams(0, -2, 0.42f);
        kLp.rightMargin = dp(6);
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(0, -2, 0.58f);
        vLp.rightMargin = dp(6);
        row.addView(keyInput, kLp);
        row.addView(valInput, vLp);
        row.addView(removeBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));

        CustomFieldRow holder = new CustomFieldRow(row, keyInput, valInput);
        rows.add(holder);
        removeBtn.setOnClickListener(v -> {
            rows.remove(holder);
            container.removeView(row);
        });
        container.addView(row, marginBottom(6));
    }

    private void saveEntryAsync(VaultEntry entry, boolean isEdit) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在加密并原子写入保险库…");
        workers.execute(() -> {
            try {
                VaultDocument saved = sessionManager.upsertEntry(entry);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = saved;
                        refreshTabsAndList();
                        showBanner((isEdit ? "已保存修改" : "已添加新条目") + " · 版本 #" + saved.getRevision(), false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            }
        });
    }

    // ---------------- Settings, Security, Backup, Sync & Assisted Import ----------------

    private void openSettingsSheet() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(16), dp(12), dp(16), dp(16));
        sheet.setBackgroundColor(baseBg);

        TextView note = new TextView(this);
        note.setText("零知识安全说明：本地与云端仅保存 PKV1 密文（Argon2id + AES-256-GCM），明文条目与同步密码/令牌绝不写入 SharedPreferences 或日志。");
        ToolUi.text(note, muted, 13);
        note.setPadding(0, 0, 0, dp(10));
        sheet.addView(note);

        // Biometric enrollment toggle (API 28+)
        if (VaultBiometricPrompt.isApiSupported()) {
            CheckBox bioToggle = makeCheck("启用生物识别解锁（AndroidKeyStore 硬件绑定）",
                    biometricKeyStore.isBiometricEnrolledForVault());
            bioToggle.setSaveEnabled(false);
            bioToggle.setOnCheckedChangeListener((btn, checked) -> {
                if (checked) {
                    enableBiometricUnlock(bioToggle);
                } else {
                    biometricKeyStore.clearEnrollment();
                    Toast.makeText(this, "已关闭生物识别解锁", Toast.LENGTH_SHORT).show();
                }
            });
            sheet.addView(bioToggle, marginBottom(8));
        } else {
            TextView bioNotice = new TextView(this);
            bioNotice.setText(VaultBiometricPrompt.apiLimitationNotice());
            ToolUi.text(bioNotice, muted, 12);
            sheet.addView(bioNotice, marginBottom(8));
        }

        // Background grace period picker
        Button graceBtn = makeOutlineButton("后台自动锁定：" + formatGracePeriod(sessionManager.getGracePeriodMs()));
        graceBtn.setOnClickListener(v -> showGracePeriodPickerDialog(graceBtn));
        sheet.addView(graceBtn, marginBottom(10));

        AlertDialog[] ref = new AlertDialog[1];

        Button exportBtn = makePrimaryButton("导出加密备份 (.pkv1)");
        exportBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            launchExportBackupPicker();
        });
        sheet.addView(exportBtn, marginBottom(8));

        Button importBtn = makeOutlineButton("导入加密备份 (.pkv1)");
        importBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            launchImportBackupPicker();
        });
        sheet.addView(importBtn, marginBottom(8));

        Button webDavBtn = makeOutlineButton("WebDAV 双向密文同步（HTTPS）");
        webDavBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            ensureMasterPasswordThen(this::openWebDavSyncDialog);
        });
        sheet.addView(webDavBtn, marginBottom(8));

        Button ghBtn = makeOutlineButton("GitHub 私有仓库双向密文同步（HTTPS）");
        ghBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            ensureMasterPasswordThen(this::openGitHubSyncDialog);
        });
        sheet.addView(ghBtn, marginBottom(8));

        Button stageDocBtn = makeOutlineButton("导入文档/文本为安全笔记（逐行提取）");
        stageDocBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            showImportSourceChooser();
        });
        sheet.addView(stageDocBtn, marginBottom(8));

        Button assistedBtn = makeOutlineButton("纯文本批量草稿导入（人工审阅）");
        assistedBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            openAssistedImportDialog();
        });
        sheet.addView(assistedBtn, marginBottom(8));

        Button changePwdBtn = makeOutlineButton("修改主密码");
        changePwdBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            openChangeMasterPasswordDialog();
        });
        sheet.addView(changePwdBtn, marginBottom(4));

        scroll.addView(sheet);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("保险库安全、备份与同步")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        showSecureDialog(dialog);
    }

    private void enableBiometricUnlock(CheckBox toggleView) {
        if (!sessionManager.isUnlocked() || !VaultBiometricPrompt.isApiSupported()) {
            toggleView.setChecked(false);
            return;
        }
        try {
            Cipher wrapCipher = biometricKeyStore.prepareWrapCipher();
            cancelActiveBiometric();
            activeBiometricCancel = VaultBiometricPrompt.authenticate(
                    this,
                    wrapCipher,
                    "启用生物识别解锁",
                    "验证生物识别以封装本地保险库密钥",
                    "取消",
                    new VaultBiometricPrompt.CryptoAuthCallback() {
                        @Override
                        public void onSucceeded(Cipher authenticatedCipher) {
                            activeBiometricCancel = null;
                            byte[] keyCopy = null;
                            byte[] salt = null;
                            try {
                                keyCopy = sessionManager.copyMasterKey();
                                salt = vaultStore.inspectLocalHeader().getSalt();
                                biometricKeyStore.finishWrap(authenticatedCipher, keyCopy, salt);
                                Toast.makeText(VaultActivity.this, "已启用生物识别解锁", Toast.LENGTH_SHORT).show();
                            } catch (Exception ex) {
                                toggleView.setChecked(false);
                                Toast.makeText(VaultActivity.this, "启用生物识别失败，请稍后重试", Toast.LENGTH_SHORT).show();
                            } finally {
                                VaultKeyDerivation.wipe(keyCopy);
                                VaultKeyDerivation.wipe(salt);
                            }
                        }

                        @Override
                        public void onFallbackToPassword(
                                VaultBiometricPrompt.FallbackReason reason, String userMessage) {
                            activeBiometricCancel = null;
                            biometricKeyStore.clearEnrollment();
                            toggleView.setChecked(false);
                            Toast.makeText(VaultActivity.this, userMessage, Toast.LENGTH_SHORT).show();
                        }
                    });
        } catch (VaultException ex) {
            toggleView.setChecked(false);
            Toast.makeText(this, "无法初始化生物识别密钥", Toast.LENGTH_SHORT).show();
        }
    }

    private void showGracePeriodPickerDialog(Button summaryButton) {
        int currentIdx = 2;
        long currentMs = sessionManager.getGracePeriodMs();
        for (int i = 0; i < GRACE_OPTIONS_MS.length; i++) {
            if (GRACE_OPTIONS_MS[i] == currentMs) {
                currentIdx = i;
                break;
            }
        }
        AlertDialog picker = new AlertDialog.Builder(this)
                .setTitle("后台自动锁定宽限期")
                .setSingleChoiceItems(GRACE_LABELS, currentIdx, (d, which) -> {
                    long chosen = GRACE_OPTIONS_MS[which];
                    sessionManager.setGracePeriodMs(chosen);
                    getSharedPreferences(SYNC_META_PREFS, MODE_PRIVATE)
                            .edit().putLong(KEY_GRACE_PERIOD_MS, chosen).apply();
                    summaryButton.setText("后台自动锁定：" + formatGracePeriod(chosen));
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(picker);
    }

    private static String formatGracePeriod(long ms) {
        if (ms <= 0L) return "立即锁定";
        return (ms / 1000L) + " 秒";
    }

    private void ensureMasterPasswordThen(Runnable action) {
        if (sessionManager.hasMasterPassword()) {
            action.run();
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        TextView hint = new TextView(this);
        hint.setText("当前通过生物识别解锁。云端双向同步需要验证主密码以解密远端不同盐值的 PKV1 密文。");
        ToolUi.text(hint, muted, 13);
        box.addView(hint, marginBottom(10));

        EditText pwdInput = makePasswordField("请输入主密码");
        box.addView(pwdInput);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("验证主密码")
                .setView(box)
                .setPositiveButton("验证并继续", (d, w) -> {
                    char[] pwd = extractAndClear(pwdInput);
                    if (pwd.length == 0) {
                        VaultKeyDerivation.wipe(pwd);
                        showBanner("请输入主密码", true);
                        return;
                    }
                    setBusy(true, "正在验证主密码…");
                    workers.execute(() -> {
                        try {
                            sessionManager.attachMasterPassword(pwd);
                            runOnUiThread(() -> {
                                setBusy(false, null);
                                if (!isFinishing() && !isDestroyed()) {
                                    action.run();
                                }
                            });
                        } catch (Exception ex) {
                            runOnUiThread(() -> {
                                setBusy(false, null);
                                if (!isFinishing() && !isDestroyed()) {
                                    showBanner(describeError(ex), true);
                                }
                            });
                        } finally {
                            VaultKeyDerivation.wipe(pwd);
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void launchExportBackupPicker() {
        if (!sessionManager.isUnlocked()) {
            showBanner("请先解锁保险库再导出加密备份", true);
            return;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, "pocketkit-vault-" + stamp + ".pkv1");
        startActivityForResult(intent, REQ_EXPORT_BACKUP);
    }

    private void launchImportBackupPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_IMPORT_BACKUP);
    }

    private void performBackupExport(Uri destinationUri) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在导出 PKV1 加密备份…");
        workers.execute(() -> {
            try (OutputStream out = getContentResolver().openOutputStream(destinationUri)) {
                if (out == null) {
                    throw new VaultException(VaultException.ErrorCode.IO_ERROR, "无法打开导出目标文件");
                }
                sessionManager.exportBackup(out);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner("已导出 PKV1 加密备份", false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            }
        });
    }

    private void promptBackupImportPassword(Uri sourceUri) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        TextView hint = new TextView(this);
        hint.setText("请输入该 .pkv1 加密备份的主密码。校验通过后才会替换本地保险库，失败时原保险库不受影响。");
        ToolUi.text(hint, muted, 13);
        box.addView(hint, marginBottom(10));

        EditText pwdInput = makePasswordField("备份文件主密码");
        box.addView(pwdInput);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("导入加密备份")
                .setView(box)
                .setPositiveButton("验证并导入", (d, w) -> {
                    char[] pwd = extractAndClear(pwdInput);
                    if (pwd.length == 0) {
                        VaultKeyDerivation.wipe(pwd);
                        showBanner("请输入备份文件主密码", true);
                        return;
                    }
                    performBackupImport(sourceUri, pwd);
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void performBackupImport(Uri sourceUri, char[] backupPassword) {
        setBusy(true, "正在校验 PKV1 头部并解密备份…");
        workers.execute(() -> {
            try (InputStream in = getContentResolver().openInputStream(sourceUri)) {
                if (in == null) {
                    throw new VaultException(VaultException.ErrorCode.IO_ERROR, "无法读取所选备份文件");
                }
                vaultStore.importBackup(in, backupPassword);
                biometricKeyStore.clearEnrollment();
                sessionManager.lock(VaultSessionManager.LockReason.MANUAL);
                sessionManager.unlock(backupPassword);
                VaultDocument imported = sessionManager.getDocument();
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        enterWorkspace(imported);
                        showBanner("加密备份导入成功 · 共 " + imported.getActiveEntries().size() + " 条记录", false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(backupPassword);
            }
        });
    }

    private void openWebDavSyncDialog() {
        SharedPreferences prefs = getSharedPreferences(SYNC_META_PREFS, MODE_PRIVATE);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.setBackgroundColor(baseBg);

        TextView note = new TextView(this);
        note.setText("通过 OkHttp 强制 HTTPS 双向合并同步 PKV1 密文文件（自动冲突合并，不覆盖双方新增条目）。WebDAV 密码仅用于本次同步，不落盘。");
        ToolUi.text(note, muted, 13);
        box.addView(note, marginBottom(8));

        EditText urlInput = makeTextField("WebDAV 完整文件地址（如 https://dav.example.com/vault.pkv1）",
                prefs.getString(KEY_WEBDAV_URL, ""));
        EditText userInput = makeTextField("WebDAV 用户名", prefs.getString(KEY_WEBDAV_USER, ""));
        EditText passInput = makePasswordField("WebDAV 密码 / 应用专用密码（仅本次使用）");

        box.addView(makeLabel("远端文件 URL（仅限 HTTPS）"));
        box.addView(urlInput, marginBottom(8));
        box.addView(makeLabel("用户名"));
        box.addView(userInput, marginBottom(8));
        box.addView(makeLabel("密码（不保存）"));
        box.addView(passInput, marginBottom(12));

        AlertDialog[] ref = new AlertDialog[1];

        Button syncBtn = makePrimaryButton("执行 WebDAV 双向密文同步");
        syncBtn.setOnClickListener(v -> {
            String url = urlInput.getText().toString().trim();
            String user = userInput.getText().toString().trim();
            String pass = passInput.getText().toString();
            prefs.edit().putString(KEY_WEBDAV_URL, url).putString(KEY_WEBDAV_USER, user).apply();
            passInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            syncWebDavAsync(url, user, pass);
        });
        box.addView(syncBtn);

        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("WebDAV 密文同步")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        showSecureDialog(dialog);
    }

    private void syncWebDavAsync(String url, String user, String pass) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在与 WebDAV 执行双向密文同步…");
        workers.execute(() -> {
            try {
                WebDavVaultSyncTransport transport = new WebDavVaultSyncTransport(url, user, pass);
                VaultSyncEngine.SyncResult result = sessionManager.sync(transport);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = result.getDocument();
                        refreshTabsAndList();
                        showBanner("WebDAV 同步完成（" + describeSyncResult(result)
                                + " · 共 " + currentDocument.getActiveEntries().size() + " 条）", false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            }
        });
    }

    private void openGitHubSyncDialog() {
        SharedPreferences prefs = getSharedPreferences(SYNC_META_PREFS, MODE_PRIVATE);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.setBackgroundColor(baseBg);

        TextView note = new TextView(this);
        note.setText("通过 GitHub Contents API（强制 HTTPS）双向合并同步加密 PKV1 密文。建议使用私有仓库；PAT 仅用于本次同步，不落盘。");
        ToolUi.text(note, muted, 13);
        box.addView(note, marginBottom(8));

        EditText repoInput = makeTextField("仓库（owner/repo）", prefs.getString(KEY_GH_REPO, ""));
        EditText branchInput = makeTextField("分支（默认 main）", prefs.getString(KEY_GH_BRANCH, "main"));
        EditText pathInput = makeTextField("密文路径（如 vault/pocketkit.pkv1）",
                prefs.getString(KEY_GH_PATH, "vault/pocketkit.pkv1"));
        EditText tokenInput = makePasswordField("GitHub Personal Access Token（仅本次使用）");

        box.addView(makeLabel("仓库 (owner/repo)"));
        box.addView(repoInput, marginBottom(8));
        box.addView(makeLabel("分支"));
        box.addView(branchInput, marginBottom(8));
        box.addView(makeLabel("密文文件路径"));
        box.addView(pathInput, marginBottom(8));
        box.addView(makeLabel("GitHub PAT（不保存）"));
        box.addView(tokenInput, marginBottom(12));

        AlertDialog[] ref = new AlertDialog[1];

        Button syncBtn = makePrimaryButton("执行 GitHub 双向密文同步");
        syncBtn.setOnClickListener(v -> {
            String repoFull = repoInput.getText().toString().trim();
            String branch = branchInput.getText().toString().trim();
            String path = pathInput.getText().toString().trim();
            String token = tokenInput.getText().toString().trim();
            prefs.edit().putString(KEY_GH_REPO, repoFull)
                    .putString(KEY_GH_BRANCH, branch)
                    .putString(KEY_GH_PATH, path).apply();
            tokenInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            syncGitHubAsync(repoFull, branch, path, token);
        });
        box.addView(syncBtn);

        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("GitHub 密文同步")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        showSecureDialog(dialog);
    }

    private void syncGitHubAsync(String repoFull, String branch, String path, String token) {
        if (!sessionManager.isUnlocked() || busy) return;
        String[] parts = repoFull.split("/");
        if (parts.length != 2 || parts[0].trim().isEmpty() || parts[1].trim().isEmpty()) {
            showBanner("请按 owner/repo 格式填写 GitHub 仓库名", true);
            return;
        }
        String owner = parts[0].trim();
        String repo = parts[1].trim();
        setBusy(true, "正在与 GitHub 执行双向密文同步…");
        workers.execute(() -> {
            try {
                GitHubVaultSyncTransport transport =
                        new GitHubVaultSyncTransport(owner, repo, path, branch, token);
                VaultSyncEngine.SyncResult result = sessionManager.sync(transport);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = result.getDocument();
                        refreshTabsAndList();
                        showBanner("GitHub 同步完成（" + describeSyncResult(result)
                                + " · 共 " + currentDocument.getActiveEntries().size() + " 条）", false);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            }
        });
    }

    private static String describeSyncResult(VaultSyncEngine.SyncResult result) {
        if (result == null) return "已完成";
        if (result.isUploaded() && result.isLocalUpdated()) {
            return "已合并双方更新并上传";
        }
        if (result.isUploaded()) {
            return "已上传本地更新";
        }
        if (result.isLocalUpdated()) {
            return "已拉取远端更新";
        }
        return "已是最新";
    }

    // ---------------- Assisted Import (Always Requires Manual Review) ----------------

    private static final class CandidateEditorHolder {
        final VaultImportParser.Candidate candidate;
        final LinearLayout card;
        final CheckBox includeBox;
        final EditText titleInput;
        final EditText userInput;
        final EditText passInput;
        final EditText urlInput;
        final EditText catInput;
        final EditText notesInput;

        CandidateEditorHolder(
                VaultImportParser.Candidate candidate,
                LinearLayout card,
                CheckBox includeBox,
                EditText titleInput,
                EditText userInput,
                EditText passInput,
                EditText urlInput,
                EditText catInput,
                EditText notesInput) {
            this.candidate = candidate;
            this.card = card;
            this.includeBox = includeBox;
            this.titleInput = titleInput;
            this.userInput = userInput;
            this.passInput = passInput;
            this.urlInput = urlInput;
            this.catInput = catInput;
            this.notesInput = notesInput;
        }

        VaultEntry buildReviewedEntry() {
            candidate.selected = includeBox.isChecked();
            candidate.title = titleInput.getText().toString();
            candidate.username = userInput.getText().toString();
            candidate.password = passInput.getText().toString();
            candidate.url = urlInput.getText().toString();
            candidate.category = catInput.getText().toString();
            candidate.notes = notesInput.getText().toString();
            return candidate.toVaultEntry();
        }
    }

    private void openAssistedImportDialog() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(16), dp(12), dp(16), dp(16));
        container.setBackgroundColor(baseBg);

        TextView guide = new TextView(this);
        guide.setText("粘贴零散账号备忘或纯文本笔记（空行或 --- 分隔多条）。解析结果仅作为可编辑草稿预览，不会自动保存；请逐条审阅修改后再点击「确认导入已勾选条目」。");
        ToolUi.text(guide, muted, 13);
        container.addView(guide, marginBottom(8));

        EditText rawInput = makeMultilineField("例如：\nGitHub\n账号: alice@example.com\n密码: MyStrongPassword!\n网址: https://github.com\n分类: 开发", "");
        rawInput.setMinLines(5);
        container.addView(rawInput, marginBottom(8));

        LinearLayout previewContainer = new LinearLayout(this);
        previewContainer.setOrientation(LinearLayout.VERTICAL);
        List<CandidateEditorHolder> holders = new ArrayList<>();

        Button parseBtn = makeOutlineButton("解析为可编辑审阅草稿");
        parseBtn.setOnClickListener(v -> {
            previewContainer.removeAllViews();
            holders.clear();
            List<VaultImportParser.Candidate> drafts = VaultImportParser.parseDrafts(rawInput.getText().toString());
            if (drafts.isEmpty()) {
                Toast.makeText(this, "未检测到可解析文本", Toast.LENGTH_SHORT).show();
                return;
            }
            for (int i = 0; i < drafts.size(); i++) {
                CandidateEditorHolder holder = buildCandidateReviewCard(drafts.get(i), i + 1);
                holders.add(holder);
                previewContainer.addView(holder.card, marginBottom(10));
            }
        });
        container.addView(parseBtn, marginBottom(10));
        container.addView(previewContainer);

        scroll.addView(container);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("纯文本批量草稿导入（人工审阅）")
                .setView(scroll)
                .setPositiveButton("确认导入已勾选条目", null)
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (holders.isEmpty()) {
                Toast.makeText(this, "请先点击「解析为可编辑审阅草稿」并人工审阅", Toast.LENGTH_SHORT).show();
                return;
            }
            List<VaultEntry> confirmed = new ArrayList<>();
            for (CandidateEditorHolder h : holders) {
                if (h.includeBox.isChecked()) {
                    confirmed.add(h.buildReviewedEntry());
                }
            }
            if (confirmed.isEmpty()) {
                Toast.makeText(this, "请至少勾选 1 条已审阅条目", Toast.LENGTH_SHORT).show();
                return;
            }
            rawInput.setText("");
            dialog.dismiss();
            setBusy(true, "正在加密保存已审阅条目…");
            workers.execute(() -> {
                try {
                    VaultDocument saved = sessionManager.mutate(current -> {
                        List<VaultEntry> merged = new ArrayList<>(current.getEntries());
                        merged.addAll(confirmed);
                        return current.withEntries(merged);
                    });
                    runOnUiThread(() -> {
                        setBusy(false, null);
                        if (!isFinishing() && !isDestroyed()) {
                            currentDocument = saved;
                            refreshTabsAndList();
                            showBanner("已人工确认并导入 " + confirmed.size() + " 条加密记录", false);
                        }
                    });
                } catch (Exception ex) {
                    runOnUiThread(() -> {
                        setBusy(false, null);
                        if (!isFinishing() && !isDestroyed()) {
                            showBanner(describeError(ex), true);
                        }
                    });
                }
            });
        });
    }

    private CandidateEditorHolder buildCandidateReviewCard(VaultImportParser.Candidate candidate, int index) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        CheckBox includeBox = makeCheck("草稿 #" + index + "（勾选导入）", candidate.selected);
        header.addView(includeBox, new LinearLayout.LayoutParams(0, -2, 1));

        Button typeToggle = makeOutlineButton(candidate.type == VaultEntry.Type.CREDENTIAL ? "类型：账号密码" : "类型：安全笔记");
        typeToggle.setOnClickListener(v -> {
            candidate.type = candidate.type == VaultEntry.Type.CREDENTIAL
                    ? VaultEntry.Type.SECURE_NOTE
                    : VaultEntry.Type.CREDENTIAL;
            typeToggle.setText(candidate.type == VaultEntry.Type.CREDENTIAL ? "类型：账号密码" : "类型：安全笔记");
        });
        header.addView(typeToggle, new LinearLayout.LayoutParams(-2, dp(34)));
        card.addView(header, marginBottom(6));

        EditText titleIn = makeTextField("标题", candidate.title);
        EditText userIn = makeTextField("账号 / 用户名", candidate.username);
        EditText passIn = makeTextField("密码", candidate.password);
        EditText urlIn = makeTextField("网址", candidate.url);
        EditText catIn = makeTextField("分类", candidate.category);
        EditText notesIn = makeMultilineField("备注 / 正文", candidate.notes);

        card.addView(titleIn, marginBottom(6));
        card.addView(userIn, marginBottom(6));
        card.addView(passIn, marginBottom(6));
        card.addView(urlIn, marginBottom(6));
        card.addView(catIn, marginBottom(6));
        card.addView(notesIn);

        return new CandidateEditorHolder(candidate, card, includeBox, titleIn, userIn, passIn, urlIn, catIn, notesIn);
    }

    // ---------------- Change Master Password ----------------

    private void openChangeMasterPasswordDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        EditText currentIn = makePasswordField("当前主密码");
        EditText nextIn = makePasswordField("新主密码（至少 8 位）");
        EditText confirmIn = makePasswordField("确认新主密码");
        box.addView(currentIn, marginBottom(8));
        box.addView(nextIn, marginBottom(8));
        box.addView(confirmIn);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("修改主密码")
                .setView(box)
                .setPositiveButton("确认修改", null)
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            char[] cur = extractAndClear(currentIn);
            char[] next = extractAndClear(nextIn);
            char[] confirm = extractAndClear(confirmIn);
            if (cur.length == 0 || next.length < 8 || !Arrays.equals(next, confirm)) {
                VaultKeyDerivation.wipe(cur);
                VaultKeyDerivation.wipe(next);
                VaultKeyDerivation.wipe(confirm);
                Toast.makeText(this, "请检查当前密码，且新主密码需至少 8 位并两次一致", Toast.LENGTH_SHORT).show();
                return;
            }
            VaultKeyDerivation.wipe(confirm);
            dialog.dismiss();
            setBusy(true, "正在轮换盐值并重加密保险库…");
            workers.execute(() -> {
                try {
                    VaultDocument rekeyed = sessionManager.changeMasterPassword(cur, next);
                    biometricKeyStore.clearEnrollment();
                    runOnUiThread(() -> {
                        setBusy(false, null);
                        if (!isFinishing() && !isDestroyed()) {
                            currentDocument = rekeyed;
                            showBanner("主密码已更新（已轮换 32 字节盐值并重置生物识别绑定 · 版本 #" + rekeyed.getRevision() + "）", false);
                        }
                    });
                } catch (Exception ex) {
                    runOnUiThread(() -> {
                        setBusy(false, null);
                        if (!isFinishing() && !isDestroyed()) {
                            showBanner(describeError(ex), true);
                        }
                    });
                } finally {
                    VaultKeyDerivation.wipe(cur);
                    VaultKeyDerivation.wipe(next);
                }
            });
        });
    }

    // ---------------- Helpers ----------------

    private void copyToClipboard(String label, String text, boolean sensitive) {
        if (sensitive) {
            if (SensitiveClipboardHelper.copySensitive(this, label, text)) {
                Toast.makeText(this, "已复制" + label + "（30 秒后自动清除）", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(ClipData.newPlainText(label, text));
        Toast.makeText(this, "已复制" + label + "到剪贴板", Toast.LENGTH_SHORT).show();
    }

    private void setBusy(boolean isBusy, String message) {
        this.busy = isBusy;
        if (isBusy && message != null) {
            showBanner(message, false);
        }
    }

    private void showBanner(String text, boolean isError) {
        if (statusBanner == null) return;
        if (text == null || text.trim().isEmpty()) {
            statusBanner.setVisibility(View.GONE);
            return;
        }
        statusBanner.setText(text);
        statusBanner.setTextColor(isError ? danger : muted);
        statusBanner.setVisibility(View.VISIBLE);
    }

    private String resolveDisplayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(
                uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    name = cursor.getString(idx);
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to URI last path segment.
        }
        if (name == null || name.trim().isEmpty()) {
            name = uri.getLastPathSegment();
        }
        return name == null ? "staged-note.txt" : name;
    }

    private String describeError(Throwable ex) {
        if (ex instanceof VaultException) {
            VaultException vex = (VaultException) ex;
            switch (vex.getErrorCode()) {
                case AUTHENTICATION_FAILED:
                    return "主密码错误或密文校验失败，无法解密。";
                case INVALID_FORMAT:
                case CORRUPT_PAYLOAD:
                    return "保险库文件格式无效或已损坏。";
                case KDF_PARAMS_OUT_OF_BOUNDS:
                    return "备份文件 KDF 参数超出安全范围，已拒绝导入。";
                case UNSUPPORTED_VERSION:
                case UNSUPPORTED_CIPHER:
                case UNSUPPORTED_KDF:
                    return "不支持的 PKV1 加密格式或版本。";
                case VAULT_NOT_FOUND:
                    return "未找到保险库文件。";
                case SYNC_AUTH_FAILED:
                    return "云同步认证失败，请检查账号密码或令牌。";
                case SYNC_CONFLICT:
                    return "远端发生并发写入冲突，请重试同步。";
                case SYNC_NETWORK_ERROR:
                    return "云同步网络请求失败，请检查 HTTPS 地址与网络连接。";
                case IO_ERROR:
                default:
                    return "文件读写失败，请重试。";
            }
        }
        String msg = ex.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? "操作未完成：" + ex.getClass().getSimpleName() : msg;
    }

    private void showSecureDialog(AlertDialog dialog) {
        Window preWindow = dialog.getWindow();
        if (preWindow != null) {
            preWindow.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        dialog.show();
        Window postWindow = dialog.getWindow();
        if (postWindow != null) {
            postWindow.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private int dp(float n) {
        return ToolUi.dp(this, n);
    }

    private TextView makeLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        ToolUi.text(tv, muted, 13);
        tv.setPadding(0, dp(4), 0, dp(4));
        return tv;
    }

    private EditText makeTextField(String hint, String initialValue) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(initialValue == null ? "" : initialValue);
        et.setTextColor(ink);
        et.setHintTextColor(muted);
        ToolUi.text(et, ink, 15);
        et.setSingleLine(true);
        et.setSaveEnabled(false);
        et.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        et.setMinHeight(dp(46));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));
        return et;
    }

    private EditText makeMultilineField(String hint, String initialValue) {
        EditText et = makeTextField(hint, initialValue);
        et.setSingleLine(false);
        et.setMinLines(3);
        et.setGravity(Gravity.TOP | Gravity.START);
        return et;
    }

    private EditText makePasswordField(String hint) {
        EditText et = makeTextField(hint, "");
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return et;
    }

    private void setPasswordVisible(EditText field, boolean visible) {
        int sel = field.getSelectionEnd();
        field.setInputType(visible
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        if (sel >= 0 && sel <= field.length()) {
            field.setSelection(sel);
        }
    }

    private CheckBox makeCheck(String text, boolean checked) {
        CheckBox cb = new CheckBox(this);
        cb.setText(text);
        cb.setChecked(checked);
        cb.setSaveEnabled(false);
        ToolUi.text(cb, ink, 14);
        return cb;
    }

    private Button makePrimaryButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, surface, 15);
        b.setMinHeight(dp(48));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, accent, dp(14), Color.TRANSPARENT, 0));
        return b;
    }

    private Button makeOutlineButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, accent, 13);
        ToolUi.touch(b, dp(36));
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), outline, dp(1)));
        return b;
    }

    private Button makePillButton(String label, boolean active) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setPadding(dp(12), dp(2), dp(12), dp(2));
        b.setStateListAnimator(null);
        stylePillButton(b, active);
        return b;
    }

    private void stylePillButton(Button b, boolean active) {
        ToolUi.text(b, active ? surface : ink, 13);
        b.setBackground(ToolUi.ripple(this, active ? accent : surface, dp(18), active ? Color.TRANSPARENT : outline, active ? 0 : dp(1)));
    }

    private LinearLayout.LayoutParams marginTop(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(dpVal);
        return lp;
    }

    private LinearLayout.LayoutParams marginBottom(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(dpVal);
        return lp;
    }

    private static char[] extractAndClear(EditText field) {
        Editable text = field == null ? null : field.getText();
        if (text == null || text.length() == 0) {
            return new char[0];
        }
        char[] out = new char[text.length()];
        text.getChars(0, text.length(), out, 0);
        text.clear();
        return out;
    }

    private static String textInputOf(EditText field) {
        if (field == null || field.getText() == null) {
            return "";
        }
        return field.getText().toString().trim();
    }

    private static void clearFields(EditText... fields) {
        for (EditText f : fields) {
            if (f != null && f.getText() != null) {
                f.getText().clear();
            }
        }
    }

    private static String formatCustomFields(Map<String, String> customFields) {
        if (customFields == null || customFields.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : customFields.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(entry.getKey()).append(": ").append(entry.getValue());
        }
        return sb.toString();
    }

    private static Map<String, String> parseCustomFields(String text) {
        Map<String, String> map = new LinkedHashMap<>();
        if (text == null || text.trim().isEmpty()) {
            return map;
        }
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            int sep = trimmed.indexOf(':');
            if (sep < 0) sep = trimmed.indexOf('：');
            if (sep > 0) {
                String k = trimmed.substring(0, sep).trim();
                String v = trimmed.substring(sep + 1).trim();
                if (!k.isEmpty()) {
                    map.put(k, v);
                }
            }
        }
        return map;
    }

    private static int parseIntSafe(String text, int fallback) {
        try {
            return Integer.parseInt(text == null ? "" : text.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
