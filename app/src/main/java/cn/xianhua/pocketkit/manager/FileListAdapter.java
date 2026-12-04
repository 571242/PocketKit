package cn.xianhua.pocketkit.manager;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.TextView;
import cn.xianhua.pocketkit.ManagerAlgorithms;
import cn.xianhua.pocketkit.ManagerStore;
import cn.xianhua.pocketkit.ToolUi;
import java.io.File;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 真·MT 风格高密度双窗文件列表适配器。
 *
 * <p>交互特性：
 * <ul>
 *   <li>左侧 44dp 图标热区支持直接单击勾选/取消多选（无需长按即可极速点选多个文件）；</li>
 *   <li>右侧文本主体单击直接进入目录/压缩包或打开文件菜单，长按弹出完整上下文菜单；</li>
 *   <li>内置异步双线程缩略图加载器：本地 {@code .apk} 自动提取真实应用图标，本地图片采样轻量缩略图。</li>
 * </ul>
 */
public final class FileListAdapter extends BaseAdapter {

    public interface ItemInteraction {
        void onIconClick(int position, ManagerStore.Node node);
        void onBodyClick(int position, ManagerStore.Node node);
        void onItemLongClick(int position, ManagerStore.Node node);
    }

    private final Context context;
    private final PaneState pane;
    private final int ink, muted, surface, accent;
    private final boolean dark;
    private final ItemInteraction listener;

