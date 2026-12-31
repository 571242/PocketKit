package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import cn.xianhua.pocketkit.vault.PasswordGenerator;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultFilter;
import cn.xianhua.pocketkit.vault.VaultImportParser;
import cn.xianhua.pocketkit.vault.VaultKeyDerivation;
import cn.xianhua.pocketkit.vault.VaultStore;
import cn.xianhua.pocketkit.vault.VaultSyncClient;

/**
 * Standalone zero-knowledge offline password &amp; secure-note vault Activity ({@code D06}).
 *
 * <p>Built with pure Java 17 native Android Views (zero XML layouts), protected by
 * {@link WindowManager.LayoutParams#FLAG_SECURE}, backed by the versioned {@code PKV1}
 * ({@code Argon2id + AES-256-GCM}) {@link VaultStore}. Static initializers intentionally
 * perform zero Android runtime or native calls so host JDK 17 reflection probes succeed.
 */
public final class VaultActivity extends Activity {

    public static boolean supports(String id) {
        return "D06".equals(id);
    }

    public static String limitation(String id) {
        return "D06".equals(id)
                ? "完全离线零知识加密（Argon2id + AES-256-GCM）；仅凭主密码解锁，无恢复码机制；云同步仅传输 PKV1 密文，不存储明文口令或令牌。"
                : "";
    }

    private static final int REQ_EXPORT_BACKUP = 4101;
    private static final int REQ_IMPORT_BACKUP = 4102;
    private static final String SYNC_META_PREFS = "vault_sync_meta";
    private static final String KEY_WEBDAV_URL = "webdav_url";
    private static final String KEY_WEBDAV_USER = "webdav_user";
    private static final String KEY_GH_REPO = "gh_repo";
    private static final String KEY_GH_BRANCH = "gh_branch";
    private static final String KEY_GH_PATH = "gh_path";

    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private VaultStore vaultStore;
    private VaultSyncClient syncClient;

    private boolean dark;
    private int ink;
    private int muted;
    private int surface;
    private int accent;
    private int baseBg;
    private int outline;
    private int danger;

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
    private char[] sessionPassword;
    private VaultFilter.Scope activeScope = VaultFilter.Scope.ALL;
    private String selectedCategory = "";
    private String searchQuery = "";
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        vaultStore = VaultStore.forContext(this);
        syncClient = new VaultSyncClient();

        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ink = Color.parseColor(dark ? "#E7EEFC" : "#172D4D");
        muted = Color.parseColor(dark ? "#A8B8D1" : "#61718A");
        surface = Color.parseColor(dark ? "#1B293E" : "#FFFFFF");
        accent = Color.parseColor(dark ? "#9BBCFF" : "#2264DC");
        baseBg = Color.parseColor(dark ? "#101B2B" : "#F3F6FB");
        outline = Color.parseColor(dark ? "#40516C" : "#D7E0ED");
        danger = Color.parseColor("#B3261E");

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(baseBg);
        root.setPadding(dp(16), 0, dp(16), 0);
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

        renderLockGate();

