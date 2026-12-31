package cn.xianhua.pocketkit;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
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
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import cn.xianhua.pocketkit.reader.ReaderIo;
import cn.xianhua.pocketkit.vault.CredentialFieldSuggester;
import cn.xianhua.pocketkit.vault.SecureNoteLineEditor;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultDocumentImporter;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultSession;
import cn.xianhua.pocketkit.vault.VaultStore;

/**
 * Offline zero-knowledge password vault with Secure-Note-first document staging and
 * incremental line-selected credential extraction.
 *
 * <p>Built on PocketKit's merged PKV1 core (Argon2id + AES-256-GCM, master-password-only).
 * Pure Java 17 native Android Views with {@link WindowManager.LayoutParams#FLAG_SECURE}
 * enforced on the Activity and every dialog window. Zero plaintext disk caches or Logcat output.
 */
public final class VaultActivity extends BaseToolActivity {

    public static boolean supports(String id) {
        return "K01".equals(id);
    }

    public static String limitation(String id) {
        return "K01".equals(id)
                ? "完全离线零知识加密（Argon2id + AES-256-GCM），仅主密码解锁；导入与提取均需手动确认，无明文落盘。"
                : "";
    }

    private static final int REQ_PICK_DOCUMENT = 4101;
    private static final long AUTO_LOCK_CHECK_INTERVAL_MS = 15_000L;

    private enum FilterMode { ALL, SECURE_NOTES, CREDENTIALS }

    private VaultSession session;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoLockTicker = new Runnable() {
        @Override
        public void run() {
            if (session != null && session.isUnlocked()) {
                if (session.checkAutoLock()) {
                    return;
                }
                mainHandler.postDelayed(this, AUTO_LOCK_CHECK_INTERVAL_MS);
            }
        }
    };

    private LinearLayout contentContainer;
    private TextView statusBanner;
    private AlertDialog activeDialog;

    private boolean launchingFilePicker;
    private FilterMode filterMode = FilterMode.ALL;
    private String searchQuery = "";

    // Active Secure Note viewer & line-selection transient state (in-memory only)
    private String activeNoteId;
    private final TreeSet<Integer> selectedLineIndices = new TreeSet<>();
    private VaultDocumentImporter.StagedDocument pendingStagedDocument;

    private int cardBorder;
    private int selectedLineBg;
    private int markedLineBg;
    private int badgeNoteBg;
    private int badgeCredBg;

    private final VaultSession.LockListener lockListener = () -> runOnUiThread(() -> {
        clearTransientStateAndDialogs();
        if (!isFinishing() && !isDestroyed()) {
            renderLockedScreen("保险库已锁定，内存明文缓存已清除。");
        }
    });

    @Override
    protected void onCreate(Bundle state) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (getIntent().getStringExtra("title") == null) {
            getIntent().putExtra("title", "离线密码保险库");
        }
        super.onCreate(state);

        cardBorder = Color.parseColor(dark ? "#40516C" : "#D7E0ED");
        selectedLineBg = Color.parseColor(dark ? "#264673" : "#DCEBFF");
        markedLineBg = Color.parseColor(dark ? "#1E352B" : "#E8F6EE");
        badgeNoteBg = Color.parseColor(dark ? "#3B3154" : "#EFE8FF");
        badgeCredBg = Color.parseColor(dark ? "#1F3B5C" : "#E3F0FF");

        session = new VaultSession(VaultStore.forContext(this));
        session.addLockListener(lockListener);

        statusBanner = new TextView(this);
        ToolUi.text(statusBanner, muted, 13);
        statusBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        statusBanner.setBackground(ToolUi.fill(surface, dp(12), cardBorder, dp(1)));
        statusBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(-1, -2);
        bannerLp.bottomMargin = dp(10);
        body.addView(statusBanner, bannerLp);

        contentContainer = new LinearLayout(this);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        body.addView(contentContainer, new LinearLayout.LayoutParams(-1, -2));

        renderLockedScreen(null);
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (session != null && session.isUnlocked()) {
            session.touchActivity();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!launchingFilePicker && session != null && session.isUnlocked()) {
            session.lock();
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(autoLockTicker);
        clearTransientStateAndDialogs();
        if (session != null) {
            session.removeLockListener(lockListener);
            session.lock();
        }
        super.onDestroy();
    }

