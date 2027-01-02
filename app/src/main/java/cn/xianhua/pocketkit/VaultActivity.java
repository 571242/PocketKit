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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;

import cn.xianhua.pocketkit.vault.CredentialFieldSuggester;
import cn.xianhua.pocketkit.vault.PasswordGenerator;
import cn.xianhua.pocketkit.vault.Pkv1Header;
import cn.xianhua.pocketkit.vault.SecureNoteLineEditor;
import cn.xianhua.pocketkit.vault.SensitiveClipboardHelper;
import cn.xianhua.pocketkit.vault.TotpConfig;
import cn.xianhua.pocketkit.vault.VaultBiometricKeyStore;
import cn.xianhua.pocketkit.vault.VaultBiometricPrompt;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultDocumentImporter;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultFilter;
import cn.xianhua.pocketkit.vault.VaultGitHubConfig;
import cn.xianhua.pocketkit.vault.VaultGitHubCredentialStore;
import cn.xianhua.pocketkit.vault.VaultGitHubSyncClient;
import cn.xianhua.pocketkit.vault.VaultGitHubSyncCoordinator;
import cn.xianhua.pocketkit.vault.VaultImportParser;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultSessionManager;
import cn.xianhua.pocketkit.vault.VaultStore;
import cn.xianhua.pocketkit.vault.VaultSyncConfig;
import cn.xianhua.pocketkit.vault.VaultSyncConfigStore;
import cn.xianhua.pocketkit.vault.VaultSyncConflictException;
import cn.xianhua.pocketkit.vault.VaultSyncException;
import cn.xianhua.pocketkit.vault.VaultSyncUiHelper;
import cn.xianhua.pocketkit.vault.VaultWebDavSyncClient;
import cn.xianhua.pocketkit.vault.VaultWebDavSyncCoordinator;
import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.TotpGenerator;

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

    public static boolean supports(String id) {
        return "D06".equals(id);
    }

    public static String limitation(String id) {
        return "D06".equals(id)
                ? "完全离线零知识加密（Argon2id + AES-256-GCM）；主密码本地加密，可选硬件绑定生物识别解锁（Android 9+）；云同步仅通过 HTTPS 传输 PKV1 密文，不落盘明文口令或令牌。"
                : "";
    }

    private static final int REQ_EXPORT_BACKUP = 4101;
    private static final int REQ_IMPORT_BACKUP = 4102;
    private static final int REQ_PICK_DOCUMENT = 4103;

    private static final String SYNC_META_PREFS = "vault_sync_meta";
    private static final String KEY_WEBDAV_URL = "webdav_url";
    private static final String KEY_WEBDAV_USER = "webdav_user";
    private static final String KEY_GH_REPO = "gh_repo";
    private static final String KEY_GH_BRANCH = "gh_branch";
    private static final String KEY_GH_PATH = "gh_path";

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
    private Handler mainHandler;
    private Runnable activeDetailTotpTicker;
    private AlertDialog activeDetailDialog;
    private VaultSessionManager sessionManager;
    private VaultStore vaultStore;
    private VaultBiometricKeyStore biometricKeyStore;
    private VaultGitHubCredentialStore gitHubCredentialStore;
    private VaultGitHubSyncClient gitHubSyncClient;
    private VaultGitHubSyncCoordinator gitHubSyncCoordinator;
    private VaultSyncConfigStore webDavConfigStore;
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
    private VaultFilter.Scope activeScope = VaultFilter.Scope.ALL;
    private String selectedCategory = "";
    private String searchQuery = "";
    private VaultDocumentImporter.StagedDocument pendingStagedDocument;
    private boolean busy;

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
        mainHandler = new Handler(Looper.getMainLooper());

        sessionManager = VaultSessionManager.forContext(this);
        vaultStore = sessionManager.getStore();
        biometricKeyStore = VaultBiometricKeyStore.forContext(this);
        gitHubCredentialStore = new VaultGitHubCredentialStore(this);
        gitHubSyncClient = new VaultGitHubSyncClient();
        gitHubSyncCoordinator = new VaultGitHubSyncCoordinator(
                vaultStore, gitHubSyncClient, gitHubCredentialStore);
        webDavConfigStore = new VaultSyncConfigStore(this);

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
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            SensitiveClipboardHelper.flushPendingClearIfDue(this);
        }
    }

    @Override
    protected void onStop() {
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
        stopActiveDetailTotpTicker();
        if (activeDetailDialog != null && activeDetailDialog.isShowing()) {
            activeDetailDialog.dismiss();
        }
        activeDetailDialog = null;
        cancelActiveBiometric();
        sessionManager.endExternalFlow(this);
        sessionManager.removeListener(sessionListener);
        pendingStagedDocument = null;
        currentDocument = null;
        workers.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_EXPORT_BACKUP
                || requestCode == REQ_IMPORT_BACKUP
                || requestCode == REQ_PICK_DOCUMENT) {
            sessionManager.endExternalFlow(this);
            if (sessionManager.checkTimeoutOnForeground()) {
                handleLockedUi("已自动锁定保险库并清零内存密钥");
            }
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
        LinearLayout.LayoutParams lockLp = new LinearLayout.LayoutParams(-2, dp(48));
        lockLp.rightMargin = dp(6);
        header.addView(lockBtn, lockLp);

        settingsBtn = makeOutlineButton("设置/同步");
        settingsBtn.setVisibility(View.GONE);
        settingsBtn.setOnClickListener(v -> openSettingsSheet());
        header.addView(settingsBtn, new LinearLayout.LayoutParams(-2, dp(48)));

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
        searchInput.setMinHeight(dp(48));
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
        searchRow.addView(clearSearchBtn, new LinearLayout.LayoutParams(-2, dp(48)));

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
        LinearLayout.LayoutParams newLp = new LinearLayout.LayoutParams(0, -2, 1.15f);
        newLp.rightMargin = dp(8);
        bottomBar.addView(newEntryBtn, newLp);

        Button stageNoteBtn = makeOutlineButton("导入安全笔记");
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
                    bioBtn.setMinHeight(dp(48));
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
    }

    private void handleLockedUi(String message) {
        stopActiveDetailTotpTicker();
        if (activeDetailDialog != null && activeDetailDialog.isShowing()) {
            activeDetailDialog.dismiss();
        }
        activeDetailDialog = null;
        cancelActiveBiometric();
        pendingStagedDocument = null;
        currentDocument = null;
        searchQuery = "";
        activeScope = VaultFilter.Scope.ALL;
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
        int credCount = 0;
        int noteCount = 0;
        int totpCount = 0;
        for (VaultEntry e : all) {
            if (e.getType() == VaultEntry.Type.CREDENTIAL) {
                credCount++;
            } else if (e.getType() == VaultEntry.Type.SECURE_NOTE) {
                noteCount++;
            } else if (e.getType() == VaultEntry.Type.TOTP) {
                totpCount++;
            }
        }
        List<String> cats = VaultFilter.extractCategories(all);

        addScopePill("全部 (" + all.size() + ")", VaultFilter.Scope.ALL);
        addScopePill("账号密码 (" + credCount + ")", VaultFilter.Scope.CREDENTIALS);
        addScopePill("安全笔记 (" + noteCount + ")", VaultFilter.Scope.SECURE_NOTES);
        addScopePill("动态口令 (" + totpCount + ")", VaultFilter.Scope.TOTP);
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(48));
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
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(48));
            lp.rightMargin = dp(6);
            categoryChipRow.addView(chip, lp);
        }
    }

    private void refreshEntryList() {
        entryListContainer.removeAllViews();
        if (currentDocument == null) {
            return;
        }
        List<VaultEntry> all = activeEntries();
        List<VaultEntry> filtered = VaultFilter.filter(all, activeScope, selectedCategory, searchQuery);
        if (filtered.isEmpty()) {
            emptyHintView.setVisibility(View.VISIBLE);
            emptyHintView.setText(all.isEmpty()
                    ? "保险库为空。点击下方「+ 新建条目」添加账号密码，或点击「导入安全笔记」暂存文档后逐行提取。"
                    : "没有匹配当前筛选或搜索条件的条目。");
            return;
        }
        emptyHintView.setVisibility(View.GONE);
        for (VaultEntry entry : filtered) {
            entryListContainer.addView(buildEntryCard(entry), marginBottom(8));
        }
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
        String displayTitle = entry.getTitle();
        if (displayTitle.isEmpty() && entry.getType() == VaultEntry.Type.TOTP) {
            displayTitle = !entry.getIssuer().isEmpty() ? entry.getIssuer() : entry.getAccount();
        }
        titleView.setText(displayTitle.isEmpty() ? "未命名条目" : displayTitle);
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
            LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(-2, dp(48));
            copyLp.leftMargin = dp(8);
            card.addView(copyBtn, copyLp);
        } else if (entry.getType() == VaultEntry.Type.SECURE_NOTE) {
            Button extractBtn = makeOutlineButton("逐行提取");
            extractBtn.setOnClickListener(v -> openSecureNoteLineExtractor(entry));
            LinearLayout.LayoutParams extLp = new LinearLayout.LayoutParams(-2, dp(48));
            extLp.leftMargin = dp(8);
            card.addView(extractBtn, extLp);
        } else if (entry.getType() == VaultEntry.Type.TOTP && entry.hasTotp()) {
            Button copyCodeBtn = makeOutlineButton("复制验证码");
            copyCodeBtn.setOnClickListener(v -> copyLiveTotpCode(entry.getTotp()));
            LinearLayout.LayoutParams totpLp = new LinearLayout.LayoutParams(-2, dp(48));
            totpLp.leftMargin = dp(8);
            card.addView(copyCodeBtn, totpLp);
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
        if (entry.getType() == VaultEntry.Type.TOTP) {
            if (!entry.getAccount().isEmpty()) {
                return entry.getAccount();
            }
            if (!entry.getUsername().isEmpty()) {
                return entry.getUsername();
            }
        } else if (entry.getType() == VaultEntry.Type.CREDENTIAL) {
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
        stopActiveDetailTotpTicker();
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(14), dp(18), dp(14));
        box.setBackgroundColor(baseBg);

        addDetailRow(box, "类型", entryTypeLabel(entry.getType()), false, false);
        if (!entry.getCategory().isEmpty()) {
            addDetailRow(box, "分类", entry.getCategory(), false, false);
        }
        if (!entry.getIssuer().isEmpty()) {
            addDetailRow(box, "服务 / 发行方", entry.getIssuer(), true, false);
        }
        if (!entry.getAccount().isEmpty()) {
            addDetailRow(box, "账号", entry.getAccount(), true, false);
        }

        final Runnable[] detailTickerRef = new Runnable[1];
        if (entry.hasTotp()) {
            TotpConfig totp = entry.getTotp();
            detailTickerRef[0] = addLiveTotpDetailRow(box, totp);
            String params = totp.getAlgorithm().getWireValue()
                    + " · " + totp.getDigits() + " 位 · " + totp.getPeriod() + " 秒";
            addDetailRow(box, "TOTP 参数", params, false, false);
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

        String dialogTitle = entry.getTitle();
        if (dialogTitle.isEmpty() && entry.getType() == VaultEntry.Type.TOTP) {
            dialogTitle = !entry.getIssuer().isEmpty() ? entry.getIssuer() : entry.getAccount();
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(dialogTitle.isEmpty() ? "条目详情" : dialogTitle)
                .setView(scroll)
                .setNeutralButton("删除", (d, w) -> confirmDeleteEntry(entry))
                .setNegativeButton("关闭", null)
                .setPositiveButton("编辑", (d, w) -> {
                    if (entry.getType() == VaultEntry.Type.TOTP) {
                        openTotpEditor(entry);
                    } else {
                        openEntryEditor(entry);
                    }
                });
        AlertDialog dialog = builder.create();
        detailRef[0] = dialog;
        activeDetailDialog = dialog;
        dialog.setOnDismissListener(d -> {
            stopActiveDetailTotpTicker();
            if (activeDetailDialog == dialog) {
                activeDetailDialog = null;
            }
        });
        showSecureDialog(dialog);
        if (detailTickerRef[0] != null && mainHandler != null) {
            activeDetailTotpTicker = detailTickerRef[0];
            mainHandler.postDelayed(activeDetailTotpTicker, 1_000L);
        }
    }

    private Runnable addLiveTotpDetailRow(LinearLayout parent, TotpConfig totp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(ToolUi.fill(surface, dp(12), outline, dp(1)));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView lbl = new TextView(this);
        lbl.setText("动态口令");
        ToolUi.text(lbl, muted, 12);
        top.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));

        TextView countdownView = new TextView(this);
        ToolUi.text(countdownView, muted, 13);
        LinearLayout.LayoutParams cdLp = new LinearLayout.LayoutParams(-2, -2);
        cdLp.rightMargin = dp(8);
        top.addView(countdownView, cdLp);

        Button copyBtn = makeOutlineButton("复制验证码");
        copyBtn.setOnClickListener(v -> copyLiveTotpCode(totp));
        top.addView(copyBtn, new LinearLayout.LayoutParams(-2, dp(48)));
        row.addView(top);

        TextView codeView = new TextView(this);
        ToolUi.text(codeView, accent, 26);
        codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeView.setPadding(0, dp(6), 0, dp(2));
        row.addView(codeView);

        parent.addView(row, marginBottom(8));

        Runnable updateCode = () -> {
            long epochSeconds = System.currentTimeMillis() / 1000L;
            String code = generateTotpCodeSafe(totp, epochSeconds);
            int remaining = TotpGenerator.remainingSeconds(epochSeconds, totp.getPeriod());
            codeView.setText(code != null ? formatTotpCode(code) : "------");
            countdownView.setText(String.format(Locale.ROOT, "剩余 %ds", remaining));
            countdownView.setTextColor(remaining <= 5 ? danger : muted);
        };
        updateCode.run();

        return new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed() || !sessionManager.isUnlocked()) {
                    stopActiveDetailTotpTicker();
                    return;
                }
                updateCode.run();
                if (mainHandler != null && activeDetailTotpTicker == this) {
                    mainHandler.postDelayed(this, 1_000L);
                }
            }
        };
    }

    private void stopActiveDetailTotpTicker() {
        if (mainHandler != null && activeDetailTotpTicker != null) {
            mainHandler.removeCallbacks(activeDetailTotpTicker);
        }
        activeDetailTotpTicker = null;
    }

    private void copyLiveTotpCode(TotpConfig totp) {
        if (totp == null) {
            Toast.makeText(this, "该条目未配置有效的动态口令", Toast.LENGTH_SHORT).show();
            return;
        }
        String code = generateTotpCodeSafe(totp, System.currentTimeMillis() / 1000L);
        if (code == null || code.isEmpty()) {
            Toast.makeText(this, "无法生成动态口令", Toast.LENGTH_SHORT).show();
            return;
        }
        copyToClipboard("动态口令", code, true);
    }

    private static String generateTotpCodeSafe(TotpConfig totp, long epochSeconds) {
        if (totp == null) {
            return null;
        }
        byte[] keyBytes = null;
        try {
            keyBytes = Base32Codec.decode(totp.getSecret());
            return TotpGenerator.generateCode(
                    keyBytes,
                    epochSeconds,
                    totp.getAlgorithm().toTotpAlgorithm(),
                    totp.getDigits(),
                    totp.getPeriod());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return null;
        } finally {
            Base32Codec.wipe(keyBytes);
        }
    }

    private static String formatTotpCode(String code) {
        if (code == null) {
            return "";
        }
        int len = code.length();
        if (len == 6) {
            return code.substring(0, 3) + " " + code.substring(3);
        }
        if (len == 8) {
            return code.substring(0, 4) + " " + code.substring(4);
        }
        return code;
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
            top.addView(copy, new LinearLayout.LayoutParams(-2, dp(48)));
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
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(-2, dp(48));
        toggleLp.rightMargin = dp(6);
        top.addView(toggleBtn, toggleLp);

        Button copyBtn = makeOutlineButton("复制");
        copyBtn.setOnClickListener(v -> copyToClipboard("密码", password, true));
        top.addView(copyBtn, new LinearLayout.LayoutParams(-2, dp(48)));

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
        sessionManager.beginExternalFlow(this);
        try {
            startActivityForResult(intent, REQ_PICK_DOCUMENT);
        } catch (RuntimeException ex) {
            sessionManager.endExternalFlow(this);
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
            ToolUi.touch(row, dp(48));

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
        typeRow.addView(credTab, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(0, dp(48), 1);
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
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(-2, dp(48));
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
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, dp(48));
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

    private void openTotpEditor(VaultEntry existing) {
        if (existing == null || !existing.hasTotp()) {
            return;
        }
        TotpConfig existingTotp = existing.getTotp();
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(12), dp(16), dp(16));
        form.setBackgroundColor(baseBg);

        EditText issuerInput = makeTextField("服务名称 / 发行方（如 GitHub）", existing.getIssuer());
        form.addView(makeLabel("服务名称 / 发行方"));
        form.addView(issuerInput, marginBottom(8));

        EditText accountInput = makeTextField("账号名（如 user@example.com）", existing.getAccount());
        form.addView(makeLabel("账号名"));
        form.addView(accountInput, marginBottom(8));

        EditText categoryInput = makeTextField("分类 / 文件夹（如 工作、金融、服务器）", existing.getCategory());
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
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, dp(48));
                    clp.rightMargin = dp(6);
                    row.addView(chip, clp);
                }
                catScroll.addView(row);
                form.addView(catScroll, marginBottom(8));
            }
        }

        EditText notesInput = makeMultilineField("备注（可选）", existing.getNotes());
        form.addView(makeLabel("备注"));
        form.addView(notesInput, marginBottom(8));

        form.addView(makeLabel("Base32 密钥（留空保持原密钥不变）"));
        LinearLayout secretRow = new LinearLayout(this);
        secretRow.setOrientation(LinearLayout.HORIZONTAL);
        secretRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText secretInput = makePasswordField("留空保持原密钥不变");
        secretRow.addView(secretInput, new LinearLayout.LayoutParams(0, -2, 1));
        final boolean[] secretShown = {false};
        Button toggleSecretBtn = makeOutlineButton("显示");
        toggleSecretBtn.setOnClickListener(v -> {
            secretShown[0] = !secretShown[0];
            setPasswordVisible(secretInput, secretShown[0]);
            toggleSecretBtn.setText(secretShown[0] ? "隐藏" : "显示");
        });
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(-2, dp(48));
        tsLp.leftMargin = dp(6);
        secretRow.addView(toggleSecretBtn, tsLp);
        form.addView(secretRow, marginBottom(8));

        form.addView(makeLabel("算法"));
        final TotpConfig.Algorithm[] selectedAlgo = {existingTotp.getAlgorithm()};
        LinearLayout algoRow = new LinearLayout(this);
        algoRow.setOrientation(LinearLayout.HORIZONTAL);
        Button sha1Btn = makePillButton("SHA1", selectedAlgo[0] == TotpConfig.Algorithm.SHA1);
        Button sha256Btn = makePillButton("SHA256", selectedAlgo[0] == TotpConfig.Algorithm.SHA256);
        Button sha512Btn = makePillButton("SHA512", selectedAlgo[0] == TotpConfig.Algorithm.SHA512);
        Runnable syncAlgoUi = () -> {
            stylePillButton(sha1Btn, selectedAlgo[0] == TotpConfig.Algorithm.SHA1);
            stylePillButton(sha256Btn, selectedAlgo[0] == TotpConfig.Algorithm.SHA256);
            stylePillButton(sha512Btn, selectedAlgo[0] == TotpConfig.Algorithm.SHA512);
        };
        sha1Btn.setOnClickListener(v -> { selectedAlgo[0] = TotpConfig.Algorithm.SHA1; syncAlgoUi.run(); });
        sha256Btn.setOnClickListener(v -> { selectedAlgo[0] = TotpConfig.Algorithm.SHA256; syncAlgoUi.run(); });
        sha512Btn.setOnClickListener(v -> { selectedAlgo[0] = TotpConfig.Algorithm.SHA512; syncAlgoUi.run(); });
        algoRow.addView(sha1Btn, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams a2Lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        a2Lp.leftMargin = dp(6);
        algoRow.addView(sha256Btn, a2Lp);
        LinearLayout.LayoutParams a3Lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        a3Lp.leftMargin = dp(6);
        algoRow.addView(sha512Btn, a3Lp);
        form.addView(algoRow, marginBottom(8));

        form.addView(makeLabel("位数"));
        final int[] selectedDigits = {existingTotp.getDigits()};
        LinearLayout digitsRow = new LinearLayout(this);
        digitsRow.setOrientation(LinearLayout.HORIZONTAL);
        Button d6Btn = makePillButton("6 位", selectedDigits[0] == 6);
        Button d8Btn = makePillButton("8 位", selectedDigits[0] == 8);
        Runnable syncDigitsUi = () -> {
            stylePillButton(d6Btn, selectedDigits[0] == 6);
            stylePillButton(d8Btn, selectedDigits[0] == 8);
        };
        d6Btn.setOnClickListener(v -> { selectedDigits[0] = 6; syncDigitsUi.run(); });
        d8Btn.setOnClickListener(v -> { selectedDigits[0] = 8; syncDigitsUi.run(); });
        digitsRow.addView(d6Btn, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams d8Lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        d8Lp.leftMargin = dp(8);
        digitsRow.addView(d8Btn, d8Lp);
        form.addView(digitsRow, marginBottom(8));

        EditText periodInput = makeTextField("刷新周期（秒，默认 30）", String.valueOf(existingTotp.getPeriod()));
        periodInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        form.addView(makeLabel("刷新周期（秒，1~300）"));
        form.addView(periodInput, marginBottom(8));

        scroll.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("编辑动态口令 (TOTP)")
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnDismissListener(d -> clearFields(secretInput));
        showSecureDialog(dialog);

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String issuer = textInputOf(issuerInput);
            String account = textInputOf(accountInput);
            if (issuer.isEmpty() && account.isEmpty()) {
                Toast.makeText(this, "请至少填写服务名称或账号名", Toast.LENGTH_SHORT).show();
                return;
            }
            String category = textInputOf(categoryInput);
            String notes = notesInput.getText() == null ? "" : notesInput.getText().toString();
            String rawSecret = textInputOf(secretInput);
            String effectiveSecret = rawSecret.isEmpty() ? existingTotp.getSecret() : rawSecret;
            int period;
            try {
                period = Integer.parseInt(textInputOf(periodInput));
            } catch (NumberFormatException ex) {
                periodInput.setError("请输入有效整数（1~300）");
                return;
            }
            TotpConfig updatedConfig;
            try {
                updatedConfig = new TotpConfig(effectiveSecret, selectedAlgo[0], selectedDigits[0], period);
            } catch (VaultException ex) {
                Toast.makeText(this, "TOTP 参数无效：" + ex.getMessage(), Toast.LENGTH_SHORT).show();
                return;
            }
            clearFields(secretInput);
            dialog.dismiss();
            saveTotpUpdateAsync(existing.getId(), issuer, account, category, notes, updatedConfig);
        });
    }

    private void saveTotpUpdateAsync(
            String entryId,
            String issuer,
            String account,
            String category,
            String notes,
            TotpConfig config) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在加密并保存动态口令修改…");
        workers.execute(() -> {
            try {
                VaultDocument saved = sessionManager.mutate(current ->
                        current.withUpdatedTotpEntry(
                                entryId, issuer, account, category, notes, config, System.currentTimeMillis()));
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = saved;
                        refreshTabsAndList();
                        showBanner("已保存动态口令修改 · 版本 #" + saved.getRevision(), false);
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
        removeBtn.setContentDescription("移除自定义字段");

        LinearLayout.LayoutParams kLp = new LinearLayout.LayoutParams(0, -2, 0.42f);
        kLp.rightMargin = dp(6);
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(0, -2, 0.58f);
        vLp.rightMargin = dp(6);
        row.addView(keyInput, kLp);
        row.addView(valInput, vLp);
        row.addView(removeBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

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

        Button webDavBtn = makeOutlineButton("WebDAV 密文同步、冲突解决与备份恢复");
        webDavBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            ensureMasterPasswordThen(this::openWebDavSyncDialog);
        });
        sheet.addView(webDavBtn, marginBottom(8));

        Button ghBtn = makeOutlineButton("GitHub 私有仓库密文同步与历史回滚");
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
                    sessionManager.setGracePeriodMs(this, chosen);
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
        sessionManager.beginExternalFlow(this);
        try {
            startActivityForResult(intent, REQ_EXPORT_BACKUP);
        } catch (RuntimeException ex) {
            sessionManager.endExternalFlow(this);
            showBanner("无法打开系统文件选择器", true);
        }
    }

    private void launchImportBackupPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        sessionManager.beginExternalFlow(this);
        try {
            startActivityForResult(intent, REQ_IMPORT_BACKUP);
        } catch (RuntimeException ex) {
            sessionManager.endExternalFlow(this);
            showBanner("无法打开系统文件选择器", true);
        }
    }

    private void performBackupExport(Uri destinationUri) {
        if (!sessionManager.isUnlocked()) {
            showBanner("保险库已锁定，请重新解锁后再导出", true);
            return;
        }
        if (busy) return;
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
        SharedPreferences legacyPrefs = getSharedPreferences(SYNC_META_PREFS, MODE_PRIVATE);
        VaultSyncConfigStore.SavedConfig saved = webDavConfigStore.load();
        VaultSyncConfig existingConfig = saved != null ? saved.config : null;

        String initialHost = existingConfig != null
                ? existingConfig.getHost()
                : legacyPrefs.getString(KEY_WEBDAV_URL, "");
        int initialPort = existingConfig != null ? existingConfig.getPort() : 443;
        String initialBasePath = existingConfig != null ? existingConfig.getBasePath() : "";
        String initialVaultPath = existingConfig != null
                ? existingConfig.getVaultPath()
                : VaultSyncConfig.DEFAULT_VAULT_PATH;
        String initialUser = existingConfig != null
                ? existingConfig.getUsername()
                : legacyPrefs.getString(KEY_WEBDAV_USER, "");
        String initialPass = saved != null ? saved.password : "";
        int initialRetention = existingConfig != null
                ? existingConfig.getBackupRetentionCount()
                : VaultSyncConfig.DEFAULT_BACKUP_RETENTION;
        boolean initialAllowHttp = existingConfig != null && existingConfig.isAllowCleartextHttp();

        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.setBackgroundColor(baseBg);

        TextView note = new TextView(this);
        note.setText("通过 WebDAV 同步端到端加密 PKV1 密文，默认强制 HTTPS，支持自动轮换 backups/ 历史备份与交互式三向冲突解决（不静默丢弃数据）。可选通过 AndroidKeyStore AES/GCM 加密保存凭据。");
        ToolUi.text(note, muted, 13);
        box.addView(note, marginBottom(8));

        EditText hostInput = makeTextField("服务器域名或根地址（如 dav.example.com 或 https://dav.example.com/dav）", initialHost);
        EditText portInput = makeTextField("端口（HTTPS 默认 443）", Integer.toString(initialPort));
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText basePathInput = makeTextField("基础路径（可选，如 /dav）", initialBasePath);
        EditText vaultPathInput = makeTextField("远端密文路径（默认 /vault.pkv）", initialVaultPath);
        EditText userInput = makeTextField("WebDAV 用户名", initialUser);
        EditText passInput = makePasswordField("WebDAV 密码 / 应用专用密码");
        passInput.setText(initialPass);
        EditText retentionInput = makeTextField("历史备份保留份数（默认 10）", Integer.toString(initialRetention));
        retentionInput.setInputType(InputType.TYPE_CLASS_NUMBER);

        CheckBox allowHttpCheck = makeCheck("允许局域网明文 HTTP（仅限本地测试，默认关闭）", initialAllowHttp);
        CheckBox rememberCheck = makeCheck("使用 AndroidKeyStore 加密保存 WebDAV 凭据", saved != null);

        box.addView(makeLabel("WebDAV 服务器地址（默认 HTTPS）"));
        box.addView(hostInput, marginBottom(8));
        box.addView(makeLabel("端口"));
        box.addView(portInput, marginBottom(8));
        box.addView(makeLabel("基础路径（可选）"));
        box.addView(basePathInput, marginBottom(8));
        box.addView(makeLabel("远端密文路径"));
        box.addView(vaultPathInput, marginBottom(8));
        box.addView(makeLabel("用户名"));
        box.addView(userInput, marginBottom(8));
        box.addView(makeLabel("密码"));
        box.addView(passInput, marginBottom(8));
        box.addView(makeLabel("备份保留份数"));
        box.addView(retentionInput, marginBottom(8));
        box.addView(allowHttpCheck, marginBottom(4));
        box.addView(rememberCheck, marginBottom(12));

        AlertDialog[] ref = new AlertDialog[1];

        Button syncBtn = makePrimaryButton("同步本地到 WebDAV（支持冲突解决）");
        syncBtn.setOnClickListener(v -> {
            VaultSyncConfig config;
            try {
                config = VaultSyncUiHelper.buildWebDavConfig(
                        textInputOf(hostInput),
                        parseIntSafe(textInputOf(portInput), allowHttpCheck.isChecked() ? 80 : 443),
                        textInputOf(basePathInput),
                        textInputOf(vaultPathInput),
                        textInputOf(userInput),
                        allowHttpCheck.isChecked(),
                        parseIntSafe(textInputOf(retentionInput), VaultSyncConfig.DEFAULT_BACKUP_RETENTION),
                        existingConfig);
            } catch (IllegalArgumentException ex) {
                showBanner(ex.getMessage(), true);
                return;
            }
            String pass = passInput.getText() == null ? "" : passInput.getText().toString();
            boolean remember = rememberCheck.isChecked();
            VaultSyncUiHelper.CredentialSaveResult saveResult =
                    VaultSyncUiHelper.saveWebDavCredentials(webDavConfigStore, config, pass, remember);
            boolean sealFailed = saveResult == VaultSyncUiHelper.CredentialSaveResult.SEAL_FAILED_IN_MEMORY_ONLY;
            passInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            if (sealFailed) {
                Toast.makeText(this, "Keystore 加密保存失败，未写入磁盘；本次仅在内存中使用凭据", Toast.LENGTH_LONG).show();
            }
            syncWebDavCoordinatorAsync(config, pass, remember && !sealFailed, sealFailed);
        });
        box.addView(syncBtn, marginBottom(8));

        Button backupsBtn = makeOutlineButton("浏览并恢复 WebDAV 历史备份 (backups/)");
        backupsBtn.setOnClickListener(v -> {
            VaultSyncConfig config;
            try {
                config = VaultSyncUiHelper.buildWebDavConfig(
                        textInputOf(hostInput),
                        parseIntSafe(textInputOf(portInput), allowHttpCheck.isChecked() ? 80 : 443),
                        textInputOf(basePathInput),
                        textInputOf(vaultPathInput),
                        textInputOf(userInput),
                        allowHttpCheck.isChecked(),
                        parseIntSafe(textInputOf(retentionInput), VaultSyncConfig.DEFAULT_BACKUP_RETENTION),
                        existingConfig);
            } catch (IllegalArgumentException ex) {
                showBanner(ex.getMessage(), true);
                return;
            }
            String pass = passInput.getText() == null ? "" : passInput.getText().toString();
            boolean remember = rememberCheck.isChecked();
            VaultSyncUiHelper.CredentialSaveResult saveResult =
                    VaultSyncUiHelper.saveWebDavCredentials(webDavConfigStore, config, pass, remember);
            boolean sealFailed = saveResult == VaultSyncUiHelper.CredentialSaveResult.SEAL_FAILED_IN_MEMORY_ONLY;
            passInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            if (sealFailed) {
                Toast.makeText(this, "Keystore 加密保存失败，未写入磁盘；本次仅在内存中使用凭据", Toast.LENGTH_LONG).show();
            }
            listWebDavBackupsAsync(config, pass, sealFailed);
        });
        box.addView(backupsBtn, marginBottom(8));

        Button clearBtn = makeOutlineButton("清除已保存的 WebDAV 凭据与同步元数据");
        clearBtn.setOnClickListener(v -> {
            webDavConfigStore.clear();
            legacyPrefs.edit().remove(KEY_WEBDAV_URL).remove(KEY_WEBDAV_USER).apply();
            clearFields(hostInput, basePathInput, userInput, passInput);
            portInput.setText("443");
            vaultPathInput.setText(VaultSyncConfig.DEFAULT_VAULT_PATH);
            retentionInput.setText(Integer.toString(VaultSyncConfig.DEFAULT_BACKUP_RETENTION));
            allowHttpCheck.setChecked(false);
            rememberCheck.setChecked(false);
            Toast.makeText(this, "已清除本地保存的 WebDAV 凭据与同步元数据", Toast.LENGTH_SHORT).show();
        });
        box.addView(clearBtn);

        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("WebDAV 密文同步")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        showSecureDialog(dialog);
    }

    private void syncWebDavCoordinatorAsync(
            VaultSyncConfig config,
            String password,
            boolean persistSyncState,
            boolean sealFailed) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在与 WebDAV 执行加密同步…");
        File conflictDir = new File(getNoBackupFilesDir(), "vault/conflicts");
        workers.execute(() -> {
            char[] masterPassword = null;
            try (VaultWebDavSyncClient client = new VaultWebDavSyncClient(config, password)) {
                masterPassword = sessionManager.copyMasterPassword();
                VaultWebDavSyncCoordinator.SyncOutcome outcome =
                        VaultSyncUiHelper.syncWebDavAndRefreshSession(
                                sessionManager,
                                client,
                                config,
                                masterPassword,
                                conflictDir,
                                this::promptWebDavConflictOnUiThread);
                boolean stateSealFailed = sealFailed;
                if (persistSyncState && outcome.getUpdatedConfig() != null) {
                    if (!webDavConfigStore.save(outcome.getUpdatedConfig(), password)) {
                        stateSealFailed = true;
                    }
                }
                VaultDocument latestDoc = sessionManager.getDocument();
                boolean finalSealFailed = stateSealFailed;
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = latestDoc;
                        refreshTabsAndList();
                        showBanner(describeWebDavOutcome(outcome, latestDoc, finalSealFailed), false);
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
                VaultKeyDerivation.wipe(masterPassword);
            }
        });
    }

    private VaultWebDavSyncCoordinator.ConflictResolutionChoice promptWebDavConflictOnUiThread(
            VaultSyncConflictException conflict) {
        if (isFinishing() || isDestroyed()) {
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<VaultWebDavSyncCoordinator.ConflictResolutionChoice> selected =
                new AtomicReference<>(null);
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                latch.countDown();
                return;
            }
            String[] labels = VaultSyncUiHelper.conflictChoiceLabels();
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("检测到 WebDAV 同步冲突")
                    .setMessage(VaultSyncUiHelper.describeConflictReason(conflict))
                    .setItems(labels, (d, which) -> {
                        selected.set(VaultSyncUiHelper.conflictChoiceForIndex(which));
                        d.dismiss();
                    })
                    .setNegativeButton("取消同步", (d, w) -> {
                        selected.set(null);
                        d.dismiss();
                    })
                    .create();
            dialog.setOnCancelListener(d -> {
                selected.set(null);
                latch.countDown();
            });
            dialog.setOnDismissListener(d -> latch.countDown());
            showSecureDialog(dialog);
        });
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
        return selected.get();
    }

    private void listWebDavBackupsAsync(VaultSyncConfig config, String password, boolean sealFailed) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在读取 WebDAV 历史备份列表…");
        workers.execute(() -> {
            try (VaultWebDavSyncClient client = new VaultWebDavSyncClient(config, password)) {
                List<VaultWebDavSyncClient.BackupSnapshot> backups = client.listBackups(config.getVaultPath());
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (isFinishing() || isDestroyed()) return;
                    if (backups.isEmpty()) {
                        showBanner("WebDAV backups/ 目录暂无可恢复的历史备份"
                                + (sealFailed ? "（Keystore 保存失败，未落盘）" : ""), false);
                        return;
                    }
                    showWebDavBackupPickerDialog(config, password, backups);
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

    private void showWebDavBackupPickerDialog(
            VaultSyncConfig config,
            String password,
            List<VaultWebDavSyncClient.BackupSnapshot> backups) {
        String[] labels = new String[backups.size()];
        for (int i = 0; i < backups.size(); i++) {
            VaultWebDavSyncClient.BackupSnapshot snap = backups.get(i);
            labels[i] = snap.getTimestamp() + " · " + snap.getShortSha()
                    + (snap.getSize() > 0 ? " (" + snap.getSize() + " B)" : "");
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("选择 WebDAV 历史备份")
                .setItems(labels, (d, which) -> confirmWebDavBackupRestore(config, password, backups.get(which)))
                .setNegativeButton("关闭", null)
                .create();
        showSecureDialog(dialog);
    }

    private void confirmWebDavBackupRestore(
            VaultSyncConfig config,
            String password,
            VaultWebDavSyncClient.BackupSnapshot snapshot) {
        AlertDialog confirm = new AlertDialog.Builder(this)
                .setTitle("确认恢复 WebDAV 备份")
                .setMessage("备份文件：" + snapshot.getName() + "\n"
                        + "路径：" + snapshot.getPath() + "\n\n"
                        + "恢复前将使用主密码校验密文完整性；校验通过后原子替换本地保险库并刷新当前会话。")
                .setPositiveButton("验证并恢复", (d, w) -> restoreWebDavBackupAsync(config, password, snapshot))
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(confirm);
    }

    private void restoreWebDavBackupAsync(
            VaultSyncConfig config,
            String password,
            VaultWebDavSyncClient.BackupSnapshot snapshot) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在下载并校验 WebDAV 历史备份…");
        workers.execute(() -> {
            char[] masterPassword = null;
            try (VaultWebDavSyncClient client = new VaultWebDavSyncClient(config, password)) {
                masterPassword = sessionManager.copyMasterPassword();
                VaultDocument restored = VaultSyncUiHelper.restoreWebDavBackupAndRefreshSession(
                        sessionManager, client, snapshot.getPath(), masterPassword);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = restored;
                        refreshTabsAndList();
                        showBanner("已恢复 WebDAV 备份 " + snapshot.getName()
                                + " · 共 " + restored.getActiveEntries().size() + " 条有效记录", false);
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
                VaultKeyDerivation.wipe(masterPassword);
            }
        });
    }

    private static String describeWebDavOutcome(
            VaultWebDavSyncCoordinator.SyncOutcome outcome,
            VaultDocument doc,
            boolean sealFailed) {
        StringBuilder sb = new StringBuilder("WebDAV 同步完成");
        if (outcome.isConflictResolved() && outcome.getResolutionChoice() != null) {
            switch (outcome.getResolutionChoice()) {
                case KEEP_LOCAL_SAVE_REMOTE_COPY:
                    sb.append("（已保留本地并保存远端冲突副本）");
                    break;
                case KEEP_REMOTE_SAVE_LOCAL_COPY:
                    sb.append("（已采用远端并保存本地冲突副本）");
                    break;
                case ENTRY_LEVEL_MERGE:
                    sb.append("（已按条目无损合并并上传）");
                    break;
                default:
                    break;
            }
        }
        sb.append(" · 共 ").append(doc.getActiveEntries().size()).append(" 条记录");
        if (outcome.isWeakConflictDetection()) {
            sb.append(" · 服务器未提供 ETag（已启用 SHA-256 回退检测）");
        }
        if (outcome.getSecurityWarning() != null && !outcome.getSecurityWarning().isEmpty()) {
            sb.append(" · 警告：当前为明文 HTTP");
        }
        if (sealFailed) {
            sb.append(" · Keystore 保存失败（未写入磁盘）");
        }
        return sb.toString();
    }

    private void openGitHubSyncDialog() {
        SharedPreferences legacyPrefs = getSharedPreferences(SYNC_META_PREFS, MODE_PRIVATE);
        VaultGitHubCredentialStore.SavedCredentials saved = gitHubCredentialStore.load();

        String initialRepo = saved != null
                ? saved.config.getRepository()
                : legacyPrefs.getString(KEY_GH_REPO, "");
        String initialBranch = saved != null
                ? saved.config.getBranch()
                : legacyPrefs.getString(KEY_GH_BRANCH, VaultGitHubConfig.DEFAULT_BRANCH);
        String initialPath = saved != null
                ? saved.config.getVaultPath()
                : legacyPrefs.getString(KEY_GH_PATH, VaultGitHubConfig.DEFAULT_VAULT_PATH);
        String initialPat = saved != null ? saved.pat : "";

        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.setBackgroundColor(baseBg);

        TextView note = new TextView(this);
        note.setText("通过 GitHub REST API（仅限 https://api.github.com，禁止重定向）同步 PKV1 密文。每次上传、拉取、备份、查询历史或回滚前均强制校验目标为私有仓库（公开仓库将被拒绝）。");
        ToolUi.text(note, muted, 13);
        box.addView(note, marginBottom(8));

        EditText repoInput = makeTextField("仓库（owner/repo 或 GitHub 地址）", initialRepo);
        EditText branchInput = makeTextField("分支（默认 main）", initialBranch);
        EditText pathInput = makeTextField("密文文件路径（默认 vault.pkv1）", initialPath);
        EditText tokenInput = makePasswordField("GitHub Fine-grained PAT");
        tokenInput.setText(initialPat);
        CheckBox rememberCheck = makeCheck("使用 AndroidKeyStore 加密保存 GitHub 凭据", saved != null);

        box.addView(makeLabel("私有仓库 (owner/repo)"));
        box.addView(repoInput, marginBottom(8));
        box.addView(makeLabel("分支"));
        box.addView(branchInput, marginBottom(8));
        box.addView(makeLabel("密文文件路径"));
        box.addView(pathInput, marginBottom(8));
        box.addView(makeLabel("GitHub Fine-grained PAT"));
        box.addView(tokenInput, marginBottom(8));
        box.addView(rememberCheck, marginBottom(12));

        AlertDialog[] ref = new AlertDialog[1];

        Button pushBtn = makePrimaryButton("推送本地密文到 GitHub");
        pushBtn.setOnClickListener(v -> {
            VaultGitHubConfig config = parseGitHubConfigOrBanner(repoInput, branchInput, pathInput);
            if (config == null) return;
            String pat = textInputOf(tokenInput);
            boolean sealFailed = persistGitHubCredentialsFailClosed(config, pat, rememberCheck.isChecked());
            tokenInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            gitHubPushAsync(config, pat, sealFailed);
        });
        box.addView(pushBtn, marginBottom(8));

        Button pullBtn = makeOutlineButton("从 GitHub 拉取密文并覆盖本地");
        pullBtn.setOnClickListener(v -> {
            VaultGitHubConfig config = parseGitHubConfigOrBanner(repoInput, branchInput, pathInput);
            if (config == null) return;
            String pat = textInputOf(tokenInput);
            boolean sealFailed = persistGitHubCredentialsFailClosed(config, pat, rememberCheck.isChecked());
            tokenInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            confirmGitHubPull(config, pat, sealFailed);
        });
        box.addView(pullBtn, marginBottom(8));

        Button backupBtn = makeOutlineButton("上传时间戳版本备份 (backups/)");
        backupBtn.setOnClickListener(v -> {
            VaultGitHubConfig config = parseGitHubConfigOrBanner(repoInput, branchInput, pathInput);
            if (config == null) return;
            String pat = textInputOf(tokenInput);
            boolean sealFailed = persistGitHubCredentialsFailClosed(config, pat, rememberCheck.isChecked());
            tokenInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            gitHubUploadBackupAsync(config, pat, sealFailed);
        });
        box.addView(backupBtn, marginBottom(8));

        Button historyBtn = makeOutlineButton("查看提交历史与快照回滚");
        historyBtn.setOnClickListener(v -> {
            VaultGitHubConfig config = parseGitHubConfigOrBanner(repoInput, branchInput, pathInput);
            if (config == null) return;
            String pat = textInputOf(tokenInput);
            boolean sealFailed = persistGitHubCredentialsFailClosed(config, pat, rememberCheck.isChecked());
            tokenInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            gitHubListHistoryAsync(config, pat, sealFailed);
        });
        box.addView(historyBtn, marginBottom(8));

        Button clearBtn = makeOutlineButton("清除已保存的 GitHub 凭据与同步状态");
        clearBtn.setOnClickListener(v -> {
            gitHubCredentialStore.clear();
            legacyPrefs.edit()
                    .remove(KEY_GH_REPO)
                    .remove(KEY_GH_BRANCH)
                    .remove(KEY_GH_PATH)
                    .apply();
            clearFields(repoInput, tokenInput);
            branchInput.setText(VaultGitHubConfig.DEFAULT_BRANCH);
            pathInput.setText(VaultGitHubConfig.DEFAULT_VAULT_PATH);
            rememberCheck.setChecked(false);
            Toast.makeText(this, "已清除本地保存的 GitHub 凭据与追踪 SHA", Toast.LENGTH_SHORT).show();
        });
        box.addView(clearBtn);

        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("GitHub 私有仓库密文同步")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        showSecureDialog(dialog);
    }

    private VaultGitHubConfig parseGitHubConfigOrBanner(
            EditText repoInput, EditText branchInput, EditText pathInput) {
        try {
            return new VaultGitHubConfig(
                    textInputOf(repoInput),
                    textInputOf(branchInput),
                    textInputOf(pathInput));
        } catch (IllegalArgumentException ex) {
            showBanner("GitHub 配置无效：" + ex.getMessage(), true);
            return null;
        }
    }

    private boolean persistGitHubCredentialsFailClosed(
            VaultGitHubConfig config, String pat, boolean remember) {
        VaultSyncUiHelper.CredentialSaveResult result =
                VaultSyncUiHelper.saveGitHubCredentials(gitHubCredentialStore, config, pat, remember);
        boolean sealFailed = result == VaultSyncUiHelper.CredentialSaveResult.SEAL_FAILED_IN_MEMORY_ONLY;
        if (sealFailed) {
            Toast.makeText(this, "Keystore 加密保存失败，未写入磁盘；本次仅在内存中使用凭据", Toast.LENGTH_LONG).show();
        }
        return sealFailed;
    }

    private void gitHubPushAsync(VaultGitHubConfig config, String pat, boolean sealFailed) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在校验私有仓库并推送密文到 GitHub…");
        workers.execute(() -> {
            try {
                VaultGitHubSyncClient.SyncPushResult result = VaultSyncUiHelper.verifiedGitHubPush(
                        gitHubSyncCoordinator, config, pat, "PocketKit encrypted vault sync");
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (isFinishing() || isDestroyed()) return;
                    if (result.isConflict()) {
                        showGitHubPushConflictDialog(config, pat, result);
                        return;
                    }
                    String statusLabel = result.status == VaultGitHubSyncClient.SyncPushResult.Status.CREATED
                            ? "首次上传成功"
                            : "已更新远端密文";
                    String warning = result.hasSizeWarning() ? " · " + result.sizeWarning : "";
                    String sealNote = sealFailed ? " · Keystore 保存失败（未写入磁盘）" : "";
                    showBanner("GitHub 推送完成（" + statusLabel + " · " + result.path + "）"
                            + warning + sealNote, false);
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

    private void showGitHubPushConflictDialog(
            VaultGitHubConfig config,
            String pat,
            VaultGitHubSyncClient.SyncPushResult conflictResult) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("检测到 GitHub 远端并发冲突 (HTTP " + conflictResult.httpStatus + ")")
                .setMessage("远端密文已被其他设备更新，本次推送未覆盖远端也未修改本地。\n\n请选择处理方式：")
                .setPositiveButton("上传本地版本备份副本", (d, w) -> gitHubUploadBackupAsync(config, pat, false))
                .setNeutralButton("拉取远端覆盖本地", (d, w) -> gitHubPullAsync(config, pat, false))
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void confirmGitHubPull(VaultGitHubConfig config, String pat, boolean sealFailed) {
        AlertDialog confirm = new AlertDialog.Builder(this)
                .setTitle("确认从 GitHub 拉取")
                .setMessage("将校验私有仓库 " + config.getRepository() + " 并下载 " + config.getVaultPath()
                        + "。\n解密校验通过后原子替换本地保险库并刷新会话；失败时本地不受影响。")
                .setPositiveButton("验证并拉取", (d, w) -> gitHubPullAsync(config, pat, sealFailed))
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(confirm);
    }

    private void gitHubPullAsync(VaultGitHubConfig config, String pat, boolean sealFailed) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在校验私有仓库并从 GitHub 拉取密文…");
        workers.execute(() -> {
            char[] masterPassword = null;
            try {
                masterPassword = sessionManager.copyMasterPassword();
                VaultDocument pulled = VaultSyncUiHelper.verifiedGitHubPull(
                        gitHubSyncCoordinator, sessionManager, config, pat, masterPassword);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = pulled;
                        refreshTabsAndList();
                        String sealNote = sealFailed ? " · Keystore 保存失败（未写入磁盘）" : "";
                        showBanner("已从 GitHub 拉取并刷新保险库 · 共 "
                                + pulled.getActiveEntries().size() + " 条记录" + sealNote, false);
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
                VaultKeyDerivation.wipe(masterPassword);
            }
        });
    }

    private void gitHubUploadBackupAsync(VaultGitHubConfig config, String pat, boolean sealFailed) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在校验私有仓库并上传版本备份…");
        workers.execute(() -> {
            try {
                VaultGitHubSyncClient.SyncPushResult result = VaultSyncUiHelper.verifiedGitHubBackup(
                        gitHubSyncCoordinator, config, pat, Instant.now());
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        String sealNote = sealFailed ? " · Keystore 保存失败（未写入磁盘）" : "";
                        showBanner("已上传 GitHub 版本备份：" + result.path + sealNote, false);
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

    private void gitHubListHistoryAsync(VaultGitHubConfig config, String pat, boolean sealFailed) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在校验私有仓库并加载提交历史…");
        workers.execute(() -> {
            try {
                List<VaultGitHubSyncClient.VaultCommitSummary> commits =
                        VaultSyncUiHelper.verifiedGitHubHistory(
                                gitHubSyncCoordinator, config, pat, VaultGitHubSyncClient.DEFAULT_COMMITS_PER_PAGE);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (isFinishing() || isDestroyed()) return;
                    if (commits.isEmpty()) {
                        showBanner("未找到该密文文件的 GitHub 提交历史"
                                + (sealFailed ? "（Keystore 保存失败，未写入磁盘）" : ""), false);
                        return;
                    }
                    showGitHubHistoryDialog(config, pat, commits);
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

    private void showGitHubHistoryDialog(
            VaultGitHubConfig config,
            String pat,
            List<VaultGitHubSyncClient.VaultCommitSummary> commits) {
        String[] labels = new String[commits.size()];
        for (int i = 0; i < commits.size(); i++) {
            VaultGitHubSyncClient.VaultCommitSummary c = commits.get(i);
            String shortSha = c.commitSha != null && c.commitSha.length() > 7
                    ? c.commitSha.substring(0, 7)
                    : (c.commitSha == null ? "" : c.commitSha);
            String time = c.timestampIso == null || c.timestampIso.isEmpty() ? "" : c.timestampIso + "\n";
            String msg = c.message == null || c.message.isEmpty() ? "(无说明)" : c.message;
            labels[i] = shortSha + " · " + msg + "\n" + time.trim();
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("GitHub 密文提交历史（点击预览回滚）")
                .setItems(labels, (d, which) -> gitHubPreviewRollbackAsync(config, pat, commits.get(which)))
                .setNegativeButton("关闭", null)
                .create();
        showSecureDialog(dialog);
    }

    private void gitHubPreviewRollbackAsync(
            VaultGitHubConfig config,
            String pat,
            VaultGitHubSyncClient.VaultCommitSummary commit) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在解密预览历史快照（不修改本地文件）…");
        workers.execute(() -> {
            char[] masterPassword = null;
            try {
                masterPassword = sessionManager.copyMasterPassword();
                VaultDocument previewDoc = VaultSyncUiHelper.verifiedGitHubPreviewRollback(
                        gitHubSyncCoordinator, config, pat, commit.commitSha, masterPassword);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (isFinishing() || isDestroyed()) return;
                    AlertDialog confirm = new AlertDialog.Builder(this)
                            .setTitle("历史快照预览")
                            .setMessage(VaultSyncUiHelper.formatRollbackPreview(commit, previewDoc))
                            .setPositiveButton("确认回滚到此快照", (d, w) -> gitHubRestoreCommitAsync(config, pat, commit))
                            .setNegativeButton("取消", null)
                            .create();
                    showSecureDialog(confirm);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        showBanner(describeError(ex), true);
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(masterPassword);
            }
        });
    }

    private void gitHubRestoreCommitAsync(
            VaultGitHubConfig config,
            String pat,
            VaultGitHubSyncClient.VaultCommitSummary commit) {
        if (!sessionManager.isUnlocked() || busy) return;
        setBusy(true, "正在回滚并刷新保险库会话…");
        workers.execute(() -> {
            char[] masterPassword = null;
            try {
                masterPassword = sessionManager.copyMasterPassword();
                VaultDocument restored = VaultSyncUiHelper.verifiedGitHubRestoreFromCommit(
                        gitHubSyncCoordinator, sessionManager, config, pat, commit.commitSha, masterPassword);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (!isFinishing() && !isDestroyed()) {
                        currentDocument = restored;
                        refreshTabsAndList();
                        String shortSha = commit.commitSha != null && commit.commitSha.length() > 7
                                ? commit.commitSha.substring(0, 7)
                                : (commit.commitSha == null ? "" : commit.commitSha);
                        showBanner("已回滚到提交 " + shortSha + " · 共 "
                                + restored.getActiveEntries().size() + " 条有效记录", false);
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
                VaultKeyDerivation.wipe(masterPassword);
            }
        });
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
        header.addView(typeToggle, new LinearLayout.LayoutParams(-2, dp(48)));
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
        if (ex instanceof VaultSyncException) {
            return VaultSyncUiHelper.describeGitHubSyncError((VaultSyncException) ex);
        }
        if (ex instanceof VaultSyncConflictException) {
            return VaultSyncUiHelper.describeConflictReason((VaultSyncConflictException) ex);
        }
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
        et.setMinHeight(dp(48));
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
        ToolUi.touch(b, dp(48));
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
