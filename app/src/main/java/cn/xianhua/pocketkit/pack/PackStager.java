package cn.xianhua.pocketkit.pack;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 将已通过校验的 `.apk` 插件暂存至应用私有 {@code getCodeCacheDir()} 并强制设为只读，
 * 以满足 Android 14+（{@code targetSdk 36}）动态代码加载（DCL）只读文件安全要求。
 */
public final class PackStager {
    public static final class StagedApk {
        public final File apkFile;
        public final File optimizedDir;

        public StagedApk(File apkFile, File optimizedDir) {
            this.apkFile = apkFile;
            this.optimizedDir = optimizedDir;
        }
    }

    private final File codeCacheRoot;

    public PackStager(Context context) {
        this(context.getCodeCacheDir());
    }

    public PackStager(File codeCacheRoot) {
        this.codeCacheRoot = codeCacheRoot;
    }

    /**
     * 将已校验的插件 APK 原子复制到 {@code <codeCacheDir>/packs/<packId>/<sha256-prefix>.apk}，
     * 并调用 {@link File#setReadOnly()} 保证其不可写。
     */
    public StagedApk stage(File sourceApk, String packId, String sha256Hex) throws PackVerificationException {
        if (codeCacheRoot == null) {
            throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                    "应用代码缓存目录不可用，无法暂存插件。");
        }
        String safePackId = sanitizeSegment(packId);
        String prefix = sha256Hex != null && sha256Hex.length() >= 16
                ? sha256Hex.substring(0, 16)
                : "verified";
        File packDir = new File(new File(codeCacheRoot, "packs"), safePackId);
        File oatDir = new File(new File(codeCacheRoot, "packs_oat"), safePackId);
        ensureDir(packDir);
        ensureDir(oatDir);

        File target = new File(packDir, prefix + ".apk");
        if (target.isFile() && target.length() == sourceApk.length() && !target.canWrite()) {
            String existingHash = PackVerifier.computeSha256Hex(target);
            if (existingHash.equalsIgnoreCase(sha256Hex)) {
                return new StagedApk(target, oatDir);
            }
        }

        File temp = new File(packDir, prefix + ".tmp." + System.nanoTime());
        try {
            copyFile(sourceApk, temp);
            // Android 14+ 要求在加载前将 DEX/APK 标记为只读。
            boolean ro = temp.setWritable(false, false) | temp.setReadOnly();
            if (!ro || temp.canWrite()) {
                throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                        "无法将暂存插件标记为只读（Android 14+ 动态代码安全要求）。");
            }
            if (target.exists() && !target.delete()) {
                throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                        "无法替换旧版只读插件缓存文件。");
            }
            if (!temp.renameTo(target)) {
                throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                        "无法提交暂存插件文件到代码缓存目录。");
            }
            if (target.canWrite()) {
                target.setReadOnly();
            }
            if (target.canWrite()) {
                throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                        "提交后的插件文件仍处于可写状态，已拒绝加载。");
            }
            cleanupStaleVersions(packDir, target.getName());
            return new StagedApk(target, oatDir);
        } catch (IOException ex) {
            throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                    "暂存插件 APK 失败：" + ex.getMessage(), ex);
        } finally {
            if (temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    public void evict(String packId) {
        if (codeCacheRoot == null || packId == null) return;
        String safePackId = sanitizeSegment(packId);
        deleteRecursive(new File(new File(codeCacheRoot, "packs"), safePackId));
        deleteRecursive(new File(new File(codeCacheRoot, "packs_oat"), safePackId));
    }

    private static void ensureDir(File dir) throws PackVerificationException {
        if (dir.isDirectory()) return;
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new PackVerificationException(PackVerificationException.Code.STAGING_FAILED,
                    "无法创建插件缓存目录：" + dir.getAbsolutePath());
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
            out.flush();
        }
    }

    private static void cleanupStaleVersions(File packDir, String keepName) {
        File[] children = packDir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (!keepName.equals(child.getName())) {
                //noinspection ResultOfMethodCallIgnored
                child.delete();
            }
        }
    }

    private static void deleteRecursive(File target) {
        if (target == null || !target.exists()) return;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private static String sanitizeSegment(String value) {
        if (value == null || value.trim().isEmpty()) return "unknown";
        return value.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
