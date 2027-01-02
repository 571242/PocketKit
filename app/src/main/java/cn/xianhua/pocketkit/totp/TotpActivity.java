package cn.xianhua.pocketkit.totp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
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
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.TotpQrScannerActivity;
import cn.xianhua.pocketkit.WindowInsetsHelper;
import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.vault.SecureDialogTracker;
import cn.xianhua.pocketkit.vault.TotpConfig;
import cn.xianhua.pocketkit.vault.TotpQrDecoder;
import cn.xianhua.pocketkit.vault.VaultAuthenticatorItem;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultSessionManager;
import cn.xianhua.pocketkit.vault.VaultStore;
import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.OtpAuthUriParser;
import cn.xianhua.pocketkit.vault.totp.TotpSpec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hardened offline TOTP Authenticator Activity backed by PocketKit's encrypted {@code PKV1} vault.
 *
 * <p>Security hardening self-contained inside this Activity:
 * <ul>
 *   <li>{@link WindowManager.LayoutParams#FLAG_SECURE} set before {@code setContentView} and on
 *       every {@link AlertDialog} shown by this Activity.</li>
 *   <li>{@link View#IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS} and
 *       {@code setSaveFromParentEnabled(false)} on the root layout and all password/secret fields.</li>
 *   <li>Sensitive clipboard copy ({@link ClipDescription#EXTRA_IS_SENSITIVE} on API 33+) with a
 *       30-second main-looper {@link Handler} auto-clear that only clears if the primary clip
 *       still matches the copied code, accounting for Android 10+ background clipboard restrictions.</li>
 *   <li>Master-password-only unlock (no recovery codes, no plaintext export), explicit Lock button,
 *       {@code onStop()} immediate/grace-period lock, and {@link Arrays#fill} memory zeroization of
 *       the master key, master password, and all decrypted TOTP secret buffers.</li>
 * </ul>
 */
public final class TotpActivity extends Activity {

    private static final long TICK_INTERVAL_MS = 1_000L;
    private static final int REQ_SCAN_TOTP_QR = 4201;
    private static final int REQ_PICK_TOTP_QR_IMAGE = 4202;

    private static final int COLOR_DARK_INK = 0xFFE7EEFC;
    private static final int COLOR_LIGHT_INK = 0xFF172D4D;
    private static final int COLOR_DARK_MUTED = 0xFFA8B8D1;
    private static final int COLOR_LIGHT_MUTED = 0xFF61718A;
    private static final int COLOR_DARK_SURFACE = 0xFF1B293E;
    private static final int COLOR_LIGHT_SURFACE = 0xFFFFFFFF;
    private static final int COLOR_DARK_ACCENT = 0xFF9BBCFF;
    private static final int COLOR_LIGHT_ACCENT = 0xFF2264DC;
    private static final int COLOR_DARK_BASE = 0xFF101B2B;
    private static final int COLOR_LIGHT_BASE = 0xFFF3F6FB;
    private static final int COLOR_DARK_OUTLINE = 0xFF40516C;
    private static final int COLOR_LIGHT_OUTLINE = 0xFFD7E0ED;
    private static final int COLOR_DANGER = 0xFFB3261E;

    private static final class AccountCardHolder {
        final LinearLayout card;
        final TextView labelView;
        final TextView timerView;
        final TextView codeView;
        final TextView categoryView;
        final TextView hintView;
        TotpSessionState.SessionAuthenticatorItem item;
        String currentCode;

        AccountCardHolder(
                LinearLayout card,
                TextView labelView,
                TextView timerView,
                TextView codeView,
                TextView categoryView,
                TextView hintView,
                TotpSessionState.SessionAuthenticatorItem item) {
            this.card = card;
            this.labelView = labelView;
            this.timerView = timerView;
            this.codeView = codeView;
            this.categoryView = categoryView;
            this.hintView = hintView;
            this.item = item;
        }
    }

    private final List<TotpSessionState.SessionAuthenticatorItem> renderedItems = new ArrayList<>();
    private final LinkedHashMap<String, AccountCardHolder> cardHolders = new LinkedHashMap<>();
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final SecureDialogTracker dialogTracker = new SecureDialogTracker();
    private Handler mainHandler;
    private VaultSessionManager sessionManager;

    private boolean dark;
    private int ink;
    private int muted;
    private int surface;
    private int accent;
    private int outline;

    private LinearLayout root;
    private LinearLayout lockedContainer;
    private LinearLayout unlockedContainer;
    private LinearLayout accountListContainer;
    private EditText passwordInput;
    private EditText confirmPasswordInput;
    private TextView confirmPasswordLabel;
    private TextView lockStatusText;
    private Button unlockButton;
    private Button lockHeaderButton;
    private Button addHeaderButton;
    private Button timeoutHeaderButton;

    private boolean busy;
    private long sessionGeneration;

    private final Runnable totpTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (isDestroyed() || isFinishing() || sessionManager == null || !sessionManager.isUnlocked()) {
                return;
            }
            updateAccountCardTicks();
            if (mainHandler != null) {
                mainHandler.postDelayed(this, TICK_INTERVAL_MS);
            }
        }
    };

    private final VaultSessionManager.SessionListener vaultListener = new VaultSessionManager.SessionListener() {
        @Override
        public void onDocumentUpdated(VaultDocument document) {
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || sessionManager == null || !sessionManager.isUnlocked()) {
                    return;
                }
                syncAccountsFromSharedSession();
                showUnlockedUi();
            });
        }

        @Override
        public void onVaultLocked(VaultSessionManager.LockReason reason) {
            wipeRenderedAccounts();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) {
                    return;
                }
                sessionGeneration++;
                stopTicker();
                wipeRenderedAccounts();
                clearSensitiveViewsAndLockUi(lockStatusMessageFor(reason));
            });
        }
    };

    public static boolean supports(String id) {
        return true;
    }

    public static String limitation(String id) {
        return "";
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Never restore saved instance state that might hold sensitive fields.
        super.onCreate(null);
        // Set FLAG_SECURE strictly before setContentView so no frame can leak to screenshots or Recents.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        mainHandler = new Handler(Looper.getMainLooper());
        sessionManager = VaultSessionManager.forContext(this);

        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ink = dark ? COLOR_DARK_INK : COLOR_LIGHT_INK;
        muted = dark ? COLOR_DARK_MUTED : COLOR_LIGHT_MUTED;
        surface = dark ? COLOR_DARK_SURFACE : COLOR_LIGHT_SURFACE;
        accent = dark ? COLOR_DARK_ACCENT : COLOR_LIGHT_ACCENT;
        int base = dark ? COLOR_DARK_BASE : COLOR_LIGHT_BASE;
        outline = dark ? COLOR_DARK_OUTLINE : COLOR_LIGHT_OUTLINE;

        buildLayout(base);
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
        }
        root.requestApplyInsets();

        refreshVaultModeUi();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        // Intentionally omit super/state persistence so password fields are never serialized.
    }

    @Override
    protected void onStart() {
        if (sessionManager != null) {
            sessionManager.addListener(vaultListener);
        }
        super.onStart();
        if (sessionManager != null && sessionManager.isUnlocked()) {
            syncAccountsFromSharedSession();
            showUnlockedUi();
        } else {
            wipeRenderedAccounts();
            clearSensitiveViewsAndLockUi(lockStatusText != null ? lockStatusText.getText().toString() : "");
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            TotpClipboardClearScheduler.getInstance().flushDeferredClearIfDue(this);
        }
    }

    @Override
    protected void onStop() {
        boolean wasUnlocked = sessionManager != null && sessionManager.isUnlocked();
        super.onStop();
        stopTicker();
        if (sessionManager != null) {
            if (!sessionManager.isUnlocked()) {
                wipeRenderedAccounts();
                clearSensitiveViewsAndLockUi(
                        wasUnlocked
                                ? "切入后台，已立即锁定并清空密钥"
                                : (lockStatusText != null ? lockStatusText.getText().toString() : ""));
            }
            sessionManager.removeListener(vaultListener);
        }
        wipeRenderedAccounts();
    }

    @Override
    protected void onDestroy() {
        sessionGeneration++;
        dialogTracker.dismissAll();
        if (mainHandler != null) {
            mainHandler.removeCallbacks(totpTickRunnable);
        }
        if (sessionManager != null) {
            sessionManager.endExternalFlow(this);
            sessionManager.removeListener(vaultListener);
        }
        wipeRenderedAccounts();
        clearCardHolders();
        clearPasswordInputs();
        workers.shutdownNow();
        super.onDestroy();
    }

    private void buildLayout(int baseColor) {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(baseColor);
        root.setPadding(dp(16), 0, dp(16), 0);
        // Disable autofill and view-hierarchy state saving on the entire Activity root.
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

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);

        Button backBtn = new Button(this);
        backBtn.setText("返回");
        backBtn.setAllCaps(false);
        ToolUi.text(backBtn, accent, 15);
        ToolUi.touch(backBtn, dp(48));
        backBtn.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        backBtn.setOnClickListener(v -> finish());
        header.addView(backBtn, new LinearLayout.LayoutParams(dp(72), dp(50)));

        TextView title = new TextView(this);
        title.setText("动态口令");
        ToolUi.text(title, ink, 20);
        title.setTypeface(null, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        timeoutHeaderButton = makeHeaderButton("超时", this::showLockTimeoutDialog);
        timeoutHeaderButton.setVisibility(View.GONE);
        header.addView(timeoutHeaderButton, headerButtonParams());

        addHeaderButton = makeHeaderButton("+ 添加", this::showAddAccountDialog);
        addHeaderButton.setVisibility(View.GONE);
        header.addView(addHeaderButton, headerButtonParams());

        lockHeaderButton = makeHeaderButton("锁定", () -> lockVault(true));
        lockHeaderButton.setVisibility(View.GONE);
        header.addView(lockHeaderButton, headerButtonParams());

        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(12), 0, dp(24));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        buildLockedContainer(content);
        buildUnlockedContainer(content);
    }

    private void buildLockedContainer(LinearLayout parent) {
        lockedContainer = new LinearLayout(this);
        lockedContainer.setOrientation(LinearLayout.VERTICAL);

        TextView intro = new TextView(this);
        intro.setText("TOTP 密钥存放在离线加密保险库（PKV1）中，仅使用主密码解锁，无恢复码且不提供明文导出。");
        ToolUi.text(intro, muted, 14);
        intro.setPadding(0, dp(4), 0, dp(12));
        lockedContainer.addView(intro);

        TextView passLabel = new TextView(this);
        passLabel.setText("主密码");
        ToolUi.text(passLabel, muted, 14);
        passLabel.setPadding(0, dp(6), 0, dp(6));
        lockedContainer.addView(passLabel);

        passwordInput = createHardenedPasswordField("输入主密码");
        lockedContainer.addView(passwordInput, new LinearLayout.LayoutParams(-1, -2));

        confirmPasswordLabel = new TextView(this);
        confirmPasswordLabel.setText("确认主密码（首次创建保险库）");
        ToolUi.text(confirmPasswordLabel, muted, 14);
        confirmPasswordLabel.setPadding(0, dp(10), 0, dp(6));
        confirmPasswordLabel.setVisibility(View.GONE);
        lockedContainer.addView(confirmPasswordLabel);

        confirmPasswordInput = createHardenedPasswordField("再次输入主密码");
        confirmPasswordInput.setVisibility(View.GONE);
        lockedContainer.addView(confirmPasswordInput, new LinearLayout.LayoutParams(-1, -2));

        unlockButton = new Button(this);
        unlockButton.setText("解锁保险库");
        unlockButton.setAllCaps(false);
        ToolUi.text(unlockButton, surface, 15);
        unlockButton.setMinHeight(dp(50));
        unlockButton.setStateListAnimator(null);
        unlockButton.setBackground(ToolUi.ripple(this, accent, dp(15), Color.TRANSPARENT, 0));
        unlockButton.setOnClickListener(v -> submitUnlockOrCreate());
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(-1, -2);
        btnParams.setMargins(0, dp(14), 0, 0);
        lockedContainer.addView(unlockButton, btnParams);

        lockStatusText = new TextView(this);
        ToolUi.text(lockStatusText, muted, 13);
        lockStatusText.setPadding(0, dp(10), 0, dp(4));
        lockedContainer.addView(lockStatusText);

        parent.addView(lockedContainer);
    }

    private void buildUnlockedContainer(LinearLayout parent) {
        unlockedContainer = new LinearLayout(this);
        unlockedContainer.setOrientation(LinearLayout.VERTICAL);
        unlockedContainer.setVisibility(View.GONE);

        TextView tip = new TextView(this);
        tip.setText("点击任意口令卡片即可敏感复制（30 秒后自动校验清理）；防截屏与后台自动锁定已开启。");
        ToolUi.text(tip, muted, 13);
        tip.setPadding(0, dp(4), 0, dp(12));
        unlockedContainer.addView(tip);

        accountListContainer = new LinearLayout(this);
        accountListContainer.setOrientation(LinearLayout.VERTICAL);
        unlockedContainer.addView(accountListContainer);

        parent.addView(unlockedContainer);
    }

    private EditText createHardenedPasswordField(String hint) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setHintTextColor(muted);
        ToolUi.text(field, ink, 16);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setMinHeight(dp(52));
        field.setPadding(dp(16), dp(12), dp(16), dp(12));
        field.setBackground(ToolUi.ripple(this, surface, dp(16), outline, dp(1)));
        applyInputHardening(field);
        return field;
    }

    private void applyInputHardening(EditText field) {
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        field.setSaveFromParentEnabled(false);
        field.setSaveEnabled(false);
    }

    private Button makeHeaderButton(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, accent, 13);
        ToolUi.touch(b, dp(48));
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), outline, dp(1)));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private LinearLayout.LayoutParams headerButtonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(48));
        params.setMargins(dp(6), 0, 0, 0);
        return params;
    }

    private void refreshVaultModeUi() {
        boolean exists = sessionManager != null && sessionManager.vaultExists();
        confirmPasswordLabel.setVisibility(exists ? View.GONE : View.VISIBLE);
        confirmPasswordInput.setVisibility(exists ? View.GONE : View.VISIBLE);
        unlockButton.setText(exists ? "解锁保险库" : "创建并解锁保险库");
    }

    private void submitUnlockOrCreate() {
        if (busy) {
            return;
        }
        final boolean creating = !sessionManager.vaultExists();
        char[] passwordChars = extractAndClearChars(passwordInput);
        char[] confirmChars = creating ? extractAndClearChars(confirmPasswordInput) : null;
        if (passwordChars.length == 0) {
            Arrays.fill(passwordChars, '\0');
            if (confirmChars != null) {
                Arrays.fill(confirmChars, '\0');
            }
            lockStatusText.setText("请输入主密码");
            return;
        }
        if (creating) {
            boolean matches = confirmChars != null && Arrays.equals(passwordChars, confirmChars);
            if (confirmChars != null) {
                Arrays.fill(confirmChars, '\0');
            }
            if (!matches) {
                Arrays.fill(passwordChars, '\0');
                lockStatusText.setText("两次输入的主密码不一致");
                return;
            }
        }

        busy = true;
        unlockButton.setEnabled(false);
        lockStatusText.setText(creating ? "正在创建加密保险库…" : "正在派生密钥并解锁…");
        final long generation = ++sessionGeneration;

        workers.execute(() -> {
            String errorMessage = null;
            boolean alreadyExists = false;
            try {
                if (creating) {
                    sessionManager.createAndUnlock(VaultDocument.createEmpty(), passwordChars);
                } else {
                    sessionManager.unlock(passwordChars);
                }
            } catch (VaultException ex) {
                if (ex.getErrorCode() == VaultException.ErrorCode.AUTHENTICATION_FAILED) {
                    errorMessage = "主密码错误或保险库已损坏";
                } else if (ex.getErrorCode() == VaultException.ErrorCode.VAULT_ALREADY_EXISTS) {
                    alreadyExists = true;
                    errorMessage = "保险库已存在，请直接输入主密码解锁";
                } else {
                    errorMessage = "解锁失败：" + ex.getMessage();
                }
            } catch (Exception ex) {
                errorMessage = "解锁失败：" + ex.getMessage();
            } finally {
                Arrays.fill(passwordChars, '\0');
            }

            final String finalError = errorMessage;
            final boolean finalAlreadyExists = alreadyExists;

            runOnUiThread(() -> {
                busy = false;
                unlockButton.setEnabled(true);
                if (isDestroyed() || isFinishing() || generation != sessionGeneration) {
                    return;
                }
                if (finalError != null || !sessionManager.isUnlocked()) {
                    if (finalAlreadyExists) {
                        refreshVaultModeUi();
                    }
                    lockStatusText.setText(finalError == null ? "解锁失败" : finalError);
                    return;
                }
                syncAccountsFromSharedSession();
                showUnlockedUi();
            });
        });
    }

    static VaultDocument unlockOrCreateVault(
            VaultStore store,
            boolean creating,
            char[] passwordChars) throws VaultException {
        if (creating) {
            return store.create(VaultDocument.createEmpty(), passwordChars);
        }
        return store.unlock(passwordChars);
    }

    static List<TotpAccount> extractTotpAccounts(VaultDocument document) {
        List<TotpAccount> result = new ArrayList<>();
        if (document == null) {
            return result;
        }
        for (VaultAuthenticatorItem item : document.listAuthenticatorItems()) {
            try {
                result.add(TotpAccount.fromAuthenticatorItem(item));
            } catch (IllegalArgumentException ignored) {
                // Skip malformed TOTP entries without blocking valid ones.
            }
        }
        return result;
    }

    private void showUnlockedUi() {
        lockedContainer.setVisibility(View.GONE);
        unlockedContainer.setVisibility(View.VISIBLE);
        lockHeaderButton.setVisibility(View.VISIBLE);
        addHeaderButton.setVisibility(View.VISIBLE);
        timeoutHeaderButton.setVisibility(View.VISIBLE);
        lockStatusText.setText("");
        renderAccountCards();
        startTicker();
    }

    private void lockVault(boolean showToast) {
        sessionGeneration++;
        stopTicker();
        wipeRenderedAccounts();
        sessionManager.lock(showToast
                ? VaultSessionManager.LockReason.MANUAL
                : VaultSessionManager.LockReason.BACKGROUND_TIMEOUT);
        clearSensitiveViewsAndLockUi(showToast ? "已手动锁定并清空内存密钥" : "已自动锁定并清空内存密钥");
        if (showToast) {
            Toast.makeText(this, "已锁定保险库", Toast.LENGTH_SHORT).show();
        }
    }

    private static String lockStatusMessageFor(VaultSessionManager.LockReason reason) {
        if (reason == VaultSessionManager.LockReason.MANUAL) {
            return "已手动锁定并清空内存密钥";
        }
        if (reason == VaultSessionManager.LockReason.BACKGROUND_IMMEDIATE) {
            return "切入后台，已立即锁定并清空密钥";
        }
        if (reason == VaultSessionManager.LockReason.BACKGROUND_TIMEOUT) {
            return "后台超时，已自动锁定并清空内存密钥";
        }
        return "已自动锁定并清空内存密钥";
    }

    private void syncAccountsFromSharedSession() {
        List<TotpSessionState.SessionAuthenticatorItem> fresh = null;
        try {
            if (sessionManager != null && sessionManager.isUnlocked()) {
                fresh = TotpSessionState.extractAuthenticatorItems(sessionManager.getDocument());
            }
        } catch (VaultException ignored) {
            fresh = null;
        }
        synchronized (renderedItems) {
            TotpSessionState.wipeAuthenticatorItems(renderedItems);
            renderedItems.clear();
            if (fresh != null) {
                renderedItems.addAll(fresh);
            }
        }
    }

    private void wipeRenderedAccounts() {
        synchronized (renderedItems) {
            TotpSessionState.wipeAuthenticatorItems(renderedItems);
            renderedItems.clear();
        }
    }

    private void clearCardHolders() {
        for (AccountCardHolder holder : cardHolders.values()) {
            holder.item = null;
            holder.currentCode = null;
        }
        cardHolders.clear();
    }

    private void clearSensitiveViewsAndLockUi(String message) {
        dialogTracker.dismissAll();
        clearCardHolders();
        if (accountListContainer != null) {
            accountListContainer.removeAllViews();
        }
        clearPasswordInputs();
        showLockedUi(message);
    }

    private void showLockedUi(String statusMessage) {
        unlockedContainer.setVisibility(View.GONE);
        lockedContainer.setVisibility(View.VISIBLE);
        lockHeaderButton.setVisibility(View.GONE);
        addHeaderButton.setVisibility(View.GONE);
        timeoutHeaderButton.setVisibility(View.GONE);
        refreshVaultModeUi();
        lockStatusText.setText(statusMessage == null ? "" : statusMessage);
    }

    private void clearPasswordInputs() {
        if (passwordInput != null && passwordInput.getText() != null) {
            passwordInput.getText().clear();
        }
        if (confirmPasswordInput != null && confirmPasswordInput.getText() != null) {
            confirmPasswordInput.getText().clear();
        }
    }

    private static char[] extractAndClearChars(EditText field) {
        if (field == null) {
            return new char[0];
        }
        Editable editable = field.getText();
        if (editable == null || editable.length() == 0) {
            return new char[0];
        }
        int len = editable.length();
        char[] chars = new char[len];
        editable.getChars(0, len, chars, 0);
        editable.clear();
        return chars;
    }

    private void startTicker() {
        if (mainHandler != null) {
            mainHandler.removeCallbacks(totpTickRunnable);
            mainHandler.postDelayed(totpTickRunnable, TICK_INTERVAL_MS);
        }
    }

    private void stopTicker() {
        if (mainHandler != null) {
            mainHandler.removeCallbacks(totpTickRunnable);
        }
    }

    static boolean hasSameEntryOrder(
            Collection<String> existingEntryIds,
            List<String> nextEntryIds) {
        if (existingEntryIds == null || nextEntryIds == null) {
            return false;
        }
        if (existingEntryIds.size() != nextEntryIds.size()) {
            return false;
        }
        int index = 0;
        for (String existingId : existingEntryIds) {
            if (!Objects.equals(existingId, nextEntryIds.get(index++))) {
                return false;
            }
        }
        return true;
    }

    static boolean shouldUpdateText(CharSequence currentText, String nextText) {
        if (nextText == null) {
            return currentText != null && currentText.length() > 0;
        }
        return currentText == null || !nextText.contentEquals(currentText);
    }

    private static String hintTextFor(TotpSessionState.SessionAuthenticatorItem item) {
        return item.isStandaloneTotp() ? "点击复制 · 长按编辑或删除" : "点击复制 · 长按编辑或移除 2FA";
    }

    private static void bindCategoryView(TextView categoryView, String category) {
        if (category == null || category.isEmpty()) {
            if (categoryView.getVisibility() != View.GONE) {
                categoryView.setVisibility(View.GONE);
            }
            if (shouldUpdateText(categoryView.getText(), "")) {
                categoryView.setText("");
            }
            return;
        }
        String text = "分类：" + category;
        if (shouldUpdateText(categoryView.getText(), text)) {
            categoryView.setText(text);
        }
        if (categoryView.getVisibility() != View.VISIBLE) {
            categoryView.setVisibility(View.VISIBLE);
        }
    }

    private void renderAccountCards() {
        if (accountListContainer == null) {
            return;
        }
        if (sessionManager == null || !sessionManager.isUnlocked()) {
            clearCardHolders();
            accountListContainer.removeAllViews();
            return;
        }
        List<TotpSessionState.SessionAuthenticatorItem> snapshot;
        synchronized (renderedItems) {
            snapshot = new ArrayList<>(renderedItems);
        }
        List<TotpSessionState.SessionAuthenticatorItem> activeItems = new ArrayList<>(snapshot.size());
        List<String> nextEntryIds = new ArrayList<>(snapshot.size());
        for (TotpSessionState.SessionAuthenticatorItem item : snapshot) {
            if (item == null || item.isWiped()) {
                continue;
            }
            activeItems.add(item);
            nextEntryIds.add(item.getEntryId());
        }
        if (activeItems.isEmpty()) {
            clearCardHolders();
            accountListContainer.removeAllViews();
            TextView empty = new TextView(this);
            empty.setText("暂无动态口令账号，点击右上角「+ 添加」录入 otpauth:// 链接或 Base32 密钥。");
            ToolUi.text(empty, muted, 14);
            empty.setPadding(dp(14), dp(18), dp(14), dp(18));
            empty.setBackground(ToolUi.fill(surface, dp(14), outline, dp(1)));
            accountListContainer.addView(empty);
            return;
        }

        boolean canReuse = !cardHolders.isEmpty()
                && accountListContainer.getChildCount() == activeItems.size()
                && hasSameEntryOrder(cardHolders.keySet(), nextEntryIds);

        if (canReuse) {
            for (TotpSessionState.SessionAuthenticatorItem item : activeItems) {
                AccountCardHolder holder = cardHolders.get(item.getEntryId());
                if (holder == null) {
                    continue;
                }
                holder.item = item;
                String label = item.getDisplayLabel();
                if (shouldUpdateText(holder.labelView.getText(), label)) {
                    holder.labelView.setText(label);
                }
                bindCategoryView(holder.categoryView, item.getCategory());
                String hint = hintTextFor(item);
                if (shouldUpdateText(holder.hintView.getText(), hint)) {
                    holder.hintView.setText(hint);
                }
            }
        } else {
            clearCardHolders();
            accountListContainer.removeAllViews();
            for (TotpSessionState.SessionAuthenticatorItem item : activeItems) {
                AccountCardHolder holder = createAccountCardHolder(item);
                cardHolders.put(item.getEntryId(), holder);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.setMargins(0, 0, 0, dp(10));
                accountListContainer.addView(holder.card, lp);
            }
        }

        updateAccountCardTicks();
    }

    private AccountCardHolder createAccountCardHolder(TotpSessionState.SessionAuthenticatorItem item) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1)));
        card.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        card.setSaveFromParentEnabled(false);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView labelView = new TextView(this);
        labelView.setText(item.getDisplayLabel());
        ToolUi.text(labelView, ink, 15);
        labelView.setTypeface(null, Typeface.BOLD);
        topRow.addView(labelView, new LinearLayout.LayoutParams(0, -2, 1));

        TextView timerView = new TextView(this);
        ToolUi.text(timerView, muted, 13);
        topRow.addView(timerView);

        card.addView(topRow);

        TextView codeView = new TextView(this);
        ToolUi.text(codeView, accent, 28);
        codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeView.setPadding(0, dp(6), 0, dp(2));
        card.addView(codeView);

        TextView categoryView = new TextView(this);
        ToolUi.text(categoryView, muted, 12);
        categoryView.setPadding(0, 0, 0, dp(2));
        bindCategoryView(categoryView, item.getCategory());
        card.addView(categoryView);

        TextView hintView = new TextView(this);
        hintView.setText(hintTextFor(item));
        ToolUi.text(hintView, muted, 12);
        card.addView(hintView);

        AccountCardHolder holder = new AccountCardHolder(
                card, labelView, timerView, codeView, categoryView, hintView, item);

        card.setOnClickListener(v -> {
            TotpSessionState.SessionAuthenticatorItem current = holder.item;
            if (current == null || current.isWiped() || sessionManager == null || !sessionManager.isUnlocked()) {
                return;
            }
            String latestCode = current.generateCode(System.currentTimeMillis() / 1000L);
            holder.currentCode = latestCode;
            copyTotpCode(latestCode);
        });
        card.setOnLongClickListener(v -> {
            TotpSessionState.SessionAuthenticatorItem current = holder.item;
            if (current == null || current.isWiped()) {
                return true;
            }
            showAccountActionsDialog(current);
            return true;
        });

        return holder;
    }

    private void updateAccountCardTicks() {
        if (sessionManager == null || !sessionManager.isUnlocked() || cardHolders.isEmpty()) {
            return;
        }
        long epochSeconds = System.currentTimeMillis() / 1000L;
        for (AccountCardHolder holder : cardHolders.values()) {
            TotpSessionState.SessionAuthenticatorItem item = holder.item;
            if (item == null || item.isWiped()) {
                continue;
            }
            String code = item.generateCode(epochSeconds);
            int remaining = cn.xianhua.pocketkit.vault.totp.TotpGenerator.remainingSeconds(
                    epochSeconds, item.getPeriodSeconds());
            holder.currentCode = code;

            String formattedCode = formatCode(code);
            if (shouldUpdateText(holder.codeView.getText(), formattedCode)) {
                holder.codeView.setText(formattedCode);
            }

            String timerText = String.format(Locale.ROOT, "%ds", remaining);
            if (shouldUpdateText(holder.timerView.getText(), timerText)) {
                holder.timerView.setText(timerText);
            }

            int timerColor = remaining <= 5 ? COLOR_DANGER : muted;
            if (holder.timerView.getCurrentTextColor() != timerColor) {
                holder.timerView.setTextColor(timerColor);
            }
        }
    }

    private static String formatCode(String code) {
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

    /**
     * Copies a TOTP code to the Android clipboard with {@link ClipDescription#EXTRA_IS_SENSITIVE}
     * on API 33+ and schedules a 30-second conditional clear on the application-scoped scheduler.
     */
    void copyTotpCode(String code) {
        if (code == null || code.isEmpty()) {
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        ClipData clip = ClipData.newPlainText("TOTP", code);
        if (TotpClipboardPolicy.shouldMarkSensitive(Build.VERSION.SDK_INT)) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);

        TotpClipboardClearScheduler.getInstance().scheduleClear(
                getApplicationContext(),
                code,
                TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS);
        Toast.makeText(this, "已复制动态口令（30 秒后自动清理）", Toast.LENGTH_SHORT).show();
    }

    /**
     * Applies {@link WindowManager.LayoutParams#FLAG_SECURE} and tracks an {@link AlertDialog}
     * via {@link SecureDialogTracker}.
     */
    private void showSecureDialog(AlertDialog dialog) {
        dialogTracker.show(dialog);
    }

    private void showSecureDialog(AlertDialog dialog, DialogInterface.OnDismissListener onDismiss) {
        dialogTracker.show(dialog, onDismiss);
    }

    private void showAddAccountDialog() {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        String[] methods = new String[] {
                "扫描二维码（离线相机 · ZXing）",
                "从相册 / 截图导入二维码图片",
                "粘贴 otpauth:// 链接或手动输入 Base32 密钥"
        };
        AlertDialog chooser = new AlertDialog.Builder(this)
                .setTitle("添加动态口令")
                .setItems(methods, (d, which) -> {
                    if (which == 0) {
                        launchTotpQrScanner();
                    } else if (which == 1) {
                        launchTotpQrImagePicker();
                    } else {
                        showManualAddAccountDialog(null);
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(chooser);
    }

    private void launchTotpQrScanner() {
        if (sessionManager == null || !sessionManager.isUnlocked()) {
            return;
        }
        Intent intent = new Intent(this, TotpQrScannerActivity.class);
        startActivityForResult(intent, REQ_SCAN_TOTP_QR);
    }

    private void launchTotpQrImagePicker() {
        if (sessionManager == null || !sessionManager.isUnlocked()) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        sessionManager.beginExternalFlow(this);
        try {
            startActivityForResult(intent, REQ_PICK_TOTP_QR_IMAGE);
        } catch (RuntimeException ex) {
            sessionManager.endExternalFlow(this);
            Toast.makeText(this, "无法打开图片选择器", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SCAN_TOTP_QR) {
            if (resultCode == RESULT_OK) {
                if (sessionManager != null && sessionManager.isUnlocked()) {
                    syncAccountsFromSharedSession();
                    renderAccountCards();
                    Toast.makeText(this, "已加密保存到保险库", Toast.LENGTH_SHORT).show();
                }
            } else if (data != null) {
                String fallback = data.getStringExtra(TotpQrScannerActivity.EXTRA_FALLBACK_ACTION);
                if (TotpQrScannerActivity.FALLBACK_IMPORT_IMAGE.equals(fallback)) {
                    launchTotpQrImagePicker();
                } else if (TotpQrScannerActivity.FALLBACK_PASTE_URI.equals(fallback)
                        || TotpQrScannerActivity.FALLBACK_MANUAL.equals(fallback)) {
                    showManualAddAccountDialog(null);
                }
            }
            return;
        }
        if (requestCode == REQ_PICK_TOTP_QR_IMAGE) {
            if (sessionManager != null) {
                sessionManager.endExternalFlow(this);
                if (sessionManager.checkTimeoutOnForeground()) {
                    wipeRenderedAccounts();
                    clearSensitiveViewsAndLockUi("后台超时，已自动锁定并清空内存密钥");
                }
            }
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                if (sessionManager == null || !sessionManager.isUnlocked()) {
                    wipeRenderedAccounts();
                    String lockMessage = "保险库已自动锁定，请重新解锁后再导入二维码图片";
                    clearSensitiveViewsAndLockUi(lockMessage);
                    Toast.makeText(this, lockMessage, Toast.LENGTH_LONG).show();
                    return;
                }
                decodeTotpQrImageUri(data.getData());
            }
        }
    }

    private void decodeTotpQrImageUri(Uri uri) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        busy = true;
        final long generation = sessionGeneration;
        workers.execute(() -> {
            String decodedText = null;
            String error = null;
            try {
                TotpQrDecoder decoder = new TotpQrDecoder();
                decodedText = decoder.decodeImageUri(getApplicationContext(), uri, new Cancel());
                if (decodedText == null || decodedText.trim().isEmpty()) {
                    error = "未在所选图片中识别到有效的二维码";
                }
            } catch (Exception ex) {
                error = "读取二维码图片失败：" + ex.getMessage();
            }
            final String finalText = decodedText;
            final String finalError = error;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing() || !sessionManager.isUnlocked() || generation != sessionGeneration) {
                    return;
                }
                if (finalError != null) {
                    Toast.makeText(this, finalError, Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    TotpSpec spec = OtpAuthUriParser.parse(finalText);
                    byte[] rawSecret = spec.getSecret();
                    String base32Secret;
                    try {
                        base32Secret = Base32Codec.encode(rawSecret, false);
                    } finally {
                        Base32Codec.wipe(rawSecret);
                    }
                    TotpConfig config = new TotpConfig(
                            base32Secret,
                            TotpConfig.Algorithm.fromTotpAlgorithm(spec.getAlgorithm()),
                            spec.getDigits(),
                            spec.getPeriodSeconds());
                    persistAddedTotp(spec.getIssuer(), spec.getAccountName(), config);
                } catch (IllegalArgumentException | VaultException ex) {
                    Toast.makeText(this, "二维码不是有效的 otpauth://totp/ 链接：" + ex.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void showManualAddAccountDialog(String prefillUri) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), dp(8));
        form.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        form.setSaveFromParentEnabled(false);

        EditText uriInput = new EditText(this);
        uriInput.setHint("粘贴 otpauth://totp/...（可选）");
        uriInput.setSingleLine(true);
        if (prefillUri != null) {
            uriInput.setText(prefillUri);
        }
        applyInputHardening(uriInput);
        form.addView(uriInput);

        EditText issuerInput = new EditText(this);
        issuerInput.setHint("服务名称（如 GitHub）");
        issuerInput.setSingleLine(true);
        applyInputHardening(issuerInput);
        form.addView(issuerInput);

        EditText accountInput = new EditText(this);
        accountInput.setHint("账号名（如 user@example.com）");
        accountInput.setSingleLine(true);
        applyInputHardening(accountInput);
        form.addView(accountInput);

        EditText categoryInput = new EditText(this);
        categoryInput.setHint("分类 / 文件夹（可选，如 工作、金融）");
        categoryInput.setSingleLine(true);
        applyInputHardening(categoryInput);
        form.addView(categoryInput);

        EditText secretInput = new EditText(this);
        secretInput.setHint("Base32 密钥");
        secretInput.setSingleLine(true);
        secretInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        applyInputHardening(secretInput);
        form.addView(secretInput);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("添加动态口令")
                .setView(form)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                String rawUri = uriInput.getText().toString().trim();
                String issuer;
                String accountName;
                TotpConfig config;
                if (!rawUri.isEmpty()) {
                    TotpSpec spec = OtpAuthUriParser.parse(rawUri);
                    byte[] rawSecret = spec.getSecret();
                    String base32Secret;
                    try {
                        base32Secret = Base32Codec.encode(rawSecret, false);
                    } finally {
                        Base32Codec.wipe(rawSecret);
                    }
                    issuer = spec.getIssuer();
                    accountName = spec.getAccountName();
                    config = new TotpConfig(
                            base32Secret,
                            TotpConfig.Algorithm.fromTotpAlgorithm(spec.getAlgorithm()),
                            spec.getDigits(),
                            spec.getPeriodSeconds());
                } else {
                    issuer = issuerInput.getText().toString().trim();
                    accountName = accountInput.getText().toString().trim();
                    String secret = secretInput.getText().toString().trim();
                    config = TotpConfig.ofDefault(secret);
                }
                String category = categoryInput.getText().toString().trim();
                uriInput.getText().clear();
                secretInput.getText().clear();
                dialog.dismiss();
                persistAddedTotp(issuer, accountName, category, config);
            } catch (IllegalArgumentException | VaultException ex) {
                secretInput.setError(ex.getMessage());
            }
        }));
        showSecureDialog(dialog, d -> {
            uriInput.getText().clear();
            secretInput.getText().clear();
        });
    }

    private void persistAddedTotp(String issuer, String accountName, TotpConfig config) {
        persistAddedTotp(issuer, accountName, "", config);
    }

    private void persistAddedTotp(String issuer, String accountName, String category, TotpConfig config) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        busy = true;
        final long generation = sessionGeneration;
        workers.execute(() -> {
            String error = null;
            try {
                sessionManager.mutate(current -> current.withAddedTotpEntry(issuer, accountName, category, config));
            } catch (Exception ex) {
                error = ex.getMessage();
            }
            final String finalError = error;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing() || !sessionManager.isUnlocked() || generation != sessionGeneration) {
                    return;
                }
                if (finalError != null) {
                    Toast.makeText(this, "保存失败：" + finalError, Toast.LENGTH_SHORT).show();
                    return;
                }
                syncAccountsFromSharedSession();
                renderAccountCards();
                Toast.makeText(this, "已加密保存到保险库", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void showAccountActionsDialog(TotpSessionState.SessionAuthenticatorItem target) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        String removeAction = target.isStandaloneTotp() ? "删除动态口令" : "移除 2FA";
        String[] actions = new String[] { "编辑动态口令", removeAction };
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(target.getDisplayLabel())
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        showEditAccountDialog(target);
                    } else {
                        showDeleteAccountDialog(target);
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void showEditAccountDialog(TotpSessionState.SessionAuthenticatorItem target) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        VaultEntry backingEntry = null;
        try {
            VaultDocument doc = sessionManager.getDocument();
            if (doc != null) {
                backingEntry = doc.findEntryById(target.getEntryId());
            }
        } catch (VaultException ignored) {
            // Fall back to SessionAuthenticatorItem fields.
        }
        TotpConfig existingTotp = target.getItem().getTotp();

        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), dp(8));
        form.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        form.setSaveFromParentEnabled(false);

        EditText issuerInput = new EditText(this);
        issuerInput.setHint("服务名称（如 GitHub）");
        issuerInput.setSingleLine(true);
        issuerInput.setText(target.getIssuer());
        applyInputHardening(issuerInput);
        form.addView(issuerInput);

        EditText accountInput = new EditText(this);
        accountInput.setHint("账号名（如 user@example.com）");
        accountInput.setSingleLine(true);
        accountInput.setText(target.getAccount());
        applyInputHardening(accountInput);
        form.addView(accountInput);

        EditText categoryInput = new EditText(this);
        categoryInput.setHint("分类 / 文件夹（可选，如 工作、金融）");
        categoryInput.setSingleLine(true);
        categoryInput.setText(target.getCategory());
        applyInputHardening(categoryInput);
        form.addView(categoryInput);

        EditText notesInput = new EditText(this);
        notesInput.setHint("备注（可选）");
        notesInput.setMinLines(2);
        notesInput.setText(backingEntry != null ? backingEntry.getNotes() : "");
        applyInputHardening(notesInput);
        form.addView(notesInput);

        EditText secretInput = new EditText(this);
        secretInput.setHint("Base32 密钥（留空保持原密钥不变）");
        secretInput.setSingleLine(true);
        secretInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        applyInputHardening(secretInput);
        form.addView(secretInput);

        TextView algoLabel = new TextView(this);
        algoLabel.setText("算法");
        ToolUi.text(algoLabel, muted, 12);
        algoLabel.setPadding(0, dp(8), 0, dp(4));
        form.addView(algoLabel);

        final TotpConfig.Algorithm[] selectedAlgo = {existingTotp.getAlgorithm()};
        LinearLayout algoRow = new LinearLayout(this);
        algoRow.setOrientation(LinearLayout.HORIZONTAL);
        Button sha1Btn = makeOptionPill("SHA1", selectedAlgo[0] == TotpConfig.Algorithm.SHA1);
        Button sha256Btn = makeOptionPill("SHA256", selectedAlgo[0] == TotpConfig.Algorithm.SHA256);
        Button sha512Btn = makeOptionPill("SHA512", selectedAlgo[0] == TotpConfig.Algorithm.SHA512);
        Runnable syncAlgo = () -> {
            styleOptionPill(sha1Btn, selectedAlgo[0] == TotpConfig.Algorithm.SHA1);
            styleOptionPill(sha256Btn, selectedAlgo[0] == TotpConfig.Algorithm.SHA256);
            styleOptionPill(sha512Btn, selectedAlgo[0] == TotpConfig.Algorithm.SHA512);
        };
        sha1Btn.setOnClickListener(v -> { selectedAlgo[0] = TotpConfig.Algorithm.SHA1; syncAlgo.run(); });
        sha256Btn.setOnClickListener(v -> { selectedAlgo[0] = TotpConfig.Algorithm.SHA256; syncAlgo.run(); });
        sha512Btn.setOnClickListener(v -> { selectedAlgo[0] = TotpConfig.Algorithm.SHA512; syncAlgo.run(); });
        algoRow.addView(sha1Btn, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams a2Lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        a2Lp.leftMargin = dp(6);
        algoRow.addView(sha256Btn, a2Lp);
        LinearLayout.LayoutParams a3Lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        a3Lp.leftMargin = dp(6);
        algoRow.addView(sha512Btn, a3Lp);
        form.addView(algoRow);

        TextView digitsLabel = new TextView(this);
        digitsLabel.setText("位数");
        ToolUi.text(digitsLabel, muted, 12);
        digitsLabel.setPadding(0, dp(8), 0, dp(4));
        form.addView(digitsLabel);

        final int[] selectedDigits = {existingTotp.getDigits()};
        LinearLayout digitsRow = new LinearLayout(this);
        digitsRow.setOrientation(LinearLayout.HORIZONTAL);
        Button d6Btn = makeOptionPill("6 位", selectedDigits[0] == 6);
        Button d8Btn = makeOptionPill("8 位", selectedDigits[0] == 8);
        Runnable syncDigits = () -> {
            styleOptionPill(d6Btn, selectedDigits[0] == 6);
            styleOptionPill(d8Btn, selectedDigits[0] == 8);
        };
        d6Btn.setOnClickListener(v -> { selectedDigits[0] = 6; syncDigits.run(); });
        d8Btn.setOnClickListener(v -> { selectedDigits[0] = 8; syncDigits.run(); });
        digitsRow.addView(d6Btn, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams d8Lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        d8Lp.leftMargin = dp(8);
        digitsRow.addView(d8Btn, d8Lp);
        form.addView(digitsRow);

        EditText periodInput = new EditText(this);
        periodInput.setHint("刷新周期（秒，1~300）");
        periodInput.setSingleLine(true);
        periodInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        periodInput.setText(String.valueOf(existingTotp.getPeriod()));
        applyInputHardening(periodInput);
        form.addView(periodInput);

        scroll.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("编辑动态口令")
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String issuer = issuerInput.getText().toString().trim();
            String accountName = accountInput.getText().toString().trim();
            if (issuer.isEmpty() && accountName.isEmpty()) {
                issuerInput.setError("请至少填写服务名称或账号名");
                return;
            }
            String category = categoryInput.getText().toString().trim();
            String notes = notesInput.getText().toString();
            String rawSecret = secretInput.getText().toString().trim();
            String effectiveSecret = rawSecret.isEmpty() ? existingTotp.getSecret() : rawSecret;
            int period;
            try {
                period = Integer.parseInt(periodInput.getText().toString().trim());
            } catch (NumberFormatException ex) {
                periodInput.setError("请输入有效整数（1~300）");
                return;
            }
            try {
                TotpConfig updatedConfig = new TotpConfig(
                        effectiveSecret, selectedAlgo[0], selectedDigits[0], period);
                secretInput.getText().clear();
                dialog.dismiss();
                persistUpdatedTotp(target.getEntryId(), issuer, accountName, category, notes, updatedConfig);
            } catch (VaultException ex) {
                secretInput.setError(ex.getMessage());
            }
        }));
        showSecureDialog(dialog, d -> secretInput.getText().clear());
    }

    private Button makeOptionPill(String label, boolean active) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setPadding(dp(8), dp(2), dp(8), dp(2));
        b.setStateListAnimator(null);
        styleOptionPill(b, active);
        return b;
    }

    private void styleOptionPill(Button b, boolean active) {
        ToolUi.text(b, active ? surface : ink, 13);
        b.setBackground(ToolUi.ripple(
                this,
                active ? accent : surface,
                dp(16),
                active ? Color.TRANSPARENT : outline,
                active ? 0 : dp(1)));
    }

    private void persistUpdatedTotp(
            String entryId,
            String issuer,
            String accountName,
            String category,
            String notes,
            TotpConfig config) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        busy = true;
        final long generation = sessionGeneration;
        workers.execute(() -> {
            String error = null;
            try {
                sessionManager.mutate(current -> current.withUpdatedTotpEntry(
                        entryId, issuer, accountName, category, notes, config, System.currentTimeMillis()));
            } catch (Exception ex) {
                error = ex.getMessage();
            }
            final String finalError = error;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing() || !sessionManager.isUnlocked() || generation != sessionGeneration) {
                    return;
                }
                if (finalError != null) {
                    Toast.makeText(this, "保存失败：" + finalError, Toast.LENGTH_SHORT).show();
                    return;
                }
                syncAccountsFromSharedSession();
                renderAccountCards();
                Toast.makeText(this, "已更新动态口令并加密保存", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void showDeleteAccountDialog(TotpSessionState.SessionAuthenticatorItem target) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        boolean standalone = target.isStandaloneTotp();
        String title = standalone ? "删除动态口令" : "移除动态口令";
        String message = standalone
                ? "确定删除「" + target.getDisplayLabel() + "」吗？删除后无法恢复。"
                : "确定移除「" + target.getDisplayLabel() + "」的动态口令吗？原密码条目将被保留。";
        String confirmLabel = standalone ? "删除" : "移除";
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(confirmLabel, (d, which) -> persistRemovedTotp(target.getEntryId(), standalone))
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void persistRemovedTotp(String entryId, boolean standalone) {
        if (sessionManager == null || !sessionManager.isUnlocked() || busy) {
            return;
        }
        busy = true;
        final long generation = sessionGeneration;
        workers.execute(() -> {
            String error = null;
            try {
                sessionManager.mutate(current -> removeTotpEntry(current, entryId, System.currentTimeMillis()));
            } catch (Exception ex) {
                error = ex.getMessage();
            }
            final String finalError = error;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing() || !sessionManager.isUnlocked() || generation != sessionGeneration) {
                    return;
                }
                if (finalError != null) {
                    Toast.makeText(this, "删除失败：" + finalError, Toast.LENGTH_SHORT).show();
                    return;
                }
                syncAccountsFromSharedSession();
                renderAccountCards();
                Toast.makeText(this, standalone ? "已删除" : "已移除动态口令", Toast.LENGTH_SHORT).show();
            });
        });
    }

    static VaultDocument removeTotpEntry(VaultDocument baseDoc, String entryId, long updatedAtEpochMs) {
        return baseDoc.withRemovedTotp(entryId, updatedAtEpochMs);
    }

    static VaultDocument markEntryDeleted(VaultDocument baseDoc, String entryId, long deletedAtEpochMs) {
        return baseDoc.withDeletedEntry(entryId, deletedAtEpochMs);
    }

    private void showLockTimeoutDialog() {
        String[] labels = {"切出立即锁定", "15 秒后锁定", "30 秒后锁定（默认）", "60 秒后锁定"};
        long[] values = {
                VaultSessionManager.GRACE_IMMEDIATE_MS,
                VaultSessionManager.GRACE_15_SECONDS_MS,
                VaultSessionManager.GRACE_30_SECONDS_MS,
                VaultSessionManager.GRACE_60_SECONDS_MS
        };
        int checked = 2;
        long current = sessionManager.getGracePeriodMs();
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) {
                checked = i;
                break;
            }
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("后台自动锁定时间")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    sessionManager.setGracePeriodMs(this, values[which]);
                    d.dismiss();
                    Toast.makeText(this, "已设置：" + labels[which], Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private int dp(float n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }
}