    private static final LruCache<String, Bitmap> THUMB_CACHE = new LruCache<>(96);
    private static final Set<String> LOADING_KEYS = ConcurrentHashMap.newKeySet();
    private static final ExecutorService THUMB_POOL = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "mt-thumb");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public FileListAdapter(
            Context context,
            PaneState pane,
            int ink,
            int muted,
            int surface,
            int accent,
            boolean dark,
            ItemInteraction listener) {
        this.context = context;
        this.pane = pane;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;
        this.dark = dark;
        this.listener = listener;
    }

    @Override public int getCount() {
        return pane.visible.size();
    }

    @Override public ManagerStore.Node getItem(int position) {
        return position >= 0 && position < pane.visible.size() ? pane.visible.get(position) : null;
    }

    @Override public long getItemId(int position) {
        return position;
    }

    @Override public View getView(int position, View convertView, ViewGroup parent) {
        RowHolder holder;
        if (convertView == null || !(convertView.getTag() instanceof RowHolder)) {
            holder = buildRow();
            convertView = holder.root;
            convertView.setTag(holder);
        } else {
            holder = (RowHolder) convertView.getTag();
        }
        ManagerStore.Node node = getItem(position);
        if (node == null) return convertView;

        String loc = node.location();
        boolean checked = pane.selected.contains(loc);
        boolean highlighted = Objects.equals(pane.highlight, loc);

        if (checked) {
            holder.root.setBackgroundColor(Color.argb(dark ? 68 : 42,
                    Color.red(accent), Color.green(accent), Color.blue(accent)));
        } else if (highlighted) {
            holder.root.setBackgroundColor(Color.argb(dark ? 54 : 34, 245, 166, 35));
        } else {
            holder.root.setBackgroundColor(Color.TRANSPARENT);
        }

        // 文件名标题（含符号链接、加密标记）
        StringBuilder title = new StringBuilder();
        if (node.encrypted) title.append("🔒 ");
        if (node.symlink) title.append("⇢ ");
        title.append(node.name == null ? "" : node.name);
        if (node.directory && !title.toString().endsWith("/")) {
            // 简洁干净，文件夹由左侧金色文件夹徽章明确区分
        }
        holder.nameView.setText(title.toString());
        holder.nameView.setTypeface(null, node.directory ? Typeface.BOLD : Typeface.NORMAL);
        holder.nameView.setTextColor(checked ? accent : ink);

        // 副信息行（大小/子项数 + 时间 + 权限）
        holder.metaView.setText(buildSubtitle(node));

        // 图标徽章与异步缩略图
        Bitmap thumb = resolveThumbnailIfNeeded(node, holder.badgeView);
        holder.badgeView.bind(node, checked, accent, dark, thumb);

        holder.badgeHitArea.setOnClickListener(v -> listener.onIconClick(position, node));
        holder.textContainer.setOnClickListener(v -> listener.onBodyClick(position, node));
        holder.textContainer.setOnLongClickListener(v -> {
            listener.onItemLongClick(position, node);
            return true;
        });
        holder.badgeHitArea.setOnLongClickListener(v -> {
            listener.onItemLongClick(position, node);
            return true;
        });
        return convertView;
    }

    private String buildSubtitle(ManagerStore.Node n) {
        StringBuilder sb = new StringBuilder();
        if (n.directory) {
            Long calcSize = pane.computedDirSizes.get(n.location());
            if (calcSize != null && calcSize >= 0) {
                sb.append(ManagerAlgorithms.formatBytes(calcSize));
            } else if (n.childCount >= 0) {
                sb.append(n.childCount).append(" 项");
            } else {
                sb.append("文件夹");
            }
        } else {
            sb.append(ManagerAlgorithms.formatBytes(n.size));
            if (n.archive != null && n.compressedSize >= 0 && n.size > 0) {
                int ratio = (int) Math.min(100, Math.round(n.compressedSize * 100.0 / n.size));
                sb.append(" (").append(ratio).append("%)");
            }
        }
        if (n.modified > 0) {
            sb.append(" · ").append(ManagerAlgorithms.formatTime(n.modified, false));
        }
        if (n.mode >= 0 && n.archive == null) {
            sb.append(" · ").append(n.directory ? "d" : (n.symlink ? "l" : "-"))
                    .append(ManagerAlgorithms.modeToRwx(n.mode));
        }
        return sb.toString();
    }

    private Bitmap resolveThumbnailIfNeeded(ManagerStore.Node node, BadgeIconView targetView) {
        if (node.directory || node.archive != null || !"file".equals(node.uri.getScheme())) {
            targetView.boundKey = null;
            return null;
        }
        String ext = ManagerAlgorithms.extensionOf(node.name);
        boolean isApk = "apk".equals(ext);
        boolean isImg = "png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext)
                || "webp".equals(ext) || "bmp".equals(ext) || "gif".equals(ext);
        if (!isApk && !isImg) {
            targetView.boundKey = null;
            return null;
        }
        String key = node.uri.getPath() + "@" + node.modified + "@" + node.size;
        targetView.boundKey = key;
        Bitmap cached = THUMB_CACHE.get(key);
        if (cached != null && !cached.isRecycled()) return cached;
        if (LOADING_KEYS.add(key)) {
            final String filePath = node.uri.getPath();
            final Context appCtx = context.getApplicationContext();
            THUMB_POOL.execute(() -> {
                Bitmap loaded = null;
                try {
                    if (isApk) loaded = decodeApkIcon(appCtx, filePath);
                    else loaded = decodeImageThumb(filePath);
                } catch (Throwable ignored) {}
                LOADING_KEYS.remove(key);
                if (loaded != null) {
                    THUMB_CACHE.put(key, loaded);
                    final Bitmap result = loaded;
                    mainHandler.post(() -> {
                        if (key.equals(targetView.boundKey)) {
                            targetView.setThumb(result);
                        }
                    });
                }
            });
        }
        return null;
    }

    private static Bitmap decodeApkIcon(Context appCtx, String apkPath) {
        File f = new File(apkPath);
        if (!f.isFile() || !f.canRead()) return null;
        PackageManager pm = appCtx.getPackageManager();
        PackageInfo pi = pm.getPackageArchiveInfo(apkPath, 0);
        if (pi == null || pi.applicationInfo == null) return null;
        ApplicationInfo ai = pi.applicationInfo;
        ai.sourceDir = apkPath;
        ai.publicSourceDir = apkPath;
        Drawable d = ai.loadIcon(pm);
        if (d == null) return null;
        int px = 96;
        Bitmap bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        d.setBounds(0, 0, px, px);
        d.draw(c);
        return bmp;
    }

    private static Bitmap decodeImageThumb(String imgPath) {
        File f = new File(imgPath);
        if (!f.isFile() || !f.canRead() || f.length() > 32L * 1024 * 1024) return null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(imgPath, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
        int sample = 1;
        int target = 96;
        while (opts.outWidth / (sample * 2) >= target && opts.outHeight / (sample * 2) >= target) {
            sample *= 2;
        }
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(imgPath, opts);
    }

    private RowHolder buildRow() {
        int dp4 = ToolUi.dp(context, 4);
        int dp6 = ToolUi.dp(context, 6);
        int dp8 = ToolUi.dp(context, 8);
        int dp34 = ToolUi.dp(context, 34);
        int dp44 = ToolUi.dp(context, 44);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ToolUi.dp(context, 52));
        row.setPadding(dp4, dp4, dp6, dp4);

        LinearLayout badgeHit = new LinearLayout(context);
        badgeHit.setGravity(Gravity.CENTER);
        BadgeIconView badge = new BadgeIconView(context);
        badgeHit.addView(badge, new LinearLayout.LayoutParams(dp34, dp34));
        row.addView(badgeHit, new LinearLayout.LayoutParams(dp44, dp44));

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setPadding(dp4, dp4 / 2, dp4, dp4 / 2);

        TextView nameView = new TextView(context);
        ToolUi.text(nameView, ink, 13.5f);
        nameView.setMaxLines(2);
        nameView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        textCol.addView(nameView, new LinearLayout.LayoutParams(-1, -2));

        TextView metaView = new TextView(context);
        ToolUi.text(metaView, muted, 10.5f);
        metaView.setSingleLine(true);
        metaView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(metaView, new LinearLayout.LayoutParams(-1, -2));

        row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1));

        RowHolder holder = new RowHolder();
        holder.root = row;
        holder.badgeHitArea = badgeHit;
        holder.badgeView = badge;
        holder.textContainer = textCol;
        holder.nameView = nameView;
        holder.metaView = metaView;
        return holder;
    }

    private static final class RowHolder {
        LinearLayout root;
        LinearLayout badgeHitArea;
        BadgeIconView badgeView;
        LinearLayout textContainer;
        TextView nameView;
        TextView metaView;
    }

    /** 纯 Canvas 高清自绘圆角文件类型徽章视图（支持选中对勾态与圆角裁剪缩略图）。 */
    static final class BadgeIconView extends View {
        String boundKey;
        private boolean directory;
        private boolean inArchive;
        private boolean checked;
        private int accentColor;
        private int badgeColor;
        private String badgeText = "";
        private Bitmap thumb;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Path clipPath = new Path();

        BadgeIconView(Context context) {
            super(context);
        }

        void setThumb(Bitmap bmp) {
            this.thumb = bmp;
            invalidate();
        }

        void bind(ManagerStore.Node node, boolean checked, int accent, boolean dark, Bitmap thumb) {
            this.directory = node.directory;
            this.inArchive = node.archive != null;
            this.checked = checked;
            this.accentColor = accent;
            this.thumb = thumb;

            if (node.directory) {
                this.badgeColor = Color.parseColor(dark ? "#D99B26" : "#F2A922");
                this.badgeText = "";
            } else {
                String ext = ManagerAlgorithms.extensionOf(node.name);
                this.badgeColor = pickColorForExt(ext, dark);
                this.badgeText = pickLabelForExt(ext);
            }
            invalidate();
        }

        private static int pickColorForExt(String ext, boolean dark) {
            switch (ext) {
                case "apk":
                case "apks":
                case "xapk":
                    return Color.parseColor(dark ? "#2E9E5B" : "#1E8E4E");
                case "zip":
                case "7z":
                case "rar":
                case "tar":
                case "gz":
                case "xz":
                case "bz2":
                case "jar":
                case "aar":
                    return Color.parseColor(dark ? "#8E5CE6" : "#7B42E0");
                case "java":
                case "kt":
                case "xml":
                case "json":
                case "sh":
                case "py":
                case "js":
                case "ts":
                case "c":
                case "cpp":
                case "h":
                case "smali":
                case "html":
                case "css":
                    return Color.parseColor(dark ? "#2A85D2" : "#1A73E8");
                case "txt":
                case "md":
                case "log":
                case "ini":
                case "conf":
                case "yaml":
                case "yml":
                case "properties":
                    return Color.parseColor(dark ? "#4F7492" : "#546E7A");
                case "pdf":
                    return Color.parseColor(dark ? "#D64545" : "#C62828");
                case "png":
                case "jpg":
                case "jpeg":
                case "webp":
                case "gif":
                case "bmp":
                    return Color.parseColor(dark ? "#26A69A" : "#00897B");
                case "mp4":
                case "mkv":
                case "avi":
                case "mov":
                case "mp3":
                case "flac":
                case "wav":
                case "m4a":
                    return Color.parseColor(dark ? "#EC407A" : "#D81B60");
                case "so":
                case "dex":
                case "bin":
                case "img":
                    return Color.parseColor(dark ? "#5C6BC0" : "#3949AB");
                default:
                    return Color.parseColor(dark ? "#52657C" : "#78889C");
            }
        }

        private static String pickLabelForExt(String ext) {
            if (ext == null || ext.isEmpty()) return "FILE";
            String upper = ext.toUpperCase(Locale.ROOT);
            if ("PROPERTIES".equals(upper)) return "PROP";
            if ("MARKDOWN".equals(upper)) return "MD";
            return upper.length() > 4 ? upper.substring(0, 4) : upper;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = w * 0.24f;
            rect.set(1f, 1f, w - 1f, h - 1f);

            if (checked) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(accentColor);
                canvas.drawRoundRect(rect, r, r, paint);
                // 绘制醒目白色对勾
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(Color.WHITE);
                paint.setStrokeWidth(Math.max(2.5f, w * 0.085f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                Path check = new Path();
                check.moveTo(w * 0.27f, h * 0.52f);
                check.lineTo(w * 0.44f, h * 0.69f);
                check.lineTo(w * 0.74f, h * 0.34f);
                canvas.drawPath(check, paint);
                return;
            }

            if (thumb != null && !thumb.isRecycled()) {
                int save = canvas.save();
                clipPath.reset();
                clipPath.addRoundRect(rect, r, r, Path.Direction.CW);
                canvas.clipPath(clipPath);
                canvas.drawBitmap(thumb, null, rect, paint);
                canvas.restoreToCount(save);
                return;
            }

            if (directory) {
                // 绘制精致的立体感文件夹造型
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(badgeColor);
                RectF tab = new RectF(w * 0.10f, h * 0.18f, w * 0.48f, h * 0.38f);
                canvas.drawRoundRect(tab, r * 0.45f, r * 0.45f, paint);
                RectF body = new RectF(w * 0.08f, h * 0.28f, w * 0.92f, h * 0.84f);
                canvas.drawRoundRect(body, r * 0.6f, r * 0.6f, paint);
                paint.setColor(Color.argb(48, 255, 255, 255));
                RectF flap = new RectF(w * 0.08f, h * 0.40f, w * 0.92f, h * 0.84f);
                canvas.drawRoundRect(flap, r * 0.5f, r * 0.5f, paint);
                if (inArchive) {
                    // 压缩包内虚拟文件夹绘制拉链点阵标识
                    paint.setColor(Color.argb(180, 255, 255, 255));
                    float cx = w * 0.75f;
                    for (int i = 0; i < 3; i++) {
                        canvas.drawCircle(cx, h * (0.46f + i * 0.11f), w * 0.035f, paint);
                    }
                }
                return;
            }

            // 普通文件彩色圆角徽章 + 扩展名缩写
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeColor);
            canvas.drawRoundRect(rect, r, r, paint);

            paint.setColor(Color.WHITE);
            paint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(badgeText.length() >= 4 ? w * 0.25f : w * 0.29f);
            Paint.FontMetrics fm = paint.getFontMetrics();
            float baseline = h / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(badgeText, w / 2f, baseline, paint);
        }
    }
}
