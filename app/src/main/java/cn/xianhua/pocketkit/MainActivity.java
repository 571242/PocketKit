package cn.xianhua.pocketkit;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.*;

public final class MainActivity extends BaseToolActivity {
    private static final String SCOPE_HOME = "首页";
    private static final String SCOPE_CATEGORIES = "分类";
    private static final String SCOPE_FILES = "文件";
    private static final String SCOPE_SECURITY = "安全";
    private static final String ALL_CATEGORIES = "全部分类";

    private static final class NavHolder {
        final String key;
        final LinearLayout item;
        final ToolIconView icon;
        final TextView label;
        final Drawable activeBg;
        final Drawable inactiveBg;
        NavHolder(String key, LinearLayout item, ToolIconView icon, TextView label, Drawable activeBg, Drawable inactiveBg) {
            this.key = key; this.item = item; this.icon = icon; this.label = label; this.activeBg = activeBg; this.inactiveBg = inactiveBg;
        }
    }

    private static final class ChipHolder {
        final String label;
        final TextView view;
        final Drawable activeBg;
        final Drawable inactiveBg;
        boolean initialized;
        boolean active;
        ChipHolder(String label, TextView view, Drawable activeBg, Drawable inactiveBg) {
            this.label = label; this.view = view; this.activeBg = activeBg; this.inactiveBg = inactiveBg;
        }
    }

    private static final class ActionHolder {
        final TextView view;
        Runnable action;
        ActionHolder(TextView view) { this.view = view; }
    }

    private static final class RowHolder {
        final LinearLayout row;
        final LinearLayout.LayoutParams[] slotParams;
        RowHolder(LinearLayout row, LinearLayout.LayoutParams[] slotParams) {
            this.row = row; this.slotParams = slotParams;
        }
    }

    private static final class CardHolder {
        final LinearLayout card;
        final ToolIconView icon;
        final GradientDrawable iconBg;
        final TextView labsBadge;
        final TextView star;
        final TextView name;
        final TextView detail;
        ToolRegistry.Entry entry;
        int lastTintColor;
        boolean tintInitialized;
        CardHolder(LinearLayout card, ToolIconView icon, GradientDrawable iconBg, TextView labsBadge, TextView star, TextView name, TextView detail) {
            this.card = card; this.icon = icon; this.iconBg = iconBg; this.labsBadge = labsBadge; this.star = star; this.name = name; this.detail = detail;
        }
    }

    private static final class HubCardHolder {
        final LinearLayout card;
        final ToolIconView icon;
        final GradientDrawable iconBg;
        final TextView badge;
        final TextView title;
        final TextView preview;
        Runnable action;
        int lastTintColor;
        boolean tintInitialized;
        HubCardHolder(LinearLayout card, ToolIconView icon, GradientDrawable iconBg, TextView badge, TextView title, TextView preview) {
            this.card = card; this.icon = icon; this.iconBg = iconBg; this.badge = badge; this.title = title; this.preview = preview;
        }
    }

    private static final class HubSpec {
        final String iconKey;
        final String categoryKey;
        final String title;
        final String badge;
        final String preview;
        final Runnable action;
        HubSpec(String iconKey, String categoryKey, String title, String badge, String preview, Runnable action) {
            this.iconKey = iconKey; this.categoryKey = categoryKey; this.title = title; this.badge = badge; this.preview = preview; this.action = action;
        }
    }

    private List<ToolRegistry.Entry> tools = new ArrayList<>();
    private final List<String> recent = new ArrayList<>();
    private final Map<String, NavHolder> navigation = new LinkedHashMap<>();
    private final List<ChipHolder> filterChips = new ArrayList<>();
    private final List<String> filterLabels = new ArrayList<>();
    private final List<View> desiredResults = new ArrayList<>();
    private final List<View> rowSlots = new ArrayList<>();
    private Set<String> pinned;
    private SharedPreferences prefs;
    private EditText search;
    private LinearLayout results, filters;
    private HorizontalScrollView filterScroll;
    private HorizontalScrollView workbenchStrip;
    private LinearLayout workbenchRow;
    private final List<HubCardHolder> workbenchChips = new ArrayList<>();
    private cn.xianhua.pocketkit.proxy.ProxyQuickPanel proxyPanel;
    private boolean recentsDirty;
    private TextView pageTitle, pageHint, resultCount, updateBtn;
    private String scope = SCOPE_HOME, category = ALL_CATEGORIES;
    private String lastRenderedHeaderKey, lastRenderedCategory;
    private Typeface mediumTypeface;
    private Handler mainHandler;
    private SearchDebouncer searchDebouncer;
    private ReusablePool<CardHolder> cardPool;
    private ReusablePool<HubCardHolder> hubCardPool;
    private ReusablePool<RowHolder> rowPool;
    private ReusablePool<View> spacerPool;
    private ReusablePool<TextView> headingPool;
    private ReusablePool<TextView> hintPool;
    private ReusablePool<ActionHolder> actionPool;
    private int columns;
    private boolean dark;
    private PredictiveBackBridge.Handle backHandle = PredictiveBackBridge.Handle.NOOP;
    private boolean backSyncActive;

    @Override protected void onCreate(Bundle state) {
        try {
            getIntent().putExtra("title", "拾用"); super.onCreate(state); createHome(state);
            if (state == null) {
                consumeToolShortcut(getIntent());
                cn.xianhua.pocketkit.update.UpdateManager.get().check(this, false, null);
            }
        } catch (RuntimeException | LinkageError failure) {
            results = null; StartupDiagnostics.show(this, failure);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent); consumeToolShortcut(intent);
    }

    private void consumeToolShortcut(Intent intent) {
        if (!"cn.xianhua.pocketkit.OPEN_TOOL".equals(intent.getAction())) return;
        String id = intent.getStringExtra("tool_id");
        intent.setAction(Intent.ACTION_MAIN); intent.removeExtra("tool_id");
        if (id != null) openId(id);
    }

    private static String normalizeScope(String raw) {
        if (SCOPE_CATEGORIES.equals(raw) || "全部".equals(raw)) return SCOPE_CATEGORIES;
        if (SCOPE_FILES.equals(raw)) return SCOPE_FILES;
        if (SCOPE_SECURITY.equals(raw)) return SCOPE_SECURITY;
        return SCOPE_HOME;
    }

    private static String normalizeCategory(String raw) {
        if (raw == null || ALL_CATEGORIES.equals(raw) || !ToolCatalog.CATEGORIES.contains(raw)) return ALL_CATEGORIES;
        return raw;
    }

