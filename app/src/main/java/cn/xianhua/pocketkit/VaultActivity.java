package cn.xianhua.pocketkit;

import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;

import cn.xianhua.pocketkit.vault.Pkv1Header;
import cn.xianhua.pocketkit.vault.SensitiveClipboardHelper;
import cn.xianhua.pocketkit.vault.VaultBiometricKeyStore;
import cn.xianhua.pocketkit.vault.VaultBiometricPrompt;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultSessionGuard;
import cn.xianhua.pocketkit.vault.VaultStore;

/**
 * Pure-Activity zero-knowledge password vault screen built on PKV1 (Argon2id + AES-256-GCM).
 *
 * <p>Hardening guarantees:
 * <ul>
 *   <li>{@link WindowManager.LayoutParams#FLAG_SECURE} on Activity window and every {@link AlertDialog}.</li>
 *   <li>{@code android:excludeFromRecents="true"} in {@code AndroidManifest.xml}.</li>
 *   <li>Autofill and view-state saving disabled on all sensitive views; {@code super.onCreate(null)}.</li>
 *   <li>{@link VaultSessionGuard} locks and zeroes key buffers on background, screen-off, timeout, or destroy.</li>
 *   <li>Optional platform {@link android.hardware.biometrics.BiometricPrompt} gated at API 28+ with
 *       master-password fallback on API 26/27, cancellation, or key invalidation.</li>
 *   <li>Zero plaintext logging for master passwords, vault entries, or key material.</li>
 * </ul>
 */
public final class VaultActivity extends BaseToolActivity {

    private static final String PREFS_NAME = "vault_ui_prefs";
    private static final String PREF_INACTIVITY_TIMEOUT_MS = "inactivity_timeout_ms";

    private static final long[] TIMEOUT_OPTIONS_MS = {
            30_000L, 60_000L, 120_000L, 300_000L, 900_000L
    };
    private static final String[] TIMEOUT_LABELS = {
            "30 秒", "1 分钟", "2 分钟（默认）", "5 分钟", "15 分钟"
    };

    private VaultStore vaultStore;
    private VaultBiometricKeyStore biometricKeyStore;
    private VaultSessionGuard sessionGuard;
    private SharedPreferences uiPrefs;
    private BroadcastReceiver screenOffReceiver;
    private CancellationSignal activeBiometricCancel;
    private EditText activeMasterField;
    private EditText activeConfirmField;
    private boolean busy;
    private String statusBanner = "";

    public static boolean supports(String id) {
        return true;
    }

    public static String limitation(String id) {
        return "";
    }

    @Override
    protected void onCreate(Bundle state) {
        getIntent().putExtra("title", "密码保险库");
        super.onCreate(null);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        root.setSaveFromParentEnabled(false);

        vaultStore = VaultStore.forContext(this);
        biometricKeyStore = VaultBiometricKeyStore.forContext(this);
        uiPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        long savedTimeout = uiPrefs.getLong(
                PREF_INACTIVITY_TIMEOUT_MS, VaultSessionGuard.DEFAULT_INACTIVITY_TIMEOUT_MS);

        sessionGuard = new VaultSessionGuard(savedTimeout, true, reason -> runOnUiThread(() -> {
            if (isDestroyed() || isFinishing()) {
                return;
            }
            cancelActiveBiometric();
            clearActiveInputFields();
            statusBanner = lockReasonMessage(reason);
            render();
        }));
        screenOffReceiver = VaultSessionGuard.registerScreenOffReceiver(this, sessionGuard);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (sessionGuard != null) {
            sessionGuard.onForeground();
        }
        render();
    }

    @Override
    protected void onStop() {
        super.onStop();
        cancelActiveBiometric();
        clearActiveInputFields();
        if (sessionGuard != null) {
            sessionGuard.onBackground();
        }
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (sessionGuard != null) {
            sessionGuard.onUserInteraction();
        }
    }

    @Override
    protected void onDestroy() {
        cancelActiveBiometric();
        clearActiveInputFields();
        if (screenOffReceiver != null) {
            try {
                unregisterReceiver(screenOffReceiver);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered.
            }
            screenOffReceiver = null;
        }
        if (sessionGuard != null) {
            sessionGuard.onActivityDestroyed();
        }
        super.onDestroy();
    }