        setContentView(root);
        // Must obtain WindowInsetsController strictly after setContentView and before requestApplyInsets.
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
        }
        root.requestApplyInsets();
    }

    @Override
    protected void onDestroy() {
        wipeSessionSecret();
        currentDocument = null;
        workers.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_BACKUP) {
            performBackupExport(uri);
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            promptBackupImportPassword(uri);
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
        lockBtn.setOnClickListener(v -> lockVault("保险库已锁定"));
        LinearLayout.LayoutParams lockLp = new LinearLayout.LayoutParams(-2, dp(38));
        lockLp.rightMargin = dp(6);
        header.addView(lockBtn, lockLp);

        settingsBtn = makeOutlineButton("备份/同步");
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
        bottomBar.addView(newEntryBtn, new LinearLayout.LayoutParams(0, -2, 1));

        container.addView(bottomBar, new LinearLayout.LayoutParams(-1, -2));

        return container;
    }

    // ---------------- Lock / Unlock Gate ----------------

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
        ToolUi.text(showPwd, muted, 14);
        showPwd.setOnCheckedChangeListener((btn, checked) -> {
            setPasswordVisible(masterField, checked);
            if (confirmField != null) setPasswordVisible(confirmField, checked);
        });
        card.addView(showPwd, marginTop(6));

        Button submit = makePrimaryButton(exists ? "解锁保险库" : "创建并进入保险库");
        submit.setOnClickListener(v -> {
            if (busy) return;
            char[] pwd = extractChars(masterField);
            if (pwd.length == 0) {
                VaultKeyDerivation.wipe(pwd);
                showBanner("请输入主密码", true);
                return;
            }
            if (!exists) {
                char[] confirm = extractChars(confirmField);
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
                masterField.setText("");
                confirmField.setText("");
                createVaultAsync(pwd);
            } else {
                masterField.setText("");
                unlockVaultAsync(pwd);
            }
        });
        card.addView(submit, marginTop(14));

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
                VaultDocument doc = vaultStore.create(VaultDocument.createEmpty(), pwd);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    enterWorkspace(doc, pwd);
                    showBanner("保险库已创建（PKV1 · Argon2id + AES-256-GCM）", false);
                });
            } catch (Exception ex) {
                VaultKeyDerivation.wipe(pwd);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            }
        });
    }

    private void unlockVaultAsync(char[] pwd) {
        setBusy(true, "正在验证主密码并解密保险库…");
        workers.execute(() -> {
            try {
                VaultDocument doc = vaultStore.unlock(pwd);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    enterWorkspace(doc, pwd);
                    showBanner("已解锁 · 共 " + doc.getEntries().size() + " 条加密记录（版本 #" + doc.getRevision() + "）", false);
                });
            } catch (Exception ex) {
                VaultKeyDerivation.wipe(pwd);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            }
        });
    }

    private void enterWorkspace(VaultDocument doc, char[] pwd) {
        wipeSessionSecret();
        this.sessionPassword = pwd;
        this.currentDocument = doc;
        lockContainer.setVisibility(View.GONE);
        lockContainer.removeAllViews();
        workspaceContainer.setVisibility(View.VISIBLE);
        lockBtn.setVisibility(View.VISIBLE);
        settingsBtn.setVisibility(View.VISIBLE);
        refreshTabsAndList();
    }

    private void lockVault(String message) {
        wipeSessionSecret();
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

    private void refreshTabsAndList() {
        renderScopeTabs();
        renderCategoryChips();
        refreshEntryList();
    }

    private void renderScopeTabs() {
        scopeTabRow.removeAllViews();
        List<VaultEntry> all = currentDocument == null ? new ArrayList<>() : currentDocument.getEntries();
        int credCount = 0;
        int noteCount = 0;
        for (VaultEntry e : all) {
            if (e.getType() == VaultEntry.Type.CREDENTIAL) credCount++;
            else noteCount++;
        }
        List<String> cats = VaultFilter.extractCategories(all);

        addScopePill("全部 (" + all.size() + ")", VaultFilter.Scope.ALL);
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
                List<String> cats = VaultFilter.extractCategories(currentDocument.getEntries());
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
        List<String> cats = VaultFilter.extractCategories(currentDocument.getEntries());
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
        if (currentDocument == null) {
            return;
        }
        List<VaultEntry> filtered = VaultFilter.filter(
                currentDocument.getEntries(),
                activeScope,
                selectedCategory,
                searchQuery);
        if (filtered.isEmpty()) {
            emptyHintView.setVisibility(View.VISIBLE);
            emptyHintView.setText(currentDocument.getEntries().isEmpty()
                    ? "保险库为空。点击下方「+ 新建条目」添加账号密码或安全笔记，或在右上角导入加密备份。"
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
        badge.setText(entry.getType() == VaultEntry.Type.CREDENTIAL ? "账号" : "笔记");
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

        Button copyBtn = makeOutlineButton(entry.getType() == VaultEntry.Type.CREDENTIAL ? "复制密码" : "复制内容");
        copyBtn.setOnClickListener(v -> {
            if (entry.getType() == VaultEntry.Type.CREDENTIAL) {
                if (entry.getPassword().isEmpty()) {
                    Toast.makeText(this, "该条目未填写密码", Toast.LENGTH_SHORT).show();
                } else {
                    copyToClipboard("保险库密码", entry.getPassword(), true);
                }
            } else {
                String content = entry.getNotes().isEmpty() ? entry.getTitle() : entry.getNotes();
                copyToClipboard("安全笔记", content, true);
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(-2, dp(36));
        copyLp.leftMargin = dp(8);
        card.addView(copyBtn, copyLp);

        return card;
    }

    private String buildEntrySubtitle(VaultEntry entry) {
        if (entry.getType() == VaultEntry.Type.CREDENTIAL) {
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

        addDetailRow(box, "类型", entry.getType() == VaultEntry.Type.CREDENTIAL ? "账号密码" : "安全笔记", false, false);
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

        scroll.addView(box);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(entry.getTitle().isEmpty() ? "条目详情" : entry.getTitle())
                .setView(scroll)
                .setPositiveButton("编辑", (d, w) -> openEntryEditor(entry))
                .setNeutralButton("删除", (d, w) -> confirmDeleteEntry(entry))
                .setNegativeButton("关闭", null)
                .create();
        secureDialog(dialog);
        dialog.show();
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
                .setMessage("确定要永久删除「" + entry.getTitle() + "」吗？此操作无法撤销。")
                .setPositiveButton("确认删除", (d, w) -> deleteEntryAsync(entry))
                .setNegativeButton("取消", null)
                .create();
        secureDialog(dialog);
        dialog.show();
    }

    private void deleteEntryAsync(VaultEntry target) {
        if (currentDocument == null || sessionPassword == null || busy) return;
        List<VaultEntry> next = new ArrayList<>();
        for (VaultEntry e : currentDocument.getEntries()) {
            if (!e.getId().equals(target.getId())) {
                next.add(e);
            }
        }
        persistDocumentAsync(currentDocument.withEntries(next), "已删除条目");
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

        // Entry type toggle row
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

        // Inline Password Generator panel (shared PasswordGenerator with D03)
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

        // Existing category quick-pick chips
        if (currentDocument != null) {
            List<String> existingCats = VaultFilter.extractCategories(currentDocument.getEntries());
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

        // Repeatable custom key-value fields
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
        secureDialog(dialog);
        dialog.show();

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
        if (currentDocument == null || sessionPassword == null || busy) return;
        List<VaultEntry> next = new ArrayList<>();
        boolean replaced = false;
        for (VaultEntry existing : currentDocument.getEntries()) {
            if (isEdit && existing.getId().equals(entry.getId())) {
                next.add(entry);
                replaced = true;
            } else {
                next.add(existing);
            }
        }
        if (!replaced) {
            next.add(entry);
        }
        persistDocumentAsync(currentDocument.withEntries(next), isEdit ? "已保存修改" : "已添加新条目");
    }

    private void persistDocumentAsync(VaultDocument updatedDoc, String successMessage) {
        if (sessionPassword == null) return;
        char[] pwdCopy = Arrays.copyOf(sessionPassword, sessionPassword.length);
        setBusy(true, "正在加密并原子写入保险库…");
        workers.execute(() -> {
            try {
                VaultDocument saved = vaultStore.save(updatedDoc, pwdCopy);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    currentDocument = saved;
                    refreshTabsAndList();
                    showBanner(successMessage + " · 版本 #" + saved.getRevision(), false);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            } finally {
                VaultKeyDerivation.wipe(pwdCopy);
            }
        });
    }

    // ---------------- Settings, Backup, Sync & Assisted Import ----------------

    private void openSettingsSheet() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(16), dp(12), dp(16), dp(16));
        sheet.setBackgroundColor(baseBg);

        TextView note = new TextView(this);
        note.setText("零知识安全说明：本地与云端仅保存 PKV1 密文（Argon2id + AES-256-GCM），明文条目与同步密码/令牌绝不写入 SharedPreferences 或日志。");
        ToolUi.text(note, muted, 13);
        note.setPadding(0, 0, 0, dp(12));
        sheet.addView(note);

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

        Button webDavBtn = makeOutlineButton("WebDAV 密文同步（坚果云 / Nextcloud）");
        webDavBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            openWebDavSyncDialog();
        });
        sheet.addView(webDavBtn, marginBottom(8));

        Button ghBtn = makeOutlineButton("GitHub 私有仓库密文同步");
        ghBtn.setOnClickListener(v -> {
            if (ref[0] != null) ref[0].dismiss();
            openGitHubSyncDialog();
        });
        sheet.addView(ghBtn, marginBottom(8));

        Button assistedBtn = makeOutlineButton("纯文本辅助导入（人工审阅确认）");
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
                .setTitle("保险库备份、同步与导入")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        secureDialog(dialog);
        dialog.show();
    }

    private void launchExportBackupPicker() {
        if (sessionPassword == null) {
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
        if (sessionPassword == null || busy) return;
        char[] pwdCopy = Arrays.copyOf(sessionPassword, sessionPassword.length);
        setBusy(true, "正在重加密并导出 PKV1 备份…");
        workers.execute(() -> {
            try (OutputStream out = getContentResolver().openOutputStream(destinationUri)) {
                if (out == null) {
                    throw new VaultException(VaultException.ErrorCode.IO_ERROR, "无法打开导出目标文件");
                }
                vaultStore.exportBackup(pwdCopy, out);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner("已导出 PKV1 加密备份（全新盐值与随机 Nonce）", false);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            } finally {
                VaultKeyDerivation.wipe(pwdCopy);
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
                    char[] pwd = extractChars(pwdInput);
                    pwdInput.setText("");
                    if (pwd.length == 0) {
                        VaultKeyDerivation.wipe(pwd);
                        showBanner("请输入备份文件主密码", true);
                        return;
                    }
                    performBackupImport(sourceUri, pwd);
                })
                .setNegativeButton("取消", null)
                .create();
        secureDialog(dialog);
        dialog.show();
    }

    private void performBackupImport(Uri sourceUri, char[] backupPassword) {
        setBusy(true, "正在校验 PKV1 头部并解密备份…");
        workers.execute(() -> {
            try (InputStream in = getContentResolver().openInputStream(sourceUri)) {
                if (in == null) {
                    throw new VaultException(VaultException.ErrorCode.IO_ERROR, "无法读取所选备份文件");
                }
                VaultDocument imported = vaultStore.importBackup(in, backupPassword);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    enterWorkspace(imported, backupPassword);
                    showBanner("加密备份导入成功 · 共 " + imported.getEntries().size() + " 条记录", false);
                });
            } catch (Exception ex) {
                VaultKeyDerivation.wipe(backupPassword);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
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
        note.setText("通过 OkHttp 仅上传/下载 PKV1 密文文件。WebDAV 密码仅用于本次同步，不落盘。");
        ToolUi.text(note, muted, 13);
        box.addView(note, marginBottom(8));

        EditText urlInput = makeTextField("WebDAV 完整文件地址（如 https://dav.example.com/vault.pkv1）",
                prefs.getString(KEY_WEBDAV_URL, ""));
        EditText userInput = makeTextField("WebDAV 用户名", prefs.getString(KEY_WEBDAV_USER, ""));
        EditText passInput = makePasswordField("WebDAV 密码 / 应用专用密码（仅本次使用）");

        box.addView(makeLabel("远端文件 URL"));
        box.addView(urlInput, marginBottom(8));
        box.addView(makeLabel("用户名"));
        box.addView(userInput, marginBottom(8));
        box.addView(makeLabel("密码（不保存）"));
        box.addView(passInput, marginBottom(12));

        AlertDialog[] ref = new AlertDialog[1];

        Button uploadBtn = makePrimaryButton("上传加密保险库到 WebDAV");
        uploadBtn.setOnClickListener(v -> {
            String url = urlInput.getText().toString().trim();
            String user = userInput.getText().toString().trim();
            String pass = passInput.getText().toString();
            prefs.edit().putString(KEY_WEBDAV_URL, url).putString(KEY_WEBDAV_USER, user).apply();
            passInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            syncWebDavUploadAsync(url, user, pass);
        });
        box.addView(uploadBtn, marginBottom(8));

        Button downloadBtn = makeOutlineButton("从 WebDAV 拉取并验证密文");
        downloadBtn.setOnClickListener(v -> {
            String url = urlInput.getText().toString().trim();
            String user = userInput.getText().toString().trim();
            String pass = passInput.getText().toString();
            prefs.edit().putString(KEY_WEBDAV_URL, url).putString(KEY_WEBDAV_USER, user).apply();
            passInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            syncWebDavDownloadAsync(url, user, pass);
        });
        box.addView(downloadBtn);

        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("WebDAV 密文同步")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        secureDialog(dialog);
        dialog.show();
    }

    private void syncWebDavUploadAsync(String url, String user, String pass) {
        if (sessionPassword == null || busy) return;
        char[] pwdCopy = Arrays.copyOf(sessionPassword, sessionPassword.length);
        setBusy(true, "正在加密并上传 PKV1 到 WebDAV…");
        workers.execute(() -> {
            try {
                byte[] encrypted = vaultStore.exportBackupBytes(pwdCopy);
                syncClient.uploadWebDav(url, user, pass, encrypted);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner("WebDAV 密文上传成功（仅传输 PKV1 密文）", false);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            } finally {
                VaultKeyDerivation.wipe(pwdCopy);
            }
        });
    }

    private void syncWebDavDownloadAsync(String url, String user, String pass) {
        if (sessionPassword == null || busy) return;
        char[] pwdCopy = Arrays.copyOf(sessionPassword, sessionPassword.length);
        setBusy(true, "正在从 WebDAV 拉取并验证 PKV1 密文…");
        workers.execute(() -> {
            try {
                byte[] encrypted = syncClient.downloadWebDav(url, user, pass);
                VaultDocument doc = vaultStore.importBackupBytes(encrypted, pwdCopy);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    currentDocument = doc;
                    refreshTabsAndList();
                    showBanner("WebDAV 密文拉取成功 · 共 " + doc.getEntries().size() + " 条记录", false);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            } finally {
                VaultKeyDerivation.wipe(pwdCopy);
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
        note.setText("通过 GitHub Contents API 仅同步加密的 PKV1 密文。建议使用私有仓库；PAT 仅用于本次同步，不落盘。");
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

        Button uploadBtn = makePrimaryButton("上传加密保险库到 GitHub");
        uploadBtn.setOnClickListener(v -> {
            String repo = repoInput.getText().toString().trim();
            String branch = branchInput.getText().toString().trim();
            String path = pathInput.getText().toString().trim();
            String token = tokenInput.getText().toString().trim();
            prefs.edit().putString(KEY_GH_REPO, repo).putString(KEY_GH_BRANCH, branch).putString(KEY_GH_PATH, path).apply();
            tokenInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            syncGitHubUploadAsync(repo, branch, path, token);
        });
        box.addView(uploadBtn, marginBottom(8));

        Button downloadBtn = makeOutlineButton("从 GitHub 拉取并验证密文");
        downloadBtn.setOnClickListener(v -> {
            String repo = repoInput.getText().toString().trim();
            String branch = branchInput.getText().toString().trim();
            String path = pathInput.getText().toString().trim();
            String token = tokenInput.getText().toString().trim();
            prefs.edit().putString(KEY_GH_REPO, repo).putString(KEY_GH_BRANCH, branch).putString(KEY_GH_PATH, path).apply();
            tokenInput.setText("");
            if (ref[0] != null) ref[0].dismiss();
            syncGitHubDownloadAsync(repo, branch, path, token);
        });
        box.addView(downloadBtn);

        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("GitHub 密文同步")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        ref[0] = dialog;
        secureDialog(dialog);
        dialog.show();
    }

    private void syncGitHubUploadAsync(String repo, String branch, String path, String token) {
        if (sessionPassword == null || busy) return;
        char[] pwdCopy = Arrays.copyOf(sessionPassword, sessionPassword.length);
        setBusy(true, "正在加密并上传 PKV1 到 GitHub…");
        workers.execute(() -> {
            try {
                byte[] encrypted = vaultStore.exportBackupBytes(pwdCopy);
                syncClient.uploadGitHub(repo, branch, path, token, encrypted);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner("GitHub 密文上传成功（仅传输 PKV1 密文）", false);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            } finally {
                VaultKeyDerivation.wipe(pwdCopy);
            }
        });
    }

    private void syncGitHubDownloadAsync(String repo, String branch, String path, String token) {
        if (sessionPassword == null || busy) return;
        char[] pwdCopy = Arrays.copyOf(sessionPassword, sessionPassword.length);
        setBusy(true, "正在从 GitHub 拉取并验证 PKV1 密文…");
        workers.execute(() -> {
            try {
                byte[] encrypted = syncClient.downloadGitHub(repo, branch, path, token);
                VaultDocument doc = vaultStore.importBackupBytes(encrypted, pwdCopy);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    currentDocument = doc;
                    refreshTabsAndList();
                    showBanner("GitHub 密文拉取成功 · 共 " + doc.getEntries().size() + " 条记录", false);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    setBusy(false, null);
                    showBanner(describeError(ex), true);
                });
            } finally {
                VaultKeyDerivation.wipe(pwdCopy);
            }
        });
    }

    // ---------------- Assisted Import (Always Requires Manual Review) ----------------

    private static final class CandidateEditorHolder {
        final VaultImportParser.Candidate candidate;
        final CheckBox includeBox;
        final EditText titleInput;
        final EditText userInput;
        final EditText passInput;
        final EditText urlInput;
        final EditText catInput;
        final EditText notesInput;

        CandidateEditorHolder(
                VaultImportParser.Candidate candidate,
                CheckBox includeBox,
                EditText titleInput,
                EditText userInput,
                EditText passInput,
                EditText urlInput,
                EditText catInput,
                EditText notesInput) {
            this.candidate = candidate;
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
                previewContainer.addView(holder.includeBox.getParent().getParent() instanceof View
                        ? (View) holder.includeBox.getParent().getParent()
                        : (View) holder.includeBox.getParent(), marginBottom(10));
            }
        });
        container.addView(parseBtn, marginBottom(10));
        container.addView(previewContainer);

        scroll.addView(container);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("纯文本辅助导入（人工审阅）")
                .setView(scroll)
                .setPositiveButton("确认导入已勾选条目", null)
                .setNegativeButton("取消", null)
                .create();
        secureDialog(dialog);
        dialog.show();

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
            if (currentDocument != null) {
                List<VaultEntry> merged = new ArrayList<>(currentDocument.getEntries());
                merged.addAll(confirmed);
                persistDocumentAsync(currentDocument.withEntries(merged),
                        "已人工确认并导入 " + confirmed.size() + " 条加密记录");
            }
            rawInput.setText("");
            dialog.dismiss();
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

        return new CandidateEditorHolder(candidate, includeBox, titleIn, userIn, passIn, urlIn, catIn, notesIn);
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
        secureDialog(dialog);
        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            char[] cur = extractChars(currentIn);
            char[] next = extractChars(nextIn);
            char[] confirm = extractChars(confirmIn);
            currentIn.setText("");
            nextIn.setText("");
            confirmIn.setText("");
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
                    VaultDocument rekeyed = vaultStore.changeMasterPassword(cur, next);
                    runOnUiThread(() -> {
                        setBusy(false, null);
                        wipeSessionSecret();
                        sessionPassword = next;
                        currentDocument = rekeyed;
                        showBanner("主密码已更新（已轮换 32 字节盐值 · 版本 #" + rekeyed.getRevision() + "）", false);
                    });
                } catch (Exception ex) {
                    VaultKeyDerivation.wipe(next);
                    runOnUiThread(() -> {
                        setBusy(false, null);
                        showBanner(describeError(ex), true);
                    });
                } finally {
                    VaultKeyDerivation.wipe(cur);
                }
            });
        });
    }

    // ---------------- Helpers ----------------

    private void copyToClipboard(String label, String text, boolean sensitive) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        ClipData clip = ClipData.newPlainText(label, text);
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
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

    private void wipeSessionSecret() {
        if (sessionPassword != null) {
            VaultKeyDerivation.wipe(sessionPassword);
            sessionPassword = null;
        }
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
                case IO_ERROR:
                default:
                    return "文件读写失败，请重试。";
            }
        }
        String msg = ex.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? "操作未完成：" + ex.getClass().getSimpleName() : msg;
    }

    private void secureDialog(AlertDialog dialog) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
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

    private static char[] extractChars(EditText field) {
        Editable text = field == null ? null : field.getText();
        if (text == null || text.length() == 0) {
            return new char[0];
        }
        char[] out = new char[text.length()];
        text.getChars(0, text.length(), out, 0);
        return out;
    }

    private static int parseIntSafe(String text, int fallback) {
        try {
            return Integer.parseInt(text == null ? "" : text.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
