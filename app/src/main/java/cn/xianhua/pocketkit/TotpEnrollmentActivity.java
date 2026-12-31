package cn.xianhua.pocketkit;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.Collections;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.vault.TotpAlgorithm;
import cn.xianhua.pocketkit.vault.TotpEnrollmentData;
import cn.xianhua.pocketkit.vault.TotpParseException;
import cn.xianhua.pocketkit.vault.TotpQrDecoder;
import cn.xianhua.pocketkit.vault.TotpUriParser;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultStore;

/**
 * Vault TOTP account enrollment Activity presenting all four offline enrollment paths:
 * <ol>
 *   <li>Live camera QR scan ({@link TotpQrScannerActivity} with runtime CAMERA permission rationale)</li>
 *   <li>Static gallery/screenshot QR image import (Android SAF + ZXing offline decoder)</li>
 *   <li>{@code otpauth://totp/} URI paste</li>
 *   <li>Manual Base32 secret entry</li>
 * </ol>
 *
 * <p>Protected with {@link WindowManager.LayoutParams#FLAG_SECURE}. Never invokes ML Kit and
 * never logs or copies plaintext TOTP secrets to the shared output box.
 */
public final class TotpEnrollmentActivity extends BaseToolActivity {

    public static final String EXTRA_SAVED_ENTRY_ID = "saved_totp_entry_id";
    public static final String EXTRA_SAVED_ENTRY_TITLE = "saved_totp_entry_title";

    private static final int REQUEST_CAMERA_PERMISSION = 4201;
    private static final int REQUEST_SCAN_QR = 4202;
    private static final int REQUEST_PICK_QR_IMAGE = 4203;

    private final TotpQrDecoder qrDecoder = new TotpQrDecoder();

    private TextView statusView;
    private LinearLayout cameraFallbackCard;
    private TextView cameraFallbackText;
    private EditText uriInput;
    private EditText issuerInput;
    private EditText accountInput;
    private EditText secretInput;
    private Spinner algorithmSpinner;
    private Spinner digitsSpinner;
    private EditText periodInput;
    private EditText masterPasswordInput;
    private boolean secretVisible = false;
    private Cancel activeImageCancel;