    private void render() {
        body.removeAllViews();
        activeMasterField = null;
        activeConfirmField = null;

        if (!statusBanner.isEmpty()) {
            note(statusBanner);
        }

        if (sessionGuard != null && sessionGuard.isUnlocked()) {
            renderUnlocked(sessionGuard.getDocument());
        } else if (!vaultStore.exists()) {
            renderCreateVault();
        } else {
            renderLockedVault();
        }
    }

    private void renderCreateVault() {
        note("首次使用请设置主密码。保险库采用 Argon2id + AES-256-GCM 零知识本地加密，主密码不会存储或上传。");
        if (!VaultBiometricPrompt.isApiSupported()) {
            note(VaultBiometricPrompt.apiLimitationNotice());
        }

        EditText pwdField = securePasswordField("设置主密码（至少 8 位）");
        EditText confirmField = securePasswordField("再次输入主密码");
        activeMasterField = pwdField;
        activeConfirmField = confirmField;
        body.addView(pwdField);
        body.addView(confirmField);

        Button createBtn = actionButton("创建并解锁保险库");
        createBtn.setEnabled(!busy);
        createBtn.setOnClickListener(v -> handleCreateVault(pwdField, confirmField));
        body.addView(createBtn);
    }

    private void renderLockedVault() {
        note("保险库已锁定。请输入主密码解锁。");
        if (!VaultBiometricPrompt.isApiSupported()) {
            note(VaultBiometricPrompt.apiLimitationNotice());
        }

        EditText pwdField = securePasswordField("输入主密码");
        activeMasterField = pwdField;
        body.addView(pwdField);

        Button unlockBtn = actionButton("主密码解锁");
        unlockBtn.setEnabled(!busy);
        unlockBtn.setOnClickListener(v -> handleMasterPasswordUnlock(pwdField));
        body.addView(unlockBtn);

        if (VaultBiometricPrompt.isApiSupported() && biometricKeyStore.isBiometricEnrolledForVault()) {
            Button bioBtn = secondaryButton("生物识别解锁");
            bioBtn.setEnabled(!busy);
            bioBtn.setOnClickListener(v -> handleBiometricUnlock());
            body.addView(bioBtn);
        }
    }

    private void renderUnlocked(VaultDocument doc) {
        if (doc == null) {
            sessionGuard.lock(VaultSessionGuard.LockReason.MANUAL);
            return;
        }
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
        rowParams.bottomMargin = dp(10);
        actions.setLayoutParams(rowParams);

        Button addBtn = compactButton("+ 新增条目");
        addBtn.setOnClickListener(v -> showAddEntryDialog());
        Button settingsBtn = compactButton("安全设置");
        settingsBtn.setOnClickListener(v -> showSecuritySettingsDialog());
        Button lockBtn = compactButton("立即锁定");
        lockBtn.setOnClickListener(v -> sessionGuard.lock(VaultSessionGuard.LockReason.MANUAL));

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, dp(42), 1);
        btnLp.rightMargin = dp(6);
        actions.addView(addBtn, btnLp);
        actions.addView(settingsBtn, btnLp);
        actions.addView(lockBtn, new LinearLayout.LayoutParams(0, dp(42), 1));
        body.addView(actions);

        List<VaultEntry> entries = doc.getEntries();
        note("已解锁 · 共 " + entries.size() + " 条记录 · 无操作 "
                + formatTimeout(sessionGuard.getInactivityTimeoutMs()) + " 自动锁定");

        if (entries.isEmpty()) {
            note("保险库暂无条目，点击上方「+ 新增条目」添加账号密码或安全备忘。");
            return;
        }

