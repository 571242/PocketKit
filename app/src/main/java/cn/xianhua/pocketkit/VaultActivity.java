package cn.xianhua.pocketkit;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import cn.xianhua.pocketkit.vault.TotpCountdownRingView;
import cn.xianhua.pocketkit.vault.TotpEngine;
import cn.xianhua.pocketkit.vault.TotpQrScannerDialog;
import cn.xianhua.pocketkit.vault.TotpUriParser;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultStore;
import cn.xianhua.pocketkit.vault.VaultWorkspaceSession;

/**
 * Unified offline encrypted vault ({@code S01}) and TOTP authenticator ({@code S02}).
 *
 * <p>Stores passwords, secure notes, and TOTP secrets inside the same {@code PKV1}
 * master-password vault with shared session unlock, categories, tags, instant search,
 * live Canvas countdown rings, and automatic clipboard clearing.
 */
public final class VaultActivity extends BaseToolActivity {

    public static final String TOOL_ID_VAULT = "S01";
    public static final String TOOL_ID_TOTP = "S02";

    private static final String PREFS_NAME = "pocketkit_vault_prefs";
    private static final String KEY_CLIPBOARD_CLEAR_SEC = "clipboard_clear_sec";
    private static final int DEFAULT_CLIPBOARD_CLEAR_SEC = 30;
    private static final long TICK_INTERVAL_MS = 150L;

    private static final int REQ_CAMERA_PERMISSION = 8101;
    private static final int REQ_PICK_QR_IMAGE = 8102;
    private static final int REQ_EXPORT_BACKUP = 8103;
    private static final int REQ_IMPORT_BACKUP = 8104;

    private static final List<String> PRESET_CATEGORIES = Arrays.asList(
            "常用", "开发", "金融", "工作", "社交", "云服务");

    public static boolean supports(String id) {
        return TOOL_ID_VAULT.equals(id) || TOOL_ID_TOTP.equals(id);
    }

    public static String limitation(String id) {
        return "";
    }

    private static final class TotpCardBinding {
        final VaultEntry entry;
        final TextView codeView;
        final TotpCountdownRingView ringView;
        final TextView feedbackView;
        long lastStep = Long.MIN_VALUE;
        String currentRawCode = "";

        TotpCardBinding(
                VaultEntry entry,
                TextView codeView,
                TotpCountdownRingView ringView,
                TextView feedbackView) {
            this.entry = entry;
            this.codeView = codeView;
            this.ringView = ringView;
            this.feedbackView = feedbackView;
        }
    }

    private VaultStore vaultStore;
    private VaultWorkspaceSession session;
    private SharedPreferences prefs;
    private Handler uiHandler;

    private VaultWorkspaceSession.TabMode activeTab = VaultWorkspaceSession.TabMode.ALL;
    private String selectedCategory = "";
    private String searchQuery = "";
    private int clipboardClearSeconds = DEFAULT_CLIPBOARD_CLEAR_SEC;
    private boolean busy = false;

    private int borderColor;
    private int subtleBg;
    private int warningColor;
    private int successColor;

    private LinearLayout contentContainer;
    private LinearLayout chipsContainer;
    private LinearLayout listContainer;
    private TextView statusBanner;
    private TextView tabTotpBtn;
    private TextView tabCredBtn;
    private TextView tabAllBtn;
    private EditText searchInput;

    private final List<TotpCardBinding> activeTotpBindings = new ArrayList<>();
    private TotpQrScannerDialog activeScannerDialog;
    private Runnable pendingQrCameraAction;
    private QrImageTarget pendingQrImageTarget;

    private String lastCopiedSecret;
    private Runnable clipboardClearRunnable;
    private boolean tickerRunning = false;

    private interface QrImageTarget {
        void onUriDecoded(TotpUriParser.Spec spec);
    }

