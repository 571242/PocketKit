package cn.xianhua.pocketkit.pack;

import android.content.Context;
import android.os.Build;
import dalvik.system.DexClassLoader;
import dalvik.system.InMemoryDexClassLoader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Android 14+ ({@code targetSdk 36}) safe dynamic code loader for verified tool packs.
 *
 * <p>Enforces read-only ({@code 0444}) staging before {@link DexClassLoader} and supports
 * {@link InMemoryDexClassLoader} so verified packs load without {@link SecurityException}
 * under Android 14+ Safer Dynamic Code Loading restrictions.
 */
public final class PackLoader {
    private static final Pattern DEX_ENTRY_PATTERN = Pattern.compile("^classes(\\d*)\\.dex$");
    private static final long MAX_TOTAL_DEX_BYTES = 64L * 1024 * 1024;

    private PackLoader() { }

    /**
     * Re-verifies the pack's cryptographic signature against the running base app's certificate
     * pin and loads it safely on API 26–36.
     */
    public static ClassLoader verifyAndLoad(Context context,
                                            File packFile,
                                            ClassLoader parent) throws PackSecurityException {
        Set<String> basePins = BaseAppCertPin.getBaseAppCertDigests(context);
        PackSignatureVerifier.verify(packFile, basePins);
        return load(context, packFile, parent);
    }

    /**
     * Loads a verified, read-only pack archive safely across API 26–36.
     *
     * <p>On Android 14+ (API 34+), prefers {@link InMemoryDexClassLoader} after confirming the
     * staged archive is read-only; on API 26–33 uses read-only {@link DexClassLoader}.
     */
    public static ClassLoader load(Context context,
                                   File packFile,
                                   ClassLoader parent) throws PackSecurityException {
        assertReadOnlyPackFile(packFile);
        if (Build.VERSION.SDK_INT >= 34) {
            return loadInMemory(packFile, parent);
        }
        return loadReadOnlyDex(packFile, context.getApplicationContext().getCodeCacheDir(), parent);
    }

    /**
     * Loads a verified pack via {@link DexClassLoader} after strictly enforcing that the archive
     * is read-only ({@code !packFile.canWrite()}).
     */
    public static ClassLoader loadReadOnlyDex(File packFile,
                                              File codeCacheDir,
                                              ClassLoader parent) throws PackSecurityException {
        assertReadOnlyPackFile(packFile);
        try {
            String optimizedDir = codeCacheDir != null ? codeCacheDir.getAbsolutePath() : null;
            return new DexClassLoader(packFile.getAbsolutePath(), optimizedDir, null, parent);
        } catch (RuntimeException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.LOAD_ERROR,
                    "DexClassLoader failed to load pack: " + ex.getMessage(), ex);
        }
    }

    /**
     * Extracts {@code classes.dex} (and {@code classes2.dex}, ...) from a verified archive into
     * memory buffers and loads them via {@link InMemoryDexClassLoader}.
     */
    public static ClassLoader loadInMemory(File packFile,
                                           ClassLoader parent) throws PackSecurityException {
        assertReadOnlyPackFile(packFile);
        ByteBuffer[] dexBuffers = readDexBuffers(packFile);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                return new InMemoryDexClassLoader(dexBuffers, parent);
            }
            if (dexBuffers.length > 1) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.LOAD_ERROR,
                        "Multi-dex InMemoryDexClassLoader requires API 27+");
            }
            return new InMemoryDexClassLoader(dexBuffers[0], parent);
        } catch (PackSecurityException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.LOAD_ERROR,
                    "InMemoryDexClassLoader failed to load pack: " + ex.getMessage(), ex);
        }
    }

    static void assertReadOnlyPackFile(File packFile) throws PackSecurityException {
        if (packFile == null || !packFile.isFile()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.LOAD_ERROR,
                    "Pack archive does not exist");
        }
        if (packFile.canWrite()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.LOAD_ERROR,
                    "Refusing to load writable pack archive (must be 0444 read-only): " + packFile.getName());
        }
    }

    private static ByteBuffer[] readDexBuffers(File packFile) throws PackSecurityException {
        List<IndexedDex> dexEntries = new ArrayList<>();
        try (ZipFile zip = new ZipFile(packFile)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                Matcher m = DEX_ENTRY_PATTERN.matcher(entry.getName());
                if (m.matches()) {
                    String num = m.group(1);
                    int index = num.isEmpty() ? 1 : Integer.parseInt(num);
                    dexEntries.add(new IndexedDex(index, entry));
                }
            }
            if (dexEntries.isEmpty()) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.LOAD_ERROR,
                        "Pack archive contains no classes.dex entry");
            }
            Collections.sort(dexEntries, Comparator.comparingInt(a -> a.index));

            long totalBytes = 0;
            ByteBuffer[] buffers = new ByteBuffer[dexEntries.size()];
            byte[] ioBuf = new byte[16384];
            for (int i = 0; i < dexEntries.size(); i++) {
                try (InputStream in = zip.getInputStream(dexEntries.get(i).entry)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    int n;
                    while ((n = in.read(ioBuf)) != -1) {
                        totalBytes += n;
                        if (totalBytes > MAX_TOTAL_DEX_BYTES) {
                            throw new PackSecurityException(
                                    PackSecurityException.Reason.LOAD_ERROR,
                                    "Pack DEX payload exceeds max in-memory limit");
                        }
                        out.write(ioBuf, 0, n);
                    }
                    buffers[i] = ByteBuffer.wrap(out.toByteArray());
                }
            }
            return buffers;
        } catch (PackSecurityException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.LOAD_ERROR,
                    "Failed to read DEX entries from pack archive: " + ex.getMessage(), ex);
        }
    }

    private static final class IndexedDex {
        final int index;
        final ZipEntry entry;

        IndexedDex(int index, ZipEntry entry) {
            this.index = index;
            this.entry = entry;
        }
    }
}
