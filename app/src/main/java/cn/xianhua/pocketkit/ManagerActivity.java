package cn.xianhua.pocketkit;

import android.annotation.SuppressLint;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import cn.xianhua.pocketkit.manager.ArchiveVfs;
import cn.xianhua.pocketkit.manager.BookmarkHistoryManager;
import cn.xianhua.pocketkit.manager.NodeMtSource;
import cn.xianhua.pocketkit.manager.PaneState;
import cn.xianhua.pocketkit.manager.PaneViewController;
import cn.xianhua.pocketkit.manager.PropertiesHashDialog;
import cn.xianhua.pocketkit.manager.SearchSelectController;
import cn.xianhua.pocketkit.manager.TransferDialog;
import cn.xianhua.pocketkit.mtkit.MtKit;
import cn.xianhua.pocketkit.mtkit.MtSource;
import java.io.*;
import java.util.*;
import org.json.*;

/**
 * 原生 MT 风格双窗口文件管理器。独立纯 Java 实现，支持双窗高效协同、压缩包免解压虚拟浏览与直操、
 * APK/AXML 透视、代码与十六进制编辑、Myers 差异对比、递归搜索及远程协议接入。
 */
public final class ManagerActivity extends BaseToolActivity {
    private ManagerStore store;
    private final PaneState[] panes = new PaneState[2];
    private PaneViewController paneController;
    private BookmarkHistoryManager bookmarkManager;
    private SearchSelectController searchSelect;

    private int active = 0, pickPane = 0, pendingLocalPane = -1;
    private boolean busy = false;
    private boolean backSyncActive = false;
    private PredictiveBackBridge.Handle backHandle = PredictiveBackBridge.Handle.NOOP;
    private TextView status;
    private LinearLayout filterRow;
    private EditText filter;
    private Button copyActionBtn, moveActionBtn, deleteActionBtn, packActionBtn, diffActionBtn;
    private ManagerStore.Node diffFirst;
    private String pendingMode = "";
    private final List<ManagerStore.Node> incoming = new ArrayList<>();
    private ManagerStore.Node pendingIncomingTarget;
    private cn.xianhua.pocketkit.remote.RemotePanel remotePanel;
    private final List<Button> controls = new ArrayList<>();
    private static final int TREE = 710, FILE = 711;

    public static boolean supports(String id) {
        return Arrays.asList("M01", "M02", "M03", "M04", "M05", "M06").contains(id);
    }

    public static String limitation(String id) {
        return "双窗支持本地存储、SAF（云盘/Termux）与免解压 ZIP 增删改提取及 7z/RAR/TAR 浏览；远程支持 SFTP/SMB/FTP/WebDAV；不绕过其他应用私有目录权限。";
    }

    static String resolveTitle(boolean locating, String passedTitle) {
        if (locating || passedTitle == null || passedTitle.trim().isEmpty()) {
            return locating?"定位文件位置":"管理器";
        }
        return passedTitle;
    }

    @Override
    protected void onCreate(Bundle state) {
        // 外部调用不可通过 extras 劫持工具选择器或私有路径
        boolean locating=Intent.ACTION_VIEW.equals(getIntent().getAction());
        if (!getPackageName().equals(getCallingPackage()) && (locating || Intent.ACTION_SEND.equals(getIntent().getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(getIntent().getAction()))) {
            getIntent().removeExtra("tool_id");
        }
        // VIEW 仅来自「定位文件位置」别名入口，标题诚实反映定位语义；工作台切换传入的标题予以保留
        getIntent().putExtra("title", resolveTitle(locating, getIntent().getStringExtra("title")));
        if (locating) getIntent().putExtra(WorkbenchTabBar.EXTRA_HIDE_TABS, true);
        if (!getIntent().hasExtra("tool_id")) getIntent().putExtra("tool_id", "M01");

        super.onCreate(state);
        store = new ManagerStore(this);
        bookmarkManager = new BookmarkHistoryManager(this, getPreferences(0), store, ink, muted, surface, accent);
        searchSelect = new SearchSelectController(this, store, ink, muted, accent,
                new SearchSelectController.HostCallback() {
                    @Override
                    public void onSelectionChanged() {
                        render();
                    }

                    @Override
                    public void onLocateSearchResult(ManagerStore.Node dir, ManagerStore.Node file) {
                        navigateAndHighlight(active, dir, file);
                    }
                });
        paneController = new PaneViewController(this, ink, muted, surface, accent, dark,
                new PaneViewController.PaneActions() {
                    @Override
                    public void onActivatePane(int paneIndex) {
                        if (!busy) {
                            active = paneIndex;
                            render();
                        }
                    }

                    @Override
                    public void onOpenSources(int paneIndex) {
                        if (!busy) sources(paneIndex);
                    }

                    @Override
                    public void onGoUp(int paneIndex) {
                        if (!busy) up(paneIndex);
                    }

                    @Override
                    public void onSyncOpposite(int paneIndex) {
                        if (!busy) syncOppositePane(paneIndex);
                    }

                    @Override
                    public void onBreadcrumbNavigate(int paneIndex, ManagerStore.Node ancestor) {
                        if (!busy) navigate(paneIndex, ancestor);
                    }

                    @Override
                    public void onJumpManualLocalPath(int paneIndex, File dir) {
                        if (!busy) navigateToLocalFileDir(paneIndex, dir);
                    }

                    @Override
                    public void onIconClick(int paneIndex, int position, ManagerStore.Node node) {
                        if (busy || node == null) return;
                        active = paneIndex;
                        toggle(panes[paneIndex], node);
                    }

                    @Override
                    public void onBodyClick(int paneIndex, int position, ManagerStore.Node node) {
                        if (busy || node == null) return;
                        active = paneIndex;
                        syncBackInterception();
                        PaneState p = panes[paneIndex];
                        if (!p.selected.isEmpty()) {
                            toggle(p, node);
                            return;
                        }
                        if (node.directory) {
                            navigate(paneIndex, node);
                        } else {
                            onSingleFileTap(node, paneIndex);
                        }
                    }

                    @Override
                    public void onItemLongClick(int paneIndex, int position, ManagerStore.Node node) {
                        if (busy || node == null) return;
                        active = paneIndex;
                        render();
                        menu(node, paneIndex);
                    }
                });

        // 替换 BaseToolActivity 默认滚动体为全高双窗工作区
        root.removeViewAt(1);
        LinearLayout area = new LinearLayout(this);
        area.setOrientation(LinearLayout.VERTICAL);
        root.addView(area, new LinearLayout.LayoutParams(-1, 0, 1));

        // 顶部紧凑状态提示条
        status = new TextView(this);
        ToolUi.text(status, muted, 12.5f);
        status.setPadding(dp(4), dp(3), dp(4), dp(3));
        status.setMaxLines(2);
        area.addView(status);

        // 按需展开的当前窗即时过滤栏（默认折叠释放列表视野）
        filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
        filterRow.setVisibility(View.GONE);
        filter = new EditText(this);
        filter.setHint("即时筛选激活窗口文件名…");
        ToolUi.text(filter, ink, 13.5f);
        filter.setSingleLine(true);
        filterRow.addView(filter, new LinearLayout.LayoutParams(0, dp(48), 1f));
        Button clearFilterBtn = new Button(this);
        clearFilterBtn.setText("收起");
        clearFilterBtn.setAllCaps(false);
        ToolUi.text(clearFilterBtn, accent, 12.5f);
        clearFilterBtn.setOnClickListener(v -> {
            filter.setText("");
            filterRow.setVisibility(View.GONE);
        });
        filterRow.addView(clearFilterBtn);
        area.addView(filterRow, new LinearLayout.LayoutParams(-1, -2));

        // 左右双窗口主体
        LinearLayout columns = new LinearLayout(this);
        columns.setOrientation(LinearLayout.HORIZONTAL);
        area.addView(columns, new LinearLayout.LayoutParams(-1, 0, 1));
        for (int i = 0; i < 2; i++) {
            PaneState p = new PaneState(i);
            panes[i] = p;
            LinearLayout col = paneController.createPaneColumn(p, controls);
            columns.addView(col, new LinearLayout.LayoutParams(0, -1, 1));
            if (i == 0) {
                View divider = new View(this);
                divider.setBackgroundColor(Color.argb(dark ? 60 : 36, 128, 128, 128));
                columns.addView(divider, new LinearLayout.LayoutParams(Math.max(1, dp(1)), -1));
            }
        }

        // 底部 MT 经典快捷操作栏（横向可滚，根据双窗所在普通目录/ZIP 虚拟目录智能切换文案）
        View bottomSep = new View(this);
        bottomSep.setBackgroundColor(Color.argb(dark ? 70 : 40, 128, 128, 128));
        area.addView(bottomSep, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));

        HorizontalScrollView actionsScroll = new HorizontalScrollView(this);
        actionsScroll.setHorizontalScrollBarEnabled(false);
        actionsScroll.setBackgroundColor(surface);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(4), dp(2), dp(4), dp(2));
        actionsScroll.addView(row);
        area.addView(actionsScroll);

        copyActionBtn = small(row, "复制▸对侧", () -> transfer(false));
        moveActionBtn = small(row, "移动▸对侧", () -> transfer(true));
        small(row, "新建", this::create);
        small(row, "重命名", this::renameSelected);
        deleteActionBtn = small(row, "删除", this::deleteSelection);
        packActionBtn = small(row, "打包ZIP", this::packSelectionDialog);
        diffActionBtn = small(row, "对比", this::smartDiffAction);
        small(row, "选择", () -> searchSelect.showSelectMenu(panes[active]));
        small(row, "搜索", this::showSearchOrFilterMenu);
        small(row, "排序", this::showSortAndViewMenu);
        small(row, "刷新", this::refresh);
        small(row, "更多工具", this::toolsMenu);