    private final Runnable totpTicker = new Runnable() {
        @Override
        public void run() {
            if (!tickerRunning || isFinishing() || isDestroyed()) {
                return;
            }
            refreshVisibleTotpCards();
            uiHandler.postDelayed(this, TICK_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        super.onCreate(state);

        uiHandler = new Handler(Looper.getMainLooper());
        vaultStore = VaultStore.forContext(this);
        session = VaultWorkspaceSession.shared();
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        clipboardClearSeconds = prefs.getInt(KEY_CLIPBOARD_CLEAR_SEC, DEFAULT_CLIPBOARD_CLEAR_SEC);

        borderColor = dark ? 0xFF3A4C67 : 0xFFD7E0ED;
        subtleBg = dark ? 0xFF152236 : 0xFFEAF0FA;
        warningColor = dark ? 0xFFFF8A80 : 0xFFD93025;
        successColor = dark ? 0xFF81C995 : 0xFF188038;

        if (state != null) {
            String savedTab = state.getString("active_tab", "");
            if ("TOTP".equals(savedTab)) {
                activeTab = VaultWorkspaceSession.TabMode.TOTP;
            } else if ("CREDENTIALS".equals(savedTab)) {
                activeTab = VaultWorkspaceSession.TabMode.CREDENTIALS;
            } else if ("ALL".equals(savedTab)) {
                activeTab = VaultWorkspaceSession.TabMode.ALL;
            } else {
                activeTab = TOOL_ID_TOTP.equals(toolId) ? VaultWorkspaceSession.TabMode.TOTP : VaultWorkspaceSession.TabMode.ALL;
            }
            selectedCategory = state.getString("selected_category", "");
            searchQuery = state.getString("search_query", "");
        } else {
            activeTab = TOOL_ID_TOTP.equals(toolId) ? VaultWorkspaceSession.TabMode.TOTP : VaultWorkspaceSession.TabMode.ALL;
        }

        contentContainer = new LinearLayout(this);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        body.addView(contentContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        renderRootState();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (session != null && session.isUnlocked()) {
            startTotpTicker();
        }
    }

    @Override
    protected void onStop() {
        stopTotpTicker();
        if (activeScannerDialog != null) {
            activeScannerDialog.dismiss();
            activeScannerDialog = null;
        }
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putString("active_tab", activeTab.name());
        outState.putString("selected_category", selectedCategory);
        outState.putString("search_query", searchQuery);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onDestroy() {
        stopTotpTicker();
        if (uiHandler != null && clipboardClearRunnable != null) {
            uiHandler.removeCallbacks(clipboardClearRunnable);
            clipboardClearRunnable = null;
        }
        if (activeScannerDialog != null) {
            activeScannerDialog.stopAndRelease();
            activeScannerDialog = null;
        }
        activeTotpBindings.clear();
        super.onDestroy();
    }

    private void renderRootState() {
        stopTotpTicker();
        activeTotpBindings.clear();
        contentContainer.removeAllViews();
        if (session.isUnlocked()) {
            buildUnlockedWorkspace();
            startTotpTicker();
        } else {
            buildLockScreen();
        }
    }

    private void buildLockScreen() {
        boolean exists = vaultStore.exists();

        LinearLayout card = makeCard();
        TextView heading = new TextView(this);
        heading.setText(exists ? "解锁统一加密密码库" : "创建统一加密密码库");
        ToolUi.text(heading, ink, 19);
        heading.setTypeface(null, Typeface.BOLD);
        card.addView(heading);

        TextView desc = new TextView(this);
        String targetHint = TOOL_ID_TOTP.equals(toolId)
                ? "解锁一次即可进入 TOTP 动态口令并共享访问密码本。本地 PKV1 加密（Argon2id + AES-256-GCM），仅主密码解锁，默认不导出明文。"
                : "密码、安全笔记与 TOTP 动态口令共用同一个本地加密密码库。仅主密码解锁，无需复杂恢复码，默认不导出明文。";
        desc.setText(targetHint);
        ToolUi.text(desc, muted, 13);
        desc.setPadding(0, dp(6), 0, dp(14));
        card.addView(desc);

        EditText passwordField = makePasswordEditText("主密码");
        card.addView(passwordField, fullWidthLp(0));

        EditText confirmField = null;
        if (!exists) {
            confirmField = makePasswordEditText("再次输入主密码确认");
            card.addView(confirmField, fullWidthLp(dp(10)));
        }
        final EditText confirmRef = confirmField;

        TextView errorView = new TextView(this);
        ToolUi.text(errorView, warningColor, 13);
        errorView.setVisibility(View.GONE);
        errorView.setPadding(0, dp(8), 0, 0);
        card.addView(errorView);

        Button submitBtn = makePrimaryButton(exists ? "解锁密码库" : "创建并进入", () -> {
            if (busy) {
                return;
            }
            char[] pwd = extractChars(passwordField);
            if (pwd.length == 0) {
                VaultKeyDerivation.wipe(pwd);
                showInlineError(errorView, "请输入主密码");
                return;
            }
            if (!exists) {
                char[] confirm = extractChars(confirmRef);
                boolean match = Arrays.equals(pwd, confirm);
                VaultKeyDerivation.wipe(confirm);
                if (!match) {
                    VaultKeyDerivation.wipe(pwd);
                    showInlineError(errorView, "两次输入的主密码不一致");
                    return;
                }
                if (pwd.length < 4) {
                    VaultKeyDerivation.wipe(pwd);
                    showInlineError(errorView, "主密码长度至少 4 位");
                    return;
                }
            }
            errorView.setVisibility(View.GONE);
            passwordField.setText("");
            if (confirmRef != null) {
                confirmRef.setText("");
            }
            busy = true;
            submitBtnEnabled(card, false);
            workers.execute(() -> {
                try {
                    VaultDocument doc = exists
                            ? vaultStore.unlock(pwd)
                            : vaultStore.create(VaultDocument.createEmpty(), pwd);
                    session.open(doc, pwd);
                    runOnUiThread(() -> {
                        busy = false;
                        renderRootState();
                    });
                } catch (VaultException ex) {
                    String msg = ex.getErrorCode() == VaultException.ErrorCode.AUTHENTICATION_FAILED
                            ? "主密码错误或密文已损坏，请重试"
                            : "密码库操作失败：" + ex.getMessage();
                    runOnUiThread(() -> {
                        busy = false;
                        submitBtnEnabled(card, true);
                        showInlineError(errorView, msg);
                    });
                } catch (Exception ex) {
                    runOnUiThread(() -> {
                        busy = false;
                        submitBtnEnabled(card, true);
                        showInlineError(errorView, "操作未完成：" + ex.getMessage());
                    });
                } finally {
                    VaultKeyDerivation.wipe(pwd);
                }
            });
        });
        card.addView(submitBtn, fullWidthLp(dp(14)));

        Button importBtn = makeSecondaryButton("导入已加密的 .pkv1 备份", () -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_IMPORT_BACKUP);
        });
        card.addView(importBtn, fullWidthLp(dp(8)));

        contentContainer.addView(card, fullWidthLp(0));
    }

    private void buildUnlockedWorkspace() {
        // 1. Shared status & quick controls bar
        LinearLayout statusCard = makeCard();
        statusBanner = new TextView(this);
        ToolUi.text(statusBanner, muted, 12);
        statusCard.addView(statusBanner);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = fullWidthLp(dp(10));
        statusCard.addView(actionRow, rowLp);

        Button addTotpBtn = makeCompactButton("+ TOTP", true, () -> showTotpEditorDialog(null));
        Button addCredBtn = makeCompactButton("+ 密码/笔记", false, () -> showCredentialEditorDialog(null));
        Button clearDelayBtn = makeCompactButton("剪贴板 " + clipboardClearSeconds + "s", false, this::cycleClipboardTimeout);
        Button backupBtn = makeCompactButton("加密备份", false, this::launchEncryptedBackupExport);
        Button lockBtn = makeCompactButton("锁定", false, this::lockVault);
        lockBtn.setTextColor(warningColor);

        HorizontalScrollView actionsScroll = new HorizontalScrollView(this);
        actionsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout actionsStrip = new LinearLayout(this);
        actionsStrip.setOrientation(LinearLayout.HORIZONTAL);
        addChipWithMargin(actionsStrip, addTotpBtn, dp(8));
        addChipWithMargin(actionsStrip, addCredBtn, dp(8));
        addChipWithMargin(actionsStrip, clearDelayBtn, dp(8));
        addChipWithMargin(actionsStrip, backupBtn, dp(8));
        addChipWithMargin(actionsStrip, lockBtn, 0);
        actionsScroll.addView(actionsStrip);
        actionRow.addView(actionsScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        contentContainer.addView(statusCard, fullWidthLp(0));

        // 2. First-class tabs: TOTP / Passwords & Notes / All
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabBar.setBackground(ToolUi.fill(subtleBg, dp(14), borderColor, dp(1)));

        tabTotpBtn = makeTabView("TOTP 验证码", VaultWorkspaceSession.TabMode.TOTP);
        tabCredBtn = makeTabView("密码与笔记", VaultWorkspaceSession.TabMode.CREDENTIALS);
        tabAllBtn = makeTabView("全部", VaultWorkspaceSession.TabMode.ALL);

        tabBar.addView(tabTotpBtn, new LinearLayout.LayoutParams(0, dp(40), 1f));
        tabBar.addView(tabCredBtn, new LinearLayout.LayoutParams(0, dp(40), 1f));
        tabBar.addView(tabAllBtn, new LinearLayout.LayoutParams(0, dp(40), 1f));
        contentContainer.addView(tabBar, fullWidthLp(dp(10)));

        // 3. Shared instant search bar
        searchInput = new EditText(this);
        searchInput.setHint("搜索服务商、账号、分类、标签或备注…");
        searchInput.setSingleLine(true);
        searchInput.setTextColor(ink);
        searchInput.setHintTextColor(muted);
        ToolUi.text(searchInput, ink, 15);
        searchInput.setMinHeight(dp(46));
        searchInput.setPadding(dp(14), dp(10), dp(14), dp(10));
        searchInput.setBackground(ToolUi.fill(surface, dp(14), borderColor, dp(1)));
        if (!searchQuery.isEmpty()) {
            searchInput.setText(searchQuery);
            searchInput.setSelection(searchQuery.length());
        }
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                searchQuery = s == null ? "" : s.toString();
                renderEntryList();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        contentContainer.addView(searchInput, fullWidthLp(dp(10)));

        // 4. Shared horizontal category chips
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipsContainer = new LinearLayout(this);
        chipsContainer.setOrientation(LinearLayout.HORIZONTAL);
        chipScroll.addView(chipsContainer);
        contentContainer.addView(chipScroll, fullWidthLp(dp(8)));

        // 5. Filtered entries container
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.addView(listContainer, fullWidthLp(dp(8)));

        updateTabStyles();
        renderCategoryChips();
        renderEntryList();
    }

    private TextView makeTabView(String label, VaultWorkspaceSession.TabMode mode) {
        TextView tab = new TextView(this);
        tab.setText(label);
        tab.setGravity(Gravity.CENTER);
        ToolUi.text(tab, ink, 14);
        tab.setTypeface(null, Typeface.BOLD);
        tab.setFocusable(true);
        tab.setOnClickListener(v -> {
            if (activeTab != mode) {
                activeTab = mode;
                updateTabStyles();
                renderEntryList();
            }
        });
        return tab;
    }

    private void updateTabStyles() {
        applyTabStyle(tabTotpBtn, activeTab == VaultWorkspaceSession.TabMode.TOTP);
        applyTabStyle(tabCredBtn, activeTab == VaultWorkspaceSession.TabMode.CREDENTIALS);
        applyTabStyle(tabAllBtn, activeTab == VaultWorkspaceSession.TabMode.ALL);
    }

    private void applyTabStyle(TextView tab, boolean selected) {
        if (tab == null) {
            return;
        }
        if (selected) {
            tab.setBackground(ToolUi.fill(accent, dp(10), Color.TRANSPARENT, 0));
            tab.setTextColor(dark ? 0xFF0E1B30 : Color.WHITE);
        } else {
            tab.setBackground(null);
            tab.setTextColor(muted);
        }
    }

    private void renderCategoryChips() {
        if (chipsContainer == null) {
            return;
        }
        chipsContainer.removeAllViews();
        VaultDocument doc = session.getDocument();
        Set<String> allCategories = new LinkedHashSet<>();
        allCategories.add("");
        if (doc != null) {
            allCategories.addAll(VaultWorkspaceSession.collectCategories(doc.getEntries()));
        }
        allCategories.addAll(PRESET_CATEGORIES);

        for (String cat : allCategories) {
            boolean selected = cat.equals(selectedCategory);
            TextView chip = new TextView(this);
            chip.setText(cat.isEmpty() ? "全部分类" : cat);
            ToolUi.text(chip, selected ? (dark ? 0xFF0E1B30 : Color.WHITE) : ink, 13);
            chip.setPadding(dp(12), dp(7), dp(12), dp(7));
            chip.setBackground(ToolUi.ripple(
                    this,
                    selected ? accent : surface,
                    dp(16),
                    selected ? accent : borderColor,
                    dp(1)));
            chip.setOnClickListener(v -> {
                selectedCategory = cat;
                renderCategoryChips();
                renderEntryList();
            });
            addChipWithMargin(chipsContainer, chip, dp(8));
        }
    }

    private void renderEntryList() {
        if (listContainer == null) {
            return;
        }
        activeTotpBindings.clear();
        listContainer.removeAllViews();

        VaultDocument doc = session.getDocument();
        if (doc == null) {
            return;
        }
        List<VaultEntry> allEntries = doc.getActiveEntries();
        int totpCount = 0;
        int credCount = 0;
        for (VaultEntry entry : allEntries) {
            if (entry.getType() == VaultEntry.Type.TOTP) {
                totpCount++;
            } else {
                credCount++;
            }
        }
        if (statusBanner != null) {
            statusBanner.setText("已解锁 · 修订 r" + doc.getRevision()
                    + " · TOTP " + totpCount + " 项 · 密码/笔记 " + credCount + " 项"
                    + " · 本地加密 (.pkv1) · WebDAV/GitHub 同步就绪");
        }

        List<VaultEntry> filtered = VaultWorkspaceSession.filterEntries(
                allEntries, activeTab, selectedCategory, searchQuery);

        if (filtered.isEmpty()) {
            LinearLayout emptyCard = makeCard();
            TextView title = new TextView(this);
            title.setText(activeTab == VaultWorkspaceSession.TabMode.TOTP
                    ? "暂无 TOTP 动态口令"
                    : "当前筛选下暂无条目");
            ToolUi.text(title, ink, 16);
            title.setTypeface(null, Typeface.BOLD);
            emptyCard.addView(title);

            TextView tip = new TextView(this);
            tip.setText(activeTab == VaultWorkspaceSession.TabMode.TOTP
                    ? "点击上方「+ TOTP」通过相机扫码、粘贴 otpauth:// 链接或手动输入 Base32 密钥绑定新服务（适合逐步迁移新 2FA 绑定）。"
                    : "可以切换标签、清空搜索词，或点击上方按钮新建 TOTP / 密码 / 安全笔记。");
            ToolUi.text(tip, muted, 13);
            tip.setPadding(0, dp(6), 0, 0);
            emptyCard.addView(tip);
            listContainer.addView(emptyCard, fullWidthLp(0));
            return;
        }

        for (VaultEntry entry : filtered) {
            if (entry.getType() == VaultEntry.Type.TOTP) {
                listContainer.addView(buildTotpCard(entry), fullWidthLp(dp(8)));
            } else {
                listContainer.addView(buildCredentialCard(entry), fullWidthLp(dp(8)));
            }
        }
        refreshVisibleTotpCards();
    }

    private View buildTotpCard(VaultEntry entry) {
        LinearLayout card = makeCard();
        card.setBackground(ToolUi.ripple(this, surface, dp(16), borderColor, dp(1)));
        card.setClickable(true);
        card.setFocusable(true);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);

        TextView issuerView = new TextView(this);
        issuerView.setText(entry.getIssuer().isEmpty() ? "未命名 TOTP" : entry.getIssuer());
        ToolUi.text(issuerView, ink, 16);
        issuerView.setTypeface(null, Typeface.BOLD);
        metaCol.addView(issuerView);

        if (!entry.getAccountName().isEmpty()) {
            TextView accountView = new TextView(this);
            accountView.setText(entry.getAccountName());
            ToolUi.text(accountView, muted, 13);
            accountView.setPadding(0, dp(2), 0, 0);
            metaCol.addView(accountView);
        }

        String metaBadges = buildBadgesText(entry);
        if (!metaBadges.isEmpty()) {
            TextView badgeView = new TextView(this);
            badgeView.setText(metaBadges);
            ToolUi.text(badgeView, accent, 11);
            badgeView.setPadding(0, dp(4), 0, 0);
            metaCol.addView(badgeView);
        }

        topRow.addView(metaCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView editBtn = new TextView(this);
        editBtn.setText("编辑");
        ToolUi.text(editBtn, muted, 13);
        editBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        editBtn.setBackground(ToolUi.ripple(this, subtleBg, dp(10), Color.TRANSPARENT, 0));
        editBtn.setOnClickListener(v -> showTotpEditorDialog(entry));
        topRow.addView(editBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(topRow, fullWidthLp(0));

        LinearLayout codeRow = new LinearLayout(this);
        codeRow.setOrientation(LinearLayout.HORIZONTAL);
        codeRow.setGravity(Gravity.CENTER_VERTICAL);
        codeRow.setPadding(0, dp(10), 0, 0);

        TextView codeView = new TextView(this);
        ToolUi.text(codeView, accent, 30);
        codeView.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        codeView.setLetterSpacing(0.08f);
        codeRow.addView(codeView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TotpCountdownRingView ringView = new TotpCountdownRingView(this);
        ringView.setPalette(
                accent,
                warningColor,
                dark ? 0x33A8B8D1 : 0x2661718A,
                ink);
        codeRow.addView(ringView, new LinearLayout.LayoutParams(dp(44), dp(44)));
        card.addView(codeRow, fullWidthLp(0));

        TextView feedbackView = new TextView(this);
        feedbackView.setText("点击卡片复制验证码");
        ToolUi.text(feedbackView, muted, 12);
        feedbackView.setPadding(0, dp(6), 0, 0);
        card.addView(feedbackView);

        TotpCardBinding binding = new TotpCardBinding(entry, codeView, ringView, feedbackView);
        activeTotpBindings.add(binding);

        card.setOnClickListener(v -> {
            if (!binding.currentRawCode.isEmpty()) {
                copySensitiveToClipboard("TOTP 验证码", binding.currentRawCode);
                feedbackView.setText("已复制验证码 · " + clipboardClearSeconds + " 秒后自动清空剪贴板");
                feedbackView.setTextColor(successColor);
                uiHandler.postDelayed(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        feedbackView.setText("点击卡片复制验证码");
                        feedbackView.setTextColor(muted);
                    }
                }, 2500L);
            }
        });
        card.setOnLongClickListener(v -> {
            showTotpEditorDialog(entry);
            return true;
        });

        return card;
    }

    private View buildCredentialCard(VaultEntry entry) {
        LinearLayout card = makeCard();
        boolean isNote = entry.getType() == VaultEntry.Type.SECURE_NOTE;

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = new TextView(this);
        titleView.setText((isNote ? "[笔记] " : "[密码] ") + (entry.getTitle().isEmpty() ? "未命名条目" : entry.getTitle()));
        ToolUi.text(titleView, ink, 16);
        titleView.setTypeface(null, Typeface.BOLD);
        headerRow.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView editBtn = new TextView(this);
        editBtn.setText("编辑");
        ToolUi.text(editBtn, muted, 13);
        editBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        editBtn.setBackground(ToolUi.ripple(this, subtleBg, dp(10), Color.TRANSPARENT, 0));
        editBtn.setOnClickListener(v -> showCredentialEditorDialog(entry));
        headerRow.addView(editBtn);
        card.addView(headerRow, fullWidthLp(0));

        if (!entry.getUsername().isEmpty()) {
            TextView userView = new TextView(this);
            userView.setText("账号：" + entry.getUsername());
            ToolUi.text(userView, muted, 13);
            userView.setPadding(0, dp(4), 0, 0);
            card.addView(userView);
        }
        if (!entry.getUrl().isEmpty()) {
            TextView urlView = new TextView(this);
            urlView.setText(entry.getUrl());
            ToolUi.text(urlView, muted, 12);
            urlView.setPadding(0, dp(2), 0, 0);
            card.addView(urlView);
        }

        String badges = buildBadgesText(entry);
        if (!badges.isEmpty()) {
            TextView badgeView = new TextView(this);
            badgeView.setText(badges);
            ToolUi.text(badgeView, accent, 11);
            badgeView.setPadding(0, dp(4), 0, 0);
            card.addView(badgeView);
        }

        if (isNote && !entry.getNotes().isEmpty()) {
            TextView notePreview = new TextView(this);
            String snippet = entry.getNotes().length() > 120
                    ? entry.getNotes().substring(0, 120) + "…"
                    : entry.getNotes();
            notePreview.setText(snippet);
            ToolUi.text(notePreview, ink, 13);
            notePreview.setPadding(0, dp(6), 0, 0);
            card.addView(notePreview);
        }

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(8), 0, 0);
        if (!entry.getUsername().isEmpty()) {
            Button copyUserBtn = makeCompactButton("复制账号", false, () ->
                    copySensitiveToClipboard("账号", entry.getUsername()));
            addChipWithMargin(btnRow, copyUserBtn, dp(8));
        }
        if (!isNote && !entry.getPassword().isEmpty()) {
            Button copyPwdBtn = makeCompactButton("复制密码", true, () ->
                    copySensitiveToClipboard("密码", entry.getPassword()));
            addChipWithMargin(btnRow, copyPwdBtn, dp(8));
        }
        if (isNote && !entry.getNotes().isEmpty()) {
            Button copyNoteBtn = makeCompactButton("复制笔记", false, () ->
                    copySensitiveToClipboard("安全笔记", entry.getNotes()));
            addChipWithMargin(btnRow, copyNoteBtn, dp(8));
        }
        if (btnRow.getChildCount() > 0) {
            card.addView(btnRow, fullWidthLp(0));
        }

        return card;
    }

    private String buildBadgesText(VaultEntry entry) {
        StringBuilder sb = new StringBuilder();
        if (!entry.getCategory().isEmpty()) {
            sb.append("#").append(entry.getCategory());
        }
        if (!entry.getTags().isEmpty()) {
            for (String tag : entry.getTags().split("[,，\\s]+")) {
                String clean = tag.trim();
                if (!clean.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append("  ");
                    }
                    sb.append("#").append(clean);
                }
            }
        }
        return sb.toString();
    }

    private void startTotpTicker() {
        if (tickerRunning || uiHandler == null) {
            return;
        }
        tickerRunning = true;
        refreshVisibleTotpCards();
        uiHandler.postDelayed(totpTicker, TICK_INTERVAL_MS);
    }

    private void stopTotpTicker() {
        tickerRunning = false;
        if (uiHandler != null) {
            uiHandler.removeCallbacks(totpTicker);
        }
    }

    private void refreshVisibleTotpCards() {
        long now = System.currentTimeMillis();
        for (TotpCardBinding binding : activeTotpBindings) {
            int period = binding.entry.getTotpPeriodSeconds();
            int digits = binding.entry.getTotpDigits();
            TotpEngine.Algorithm alg = binding.entry.getTotpAlgorithm();
            long step = TotpEngine.timeStep(now, period);
            if (step != binding.lastStep) {
                try {
                    String raw = TotpEngine.generateCode(
                            binding.entry.getTotpSecret(), now, period, digits, alg);
                    binding.currentRawCode = raw;
                    binding.codeView.setText(TotpEngine.formatGrouped(raw));
                } catch (Exception ex) {
                    binding.currentRawCode = "";
                    binding.codeView.setText("密钥无效");
                }
                binding.lastStep = step;
            }
            binding.ringView.updateProgress(
                    TotpEngine.remainingFraction(now, period),
                    TotpEngine.remainingSeconds(now, period));
        }
    }

    private void copySensitiveToClipboard(String label, String secretValue) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        ClipData clip = ClipData.newPlainText(label, secretValue);
        if (Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        lastCopiedSecret = secretValue;
        Toast.makeText(this, "已复制" + label + "，" + clipboardClearSeconds + " 秒后自动清空", Toast.LENGTH_SHORT).show();

        if (clipboardClearRunnable != null) {
            uiHandler.removeCallbacks(clipboardClearRunnable);
        }
        final String expected = secretValue;
        clipboardClearRunnable = () -> clearClipboardIfMatches(expected);
        uiHandler.postDelayed(clipboardClearRunnable, clipboardClearSeconds * 1000L);
    }

    private void clearClipboardIfMatches(String expectedSecret) {
        if (expectedSecret == null) {
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        try {
            ClipData current = cm.getPrimaryClip();
            if (current != null && current.getItemCount() > 0) {
                CharSequence text = current.getItemAt(0).getText();
                if (text != null && expectedSecret.contentEquals(text)) {
                    if (Build.VERSION.SDK_INT >= 28) {
                        cm.clearPrimaryClip();
                    } else {
                        cm.setPrimaryClip(ClipData.newPlainText("", ""));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (expectedSecret.equals(lastCopiedSecret)) {
            lastCopiedSecret = null;
        }
    }

    private void cycleClipboardTimeout() {
        if (clipboardClearSeconds == 15) {
            clipboardClearSeconds = 30;
        } else if (clipboardClearSeconds == 30) {
            clipboardClearSeconds = 60;
        } else {
            clipboardClearSeconds = 15;
        }
        prefs.edit().putInt(KEY_CLIPBOARD_CLEAR_SEC, clipboardClearSeconds).apply();
        Toast.makeText(this, "剪贴板自动清空时间已设为 " + clipboardClearSeconds + " 秒", Toast.LENGTH_SHORT).show();
        renderRootState();
    }

    private void lockVault() {
        stopTotpTicker();
        if (lastCopiedSecret != null) {
            clearClipboardIfMatches(lastCopiedSecret);
        }
        if (clipboardClearRunnable != null && uiHandler != null) {
            uiHandler.removeCallbacks(clipboardClearRunnable);
            clipboardClearRunnable = null;
        }
        session.lock();
        Toast.makeText(this, "密码库已锁定并清除内存密钥", Toast.LENGTH_SHORT).show();
        renderRootState();
    }

    private void showTotpEditorDialog(VaultEntry existing) {
        boolean isEdit = existing != null;
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(14), dp(18), dp(14));
        scroll.addView(form);

        final EditText issuerInput = dialogField(form, "服务商 / Issuer", "例如 GitHub、Google", isEdit ? existing.getIssuer() : "");
        final EditText accountInput = dialogField(form, "账号名称", "例如 alice@example.com", isEdit ? existing.getAccountName() : "");
        final EditText secretInput = dialogField(form, "Base32 密钥", "例如 JBSWY3DPEHPK3PXP", isEdit ? existing.getTotpSecret() : "");
        final Spinner digitsSpinner = dialogSpinner(form, "验证码位数", new String[]{"6 位", "8 位"},
                isEdit && existing.getTotpDigits() == 8 ? 1 : 0);
        final Spinner periodSpinner = dialogSpinner(form, "刷新周期", new String[]{"30 秒", "60 秒"},
                isEdit && existing.getTotpPeriodSeconds() == 60 ? 1 : 0);
        final Spinner algSpinner = dialogSpinner(form, "HMAC 算法", new String[]{"SHA1", "SHA256", "SHA512"},
                isEdit ? existing.getTotpAlgorithm().ordinal() : 0);
        final EditText categoryInput = dialogField(form, "分类（与密码库共享）", "例如 开发、金融、常用",
                isEdit ? existing.getCategory() : selectedCategory);
        final EditText tagsInput = dialogField(form, "标签（逗号分隔）", "例如 2FA, 工作", isEdit ? existing.getTags() : "");
        final EditText notesInput = dialogField(form, "备注", "可选备注（不会明文导出）", isEdit ? existing.getNotes() : "");

        final QrImageTarget applySpec = spec -> {
            issuerInput.setText(spec.issuer);
            accountInput.setText(spec.accountName);
            secretInput.setText(spec.secret);
            digitsSpinner.setSelection(spec.digits == 8 ? 1 : 0);
            periodSpinner.setSelection(spec.periodSeconds == 60 ? 1 : 0);
            algSpinner.setSelection(spec.algorithm.ordinal());
            Toast.makeText(this, "已解析 otpauth:// 配置", Toast.LENGTH_SHORT).show();
        };

        if (!isEdit) {
            LinearLayout quickBar = new LinearLayout(this);
            quickBar.setOrientation(LinearLayout.HORIZONTAL);
            quickBar.setPadding(0, 0, 0, dp(10));

            Button scanBtn = makeCompactButton("相机扫码", true, () -> launchQrCameraScan(applySpec));
            Button galleryBtn = makeCompactButton("相册二维码", false, () -> {
                pendingQrImageTarget = applySpec;
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("image/*");
                startActivityForResult(pick, REQ_PICK_QR_IMAGE);
            });
            Button pasteUriBtn = makeCompactButton("粘贴 otpauth://", false, () -> showPasteUriDialog(applySpec));

            addChipWithMargin(quickBar, scanBtn, dp(6));
            addChipWithMargin(quickBar, galleryBtn, dp(6));
            addChipWithMargin(quickBar, pasteUriBtn, 0);
            form.addView(quickBar, 0, fullWidthLp(0));
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(isEdit ? "编辑 TOTP 绑定" : "添加 TOTP 绑定")
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null);
        if (isEdit) {
            builder.setNeutralButton("删除", (d, w) -> confirmDeleteEntry(existing));
        }

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String issuer = issuerInput.getText().toString().trim();
            String account = accountInput.getText().toString().trim();
            String rawSecret = secretInput.getText().toString().trim();
            if (issuer.isEmpty()) {
                Toast.makeText(this, "请填写服务商名称", Toast.LENGTH_SHORT).show();
                return;
            }
            String normalizedSecret;
            try {
                normalizedSecret = TotpEngine.normalizeBase32Secret(rawSecret);
                byte[] testKey = TotpEngine.decodeBase32(normalizedSecret);
                VaultKeyDerivation.wipe(testKey);
            } catch (IllegalArgumentException ex) {
                Toast.makeText(this, ex.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            int digits = digitsSpinner.getSelectedItemPosition() == 1 ? 8 : 6;
            int period = periodSpinner.getSelectedItemPosition() == 1 ? 60 : 30;
            TotpEngine.Algorithm alg = TotpEngine.Algorithm.values()[algSpinner.getSelectedItemPosition()];

            VaultEntry.Builder entryBuilder = isEdit
                    ? existing.toBuilder().revision(existing.getRevision() + 1L)
                    : VaultEntry.newTotp(issuer);
            VaultEntry updated = entryBuilder
                    .title(issuer)
                    .issuer(issuer)
                    .username(account)
                    .account(account)
                    .totpSecret(normalizedSecret)
                    .totpDigits(digits)
                    .totpPeriodSeconds(period)
                    .totpAlgorithm(alg)
                    .category(categoryInput.getText().toString().trim())
                    .tags(tagsInput.getText().toString().trim())
                    .notes(notesInput.getText().toString().trim())
                    .updatedAtEpochMs(System.currentTimeMillis())
                    .build();

            persistEntryUpdate(updated, isEdit, dialog);
        }));
        dialog.show();
    }

    private void showPasteUriDialog(QrImageTarget target) {
        EditText uriInput = new EditText(this);
        uriInput.setHint("otpauth://totp/Issuer:account?secret=...");
        uriInput.setMinLines(3);
        uriInput.setPadding(dp(16), dp(12), dp(16), dp(12));

        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip()) {
            ClipData clip = cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                String clipText = clip.getItemAt(0).getText().toString().trim();
                if (clipText.toLowerCase(java.util.Locale.ROOT).startsWith("otpauth://")) {
                    uriInput.setText(clipText);
                }
            }
        }

        new AlertDialog.Builder(this)
                .setTitle("粘贴 otpauth:// 链接")
                .setView(uriInput)
                .setPositiveButton("解析填入", (d, w) -> {
                    try {
                        TotpUriParser.Spec spec = TotpUriParser.parse(uriInput.getText().toString());
                        target.onUriDecoded(spec);
                    } catch (IllegalArgumentException ex) {
                        Toast.makeText(this, ex.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void launchQrCameraScan(QrImageTarget target) {
        Runnable openScanner = () -> {
            if (activeScannerDialog != null) {
                activeScannerDialog.dismiss();
            }
            activeScannerDialog = new TotpQrScannerDialog(this, workers, new TotpQrScannerDialog.Callback() {
                @Override
                public void onQrDetected(String rawText) {
                    activeScannerDialog = null;
                    try {
                        TotpUriParser.Spec spec = TotpUriParser.parse(rawText);
                        target.onUriDecoded(spec);
                    } catch (IllegalArgumentException ex) {
                        Toast.makeText(VaultActivity.this, "二维码不是有效的 TOTP 链接：" + ex.getMessage(), Toast.LENGTH_LONG).show();
                    }
                }

                @Override
                public void onError(String message) {
                    activeScannerDialog = null;
                    Toast.makeText(VaultActivity.this, message, Toast.LENGTH_LONG).show();
                }
            });
            activeScannerDialog.show();
        };

        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openScanner.run();
        } else {
            pendingQrCameraAction = openScanner;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERMISSION);
        }
    }

    private void showCredentialEditorDialog(VaultEntry existing) {
        boolean isEdit = existing != null;
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(14), dp(18), dp(14));
        scroll.addView(form);

        final Spinner typeSpinner = dialogSpinner(form, "条目类型", new String[]{"登录密码", "安全笔记"},
                isEdit && existing.getType() == VaultEntry.Type.SECURE_NOTE ? 1 : 0);
        if (isEdit) {
            typeSpinner.setEnabled(false);
        }
        final EditText titleInput = dialogField(form, "标题", "例如 GitHub、公司 VPN", isEdit ? existing.getTitle() : "");
        final EditText userInput = dialogField(form, "账号 / 用户名", "可选", isEdit ? existing.getUsername() : "");
        final EditText pwdInput = dialogField(form, "密码", "安全笔记可留空", isEdit ? existing.getPassword() : "");
        final EditText urlInput = dialogField(form, "网址 / 应用", "https://...", isEdit ? existing.getUrl() : "");
        final EditText categoryInput = dialogField(form, "分类", "例如 开发、金融、常用",
                isEdit ? existing.getCategory() : selectedCategory);
        final EditText tagsInput = dialogField(form, "标签（逗号分隔）", "例如 工作, 常用", isEdit ? existing.getTags() : "");
        final EditText notesInput = dialogField(form, "备注 / 笔记内容", "受加密保护", isEdit ? existing.getNotes() : "");

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(isEdit ? "编辑密码库条目" : "添加密码 / 安全笔记")
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null);
        if (isEdit) {
            builder.setNeutralButton("删除", (d, w) -> confirmDeleteEntry(existing));
        }

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String title = titleInput.getText().toString().trim();
            if (title.isEmpty()) {
                Toast.makeText(this, "请填写标题", Toast.LENGTH_SHORT).show();
                return;
            }
            boolean isNote = typeSpinner.getSelectedItemPosition() == 1;
            VaultEntry.Builder b = isEdit
                    ? existing.toBuilder().revision(existing.getRevision() + 1L)
                    : (isNote ? VaultEntry.newSecureNote(title) : VaultEntry.newCredential(title));
            VaultEntry updated = b
                    .title(title)
                    .username(userInput.getText().toString().trim())
                    .password(pwdInput.getText().toString())
                    .url(urlInput.getText().toString().trim())
                    .category(categoryInput.getText().toString().trim())
                    .tags(tagsInput.getText().toString().trim())
                    .notes(notesInput.getText().toString().trim())
                    .updatedAtEpochMs(System.currentTimeMillis())
                    .build();

            persistEntryUpdate(updated, isEdit, dialog);
        }));
        dialog.show();
    }

