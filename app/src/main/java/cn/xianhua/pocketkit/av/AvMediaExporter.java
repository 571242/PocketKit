package cn.xianhua.pocketkit.av;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.MediaIo;

/**
 * Unified export helper for Audio and Video outputs:
 * <ul>
 *   <li>Primary: Android {@link MediaStore} ({@code MediaStore.Audio} / {@code MediaStore.Video})</li>
 *   <li>Fallback: SAF {@code ACTION_CREATE_DOCUMENT} via {@link MediaIo#publish(Context, Uri, File)}</li>
 *   <li>Share: {@code ACTION_SEND} directly from the exported {@link Uri}</li>
 * </ul>
 */
public final class AvMediaExporter {
    private AvMediaExporter() {
    }

    public static Uri exportToMediaStore(Context context, File sourceFile, String displayName,
                                         String mimeType, boolean isVideo) throws IOException {
        if (sourceFile == null || !sourceFile.isFile()) {
            throw new IOException("待导出文件不存在");
        }
        ContentResolver resolver = context.getContentResolver();
        Uri collection = isVideo
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        if (Build.VERSION.SDK_INT >= 29) {
            String dir = isVideo
                    ? Environment.DIRECTORY_MOVIES + "/PocketKit"
                    : Environment.DIRECTORY_MUSIC + "/PocketKit";
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        }

        Uri itemUri = resolver.insert(collection, values);
        if (itemUri == null) {
            throw new IOException("无法在系统媒体库创建导出文件，可改用「另存为 (SAF)」");
        }

        boolean completed = false;
        try (InputStream in = new FileInputStream(sourceFile);
             OutputStream out = resolver.openOutputStream(itemUri, "w")) {
            if (out == null) {
                throw new IOException("无法写入系统媒体库");
            }
            MediaIo.copy(in, out, new Cancel(), MediaIo.MAX_BYTES, null);
            out.flush();
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(itemUri, done, null, null);
            }
            completed = true;
            return itemUri;
        } finally {
            if (!completed) {
                try { resolver.delete(itemUri, null, null); } catch (RuntimeException ignored) { }
            }
        }
    }

    public static void exportToSaf(Context context, Uri destination, File sourceFile) throws IOException {
        MediaIo.publish(context, destination, sourceFile);
    }

    public static void shareUri(Context context, Uri uri, String mimeType, String chooserTitle) {
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType(mimeType == null ? "*/*" : mimeType)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newUri(context.getContentResolver(), chooserTitle, uri));
        Intent chooser = Intent.createChooser(send, chooserTitle);
        if (!(context instanceof android.app.Activity)) {
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        context.startActivity(chooser);
    }

    /** Removes stale WAV cache files left by older versions in {@code getCacheDir()/manager-exports/}. */
    public static int cleanupLegacyCacheExports(Context context) {
        File dir = new File(context.getCacheDir(), "manager-exports");
        if (!dir.isDirectory()) return 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int removed = 0;
        for (File f : files) {
            if (f.isFile() && f.getName().startsWith("voice-") && f.getName().endsWith(".wav")) {
                if (f.delete()) removed++;
            }
        }
        return removed;
    }
}