        filter.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) { render(); }
            @Override public void afterTextChanged(Editable e) {}
        });

        status.setText("点左侧图标快选 · 点文件名直入 · 长按菜单 · 支持 ZIP 免解压直操");
        job(() -> {
            for (int i = 0; i < 2; i++) {
                String saved = state == null ? getPreferences(0).getString("pane" + i, "") : state.getString("pane" + i, "");
                try {
                    panes[i].dir = restoreLocation(saved);
                    panes[i].nodes = store.list(panes[i].dir);
                } catch (Exception e) {
                    panes[i].dir = store.local(defaultLocalDirectory());
                    panes[i].nodes = store.list(panes[i].dir);
                }
            }
        }, () -> {
            render();
            if (!hasLocalStorageAccess()) {
                status.setText("当前位于应用专用外部目录；要浏览共享存储，请点‘位置 → 本地共享存储’授权\n路径：" + defaultLocalDirectory());
            }
            queueIncoming(getIntent());
            if (state == null && !isIncoming(getIntent())) launchShortcut();
        });
    }

    private Button small(LinearLayout row, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        ToolUi.text(b, accent, 12.5f);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(9), dp(2), dp(9), dp(2));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(8), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> {
            if (!busy) {
                try {
                    action.run();
                } catch (Exception e) {
                    error(e);
                }
            }
        });
        row.addView(b);
        controls.add(b);
        return b;
    }

    private void toggle(PaneState p, ManagerStore.Node n) {
        if (!p.selected.add(n.location())) p.selected.remove(n.location());
        render();
    }

    private void render() {
        if (panes[0] == null || panes[1] == null) return;
        String q = filter == null ? "" : filter.getText().toString();
        for (int i = 0; i < 2; i++) {
            PaneState p = panes[i];
            if (p.dir == null) continue;
            p.rebuildVisible(i == active ? q : "");
            paneController.renderPaneHeader(p, i == active);
            p.adapter.notifyDataSetChanged();
        }
        updateContextActionLabels();
        syncBackInterception();
    }

    /** 根据左右窗口所处模式（普通目录 vs 可写 ZIP vs 只读归档）自动更新底部快捷栏语义文案 */
    private void updateContextActionLabels() {
        PaneState cur = panes[active];
        PaneState opp = panes[1 - active];
        if (cur == null || cur.dir == null || opp == null || opp.dir == null) return;
        boolean curInArchive = cur.dir.archive != null;
        boolean oppInWritableZip = opp.dir.archive != null && opp.dir.archiveWritable && !opp.dir.archiveLibarchive;

        if (copyActionBtn != null) {
            if (oppInWritableZip) {
                copyActionBtn.setText("添加▸ZIP");
            } else if (curInArchive) {
                copyActionBtn.setText("提取▸对侧");
            } else {
                copyActionBtn.setText("复制▸对侧");
            }
        }
        if (moveActionBtn != null) {
            moveActionBtn.setEnabled(!curInArchive && !oppInWritableZip && !busy);
            moveActionBtn.setAlpha((curInArchive || oppInWritableZip) ? 0.4f : 1f);
        }
        if (deleteActionBtn != null) {
            boolean canDel = !curInArchive || (cur.dir.archiveWritable && !cur.dir.archiveLibarchive);
            deleteActionBtn.setEnabled(canDel && !busy);
            deleteActionBtn.setAlpha(canDel ? 1f : 0.4f);
        }
        if (packActionBtn != null) {
            boolean canPack = opp.dir.archive == null || cur.dir.archive == null;
            packActionBtn.setEnabled(canPack && !busy);
            packActionBtn.setAlpha(canPack ? 1f : 0.4f);
        }
    }

    private void setBusy(boolean value) {
        busy = value;
        syncBackInterception();
    }

    private void job(Work work, Runnable done) {
        if (busy) return;
        setBusy(true);
        status.setText("正在处理…请保持管理器打开");
        for (Button b : controls) b.setEnabled(false);
        workers.execute(() -> {
            Exception failure = null;
            try {
                work.run();
            } catch (Exception e) {
                failure = e;
            }
            final Exception error = failure;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                setBusy(false);
                for (Button b : controls) b.setEnabled(true);
                updateContextActionLabels();
                status.setText(error == null
                        ? "就绪 · 点图标多选 · 点文件名直入 · 长按菜单"
                        : "未完成 · " + ManagerAlgorithms.errorCategory(error) + "：" + error.getMessage());
                if (error != null) error(error);
                else if (done != null) done.run();
                if (deferredIncoming != null) drainIncoming();
            });
        });
    }

    private Intent deferredIncoming;

    /**
     * 当已有管理器实例被复用承接新的外部定位/分享意图时，绝不丢弃请求。
     */
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        setIntent(intent);
        queueIncoming(intent);
    }

    private static boolean isIncoming(Intent intent) {
        if (intent == null) return false;
        String action = intent.getAction();
        return Intent.ACTION_VIEW.equals(action) || Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action);
    }

    private void queueIncoming(Intent intent) {
        if (!isIncoming(intent)) return;
        deferredIncoming = intent;
        if (busy) status.setText("正在处理…下一条定位请求会在当前操作结束后开始");
        else drainIncoming();
    }

    private void drainIncoming() {
        Intent pending = deferredIncoming;
        if (pending == null || busy || isFinishing() || isDestroyed()) return;
        deferredIncoming = null;
        handleIncoming(pending);
    }

    @Override
    protected void onStart() {
        super.onStart();
        backSyncActive = true;
        syncBackInterception();
    }

    @Override
    protected void onStop() {
        backSyncActive = false;
        backHandle = PredictiveBackBridge.unregister(backHandle);
        super.onStop();
    }

    private boolean shouldInterceptBack() {
        if (busy) return true;
        PaneState p = active >= 0 && active < panes.length ? panes[active] : null;
        return p != null && ((p.dir != null && p.dir.parent != null) || !p.backStack.isEmpty());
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
        if (busy) {
            finish();
            return true;
        }
        PaneState p = active >= 0 && active < panes.length ? panes[active] : null;
        if (p != null && p.dir != null && p.dir.parent != null) {
            up(active);
            return true;
        }
        if (p != null && !p.backStack.isEmpty()) {
            ManagerStore.Node prev = p.backStack.pop();
            p.forwardStack.push(p.dir);
            navigateWithoutPush(active, prev);
            return true;
        }
        return false;
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        if (!handleBackNavigation()) {
            super.onBackPressed();
        }
    }

    private boolean closing;

    @Override
    public void finish() {
        if (busy && !closing) {
            new AlertDialog.Builder(this)
                    .setTitle("操作仍在进行")
                    .setMessage("退出会中断当前操作，已完成的项目会保留。请勿在移动时同时从其他应用修改源目录。")
                    .setPositiveButton("停止并退出", (d, w) -> {
                        closing = true;
                        super.finish();
                    })
                    .setNegativeButton("继续等待", null)
                    .show();
        } else {
            super.finish();
        }
    }

    private void error(Throwable e) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle("操作未完成 · " + ManagerAlgorithms.errorCategory(e))
                .setMessage(e.getMessage() == null ? e.toString() : e.getMessage())
                .setPositiveButton("知道了", null)
                .show();
    }

    private void navigate(int index, ManagerStore.Node dir) {
        active = index;
        PaneState p = panes[index];
        p.rememberCurrentScroll();
        ManagerStore.Node prev = p.dir;
        job(() -> {
            List<ManagerStore.Node> list = store.list(dir);
            if (prev != null && !Objects.equals(prev.location(), dir.location())) {
                p.pushBackHistory(prev);
            }
            p.dir = dir;
            p.nodes = list;
            p.selected.clear();
            p.highlight = null;
            bookmarkManager.recordVisit(dir);
        }, () -> {
            filter.setText("");
            saveLocations();
            render();
            p.restoreScrollIfPresent();
        });
    }

    private void navigateWithoutPush(int index, ManagerStore.Node dir) {
        active = index;
        PaneState p = panes[index];
        p.rememberCurrentScroll();
        job(() -> {
            List<ManagerStore.Node> list = store.list(dir);
            p.dir = dir;
            p.nodes = list;
            p.selected.clear();
            p.highlight = null;
        }, () -> {
            filter.setText("");
            saveLocations();
            render();
            p.restoreScrollIfPresent();
        });
    }

    private void navigateToLocalFileDir(int index, File dir) {
        job(() -> {
            ManagerStore.Node target = store.localWithAncestors(dir);
            List<ManagerStore.Node> list = store.list(target);
            PaneState p = panes[index];
            p.rememberCurrentScroll();
            if (p.dir != null) p.pushBackHistory(p.dir);
            p.dir = target;
            p.nodes = list;
            p.selected.clear();
            p.highlight = null;
            bookmarkManager.recordVisit(target);
        }, () -> {
            active = index;
            saveLocations();
            render();
            panes[index].restoreScrollIfPresent();
        });
    }

    private void navigateAndHighlight(int index, ManagerStore.Node dir, ManagerStore.Node target) {
        active = index;
        PaneState p = panes[index];
        job(() -> {
            List<ManagerStore.Node> list = store.list(dir);
            p.dir = dir;
            p.nodes = list;
            p.selected.clear();
            p.highlight = target == null ? null : target.location();
        }, () -> {
            filter.setText("");
            saveLocations();
            render();
            if (target != null) {
                for (int i = 0; i < p.visible.size(); i++) {
                    if (Objects.equals(p.visible.get(i).location(), target.location())) {
                        p.list.setSelectionFromTop(i, dp(48));
                        break;
                    }
                }
                status.setText("已跳转并高亮定位：" + target.name);
            }
        });
    }

    /** 一键将对侧窗口同步到当前窗口目录（若相同则反向同步） */
    private void syncOppositePane(int sourceIndex) {
        int dstIndex = 1 - sourceIndex;
        ManagerStore.Node srcDir = panes[sourceIndex].dir;
        if (srcDir == null) return;
        navigate(dstIndex, srcDir);
        status.setText("已将" + (dstIndex == 0 ? "左窗口" : "右窗口") + "同步到：" + srcDir.displayPath());
    }

    /** 单击文件主体时的 MT 极速智能路由 */
    private void onSingleFileTap(ManagerStore.Node n, int index) {
        String name = n.name == null ? "" : n.name;
        if (ArchiveVfs.isApk(name)) {
            showApkQuickMenu(n, index);
            return;
        }
        if (ArchiveVfs.isDirectBrowseArchive(name)) {
            openArchiveIntoPane(n, index);
            return;
        }
        if (isCodeOrTextFile(n)) {
            openMtCodeEditor(n);
            return;
        }
        menu(n, index);
    }

    /** 点击 APK 时的 MT 风格快捷卡片菜单 */
    private void showApkQuickMenu(ManagerStore.Node n, int index) {
        String[] items = {
                "🔍 APK 深度信息与反编译 Manifest",
                "📦 浏览 APK 包内文件（免解压）",
                "📤 系统安装 / 其他应用打开",
                "⚙ 更多文件操作（复制 / 重命名 / 校验 / 属性）"
        };
        new AlertDialog.Builder(this)
                .setTitle("APK · " + n.name)
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            openApkInspectorForNode(n, index);
                            break;
                        case 1:
                            openArchiveIntoPane(n, index);
                            break;
                        case 2:
                            openOther(n);
                            break;
                        default:
                            menu(n, index);
                            break;
                    }
                })
                .show();
    }

    /** 打开 MT APK 深度透视仪（支持点击「浏览包内文件」秒进虚拟目录及导出到对侧窗口） */
    private void openApkInspectorForNode(ManagerStore.Node n, int paneIndex) {
        MtKit.ApkHostActions hostActions = new MtKit.ApkHostActions() {
            @Override
            public void onBrowseArchive(File apkFile) {
                if (apkFile != null && apkFile.isFile()) {
                    try {
                        ManagerStore.Node apkNode = store.local(apkFile);
                        openArchiveIntoPane(apkNode, paneIndex);
                    } catch (Exception e) {
                        openArchiveIntoPane(n, paneIndex);
                    }
                } else {
                    openArchiveIntoPane(n, paneIndex);
                }
            }

            @Override
            public void onExportToOppositePane(String suggestedName, byte[] data) {
                saveBytesToOppositePane(suggestedName, data, null);
            }
        };
        if (n.archive == null && "file".equals(n.uri.getScheme())) {
            File localFile = new File(n.uri.getPath());
            MtKit.openApkInspector(this, localFile, hostActions);
        } else {
            MtKit.openApkInspector(this, new NodeMtSource(store, n), hostActions);
        }
    }

    /** 在指定窗口直接进入压缩包虚拟目录（自动处理加密 ZIP 密码弹窗） */
    private void openArchiveIntoPane(ManagerStore.Node archiveNode, int paneIndex) {
        active = paneIndex;
        PaneState p = panes[paneIndex];
        p.rememberCurrentScroll();
        ManagerStore.Node prev = p.dir;
        if (busy) return;
        setBusy(true);
        status.setText("正在挂载压缩包虚拟目录：" + archiveNode.name);
        for (Button b : controls) b.setEnabled(false);

        workers.execute(() -> {
            ManagerStore.Node mounted = null;
            List<ManagerStore.Node> list = null;
            Exception failure = null;
            try {
                mounted = store.archive(archiveNode);
                list = store.list(mounted);
            } catch (Exception e) {
                failure = e;
            }
            final ManagerStore.Node finalMounted = mounted;
            final List<ManagerStore.Node> finalList = list;
            final Exception error = failure;

            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                setBusy(false);
                for (Button b : controls) b.setEnabled(true);
                updateContextActionLabels();

                if (error instanceof ArchiveVfs.PasswordRequiredException) {
                    ArchiveVfs.PasswordRequiredException pre = (ArchiveVfs.PasswordRequiredException) error;
                    promptArchivePassword(pre.archiveFile, pre.wrongPassword, () -> openArchiveIntoPane(archiveNode, paneIndex));
                    return;
                }
                if (error != null) {
                    status.setText("挂载压缩包失败：" + error.getMessage());
                    error(error);
                    return;
                }
                if (prev != null) p.pushBackHistory(prev);
                p.dir = finalMounted;
                p.nodes = finalList;
                p.selected.clear();
                p.highlight = null;
                filter.setText("");
                render();
                p.list.setSelection(0);
                status.setText("已进入虚拟归档：" + archiveNode.name
                        + (finalMounted.archiveWritable ? "（支持免解压增删改与提取）" : "（只读浏览与提取）"));
            });
        });
    }

    private void promptArchivePassword(File archiveFile, boolean wrongBefore, Runnable retry) {
        EditText pwdInput = new EditText(this);
        pwdInput.setSingleLine(true);
        pwdInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pwdInput.setHint(wrongBefore ? "密码错误，请重新输入压缩包密码" : "输入压缩包解压密码");
        new AlertDialog.Builder(this)
                .setTitle("加密压缩包：" + (archiveFile == null ? "" : archiveFile.getName()))
                .setView(pwdInput)
                .setPositiveButton("解锁进入", (d, w) -> {
                    String pwd = pwdInput.getText().toString();
                    if (pwd.isEmpty() || archiveFile == null) return;
                    ArchiveVfs.rememberPassword(archiveFile, pwd.toCharArray());
                    retry.run();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 打开 MT 代码/文本编辑器（支持本地、SAF、可写 ZIP 内条目直接保存回写，以及另存到对侧窗口） */
    private void openMtCodeEditor(ManagerStore.Node n) {
        MtSource src = new NodeMtSource(store, n);
        MtKit.openCodeEditor(this, src, newSize -> refresh(),
                (suggestedName, data, onDone) -> saveBytesToOppositePane(suggestedName, data, onDone));
    }

    /** 打开 MT 增强型 Hex 十六进制编辑器 */
    private void openMtHexEditor(ManagerStore.Node n) {
        MtSource src = new NodeMtSource(store, n);
        MtKit.openHexEditor(this, src, newSize -> refresh(),
                (suggestedName, data, onDone) -> saveBytesToOppositePane(suggestedName, data, onDone));
    }

    /** 将导出字节（反编译 XML、图标、编辑另存为等）直接写入对侧窗口当前目录并高亮 */
    private void saveBytesToOppositePane(String suggestedName, byte[] data, Runnable onDone) {
        int dstIdx = 1 - active;
        ManagerStore.Node targetDir = panes[dstIdx].dir;
        if (targetDir == null || !targetDir.directory || targetDir.archive != null) {
            targetDir = panes[active].dir;
            dstIdx = active;
        }
        if (targetDir == null || targetDir.archive != null) {
            Toast.makeText(this, "请让至少一侧窗口处于普通可写目录以保存导出文件", Toast.LENGTH_LONG).show();
            return;
        }
        final int finalPaneIdx = dstIdx;
        final ManagerStore.Node destDir = targetDir;
        final String safeName = (suggestedName == null || suggestedName.trim().isEmpty()) ? "export.bin" : suggestedName.trim();
        ManagerStore.Node[] createdRef = {null};
        job(() -> {
            ManagerStore.Node created = store.create(destDir, safeName, false, ManagerStore.mime(safeName));
            try (OutputStream out = store.output(created)) {
                out.write(data == null ? new byte[0] : data);
            }
            createdRef[0] = created;
            reload();
        }, () -> {
            if (createdRef[0] != null) {
                panes[finalPaneIdx].highlight = createdRef[0].location();
            }
            render();
            Toast.makeText(this, "已保存到" + (finalPaneIdx == 0 ? "左窗口：" : "右窗口：") + safeName, Toast.LENGTH_SHORT).show();
            if (onDone != null) onDone.run();
        });
    }

    private static boolean isCodeOrTextFile(ManagerStore.Node n) {
        if (n == null || n.directory) return false;
        String name = n.name == null ? "" : n.name.toLowerCase(Locale.ROOT);
        String mime = n.mime == null ? "" : n.mime;
        return mime.startsWith("text/")
                || name.matches(".*\\.(txt|log|json|xml|ya?ml|ini|conf|cfg|properties|prop|rc|sh|bash|zsh|bat|ps1|md|markdown|csv|tsv|html?|css|js|ts|jsx|tsx|java|kt|gradle|c|h|cpp|hpp|py|go|rs|sql|smali|toml|gitignore|pro)$");
    }

    private ManagerStore.Node restoreLocation(String saved) throws Exception {
        if (saved.isEmpty()) return store.local(defaultLocalDirectory());
        if (!saved.startsWith("[")) {
            ManagerStore.Node only = store.resolve(Uri.parse(saved));
            return migratePrivateRoot(only);
        }
        JSONArray chain = new JSONArray(saved);
        ManagerStore.Node current = null;
        String scheme = null, authority = null;
        for (int i = 0; i < chain.length(); i++) {
            ManagerStore.Node next = store.resolve(Uri.parse(chain.getString(i)));
            if (scheme != null && !ManagerAlgorithms.sameStorageSource(scheme, authority, next.uri.getScheme(), next.uri.getAuthority())) {
                throw new IOException("保存的位置混合了本地路径和系统文档授权，请重新选择位置");
            }
            scheme = next.uri.getScheme();
            authority = next.uri.getAuthority();
            next.parent = current;
            current = next;
        }
        return current == null ? store.local(defaultLocalDirectory()) : migratePrivateRoot(current);
    }

    /** 授权后旧会话仍停在本应用私有目录，切换到共享存储根避免误以为无权限 */
    private ManagerStore.Node migratePrivateRoot(ManagerStore.Node saved) {
        if (saved == null || saved.archive != null || !"file".equals(saved.uri.getScheme()) || !hasLocalStorageAccess()) {
            return saved;
        }
        try {
            String path = new File(saved.uri.getPath()).getCanonicalPath();
            String external = getExternalFilesDir(null) == null ? "" : getExternalFilesDir(null).getCanonicalPath();
            String internal = getFilesDir().getCanonicalPath();
            if (!external.isEmpty() && path.startsWith(external) || path.startsWith(internal)) {
                return store.local(Environment.getExternalStorageDirectory());
            }
        } catch (IOException ignored) {}
        return saved;
    }

    private String locationState(ManagerStore.Node dir) {
        List<String> chain = new ArrayList<>();
        for (ManagerStore.Node n = dir; n != null; n = n.parent) {
            if (n.archive == null) chain.add(n.uri.toString());
        }
        Collections.reverse(chain);
        return new JSONArray(chain).toString();
    }

    private void saveLocations() {
        SharedPreferences.Editor e = getPreferences(0).edit();
        for (int i = 0; i < 2; i++) {
            if (panes[i].dir != null && panes[i].dir.archive == null) {
                e.putString("pane" + i, locationState(panes[i].dir));
            }
        }
        e.apply();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        for (int i = 0; i < 2; i++) {
            if (panes[i] != null && panes[i].dir != null) {
                state.putString("pane" + i, locationState(panes[i].dir));
            }
        }
        super.onSaveInstanceState(state);
    }

    private void refresh() {
        job(this::reload, this::render);
    }

    private void reload() throws Exception {
        for (PaneState p : panes) {
            if (p.dir != null) {
                p.nodes = store.list(p.dir);
                p.selected.clear();
            }
        }
    }

    private void up(int index) {
        PaneState p = panes[index];
        if (p.dir != null && p.dir.parent != null) {
            navigate(index, p.dir.parent);
            return;
        }
        status.setText("已到" + ("content".equals(p.dir.uri.getScheme()) ? "系统文档授权根目录" : "本地来源根目录") + "；用‘位置’切换来源");
    }

    private void sources(int index) {
        active = index;
        syncBackInterception();
        bookmarkManager.showNavigationDrawer(index, panes[index].dir, new BookmarkHistoryManager.NavigationHost() {
            @Override
            public void navigateToNode(int paneIndex, ManagerStore.Node target) {
                navigate(paneIndex, target);
            }

            @Override
            public void navigateToLocalDir(int paneIndex, File dir) {
                navigateToLocalFileDir(paneIndex, dir);
            }

            @Override
            public void openLocalSharedRoot(int paneIndex) {
                try {
                    localStorage(paneIndex);
                } catch (Exception e) {
                    error(e);
                }
            }

            @Override
            public void openRemotePanel() {
                remotePane();
            }

            @Override
            public void requestAddSafTree(int paneIndex) {
                pickPane = paneIndex;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                UiLifecycle.startActivityForResultSafe(ManagerActivity.this, intent, TREE, () -> pickPane = active, ManagerActivity.this::error);
            }

            @Override
            public void pickSingleDocument() {
                pick("");
            }

            @Override
            public void showToastOrStatus(String message) {
                status.setText(message);
            }
        });
    }

    /** 打开独立的远程连接面板（SFTP/SMB/FTP/WebDAV），持有独立连接与工作线程。 */
    private void remotePane() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        remotePanel = new cn.xianhua.pocketkit.remote.RemotePanel(this, ink, muted, surface, accent);
        remotePanel.attach(box);
        new AlertDialog.Builder(this).setTitle("远程连接").setView(box).setNegativeButton("关闭", null)
                .setOnDismissListener(d -> {
                    if (remotePanel != null) {
                        remotePanel.release();
                        remotePanel = null;
                    }
                }).show();
    }

    private boolean hasLocalStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private File defaultLocalDirectory() {
        if (hasLocalStorageAccess()) return Environment.getExternalStorageDirectory();
        File external = getExternalFilesDir(null);
        return external == null ? getFilesDir() : external;
    }

    private void localStorage(int index) throws Exception {
        if (!hasLocalStorageAccess()) {
            if (Build.VERSION.SDK_INT >= 30) {
                new AlertDialog.Builder(this)
                        .setTitle("授权本地文件管理")
                        .setMessage("需要在系统设置允许拾用管理所有文件。不会因此获得其他应用私有目录，以及 Android/data、Android/obb 中其他应用的内容。也可取消后使用系统目录授权。\n\n目标路径："
                                + Environment.getExternalStorageDirectory() + "\n所有文件访问：未授予")
                        .setPositiveButton("去设置", (d, w) -> {
                            try {
                                pendingLocalPane = index;
                                startActivityForResult(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:" + getPackageName())), 712);
                            } catch (Exception e) {
                                pendingLocalPane = -1;
                                error(e);
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            } else {
                pendingLocalPane = index;
                requestPermissions(new String[]{
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, 713);
            }
            return;
        }
        navigate(index, store.local(Environment.getExternalStorageDirectory()));
    }

    private void resumeLocalStorageAccess() {
        if (pendingLocalPane < 0 || Build.VERSION.SDK_INT < 30) return;
        if (!hasLocalStorageAccess()) {
            pendingLocalPane = -1;
            status.setText("未获得本地共享存储授权\n目标路径：" + Environment.getExternalStorageDirectory()
                    + "\n所有文件访问：未授予；也可用‘位置 → 添加系统文档目录’选择 SAF 目录");
            return;
        }
        if (busy) {
            status.postDelayed(this::resumeLocalStorageAccess, 200);
            return;
        }
        int index = pendingLocalPane;
        pendingLocalPane = -1;
        try {
            navigate(index, store.local(Environment.getExternalStorageDirectory()));
        } catch (Exception e) {
            error(e);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (status != null) status.post(this::resumeLocalStorageAccess);
    }

    @Override
    public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        super.onRequestPermissionsResult(r, p, g);
        if (r != 713) return;
        boolean granted = g.length > 0;
        for (int value : g) granted &= value == PackageManager.PERMISSION_GRANTED;
        int index = pendingLocalPane;
        pendingLocalPane = -1;
        if (granted && index >= 0) {
            try {
                navigate(index, store.local(Environment.getExternalStorageDirectory()));
            } catch (Exception e) {
                error(e);
            }
        } else {
            status.setText("未获得本地共享存储读写权限；可用系统文档目录授权代替");
        }
    }

    private List<ManagerStore.Node> selected() {
        return panes[active].selectedNodes();
    }

    /** 双窗传输（含普通复制/移动、从压缩包提取到对侧、以及从一侧直接注入对侧可写 ZIP！） */
    private void transfer(boolean move) {
        List<ManagerStore.Node> nodes = selected();
        if (nodes.isEmpty()) {
            status.setText("请先点击左侧图标勾选要操作的文件或文件夹");
            return;
        }
        ManagerStore.Node target = panes[1 - active].dir;
        if (target == null) return;

        // 场景 A：对侧窗口处于本地可写 ZIP 虚拟目录内 -> 免解压直接添加进 ZIP！
        if (target.archive != null) {
            if (!target.archiveWritable || target.archiveLibarchive) {
                status.setText("对侧压缩包为只读格式，不支持直接添加文件");
                return;
            }
            if (move) {
                status.setText("向压缩包添加条目仅支持复制模式，不直接删除源文件");
                return;
            }
            CheckBox overwriteCb = new CheckBox(this);
            overwriteCb.setText("遇包内同名条目直接覆盖更新");
            overwriteCb.setChecked(true);
            LinearLayout box = new LinearLayout(this);
            box.setPadding(dp(18), dp(6), dp(18), 0);
            box.addView(overwriteCb);

            new AlertDialog.Builder(this)
                    .setTitle("免解压添加到对侧 ZIP")
                    .setMessage("将 " + nodes.size() + " 项注入到：\n" + target.displayPath())
                    .setView(box)
                    .setPositiveButton("开始添加", (d, w) -> runAddIntoZip(nodes, target, overwriteCb.isChecked()))
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }

        // 场景 B：普通跨窗复制/移动/从压缩包提取，带同名冲突策略 + 可取消实时进度对话框
        String opName = panes[active].dir.archive != null ? "提取到对侧窗口" : (move ? "移动到对侧窗口" : "复制到对侧窗口");
        String[] policies = {
                "保留两者（同名自动编号，最安全）",
                "覆盖已存在的同名文件",
                "跳过已存在的同名文件"
        };
        int[] chosen = {0};
        new AlertDialog.Builder(this)
                .setTitle(opName + " (" + nodes.size() + " 项 → " + target.name + ")")
                .setSingleChoiceItems(policies, 0, (d, which) -> chosen[0] = which)
                .setPositiveButton("开始", (d, w) -> {
                    ManagerStore.ConflictPolicy policy = chosen[0] == 1
                            ? ManagerStore.ConflictPolicy.OVERWRITE
                            : (chosen[0] == 2 ? ManagerStore.ConflictPolicy.SKIP : ManagerStore.ConflictPolicy.KEEP_BOTH);
                    runTransferWithProgress(nodes, target, move, policy, opName);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void runAddIntoZip(List<ManagerStore.Node> nodes, ManagerStore.Node targetZipDir, boolean overwrite) {
        if (busy) return;
        setBusy(true);
        for (Button b : controls) b.setEnabled(false);
        TransferDialog prog = new TransferDialog(this, "正在注入 ZIP 压缩包", ink, muted);
        prog.show();

        workers.execute(() -> {
            Exception failure = null;
            int added = 0;
            try {
                added = ArchiveVfs.addNodesIntoZip(store, nodes, targetZipDir, overwrite, prog);
                reload();
            } catch (Exception e) {
                failure = e;
            }
            final Exception err = failure;
            final int count = added;
            prog.dismiss();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                setBusy(false);
                for (Button b : controls) b.setEnabled(true);
                render();
                if (err != null) error(err);
                else status.setText("已免解压向 ZIP 写入 " + count + " 个条目");
            });
        });
    }

    private void runTransferWithProgress(List<ManagerStore.Node> nodes, ManagerStore.Node target,
                                         boolean move, ManagerStore.ConflictPolicy policy, String title) {
        if (busy) return;
        setBusy(true);
        for (Button b : controls) b.setEnabled(false);
        TransferDialog prog = new TransferDialog(this, title, ink, muted);
        prog.show();

        workers.execute(() -> {
            Exception failure = null;
            int doneCount = 0;
            try {
                for (int i = 0; i < nodes.size(); i++) {
                    if (prog.isCancelled()) throw new InterruptedIOException("用户已取消操作");
                    ManagerStore.Node n = nodes.get(i);
                    prog.onFileStart(n.name, i + 1, nodes.size());
                    store.copyWithPolicy(n, target, move, policy, prog);
                    doneCount++;
                }
                reload();
            } catch (Exception e) {
                failure = e;
                try { reload(); } catch (Exception ignored) {}
            }
            final Exception err = failure;
            final int finished = doneCount;
            prog.dismiss();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                setBusy(false);
                for (Button b : controls) b.setEnabled(true);
                render();
                if (err != null) {
                    if (prog.isCancelled()) status.setText("已取消，已完成 " + finished + "/" + nodes.size() + " 项");
                    else error(err);
                } else {
                    status.setText(title + "完成：共 " + finished + " 项");
                }
            });
        });
    }

    private void renameSelected() {
        List<ManagerStore.Node> sel = selected();
        if (sel.isEmpty()) {
            status.setText("请先勾选 1 个条目重命名（多选请使用「更多工具 → 批量改名」）");
            return;
        }
        if (sel.size() > 1) {
            launchOriginals(FileToolsActivity.class, "F02", "批量重命名", sel);
            return;
        }
        ManagerStore.Node n = sel.get(0);
        prompt("重命名", n.name, name -> job(() -> {
            store.rename(n, name);
            reload();
        }, this::render));
    }

    private void deleteSelection() {
        List<ManagerStore.Node> list = selected();
        if (list.isEmpty()) {
            status.setText("请先勾选需要删除的条目");
            return;
        }
        boolean inZip = panes[active].dir != null && panes[active].dir.archive != null;
        if (inZip && (!panes[active].dir.archiveWritable || panes[active].dir.archiveLibarchive)) {
            status.setText("当前只读归档不支持包内删除");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle((inZip ? "从 ZIP 中删除 " : "永久删除 ") + list.size() + " 项？")
                .setMessage((inZip ? "将直接从原 ZIP 压缩包中移除选中条目：" : "目录将连同内容一起删除，无回收站。\n")
                        + list.get(0).name + (list.size() > 1 ? " 等" : ""))
                .setPositiveButton("删除", (d, w) -> job(() -> {
                    if (inZip) {
                        ArchiveVfs.deleteInZip(panes[active].dir.archive, list);
                    } else {
                        for (ManagerStore.Node n : list) store.delete(n);
                    }
                    reload();
                }, this::render))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 双窗内一键打包选中项为 .zip（支持压缩率、AES-256 密码、输出到当前窗或对侧窗） */
    private void packSelectionDialog() {
        List<ManagerStore.Node> sel = selected();
        if (sel.isEmpty()) {
            status.setText("请先勾选要打包的文件或文件夹");
            return;
        }
        int dp12 = dp(12);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp12, dp12, dp12, 0);

        String defaultName = (sel.size() == 1 ? sel.get(0).name : panes[active].dir.name) + ".zip";
        EditText nameInput = new EditText(this);
        nameInput.setSingleLine(true);
        nameInput.setText(defaultName);
        nameInput.setHint("输出压缩包文件名（如 archive.zip）");
        box.addView(nameInput);

        Spinner levelSpinner = new Spinner(this);
        levelSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"压缩级别：标准压缩（推荐）", "压缩级别：仅存储（极速零压缩）", "压缩级别：极限压缩（体积最小）"}));
        box.addView(levelSpinner);

        EditText pwdInput = new EditText(this);
        pwdInput.setSingleLine(true);
        pwdInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pwdInput.setHint("可选 AES-256 加密密码（留空则不加密）");
        box.addView(pwdInput);

        CheckBox toOppositeCb = new CheckBox(this);
        boolean oppWritable = panes[1 - active].dir != null && panes[1 - active].dir.archive == null;
        boolean curWritable = panes[active].dir != null && panes[active].dir.archive == null;
        toOppositeCb.setText("输出到对侧窗口（" + (panes[1 - active].dir == null ? "" : panes[1 - active].dir.name) + "）");
        toOppositeCb.setChecked(oppWritable);
        toOppositeCb.setEnabled(oppWritable && curWritable);
        box.addView(toOppositeCb);

        new AlertDialog.Builder(this)
                .setTitle("打包为 ZIP (" + sel.size() + " 项)")
                .setView(box)
                .setPositiveButton("开始打包", (d, w) -> {
                    ManagerStore.Node outDir = toOppositeCb.isChecked() ? panes[1 - active].dir : panes[active].dir;
                    if (outDir == null || outDir.archive != null) {
                        status.setText("请选择普通可写目录作为打包输出位置");
                        return;
                    }
                    int selPos = levelSpinner.getSelectedItemPosition();
                    int levelChoice = selPos == 1 ? 0 : (selPos == 2 ? 2 : 1);
                    String pwdStr = pwdInput.getText().toString();
                    char[] pwd = pwdStr.isEmpty() ? null : pwdStr.toCharArray();
                    runPackToZip(sel, outDir, nameInput.getText().toString().trim(), levelChoice, pwd);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void runPackToZip(List<ManagerStore.Node> sel, ManagerStore.Node outDir,
                              String zipName, int levelChoice, char[] pwd) {
        if (busy) return;
        setBusy(true);
        for (Button b : controls) b.setEnabled(false);
        TransferDialog prog = new TransferDialog(this, "正在打包 " + zipName, ink, muted);
        prog.show();
        workers.execute(() -> {
            Exception failure = null;
            ManagerStore.Node created = null;
            try {
                created = ArchiveVfs.packToNewZip(store, sel, outDir, zipName, levelChoice, pwd, prog);
                reload();
            } catch (Exception e) {
                failure = e;
            } finally {
                if (pwd != null) Arrays.fill(pwd, '\0');
            }
            final Exception err = failure;
            final ManagerStore.Node res = created;
            prog.dismiss();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                setBusy(false);
                for (Button b : controls) b.setEnabled(true);
                render();
                if (err != null) error(err);
                else if (res != null) status.setText("打包完成：" + res.name);
            });
        });
    }

    /** 智能双窗文件对比：支持左右各选 1 项直比、同窗选 2 项直比、或自动匹配对侧同名文件！ */
    private void smartDiffAction() {
        List<ManagerStore.Node> curSel = panes[active].selectedNodes();
        List<ManagerStore.Node> oppSel = panes[1 - active].selectedNodes();
        if (curSel.size() == 2 && !curSel.get(0).directory && !curSel.get(1).directory) {
            MtKit.openDiffViewer(this, new NodeMtSource(store, curSel.get(0)), new NodeMtSource(store, curSel.get(1)));
            return;
        }
        if (curSel.size() == 1 && oppSel.size() == 1 && !curSel.get(0).directory && !oppSel.get(0).directory) {
            MtKit.openDiffViewer(this, new NodeMtSource(store, curSel.get(0)), new NodeMtSource(store, oppSel.get(0)));
            return;
        }
        if (curSel.size() == 1 && !curSel.get(0).directory) {
            ManagerStore.Node a = curSel.get(0);
            for (ManagerStore.Node cand : panes[1 - active].nodes) {
                if (!cand.directory && Objects.equals(cand.name, a.name)) {
                    MtKit.openDiffViewer(this, new NodeMtSource(store, a), new NodeMtSource(store, cand));
                    return;
                }
            }
            compare(a);
            return;
        }
        status.setText("请在两窗各选 1 个文件（或当前窗选 2 个文件）后点击「对比」");
    }

    private void showSearchOrFilterMenu() {
        String[] opts = {
                "🔍 递归深度搜索（按文件名 / 正则 / 体积 / 文本内容）",
                filterRow.getVisibility() == View.VISIBLE ? "收起当前窗口即时筛选框" : "⚡ 展开当前窗口即时筛选框"
        };
        new AlertDialog.Builder(this)
                .setTitle("搜索与筛选")
                .setItems(opts, (d, which) -> {
                    if (which == 0) {
                        searchSelect.showRecursiveSearchDialog(panes[active].dir);
                    } else {
                        boolean show = filterRow.getVisibility() != View.VISIBLE;
                        filterRow.setVisibility(show ? View.VISIBLE : View.GONE);
                        if (show) filter.requestFocus();
                        else filter.setText("");
                    }
                })
                .show();
    }

    private void showSortAndViewMenu() {
        PaneState p = panes[active];
        String dirTag = p.ascending ? "升序 ▲" : "降序 ▼";
        String[] opts = {
                "按名称排序" + (p.sortField == PaneState.SortField.NAME ? "（当前 · " + dirTag + "）" : ""),
                "按修改时间排序" + (p.sortField == PaneState.SortField.MODIFIED ? "（当前 · " + dirTag + "）" : ""),
                "按文件大小排序" + (p.sortField == PaneState.SortField.SIZE ? "（当前 · " + dirTag + "）" : ""),
                "按文件类型(扩展名)排序" + (p.sortField == PaneState.SortField.EXTENSION ? "（当前 · " + dirTag + "）" : ""),
                "切换升降序（当前：" + dirTag + "）",
                p.showHidden ? "隐藏以 . 开头的隐藏文件" : "显示以 . 开头的隐藏文件",
                "计算当前目录所有子文件夹大小"
        };
        new AlertDialog.Builder(this)
                .setTitle((active == 0 ? "左窗口" : "右窗口") + " · 排序与视图")
                .setItems(opts, (d, w) -> {
                    switch (w) {
                        case 0: setSort(p, PaneState.SortField.NAME); break;
                        case 1: setSort(p, PaneState.SortField.MODIFIED); break;
                        case 2: setSort(p, PaneState.SortField.SIZE); break;
                        case 3: setSort(p, PaneState.SortField.EXTENSION); break;
                        case 4: p.ascending = !p.ascending; render(); break;
                        case 5: p.showHidden = !p.showHidden; render(); break;
                        case 6: computeVisibleFolderSizes(p); break;
                    }
                })
                .show();
    }

    private void setSort(PaneState p, PaneState.SortField field) {
        if (p.sortField == field) p.ascending = !p.ascending;
        else {
            p.sortField = field;
            p.ascending = (field == PaneState.SortField.NAME || field == PaneState.SortField.EXTENSION);
        }
        render();
    }

    private void computeVisibleFolderSizes(PaneState p) {
        List<ManagerStore.Node> dirs = new ArrayList<>();
        for (ManagerStore.Node n : p.visible) {
            if (n.directory && !n.symlink) dirs.add(n);
        }
        if (dirs.isEmpty()) {
            status.setText("当前目录没有子文件夹需要统计");
            return;
        }
        job(() -> {
            for (ManagerStore.Node d : dirs) {
                long sz = measureFolderBytes(d, 0);
                p.computedDirSizes.put(d.location(), sz);
            }
        }, () -> {
            render();
            status.setText("已完成 " + dirs.size() + " 个子文件夹体积统计");
        });
    }

    private long measureFolderBytes(ManagerStore.Node dir, int depth) {
        if (depth > 16) return 0L;
        long sum = 0L;
        try {
            for (ManagerStore.Node c : store.list(dir)) {
                if (c.directory && !c.symlink) sum += measureFolderBytes(c, depth + 1);
                else if (!c.directory && c.size > 0) sum += c.size;
            }
        } catch (Exception ignored) {}
        return sum;
    }

    private void prompt(String title, String initial, java.util.function.Consumer<String> accept) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(initial);
        input.setSelection(initial == null ? 0 : initial.length());
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("确定", (d, w) -> accept.accept(input.getText().toString()))
                .setNegativeButton("取消", null)
                .show();
    }

    private void create() {
        ManagerStore.Node dir = panes[active].dir;
        if (dir == null) return;
        if (dir.archive != null && (!dir.archiveWritable || dir.archiveLibarchive)) {
            status.setText("当前只读归档不支持新建项目");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(dir.archive != null ? "在 ZIP 内新建" : "新建")
                .setItems(new String[]{"文件夹", "空文本文件"}, (d, w) ->
                        prompt("名称", w == 0 ? "新建文件夹" : "新建文件.txt", name -> job(() -> {
                            store.create(dir, name, w == 0, "text/plain");
                            reload();
                        }, this::render)))
                .show();
    }

    /** MT 风格完整单条目上下文菜单 */
    private void menu(ManagerStore.Node n, int index) {
        active = index;
        render();
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        String name = n.name == null ? "" : n.name.toLowerCase(Locale.ROOT);
        String mime = n.mime == null ? "" : n.mime;

        if (!n.directory) {
            if (ArchiveVfs.isApk(name)) {
                labels.add("🔍 APK 透视与反编译 Manifest");
                actions.add(() -> openApkInspectorForNode(n, index));
            }
            if (ArchiveVfs.canBrowseAsArchive(name)) {
                labels.add("📦 浏览压缩包内部（免解压）");
                actions.add(() -> openArchiveIntoPane(n, index));
            }
            labels.add("📝 代码 / 文本编辑器（行号 · 高亮 · 编码）");
            actions.add(() -> openMtCodeEditor(n));
            labels.add("🔢 Hex 十六进制编辑器");
            actions.add(() -> openMtHexEditor(n));
            if (mime.startsWith("text/") || name.matches(".*\\.(md|markdown|txt|log|json|xml|csv|tsv|html?|xhtml|epub|pdf|docx|xlsx|pptx)$")) {
                labels.add("📖 轻量阅读 / Office / PDF 预览");
                actions.add(() -> openReadOnlyTool(n, ReaderActivity.class, "R01", "轻量阅读器"));
            }
            if (mime.startsWith("image/") || name.matches(".*\\.(png|jpe?g|webp|gif|bmp|heic|heif)$")) {
                labels.add("📌 贴到屏幕作参考");
                actions.add(() -> openReadOnlyTool(n, PinImageActivity.class, "I01", "贴屏参考图"));
            }
            if (name.matches(".*\\.(zip|7z|rar|apk|tar|gz|xz)$")) {
                labels.add("📂 整包解压到新目录");
                actions.add(() -> openReadOnlyTool(n, ArchiveActivity.class, "F03", "压缩与解压"));
            }
            labels.add("⚖ 设为对比原文件 / 与原文件对比");
            actions.add(() -> compare(n));
        } else {
            labels.add("📂 进入此文件夹");
            actions.add(() -> navigate(index, n));
        }

        labels.add(panes[1 - index].dir != null && panes[1 - index].dir.archive != null
                ? "➕ 添加到对侧 ZIP" : (n.archive != null ? "📤 提取到对侧窗口" : "📋 复制到对侧窗口"));
        actions.add(() -> {
            panes[index].selected.clear();
            panes[index].selected.add(n.location());
            transfer(false);
        });
        labels.add("✏ 重命名");
        actions.add(() -> prompt("重命名", n.name, newName -> job(() -> {
            store.rename(n, newName);
            reload();
        }, this::render)));
        labels.add("ℹ 属性 · 权限 · 哈希校验");
        actions.add(() -> PropertiesHashDialog.show(this, store, n, ink, muted, surface, accent, dirSize -> {
            if (dirSize >= 0 && n.directory) {
                panes[index].computedDirSizes.put(n.location(), dirSize);
                render();
            } else {
                refresh();
            }
        }));
        if (!n.directory) {
            labels.add("📡 发送到浏览器互传");
            actions.add(() -> launchOriginals(LanShareActivity.class, "N01", "浏览器局域网互传", Collections.singletonList(n)));
            labels.add("🔗 其他应用打开");
            actions.add(() -> openOther(n));
        }
        labels.add("📍 打开所在位置");
        actions.add(() -> locateFolderOf(n, index));
        labels.add(panes[index].selected.contains(n.location()) ? "☐ 取消勾选此项" : "☑ 勾选此项");
        actions.add(() -> toggle(panes[index], n));

        new AlertDialog.Builder(this)
                .setTitle(n.name)
                .setItems(labels.toArray(new String[0]), (dialog, which) -> actions.get(which).run())
                .show();
    }

    private void openReadOnlyTool(ManagerStore.Node node, Class<?> type, String id, String title) {
        Uri[] source = {null};
        job(() -> {
            source[0] = node.archive == null && "content".equals(node.uri.getScheme()) ? node.uri
                    : ManagerShareProvider.uri(this, store.stage(node, "manager-exports", ManagerStore.ARCHIVE_LIMIT));
        }, () -> {
            Intent intent = new Intent(this, type).setAction(Intent.ACTION_VIEW)
                    .setDataAndType(source[0], node.mime == null ? ManagerStore.mime(node.name) : node.mime)
                    .putExtra("tool_id", id).putExtra("title", title)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.setClipData(ClipData.newRawUri(node.name, source[0]));
            startActivity(intent);
        });
    }

    private void launchOriginals(Class<?> type, String id, String title, List<ManagerStore.Node> nodes) {
        if (nodes.isEmpty()) {
            status.setText("请先勾选要处理的文件");
            return;
        }
        ArrayList<String> originals = new ArrayList<>();
        job(() -> {
            for (ManagerStore.Node node : nodes) {
                if (type == LanShareActivity.class && node.directory) throw new IOException("不能直接发送目录，请先压缩后发送");
                if (node.archive != null && type == FileToolsActivity.class) throw new IOException("压缩包内条目不能直接整理，请先解压到目录");
                Uri uri = node.archive == null ? node.uri : ManagerShareProvider.uri(this, store.stage(node, "manager-exports", ManagerStore.ARCHIVE_LIMIT));
                originals.add(uri.toString());
            }
        }, () -> startActivity(new Intent(this, type).putExtra("tool_id", id).putExtra("title", title)
                .putStringArrayListExtra("manager_uris", originals)));
    }

    /** 跳转到文件所在父目录；若无直接父权限则诚实回退到最近可读上级目录。 */
    private void locateFolderOf(ManagerStore.Node n, int index) {
        ManagerStore.Location[] found = {null};
        String[] failure = {""};
        job(() -> {
            try {
                found[0] = store.locateNearestReadableParent(n);
            } catch (Exception e) {
                failure[0] = e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }, () -> {
            if (found[0] == null) {
                showIncomingFallback(n, failure[0].isEmpty() ? "该文件所在目录不可读或不在已授权范围内" : failure[0]);
            } else if (found[0].target != null) {
                showIncomingLocation(found[0]);
            } else {
                showIncomingNearest(found[0], n);
            }
        });
    }

    private void display(String title, CharSequence text) {
        TextView view = new TextView(this);
        ToolUi.text(view, ink, 14);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        view.setPadding(dp(12), dp(12), dp(12), dp(12));
        view.setText(text);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);
        new AlertDialog.Builder(this).setTitle(title).setView(scroll).setPositiveButton("关闭", null).show();
    }

    private void compare(ManagerStore.Node n) {
        if (diffFirst == null) {
            diffFirst = n;
            status.setText("已设为对比原文件：" + n.name + "（再选择另一文件点对比即可打开 Myers 差异视图）");
            return;
        }
        ManagerStore.Node first = diffFirst;
        diffFirst = null;
        MtKit.openDiffViewer(this, new NodeMtSource(store, first), new NodeMtSource(store, n));
    }

    /** 将暂存副本交给其他应用打开，并从选择器排除本应用自身定位入口以防循环假定位。 */
    private void openOther(ManagerStore.Node n) {
        Uri[] uri = {null};
        job(() -> {
            File file = store.stage(n, "manager-exports", ManagerStore.ARCHIVE_LIMIT);
            uri[0] = ManagerShareProvider.uri(this, file);
        }, () -> {
            try {
                Intent view = new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri[0], n.mime == null ? ManagerStore.mime(n.name) : n.mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                view.setClipData(ClipData.newRawUri(n.name, uri[0]));
                Intent chooser = Intent.createChooser(view, "选择打开方式");
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[]{
                        new ComponentName(this, ManagerActivity.class),
                        new ComponentName(this, getPackageName()+".ManagerLocateActivity")
                });
                startActivity(chooser);
            } catch (Exception e) {
                error(e);
            }
        });
    }

    private void toolsMenu() {
        String[] items = {
                "🌐 远程连接（SFTP / SMB / FTP / WebDAV）",
                "📱 已装应用提取与 APK 深度透视",
                "🔍 递归深度搜索（名称 / 内容 / 大小）",
                "🔄 查找当前目录重复文件",
                "✏ 批量重命名所选文件",
                "📦 独立压缩与多格式解压工具",
                "📡 浏览器互传所选文件",
                "📖 轻量文档阅读器",
                "📂 选择外部 ZIP / APK 浏览",
                "⚖ 选择两个外部文件做差异对比",
                "🔢 选择外部文件做 Hex 编辑",
                "🛡 选择外部文件做哈希校验",
                "📥 导入外部收到的文件",
                "🧹 清理临时缓存与密码记忆"
        };
        new AlertDialog.Builder(this).setTitle("MT 快捷工具箱").setItems(items, (d, w) -> {
            switch (w) {
                case 0: remotePane(); break;
                case 1: applications(); break;
                case 2: searchSelect.showRecursiveSearchDialog(panes[active].dir); break;
                case 3: launchOriginals(FileToolsActivity.class, "F01", "重复文件查找", Collections.singletonList(panes[active].dir)); break;
                case 4: launchOriginals(FileToolsActivity.class, "F02", "批量重命名", selected()); break;
                case 5: startActivity(new Intent(this, ArchiveActivity.class).putExtra("tool_id", "F03").putExtra("title", "压缩与解压")); break;
                case 6: launchOriginals(LanShareActivity.class, "N01", "浏览器局域网互传", selected()); break;
                case 7: startActivity(new Intent(this, ReaderActivity.class).putExtra("tool_id", "R01").putExtra("title", "轻量阅读器")); break;
                case 8: pick("zip"); break;
                case 9: diffFirst = null; pick("diff-first"); break;
                case 10: pick("hex"); break;
                case 11: pick("hash"); break;
                case 12: importIncoming(); break;
                case 13: clearCache(); break;
            }
        }).show();
    }

    private void clearCache() {
        new AlertDialog.Builder(this)
                .setTitle("清理管理器临时缓存？")
                .setMessage("将关闭压缩包浏览，移除缓存、分享副本与已记住的压缩包密码；不会删除原文件。")
                .setPositiveButton("清理", (d, w) -> job(() -> {
                    for (PaneState p : panes) {
                        if (p.dir != null && p.dir.archive != null) {
                            p.dir = store.local(defaultLocalDirectory());
                        }
                    }
                    diffFirst = null;
                    incoming.removeIf(n -> n.archive != null);
                    ArchiveVfs.clearPasswords();
                    store.clearCache();
                    reload();
                }, this::render))
                .setNegativeButton("取消", null)
                .show();
    }

    private void launchShortcut() {
        switch (toolId) {
            case "M02": pick("zip"); break;
            case "M03": applications(); break;
            case "M04": pick("diff-first"); break;
            case "M05": pick("hex"); break;
            case "M06": pick("hash"); break;
        }
    }

    private void pick(String mode) {
        pendingMode = mode;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, FILE, () -> pendingMode = "", this::error);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 712) {
            resumeLocalStorageAccess();
            return;
        }
        if (result != RESULT_OK || data == null || data.getData() == null) {
            if (request == TREE) pendingIncomingTarget = null;
            return;
        }
        Uri uri = data.getData();
        if (request == TREE) {
            try {
                if ((data.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0) {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } else {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                }
            } catch (SecurityException ignored) {
                int persistedCount = 0;
                try {
                    persistedCount = getContentResolver().getPersistedUriPermissions().size();
                } catch (RuntimeException ignoredCount) {
                    // Fall back to default message if persisted grants cannot be queried.
                }
                status.setText(SafQuotaHint.securityExceptionMessage(persistedCount, Build.VERSION.SDK_INT));
            }
        }
        if (request == TREE) {
            ManagerStore.Node requested = pendingIncomingTarget;
            pendingIncomingTarget = null;
            ManagerStore.Location[] location = {null};
            job(() -> {
                ManagerStore.Node n = store.resolve(uri);
                if (requested == null) {
                    List<ManagerStore.Node> list = store.list(n);
                    panes[pickPane].dir = n;
                    panes[pickPane].nodes = list;
                    panes[pickPane].selected.clear();
                    panes[pickPane].highlight = null;
                } else {
                    location[0] = store.locateInDirectory(n, requested);
                    if (location[0] == null) {
                        throw new IOException("所选目录不是该文件可验证的直接父目录，请重新授权正确目录");
                    }
                }
            }, () -> {
                if (location[0] != null) showIncomingLocation(location[0]);
                bookmarkManager.addBookmark(panes[pickPane].dir, null);
                saveLocations();
                render();
            });
        } else if (request == FILE) {
            ManagerStore.Node[] n = {null};
            job(() -> n[0] = store.resolve(uri), () -> dispatchFile(n[0]));
        }
    }

    private void dispatchFile(ManagerStore.Node n) {
        String mode = pendingMode;
        pendingMode = "";
        switch (mode) {
            case "hex":
                openMtHexEditor(n);
                break;
            case "hash":
                PropertiesHashDialog.showHashOnly(this, store, n, ink, muted, surface, accent);
                break;
            case "zip":
                openArchiveIntoPane(n, active);
                break;
            case "diff-first":
                diffFirst = n;
                pick("diff-second");
                break;
            case "diff-second":
                compare(n);
                break;
            default:
                incoming.add(n);
                menu(n, active);
                break;
        }
    }

    private void handleIncoming(Intent intent) {
        String action = intent.getAction();
        if (!isIncoming(intent)) return;
        List<Uri> uris = new ArrayList<>();
        if (intent.getData() != null) uris.add(intent.getData());
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if(u!=null&&!uris.contains(u)) uris.add(u);
        }
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) {
                for (Uri u : list) if(u!=null&&!uris.contains(u)) uris.add(u);
            }
        }
        if (intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri u = intent.getClipData().getItemAt(i).getUri();
                if(u!=null&&!uris.contains(u)) uris.add(u);
            }
        }
        if (uris.isEmpty()) return;
        if (uris.size() > 100) {
            error(new IOException("一次最多接收 100 个文件"));
            return;
        }
        ManagerStore.Location[] location = {null};
        String[] limitation = {"该来源只授予单个文件，未提供可验证且可读取的父目录"};
        job(() -> {
            incoming.clear();
            for (Uri u : uris) {
                if ("file".equals(u.getScheme())) {
                    File file = new File(u.getPath()).getCanonicalFile();
                    File rootDir = Environment.getExternalStorageDirectory().getCanonicalFile();
                    if (!ManagerAlgorithms.withinRoot(rootDir, file) || ManagerAlgorithms.androidPrivateDirectory(rootDir, file)) {
                        throw new SecurityException("外部文件只能来自可访问的共享存储，不能来自其他应用私有目录");
                    }
                    if (!file.exists() || !file.canRead()) {
                        throw new SecurityException("系统拒绝读取该外部文件");
                    }
                } else if (!"content".equals(u.getScheme())
                        || checkUriPermission(u, android.os.Process.myPid(), android.os.Process.myUid(),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                    throw new SecurityException("发送方未授予文件读取权限，请重新通过系统分享/打开方式发送");
                } else if ((getPackageName()+".manager.share").equals(u.getAuthority())) {
                    throw new SecurityException("这是拾用为其他应用生成的临时分享副本，不是原文件的真实位置；请在管理器内对原文件使用「打开所在位置」");
                }
                incoming.add(store.resolve(u));
            }
            if (incoming.size() == 1) {
                try {
                    location[0]=store.locateNearestReadableParent(incoming.get(0));
                } catch (Exception e) {
                    limitation[0] = e.getMessage() == null ? e.toString() : e.getMessage();
                }
            }
        }, () -> {
            if (incoming.size() != 1) importIncoming();
            else if (location[0] == null) showIncomingFallback(incoming.get(0), limitation[0]);
            else if (location[0].target != null) showIncomingLocation(location[0]);
            else showIncomingNearest(location[0], incoming.get(0));
        });
    }

    private void showIncomingLocation(ManagerStore.Location location) {
        PaneState p = panes[active];
        filter.setText("");
        p.dir = location.directory;
        p.nodes = location.children;
        p.selected.clear();
        p.highlight=location.target.location();
        saveLocations();
        render();
        for (int i = 0; i < p.visible.size(); i++) {
            if (Objects.equals(p.visible.get(i).location(), location.target.location())) {
                p.list.setSelection(i);
                break;
            }
        }
        status.setText("已定位并高亮：" + location.target.name + "\n父目录：" + location.directory.location());
    }

    /** 回退到最近可读祖先目录，并明确提示未精确定位到文件本身。 */
    private void showIncomingNearest(ManagerStore.Location location, ManagerStore.Node target) {
        PaneState p = panes[active];
        filter.setText("");
        p.dir = location.directory;
        p.nodes = location.children;
        p.selected.clear();
        p.highlight = null;
        saveLocations();
        render();
        status.setText("已跳到最近的上级可读目录，未精确定位到文件本身\n目录：" + location.directory.location()
                + "\n文件：" + target.name + "（系统只授权了这一个文件，父目录列表不可读）");
    }

    private void showIncomingFallback(ManagerStore.Node target, String reason) {
        status.setText("已读取外部文件，但无法安全定位原父目录");
        new AlertDialog.Builder(this)
                .setTitle("无法定位原父目录")
                .setMessage(reason + "\n\nAndroid 常只授权被打开的单个文件；拾用不会复制文件来冒充原位置。可授权实际父目录，或只查看外部文件详情。")
                .setPositiveButton("授权父目录", (d, w) -> authorizeIncomingParent(target))
                .setNeutralButton("文件详情", (d, w) -> display("外部文件详情",
                        target.name + "\n类型：" + target.mime + "\n字节：" + (target.size < 0 ? "未知" : target.size)
                                + "\nURI：" + target.uri + "\n\n父目录：未获授权或来源未提供可验证关系"))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void authorizeIncomingParent(ManagerStore.Node target) {
        pickPane = active;
        pendingIncomingTarget = target;
        Intent tree = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if ("content".equals(target.uri.getScheme())) {
            tree.putExtra(DocumentsContract.EXTRA_INITIAL_URI, target.uri);
        }
        try {
            startActivityForResult(tree, TREE);
        } catch (Exception e) {
            pendingIncomingTarget = null;
            error(e);
        }
    }

    private void importIncoming() {
        if (incoming.isEmpty()) {
            status.setText("没有外部文件；可从其他应用选择“用拾用管理器打开”");
            return;
        }
        ManagerStore.Node target = panes[active].dir;
        new AlertDialog.Builder(this)
                .setTitle("复制收到的文件")
                .setMessage(incoming.size() + " 项 → " + target.name + "\n不改动发送方原文件")
                .setPositiveButton("复制", (d, w) -> job(() -> {
                    for (ManagerStore.Node n : incoming) store.copy(n, target, false);
                    reload();
                }, this::render))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 已装应用提取 + 一键 APK 深度透视（签名/权限/组件/Manifest） */
    private void applications() {
        List<ApplicationInfo> apps = new ArrayList<>();
        job(() -> {
            apps.addAll(getPackageManager().getInstalledApplications(0));
            apps.sort(Comparator.comparing(a -> a.loadLabel(getPackageManager()).toString(), String.CASE_INSENSITIVE_ORDER));
        }, () -> {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            EditText search = new EditText(this);
            search.setHint("搜索应用名称或包名（共 " + apps.size() + " 个）");
            box.addView(search);
            ListView list = new ListView(this);
            box.addView(list, new LinearLayout.LayoutParams(-1, dp(360)));
            List<ApplicationInfo> visible = new ArrayList<>(apps);
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
            list.setAdapter(adapter);
            Runnable update = () -> {
                String q = search.getText().toString().toLowerCase(Locale.ROOT);
                visible.clear();
                adapter.clear();
                for (ApplicationInfo a : apps) {
                    String label = a.loadLabel(getPackageManager()) + "\n" + a.packageName;
                    if (label.toLowerCase(Locale.ROOT).contains(q)) {
                        visible.add(a);
                        adapter.add(label);
                    }
                }
            };
            update.run();
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int c, int f) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) { update.run(); }
                @Override public void afterTextChanged(Editable e) {}
            });
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("已装应用 · 透视与提取")
                    .setView(box)
                    .setNegativeButton("关闭", null)
                    .create();
            list.setOnItemClickListener((a, v, pos, id) -> {
                ApplicationInfo app = visible.get(pos);
                dialog.dismiss();
                String appLabel = app.loadLabel(getPackageManager()).toString();
                new AlertDialog.Builder(this)
                        .setTitle(appLabel + " (" + app.packageName + ")")
                        .setItems(new String[]{
                                "🔍 深度透视 APK（签名 / 权限 / 四大组件 / Manifest）",
                                "📦 在当前窗口直接浏览 base.apk 包内文件",
                                "📤 提取安装包（含 Split APK、图标与版本信息）到当前窗口"
                        }, (d2, w2) -> {
                            if (w2 == 0) {
                                MtKit.openInstalledAppInspector(this, app.packageName, new MtKit.ApkHostActions() {
                                    @Override
                                    public void onBrowseArchive(File apkFile) {
                                        if (apkFile != null && apkFile.isFile()) {
                                            try {
                                                openArchiveIntoPane(store.local(apkFile), active);
                                            } catch (Exception e) {
                                                error(e);
                                            }
                                        }
                                    }

                                    @Override
                                    public void onExportToOppositePane(String suggestedName, byte[] data) {
                                        saveBytesToOppositePane(suggestedName, data, null);
                                    }
                                });
                            } else if (w2 == 1) {
                                if (app.sourceDir != null) {
                                    try {
                                        openArchiveIntoPane(store.local(new File(app.sourceDir)), active);
                                    } catch (Exception e) {
                                        error(e);
                                    }
                                }
                            } else {
                                exportInstalledAppToCurrentPane(app);
                            }
                        })
                        .show();
            });
            dialog.show();
        });
    }

    private void exportInstalledAppToCurrentPane(ApplicationInfo app) {
        ManagerStore.Node target = panes[active].dir;
        if (target == null || target.archive != null) {
            status.setText("请先将当前窗口切换到普通可写目录再提取应用");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("导出 " + app.loadLabel(getPackageManager()))
                .setMessage("将 base.apk、所有 split APK、图标和版本信息复制到：\n" + target.name
                        + "\n不包含用户数据；拆分包需配套安装器安装。")
                .setPositiveButton("导出", (d, w) -> job(() -> {
                    PackageInfo info = getPackageManager().getPackageInfo(app.packageName, 0);
                    String ver = info.versionName == null ? "0" : info.versionName;
                    ManagerStore.Node folder = store.create(target,
                            ManagerAlgorithms.safeName(app.packageName + "-" + ver), true, null);
                    store.copy(store.local(new File(app.sourceDir)), folder, false);
                    if (app.splitSourceDirs != null) {
                        for (String split : app.splitSourceDirs) {
                            store.copy(store.local(new File(split)), folder, false);
                        }
                    }
                    ManagerStore.Node meta = store.create(folder, "info.txt", false, "text/plain");
                    try (OutputStream out = store.output(meta)) {
                        String text = "应用：" + app.loadLabel(getPackageManager())
                                + "\n包名：" + app.packageName
                                + "\n版本：" + ver + " (" + packageVersionCode(info) + ")"
                                + "\n路径：" + app.sourceDir
                                + "\n拆分包数：" + (app.splitSourceDirs == null ? 0 : app.splitSourceDirs.length) + "\n";
                        out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    Drawable icon = app.loadIcon(getPackageManager());
                    Bitmap bmp = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
                    try {
                        Canvas canvas = new Canvas(bmp);
                        icon.setBounds(0, 0, 192, 192);
                        icon.draw(canvas);
                        ManagerStore.Node iconFile = store.create(folder, "icon.png", false, "image/png");
                        try (OutputStream out = store.output(iconFile)) {
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
                        }
                    } finally {
                        bmp.recycle();
                    }
                    reload();
                }, () -> {
                    render();
                    status.setText("已导出应用安装包与图标：" + app.packageName);
                }))
                .setNegativeButton("取消", null)
                .show();
    }

    @SuppressWarnings("deprecation")
    private static long packageVersionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
    }
}
