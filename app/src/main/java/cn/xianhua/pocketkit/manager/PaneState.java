package cn.xianhua.pocketkit.manager;

import android.widget.ListView;
import android.widget.TextView;
import android.widget.LinearLayout;
import android.view.View;
import cn.xianhua.pocketkit.ManagerAlgorithms;
import cn.xianhua.pocketkit.ManagerStore;
import java.util.*;

/**
 * 单侧文件窗口完整运行状态（包含目录节点、前进后退历史栈、滚动偏移记忆、多维排序与选中集）。
 */
public final class PaneState {

    /** 排序字段枚举。 */
    public enum SortField {
        NAME("名称"),
        MODIFIED("修改时间"),
        SIZE("文件大小"),
        EXTENSION("文件类型");

        public final String label;
        SortField(String label) { this.label = label; }
    }

    /** 列表滚动位置快照（回到上级或历史目录时原位恢复视野）。 */
    public static final class ScrollPos {
        public final int firstVisiblePos;
        public final int topOffsetPx;

        public ScrollPos(int firstVisiblePos, int topOffsetPx) {
            this.firstVisiblePos = firstVisiblePos;
            this.topOffsetPx = topOffsetPx;
        }
    }

    public final int index;
    public ManagerStore.Node dir;
    public List<ManagerStore.Node> nodes = new ArrayList<>();
    public final List<ManagerStore.Node> visible = new ArrayList<>();
    public final Set<String> selected = new LinkedHashSet<>();
    public String highlight;

    // 导航栈与目录滚动位置记忆
    public final Deque<ManagerStore.Node> backStack = new ArrayDeque<>();
    public final Deque<ManagerStore.Node> forwardStack = new ArrayDeque<>();
    public final Map<String, ScrollPos> scrollMemory = new HashMap<>();
    /** 异步测量过的目录体积缓存（location -> 字节数）。 */
    public final Map<String, Long> computedDirSizes = new HashMap<>();

    // 排序与显隐偏好
    public SortField sortField = SortField.NAME;
    public boolean ascending = true;
    public boolean showHidden = true;

    // 绑定的视图句柄
    public View headerAccentStrip;
    public LinearLayout headerContainer;
    public LinearLayout breadcrumbRow;
    public TextView path;
    public TextView summaryBar;
    public ListView list;
    public FileListAdapter adapter;

    public PaneState(int index) {
        this.index = index;
    }

    /** 记录当前列表的滚动位置。 */
    public void rememberCurrentScroll() {
        if (dir == null || list == null || list.getChildCount() == 0) return;
        int first = list.getFirstVisiblePosition();
        View topChild = list.getChildAt(0);
        int offset = topChild == null ? 0 : topChild.getTop() - list.getPaddingTop();
        scrollMemory.put(dir.location(), new ScrollPos(first, offset));
    }

    /** 恢复当前目录上次记忆的滚动位置（若无记录则滚回顶部）。 */
    public void restoreScrollIfPresent() {
        if (dir == null || list == null) return;
        ScrollPos pos = scrollMemory.get(dir.location());
        if (pos != null && pos.firstVisiblePos < visible.size()) {
            list.setSelectionFromTop(pos.firstVisiblePos, pos.topOffsetPx);
        } else {
            list.setSelection(0);
        }
    }

    /** 压入后退历史栈（限制深度最多 40 步）。 */
    public void pushBackHistory(ManagerStore.Node previousDir) {
        if (previousDir == null) return;
        if (!backStack.isEmpty() && Objects.equals(backStack.peek().location(), previousDir.location())) {
            return;
        }
        while (backStack.size() >= 40) backStack.removeLast();
        backStack.push(previousDir);
        forwardStack.clear();
    }

    /** 根据当前过滤词、隐藏文件开关与排序规则重算可见列表。 */
    public void rebuildVisible(String rawFilter) {
        visible.clear();
        String query = rawFilter == null ? "" : rawFilter.trim().toLowerCase(Locale.ROOT);
        for (ManagerStore.Node n : nodes) {
            if (!showHidden && n.name != null && n.name.startsWith(".")) continue;
            if (!query.isEmpty() && (n.name == null || !n.name.toLowerCase(Locale.ROOT).contains(query))) {
                continue;
            }
            visible.add(n);
        }
        Comparator<ManagerStore.Node> cmp = buildComparator();
        visible.sort(cmp);
    }

    private Comparator<ManagerStore.Node> buildComparator() {
        return (a, b) -> {
            // 目录永远置顶（MT 经典体验）
            if (a.directory != b.directory) {
                return a.directory ? -1 : 1;
            }
            int diff;
            switch (sortField) {
                case SIZE: {
                    long sa = a.directory ? computedDirSizes.getOrDefault(a.location(), -1L) : a.size;
                    long sb = b.directory ? computedDirSizes.getOrDefault(b.location(), -1L) : b.size;
                    diff = Long.compare(sa, sb);
                    if (diff == 0) diff = ManagerAlgorithms.compareNatural(a.name, b.name);
                    break;
                }
                case MODIFIED: {
                    diff = Long.compare(a.modified, b.modified);
                    if (diff == 0) diff = ManagerAlgorithms.compareNatural(a.name, b.name);
                    break;
                }
                case EXTENSION: {
                    String ea = a.directory ? "" : ManagerAlgorithms.extensionOf(a.name);
                    String eb = b.directory ? "" : ManagerAlgorithms.extensionOf(b.name);
                    diff = ManagerAlgorithms.compareNatural(ea, eb);
                    if (diff == 0) diff = ManagerAlgorithms.compareNatural(a.name, b.name);
                    break;
                }
                case NAME:
                default:
                    diff = ManagerAlgorithms.compareNatural(a.name, b.name);
                    break;
            }
            return ascending ? diff : -diff;
        };
    }

    /** 返回当前窗口已选中的节点列表（保持当前可见顺序，未在可见列表中的已选项追加在后）。 */
    public List<ManagerStore.Node> selectedNodes() {
        if (selected.isEmpty()) return Collections.emptyList();
        List<ManagerStore.Node> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ManagerStore.Node n : visible) {
            if (selected.contains(n.location()) && seen.add(n.location())) {
                out.add(n);
            }
        }
        for (ManagerStore.Node n : nodes) {
            if (selected.contains(n.location()) && seen.add(n.location())) {
                out.add(n);
            }
        }
        return out;
    }

    /** 构造底部/窗头紧凑统计摘要文本。 */
    public String formatSummaryText() {
        int dirCount = 0, fileCount = 0;
        for (ManagerStore.Node n : visible) {
            if (n.directory) dirCount++;
            else fileCount++;
        }
        String base = dirCount + " 文件夹 · " + fileCount + " 文件";
        if (dir != null && dir.archive != null) {
            base = (dir.archiveWritable ? "[ZIP可读写] " : "[归档只读] ") + base;
        }
        if (selected.isEmpty()) return base;
        long totalBytes = 0;
        int selCount = 0;
        for (ManagerStore.Node n : nodes) {
            if (selected.contains(n.location())) {
                selCount++;
                if (!n.directory && n.size > 0) totalBytes += n.size;
                else if (n.directory) {
                    Long cached = computedDirSizes.get(n.location());
                    if (cached != null && cached > 0) totalBytes += cached;
                }
            }
        }
        return "已选 " + selCount + "/" + visible.size() + " 项"
                + (totalBytes > 0 ? " (" + ManagerAlgorithms.formatBytes(totalBytes) + ")" : "");
    }
}
