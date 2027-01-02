package cn.xianhua.pocketkit.manager;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Environment;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.ToolUi;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 书签收藏夹、最近访问目录历史与存储快速导航面板。
 * 兼容旧版 {@code bookmarks} JSON 结构，无损升级备注名与置顶体验。
 */
public final class BookmarkHistoryManager {

    public interface NavigationHost {
        void navigateToNode(int paneIndex, ManagerStore.Node target);
        void navigateToLocalDir(int paneIndex, File dir);
        void openLocalSharedRoot(int paneIndex);
        void openRemotePanel();
        void requestAddSafTree(int paneIndex);
        void pickSingleDocument();
        void showToastOrStatus(String message);
    }

    private static final String KEY_BOOKMARKS = "bookmarks";
    private static final String KEY_HISTORY = "recent_dirs_v2";
    private static final int MAX_HISTORY = 30;

    private final android.app.Activity activity;
    private final SharedPreferences prefs;
    private final ManagerStore store;
    private final int ink, muted, surface, accent;

    public BookmarkHistoryManager(
            android.app.Activity activity,
            SharedPreferences prefs,
            ManagerStore store,
            int ink,
            int muted,
            int surface,
            int accent) {
        this.activity = activity;
        this.prefs = prefs;
        this.store = store;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;
    }

