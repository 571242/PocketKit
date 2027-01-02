package cn.xianhua.pocketkit.manager;


import cn.xianhua.pocketkit.UiLifecycle;
import android.app.Activity;
import android.app.AlertDialog;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import cn.xianhua.pocketkit.ManagerAlgorithms;
import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.ToolUi;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可随时安全取消的实时传输 / 压缩 / 删除进度面板。
 * 同时实现 {@link ManagerStore.TransferObserver} 与 {@link ArchiveVfs.TaskProgress}，
 * 内置 120ms UI 节流刷新，显示当前文件、项数进度、累计字节与实时速率。
 */
public final class TransferDialog implements ManagerStore.TransferObserver, ArchiveVfs.TaskProgress {
    private final Activity activity;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final long startTimeMs;

    private AlertDialog dialog;
    private TextView itemLabel;
    private TextView statsLabel;
    private ProgressBar progressBar;

    private volatile String currentName = "";
    private volatile int currentIndex = 0;
    private volatile int totalCount = 0;
    private volatile long lastUiUpdateMs = 0L;
    private volatile long totalBytesDone = 0L;
    private volatile long currentFileBaseBytes = 0L;

    public TransferDialog(Activity activity, String title, int ink, int muted) {
        this.activity = activity;
        this.startTimeMs = SystemClock.elapsedRealtime();

        int dp14 = ToolUi.dp(activity, 14);
        int dp8 = ToolUi.dp(activity, 8);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp14, dp8, dp14, dp8);

        itemLabel = new TextView(activity);
        ToolUi.text(itemLabel, ink, 13.5f);
        itemLabel.setSingleLine(true);
        itemLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        itemLabel.setText("准备中…");
        box.addView(itemLabel);

        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.topMargin = dp8;
        pbLp.bottomMargin = dp8;
        box.addView(progressBar, pbLp);

        statsLabel = new TextView(activity);
        ToolUi.text(statsLabel, muted, 12f);
        statsLabel.setText("正在初始化任务…");
        box.addView(statsLabel);

        dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("取消操作", (d, w) -> {
                    cancelled.set(true);
                    if (statsLabel != null) {
                        statsLabel.setText("正在安全停止当前步骤…");
                    }
                })
                .create();
    }

    public void show() {
        if (!activity.isFinishing() && !activity.isDestroyed()) {
            dialog.show();
        }
    }

    public void dismiss() {
        UiLifecycle.runIfAlive(activity, () -> {
            if (dialog != null && dialog.isShowing()) {
                try {
                    dialog.dismiss();
                } catch (Exception ignored) {}
            }
        });
    }

    @Override
    public boolean isCancelled() {
        return cancelled.get();
    }

    @Override
    public void onFileStart(String name, int currentIndex, int totalCount) {
        this.currentFileBaseBytes = this.totalBytesDone;
        this.currentName = name == null ? "" : name;
        this.currentIndex = currentIndex;
        this.totalCount = totalCount;
        postUpdate(true);
    }

    @Override
    public void onBytesProgress(String name, long transferredBytes) throws IOException {
        if (cancelled.get()) {
            throw new InterruptedIOException("操作已取消");
        }
        this.currentName = name == null ? "" : name;
        this.totalBytesDone = this.currentFileBaseBytes + Math.max(0L, transferredBytes);
        postUpdate(false);
    }

    @Override
    public void onStep(String itemName, long doneBytes, long totalBytes) {
        this.currentName = itemName == null ? "" : itemName;
        this.totalBytesDone = Math.max(this.totalBytesDone, doneBytes);
        postUpdate(false);
    }

    private void postUpdate(boolean force) {
        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastUiUpdateMs < 120L) {
            return;
        }
        lastUiUpdateMs = now;
        final String name = currentName;
        final int idx = currentIndex;
        final int total = totalCount;
        final long bytes = totalBytesDone;
        final long elapsedMs = Math.max(1L, now - startTimeMs);
        final double speedBps = bytes * 1000.0 / elapsedMs;

        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || !dialog.isShowing()) return;
            itemLabel.setText(name.isEmpty() ? "正在处理…" : "当前：" + name);
            if (total > 0) {
                progressBar.setIndeterminate(false);
                progressBar.setMax(total);
                progressBar.setProgress(Math.min(idx, total));
            } else {
                progressBar.setIndeterminate(true);
            }
            StringBuilder sb = new StringBuilder();
            if (total > 0) {
                sb.append("第 ").append(Math.min(idx, total)).append(" / ").append(total).append(" 项 · ");
            }
            sb.append("已传输 ").append(ManagerAlgorithms.formatBytes(bytes));
            if (bytes > 0) {
                sb.append(" · ").append(String.format(Locale.ROOT, "%s/s", ManagerAlgorithms.formatBytes((long) speedBps)));
            }
            if (cancelled.get()) {
                sb.append("（正在取消…）");
            }
            statsLabel.setText(sb.toString());
        });
    }
}
