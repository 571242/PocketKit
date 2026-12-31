package cn.xianhua.pocketkit.totp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.WindowInsetsHelper;
import cn.xianhua.pocketkit.vault.Pkv1Header;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultStore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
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

    private final TotpSessionState sessionState = new TotpSessionState();
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private Handler mainHandler;
    private VaultStore vaultStore;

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
    private Runnable pendingClipboardClear;
    private String deferredClipboardClearCode;
    private long deferredClipboardClearDueElapsedMs;

    private final Runnable totpTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (isDestroyed() || isFinishing() || !sessionState.isUnlocked()) {
                return;
            }
            renderAccountCards();
            if (mainHandler != null) {
                mainHandler.postDelayed(this, TICK_INTERVAL_MS);
            }
        }
    };

    private final Runnable lockTimeoutRunnable = () -> {
        if (!isDestroyed() && sessionState.isUnlocked()) {
            lockVault(false);
        }
    };

    public static boolean supports(String id) {
        return "T01".equals(id);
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
        vaultStore = VaultStore.forContext(this);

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
        super.onStart();
        if (mainHandler != null) {
            mainHandler.removeCallbacks(lockTimeoutRunnable);
        }
        if (sessionState.checkTimeoutOnForeground(SystemClock.elapsedRealtime())) {
            showLockedUi("后台超时，已自动锁定并清空内存密钥");
        } else if (sessionState.isUnlocked()) {
            renderAccountCards();
            startTicker();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && deferredClipboardClearCode != null
                && SystemClock.elapsedRealtime() >= deferredClipboardClearDueElapsedMs) {
            String codeToCheck = deferredClipboardClearCode;
            deferredClipboardClearCode = null;
            deferredClipboardClearDueElapsedMs = 0L;
            clearClipboardIfMatches(codeToCheck, false);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopTicker();
        if (sessionState.isUnlocked()) {
            boolean lockedImmediately = sessionState.onBackgrounded(SystemClock.elapsedRealtime());
            if (lockedImmediately) {
                clearSensitiveViewsAndLockUi("切入后台，已立即锁定并清空密钥");
            } else if (mainHandler != null) {
                mainHandler.removeCallbacks(lockTimeoutRunnable);
                mainHandler.postDelayed(lockTimeoutRunnable, sessionState.getGracePeriodMs());
            }
        }
    }

    @Override
    protected void onDestroy() {
        sessionGeneration++;
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        pendingClipboardClear = null;
        deferredClipboardClearCode = null;
        deferredClipboardClearDueElapsedMs = 0L;
        sessionState.lock();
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
        ToolUi.touch(b, dp(42));
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), outline, dp(1)));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private LinearLayout.LayoutParams headerButtonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(38));
        params.setMargins(dp(6), 0, 0, 0);
        return params;
    }

    private void refreshVaultModeUi() {
        boolean exists = vaultStore.exists();
        confirmPasswordLabel.setVisibility(exists ? View.GONE : View.VISIBLE);
        confirmPasswordInput.setVisibility(exists ? View.GONE : View.VISIBLE);
        unlockButton.setText(exists ? "解锁保险库" : "创建并解锁保险库");
    }

    private void submitUnlockOrCreate() {
        if (busy) {
            return;
        }
        final boolean creating = !vaultStore.exists();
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
            byte[] derivedMasterKey = null;
            List<TotpAccount> decryptedAccounts = null;
            VaultDocument document = null;
            String errorMessage = null;
            try {
                if (creating) {
                    document = vaultStore.create(VaultDocument.createEmpty(), passwordChars);
                } else {
                    document = vaultStore.unlock(passwordChars);
                }
                Pkv1Header header = vaultStore.inspectLocalHeader();
                derivedMasterKey = VaultKeyDerivation.deriveMasterKey(passwordChars, header);
                decryptedAccounts = extractTotpAccounts(document);
            } catch (VaultException ex) {
                if (ex.getErrorCode() == VaultException.ErrorCode.AUTHENTICATION_FAILED) {
                    errorMessage = "主密码错误或保险库已损坏";
                } else {
                    errorMessage = "解锁失败：" + ex.getMessage();
                }
            } catch (Exception ex) {
                errorMessage = "解锁失败：" + ex.getMessage();
            }

            final byte[] finalMasterKey = derivedMasterKey;
            final List<TotpAccount> finalAccounts = decryptedAccounts;
            final VaultDocument finalDocument = document;
            final String finalError = errorMessage;

            runOnUiThread(() -> {
                busy = false;
                unlockButton.setEnabled(true);
                if (isDestroyed() || isFinishing() || generation != sessionGeneration) {
                    Arrays.fill(passwordChars, '\0');
                    if (finalMasterKey != null) {
                        Arrays.fill(finalMasterKey, (byte) 0);
                    }
                    TotpSessionState.wipeAccounts(finalAccounts);
                    return;
                }
                if (finalError != null || finalMasterKey == null || finalDocument == null) {
                    Arrays.fill(passwordChars, '\0');
                    if (finalMasterKey != null) {
                        Arrays.fill(finalMasterKey, (byte) 0);
                    }
                    TotpSessionState.wipeAccounts(finalAccounts);
                    lockStatusText.setText(finalError == null ? "解锁失败" : finalError);
                    return;
                }
                sessionState.unlock(finalMasterKey, passwordChars, finalDocument, finalAccounts);
                showUnlockedUi();
            });
        });
    }

    private static List<TotpAccount> extractTotpAccounts(VaultDocument document) {
        List<TotpAccount> result = new ArrayList<>();
        if (document == null) {
            return result;
        }
        for (VaultEntry entry : document.getEntries()) {
            if (TotpAccount.isTotpEntry(entry)) {
                try {
                    result.add(TotpAccount.fromVaultEntry(entry));
                } catch (IllegalArgumentException ignored) {
                    // Skip malformed TOTP entries without blocking valid ones.
                }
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
        if (mainHandler != null) {
            mainHandler.removeCallbacks(lockTimeoutRunnable);
        }
        sessionState.lock();
        clearSensitiveViewsAndLockUi(showToast ? "已手动锁定并清空内存密钥" : "已自动锁定并清空内存密钥");
        if (showToast) {
            Toast.makeText(this, "已锁定保险库", Toast.LENGTH_SHORT).show();
        }
    }

    private void clearSensitiveViewsAndLockUi(String message) {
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

    private void renderAccountCards() {
        accountListContainer.removeAllViews();
        if (!sessionState.isUnlocked()) {
            return;
        }
        List<TotpAccount> accounts = sessionState.getAccounts();
        if (accounts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无动态口令账号，点击右上角「+ 添加」录入 otpauth:// 链接或 Base32 密钥。");
            ToolUi.text(empty, muted, 14);
            empty.setPadding(dp(14), dp(18), dp(14), dp(18));
            empty.setBackground(ToolUi.fill(surface, dp(14), outline, dp(1)));
            accountListContainer.addView(empty);
            return;
        }

        long epochSeconds = System.currentTimeMillis() / 1000L;
        for (TotpAccount account : accounts) {
            if (account.isWiped()) {
                continue;
            }
            String code = account.generateCode(epochSeconds);
            int remaining = TotpGenerator.remainingSeconds(epochSeconds, account.getPeriodSeconds());

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(16), dp(14), dp(16), dp(14));
            card.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1)));
            card.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            card.setSaveFromParentEnabled(false);

            LinearLayout topRow = new LinearLayout(this);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView labelView = new TextView(this);
            labelView.setText(account.getDisplayLabel());
            ToolUi.text(labelView, ink, 15);
            labelView.setTypeface(null, Typeface.BOLD);
            topRow.addView(labelView, new LinearLayout.LayoutParams(0, -2, 1));

            TextView timerView = new TextView(this);
            timerView.setText(String.format(Locale.ROOT, "%ds", remaining));
            ToolUi.text(timerView, remaining <= 5 ? COLOR_DANGER : muted, 13);
            topRow.addView(timerView);

            card.addView(topRow);

            TextView codeView = new TextView(this);
            codeView.setText(formatCode(code));
            ToolUi.text(codeView, accent, 28);
            codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            codeView.setPadding(0, dp(6), 0, dp(2));
            card.addView(codeView);

            TextView hintView = new TextView(this);
            hintView.setText("点击复制 · 长按删除");
            ToolUi.text(hintView, muted, 12);
            card.addView(hintView);

            final String codeToCopy = code;
            card.setOnClickListener(v -> copyTotpCode(codeToCopy));
            card.setOnLongClickListener(v -> {
                showDeleteAccountDialog(account);
                return true;
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(0, 0, 0, dp(10));
            accountListContainer.addView(card, lp);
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
     * on API 33+ and schedules a 30-second conditional clear on the main-looper {@link Handler}.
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

        if (mainHandler != null && pendingClipboardClear != null) {
            mainHandler.removeCallbacks(pendingClipboardClear);
        }
        deferredClipboardClearCode = null;
        deferredClipboardClearDueElapsedMs = 0L;

        final String expectedCode = code;
        pendingClipboardClear = () -> {
            pendingClipboardClear = null;
            clearClipboardIfMatches(expectedCode, true);
        };
        if (mainHandler != null) {
            mainHandler.postDelayed(pendingClipboardClear, TotpClipboardPolicy.DEFAULT_CLEAR_DELAY_MS);
        }
        Toast.makeText(this, "已复制动态口令（30 秒后自动清理）", Toast.LENGTH_SHORT).show();
    }

    private void clearClipboardIfMatches(String expectedCode, boolean allowDeferOnBackground) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        CharSequence currentText = readPrimaryClipText(cm);
        TotpClipboardPolicy.ClearAction action =
                TotpClipboardPolicy.decideClearAction(currentText, expectedCode, Build.VERSION.SDK_INT);
        switch (action) {
            case CLEAR_PRIMARY_CLIP:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip();
                }
                break;
            case OVERWRITE_EMPTY_TEXT:
                cm.setPrimaryClip(ClipData.newPlainText("", ""));
                break;
            case SKIP_UNVERIFIABLE:
                // Android 10+ (API 29+) returns null when unfocused; never overwrite an unknown clip.
                if (allowDeferOnBackground) {
                    deferredClipboardClearCode = expectedCode;
                    deferredClipboardClearDueElapsedMs = SystemClock.elapsedRealtime();
                }
                break;
            case SKIP_MISMATCH:
            default:
                break;
        }
    }

    private static CharSequence readPrimaryClipText(ClipboardManager cm) {
        try {
            if (!cm.hasPrimaryClip()) {
                return null;
            }
            ClipData current = cm.getPrimaryClip();
            if (current == null || current.getItemCount() == 0) {
                return null;
            }
            return current.getItemAt(0).getText();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Applies {@link WindowManager.LayoutParams#FLAG_SECURE} to an {@link AlertDialog} before showing it.
     */
    private void showSecureDialog(AlertDialog dialog) {
        Window window = dialog.getWindow();
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        dialog.show();
    }

    private void showAddAccountDialog() {
        if (!sessionState.isUnlocked() || busy) {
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
                VaultEntry entry;
                if (!rawUri.isEmpty()) {
                    TotpGenerator.ParsedUri parsed = TotpGenerator.parseOtpAuthUri(rawUri);
                    entry = TotpAccount.toVaultEntry(
                            null,
                            parsed.getIssuer(),
                            parsed.getAccountName(),
                            parsed.getBase32Secret(),
                            parsed.getDigits(),
                            parsed.getPeriodSeconds(),
                            parsed.getAlgorithm());
                } else {
                    String issuer = issuerInput.getText().toString().trim();
                    String accountName = accountInput.getText().toString().trim();
                    String secret = secretInput.getText().toString().trim();
                    entry = TotpAccount.toVaultEntry(
                            null,
                            issuer,
                            accountName,
                            secret,
                            TotpGenerator.DEFAULT_DIGITS,
                            TotpGenerator.DEFAULT_PERIOD_SECONDS,
                            TotpGenerator.Algorithm.SHA1);
                }
                uriInput.getText().clear();
                secretInput.getText().clear();
                dialog.dismiss();
                persistAddedEntry(entry);
            } catch (IllegalArgumentException ex) {
                secretInput.setError(ex.getMessage());
            }
        }));
        dialog.setOnDismissListener(d -> {
            uriInput.getText().clear();
            secretInput.getText().clear();
        });
        showSecureDialog(dialog);
    }

    private void persistAddedEntry(VaultEntry newEntry) {
        if (!sessionState.isUnlocked() || busy) {
            return;
        }
        char[] passwordCopy = sessionState.copyMasterPassword();
        VaultDocument baseDoc = sessionState.getVaultDocument();
        if (passwordCopy == null || baseDoc == null) {
            return;
        }
        busy = true;
        final long generation = sessionGeneration;
        workers.execute(() -> {
            VaultDocument savedDoc = null;
            List<TotpAccount> updatedAccounts = null;
            String error = null;
            try {
                savedDoc = vaultStore.save(baseDoc.withAddedEntry(newEntry), passwordCopy);
                updatedAccounts = extractTotpAccounts(savedDoc);
            } catch (Exception ex) {
                error = ex.getMessage();
            } finally {
                Arrays.fill(passwordCopy, '\0');
            }
            final VaultDocument finalDoc = savedDoc;
            final List<TotpAccount> finalAccounts = updatedAccounts;
            final String finalError = error;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing() || !sessionState.isUnlocked() || generation != sessionGeneration) {
                    TotpSessionState.wipeAccounts(finalAccounts);
                    return;
                }
                if (finalError != null || finalDoc == null) {
                    TotpSessionState.wipeAccounts(finalAccounts);
                    Toast.makeText(this, "保存失败：" + finalError, Toast.LENGTH_SHORT).show();
                    return;
                }
                sessionState.replaceAccounts(finalDoc, finalAccounts);
                renderAccountCards();
                Toast.makeText(this, "已加密保存到保险库", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void showDeleteAccountDialog(TotpAccount target) {
        if (!sessionState.isUnlocked() || busy) {
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("删除动态口令")
                .setMessage("确定删除「" + target.getDisplayLabel() + "」吗？删除后无法恢复。")
                .setPositiveButton("删除", (d, which) -> persistDeletedEntry(target.getId()))
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(dialog);
    }

    private void persistDeletedEntry(String entryId) {
        if (!sessionState.isUnlocked() || busy) {
            return;
        }
        char[] passwordCopy = sessionState.copyMasterPassword();
        VaultDocument baseDoc = sessionState.getVaultDocument();
        if (passwordCopy == null || baseDoc == null) {
            return;
        }
        busy = true;
        final long generation = sessionGeneration;
        workers.execute(() -> {
            VaultDocument savedDoc = null;
            List<TotpAccount> updatedAccounts = null;
            String error = null;
            try {
                List<VaultEntry> remaining = new ArrayList<>();
                for (VaultEntry e : baseDoc.getEntries()) {
                    if (!entryId.equals(e.getId())) {
                        remaining.add(e);
                    }
                }
                savedDoc = vaultStore.save(baseDoc.withEntries(remaining), passwordCopy);
                updatedAccounts = extractTotpAccounts(savedDoc);
            } catch (Exception ex) {
                error = ex.getMessage();
            } finally {
                Arrays.fill(passwordCopy, '\0');
            }
            final VaultDocument finalDoc = savedDoc;
            final List<TotpAccount> finalAccounts = updatedAccounts;
            final String finalError = error;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing() || !sessionState.isUnlocked() || generation != sessionGeneration) {
                    TotpSessionState.wipeAccounts(finalAccounts);
                    return;
                }
                if (finalError != null || finalDoc == null) {
                    TotpSessionState.wipeAccounts(finalAccounts);
                    Toast.makeText(this, "删除失败：" + finalError, Toast.LENGTH_SHORT).show();
                    return;
                }
                sessionState.replaceAccounts(finalDoc, finalAccounts);
                renderAccountCards();
                Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void showLockTimeoutDialog() {
        String[] labels = {"切出立即锁定", "15 秒后锁定", "30 秒后锁定（默认）", "60 秒后锁定"};
        long[] values = {
                TotpSessionState.GRACE_IMMEDIATE_MS,
                TotpSessionState.GRACE_15_SECONDS_MS,
                TotpSessionState.GRACE_30_SECONDS_MS,
                TotpSessionState.GRACE_60_SECONDS_MS
        };
        int checked = 2;
        long current = sessionState.getGracePeriodMs();
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) {
                checked = i;
                break;
            }
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("后台自动锁定时间")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    sessionState.setGracePeriodMs(values[which]);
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