    private void clearTransientStateAndDialogs() {
        pendingStagedDocument = null;
        selectedLineIndices.clear();
        activeNoteId = null;
        searchQuery = "";
        dismissActiveDialog();
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            try {
                if (activeDialog.isShowing()) {
                    activeDialog.dismiss();
                }
            } catch (RuntimeException ignored) {
                // Activity may already be tearing down.
            }
            activeDialog = null;
        }
    }

    private void showSecureDialog(AlertDialog dialog) {
        dismissActiveDialog();
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == d) {
                activeDialog = null;
            }
        });
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private void setBanner(String message) {
        if (message == null || message.trim().isEmpty()) {
            statusBanner.setVisibility(View.GONE);
            statusBanner.setText("");
        } else {
            statusBanner.setText(message);
            statusBanner.setVisibility(View.VISIBLE);
        }
    }

    // ------------------------------------------------------------------ Locked / Setup

    private void renderLockedScreen(String notice) {
        mainHandler.removeCallbacks(autoLockTicker);
        contentContainer.removeAllViews();
        setBanner(notice);

        boolean exists = session.vaultExists();
        LinearLayout card = makeCard();

        TextView heading = new TextView(this);
        heading.setText(exists ? "解锁本地加密保险库" : "初始化本地加密保险库");
        ToolUi.text(heading, ink, 18);
        heading.setTypeface(null, Typeface.BOLD);
        card.addView(heading);

        TextView desc = new TextView(this);
        desc.setText(exists
                ? "使用主密码通过 Argon2id + AES-256-GCM 解密本地 PKV1 保险库。应用切至后台或闲置将自动锁定。"
                : "仅需设置一个主密码（无恢复码复杂度）。文档将先完整加密暂存为安全笔记，再按需逐段提取为结构化凭证。");
        ToolUi.text(desc, muted, 13);
        desc.setPadding(0, dp(6), 0, dp(12));
        card.addView(desc);

        EditText passwordInput = makePasswordEditText("输入主密码");
        card.addView(passwordInput, marginLp(0, dp(4), 0, dp(8)));

        final EditText confirmInput;
        if (!exists) {
            confirmInput = makePasswordEditText("再次确认主密码");
            card.addView(confirmInput, marginLp(0, 0, 0, dp(10)));
        } else {
            confirmInput = null;
        }

        Button actionBtn = makePrimaryButton(exists ? "解锁保险库" : "创建并解锁保险库");
        actionBtn.setOnClickListener(v -> {
            char[] pwd = extractAndClearChars(passwordInput);
            char[] confirm = confirmInput == null ? null : extractAndClearChars(confirmInput);
            try {
                if (pwd.length == 0) {
                    setBanner("主密码不能为空。");
                    return;
                }
                if (!exists) {
                    if (pwd.length < 6) {
                        setBanner("为保证安全，主密码至少需要 6 个字符。");
                        return;
                    }
                    if (confirm == null || !Arrays.equals(pwd, confirm)) {
                        setBanner("两次输入的主密码不一致。");
                        return;
                    }
                }
                final char[] workerPwd = Arrays.copyOf(pwd, pwd.length);
                setBanner(exists ? "正在派生密钥并解密保险库…" : "正在创建加密保险库…");
                actionBtn.setEnabled(false);
                workers.execute(() -> {
                    try {
                        if (exists) {
                            session.unlock(workerPwd);
                        } else {
                            session.createVault(workerPwd);
                        }
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            startAutoLockTicker();
                            setBanner(exists ? "保险库已解锁。" : "加密保险库已创建并解锁。");
                            renderVaultHome();
                        });
                    } catch (VaultException ex) {
                        runOnUiThread(() -> {
                            actionBtn.setEnabled(true);
                            setBanner(ex.getErrorCode() == VaultException.ErrorCode.AUTHENTICATION_FAILED
                                    ? "主密码错误或保险库校验失败。"
                                    : "操作失败：" + ex.getMessage());
                        });
                    } finally {
                        Arrays.fill(workerPwd, '\0');
                    }
                });
            } finally {
                Arrays.fill(pwd, '\0');
                if (confirm != null) {
                    Arrays.fill(confirm, '\0');
                }
            }
        });
        card.addView(actionBtn, marginLp(0, dp(4), 0, 0));

        contentContainer.addView(card, marginLp(0, 0, 0, dp(12)));
    }

    private void startAutoLockTicker() {
        mainHandler.removeCallbacks(autoLockTicker);
        mainHandler.postDelayed(autoLockTicker, AUTO_LOCK_CHECK_INTERVAL_MS);
    }

    // ------------------------------------------------------------------ Unlocked Home

    private void renderVaultHome() {
        if (!session.isUnlocked()) {
            renderLockedScreen("保险库已锁定。");
            return;
        }
        activeNoteId = null;
        selectedLineIndices.clear();
        contentContainer.removeAllViews();

        VaultDocument doc;
        try {
            doc = session.getDocument();
        } catch (VaultException ex) {
            renderLockedScreen("保险库已锁定。");
            return;
        }

        int noteCount = 0;
        int credCount = 0;
        for (VaultEntry entry : doc.getEntries()) {
            if (entry.getType() == VaultEntry.Type.SECURE_NOTE) {
                noteCount++;
            } else {
                credCount++;
            }
        }

        // Summary + primary action bar
        LinearLayout summaryCard = makeCard();
        TextView stats = new TextView(this);
        stats.setText("已解锁 · 修订 v" + doc.getRevision() + " · 安全笔记 " + noteCount + " · 凭证 " + credCount);
        ToolUi.text(stats, ink, 15);
        stats.setTypeface(null, Typeface.BOLD);
        summaryCard.addView(stats);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setPadding(0, dp(10), 0, 0);

        Button importBtn = makePrimaryButton("导入文档为安全笔记");
        importBtn.setOnClickListener(v -> showImportSourceChooser());
        LinearLayout.LayoutParams importLp = new LinearLayout.LayoutParams(0, -2, 1.4f);
        importLp.rightMargin = dp(6);
        actionRow.addView(importBtn, importLp);

        Button addCredBtn = makeOutlineButton("新建凭证");
        addCredBtn.setOnClickListener(v -> showCredentialEditorDialog(null));
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(0, -2, 1f);
        addLp.rightMargin = dp(6);
        actionRow.addView(addCredBtn, addLp);

        Button lockBtn = makeOutlineButton("锁定");
        lockBtn.setOnClickListener(v -> session.lock());
        LinearLayout.LayoutParams lockLp = new LinearLayout.LayoutParams(-2, -2);
        actionRow.addView(lockBtn, lockLp);

        summaryCard.addView(actionRow);
        contentContainer.addView(summaryCard, marginLp(0, 0, 0, dp(10)));

        // Filter row + search
        LinearLayout filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.addView(makeFilterChip("全部 (" + doc.getEntries().size() + ")", FilterMode.ALL), chipLp());
        filterRow.addView(makeFilterChip("安全笔记 (" + noteCount + ")", FilterMode.SECURE_NOTES), chipLp());
        filterRow.addView(makeFilterChip("凭证 (" + credCount + ")", FilterMode.CREDENTIALS), chipLp());
        contentContainer.addView(filterRow, marginLp(0, 0, 0, dp(8)));

        EditText searchInput = makeEditText("搜索标题、分类或用户名…", searchQuery);
        LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s == null ? "" : s.toString();
                populateEntryList(listContainer, doc.getEntries());
            }
        });
        contentContainer.addView(searchInput, marginLp(0, 0, 0, dp(10)));
        contentContainer.addView(listContainer, new LinearLayout.LayoutParams(-1, -2));

        populateEntryList(listContainer, doc.getEntries());
    }

    private void populateEntryList(LinearLayout container, List<VaultEntry> entries) {
        container.removeAllViews();
        String needle = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);
        int shown = 0;

        for (int i = entries.size() - 1; i >= 0; i--) {
            VaultEntry entry = entries.get(i);
            if (filterMode == FilterMode.SECURE_NOTES && entry.getType() != VaultEntry.Type.SECURE_NOTE) {
                continue;
            }
            if (filterMode == FilterMode.CREDENTIALS && entry.getType() != VaultEntry.Type.CREDENTIAL) {
                continue;
            }
            if (!needle.isEmpty()) {
                boolean match = entry.getTitle().toLowerCase(Locale.ROOT).contains(needle)
                        || entry.getCategory().toLowerCase(Locale.ROOT).contains(needle)
                        || entry.getUsername().toLowerCase(Locale.ROOT).contains(needle)
                        || entry.getUrl().toLowerCase(Locale.ROOT).contains(needle);
                if (!match) {
                    continue;
                }
            }

            shown++;
            LinearLayout card = makeCard();
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView badge = new TextView(this);
            boolean isNote = entry.getType() == VaultEntry.Type.SECURE_NOTE;
            badge.setText(isNote ? "安全笔记" : "凭证");
            ToolUi.text(badge, accent, 11);
            badge.setTypeface(null, Typeface.BOLD);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            badge.setBackground(ToolUi.fill(isNote ? badgeNoteBg : badgeCredBg, dp(8), Color.TRANSPARENT, 0));
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
            badgeLp.rightMargin = dp(8);
            topRow.addView(badge, badgeLp);

            TextView titleView = new TextView(this);
            titleView.setText(entry.getTitle().isEmpty() ? "(无标题)" : entry.getTitle());
            ToolUi.text(titleView, ink, 16);
            titleView.setTypeface(null, Typeface.BOLD);
            topRow.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));

            card.addView(topRow);

            TextView sub = new TextView(this);
            if (isNote) {
                List<String> lines = SecureNoteLineEditor.splitLines(entry.getNotes());
                int marked = SecureNoteLineEditor.countMarkedLines(lines);
                String cat = entry.getCategory().isEmpty() ? "未分类" : entry.getCategory();
                sub.setText(cat + " · " + lines.size() + " 行 · 已提取 " + marked + " 行 · 点击进入逐行提取");
            } else {
                StringBuilder sb = new StringBuilder();
                if (!entry.getCategory().isEmpty()) {
                    sb.append(entry.getCategory()).append(" · ");
                }
                sb.append(entry.getUsername().isEmpty() ? "未填用户名" : entry.getUsername());
                if (!entry.getUrl().isEmpty()) {
                    sb.append(" · ").append(entry.getUrl());
                }
                sub.setText(sb.toString());
            }
            ToolUi.text(sub, muted, 13);
            sub.setPadding(0, dp(6), 0, 0);
            card.addView(sub);

            card.setOnClickListener(v -> {
                if (isNote) {
                    openSecureNoteViewer(entry.getId());
                } else {
                    showCredentialDetailDialog(entry);
                }
            });

            container.addView(card, marginLp(0, 0, 0, dp(8)));
        }

        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText(entries.isEmpty()
                    ? "保险库暂无条目。点击「导入文档为安全笔记」将本地 .txt / .md / .docx 或粘贴文本立即加密暂存。"
                    : "没有匹配的条目。");
            ToolUi.text(empty, muted, 14);
            empty.setPadding(dp(8), dp(18), dp(8), dp(18));
            container.addView(empty);
        }
    }

    // ------------------------------------------------------------------ Import & Mandatory Preview

    private void showImportSourceChooser() {
        if (!session.isUnlocked()) {
            renderLockedScreen("请先解锁保险库。");
            return;
        }
        String[] options = new String[] {
                "选择本地文件 (.txt / .md / .docx)",
                "直接粘贴文本为安全笔记"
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
            launchingFilePicker = true;
            startActivityForResult(intent, REQ_PICK_DOCUMENT);
        } catch (RuntimeException ex) {
            launchingFilePicker = false;
            setBanner("无法打开系统文件选择器。");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        launchingFilePicker = false;
        if (requestCode != REQ_PICK_DOCUMENT || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (!session.isUnlocked()) {
            renderLockedScreen("保险库已锁定，请重新解锁后再导入。");
            return;
        }
        Uri uri = data.getData();
        String displayName = resolveDisplayName(uri);
        setBanner("正在内存中解析文档（不写入临时明文文件）…");

        workers.execute(() -> {
            byte[] rawBytes = null;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    throw new IOException("无法读取所选文件。");
                }
                rawBytes = ReaderIo.readAll(in, VaultDocumentImporter.MAX_IMPORT_BYTES);
                VaultDocumentImporter.StagedDocument staged = VaultDocumentImporter.decodeFile(displayName, rawBytes);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || !session.isUnlocked()) {
                        return;
                    }
                    setBanner(null);
                    showMandatoryImportPreviewDialog(staged);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        setBanner("导入失败：" + (ex.getMessage() == null ? "不支持的文件格式" : ex.getMessage()));
                    }
                });
            } finally {
                VaultKeyDerivation.wipe(rawBytes);
            }
        });
    }

    private void showDirectPasteDialog() {
        LinearLayout layout = makeDialogContainer();

        EditText titleInput = makeEditText("安全笔记标题（选填）", "");
        layout.addView(titleInput, marginLp(0, 0, 0, dp(8)));

        EditText textInput = makeMultilineEditText("在此粘贴原始密码文档或敏感备忘…", "", 8);
        layout.addView(textInput, new LinearLayout.LayoutParams(-1, -2));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("直接粘贴文本")
                .setView(wrapScroll(layout))
                .setNegativeButton("取消", (d, w) -> textInput.setText(""))
                .setPositiveButton("下一步：预览确认", (d, w) -> {
                    String title = textInputOf(titleInput);
                    String raw = textInputOf(textInput);
                    textInput.setText("");
                    try {
                        VaultDocumentImporter.StagedDocument staged = VaultDocumentImporter.fromPastedText(title, raw);
                        showMandatoryImportPreviewDialog(staged);
                    } catch (IOException ex) {
                        setBanner(ex.getMessage());
                    }
                })
                .create();
        showSecureDialog(dialog);
    }

    /**
     * Requirement 2: Mandatory confirmation preview displaying title, category, character count,
     * and decoded text before encrypting the full document as a single Secure Note entry.
     */
    private void showMandatoryImportPreviewDialog(VaultDocumentImporter.StagedDocument staged) {
        if (!session.isUnlocked()) {
            return;
        }
        pendingStagedDocument = staged;

        LinearLayout layout = makeDialogContainer();

        TextView meta = new TextView(this);
        meta.setText("格式：" + staged.getSourceFormat()
                + " · 编码：" + staged.getDetectedCharset()
                + "\n字符数：" + staged.getCharacterCount()
                + " · 行数：" + staged.getLineCount()
                + "\n整份文档将作为单条加密安全笔记保存，不会自动拆分或静默分类。");
        ToolUi.text(meta, muted, 13);
        meta.setPadding(0, 0, 0, dp(10));
        layout.addView(meta);

        layout.addView(makeFieldLabel("安全笔记标题"));
        EditText titleField = makeEditText("输入标题", staged.getSuggestedTitle());
        layout.addView(titleField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("分类"));
        EditText categoryField = makeEditText("输入分类", VaultDocumentImporter.DEFAULT_STAGED_CATEGORY);
        layout.addView(categoryField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("解码文本预览（确认无乱码后再加密保存）"));
        TextView preview = new TextView(this);
        preview.setText(staged.getDecodedText());
        ToolUi.text(preview, ink, 13);
        preview.setTypeface(Typeface.MONOSPACE);
        preview.setPadding(dp(10), dp(10), dp(10), dp(10));
        preview.setBackground(ToolUi.fill(surface, dp(10), cardBorder, dp(1)));
        layout.addView(preview, marginLp(0, dp(4), 0, 0));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("确认加密暂存为安全笔记")
                .setView(wrapScroll(layout))
                .setNegativeButton("取消", (d, w) -> {
                    pendingStagedDocument = null;
                    setBanner("已取消导入，未写入保险库。");
                })
                .setPositiveButton("确认加密保存", (d, w) -> {
                    String title = textInputOf(titleField);
                    String category = textInputOf(categoryField);
                    VaultDocumentImporter.StagedDocument current = pendingStagedDocument;
                    pendingStagedDocument = null;
                    if (current == null || !session.isUnlocked()) {
                        return;
                    }
                    setBanner("正在加密写入保险库…");
                    workers.execute(() -> {
                        try {
                            VaultDocument saved = session.stageSecureNote(
                                    title, category, current.getDecodedText(), current.getSourceFormat());
                            VaultEntry created = saved.getEntries().get(saved.getEntries().size() - 1);
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed() || !session.isUnlocked()) {
                                    return;
                                }
                                setBanner("已加密保存为安全笔记：" + created.getTitle());
                                openSecureNoteViewer(created.getId());
                            });
                        } catch (VaultException ex) {
                            runOnUiThread(() -> setBanner("保存失败：" + ex.getMessage()));
                        }
                    });
                })
                .create();
        dialog.setOnCancelListener(d -> pendingStagedDocument = null);
        showSecureDialog(dialog);
    }

    // ------------------------------------------------------------------ Secure Note Viewer & Line Selection

    private void openSecureNoteViewer(String noteId) {
        if (!session.isUnlocked()) {
            renderLockedScreen("保险库已锁定。");
            return;
        }
        VaultEntry note;
        try {
            note = session.getDocument().findEntryById(noteId);
        } catch (VaultException ex) {
            renderLockedScreen("保险库已锁定。");
            return;
        }
        if (note == null || note.getType() != VaultEntry.Type.SECURE_NOTE) {
            renderVaultHome();
            return;
        }

        activeNoteId = noteId;
        selectedLineIndices.clear();
        renderSecureNoteViewer(note);
    }

    private void renderSecureNoteViewer(VaultEntry note) {
        contentContainer.removeAllViews();

        List<String> lines = SecureNoteLineEditor.splitLines(note.getNotes());
        int markedCount = SecureNoteLineEditor.countMarkedLines(lines);

        // Header card
        LinearLayout headerCard = makeCard();
        TextView titleView = new TextView(this);
        titleView.setText(note.getTitle().isEmpty() ? "(无标题安全笔记)" : note.getTitle());
        ToolUi.text(titleView, ink, 18);
        titleView.setTypeface(null, Typeface.BOLD);
        headerCard.addView(titleView);

        TextView meta = new TextView(this);
        String cat = note.getCategory().isEmpty() ? "未分类" : note.getCategory();
        meta.setText("分类：" + cat + " · 共 " + lines.size() + " 行 · 已提取 " + markedCount + " 行\n点击下方任意行高亮选中，然后点击「提取为凭证条目」。");
        ToolUi.text(meta, muted, 13);
        meta.setPadding(0, dp(4), 0, dp(10));
        headerCard.addView(meta);

        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);

        Button backBtn = makeOutlineButton("返回列表");
        backBtn.setOnClickListener(v -> renderVaultHome());
        LinearLayout.LayoutParams navLp1 = new LinearLayout.LayoutParams(0, -2, 1);
        navLp1.rightMargin = dp(6);
        navRow.addView(backBtn, navLp1);

        Button editNoteBtn = makeOutlineButton("编辑原文");
        editNoteBtn.setOnClickListener(v -> showEditSecureNoteDialog(note));
        LinearLayout.LayoutParams navLp2 = new LinearLayout.LayoutParams(0, -2, 1);
        navLp2.rightMargin = dp(6);
        navRow.addView(editNoteBtn, navLp2);

        Button lockBtn = makeOutlineButton("锁定");
        lockBtn.setOnClickListener(v -> session.lock());
        navRow.addView(lockBtn, new LinearLayout.LayoutParams(-2, -2));

        headerCard.addView(navRow);
        contentContainer.addView(headerCard, marginLp(0, 0, 0, dp(10)));

        // Interactive selection action bar
        LinearLayout selectionCard = makeCard();
        TextView selectionStatus = new TextView(this);
        ToolUi.text(selectionStatus, ink, 14);
        selectionStatus.setTypeface(null, Typeface.BOLD);
        selectionCard.addView(selectionStatus);

        LinearLayout selActions = new LinearLayout(this);
        selActions.setOrientation(LinearLayout.HORIZONTAL);
        selActions.setPadding(0, dp(8), 0, 0);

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

        selectionCard.addView(selActions);
        contentContainer.addView(selectionCard, marginLp(0, 0, 0, dp(10)));

        // Interactive line rows
        LinearLayout linesCard = makeCard();
        linesCard.setPadding(dp(8), dp(8), dp(8), dp(8));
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
                rowViews.get(i).setBackground(ToolUi.fill(bg, dp(8), isSel ? accent : Color.TRANSPARENT, isSel ? dp(1) : 0));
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
            linesCard.addView(row, marginLp(0, dp(1), 0, dp(1)));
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

        extractBtn.setOnClickListener(v -> {
            if (selectedLineIndices.isEmpty()) {
                return;
            }
            List<String> selectedLines = SecureNoteLineEditor.extractSelectedLines(lines, selectedLineIndices);
            Set<Integer> indicesCopy = new TreeSet<>(selectedLineIndices);
            showExtractionReviewDialog(note, selectedLines, indicesCopy);
        });

        refreshSelectionUi.run();
        contentContainer.addView(linesCard, marginLp(0, 0, 0, dp(12)));
    }

    // ------------------------------------------------------------------ Mandatory Manual Review Extraction Dialog

    /**
     * Requirements 4, 5, 6: Runs single-block field suggestion ONLY on user-selected lines,
     * opens mandatory manual review dialog (FLAG_SECURE) with raw selected lines preview,
     * editable structured & custom fields, and post-save source-note toggle.
     */
    private void showExtractionReviewDialog(
            VaultEntry sourceNote,
            List<String> selectedLines,
            Set<Integer> selectedIndices) {
        if (!session.isUnlocked()) {
            return;
        }
        CredentialFieldSuggester.Suggestion suggestion = CredentialFieldSuggester.suggest(selectedLines);

        LinearLayout layout = makeDialogContainer();

        layout.addView(makeFieldLabel("原始选中行（仅对以下选中内容进行字段建议）"));
        TextView rawBox = new TextView(this);
        rawBox.setText(suggestion.getRawSelection());
        ToolUi.text(rawBox, muted, 12);
        rawBox.setTypeface(Typeface.MONOSPACE);
        rawBox.setPadding(dp(10), dp(8), dp(10), dp(8));
        rawBox.setBackground(ToolUi.fill(surface, dp(10), cardBorder, dp(1)));
        layout.addView(rawBox, marginLp(0, dp(4), 0, dp(10)));

        layout.addView(makeFieldLabel("标题"));
        EditText titleField = makeEditText("例如：GitHub / 公司邮箱", suggestion.getTitle());
        layout.addView(titleField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("用户名 / 账号"));
        EditText usernameField = makeEditText("账号 / 邮箱 / 手机号", suggestion.getUsername());
        layout.addView(usernameField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("密码"));
        EditText passwordField = makeEditText("密码", suggestion.getPassword());
        layout.addView(passwordField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("网址 / URL"));
        EditText urlField = makeEditText("https://...", suggestion.getUrl());
        layout.addView(urlField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("分类"));
        EditText categoryField = makeEditText("例如：工作 / 金融 / 个人", suggestion.getCategory());
        layout.addView(categoryField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("备注"));
        EditText notesField = makeMultilineEditText("备注信息", suggestion.getNotes(), 3);
        layout.addView(notesField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("自定义字段（每行一项，格式：字段名: 值，可编辑或清空）"));
        EditText customFieldsInput = makeMultilineEditText(
                "例如：\n2FA: 123456\n密保问题: 答案",
                formatCustomFields(suggestion.getCustomFields()),
                3);
        layout.addView(customFieldsInput, marginLp(0, dp(4), 0, dp(10)));

        // Requirement 6: Post-save toggle for source Secure Note
        layout.addView(makeFieldLabel("保存凭证后对原安全笔记选中行的处理"));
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
        layout.addView(postActionGroup, marginLp(0, dp(4), 0, 0));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("人工核对并提取凭证")
                .setView(wrapScroll(layout))
                .setNegativeButton("取消", (d, w) -> {
                    clearFields(titleField, usernameField, passwordField, urlField, categoryField, notesField, customFieldsInput);
                    selectedLineIndices.clear();
                    setBanner("已取消提取，安全笔记与保险库未作任何修改。");
                    if (activeNoteId != null) {
                        openSecureNoteViewer(activeNoteId);
                    }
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

                    setBanner("正在加密保存新凭证…");
                    workers.execute(() -> {
                        try {
                            session.confirmExtractCredential(sourceNote.getId(), selectedIndices, confirmed, action);
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed() || !session.isUnlocked()) {
                                    return;
                                }
                                selectedLineIndices.clear();
                                setBanner("已保存凭证「" + confirmed.getTitle() + "」"
                                        + (action == SecureNoteLineEditor.PostExtractAction.MARK_EXTRACTED ? "并标记原笔记行。"
                                        : action == SecureNoteLineEditor.PostExtractAction.REMOVE_LINES ? "并移除原笔记行。"
                                        : "（原笔记保持不变）。"));
                                openSecureNoteViewer(sourceNote.getId());
                            });
                        } catch (VaultException ex) {
                            runOnUiThread(() -> setBanner("保存凭证失败：" + ex.getMessage()));
                        }
                    });
                })
                .create();
        showSecureDialog(dialog);
    }

    // ------------------------------------------------------------------ Credential & Note Editing Dialogs

    private void showCredentialDetailDialog(VaultEntry entry) {
        if (!session.isUnlocked()) {
            return;
        }
        LinearLayout layout = makeDialogContainer();

        TextView detail = new TextView(this);
        final boolean[] revealPassword = new boolean[] { false };
        Runnable updateText = () -> {
            StringBuilder sb = new StringBuilder();
            if (!entry.getCategory().isEmpty()) {
                sb.append("分类：").append(entry.getCategory()).append("\n");
            }
            if (!entry.getUsername().isEmpty()) {
                sb.append("用户名：").append(entry.getUsername()).append("\n");
            }
            if (!entry.getPassword().isEmpty()) {
                sb.append("密码：").append(revealPassword[0] ? entry.getPassword() : "••••••••").append("\n");
            }
            if (!entry.getUrl().isEmpty()) {
                sb.append("网址：").append(entry.getUrl()).append("\n");
            }
            if (!entry.getNotes().isEmpty()) {
                sb.append("备注：\n").append(entry.getNotes()).append("\n");
            }
            if (!entry.getCustomFields().isEmpty()) {
                sb.append("自定义字段：\n");
                for (Map.Entry<String, String> cf : entry.getCustomFields().entrySet()) {
                    sb.append("  ").append(cf.getKey()).append(": ").append(cf.getValue()).append("\n");
                }
            }
            detail.setText(sb.toString().trim());
        };
        ToolUi.text(detail, ink, 14);
        detail.setTextIsSelectable(true);
        updateText.run();
        layout.addView(detail, marginLp(0, 0, 0, dp(10)));

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button togglePwdBtn = makeOutlineButton("显示密码");
        togglePwdBtn.setOnClickListener(v -> {
            revealPassword[0] = !revealPassword[0];
            togglePwdBtn.setText(revealPassword[0] ? "隐藏密码" : "显示密码");
            updateText.run();
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, -2, 1);
        lp1.rightMargin = dp(6);
        btnRow.addView(togglePwdBtn, lp1);

        Button copyPwdBtn = makeOutlineButton("复制密码");
        copyPwdBtn.setOnClickListener(v -> {
            if (!entry.getPassword().isEmpty()) {
                copySecret(entry.getPassword(), "已复制密码");
            }
        });
        btnRow.addView(copyPwdBtn, new LinearLayout.LayoutParams(0, -2, 1));
        layout.addView(btnRow);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(entry.getTitle().isEmpty() ? "凭证详情" : entry.getTitle())
                .setView(wrapScroll(layout))
                .setPositiveButton("关闭", null)
                .setNeutralButton("编辑", (d, w) -> showCredentialEditorDialog(entry))
                .setNegativeButton("删除", (d, w) -> confirmDeleteEntry(entry))
                .create();
        showSecureDialog(dialog);
    }

    private void showCredentialEditorDialog(VaultEntry existing) {
        if (!session.isUnlocked()) {
            return;
        }
        LinearLayout layout = makeDialogContainer();

        layout.addView(makeFieldLabel("标题"));
        EditText titleField = makeEditText("标题", existing == null ? "" : existing.getTitle());
        layout.addView(titleField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("用户名 / 账号"));
        EditText usernameField = makeEditText("用户名", existing == null ? "" : existing.getUsername());
        layout.addView(usernameField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("密码"));
        EditText passwordField = makeEditText("密码", existing == null ? "" : existing.getPassword());
        layout.addView(passwordField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("网址 / URL"));
        EditText urlField = makeEditText("https://...", existing == null ? "" : existing.getUrl());
        layout.addView(urlField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("分类"));
        EditText categoryField = makeEditText("分类", existing == null ? "" : existing.getCategory());
        layout.addView(categoryField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("备注"));
        EditText notesField = makeMultilineEditText("备注", existing == null ? "" : existing.getNotes(), 3);
        layout.addView(notesField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("自定义字段（每行：字段名: 值）"));
        EditText customField = makeMultilineEditText(
                "2FA: 123456",
                existing == null ? "" : formatCustomFields(existing.getCustomFields()),
                3);
        layout.addView(customField, marginLp(0, dp(4), 0, 0));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "新建凭证" : "编辑凭证")
                .setView(wrapScroll(layout))
                .setNegativeButton("取消", (d, w) ->
                        clearFields(titleField, usernameField, passwordField, urlField, categoryField, notesField, customField))
                .setPositiveButton("保存", (d, w) -> {
                    String title = textInputOf(titleField);
                    String username = textInputOf(usernameField);
                    String password = textInputOf(passwordField);
                    String url = textInputOf(urlField);
                    String category = textInputOf(categoryField);
                    String notes = textInputOf(notesField);
                    Map<String, String> custom = parseCustomFields(textInputOf(customField));
                    clearFields(titleField, usernameField, passwordField, urlField, categoryField, notesField, customField);

                    VaultEntry.Builder builder = existing == null
                            ? VaultEntry.newCredential(title.isEmpty() ? "未命名凭证" : title)
                            : existing.toBuilder()
                                    .title(title.isEmpty() ? "未命名凭证" : title)
                                    .updatedAtEpochMs(System.currentTimeMillis())
                                    .revision(existing.getRevision() + 1L);
                    VaultEntry updated = builder
                            .username(username)
                            .password(password)
                            .url(url)
                            .category(category)
                            .notes(notes)
                            .customFields(custom)
                            .build();

                    workers.execute(() -> {
                        try {
                            session.saveEntry(updated);
                            runOnUiThread(() -> {
                                if (!isFinishing() && !isDestroyed() && session.isUnlocked()) {
                                    setBanner("已保存凭证：" + updated.getTitle());
                                    renderVaultHome();
                                }
                            });
                        } catch (VaultException ex) {
                            runOnUiThread(() -> setBanner("保存失败：" + ex.getMessage()));
                        }
                    });
                })
                .create();
        showSecureDialog(dialog);
    }

    private void showEditSecureNoteDialog(VaultEntry note) {
        if (!session.isUnlocked()) {
            return;
        }
        LinearLayout layout = makeDialogContainer();

        layout.addView(makeFieldLabel("标题"));
        EditText titleField = makeEditText("标题", note.getTitle());
        layout.addView(titleField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("分类"));
        EditText categoryField = makeEditText("分类", note.getCategory());
        layout.addView(categoryField, marginLp(0, dp(4), 0, dp(8)));

        layout.addView(makeFieldLabel("安全笔记原文"));
        EditText bodyField = makeMultilineEditText("正文", note.getNotes(), 10);
        layout.addView(bodyField, marginLp(0, dp(4), 0, 0));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("编辑安全笔记")
                .setView(wrapScroll(layout))
                .setNegativeButton("取消", (d, w) -> clearFields(titleField, categoryField, bodyField))
                .setNeutralButton("删除笔记", (d, w) -> {
                    clearFields(titleField, categoryField, bodyField);
                    confirmDeleteEntry(note);
                })
                .setPositiveButton("保存修改", (d, w) -> {
                    String title = textInputOf(titleField);
                    String category = textInputOf(categoryField);
                    String notes = textInputOf(bodyField);
                    clearFields(titleField, categoryField, bodyField);

                    VaultEntry updated = note.toBuilder()
                            .title(title.isEmpty() ? "未命名安全笔记" : title)
                            .category(category)
                            .notes(notes)
                            .updatedAtEpochMs(System.currentTimeMillis())
                            .revision(note.getRevision() + 1L)
                            .build();
                    workers.execute(() -> {
                        try {
                            session.saveEntry(updated);
                            runOnUiThread(() -> {
                                if (!isFinishing() && !isDestroyed() && session.isUnlocked()) {
                                    setBanner("已更新安全笔记。");
                                    openSecureNoteViewer(updated.getId());
                                }
                            });
                        } catch (VaultException ex) {
                            runOnUiThread(() -> setBanner("更新失败：" + ex.getMessage()));
                        }
                    });
                })
                .create();
        showSecureDialog(dialog);
    }

    private void confirmDeleteEntry(VaultEntry entry) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("确认删除")
                .setMessage("确定从加密保险库中删除「" + entry.getTitle() + "」吗？此操作不可撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> workers.execute(() -> {
                    try {
                        session.deleteEntry(entry.getId());
                        runOnUiThread(() -> {
                            if (!isFinishing() && !isDestroyed() && session.isUnlocked()) {
                                setBanner("已删除条目。");
                                renderVaultHome();
                            }
                        });
                    } catch (VaultException ex) {
                        runOnUiThread(() -> setBanner("删除失败：" + ex.getMessage()));
                    }
                }))
                .create();
        showSecureDialog(dialog);
    }

    // ------------------------------------------------------------------ Helpers

    private void copySecret(String value, String toastMsg) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            ClipData clip = ClipData.newPlainText("vault_secret", value);
            cm.setPrimaryClip(clip);
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }

    private String resolveDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver()
                .query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.isBlank()) {
                    return name;
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to URI last segment.
        }
        String last = uri.getLastPathSegment();
        return last == null ? "未命名文档.txt" : last;
    }

    private static char[] extractAndClearChars(EditText editText) {
        Editable editable = editText.getText();
        int len = editable == null ? 0 : editable.length();
        char[] out = new char[len];
        if (editable != null && len > 0) {
            editable.getChars(0, len, out, 0);
            editable.clear();
        }
        return out;
    }

    private static String textInputOf(EditText editText) {
        Editable e = editText.getText();
        return e == null ? "" : e.toString().trim();
    }

    private static void clearFields(EditText... fields) {
        for (EditText f : fields) {
            if (f != null && f.getText() != null) {
                f.getText().clear();
            }
        }
    }

    private static String formatCustomFields(Map<String, String> fields) {
        if (fields == null || fields.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(entry.getKey()).append(": ").append(entry.getValue());
        }
        return sb.toString();
    }

    private static Map<String, String> parseCustomFields(String text) {
        Map<String, String> map = new LinkedHashMap<>();
        if (text == null || text.trim().isEmpty()) {
            return map;
        }
        for (String rawLine : SecureNoteLineEditor.splitLines(text)) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            int sep = -1;
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i);
                if (ch == ':' || ch == '：' || ch == '=') {
                    sep = i;
                    break;
                }
            }
            if (sep > 0) {
                String k = line.substring(0, sep).trim();
                String v = line.substring(sep + 1).trim();
                if (!k.isEmpty()) {
                    map.put(k, v);
                }
            }
        }
        return map;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(ToolUi.fill(surface, dp(14), cardBorder, dp(1)));
        return card;
    }

    private LinearLayout makeDialogContainer() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(12));
        return layout;
    }

    private ScrollView wrapScroll(View child) {
        ScrollView sv = new ScrollView(this);
        sv.addView(child);
        return sv;
    }

    private TextView makeFieldLabel(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        ToolUi.text(tv, muted, 13);
        return tv;
    }

    private EditText makePasswordEditText(String hint) {
        EditText et = makeEditText(hint, "");
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return et;
    }

    private EditText makeEditText(String hint, String initial) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(initial == null ? "" : initial);
        et.setTextColor(ink);
        et.setHintTextColor(muted);
        ToolUi.text(et, ink, 15);
        et.setMinHeight(dp(46));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(ToolUi.fill(surface, dp(12), cardBorder, dp(1)));
        return et;
    }

    private EditText makeMultilineEditText(String hint, String initial, int minLines) {
        EditText et = makeEditText(hint, initial);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setMinLines(minLines);
        return et;
    }

    private Button makePrimaryButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, surface, 14);
        b.setMinHeight(dp(44));
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, accent, dp(12), Color.TRANSPARENT, 0));
        return b;
    }

    private Button makeOutlineButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, accent, 14);
        b.setMinHeight(dp(44));
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), cardBorder, dp(1)));
        return b;
    }

    private TextView makeFilterChip(String label, FilterMode mode) {
        TextView chip = new TextView(this);
        chip.setText(label);
        boolean active = filterMode == mode;
        ToolUi.text(chip, active ? surface : ink, 13);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(12), dp(8), dp(12), dp(8));
        chip.setBackground(ToolUi.fill(active ? accent : surface, dp(18), active ? Color.TRANSPARENT : cardBorder, dp(1)));
        chip.setOnClickListener(v -> {
            filterMode = mode;
            renderVaultHome();
        });
        return chip;
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.rightMargin = dp(6);
        return lp;
    }

    private LinearLayout.LayoutParams marginLp(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(left, top, right, bottom);
        return lp;
    }
}