    private void createHome(Bundle state) {
        dark = Color.luminance(surface) < .3f;
        mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        prefs = getSharedPreferences("ui_preferences", MODE_PRIVATE);
        pinned = new HashSet<>();
        for (String id : prefs.getStringSet("pinned", Collections.emptySet())) pinned.add(ToolCatalog.canonicalId(id));
        for (String id : prefs.getString("recent", "").split(",")) {
            String canonical = ToolCatalog.canonicalId(id);
            if (!canonical.isEmpty() && !recent.contains(canonical)) recent.add(canonical);
        }
        if (state != null) {
            scope = normalizeScope(state.getString("scope", SCOPE_HOME));
            category = normalizeCategory(state.getString("category", ALL_CATEGORIES));
        }
        columns = getResources().getConfiguration().screenWidthDp < 360 || getResources().getConfiguration().fontScale > 1.25f ? 1 : 2;
        cardPool = new ReusablePool<>(this::createCardHolder);
        hubCardPool = new ReusablePool<>(this::createHubCardHolder);
        rowPool = new ReusablePool<>(this::createRowHolder);
        spacerPool = new ReusablePool<>(() -> new View(this));
        headingPool = new ReusablePool<>(this::createSectionHeading);
        hintPool = new ReusablePool<>(this::createSectionHint);
        actionPool = new ReusablePool<>(this::createActionHolder);
        mainHandler = new Handler(Looper.getMainLooper());
        searchDebouncer = new SearchDebouncer(new SearchDebouncer.Scheduler() {
            @Override public void postDelayed(Runnable task, long delayMs) { mainHandler.postDelayed(task, delayMs); }
            @Override public void removeCallbacks(Runnable task) { mainHandler.removeCallbacks(task); }
        }, this::render);
        root.getChildAt(0).setVisibility(View.GONE);
        root.setFocusableInTouchMode(true); root.requestFocus();

        // Persistent sticky top chrome: header + overflow/update + global search bar.
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setPadding(0, dp(10), 0, dp(6));

        LinearLayout heading = new LinearLayout(this); heading.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout headingCopy = new LinearLayout(this); headingCopy.setOrientation(LinearLayout.VERTICAL);
        pageTitle = text("拾用", ink, 26, true); headingCopy.addView(pageTitle);
        pageHint = text("你的随身工具箱", muted, 13, false); pageHint.setPadding(0, dp(2), 0, 0); headingCopy.addView(pageHint);
        heading.addView(headingCopy, new LinearLayout.LayoutParams(0, -2, 1));
        updateBtn = text("⋯", accent, 20, true);
        updateBtn.setGravity(Gravity.CENTER);
        updateBtn.setPadding(0, 0, 0, 0);
        updateBtn.setMinWidth(dp(48)); updateBtn.setMinHeight(dp(48));
        ToolUi.touch(updateBtn, dp(48));
        updateBtn.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        boolean hasLabs = !ToolCatalog.ARCHIVED.isEmpty();
        updateBtn.setContentDescription(hasLabs ? "设置、实验室与更新" : "关于、设置与更新");
        updateBtn.setOnClickListener(v -> new cn.xianhua.pocketkit.update.UpdateSheet(
                this, ink, muted, surface, accent, hasLabs ? this::openLabs : null).show());
        heading.addView(updateBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        topBar.addView(heading);

        LinearLayout searchBox = new LinearLayout(this); searchBox.setGravity(Gravity.CENTER_VERTICAL);
        searchBox.setPadding(dp(14), 0, dp(12), 0); searchBox.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        searchBox.addView(new ToolIconView(this, "search", muted), new LinearLayout.LayoutParams(dp(22), dp(22)));
        search = new EditText(this); search.setId(R.id.home_search); search.setSingleLine(true); search.setHint("搜索工具、用途或编号");
        search.setTextColor(ink); search.setHintTextColor(muted); search.setTextSize(15); search.setPadding(dp(10), dp(10), 0, dp(10));
        search.setBackgroundColor(Color.TRANSPARENT); search.setContentDescription("搜索全部工具");
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((v, action, event) -> { hideKeyboard(); return true; });
        searchBox.addView(search, new LinearLayout.LayoutParams(0, dp(48), 1));
        TextView clear = text("清除", accent, 13, true); clear.setGravity(Gravity.CENTER); clear.setMinHeight(dp(48));
        clear.setContentDescription("清除搜索"); clear.setOnClickListener(v -> search.setText("")); clear.setVisibility(View.GONE);
        searchBox.addView(clear, new LinearLayout.LayoutParams(dp(48), -1));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(-1, -2); searchLp.setMargins(0, dp(12), 0, dp(4));
        topBar.addView(searchBox, searchLp);
        if (state != null) search.setText(state.getString("query", ""));
        clear.setVisibility(search.length() == 0 ? View.GONE : View.VISIBLE);
        root.addView(topBar, 1, new LinearLayout.LayoutParams(-1, -2));

        body.setPadding(0, dp(6), 0, dp(20));
        cn.xianhua.pocketkit.proxy.ProxyState.get().init(this);
        proxyPanel = new cn.xianhua.pocketkit.proxy.ProxyQuickPanel(this, ink, muted, surface, accent);
        LinearLayout.LayoutParams proxyLp = new LinearLayout.LayoutParams(-1, -2);
        proxyLp.setMargins(0, dp(4), 0, dp(8));
        body.addView(proxyPanel, proxyLp);

        filters = new LinearLayout(this); filters.setOrientation(LinearLayout.VERTICAL); body.addView(filters);
        buildFilters();
        resultCount = text("", muted, 13, false); resultCount.setPadding(dp(2), dp(8), 0, dp(4)); body.addView(resultCount);
        results = new LinearLayout(this); results.setOrientation(LinearLayout.VERTICAL); body.addView(results);
        buildNavigation();
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                clear.setVisibility(s.length() == 0 ? View.GONE : View.VISIBLE);
                syncBackInterception();
                searchDebouncer.onQueryChanged(s);
            }
            public void afterTextChanged(Editable s) { }
        });
        reload();
    }

    private void buildNavigation() {
        LinearLayout nav = new LinearLayout(this); nav.setGravity(Gravity.CENTER_VERTICAL);
        nav.setPadding(dp(4), dp(6), dp(4), dp(6)); nav.setBackground(ToolUi.fill(surface, dp(22), Color.TRANSPARENT, 0));
        String[] labels = {SCOPE_HOME, SCOPE_CATEGORIES, SCOPE_FILES, SCOPE_SECURITY};
        String[] icons = {"home", "grid", "文件与存储", "安全与隐私"};
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i];
            String iconKey = icons[i];
            LinearLayout item = new LinearLayout(this); item.setOrientation(LinearLayout.VERTICAL); item.setGravity(Gravity.CENTER);
            ToolIconView iconView = new ToolIconView(this, iconKey, muted);
            item.addView(iconView, new LinearLayout.LayoutParams(-1, dp(23)));
            TextView caption = text(label, muted, 12, false); caption.setGravity(Gravity.CENTER); caption.setIncludeFontPadding(false);
            caption.setPadding(0, dp(4), 0, 0); item.addView(caption, new LinearLayout.LayoutParams(-1, -2));
            Drawable activeBg = ToolUi.ripple(this, tint(accent), dp(16), Color.TRANSPARENT, 0);
            Drawable inactiveBg = ToolUi.ripple(this, Color.TRANSPARENT, dp(16), Color.TRANSPARENT, 0);
            item.setBackground(inactiveBg);
            item.setFocusable(true); item.setContentDescription(label);
            item.setOnClickListener(v -> {
                hideKeyboard();
                if (search != null && search.length() > 0) search.setText("");
                if (SCOPE_CATEGORIES.equals(label) && SCOPE_CATEGORIES.equals(scope) && !ALL_CATEGORIES.equals(category)) {
                    category = ALL_CATEGORIES;
                }
                scope = label;
                renderNow();
                scrollToTop();
            });
            navigation.put(label, new NavHolder(label, item, iconView, caption, activeBg, inactiveBg));
            nav.addView(item, new LinearLayout.LayoutParams(0, dp(58), 1));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2); lp.setMargins(0, dp(6), 0, dp(8)); root.addView(nav, lp);
    }

    private void buildFilters() {
        filterLabels.clear();
        filterLabels.add(ALL_CATEGORIES);
        filterLabels.addAll(ToolCatalog.CATEGORIES);
        filterChips.clear();
        filterScroll = new HorizontalScrollView(this);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        for (String label : filterLabels) {
            TextView chip = text(label, muted, 14, false);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(15), dp(10), dp(15), dp(10));
            chip.setMinHeight(dp(48));
            chip.setFocusable(true);
            Drawable activeBg = ToolUi.ripple(this, accent, dp(16), Color.TRANSPARENT, 0);
            Drawable inactiveBg = ToolUi.ripple(this, surface, dp(16), Color.TRANSPARENT, 0);
            chip.setBackground(inactiveBg);
            chip.setOnClickListener(v -> { category = label; renderNow(); scrollToTop(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, dp(8), 0);
            chips.addView(chip, lp);
            filterChips.add(new ChipHolder(label, chip, activeBg, inactiveBg));
        }
        filterScroll.addView(chips);
        filters.addView(filterScroll);
        filters.setVisibility(View.GONE);
    }

    private void reload() {
        try { tools = ToolRegistry.load(this); renderNow(); }
        catch (Exception e) { fail(e); if (resultCount != null) resultCount.setText("工具目录暂时无法读取"); }
    }

    private void renderNow() {
        if (searchDebouncer != null) searchDebouncer.runNow();
        else render();
    }

    private void scrollToTop() {
        if (body != null && body.getParent() instanceof ScrollView) {
            ((ScrollView) body.getParent()).smoothScrollTo(0, 0);
        }
    }

    private void openCategory(String targetCategory) {
        String normalized = normalizeCategory(targetCategory);
        if (!ALL_CATEGORIES.equals(normalized)) {
            ToolRegistry.Entry singleTool = LauncherRouting.singleToolForCategory(tools, normalized);
            if (singleTool != null) {
                open(singleTool);
                return;
            }
        }
        scope = SCOPE_CATEGORIES;
        category = normalized;
        renderNow();
        scrollToTop();
    }

    private void updateHeaderAndNav(boolean searching, int visibleCount) {
        String headerKey = searching ? "search" : scope + "|" + (SCOPE_CATEGORIES.equals(scope) ? category : "");
        if (!Objects.equals(lastRenderedHeaderKey, headerKey)) {
            if (searching) {
                pageTitle.setText("全局搜索");
                pageHint.setText("支持标题、用途、别名与编号");
            } else if (SCOPE_HOME.equals(scope)) {
                pageTitle.setText("拾用");
                pageHint.setText("你的随身工具箱");
            } else if (SCOPE_CATEGORIES.equals(scope)) {
                if (ALL_CATEGORIES.equals(category)) {
                    pageTitle.setText("分类目录");
                    pageHint.setText("9 大场景分组 · 共 " + visibleCount + " 个工具");
                } else {
                    pageTitle.setText(category);
                    pageHint.setText("分类详情 · 点击下方切换或返回总览");
                }
            } else if (SCOPE_FILES.equals(scope)) {
                pageTitle.setText("文件与存储");
                pageHint.setText("双窗口管理、压缩提取与存储清理");
            } else {
                pageTitle.setText("安全与隐私");
                pageHint.setText("脱敏打码、密钥净化与本地加密");
            }
            for (NavHolder holder : navigation.values()) {
                boolean active = !searching && scope.equals(holder.key);
                holder.item.setSelected(active);
                holder.item.setBackground(active ? holder.activeBg : holder.inactiveBg);
                holder.icon.setIcon(navIconKey(holder.key), active ? accent : muted);
                holder.label.setTextColor(active ? accent : muted);
                holder.label.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            }
            lastRenderedHeaderKey = headerKey;
        }
        if (updateBtn != null) updateBtn.setVisibility(View.VISIBLE);
    }

    private static String navIconKey(String key) {
        if (SCOPE_HOME.equals(key)) return "home";
        if (SCOPE_CATEGORIES.equals(key)) return "grid";
        if (SCOPE_FILES.equals(key)) return "文件与存储";
        return "安全与隐私";
    }

    private void render() {
        if (results == null) return;
        String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        boolean searching = !query.isEmpty();

        List<ToolRegistry.Entry> visibleTools = new ArrayList<>();
        Map<String, List<ToolRegistry.Entry>> byCategory = new LinkedHashMap<>();
        for (String cat : ToolCatalog.CATEGORIES) byCategory.put(cat, new ArrayList<>());
        for (ToolRegistry.Entry e : tools) {
            if (!e.ready || !ToolCatalog.visible(e.id)) continue;
            visibleTools.add(e);
            List<ToolRegistry.Entry> bucket = byCategory.get(e.category);
            if (bucket != null) bucket.add(e);
        }

        updateHeaderAndNav(searching, visibleTools.size());
        if (proxyPanel != null) proxyPanel.setVisibility(!searching && SCOPE_HOME.equals(scope) ? View.VISIBLE : View.GONE);
        updateFilters(searching);

        cardPool.beginFrame();
        hubCardPool.beginFrame();
        rowPool.beginFrame();
        spacerPool.beginFrame();
        headingPool.beginFrame();
        hintPool.beginFrame();
        actionPool.beginFrame();
        desiredResults.clear();

        if (searching) {
            renderSearch(query);
        } else if (SCOPE_HOME.equals(scope)) {
            renderHome(visibleTools, byCategory);
        } else if (SCOPE_CATEGORIES.equals(scope)) {
            renderCategories(byCategory, visibleTools.size());
        } else if (SCOPE_FILES.equals(scope)) {
            renderFilesTab(byCategory.getOrDefault("文件与存储", Collections.emptyList()));
        } else {
            renderSecurityTab(byCategory.getOrDefault("安全与隐私", Collections.emptyList()));
        }

        reconcileChildren(results, desiredResults, null);
        cardPool.forEachUnused(h -> { h.entry = null; h.labsBadge.setVisibility(View.GONE); });
        hubCardPool.forEachUnused(h -> h.action = null);
        syncBackInterception();
    }

    private void renderSearch(String query) {
        boolean includeLabsInSearch = !ToolCatalog.ARCHIVED.isEmpty()
                && prefs != null && prefs.getBoolean(LabsSheet.PREF_SHOW_LABS_IN_SEARCH, false);
        List<ToolRegistry.Entry> filtered = new ArrayList<>();
        for (ToolRegistry.Entry e : tools) {
            if (!e.ready) continue;
            if (!ToolCatalog.visibleInSearch(e.id, includeLabsInSearch)) continue;
            if (e.searchText.contains(query)) filtered.add(e);
        }
        filtered.sort(Comparator.comparingInt((ToolRegistry.Entry e) -> ToolCatalog.order(e.category))
                .thenComparingInt(e -> isDirectMatch(e, query) ? 0 : 1)
                .thenComparingInt(e -> pinned.contains(ToolCatalog.canonicalId(e.id)) ? 0 : 1)
                .thenComparingInt(e -> ToolCatalog.isAlias(e.id) ? 1 : 0));
        resultCount.setText("找到 " + filtered.size() + " 个工具 · 搜索全部分类");
        if (filtered.isEmpty()) {
            section("没有找到匹配工具", "试试名称、用途或编号，例如：图片、录音、PDF、代理");
            desiredResults.add(acquireAction("清除搜索", () -> search.setText("")));
            return;
        }
        String current = "";
        List<ToolRegistry.Entry> group = new ArrayList<>();
        for (ToolRegistry.Entry e : filtered) {
            if (!e.category.equals(current)) {
                if (!group.isEmpty()) addGrid(group);
                group = new ArrayList<>();
                current = e.category;
                section(current, "");
            }
            group.add(e);
        }
        if (!group.isEmpty()) addGrid(group);
    }

    private void renderHome(List<ToolRegistry.Entry> visibleTools, Map<String, List<ToolRegistry.Entry>> byCategory) {
        resultCount.setText("快捷工作台与常用工具 · 长按卡片可置顶");

        section("快捷工作台", "");
        List<HubSpec> workbenches = Arrays.asList(
                new HubSpec("影音工作台", "影音工作台", "影音工作台",
                        byCategory.getOrDefault("影音工作台", Collections.emptyList()).size() + " 项",
                        previewNames(byCategory.get("影音工作台")),
                        () -> openCategory("影音工作台")),
                new HubSpec("图片处理", "图片处理", "图片处理",
                        byCategory.getOrDefault("图片处理", Collections.emptyList()).size() + " 项",
                        previewNames(byCategory.get("图片处理")),
                        () -> openCategory("图片处理")),
                new HubSpec("文档与 PDF", "文档与 PDF", "文档与 PDF",
                        byCategory.getOrDefault("文档与 PDF", Collections.emptyList()).size() + " 项",
                        previewNames(byCategory.get("文档与 PDF")),
                        () -> openCategory("文档与 PDF")),
                new HubSpec("安全与隐私", "安全与隐私", "安全与隐私",
                        byCategory.getOrDefault("安全与隐私", Collections.emptyList()).size() + " 项",
                        previewNames(byCategory.get("安全与隐私")),
                        () -> { scope = SCOPE_SECURITY; renderNow(); scrollToTop(); })
        );
        addWorkbenchStrip(workbenches);

        List<ToolRegistry.Entry> pinnedEntries = new ArrayList<>();
        List<ToolRegistry.Entry> recentEntries = new ArrayList<>();
        for (ToolRegistry.Entry e : tools) {
            if (!e.ready || ToolCatalog.isAlias(e.id)) continue;
            if (pinned.contains(e.id)) pinnedEntries.add(e);
            else if (recent.contains(e.id)) recentEntries.add(e);
        }
        recentEntries.sort(Comparator.comparingInt(e -> recent.indexOf(e.id)));

        if (pinnedEntries.isEmpty() && recentEntries.isEmpty()) {
            section("从这里开始", "用过的工具会自动出现在最近使用中");
            List<ToolRegistry.Entry> recommended = new ArrayList<>();
            for (String id : new String[]{"A03", "011", "051", "064"}) {
                for (ToolRegistry.Entry e : visibleTools) if (id.equals(e.id)) recommended.add(e);
            }
            addGrid(recommended);
            desiredResults.add(acquireAction("浏览 9 大分类目录", () -> {
                scope = SCOPE_CATEGORIES;
                category = ALL_CATEGORIES;
                renderNow();
                scrollToTop();
            }));
            return;
        }
        if (!pinnedEntries.isEmpty()) {
            section("常用置顶", "");
            addGrid(pinnedEntries);
        }
        if (!recentEntries.isEmpty()) {
            section("最近使用", "");
            addGrid(recentEntries);
        }
    }

    private void renderCategories(Map<String, List<ToolRegistry.Entry>> byCategory, int totalVisible) {
        if (ALL_CATEGORIES.equals(category)) {
            resultCount.setText("9 大分类目录 · 共 " + totalVisible + " 个工具");
            List<HubSpec> hubs = new ArrayList<>(ToolCatalog.CATEGORIES.size());
            for (String cat : ToolCatalog.CATEGORIES) {
                List<ToolRegistry.Entry> entries = byCategory.getOrDefault(cat, Collections.emptyList());
                hubs.add(new HubSpec(cat, cat, cat, entries.size() + " 项", previewNames(entries), () -> openCategory(cat)));
            }
            addHubGrid(hubs);
            return;
        }

        List<ToolRegistry.Entry> entries = new ArrayList<>(byCategory.getOrDefault(category, Collections.emptyList()));
        entries.sort(Comparator.comparingInt(e -> pinned.contains(e.id) ? 0 : 1));
        resultCount.setText(category + " · " + entries.size() + " 个工具");
        desiredResults.add(acquireAction("← 返回 9 大分类", () -> {
            category = ALL_CATEGORIES;
            renderNow();
            scrollToTop();
        }));
        if (entries.isEmpty()) {
            section("当前分类暂无可用工具", "");
            return;
        }
        addGrid(entries);
    }

    private void renderFilesTab(List<ToolRegistry.Entry> fileTools) {
        resultCount.setText("文件与存储 · 共 " + fileTools.size() + " 个工具");
        LauncherRouting.TabPlan plan = LauncherRouting.tabPlan(fileTools, LauncherRouting.FILES_HERO_ID);
        if (plan.hero != null) {
            ToolRegistry.Entry hero = plan.hero;
            addFullWidthHubCard(new HubSpec(
                    "文件与存储", "文件与存储", hero.name, "核心入口",
                    ToolDescriptions.get(hero),
                    () -> openId("M01")
            ));
        }

        if (!plan.gridTools.isEmpty()) {
            section("其他文件与存储工具", "");
            List<ToolRegistry.Entry> sorted = new ArrayList<>(plan.gridTools);
            sorted.sort(Comparator.comparingInt(e -> pinned.contains(e.id) ? 0 : 1));
            addGrid(sorted);
        }
    }

    private void renderSecurityTab(List<ToolRegistry.Entry> securityTools) {
        resultCount.setText("安全与隐私 · 共 " + securityTools.size() + " 个工具");
        LauncherRouting.TabPlan plan = LauncherRouting.tabPlan(securityTools, LauncherRouting.SECURITY_HERO_ID);
        if (plan.hero != null) {
            ToolRegistry.Entry hero = plan.hero;
            addFullWidthHubCard(new HubSpec(
                    "安全与隐私", "安全与隐私", hero.name, "PKV1 安全域",
                    ToolDescriptions.get(hero),
                    () -> openId("D06")
            ));
        }

        if (!plan.gridTools.isEmpty()) {
            section("其他安全与隐私工具", "离线本地处理，不上传敏感数据");
            List<ToolRegistry.Entry> sorted = new ArrayList<>(plan.gridTools);
            sorted.sort(Comparator.comparingInt(e -> pinned.contains(e.id) ? 0 : 1));
            addGrid(sorted);
        }
    }

    private String previewNames(List<ToolRegistry.Entry> entries) {
        if (entries == null || entries.isEmpty()) return "暂无工具";
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(3, entries.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(" · ");
            sb.append(entries.get(i).name);
        }
        return sb.toString();
    }

    private void updateFilters(boolean searching) {
        boolean visible = SCOPE_CATEGORIES.equals(scope) && !ALL_CATEGORIES.equals(category) && !searching;
        int targetVisibility = visible ? View.VISIBLE : View.GONE;
        if (filters.getVisibility() != targetVisibility) filters.setVisibility(targetVisibility);
        if (!visible) return;
        if (Objects.equals(lastRenderedCategory, category)) return;
        for (ChipHolder holder : filterChips) {
            boolean active = category.equals(holder.label);
            if (!holder.initialized || holder.active != active) {
                holder.initialized = true;
                holder.active = active;
                holder.view.setSelected(active);
                holder.view.setTextColor(active ? surface : muted);
                holder.view.setTypeface(active ? mediumTypeface : Typeface.DEFAULT);
                holder.view.setBackground(active ? holder.activeBg : holder.inactiveBg);
            }
            if (active) {
                holder.view.post(() -> filterScroll.scrollTo(Math.max(0, holder.view.getLeft() - dp(12)), 0));
            }
        }
        lastRenderedCategory = category;
    }

    private void section(String title, String subtitle) {
        TextView heading = headingPool.acquire();
        heading.setText(title);
        desiredResults.add(heading);
        if (!subtitle.isEmpty()) {
            TextView hint = hintPool.acquire();
            hint.setText(subtitle);
            desiredResults.add(hint);
        }
    }

    private void addFullWidthHubCard(HubSpec spec) {
        HubCardHolder holder = hubCardPool.acquire();
        bindHubCard(holder, spec);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(4), 0, dp(10));
        holder.card.setLayoutParams(lp);
        desiredResults.add(holder.card);
    }

    private void addHubGrid(List<HubSpec> specs) {
        for (int start = 0; start < specs.size(); start += columns) {
            RowHolder rowHolder = rowPool.acquire();
            rowSlots.clear();
            for (int column = 0; column < columns; column++) {
                if (start + column < specs.size()) {
                    HubCardHolder holder = hubCardPool.acquire();
                    bindHubCard(holder, specs.get(start + column));
                    rowSlots.add(holder.card);
                } else {
                    rowSlots.add(spacerPool.acquire());
                }
            }
            reconcileChildren(rowHolder.row, rowSlots, rowHolder.slotParams);
            desiredResults.add(rowHolder.row);
        }
    }

    private void addGrid(List<ToolRegistry.Entry> entries) {
        for (int start = 0; start < entries.size(); start += columns) {
            RowHolder rowHolder = rowPool.acquire();
            rowSlots.clear();
            for (int column = 0; column < columns; column++) {
                if (start + column < entries.size()) {
                    CardHolder cardHolder = cardPool.acquire();
                    bindCard(cardHolder, entries.get(start + column));
                    rowSlots.add(cardHolder.card);
                } else {
                    rowSlots.add(spacerPool.acquire());
                }
            }
            reconcileChildren(rowHolder.row, rowSlots, rowHolder.slotParams);
            desiredResults.add(rowHolder.row);
        }
    }

    private void reconcileChildren(LinearLayout container, List<View> desired, LinearLayout.LayoutParams[] slotParams) {
        for (int i = 0; i < desired.size(); i++) {
            View child = desired.get(i);
            LinearLayout.LayoutParams lp = slotParams != null ? slotParams[i] : null;
            if (i < container.getChildCount() && container.getChildAt(i) == child) {
                if (lp != null && child.getLayoutParams() != lp) child.setLayoutParams(lp);
                continue;
            }
            if (child.getParent() instanceof ViewGroup) {
                ((ViewGroup) child.getParent()).removeView(child);
            }
            if (lp != null) container.addView(child, i, lp);
            else container.addView(child, i);
        }
        while (container.getChildCount() > desired.size()) {
            container.removeViewAt(container.getChildCount() - 1);
        }
    }

    private TextView createSectionHeading() {
        TextView heading = text("", ink, 17, true);
        heading.setPadding(dp(2), dp(14), 0, dp(8));
        heading.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return heading;
    }

    private TextView createSectionHint() {
        TextView hint = text("", muted, 13, false);
        hint.setPadding(dp(2), 0, 0, dp(10));
        hint.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return hint;
    }

    private ActionHolder createActionHolder() {
        ActionHolder holder = new ActionHolder(actionText("", () -> { }));
        holder.view.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        holder.view.setOnClickListener(v -> { if (holder.action != null) holder.action.run(); });
        return holder;
    }

    private TextView acquireAction(String label, Runnable action) {
        ActionHolder holder = actionPool.acquire();
        holder.view.setText(label);
        holder.action = action;
        return holder.view;
    }

    private RowHolder createRowHolder() {
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        row.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams[] params = new LinearLayout.LayoutParams[columns];
        for (int column = 0; column < columns; column++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
            lp.setMargins(column == 0 ? 0 : dp(5), 0, column == columns - 1 ? 0 : dp(5), dp(10));
            params[column] = lp;
        }
        return new RowHolder(row, params);
    }

    private static boolean isDirectMatch(ToolRegistry.Entry e, String query) {
        return e.id.equalsIgnoreCase(query)
                || e.name.toLowerCase(Locale.ROOT).contains(query)
                || e.rawName.toLowerCase(Locale.ROOT).contains(query);
    }

    private void addWorkbenchStrip(List<HubSpec> specs) {
        if (workbenchStrip == null) {
            workbenchStrip = new HorizontalScrollView(this);
            workbenchStrip.setHorizontalScrollBarEnabled(false);
            workbenchStrip.setOverScrollMode(View.OVER_SCROLL_NEVER);
            workbenchRow = new LinearLayout(this);
            workbenchRow.setOrientation(LinearLayout.HORIZONTAL);
            workbenchRow.setGravity(Gravity.CENTER_VERTICAL);
            workbenchRow.setPadding(0, dp(2), 0, dp(6));
            workbenchStrip.addView(workbenchRow);
            LinearLayout.LayoutParams stripLp = new LinearLayout.LayoutParams(-1, -2);
            stripLp.setMargins(0, 0, 0, dp(4));
            workbenchStrip.setLayoutParams(stripLp);
        }
        while (workbenchChips.size() < specs.size()) {
            HubCardHolder chip = createWorkbenchChipHolder();
            workbenchChips.add(chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(48));
            lp.setMargins(0, 0, dp(8), 0);
            workbenchRow.addView(chip.card, lp);
        }
        for (int i = 0; i < workbenchChips.size(); i++) {
            HubCardHolder chip = workbenchChips.get(i);
            if (i < specs.size()) {
                HubSpec spec = specs.get(i);
                chip.card.setVisibility(View.VISIBLE);
                bindHubCard(chip, spec);
            } else {
                chip.card.setVisibility(View.GONE);
                chip.action = null;
            }
        }
        desiredResults.add(workbenchStrip);
    }

    private HubCardHolder createWorkbenchChipHolder() {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(10), dp(6), dp(12), dp(6));
        chip.setBackground(ToolUi.ripple(this, surface, dp(16), outline, dp(1)));
        chip.setElevation(dp(2));
        chip.setMinimumHeight(dp(48));
        chip.setFocusable(true);
        ToolIconView icon = new ToolIconView(this, "", accent);
        icon.setPadding(dp(5), dp(5), dp(5), dp(5));
        GradientDrawable iconBg = ToolUi.fill(tint(accent), dp(9), Color.TRANSPARENT, 0);
        icon.setBackground(iconBg);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(28), dp(28));
        iconLp.setMargins(0, 0, dp(8), 0);
        chip.addView(icon, iconLp);
        TextView title = text("", ink, 13.5f, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        chip.addView(title);
        TextView badge = text("", accent, 11.5f, true);
        badge.setSingleLine(true);
        badge.setPadding(dp(6), 0, 0, 0);
        chip.addView(badge);
        TextView preview = text("", muted, 11, false);
        preview.setVisibility(View.GONE);
        HubCardHolder holder = new HubCardHolder(chip, icon, iconBg, badge, title, preview);
        chip.setOnClickListener(v -> { if (holder.action != null) holder.action.run(); });
        return holder;
    }

    private HubCardHolder createHubCardHolder() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(ToolUi.ripple(this, surface, dp(20), outline, dp(1)));
        card.setElevation(dp(2));
        card.setMinimumHeight(dp(132));
        card.setFocusable(true);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ToolIconView icon = new ToolIconView(this, "", accent);
        icon.setPadding(dp(7), dp(7), dp(7), dp(7));
        GradientDrawable iconBg = ToolUi.fill(tint(accent), dp(12), Color.TRANSPARENT, 0);
        icon.setBackground(iconBg);
        top.addView(icon, new LinearLayout.LayoutParams(dp(38), dp(38)));
        TextView badge = text("", accent, 12, true);
        badge.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        badge.setPadding(dp(8), 0, dp(2), 0);
        top.addView(badge, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(top);
        TextView title = text("", ink, 16, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(0, dp(10), 0, dp(4));
        card.addView(title);
        TextView preview = text("", muted, 12, false);
        preview.setMaxLines(2);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        preview.setLineSpacing(dp(2), 1);
        card.addView(preview);
        HubCardHolder holder = new HubCardHolder(card, icon, iconBg, badge, title, preview);
        card.setOnClickListener(v -> { if (holder.action != null) holder.action.run(); });
        return holder;
    }

    private void bindHubCard(HubCardHolder holder, HubSpec spec) {
        holder.action = spec.action;
        int color = categoryColor(spec.categoryKey);
        holder.icon.setIcon(spec.iconKey, color);
        int tintColor = tint(color);
        if (!holder.tintInitialized || holder.lastTintColor != tintColor) {
            holder.tintInitialized = true;
            holder.lastTintColor = tintColor;
            holder.iconBg.setColor(tintColor);
        }
        holder.badge.setText(spec.badge);
        holder.badge.setTextColor(color);
        holder.title.setText(spec.title);
        holder.preview.setText(spec.preview);
        holder.card.setContentDescription(spec.title + "，" + spec.badge + "，" + spec.preview);
    }

    private CardHolder createCardHolder() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(ToolUi.ripple(this, surface, dp(20), outline, dp(1)));
        card.setElevation(dp(2));
        card.setMinimumHeight(dp(132));
        card.setFocusable(true);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ToolIconView icon = new ToolIconView(this, "", accent);
        icon.setPadding(dp(7), dp(7), dp(7), dp(7));
        GradientDrawable iconBg = ToolUi.fill(tint(accent), dp(12), Color.TRANSPARENT, 0);
        icon.setBackground(iconBg);
        top.addView(icon, new LinearLayout.LayoutParams(dp(38), dp(38)));
        View topSpacer = new View(this);
        top.addView(topSpacer, new LinearLayout.LayoutParams(0, 0, 1));
        TextView labsBadge = text("实验室", muted, 10f, true);
        labsBadge.setSingleLine(true);
        labsBadge.setIncludeFontPadding(false);
        labsBadge.setPadding(dp(5), dp(2), dp(5), dp(2));
        labsBadge.setBackground(ToolUi.fill(tint(muted), dp(8), outline, dp(1)));
        labsBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        labsBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams labsLp = new LinearLayout.LayoutParams(-2, -2);
        labsLp.setMargins(dp(2), 0, 0, 0);
        top.addView(labsBadge, labsLp);
        TextView star = text("⋯", accent, 15, false);
        star.setGravity(Gravity.CENTER);
        star.setSingleLine(true);
        star.setMinWidth(dp(48));
        star.setMinHeight(dp(48));
        ToolUi.touch(star, dp(48));
        star.setPadding(0, 0, 0, 0);
        star.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        top.addView(star, new LinearLayout.LayoutParams(dp(48), dp(48)));
        card.addView(top);
        TextView name = text("", ink, 16, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setPadding(0, dp(10), 0, dp(4));
        card.addView(name);
        TextView detail = text("", muted, 12, false);
        detail.setMaxLines(2);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        detail.setLineSpacing(dp(2), 1);
        card.addView(detail);
        CardHolder holder = new CardHolder(card, icon, iconBg, labsBadge, star, name, detail);
        star.setOnClickListener(v -> { if (holder.entry != null) toolOptions(holder.entry); });
        card.setOnClickListener(v -> { if (holder.entry != null) open(holder.entry); });
        card.setOnLongClickListener(v -> {
            if (holder.entry == null) return true;
            String pinId = ToolCatalog.canonicalId(holder.entry.id);
            boolean added = pinned.add(pinId); if (!added) pinned.remove(pinId);
            prefs.edit().putStringSet("pinned", new HashSet<>(pinned)).apply();
            Toast.makeText(this, added ? "已置顶到常用" : "已取消置顶", Toast.LENGTH_SHORT).show(); renderNow(); return true;
        });
        return holder;
    }

    private void bindCard(CardHolder holder, ToolRegistry.Entry e) {
        holder.entry = e;
        int color = categoryColor(e.category);
        holder.icon.setIcon(ToolIconView.iconKeyFor(e.id, e.category), color);
        int tintColor = tint(color);
        if (!holder.tintInitialized || holder.lastTintColor != tintColor) {
            holder.tintInitialized = true;
            holder.lastTintColor = tintColor;
            holder.iconBg.setColor(tintColor);
        }
        boolean isArchived = ToolCatalog.archived(e.id);
        holder.labsBadge.setVisibility(isArchived ? View.VISIBLE : View.GONE);
        boolean isPinned = pinned.contains(ToolCatalog.canonicalId(e.id));
        holder.star.setText(isPinned ? "★⋯" : "⋯");
        holder.star.setContentDescription(e.name + "更多操作，置顶或添加桌面快捷方式");
        holder.name.setText(e.name);
        String desc = ToolDescriptions.get(e);
        if (ToolCatalog.isAlias(e.id)) {
            String parentName = ToolCatalog.name(ToolCatalog.canonicalId(e.id), "");
            if (!parentName.isEmpty() && !parentName.equals(e.name)) {
                desc = parentName + " · " + desc;
            }
        }
        holder.detail.setText(desc);
        holder.card.setContentDescription(e.name + "，" + desc
                + (isArchived ? "，实验室工具" : "")
                + (isPinned ? "，已置顶" : "")
                + "，长按切换置顶");
    }

    private void toolOptions(ToolRegistry.Entry entry) {
        String pinId = ToolCatalog.canonicalId(entry.id);
        new android.app.AlertDialog.Builder(this).setTitle(entry.name)
                .setItems(new String[]{pinned.contains(pinId) ? "取消置顶" : "置顶到常用", "添加桌面快捷方式"}, (dialog, which) -> {
                    if (which == 1) { pinToLauncher(entry); return; }
                    if (!pinned.add(pinId)) pinned.remove(pinId);
                    prefs.edit().putStringSet("pinned", new HashSet<>(pinned)).apply(); renderNow();
                }).setNegativeButton("关闭", null).show();
    }

    private void pinToLauncher(ToolRegistry.Entry entry) {
        android.content.pm.ShortcutManager manager = getSystemService(android.content.pm.ShortcutManager.class);
        if (manager == null || !manager.isRequestPinShortcutSupported()) {
            Toast.makeText(this, "当前桌面不支持添加快捷方式，可继续使用应用内置顶", Toast.LENGTH_LONG).show(); return;
        }
        try {
            Intent intent = new Intent(this, MainActivity.class).setAction("cn.xianhua.pocketkit.OPEN_TOOL")
                    .putExtra("tool_id", entry.id);
            android.content.pm.ShortcutInfo shortcut = new android.content.pm.ShortcutInfo.Builder(this, "tool-" + entry.id)
                    .setShortLabel(entry.name).setLongLabel(entry.name)
                    .setIcon(android.graphics.drawable.Icon.createWithResource(this, getApplicationInfo().icon))
                    .setIntent(intent).build();
            boolean requested = manager.requestPinShortcut(shortcut, null);
            Toast.makeText(this, requested ? "已请求添加，请按桌面提示确认" : "桌面没有接受请求", Toast.LENGTH_LONG).show();
        } catch (Exception error) { fail(error); }
    }

    private int categoryColor(String group) {
        int[] light = {0xFF087F92, 0xFF7353B7, 0xFF3269B5, 0xFF167E72, 0xFF937326, 0xFFB05351, 0xFF8A5797, 0xFF4C7190, 0xFF346DA8};
        int[] night = {0xFF7CD6DF, 0xFFC5ADF4, 0xFF9BBCFF, 0xFF87D9CA, 0xFFE5C884, 0xFFFFB2AD, 0xFFDEA9E7, 0xFFAACDEB, 0xFF9ACBFF};
        int index = ToolCatalog.order(group);
        return (dark ? night : light)[Math.min(index, light.length - 1)];
    }

    private int tint(int color) {
        float weight = dark ? .13f : .09f;
        return Color.rgb(Math.round(Color.red(surface)*(1-weight)+Color.red(color)*weight), Math.round(Color.green(surface)*(1-weight)+Color.green(color)*weight), Math.round(Color.blue(surface)*(1-weight)+Color.blue(color)*weight));
    }

    private TextView text(String value, int color, float size, boolean bold) {
        TextView v = new TextView(this); v.setText(value); ToolUi.text(v, color, size);
        if (bold) v.setTypeface(mediumTypeface != null ? mediumTypeface : Typeface.create("sans-serif-medium", Typeface.NORMAL)); return v;
    }

    private TextView actionText(String label, Runnable action) {
        TextView v = text(label, accent, 14, true); v.setPadding(dp(4), dp(10), dp(4), dp(10)); v.setMinHeight(dp(48)); v.setGravity(Gravity.CENTER_VERTICAL);
        v.setFocusable(true); v.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0)); v.setOnClickListener(view -> action.run()); return v;
    }

    private void hideKeyboard() {
        search.clearFocus(); InputMethodManager keyboard = (InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    private void openLabs() {
        if (ToolCatalog.ARCHIVED.isEmpty()) return;
        new LabsSheet(this, prefs, tools, ink, muted, surface, accent, new LabsSheet.Listener() {
            @Override public void onOpenArchivedTool(ToolRegistry.Entry entry) { open(entry); }
            @Override public void onShowInSearchChanged(boolean enabled) { renderNow(); }
        }).show();
    }

    private void openId(String id) {
        if (id == null || id.isEmpty()) return;
        String canonical = ToolCatalog.canonicalId(id);
        String launchId = ToolCatalog.resolveLaunchToolId(id);
        ToolRegistry.Entry target = findEntry(launchId);
        if (target == null) target = findEntry(canonical);
        if (target != null) { open(target, canonical); return; }
        RetiredToolNotice.Entry retired = RetiredToolNotice.get(id);
        if (retired == null && !canonical.equals(id)) retired = RetiredToolNotice.get(canonical);
        if (retired != null) {
            showRetiredToolNotice(retired);
            return;
        }
        Toast.makeText(this, "工具暂不可用，请重新打开应用后重试", Toast.LENGTH_SHORT).show();
    }

    private void showRetiredToolNotice(RetiredToolNotice.Entry notice) {
        if (notice == null || isFinishing() || isDestroyed()) return;
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this)
                .setTitle(notice.title + "（已下线）")
                .setMessage(notice.dialogMessage());
        ToolRegistry.Entry suggested = notice.hasSuggestedTool() ? findEntry(notice.suggestedToolId) : null;
        if (suggested != null) {
            builder.setPositiveButton("打开" + suggested.name, (dialog, which) -> open(suggested));
            builder.setNegativeButton("知道了", null);
        } else {
            builder.setPositiveButton("知道了", null);
        }
        if (hasSavedToolRef(notice.id)) {
            builder.setNeutralButton("从首页移除记录", (dialog, which) -> removeSavedToolRef(notice.id));
        }
        builder.show();
    }

    private boolean hasSavedToolRef(String id) {
        if (id == null || id.isEmpty()) return false;
        if ((pinned != null && pinned.contains(id)) || recent.contains(id)) return true;
        if (prefs == null) return false;
        if (prefs.getStringSet("pinned", Collections.emptySet()).contains(id)) return true;
        for (String item : prefs.getString("recent", "").split(",")) {
            if (id.equals(item.trim())) return true;
        }
        return false;
    }

    private void removeSavedToolRef(String id) {
        if (id == null || id.isEmpty()) return;
        boolean removedPin = pinned != null && pinned.remove(id);
        boolean removedRecent = recent.remove(id);
        if (prefs != null) {
            Set<String> savedPinned = new HashSet<>(prefs.getStringSet("pinned", Collections.emptySet()));
            if (savedPinned.remove(id)) removedPin = true;
            List<String> savedRecent = new ArrayList<>();
            for (String item : prefs.getString("recent", "").split(",")) {
                String trimmed = item.trim();
                if (trimmed.isEmpty()) continue;
                if (id.equals(trimmed)) {
                    removedRecent = true;
                } else if (!savedRecent.contains(trimmed)) {
                    savedRecent.add(trimmed);
                }
            }
            SharedPreferences.Editor editor = prefs.edit();
            if (removedPin) editor.putStringSet("pinned", savedPinned);
            if (removedRecent) editor.putString("recent", String.join(",", savedRecent));
            if (removedPin || removedRecent) editor.apply();
        }
        if (removedPin || removedRecent) {
            Toast.makeText(this, "已从首页常用与最近记录中移除", Toast.LENGTH_SHORT).show();
            renderNow();
        }
    }
    private ToolRegistry.Entry findEntry(String id) {
        for (ToolRegistry.Entry e : tools) {
            if (id.equals(e.id)) return e;
        }
        return null;
    }
    private void open(ToolRegistry.Entry e) {
        open(e, ToolCatalog.canonicalId(e.id));
    }
    private void open(ToolRegistry.Entry e, String canonicalId) {
        if (!e.ensureReady()) {
            String message = e.limitation == null || e.limitation.trim().isEmpty() ? "该功能尚未接通，暂不可用。" : e.limitation;
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            render();
            return;
        }
        try {
            hideKeyboard();
            String displayTitle = ToolCatalog.name(canonicalId, e.name);
            startActivity(new Intent(this, e.activityClass())
                    .putExtra("tool_id", e.id)
                    .putExtra("title", displayTitle)
                    .putExtra(WorkbenchTabBar.EXTRA_ANCHOR, canonicalId));
            recent.remove(canonicalId); recent.add(0, canonicalId); if (recent.size() > 20) recent.remove(recent.size() - 1);
            recentsDirty = true;
            prefs.edit().putString("recent", String.join(",", recent)).apply();
        } catch (Exception ex) { fail(ex); }
    }

    @Override protected void onStart() {
        super.onStart();
        backSyncActive = true;
        syncBackInterception();
    }

    @Override protected void onStop() {
        backSyncActive = false;
        backHandle = PredictiveBackBridge.unregister(backHandle);
        super.onStop();
    }

    private boolean shouldInterceptBack() {
        if (search != null && search.length() > 0) return true;
        if (SCOPE_CATEGORIES.equals(scope) && !ALL_CATEGORIES.equals(category)) return true;
        return !SCOPE_HOME.equals(scope);
    }

    private void syncBackInterception() {
        boolean intercept = backSyncActive && !isFinishing() && !isDestroyed() && shouldInterceptBack();
        backHandle = PredictiveBackBridge.sync(this, backHandle, intercept, this::onPredictiveBackInvoked);
    }

    private void onPredictiveBackInvoked() {
        if (!handleBackNavigation()) {
            finish();
        }
    }

    private boolean handleBackNavigation() {
        if (search != null && search.length() > 0) {
            search.setText("");
            syncBackInterception();
            return true;
        }
        if (SCOPE_CATEGORIES.equals(scope) && !ALL_CATEGORIES.equals(category)) {
            category = ALL_CATEGORIES;
            renderNow();
            scrollToTop();
            syncBackInterception();
            return true;
        }
        if (!SCOPE_HOME.equals(scope)) {
            scope = SCOPE_HOME;
            renderNow();
            scrollToTop();
            syncBackInterception();
            return true;
        }
        return false;
    }

    @SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (!handleBackNavigation()) {
            super.onBackPressed();
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putString("scope", scope); out.putString("category", category); out.putString("query", search == null ? "" : search.getText().toString()); super.onSaveInstanceState(out);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == cn.xianhua.pocketkit.proxy.ProxyQuickPanel.REQ_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) cn.xianhua.pocketkit.proxy.PocketVpnService.start(this);
            else {
                cn.xianhua.pocketkit.proxy.ProxyState state = cn.xianhua.pocketkit.proxy.ProxyState.get();
                state.setError("已取消 VPN 授权，未连接");
                state.refreshStatus();
                if (results != null) reload();
            }
        }
    }

    private void syncUserLists() {
        if (prefs == null) return;
        Set<String> nextPinned = new HashSet<>();
        for (String id : prefs.getStringSet("pinned", Collections.emptySet())) nextPinned.add(ToolCatalog.canonicalId(id));
        List<String> nextRecent = new ArrayList<>();
        for (String id : prefs.getString("recent", "").split(",")) {
            String canonical = ToolCatalog.canonicalId(id);
            if (!canonical.isEmpty() && !nextRecent.contains(canonical)) nextRecent.add(canonical);
        }
        boolean changed = recentsDirty || !Objects.equals(pinned, nextPinned) || !Objects.equals(recent, nextRecent);
        recentsDirty = false;
        pinned = nextPinned;
        recent.clear();
        recent.addAll(nextRecent);
        if (changed) renderNow();
    }

    @Override protected void onResume() {
        super.onResume();
        if (results != null) {
            if (tools.isEmpty()) reload();
            else syncUserLists();
        }
    }

    @Override protected void onDestroy() {
        if (searchDebouncer != null) searchDebouncer.cancel();
        super.onDestroy();
    }
}
