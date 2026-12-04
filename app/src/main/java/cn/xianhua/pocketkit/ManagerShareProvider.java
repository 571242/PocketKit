package cn.xianhua.pocketkit;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import java.io.*;

/**
 * 仅向外部应用显式授予管理器临时导出缓存文件（{@code cache/manager-exports}）的只读访问权限。
 */
public final class ManagerShareProvider extends ContentProvider {
    public static Uri uri(Context c, File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(c.getPackageName() + ".manager.share")
                .appendPath(file.getName())
                .build();
    }

    private File file(Uri uri) throws FileNotFoundException {
        try {
            if (!uri.getAuthority().equals(getContext().getPackageName() + ".manager.share")
                    || uri.getPathSegments().size() != 1) {
                throw new IOException("无效 URI");
            }
            String name = ManagerAlgorithms.safeName(uri.getLastPathSegment());
            File root = new File(getContext().getCacheDir(), "manager-exports").getCanonicalFile();
            File file = new File(root, name).getCanonicalFile();
            if (!root.equals(file.getParentFile()) || !file.isFile()) {
                throw new IOException("分享文件已过期");
            }
            return file;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    /** 提取更友好的原始显示文件名（剥离 File.createTempFile 自动生成的 file-xxxx- 前缀）。 */
    private static String cleanDisplayName(String rawName) {
        if (rawName != null && rawName.startsWith("file-")) {
            int secondDash = rawName.indexOf('-', 5);
            if (secondDash > 5 && secondDash + 1 < rawName.length()) {
                return rawName.substring(secondDash + 1);
            }
        }
        return rawName;
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public String getType(Uri uri) {
        try {
            return ManagerStore.mime(file(uri).getName());
        } catch (FileNotFoundException e) {
            return "application/octet-stream";
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        try {
            File f = file(uri);
            String[] cols = projection == null
                    ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}
                    : projection;
            MatrixCursor result = new MatrixCursor(cols);
            Object[] values = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                    values[i] = cleanDisplayName(f.getName());
                } else if (OpenableColumns.SIZE.equals(cols[i])) {
                    values[i] = f.length();
                } else if (DocumentsContract.Document.COLUMN_MIME_TYPE.equals(cols[i])) {
                    values[i] = ManagerStore.mime(f.getName());
                } else if (DocumentsContract.Document.COLUMN_LAST_MODIFIED.equals(cols[i])) {
                    values[i] = f.lastModified();
                }
            }
            result.addRow(values);
            return result;
        } catch (FileNotFoundException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("分享文件只读");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("只读");
    }

    @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
        throw new UnsupportedOperationException("只读");
    }

    @Override public int delete(Uri uri, String where, String[] args) {
        throw new UnsupportedOperationException("只读");
    }
}