    private void confirmDeleteEntry(VaultEntry target) {
        new AlertDialog.Builder(this)
                .setTitle("删除条目")
                .setMessage("确认从加密密码库中删除「" + target.getTitle() + "」？此操作不可撤销。")
                .setPositiveButton("确认删除", (d, w) -> persistEntryDelete(target.getId()))
                .setNegativeButton("取消", null)
                .show();
    }

    private void persistEntryUpdate(VaultEntry updated, boolean isEdit, AlertDialog dialog) {
        VaultDocument doc = session.getDocument();
        char[] pwd = session.copyMasterPassword();
        if (doc == null || pwd == null) {
            VaultKeyDerivation.wipe(pwd);
            Toast.makeText(this, "密码库已锁定，请重新解锁", Toast.LENGTH_SHORT).show();
            return;
        }
        List<VaultEntry> nextList = new ArrayList<>(doc.getEntries().size() + 1);
        boolean replaced = false;
        for (VaultEntry item : doc.getEntries()) {
            if (isEdit && item.getId().equals(updated.getId())) {
                nextList.add(updated);
                replaced = true;
            } else {
                nextList.add(item);
            }
        }
        if (!replaced) {
            nextList.add(updated);
        }
        VaultDocument candidate = doc.withEntries(nextList);
        dialog.dismiss();
        workers.execute(() -> {
            try {
                VaultDocument saved = vaultStore.save(candidate, pwd);
                session.updateDocument(saved);
                runOnUiThread(() -> {
                    Toast.makeText(this, "已加密保存到密码库", Toast.LENGTH_SHORT).show();
                    renderCategoryChips();
                    renderEntryList();
                });
            } catch (Exception ex) {
                runOnUiThread(() -> Toast.makeText(this, "保存失败：" + ex.getMessage(), Toast.LENGTH_LONG).show());
            } finally {
                VaultKeyDerivation.wipe(pwd);
            }
        });
    }

