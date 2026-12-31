package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import cn.xianhua.pocketkit.pack.BaseAppCertPin;
import cn.xianhua.pocketkit.pack.PackLoader;
import cn.xianhua.pocketkit.pack.PackSecurityException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Instrumented Android 14+ (targetSdk 36) verification suite for base app certificate pinning
 * and read-only / in-memory pack DEX loading without SecurityException.
 */
final class PackLoaderRegressionSuite {
    private final Instrumentation runner;
    private final List<String> passed = new ArrayList<>();

    PackLoaderRegressionSuite(Instrumentation runner) {
        this.runner = runner;
    }

    void run(Bundle args) {
        Context context = runner.getTargetContext();
        Bundle result = new Bundle();
        File testDir = new File(context.getNoBackupFilesDir(), "pack-regression-test");
        try {
            // 1. Verify running base APK signing certificate digest & versionCode can be read
            Set<String> pins = BaseAppCertPin.getBaseAppCertDigests(context);
            require(!pins.isEmpty(), "base APK signing certificate SHA-256 extracted via PackageManager");
            for (String digest : pins) {
                require(digest.matches("[0-9a-f]{64}"), "base APK cert digest is valid lowercase SHA-256 hex");
            }
            long versionCode = BaseAppCertPin.getBaseVersionCode(context);
            require(versionCode > 0, "base APK versionCode is positive");

            // 2. Build a minimal DEX archive from the running APK's own classes.dex into noBackupFilesDir
            if (!testDir.exists() && !testDir.mkdirs()) {
                throw new AssertionError("failed to create pack regression directory");
            }
            File writablePack = new File(testDir, "writable-pack.apk");
            File readOnlyPack = new File(testDir, "readonly-pack.apk");
            createMinimalDexArchive(new File(context.getApplicationInfo().sourceDir), writablePack);
            createMinimalDexArchive(new File(context.getApplicationInfo().sourceDir), readOnlyPack);

            // 3. Writable pack MUST be rejected before loading (Android 14+ safety guard)
            boolean rejectedWritable = false;
            try {
                PackLoader.loadReadOnlyDex(writablePack, context.getCodeCacheDir(), context.getClassLoader());
            } catch (PackSecurityException ex) {
                rejectedWritable = ex.getReason() == PackSecurityException.Reason.LOAD_ERROR;
            }
            require(rejectedWritable, "writable pack archive is rejected by PackLoader");

            // 4. Mark pack 0444 read-only and verify BOTH DexClassLoader and InMemoryDexClassLoader succeed
            Files.setPosixFilePermissions(readOnlyPack.toPath(), PosixFilePermissions.fromString("r--r--r--"));
            require(!readOnlyPack.canWrite(), "staged pack archive is read-only (0444)");

            ClassLoader dexLoader = PackLoader.loadReadOnlyDex(
                    readOnlyPack, context.getCodeCacheDir(), context.getClassLoader());
            require(dexLoader != null, "read-only (0444) DexClassLoader loads without SecurityException");

            ClassLoader memLoader = PackLoader.loadInMemory(readOnlyPack, context.getClassLoader());
            require(memLoader != null, "InMemoryDexClassLoader loads verified DEX without SecurityException");

            ClassLoader autoLoader = PackLoader.load(context, readOnlyPack, context.getClassLoader());
            require(autoLoader != null, "PackLoader.load succeeds on current Android API level");

            result.putString("stream", "PASS " + passed.size() + " pack loader checks\n"
                    + String.join("\n", passed) + "\n");
            runner.finish(Activity.RESULT_OK, result);
        } catch (Throwable ex) {
            result.putString("stream", "FAIL after " + passed.size() + " pack checks: " + ex + "\n"
                    + String.join("\n", passed) + "\n");
            runner.finish(Activity.RESULT_CANCELED, result);
        } finally {
            deleteRecursively(testDir);
        }
    }

    private static void createMinimalDexArchive(File baseApk, File targetZip) throws Exception {
        try (ZipFile src = new ZipFile(baseApk);
             ZipOutputStream out = new ZipOutputStream(new FileOutputStream(targetZip))) {
            ZipEntry dex = src.getEntry("classes.dex");
            if (dex == null) {
                throw new AssertionError("base APK missing classes.dex");
            }
            out.putNextEntry(new ZipEntry("classes.dex"));
            try (InputStream in = src.getInputStream(dex)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            out.closeEntry();
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        // Restore write permission so cleanup succeeds on 0444 files
        f.setWritable(true, false);
        f.delete();
    }

    private void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        passed.add(message);
    }
}
