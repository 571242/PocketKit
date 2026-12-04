package cn.xianhua.pocketkit.manager;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import cn.xianhua.pocketkit.ManagerAlgorithms;
import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.ToolUi;

import java.io.File;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MT 风格文件/文件夹属性详情、Linux 权限位（rwxr-xr-x / 八进制）双向换算修改器、
 * 以及单遍流式全量校验台（CRC32 + MD5 + SHA-1 + SHA-256，支持粘贴目标校验值即时比对）。
 */
public final class PropertiesHashDialog {

    public interface OnMetadataChanged {
        void onChanged(long computedDirSize);
    }

    private PropertiesHashDialog() {}

    /** 打开单个节点或目录的 MT 属性与校验弹窗 */
    public static void show(Activity activity, ManagerStore store, ManagerStore.Node node,
                            int ink, int muted, int surface, int accent,
                            OnMetadataChanged onChanged) {
        if (activity == null || node == null) return;
        int dp12 = ToolUi.dp(activity, 12);
        int dp8 = ToolUi.dp(activity, 8);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        AtomicBoolean cancelled = new AtomicBoolean(false);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp12, dp8, dp12, dp12);
        scroll.addView(box);

        // 1. 基础属性区
        addSectionHeader(activity, box, "基本信息", accent);
        TextView infoView = new TextView(activity);
        ToolUi.text(infoView, ink, 13f);
        infoView.setTextIsSelectable(true);
        StringBuilder baseInfo = new StringBuilder();
        baseInfo.append("名称：").append(node.name).append('\n');
        baseInfo.append("路径：").append(node.displayPath()).append('\n');
        baseInfo.append("类型：").append(node.directory ? "文件夹" : (node.mime == null ? "未知" : node.mime)).append('\n');
        if (!node.directory) {
            baseInfo.append("体积：").append(ManagerAlgorithms.formatBytes(node.size))
                    .append(" (").append(node.size).append(" B)\n");
            if (node.archive != null && node.compressedSize >= 0) {
                baseInfo.append("压缩后：").append(ManagerAlgorithms.formatBytes(node.compressedSize)).append('\n');
            }
        }
        baseInfo.append("修改时间：").append(node.modified > 0 ? ManagerAlgorithms.formatTime(node.modified, true) : "未知");
        if (node.symlink) baseInfo.append("\n链接属性：符号链接 (Symlink)");
        if (node.encrypted) baseInfo.append("\n加密状态：受密码保护");
        infoView.setText(baseInfo.toString());
        box.addView(infoView);