    private void persistEntryDelete(String entryId) {
        VaultDocument doc = session.getDocument();
        char[] pwd = session.copyMasterPassword();
        if (doc == null || pwd == null) {
            VaultKeyDerivation.wipe(pwd);
            return;
        }
        List<VaultEntry> nextList = new ArrayList<>(doc.getEntries().size());
        for (VaultEntry item : doc.getEntries()) {
            if (!item.getId().equals(entryId)) {
                nextList.add(item);
            }
        }
        VaultDocument candidate = doc.withEntries(nextList);
        workers.execute(() -> {
            try {
                VaultDocument saved = vaultStore.save(candidate, pwd);
                session.updateDocument(saved);
                runOnUiThread(() -> {
                    Toast.makeText(this, "条目已删除", Toast.LENGTH_SHORT).show();
                    renderCategoryChips();
                    renderEntryList();
                });
            } catch (Exception ex) {
                runOnUiThread(() -> Toast.makeText(this, "删除失败：" + ex.getMessage(), Toast.LENGTH_LONG).show());
            } finally {
                VaultKeyDerivation.wipe(pwd);
            }
        });
    }

    private void launchEncryptedBackupExport() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, "pocketkit-vault-" + System.currentTimeMillis() + ".pkv1");
        startActivityForResult(intent, REQ_EXPORT_BACKUP);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA_PERMISSION) {
            Runnable action = pendingQrCameraAction;
            pendingQrCameraAction = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED && action != null) {
                action.run();
            } else {
                Toast.makeText(this, "未授予相机权限，可使用粘贴 otpauth:// 或手动输入密钥", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_PICK_QR_IMAGE) {
            QrImageTarget target = pendingQrImageTarget;
            pendingQrImageTarget = null;
            if (target == null) {
                return;
            }
            workers.execute(() -> {
                try {
                    String raw = TotpQrScannerDialog.decodeQrFromImageUri(this, uri);
                    TotpUriParser.Spec spec = TotpUriParser.parse(raw);
                    runOnUiThread(() -> target.onUriDecoded(spec));
                } catch (Exception ex) {
                    runOnUiThread(() -> Toast.makeText(this, "图片二维码解析失败：" + ex.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        } else if (requestCode == REQ_EXPORT_BACKUP) {
            char[] pwd = session.copyMasterPassword();
            if (pwd == null) {
                return;
            }
            workers.execute(() -> {
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) {
                        throw new IllegalStateException("无法打开目标文件");
                    }
                    vaultStore.exportBackup(pwd, out);
                    runOnUiThread(() -> Toast.makeText(this, "已导出加密 .pkv1 备份（不含明文）", Toast.LENGTH_LONG).show());
                } catch (Exception ex) {
                    runOnUiThread(() -> Toast.makeText(this, "导出备份失败：" + ex.getMessage(), Toast.LENGTH_LONG).show());
                } finally {
                    VaultKeyDerivation.wipe(pwd);
                }
            });
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            promptBackupImportPassword(uri);
        }
    }

    private void promptBackupImportPassword(Uri uri) {
        EditText pwdInput = makePasswordEditText("输入该 .pkv1 备份的主密码");
        new AlertDialog.Builder(this)
                .setTitle("导入加密备份")
                .setView(pwdInput)
                .setPositiveButton("验证并导入", (d, w) -> {
                    char[] pwd = extractChars(pwdInput);
                    pwdInput.setText("");
                    if (pwd.length == 0) {
                        VaultKeyDerivation.wipe(pwd);
                        Toast.makeText(this, "请输入主密码", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    workers.execute(() -> {
                        try (InputStream in = getContentResolver().openInputStream(uri)) {
                            if (in == null) {
                                throw new IllegalStateException("无法读取备份文件");
                            }
                            VaultDocument imported = vaultStore.importBackup(in, pwd);
                            session.open(imported, pwd);
                            runOnUiThread(() -> {
                                Toast.makeText(this, "加密备份导入成功", Toast.LENGTH_SHORT).show();
                                renderRootState();
                            });
                        } catch (Exception ex) {
                            runOnUiThread(() -> Toast.makeText(this, "导入失败：" + ex.getMessage(), Toast.LENGTH_LONG).show());
                        } finally {
                            VaultKeyDerivation.wipe(pwd);
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(ToolUi.fill(surface, dp(16), borderColor, dp(1)));
        return card;
    }

    private EditText makePasswordEditText(String hint) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setTextColor(ink);
        input.setHintTextColor(muted);
        ToolUi.text(input, ink, 16);
        input.setMinHeight(dp(50));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(ToolUi.fill(subtleBg, dp(14), borderColor, dp(1)));
        return input;
    }

    private Button makePrimaryButton(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, dark ? 0xFF0E1B30 : Color.WHITE, 15);
        b.setTypeface(null, Typeface.BOLD);
        b.setMinHeight(dp(48));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, accent, dp(14), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private Button makeSecondaryButton(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, ink, 14);
        b.setMinHeight(dp(46));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, subtleBg, dp(14), borderColor, dp(1)));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private Button makeCompactButton(String label, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, primary ? (dark ? 0xFF0E1B30 : Color.WHITE) : ink, 13);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setMinHeight(dp(38));
        b.setMinimumHeight(dp(38));
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(
                this,
                primary ? accent : subtleBg,
                dp(12),
                primary ? Color.TRANSPARENT : borderColor,
                primary ? 0 : dp(1)));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private EditText dialogField(LinearLayout parent, String label, String hint, String initial) {
        TextView lbl = new TextView(this);
        lbl.setText(label);
        ToolUi.text(lbl, muted, 12);
        lbl.setPadding(0, dp(8), 0, dp(4));
        parent.addView(lbl);

        EditText field = new EditText(this);
        field.setHint(hint);
        if (initial != null && !initial.isEmpty()) {
            field.setText(initial);
        }
        field.setTextColor(ink);
        field.setHintTextColor(muted);
        ToolUi.text(field, ink, 15);
        field.setPadding(dp(12), dp(10), dp(12), dp(10));
        field.setBackground(ToolUi.fill(subtleBg, dp(12), borderColor, dp(1)));
        parent.addView(field, fullWidthLp(0));
        return field;
    }

    private Spinner dialogSpinner(LinearLayout parent, String label, String[] options, int selectedIndex) {
        TextView lbl = new TextView(this);
        lbl.setText(label);
        ToolUi.text(lbl, muted, 12);
        lbl.setPadding(0, dp(8), 0, dp(4));
        parent.addView(lbl);

        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(Math.max(0, Math.min(options.length - 1, selectedIndex)));
        parent.addView(spinner, fullWidthLp(0));
        return spinner;
    }

    private void addChipWithMargin(LinearLayout parent, View child, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = rightMargin;
        parent.addView(child, lp);
    }

    private LinearLayout.LayoutParams fullWidthLp(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        return lp;
    }

    private static char[] extractChars(EditText editText) {
        if (editText == null || editText.getText() == null) {
            return new char[0];
        }
        Editable editable = editText.getText();
        char[] chars = new char[editable.length()];
        editable.getChars(0, editable.length(), chars, 0);
        return chars;
    }

    private static void showInlineError(TextView view, String message) {
        view.setText(message);
        view.setVisibility(View.VISIBLE);
    }

    private static void submitBtnEnabled(ViewGroup container, boolean enabled) {
        for (int i = 0; i < container.getChildCount(); i++) {
            View child = container.getChildAt(i);
            if (child instanceof Button) {
                child.setEnabled(enabled);
            }
        }
    }
}
