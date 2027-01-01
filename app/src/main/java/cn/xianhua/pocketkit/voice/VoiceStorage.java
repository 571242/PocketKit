package cn.xianhua.pocketkit.voice;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Storage helpers for voice cache, legacy AI model cleanup, and free-space safety checks. */
public final class VoiceStorage {
    public static final long DEFAULT_EXPORT_MAX_AGE_MS = 30L * 60L * 1000L;

    private VoiceStorage() { }

    /** Deletes only the app-private OpenVoice model snapshot; recordings and exports are never touched. */
    public static long purgeLegacyModels(File filesDir) {
        return purge(new File(filesDir, "voice-ai"));
    }

    /**
     * Ensures the target directory has at least {@code minFreeBytes} of usable space.
     * Throws an {@link IOException} before writing when storage is critically low.
     */
    public static void ensureFreeSpace(File dir, long minFreeBytes) throws IOException {
        if (minFreeBytes <= 0L || dir == null) return;
        long usable = dir.getUsableSpace();
        if (usable > 0L && usable < minFreeBytes) {
            long needMb = Math.max(1L, minFreeBytes / (1024L * 1024L));
            long haveMb = usable / (1024L * 1024L);
            throw new IOException("可用存储空间不足（剩余 " + haveMb + " MB，至少需要 " + needMb + " MB），已安全停止");
        }
    }

    /**
     * Cleans up expired {@code voice-*} temporary export files in {@code exportsDir}
     * (e.g. {@code getCacheDir()/manager-exports/}), skipping symlinks and {@code keepFile}.
     *
     * @return number of deleted files
     */
    public static int cleanupExports(File exportsDir, long maxAgeMs, File keepFile) {
        if (exportsDir == null || Files.isSymbolicLink(exportsDir.toPath()) || !exportsDir.isDirectory()) return 0;
        File[] children = exportsDir.listFiles();
        if (children == null) return 0;
        long now = System.currentTimeMillis();
        String keepPath = keepFile == null ? null : keepFile.getAbsolutePath();
        int deleted = 0;
        for (File child : children) {
            if (Files.isSymbolicLink(child.toPath()) || !child.isFile()) continue;
            String name = child.getName();
            if (!name.startsWith("voice-")) continue;
            if (keepPath != null && keepPath.equals(child.getAbsolutePath())) continue;
            long age = now - child.lastModified();
            if (maxAgeMs <= 0L || age >= maxAgeMs) {
                if (child.delete()) deleted++;
            }
        }
        return deleted;
    }

    static long purge(File target) {
        if (target == null || Files.isSymbolicLink(target.toPath()) || !target.isDirectory()) return 0;
        File[] children = target.listFiles();
        if (children == null) return 0;
        long freed = 0;
        for (File child : children) {
            if (Files.isSymbolicLink(child.toPath())) continue;
            if (child.isDirectory()) freed += purge(child);
            else {
                long size = child.length();
                if (child.delete()) freed += size;
            }
        }
        target.delete();
        return freed;
    }
}
