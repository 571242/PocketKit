package cn.xianhua.pocketkit.media;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Pure-Java one-tap gallery PNG saver for PocketKit.
 *
 * <p>On Android 10+ (API 29+), writes directly into {@link MediaStore.Images.Media#EXTERNAL_CONTENT_URI}
 * under {@code Pictures/PocketKit} using {@code RELATIVE_PATH} and {@code IS_PENDING} without
 * requesting storage permissions or launching a system file picker. On API 26–28, writes into
 * public {@code Pictures/PocketKit} when {@code WRITE_EXTERNAL_STORAGE} is granted, or falls back
 * to app-specific external pictures, and triggers {@link MediaScannerConnection}.
 */
public final class GallerySaver {

    public static final String SUBDIR_NAME = "PocketKit";
    public static final String RELATIVE_PICTURES_PATH = Environment.DIRECTORY_PICTURES + "/" + SUBDIR_NAME;
    public static final String MIME_PNG = "image/png";

    private GallerySaver() {
    }

    /** Metadata returned after a screenshot or image is persisted. */
    public static final class SaveResult {
        public final Uri uri;
        public final String displayName;
        public final String displayPath;

        public SaveResult(Uri uri, String displayName, String displayPath) {
            this.uri = uri;
            this.displayName = displayName;
            this.displayPath = displayPath;
        }
    }

    /** Generates a deterministic-format PNG filename with millisecond precision. */
    public static String buildPngFileName(String prefix, long timestampMs) {
        String safePrefix = sanitizePrefix(prefix);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US);
        return safePrefix + "_" + fmt.format(new Date(timestampMs)) + ".png";
    }

    static String sanitizePrefix(String prefix) {
        if (prefix == null || prefix.trim().isEmpty()) {
            return "PocketKit";
        }
        String cleaned = prefix.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        return cleaned.isEmpty() ? "PocketKit" : cleaned;
    }

    /**
     * Saves a bitmap as a lossless PNG into {@code Pictures/PocketKit}.
     *
     * <p>Must be called from a background thread; does not recycle the caller's bitmap.
     */
    public static SaveResult savePng(Context context, Bitmap bitmap, String prefix) throws IOException {
        if (context == null) {
            throw new IOException("上下文无效，无法保存图片");
        }
        if (bitmap == null || bitmap.isRecycled()) {
            throw new IOException("画面帧无效，无法保存截图");
        }
        String fileName = buildPngFileName(prefix, System.currentTimeMillis());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return saveWithMediaStoreQ(context.getApplicationContext(), bitmap, fileName);
        }
        return saveLegacy(context.getApplicationContext(), bitmap, fileName);
    }

    private static SaveResult saveWithMediaStoreQ(Context context, Bitmap bitmap, String fileName) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Images.Media.MIME_TYPE, MIME_PNG);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PICTURES_PATH);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            throw new IOException("无法在相册中创建图片记录");
        }

        boolean completed = false;
        try {
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    throw new IOException("无法打开相册输出流");
                }
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw new IOException("PNG 编码失败");
                }
                out.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            completed = true;
            return new SaveResult(uri, fileName, RELATIVE_PICTURES_PATH + "/" + fileName);
        } catch (IOException ex) {
            if (!completed) {
                deleteQuietly(resolver, uri);
            }
            throw ex;
        } catch (RuntimeException ex) {
            if (!completed) {
                deleteQuietly(resolver, uri);
            }
            throw new IOException("保存相册失败：" + ex.getMessage(), ex);
        }
    }

    @SuppressWarnings("deprecation")
    private static SaveResult saveLegacy(Context context, Bitmap bitmap, String fileName) throws IOException {
        File targetDir = null;
        boolean hasLegacyWrite = context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        if (hasLegacyWrite) {
            File publicPictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
            if (publicPictures != null) {
                File candidate = new File(publicPictures, SUBDIR_NAME);
                if (candidate.isDirectory() || candidate.mkdirs()) {
                    targetDir = candidate;
                }
            }
        }
        if (targetDir == null) {
            File appPictures = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
            if (appPictures == null) {
                appPictures = new File(context.getFilesDir(), Environment.DIRECTORY_PICTURES);
            }
            File candidate = new File(appPictures, SUBDIR_NAME);
            if (!candidate.isDirectory() && !candidate.mkdirs()) {
                throw new IOException("无法创建截图目录：" + candidate.getAbsolutePath());
            }
            targetDir = candidate;
        }

        File outFile = new File(targetDir, fileName);
        boolean completed = false;
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                throw new IOException("PNG 编码失败");
            }
            fos.flush();
            completed = true;
        } finally {
            if (!completed && outFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
            }
        }

        MediaScannerConnection.scanFile(
                context,
                new String[]{outFile.getAbsolutePath()},
                new String[]{MIME_PNG},
                null);
        return new SaveResult(Uri.fromFile(outFile), fileName, outFile.getAbsolutePath());
    }

    private static void deleteQuietly(ContentResolver resolver, Uri uri) {
        try {
            resolver.delete(uri, null, null);
        } catch (Exception ignored) {
            // Best-effort cleanup of pending MediaStore row.
        }
    }
}