        // 目录异步递归体积统计
        TextView dirStatView = null;
        if (node.directory) {
            dirStatView = new TextView(activity);
            ToolUi.text(dirStatView, accent, 13f);
            dirStatView.setPadding(0, dp8, 0, dp8);
            dirStatView.setText("正在递归统计目录总体积与子项数…");
            box.addView(dirStatView);
            final TextView statRef = dirStatView;
            exec.execute(() -> {
                long[] stats = new long[3]; // [bytes, files, dirs]
                countDirRecursive(store, node, stats, cancelled, 0);
                if (!cancelled.get()) {
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        statRef.setText("总大小：" + ManagerAlgorithms.formatBytes(stats[0])
                                + " · " + stats[1] + " 个文件 · " + stats[2] + " 个子目录");
                        if (onChanged != null) onChanged.onChanged(stats[0]);
                    });
                }
            });
        }

        // 复制路径按钮
        Button copyPathBtn = makeBtn(activity, "复制完整路径", accent, () ->
                copyToClipboard(activity, "文件路径", node.displayPath()));
        box.addView(copyPathBtn);

        // 2. Linux 权限位换算与本机权限修改区（rwxr-xr-x <-> 八进制 0755）
        if (node.archive == null && "file".equals(node.uri.getScheme())) {
            addSectionHeader(activity, box, "权限属性与八进制换算", accent);
            File localFile = new File(node.uri.getPath());
            int initMode = node.mode >= 0 ? node.mode : ManagerAlgorithms.readLocalMode(localFile);
            if (initMode < 0) initMode = node.directory ? 0755 : 0644;
            buildPermissionSection(activity, box, localFile, initMode, ink, muted, accent, onChanged);
        }

        // 3. 文件全量校验区（CRC32 + MD5 + SHA-1 + SHA-256 + 粘贴比对）
        if (!node.directory) {
            addSectionHeader(activity, box, "文件哈希校验与即时比对", accent);
            buildHashSection(activity, box, store, node, exec, cancelled, ink, muted, surface, accent);
        }

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("属性 · " + node.name)
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        dialog.setOnDismissListener(d -> {
            cancelled.set(true);
            exec.shutdownNow();
        });
        dialog.show();
    }

    /** 快捷打开纯文件校验台 */
    public static void showHashOnly(Activity activity, ManagerStore store, ManagerStore.Node node,
                                    int ink, int muted, int surface, int accent) {
        show(activity, store, node, ink, muted, surface, accent, null);
    }

    private static void buildPermissionSection(Activity activity, LinearLayout parent, File localFile,
                                               int initialMode, int ink, int muted, int accent,
                                               OnMetadataChanged onChanged) {
        TextView rwxPreview = new TextView(activity);
        rwxPreview.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        ToolUi.text(rwxPreview, ink, 13.5f);
        parent.addView(rwxPreview);

        String[] rowLabels = {"所有者 (Owner)", "用户组 (Group)", "其他人 (Other)"};
        int[] bits = {0400, 0200, 0100, 0040, 0020, 0010, 0004, 0002, 0001};
        String[] colNames = {"读(r)", "写(w)", "执行(x)"};
        CheckBox[] boxes = new CheckBox[9];
        boolean[] syncing = {false};

        EditText octalInput = new EditText(activity);
        octalInput.setSingleLine(true);
        octalInput.setHint("八进制权限，如 0755 或 0644");
        octalInput.setTypeface(Typeface.MONOSPACE);

        Runnable refreshFromBoxes = () -> {
            int mode = 0;
            for (int i = 0; i < 9; i++) {
                if (boxes[i].isChecked()) mode |= bits[i];
            }
            rwxPreview.setText("符号：" + (localFile.isDirectory() ? "d" : "-")
                    + ManagerAlgorithms.modeToRwx(mode) + "   八进制：" + ManagerAlgorithms.modeToOctal(mode));
            if (!syncing[0]) {
                syncing[0] = true;
                octalInput.setText(ManagerAlgorithms.modeToOctal(mode));
                syncing[0] = false;
            }
        };

        for (int r = 0; r < 3; r++) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView lbl = new TextView(activity);
            ToolUi.text(lbl, muted, 12f);
            lbl.setText(rowLabels[r]);
            row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
            for (int c = 0; c < 3; c++) {
                int idx = r * 3 + c;
                CheckBox cb = new CheckBox(activity);
                cb.setText(colNames[c]);
                cb.setTextSize(12f);
                cb.setChecked((initialMode & bits[idx]) != 0);
                cb.setOnCheckedChangeListener((b, isChecked) -> {
                    if (!syncing[0]) refreshFromBoxes.run();
                });
                boxes[idx] = cb;
                row.addView(cb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            parent.addView(row);
        }

        LinearLayout octalRow = new LinearLayout(activity);
        octalRow.setOrientation(LinearLayout.HORIZONTAL);
        octalRow.setGravity(Gravity.CENTER_VERTICAL);
        octalRow.addView(octalInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button applyBtn = makeBtn(activity, "应用权限", accent, () -> {
            try {
                int targetMode = ManagerAlgorithms.parseOctalMode(octalInput.getText().toString());
                boolean ok = ManagerAlgorithms.applyLocalMode(localFile, targetMode);
                Toast.makeText(activity,
                        ok ? "已应用权限 " + ManagerAlgorithms.modeToOctal(targetMode)
                                : "系统存储文件系统（如 FUSE/FAT）限制，部分权限位无法修改",
                        Toast.LENGTH_LONG).show();
                if (ok && onChanged != null) onChanged.onChanged(-1L);
            } catch (Exception ex) {
                Toast.makeText(activity, ex.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        octalRow.addView(applyBtn);
        parent.addView(octalRow);

        octalInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (syncing[0]) return;
                try {
                    int mode = ManagerAlgorithms.parseOctalMode(s.toString());
                    syncing[0] = true;
                    for (int i = 0; i < 9; i++) {
                        boxes[i].setChecked((mode & bits[i]) != 0);
                    }
                    rwxPreview.setText("符号：" + (localFile.isDirectory() ? "d" : "-")
                            + ManagerAlgorithms.modeToRwx(mode) + "   八进制：" + ManagerAlgorithms.modeToOctal(mode));
                    syncing[0] = false;
                } catch (Exception ignored) {}
            }
        });
        refreshFromBoxes.run();
    }

    private static void buildHashSection(Activity activity, LinearLayout parent,
                                         ManagerStore store, ManagerStore.Node node,
                                         ExecutorService exec, AtomicBoolean cancelled,
                                         int ink, int muted, int surface, int accent) {
        TextView statusView = new TextView(activity);
        ToolUi.text(statusView, muted, 12.5f);
        statusView.setText("正在单遍流式计算 CRC32 / MD5 / SHA-1 / SHA-256…");
        parent.addView(statusView);

        LinearLayout resultsBox = new LinearLayout(activity);
        resultsBox.setOrientation(LinearLayout.VERTICAL);
        parent.addView(resultsBox);

        EditText compareInput = new EditText(activity);
        compareInput.setSingleLine(true);
        compareInput.setHint("粘贴官方校验值（支持 CRC32 / MD5 / SHA-1 / SHA-256 自动比对）");
        compareInput.setTypeface(Typeface.MONOSPACE);
        parent.addView(compareInput);

        TextView compareResult = new TextView(activity);
        ToolUi.text(compareResult, muted, 13f);
        parent.addView(compareResult);

        final ManagerAlgorithms.FullHashes[] computedRef = {null};
        Runnable evaluateCompare = () -> {
            String expected = compareInput.getText().toString().trim();
            if (expected.isEmpty()) {
                compareResult.setText("");
                return;
            }
            if (computedRef[0] == null) {
                compareResult.setText("等待哈希计算完成后自动比对…");
                compareResult.setTextColor(muted);
                return;
            }
            String matchedAlgo = ManagerAlgorithms.matchExpectedHash(computedRef[0], expected);
            if (matchedAlgo != null) {
                compareResult.setText("✅ 校验完全一致！命中算法：" + matchedAlgo);
                compareResult.setTextColor(Color.parseColor("#1B7F3B"));
            } else {
                compareResult.setText("❌ 校验值不匹配（请核对文件是否完整或算法是否正确）");
                compareResult.setTextColor(Color.parseColor("#B3261E"));
            }
        };

        compareInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { evaluateCompare.run(); }
        });

        exec.execute(() -> {
            try (InputStream in = store.input(node)) {
                ManagerAlgorithms.FullHashes h = ManagerAlgorithms.computeFullHashes(in, done -> {
                    if (cancelled.get()) throw new java.io.InterruptedIOException("已取消");
                });
                computedRef[0] = h;
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    statusView.setText("计算完成（共读取 " + ManagerAlgorithms.formatBytes(h.bytes) + "），点任意行可复制：");
                    resultsBox.removeAllViews();
                    addHashRow(activity, resultsBox, "CRC32", h.crc32, ink, muted, surface);
                    addHashRow(activity, resultsBox, "MD5", h.md5, ink, muted, surface);
                    addHashRow(activity, resultsBox, "SHA-1", h.sha1, ink, muted, surface);
                    addHashRow(activity, resultsBox, "SHA-256", h.sha256, ink, muted, surface);
                    evaluateCompare.run();
                });
            } catch (Throwable ex) {
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        statusView.setText("哈希计算失败：" + ex.getMessage());
                    }
                });
            }
        });
    }

    private static void addHashRow(Activity activity, LinearLayout parent, String algo, String value,
                                   int ink, int muted, int surface) {
        TextView row = new TextView(activity);
        row.setTypeface(Typeface.MONOSPACE);
        ToolUi.text(row, ink, 11.5f);
        row.setText(algo + ":\n" + value);
        int p = ToolUi.dp(activity, 8);
        row.setPadding(p, p / 2, p, p / 2);
        row.setBackground(ToolUi.fill(surface, ToolUi.dp(activity, 8), muted, ToolUi.dp(activity, 0.5f)));
        row.setOnClickListener(v -> copyToClipboard(activity, algo, value));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ToolUi.dp(activity, 5);
        parent.addView(row, lp);
    }

    private static void countDirRecursive(ManagerStore store, ManagerStore.Node dir,
                                          long[] stats, AtomicBoolean cancelled, int depth) {
        if (cancelled.get() || depth > 24) return;
        List<ManagerStore.Node> children;
        try {
            children = store.list(dir);
        } catch (Exception ignored) {
            return;
        }
        for (ManagerStore.Node c : children) {
            if (cancelled.get()) return;
            if (c.directory) {
                stats[2]++;
                if (!c.symlink) {
                    countDirRecursive(store, c, stats, cancelled, depth + 1);
                }
            } else {
                stats[1]++;
                if (c.size > 0) stats[0] += c.size;
            }
        }
    }

    private static void addSectionHeader(Activity activity, LinearLayout parent, String title, int accent) {
        TextView tv = new TextView(activity);
        tv.setText(title);
        ToolUi.text(tv, accent, 13.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, ToolUi.dp(activity, 12), 0, ToolUi.dp(activity, 4));
        parent.addView(tv);
    }

    private static Button makeBtn(Activity activity, String label, int accent, Runnable action) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, accent, 13f);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private static void copyToClipboard(Context context, String label, String text) {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(context, "已复制" + label, Toast.LENGTH_SHORT).show();
        }
    }
}