    /** 记录一条最近访问的真实目录（自动去重并移至队首）。 */
    public void recordVisit(ManagerStore.Node dir) {
        if (dir == null || dir.archive != null || dir.uri == null) return;
        try {
            String uriStr = dir.uri.toString();
            JSONArray old = new JSONArray(prefs.getString(KEY_HISTORY, "[]"));
            JSONArray next = new JSONArray();
            next.put(new JSONObject()
                    .put("name", dir.name == null ? "" : dir.name)
                    .put("path", dir.displayPath())
                    .put("uri", uriStr));
            for (int i = 0; i < old.length() && next.length() < MAX_HISTORY; i++) {
                JSONObject item = old.optJSONObject(i);
                if (item == null) continue;
                if (uriStr.equals(item.optString("uri"))) continue;
                next.put(item);
            }
            prefs.edit().putString(KEY_HISTORY, next.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** 收藏指定目录（兼容旧版 URI 去重，支持备注名）。 */
    public void addBookmark(ManagerStore.Node dir, String customLabel) {
        if (dir == null) return;
        if (dir.archive != null) {
            // 若在压缩包内点击收藏，贴心收藏压缩包宿主目录或压缩包本身位置
            if (dir.parent != null && dir.parent.archive == null) {
                dir = dir.parent;
            } else {
                Toast.makeText(activity, "请收藏压缩包所在的真实目录", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        try {
            JSONArray arr = loadBookmarks();
            String uriStr = dir.uri.toString();
            for (int i = 0; i < arr.length(); i++) {
                if (uriStr.equals(arr.getJSONObject(i).optString("uri"))) {
                    Toast.makeText(activity, "已在收藏夹中：" + dir.name, Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            String title = (customLabel == null || customLabel.trim().isEmpty()) ? dir.name : customLabel.trim();
            arr.put(new JSONObject()
                    .put("name", title)
                    .put("path", dir.displayPath())
                    .put("uri", uriStr));
            prefs.edit().putString(KEY_BOOKMARKS, arr.toString()).apply();
            Toast.makeText(activity, "★ 已加入书签：" + title, Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {}
    }

    public JSONArray loadBookmarks() {
        try {
            return new JSONArray(prefs.getString(KEY_BOOKMARKS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public JSONArray loadHistory() {
        try {
            return new JSONArray(prefs.getString(KEY_HISTORY, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /**
     * 打开 MT 风格三合一快速导航面板（存储与常用目录 / 书签收藏夹 / 最近访问历史）。
     */
    public void showNavigationDrawer(int paneIndex, ManagerStore.Node currentDir, NavigationHost host) {
        int dp8 = ToolUi.dp(activity, 8);
        int dp12 = ToolUi.dp(activity, 12);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp12, dp8, dp12, dp8);

        // 顶部分段选项卡：[存储与常用] [★ 书签] [🕒 历史]
        LinearLayout tabRow = new LinearLayout(activity);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(tabRow, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(activity);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp8, 0, dp8);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, ToolUi.dp(activity, 390)));

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle((paneIndex == 0 ? "左窗口" : "右窗口") + " · 快速位置与书签")
                .setView(root)
                .setPositiveButton("★ 收藏当前目录", (d, w) -> addBookmark(currentDir, null))
                .setNeutralButton("远程连接", (d, w) -> host.openRemotePanel())
                .setNegativeButton("关闭", null)
                .create();

        Button tabStorage = createTabButton("存储与常用");
        Button tabBookmarks = createTabButton("★ 书签收藏");
        Button tabHistory = createTabButton("🕒 访问历史");
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(0, ToolUi.dp(activity, 48), 1);
        tabLp.setMargins(dp8 / 2, 0, dp8 / 2, 0);
        tabRow.addView(tabStorage, tabLp);
        tabRow.addView(tabBookmarks, tabLp);
        tabRow.addView(tabHistory, tabLp);

        Runnable[] switchers = new Runnable[3];
        switchers[0] = () -> {
            highlightTab(tabStorage, tabBookmarks, tabHistory, 0);
            populateStorageAndShortcuts(content, paneIndex, dialog, host);
        };
        switchers[1] = () -> {
            highlightTab(tabStorage, tabBookmarks, tabHistory, 1);
            populateBookmarks(content, paneIndex, dialog, host, switchers[1]);
        };
        switchers[2] = () -> {
            highlightTab(tabStorage, tabBookmarks, tabHistory, 2);
            populateHistory(content, paneIndex, dialog, host, switchers[2]);
        };

        tabStorage.setOnClickListener(v -> switchers[0].run());
        tabBookmarks.setOnClickListener(v -> switchers[1].run());
        tabHistory.setOnClickListener(v -> switchers[2].run());

        switchers[0].run();
        dialog.show();
    }

    private Button createTabButton(String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setPadding(0, 0, 0, 0);
        ToolUi.text(b, ink, 13);
        return b;
    }

    private void highlightTab(Button b0, Button b1, Button b2, int activeIdx) {
        Button[] all = {b0, b1, b2};
        for (int i = 0; i < 3; i++) {
            boolean sel = i == activeIdx;
            all[i].setTextColor(sel ? surface : ink);
            all[i].setBackground(ToolUi.fill(
                    sel ? accent : Color.TRANSPARENT,
                    ToolUi.dp(activity, 10),
                    sel ? Color.TRANSPARENT : muted,
                    sel ? 0 : ToolUi.dp(activity, 1)));
        }
    }

    private void populateStorageAndShortcuts(
            LinearLayout box, int paneIndex, AlertDialog dialog, NavigationHost host) {
        box.removeAllViews();
        addSectionTitle(box, "存储卷与工作区");
        List<ManagerStore.StorageVolumeItem> volumes = store.listStorageVolumes();
        for (int i = 0; i < volumes.size(); i++) {
            final int idx = i;
            ManagerStore.StorageVolumeItem vol = volumes.get(i);
            addClickableItem(box, vol.title, vol.subtitle, () -> {
                dialog.dismiss();
                if (idx == 0) host.openLocalSharedRoot(paneIndex);
                else host.navigateToLocalDir(paneIndex, vol.rootDir);
            }, null);
        }

        addSectionTitle(box, "外部来源与云端协议");
        addClickableItem(box, "🌐 远程连接 (SFTP / SMB / FTP / WebDAV)",
                "连接 NAS、Linux 服务器或电脑共享，下载文件位于上方「远程连接中转站」", () -> {
                    dialog.dismiss();
                    host.openRemotePanel();
                }, null);
        addClickableItem(box, "📂 添加系统文档目录 (云盘 / Termux / OTG)",
                "通过 Android SAF 挂载第三方应用提供的文档树", () -> {
                    dialog.dismiss();
                    host.requestAddSafTree(paneIndex);
                }, null);
        addClickableItem(box, "📄 打开外部单个文件",
                "调用系统选择器挑单个文档查看或校验", () -> {
                    dialog.dismiss();
                    host.pickSingleDocument();
                }, null);

        addSectionTitle(box, "常用目录一键直达");
        File extRoot = Environment.getExternalStorageDirectory();
        String[][] commonDirs = {
                {"📥 Download (系统下载)", "Download"},
                {"📷 DCIM (相机与截图)", "DCIM"},
                {"🖼️ Pictures (图片相册)", "Pictures"},
                {"📑 Documents (文档目录)", "Documents"},
                {"🎬 Movies (视频媒体)", "Movies"},
                {"🎵 Music (音乐音频)", "Music"},
                {"💬 Android/media (微信/QQ等公开媒体目录)", "Android/media"},
                {"📦 Tencent/MicroMsg/Download (传统下载)", "Download/WeiXin"}
        };
        for (String[] pair : commonDirs) {
            File target = new File(extRoot, pair[1]);
            if (target.exists() && target.isDirectory()) {
                addClickableItem(box, pair[0], target.getAbsolutePath(), () -> {
                    dialog.dismiss();
                    host.navigateToLocalDir(paneIndex, target);
                }, null);
            }
        }
    }

    private void populateBookmarks(
            LinearLayout box, int paneIndex, AlertDialog dialog, NavigationHost host, Runnable reloadSelf) {
        box.removeAllViews();
        JSONArray arr = loadBookmarks();
        if (arr.length() == 0) {
            TextView empty = new TextView(activity);
            ToolUi.text(empty, muted, 13);
            empty.setPadding(0, ToolUi.dp(activity, 16), 0, 0);
            empty.setText("暂无收藏书签。\n浏览到任意常用目录后，点击下方「★ 收藏当前目录」即可保存；长按书签可重命名或移除。");
            box.addView(empty);
            return;
        }
        addSectionTitle(box, "点击跳转 · 长按改名或删除");
        for (int i = 0; i < arr.length(); i++) {
            final int pos = i;
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String name = obj.optString("name", "未命名书签");
            String uriStr = obj.optString("uri", "");
            String pathText = obj.optString("path", uriStr);
            addClickableItem(box, "★ " + name, pathText, () -> {
                dialog.dismiss();
                try {
                    ManagerStore.Node target = store.resolve(Uri.parse(uriStr));
                    host.navigateToNode(paneIndex, target);
                } catch (Exception e) {
                    host.showToastOrStatus("书签位置已失效：" + e.getMessage());
                }
            }, () -> showBookmarkManageMenu(arr, pos, reloadSelf));
        }
    }

    private void showBookmarkManageMenu(JSONArray arr, int pos, Runnable reloadSelf) {
        JSONObject item = arr.optJSONObject(pos);
        if (item == null) return;
        String currentName = item.optString("name", "");
        String[] actions = {"修改备注名称", "置顶此书签", "删除此书签"};
        new AlertDialog.Builder(activity)
                .setTitle(currentName)
                .setItems(actions, (d, which) -> {
                    try {
                        if (which == 0) {
                            EditText input = new EditText(activity);
                            input.setSingleLine(true);
                            input.setText(currentName);
                            new AlertDialog.Builder(activity)
                                    .setTitle("修改书签名称")
                                    .setView(input)
                                    .setPositiveButton("保存", (d2, w2) -> {
                                        try {
                                            String n = input.getText().toString().trim();
                                            if (!n.isEmpty()) {
                                                item.put("name", n);
                                                prefs.edit().putString(KEY_BOOKMARKS, arr.toString()).apply();
                                                reloadSelf.run();
                                            }
                                        } catch (Exception ignored) {}
                                    })
                                    .setNegativeButton("取消", null)
                                    .show();
                        } else if (which == 1 && pos > 0) {
                            JSONArray reordered = new JSONArray();
                            reordered.put(item);
                            for (int i = 0; i < arr.length(); i++) {
                                if (i != pos) reordered.put(arr.get(i));
                            }
                            prefs.edit().putString(KEY_BOOKMARKS, reordered.toString()).apply();
                            reloadSelf.run();
                        } else if (which == 2) {
                            String removedUri = item.optString("uri", "");
                            arr.remove(pos);
                            String remainingJson = arr.toString();
                            prefs.edit().putString(KEY_BOOKMARKS, remainingJson).apply();
                            releaseBookmarkGrantIfUnused(removedUri, remainingJson);
                            reloadSelf.run();
                        }
                    } catch (Exception ignored) {}
                })
                .show();
    }

    /**
     * Pure-Java decision helper: returns true if {@code removedUri} is a {@code content://} URI
     * that is no longer referenced by any remaining bookmark or saved ManagerActivity pane.
     */
    public static boolean shouldReleaseBookmarkGrant(
            String removedUri, String remainingBookmarksJson, String... savedPanes) {
        if (removedUri == null || !removedUri.startsWith("content://")) {
            return false;
        }
        if (remainingBookmarksJson != null && !remainingBookmarksJson.isEmpty()) {
            try {
                JSONArray remaining = new JSONArray(remainingBookmarksJson);
                for (int i = 0; i < remaining.length(); i++) {
                    JSONObject obj = remaining.optJSONObject(i);
                    if (obj != null && uriReferencesGrant(obj.optString("uri", ""), removedUri)) {
                        return false;
                    }
                }
            } catch (Exception ignored) {
                return false;
            }
        }
        if (savedPanes != null) {
            for (String savedPane : savedPanes) {
                if (savedPane == null || savedPane.isEmpty()) {
                    continue;
                }
                if (savedPane.startsWith("[")) {
                    try {
                        JSONArray chain = new JSONArray(savedPane);
                        for (int i = 0; i < chain.length(); i++) {
                            if (uriReferencesGrant(chain.optString(i, ""), removedUri)) {
                                return false;
                            }
                        }
                    } catch (Exception ignored) {
                        return false;
                    }
                } else if (uriReferencesGrant(savedPane, removedUri)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean uriReferencesGrant(String candidateUri, String grantUri) {
        if (candidateUri == null || candidateUri.isEmpty()) {
            return false;
        }
        return grantUri.equals(candidateUri) || candidateUri.startsWith(grantUri + "/");
    }

    private void releaseBookmarkGrantIfUnused(String removedUri, String remainingBookmarksJson) {
        String pane0 = prefs.getString("pane0", "");
        String pane1 = prefs.getString("pane1", "");
        if (!shouldReleaseBookmarkGrant(removedUri, remainingBookmarksJson, pane0, pane1)) {
            return;
        }
        try {
            activity.getContentResolver().releasePersistableUriPermission(
                    Uri.parse(removedUri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Grant may already be transient or released.
        }
    }

    private void populateHistory(
            LinearLayout box, int paneIndex, AlertDialog dialog, NavigationHost host, Runnable reloadSelf) {
        box.removeAllViews();
        JSONArray arr = loadHistory();
        if (arr.length() == 0) {
            TextView empty = new TextView(activity);
            ToolUi.text(empty, muted, 13);
            empty.setPadding(0, ToolUi.dp(activity, 16), 0, 0);
            empty.setText("暂无最近访问记录。");
            box.addView(empty);
            return;
        }
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(activity);
        ToolUi.text(title, accent, 12);
        title.setTypeface(null, Typeface.BOLD);
        title.setText("最近访问的目录 (" + arr.length() + ")");
        headerRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button clearBtn = new Button(activity);
        clearBtn.setText("清空历史");
        clearBtn.setAllCaps(false);
        ToolUi.text(clearBtn, muted, 12);
        clearBtn.setBackgroundColor(Color.TRANSPARENT);
        clearBtn.setOnClickListener(v -> {
            prefs.edit().remove(KEY_HISTORY).apply();
            reloadSelf.run();
        });
        headerRow.addView(clearBtn);
        box.addView(headerRow);

        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String name = obj.optString("name", "目录");
            String uriStr = obj.optString("uri", "");
            String pathText = obj.optString("path", uriStr);
            addClickableItem(box, "🕒 " + (name.isEmpty() ? pathText : name), pathText, () -> {
                dialog.dismiss();
                try {
                    ManagerStore.Node target = store.resolve(Uri.parse(uriStr));
                    host.navigateToNode(paneIndex, target);
                } catch (Exception e) {
                    host.showToastOrStatus("历史目录已不存在：" + e.getMessage());
                }
            }, null);
        }
    }

    private void addSectionTitle(LinearLayout box, String text) {
        TextView v = new TextView(activity);
        ToolUi.text(v, accent, 12);
        v.setTypeface(null, Typeface.BOLD);
        v.setPadding(0, ToolUi.dp(activity, 10), 0, ToolUi.dp(activity, 4));
        v.setText(text);
        box.addView(v);
    }

    private void addClickableItem(
            LinearLayout box, String title, String subtitle, Runnable onClick, Runnable onLongClick) {
        int dp8 = ToolUi.dp(activity, 8);
        LinearLayout item = new LinearLayout(activity);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setPadding(dp8, dp8, dp8, dp8);
        item.setBackground(ToolUi.ripple(activity, surface, ToolUi.dp(activity, 8), Color.TRANSPARENT, 0));

        TextView t1 = new TextView(activity);
        ToolUi.text(t1, ink, 14);
        t1.setSingleLine(true);
        t1.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        t1.setText(title);
        item.addView(t1);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView t2 = new TextView(activity);
            ToolUi.text(t2, muted, 11);
            t2.setMaxLines(2);
            t2.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            t2.setText(subtitle);
            item.addView(t2);
        }

        item.setOnClickListener(v -> onClick.run());
        if (onLongClick != null) {
            item.setOnLongClickListener(v -> {
                onLongClick.run();
                return true;
            });
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ToolUi.dp(activity, 4);
        box.addView(item, lp);
    }
}