        for (VaultEntry entry : entries) {
            body.addView(buildEntryCard(entry));
        }
    }

    private View buildEntryCard(VaultEntry entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(ToolUi.fill(surface, dp(14), Color.argb(55, 128, 145, 175), dp(1)));
        card.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        card.setSaveFromParentEnabled(false);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = dp(10);
        card.setLayoutParams(cardLp);

        TextView titleView = new TextView(this);
        titleView.setText(entry.getTitle().isEmpty() ? "未命名条目" : entry.getTitle());
        ToolUi.text(titleView, ink, 16);
        titleView.setTypeface(null, Typeface.BOLD);
        card.addView(titleView);

        if (!entry.getUsername().isEmpty()) {
            TextView userView = new TextView(this);
            userView.setText("账号：" + entry.getUsername());
            ToolUi.text(userView, muted, 14);
            card.addView(userView);
        }

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(-1, -2);
        btnRowLp.topMargin = dp(8);
        btnRow.setLayoutParams(btnRowLp);

        if (!entry.getPassword().isEmpty()) {
            Button copyPwd = compactButton("复制密码（30秒清除）");
            copyPwd.setOnClickListener(v -> {
                sessionGuard.onUserInteraction();
                if (SensitiveClipboardHelper.copySensitive(this, "保险库密码", entry.getPassword())) {
                    toast("已复制密码（30 秒后自动清除）");
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1);
            lp.rightMargin = dp(6);
            btnRow.addView(copyPwd, lp);
        }

        if (!entry.getUsername().isEmpty()) {
            Button copyUser = compactButton("复制账号");
            copyUser.setOnClickListener(v -> {
                sessionGuard.onUserInteraction();
                if (SensitiveClipboardHelper.copySensitive(this, "保险库账号", entry.getUsername())) {
                    toast("已复制账号（30 秒后自动清除）");
                }
            });
            btnRow.addView(copyUser, new LinearLayout.LayoutParams(0, dp(38), 1));
        }

        if (btnRow.getChildCount() > 0) {
            card.addView(btnRow);
        }
        return card;
    }

    private void handleCreateVault(EditText pwdField, EditText confirmField) {
        if (busy) {
            return;
        }
        char[] pwd = VaultSessionGuard.extractAndClear(pwdField.getText());
        char[] confirm = VaultSessionGuard.extractAndClear(confirmField.getText());
        if (pwd.length < 8) {
            VaultSessionGuard.wipeChars(pwd);
            VaultSessionGuard.wipeChars(confirm);
            toast("主密码长度至少 8 位");
            return;
        }
        if (!Arrays.equals(pwd, confirm)) {
            VaultSessionGuard.wipeChars(pwd);
            VaultSessionGuard.wipeChars(confirm);
            toast("两次输入的主密码不一致");
            return;
        }
        VaultSessionGuard.wipeChars(confirm);

        busy = true;
        statusBanner = "正在派生加密密钥…";
        render();
        workers.execute(() -> {
            VaultStore.UnlockedVault created = null;
            String errorMsg = null;
            try {
                created = vaultStore.createWithKey(VaultDocument.createEmpty(), pwd);
            } catch (VaultException ex) {
                errorMsg = "创建保险库失败，请重试。";
            } finally {
                VaultSessionGuard.wipeChars(pwd);
            }
            final VaultStore.UnlockedVault finalCreated = created;
            final String finalError = errorMsg;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing()) {
                    if (finalCreated != null) {
                        finalCreated.wipeKey();
                    }
                    return;
                }
                if (finalCreated != null) {
                    try {
                        biometricKeyStore.clearEnrollment();
                        sessionGuard.unlock(finalCreated.masterKey, finalCreated.document);
                        statusBanner = "";
                    } finally {
                        finalCreated.wipeKey();
                    }
                } else {
                    statusBanner = finalError;
                }
                render();
            });
        });
    }

    private void handleMasterPasswordUnlock(EditText pwdField) {
        if (busy) {
            return;
        }
        char[] pwd = VaultSessionGuard.extractAndClear(pwdField.getText());
        if (pwd.length == 0) {
            VaultSessionGuard.wipeChars(pwd);
            toast("请输入主密码");
            return;
        }
        busy = true;
        statusBanner = "正在验证主密码…";
        render();
        workers.execute(() -> {
            VaultStore.UnlockedVault unlocked = null;
            String errorMsg = null;
            try {
                unlocked = vaultStore.unlockWithKey(pwd);
            } catch (VaultException ex) {
                errorMsg = ex.getErrorCode() == VaultException.ErrorCode.AUTHENTICATION_FAILED
                        ? "主密码错误或保险库数据校验失败。"
                        : "无法打开保险库，请重试。";
            } finally {
                VaultSessionGuard.wipeChars(pwd);
            }
            final VaultStore.UnlockedVault finalUnlocked = unlocked;
            final String finalError = errorMsg;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing()) {
                    if (finalUnlocked != null) {
                        finalUnlocked.wipeKey();
                    }
                    return;
                }
                if (finalUnlocked != null) {
                    try {
                        sessionGuard.unlock(finalUnlocked.masterKey, finalUnlocked.document);
                        statusBanner = "";
                    } finally {
                        finalUnlocked.wipeKey();
                    }
                } else {
                    statusBanner = finalError;
                }
                render();
            });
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
                statusBanner = prepared.status == VaultBiometricKeyStore.PrepareStatus.KEY_INVALIDATED
                        ? "检测到生物识别信息变更，已停用生物识别解锁，请使用主密码。"
                        : "生物识别密钥已失效，请使用主密码解锁。";
                render();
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
                            statusBanner = userMessage;
                            render();
                        }
                    });
        } catch (VaultException ex) {
            statusBanner = "无法读取保险库头部，请使用主密码解锁。";
            render();
        } finally {
            VaultKeyDerivation.wipe(salt);
        }
    }

    private void completeBiometricUnwrap(Cipher authenticatedCipher, VaultBiometricKeyStore.PrepareResult prepared) {
        busy = true;
        statusBanner = "正在解封保险库…";
        render();
        workers.execute(() -> {
            byte[] unwrappedKey = null;
            VaultDocument doc = null;
            String errorMsg = null;
            try {
                unwrappedKey = biometricKeyStore.finishUnwrap(authenticatedCipher, prepared);
                doc = vaultStore.unlockWithMasterKey(unwrappedKey);
            } catch (VaultException ex) {
                errorMsg = "生物识别解封失败，请使用主密码解锁。";
            }
            final byte[] finalKey = unwrappedKey;
            final VaultDocument finalDoc = doc;
            final String finalError = errorMsg;
            runOnUiThread(() -> {
                busy = false;
                try {
                    if (isDestroyed() || isFinishing()) {
                        return;
                    }
                    if (finalDoc != null && finalKey != null) {
                        sessionGuard.unlock(finalKey, finalDoc);
                        statusBanner = "";
                    } else {
                        statusBanner = finalError;
                    }
                    render();
                } finally {
                    VaultSessionGuard.wipeBytes(finalKey);
                }
            });
        });
    }

    private void showAddEntryDialog() {
        if (!sessionGuard.isUnlocked()) {
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(10), dp(20), dp(6));
        form.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        form.setSaveFromParentEnabled(false);

        EditText titleField = secureTextField("标题（如 GitHub）");
        EditText userField = secureTextField("用户名 / 邮箱");
        EditText pwdField = securePasswordField("密码");
        form.addView(titleField);
        form.addView(userField);
        form.addView(pwdField);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("新增密码条目")
                .setView(form)
                .setPositiveButton("保存", (d, w) -> {
                    String title = titleField.getText() == null ? "" : titleField.getText().toString().trim();
                    String user = userField.getText() == null ? "" : userField.getText().toString().trim();
                    char[] pwdChars = VaultSessionGuard.extractAndClear(pwdField.getText());
                    try {
                        if (title.isEmpty()) {
                            toast("请填写标题");
                            return;
                        }
                        VaultEntry entry = VaultEntry.newCredential(title)
                                .username(user)
                                .password(new String(pwdChars))
                                .build();
                        saveAddedEntry(entry);
                    } finally {
                        VaultSessionGuard.wipeChars(pwdChars);
                    }
                })
                .setNegativeButton("取消", (d, w) -> {
                    if (pwdField.getText() != null) {
                        pwdField.getText().clear();
                    }
                })
                .create();
        showSecureDialog(dialog);
    }

    private void saveAddedEntry(VaultEntry entry) {
        if (!sessionGuard.isUnlocked()) {
            return;
        }
        VaultDocument current = sessionGuard.getDocument();
        byte[] keyCopy;
        try {
            keyCopy = sessionGuard.copyMasterKey();
        } catch (IllegalStateException ex) {
            render();
            return;
        }
        busy = true;
        workers.execute(() -> {
            VaultDocument saved = null;
            try {
                saved = vaultStore.saveWithMasterKey(current.withAddedEntry(entry), keyCopy);
            } catch (VaultException ignored) {
                // Generic user message shown below.
            } finally {
                VaultSessionGuard.wipeBytes(keyCopy);
            }
            final VaultDocument finalSaved = saved;
            runOnUiThread(() -> {
                busy = false;
                if (isDestroyed() || isFinishing()) {
                    return;
                }
                if (finalSaved != null && sessionGuard.isUnlocked()) {
                    sessionGuard.updateDocument(finalSaved);
                    toast("已加密保存");
                } else {
                    toast("保存失败，请重试");
                }
                render();
            });
        });
    }

    private void showSecuritySettingsDialog() {
        if (!sessionGuard.isUnlocked()) {
            return;
        }
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(12), dp(20), dp(8));
        panel.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        panel.setSaveFromParentEnabled(false);

        if (VaultBiometricPrompt.isApiSupported()) {
            CheckBox bioToggle = new CheckBox(this);
            bioToggle.setText("启用生物识别解锁（AndroidKeyStore 绑定）");
            bioToggle.setChecked(biometricKeyStore.isBiometricEnrolledForVault());
            bioToggle.setSaveEnabled(false);
            bioToggle.setOnCheckedChangeListener((btn, checked) -> {
                if (checked) {
                    enableBiometricUnlock(bioToggle);
                } else {
                    biometricKeyStore.clearEnrollment();
                    toast("已关闭生物识别解锁");
                }
            });
            panel.addView(bioToggle);
        } else {
            TextView notice = new TextView(this);
            notice.setText(VaultBiometricPrompt.apiLimitationNotice());
            ToolUi.text(notice, muted, 14);
            panel.addView(notice);
        }

        TextView timeoutTitle = new TextView(this);
        timeoutTitle.setText("无操作自动锁定时间：");
        ToolUi.text(timeoutTitle, ink, 14);
        timeoutTitle.setPadding(0, dp(12), 0, dp(6));
        panel.addView(timeoutTitle);

        Button timeoutBtn = compactButton("当前：" + formatTimeout(sessionGuard.getInactivityTimeoutMs()) + "（点击切换）");
        timeoutBtn.setOnClickListener(v -> showTimeoutPickerDialog(timeoutBtn));
        panel.addView(timeoutBtn);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("保险库安全设置")
                .setView(panel)
                .setPositiveButton("完成", null)
                .create();
        showSecureDialog(dialog);
    }

    private void showTimeoutPickerDialog(Button summaryButton) {
        int currentIdx = 2;
        long currentMs = sessionGuard.getInactivityTimeoutMs();
        for (int i = 0; i < TIMEOUT_OPTIONS_MS.length; i++) {
            if (TIMEOUT_OPTIONS_MS[i] == currentMs) {
                currentIdx = i;
                break;
            }
        }
        AlertDialog picker = new AlertDialog.Builder(this)
                .setTitle("无操作自动锁定")
                .setSingleChoiceItems(TIMEOUT_LABELS, currentIdx, (d, which) -> {
                    long chosen = TIMEOUT_OPTIONS_MS[which];
                    sessionGuard.setInactivityTimeoutMs(chosen);
                    uiPrefs.edit().putLong(PREF_INACTIVITY_TIMEOUT_MS, chosen).apply();
                    summaryButton.setText("当前：" + formatTimeout(chosen) + "（点击切换）");
                    d.dismiss();
                    render();
                })
                .setNegativeButton("取消", null)
                .create();
        showSecureDialog(picker);
    }

    private void enableBiometricUnlock(CheckBox toggleView) {
        if (!sessionGuard.isUnlocked() || !VaultBiometricPrompt.isApiSupported()) {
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
                                keyCopy = sessionGuard.copyMasterKey();
                                salt = vaultStore.inspectLocalHeader().getSalt();
                                biometricKeyStore.finishWrap(authenticatedCipher, keyCopy, salt);
                                toast("已启用生物识别解锁");
                            } catch (Exception ex) {
                                toggleView.setChecked(false);
                                toast("启用生物识别失败，请稍后重试");
                            } finally {
                                VaultSessionGuard.wipeBytes(keyCopy);
                                VaultKeyDerivation.wipe(salt);
                            }
                        }

                        @Override
                        public void onFallbackToPassword(
                                VaultBiometricPrompt.FallbackReason reason, String userMessage) {
                            activeBiometricCancel = null;
                            biometricKeyStore.clearEnrollment();
                            toggleView.setChecked(false);
                            toast(userMessage);
                        }
                    });
        } catch (VaultException ex) {
            toggleView.setChecked(false);
            toast("无法初始化生物识别密钥");
        }
    }

    /**
     * Applies {@link WindowManager.LayoutParams#FLAG_SECURE} to every dialog window before
     * or immediately upon showing so screenshots and recents thumbnails stay blank.
     */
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

    private EditText securePasswordField(String hint) {
        EditText field = secureTextField(hint);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return field;
    }

    private EditText secureTextField(String hint) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setSingleLine(true);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        ToolUi.text(field, ink, 15);
        field.setHintTextColor(muted);
        field.setPadding(dp(12), dp(10), dp(12), dp(10));
        field.setBackground(ToolUi.fill(surface, dp(12), Color.argb(60, 128, 145, 175), dp(1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        field.setLayoutParams(lp);
        return field;
    }

    private Button actionButton(String label) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        ToolUi.text(btn, Color.WHITE, 15);
        ToolUi.touch(btn, dp(48));
        btn.setBackground(ToolUi.ripple(this, accent, dp(12), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(48));
        lp.bottomMargin = dp(10);
        btn.setLayoutParams(lp);
        return btn;
    }

    private Button secondaryButton(String label) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        ToolUi.text(btn, accent, 15);
        ToolUi.touch(btn, dp(48));
        btn.setBackground(ToolUi.ripple(this, surface, dp(12), accent, dp(1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(48));
        lp.bottomMargin = dp(10);
        btn.setLayoutParams(lp);
        return btn;
    }

    private Button compactButton(String label) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        ToolUi.text(btn, accent, 13);
        btn.setBackground(ToolUi.ripple(this, surface, dp(10), Color.argb(70, 128, 145, 175), dp(1)));
        return btn;
    }

    private void cancelActiveBiometric() {
        if (activeBiometricCancel != null) {
            try {
                activeBiometricCancel.cancel();
            } catch (Exception ignored) {
                // Ignore cancellation race.
            }
            activeBiometricCancel = null;
        }
    }

    private void clearActiveInputFields() {
        if (activeMasterField != null && activeMasterField.getText() != null) {
            activeMasterField.getText().clear();
        }
        if (activeConfirmField != null && activeConfirmField.getText() != null) {
            activeConfirmField.getText().clear();
        }
    }

    private static String lockReasonMessage(VaultSessionGuard.LockReason reason) {
        if (reason == null) {
            return "保险库已锁定。";
        }
        switch (reason) {
            case BACKGROUND:
                return "应用切到后台，保险库已自动锁定并清空内存密钥。";
            case SCREEN_OFF:
                return "屏幕已关闭，保险库已自动锁定并清空内存密钥。";
            case INACTIVITY_TIMEOUT:
                return "无操作超时，保险库已自动锁定并清空内存密钥。";
            case MANUAL:
                return "保险库已手动锁定。";
            case ACTIVITY_DESTROYED:
            default:
                return "保险库已锁定。";
        }
    }

    private static String formatTimeout(long ms) {
        long seconds = ms / 1000L;
        if (seconds < 60L) {
            return seconds + " 秒";
        }
        return (seconds / 60L) + " 分钟";
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
