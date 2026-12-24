package cn.xianhua.pocketkit.stamp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Local-only transparent stamp and signature vault under {@code getFilesDir()/stamps/}.
 * Stores lossless PNG files plus a small JSON index; never uploads or writes to shared storage.
 */
public final class StampLibrary {

    public static final class StampItem {
        public final String id;
        public final String name;
        public final String fileName;
        public final int width;
        public final int height;
        public final long createdAt;

        public StampItem(String id, String name, String fileName, int width, int height, long createdAt) {
            this.id = id;
            this.name = name;
            this.fileName = fileName;
            this.width = width;
            this.height = height;
            this.createdAt = createdAt;
        }
    }

    private static final String DIR_NAME = "stamps";
    private static final String INDEX_FILE = "index.json";

    private StampLibrary() { }

    public static File dir(Context ctx) throws IOException {
        File d = new File(ctx.getFilesDir(), DIR_NAME);
        if (!d.isDirectory() && !d.mkdirs()) {
            throw new IOException("无法创建图章库目录");
        }
        return d;
    }

    public static synchronized List<StampItem> list(Context ctx) {
        List<StampItem> items = new ArrayList<>();
        try {
            File root = dir(ctx);
            File idx = new File(root, INDEX_FILE);
            if (!idx.isFile()) return items;
            String text = new String(Files.readAllBytes(idx.toPath()), StandardCharsets.UTF_8);
            JSONArray arr = new JSONArray(text);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String fileName = o.optString("file", "");
                if (fileName.isEmpty() || !new File(root, fileName).isFile()) continue;
                items.add(new StampItem(
                        o.optString("id", UUID.randomUUID().toString()),
                        o.optString("name", "未命名图章"),
                        fileName,
                        o.optInt("w", 1),
                        o.optInt("h", 1),
                        o.optLong("t", 0L)));
            }
        } catch (Exception ignored) { }
        return items;
    }

    public static synchronized StampItem save(Context ctx, String rawName, Bitmap bitmap) throws IOException {
        if (bitmap == null || bitmap.isRecycled()) throw new IOException("图章图像无效");
        File root = dir(ctx);
        String id = UUID.randomUUID().toString().substring(0, 8);
        String fileName = "stamp-" + System.currentTimeMillis() + "-" + id + ".png";
        File target = new File(root, fileName);
        try (FileOutputStream out = new FileOutputStream(target)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IOException("保存图章 PNG 失败");
            }
        }
        String name = (rawName == null || rawName.trim().isEmpty()) ? "图章" : rawName.trim();
        StampItem item = new StampItem(id, name, fileName, bitmap.getWidth(), bitmap.getHeight(), System.currentTimeMillis());
        List<StampItem> all = list(ctx);
        all.add(0, item);
        writeIndex(root, all);
        return item;
    }

    public static synchronized void rename(Context ctx, String id, String newName) throws IOException {
        String clean = newName == null ? "" : newName.trim();
        if (clean.isEmpty()) throw new IOException("名称不能为空");
        List<StampItem> all = list(ctx);
        List<StampItem> updated = new ArrayList<>(all.size());
        for (StampItem item : all) {
            if (item.id.equals(id)) {
                updated.add(new StampItem(item.id, clean, item.fileName, item.width, item.height, item.createdAt));
            } else {
                updated.add(item);
            }
        }
        writeIndex(dir(ctx), updated);
    }

    public static synchronized void delete(Context ctx, String id) throws IOException {
        File root = dir(ctx);
        List<StampItem> all = list(ctx);
        List<StampItem> kept = new ArrayList<>(all.size());
        for (StampItem item : all) {
            if (item.id.equals(id)) {
                new File(root, item.fileName).delete();
            } else {
                kept.add(item);
            }
        }
        writeIndex(root, kept);
    }

    public static Bitmap loadBitmap(Context ctx, StampItem item) {
        if (item == null) return null;
        try {
            File file = new File(dir(ctx), item.fileName);
            if (!file.isFile()) return null;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        } catch (IOException | OutOfMemoryError ex) {
            return null;
        }
    }

    public static File fileOf(Context ctx, StampItem item) throws IOException {
        return new File(dir(ctx), item.fileName);
    }

    /** Renders crisp transparent text stamp (date, "仅限XXX使用", etc.). */
    public static Bitmap renderTextStamp(String text, int color, boolean framed) {
        String clean = text == null || text.trim().isEmpty() ? "日期" : text.trim();
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        paint.setTextSize(88f);
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        Rect bounds = new Rect();
        paint.getTextBounds(clean, 0, clean.length(), bounds);
        int padX = framed ? 46 : 24;
        int padY = framed ? 34 : 20;
        int w = Math.max(64, Math.ceil(paint.measureText(clean)) > bounds.width()
                ? (int) Math.ceil(paint.measureText(clean)) + padX * 2
                : bounds.width() + padX * 2);
        int h = Math.max(48, bounds.height() + padY * 2);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        if (framed) {
            Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            border.setColor(color);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(7f);
            canvas.drawRoundRect(8f, 8f, w - 8f, h - 8f, 16f, 16f, border);
        }
        Paint.FontMetrics fm = paint.getFontMetrics();
        float x = (w - paint.measureText(clean)) * 0.5f;
        float y = (h - (fm.ascent + fm.descent)) * 0.5f;
        canvas.drawText(clean, x, y, paint);
        return bmp;
    }

    /** Creates an auto-trimmed ARGB Bitmap from a pixel buffer using {@link StampCutout#alphaBounds}. */
    public static Bitmap trimmedBitmap(int[] pixels, int width, int height, boolean autoTrim) {
        StampCutout.Bounds b = autoTrim
                ? StampCutout.alphaBounds(pixels, width, height, 8, 0.03f)
                : new StampCutout.Bounds(0, 0, width, height);
        if (b.isEmpty()) return null;
        int[] data = (b.left == 0 && b.top == 0 && b.right == width && b.bottom == height)
                ? pixels
                : StampCutout.crop(pixels, width, height, b);
        Bitmap bmp = Bitmap.createBitmap(b.width(), b.height(), Bitmap.Config.ARGB_8888);
        bmp.setPixels(data, 0, b.width(), 0, 0, b.width(), b.height());
        return bmp;
    }

    private static void writeIndex(File root, List<StampItem> items) throws IOException {
        JSONArray arr = new JSONArray();
        for (StampItem item : items) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", item.id);
                o.put("name", item.name);
                o.put("file", item.fileName);
                o.put("w", item.width);
                o.put("h", item.height);
                o.put("t", item.createdAt);
                arr.put(o);
            } catch (Exception ignored) { }
        }
        File tmp = new File(root, INDEX_FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        }
        File dst = new File(root, INDEX_FILE);
        if (dst.exists() && !dst.delete()) {
            throw new IOException("无法更新图章索引");
        }
        if (!tmp.renameTo(dst)) {
            throw new IOException("无法保存图章索引");
        }
    }

    public static String defaultDateLabel() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(new java.util.Date());
    }

    public static int tintHex(int tint) {
        switch (tint) {
            case StampCutout.TINT_BLACK: return Color.parseColor("#111827");
            case StampCutout.TINT_BLUE: return Color.parseColor("#1D4ED8");
            case StampCutout.TINT_RED: return Color.parseColor("#C62828");
            default: return Color.parseColor("#C62828");
        }
    }
}