    @Override
    protected void onCreate(Bundle state) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (getIntent().getStringExtra("title") == null) {
            getIntent().putExtra("title", "添加两步验证（TOTP）");
        }
        super.onCreate(state);
        buildUi();
    }

    private void buildUi() {
        note("所有 TOTP 密钥均使用开源 ZXing 在本机完全离线解析，并加密存储在同一个主密码保险库中，不联网、不调用闭源 SDK。");

        statusView = note("请选择下方任一方式导入两步验证账号。");
        statusView.setTextColor(ink);

        // Camera fallback banner (shown smoothly on permission denial or missing camera hardware)
        cameraFallbackCard = new LinearLayout(this);
        cameraFallbackCard.setOrientation(LinearLayout.VERTICAL);
        cameraFallbackCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        cameraFallbackCard.setBackground(ToolUi.fill(surface, dp(14), accent, dp(1)));
        cameraFallbackCard.setVisibility(View.GONE);

        cameraFallbackText = new TextView(this);
        ToolUi.text(cameraFallbackText, ink, 14);
        cameraFallbackCard.addView(cameraFallbackText, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout fallbackActions = new LinearLayout(this);
        fallbackActions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams faLp = new LinearLayout.LayoutParams(-1, -2);
        faLp.topMargin = dp(8);

        Button retryBtn = createInlineButton("重试扫码", accent, surface);
        retryBtn.setOnClickListener(v -> onScanQrTapped());
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(42), 1);
        b1.rightMargin = dp(6);
        fallbackActions.addView(retryBtn, b1);

        Button fallbackImgBtn = createInlineButton("导入图片", surface, accent);
        fallbackImgBtn.setOnClickListener(v -> launchImagePicker());
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, dp(42), 1);
        b2.rightMargin = dp(6);
        fallbackActions.addView(fallbackImgBtn, b2);

        Button fallbackManualBtn = createInlineButton("手动填写", surface, accent);
        fallbackManualBtn.setOnClickListener(v -> focusManualEntry());
        fallbackActions.addView(fallbackManualBtn, new LinearLayout.LayoutParams(0, dp(42), 1));

        cameraFallbackCard.addView(fallbackActions, faLp);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.setMargins(0, dp(6), 0, dp(8));
        body.addView(cameraFallbackCard, cardLp);

        // Path 1 & Path 2: Live Camera Scan + Static Image Import
        note("── 方式一 / 二：离线扫码或导入二维码图片 ──");
        button("扫描二维码（离线相机）", this::onScanQrTapped);
        button("导入二维码图片（相册/截图）", this::launchImagePicker);

        // Path 3: Paste otpauth:// URI
        note("── 方式三：粘贴 otpauth:// 链接 ──");
        uriInput = field("otpauth://totp/ 链接", "otpauth://totp/Issuer:account?secret=...");
        uriInput.setSingleLine(true);
        button("解析 otpauth:// 链接", () -> parseUriAndPopulate(uriInput.getText().toString()));
        button("从剪贴板粘贴并解析", this::pasteUriFromClipboard);

        // Path 4: Review & Manual Base32 Entry
        note("── 方式四：核对信息或手动输入 Base32 密钥 ──");
        issuerInput = field("服务商（Issuer，可选）", "例如 GitHub、Google");
        issuerInput.setSingleLine(true);

        accountInput = field("账号名称（Label）", "例如 user@example.com");
        accountInput.setSingleLine(true);

        secretInput = field("Base32 密钥（Secret）", "例如 JBSWY3DPEHPK3PXP");
        secretInput.setSingleLine(true);
        secretInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        Button toggleSecretBtn = button("显示 / 隐藏密钥", () -> {
            secretVisible = !secretVisible;
            int sel = secretInput.getSelectionEnd();
            secretInput.setInputType(secretVisible
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                    : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            if (sel >= 0) {
                secretInput.setSelection(Math.min(sel, secretInput.length()));
            }
        });
        toggleSecretBtn.setBackground(ToolUi.ripple(this, surface, dp(14), accent, dp(1)));
        ToolUi.text(toggleSecretBtn, accent, 14);

        algorithmSpinner = select("算法（Algorithm）", "SHA1", "SHA256", "SHA512");
        digitsSpinner = select("验证码位数（Digits）", "6", "8");
        periodInput = field("刷新周期（秒，默认 30）", "30");
        periodInput.setSingleLine(true);
        periodInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        periodInput.setText("30");

        // Save into PKV1 encrypted vault
        note("── 保存到主密码加密保险库 ──");
        masterPasswordInput = field("保险库主密码", "输入主密码以加密保存（首次使用将自动创建保险库）");
        masterPasswordInput.setSingleLine(true);
        masterPasswordInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        button("保存到加密保险库", this::saveToVault);
    }

    private void onScanQrTapped() {
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            showCameraFallback("当前设备未检测到可用摄像头，已为您保留图片导入、粘贴 otpauth:// 链接和手动输入方式。");
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            hideCameraFallback();
            launchQrScanner();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("离线扫码相机权限说明")
                .setMessage("扫描 TOTP 二维码需要临时使用相机。所有画面均在本机内存中离线解码，绝不会保存照片或上传任何数据。")
                .setPositiveButton("授权并扫码", (d, w) ->
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA_PERMISSION))
                .setNegativeButton("改用其他方式", (d, w) ->
                        showCameraFallback("未授予相机权限。您可以随时点击重试，或直接导入二维码图片、粘贴链接、手动输入密钥。"))
                .show();
    }

    private void launchQrScanner() {
        Intent intent = new Intent(this, TotpQrScannerActivity.class);
        startActivityForResult(intent, REQUEST_SCAN_QR);
    }

    private void launchImagePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        // Read-only access; never writes back to the picked screenshot or gallery file.
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_PICK_QR_IMAGE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                hideCameraFallback();
                launchQrScanner();
            } else {
                showCameraFallback("相机权限已被拒绝。您可以点击「重试扫码」，或使用下方「导入图片」、粘贴 otpauth:// 链接或手动输入 Base32 密钥。");
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_SCAN_QR) {
            if (resultCode == RESULT_OK && data != null) {
                hideCameraFallback();
                try {
                    TotpEnrollmentData parsed = TotpUriParser.parseManualEntry(
                            data.getStringExtra(TotpQrScannerActivity.EXTRA_ISSUER),
                            data.getStringExtra(TotpQrScannerActivity.EXTRA_ACCOUNT),
                            data.getStringExtra(TotpQrScannerActivity.EXTRA_SECRET),
                            data.getStringExtra(TotpQrScannerActivity.EXTRA_ALGORITHM),
                            String.valueOf(data.getIntExtra(TotpQrScannerActivity.EXTRA_DIGITS, TotpEnrollmentData.DEFAULT_DIGITS)),
                            String.valueOf(data.getIntExtra(TotpQrScannerActivity.EXTRA_PERIOD, TotpEnrollmentData.DEFAULT_PERIOD)));
                    populateForm(parsed, "已离线扫码识别，请核对信息并输入主密码保存。");
                } catch (TotpParseException ex) {
                    clearSecretField();
                    setStatus("扫码结果无效：" + ex.getMessage());
                }
            } else if (data != null) {
                String fallback = data.getStringExtra(TotpQrScannerActivity.EXTRA_FALLBACK_ACTION);
                if (TotpQrScannerActivity.FALLBACK_IMPORT_IMAGE.equals(fallback)) {
                    launchImagePicker();
                } else if (TotpQrScannerActivity.FALLBACK_PASTE_URI.equals(fallback)) {
                    uriInput.requestFocus();
                    setStatus("请粘贴 otpauth://totp/ 链接后点击解析。");
                } else if (TotpQrScannerActivity.FALLBACK_MANUAL.equals(fallback)) {
                    focusManualEntry();
                }
            }
            return;
        }

        if (requestCode == REQUEST_PICK_QR_IMAGE && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) {
                decodePickedQrImage(uri);
            }
        }
    }

    private void decodePickedQrImage(Uri uri) {
        if (activeImageCancel != null) {
            activeImageCancel.cancel();
        }
        final Cancel cancel = new Cancel();
        activeImageCancel = cancel;
        setStatus("正在离线解码二维码图片…");
        workers.execute(() -> {
            try {
                String decoded = qrDecoder.decodeImageUri(this, uri, cancel);
                if (decoded == null || decoded.trim().isEmpty()) {
                    runOnUiThread(() -> setStatus("未在图片中识别到二维码，请换一张更清晰的截图，或改用粘贴链接/手动输入。"));
                    return;
                }
                TotpEnrollmentData parsed = TotpUriParser.parseOtpAuthUri(decoded);
                runOnUiThread(() -> populateForm(parsed, "已离线解析图片中的 TOTP 二维码，请核对信息并输入主密码保存。"));
            } catch (Cancel.Stop ignored) {
                runOnUiThread(() -> setStatus("已取消图片解码。"));
            } catch (TotpParseException ex) {
                runOnUiThread(() -> {
                    clearSecretField();
                    setStatus("图片二维码无效：" + ex.getMessage());
                });
            } catch (Exception ex) {
                runOnUiThread(() -> setStatus("读取或解码图片失败：" + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage())));
            }
        });
    }

    private void pasteUriFromClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) {
            setStatus("剪贴板为空，请先复制 otpauth://totp/ 链接。");
            return;
        }
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            setStatus("剪贴板中没有文本内容。");
            return;
        }
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        String raw = text == null ? "" : text.toString();
        uriInput.setText(raw);
        parseUriAndPopulate(raw);
    }

    private void parseUriAndPopulate(String rawUri) {
        try {
            TotpEnrollmentData parsed = TotpUriParser.parseOtpAuthUri(rawUri);
            populateForm(parsed, "已解析 otpauth://totp/ 链接，请核对信息并输入主密码保存。");
        } catch (TotpParseException ex) {
            clearSecretField();
            setStatus("链接无效：" + ex.getMessage());
        }
    }

    private void populateForm(TotpEnrollmentData data, String statusMessage) {
        issuerInput.setText(data.getIssuer());
        accountInput.setText(data.getAccountLabel());
        secretInput.setText(data.getSecret());
        selectAlgorithm(data.getAlgorithm());
        digitsSpinner.setSelection(data.getDigits() == 8 ? 1 : 0);
        periodInput.setText(String.valueOf(data.getPeriod()));
        setStatus(statusMessage);
    }

    private void selectAlgorithm(TotpAlgorithm algorithm) {
        if (algorithm == TotpAlgorithm.SHA256) {
            algorithmSpinner.setSelection(1);
        } else if (algorithm == TotpAlgorithm.SHA512) {
            algorithmSpinner.setSelection(2);
        } else {
            algorithmSpinner.setSelection(0);
        }
    }

    private void saveToVault() {
        final TotpEnrollmentData validated;
        try {
            validated = TotpUriParser.parseManualEntry(
                    issuerInput.getText().toString(),
                    accountInput.getText().toString(),
                    secretInput.getText().toString(),
                    String.valueOf(algorithmSpinner.getSelectedItem()),
                    String.valueOf(digitsSpinner.getSelectedItem()),
                    periodInput.getText().toString());
        } catch (TotpParseException ex) {
            setStatus("请检查表单：" + ex.getMessage());
            return;
        }

        int passLen = masterPasswordInput.length();
        if (passLen == 0) {
            setStatus("请输入保险库主密码后再保存。");
            return;
        }
        final char[] masterPassword = new char[passLen];
        masterPasswordInput.getText().getChars(0, passLen, masterPassword, 0);

        setStatus("正在加密并写入保险库…");
        workers.execute(() -> {
            try {
                VaultStore store = VaultStore.forContext(this);
                VaultEntry entry = validated.toVaultEntry();
                if (store.exists()) {
                    VaultDocument current = store.unlock(masterPassword);
                    store.save(current.withAddedEntry(entry), masterPassword);
                } else {
                    store.create(VaultDocument.of(Collections.singletonList(entry)), masterPassword);
                }
                runOnUiThread(() -> {
                    clearSensitiveInputs();
                    setStatus("已加密保存到保险库：" + entry.getTitle());
                    Intent result = new Intent();
                    result.putExtra(EXTRA_SAVED_ENTRY_ID, entry.getId());
                    result.putExtra(EXTRA_SAVED_ENTRY_TITLE, entry.getTitle());
                    setResult(RESULT_OK, result);
                });
            } catch (VaultException ex) {
                runOnUiThread(() -> {
                    if (ex.getErrorCode() == VaultException.ErrorCode.AUTHENTICATION_FAILED) {
                        setStatus("主密码不正确，未能解锁现有保险库。");
                    } else {
                        setStatus("保存失败：" + ex.getMessage());
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(masterPassword);
            }
        });
    }

    private void focusManualEntry() {
        secretInput.requestFocus();
        setStatus("请手动输入服务商、账号名称与 Base32 密钥。");
    }

    private void clearSecretField() {
        if (secretInput != null && secretInput.getText() != null) {
            secretInput.getText().clear();
        }
    }

    private void clearSensitiveInputs() {
        clearSecretField();
        if (uriInput != null && uriInput.getText() != null) {
            uriInput.getText().clear();
        }
        if (masterPasswordInput != null && masterPasswordInput.getText() != null) {
            masterPasswordInput.getText().clear();
        }
    }

    private void setStatus(String message) {
        if (statusView != null && !isFinishing() && !isDestroyed()) {
            statusView.setText(message);
        }
    }

    private void showCameraFallback(String message) {
        cameraFallbackText.setText(message);
        cameraFallbackCard.setVisibility(View.VISIBLE);
        setStatus(message);
    }

    private void hideCameraFallback() {
        cameraFallbackCard.setVisibility(View.GONE);
    }

    private Button createInlineButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, textColor, 13);
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setBackground(ToolUi.ripple(this, bgColor, dp(10), accent, dp(1)));
        return b;
    }

    @Override
    protected void onDestroy() {
        if (activeImageCancel != null) {
            activeImageCancel.cancel();
        }
        clearSensitiveInputs();
        super.onDestroy();
    }
}
