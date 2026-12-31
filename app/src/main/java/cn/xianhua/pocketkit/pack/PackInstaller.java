package cn.xianhua.pocketkit.pack;

import android.content.Context;
import cn.xianhua.pocketkit.core.MiniJson;
import cn.xianhua.pocketkit.core.ToolException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Atomic, verified installer for optional signed tool packs.
 *
 * <p>Pipeline:
 * <ol>
 *   <li>Stream to private temporary file under {@code noBackupFilesDir/packs/.staging/}
 *       while verifying exact byte size and SHA-256 digest.</li>
 *   <li>Cryptographically verify APK Signature Scheme v2/v3 or V1 JAR signature and match
 *       the signer leaf certificate SHA-256 against the running base APK's certificate pin.</li>
 *   <li>Parse and validate signed {@code assets/pocketkit-pack.json} ({@code packId},
 *       {@code packApiVersion}, {@code minBaseVersionCode}, anti-downgrade {@code packVersionCode}).</li>
 *   <li>{@code channel.force(true)}, set file read-only ({@code 0444}), and publish atomically
 *       via {@link StandardCopyOption#ATOMIC_MOVE}.</li>
 *   <li>Delete temporary files unconditionally on any failure.</li>
 * </ol>
 */
public final class PackInstaller {
    private static final String PACKS_DIR_NAME = "packs";
    private static final String STAGING_DIR_NAME = ".staging";
    private static final String CURRENT_STATE_FILE = "current.json";
    private static final Set<PosixFilePermission> MODE_0444 =
            PosixFilePermissions.fromString("r--r--r--");

    private final Path packsRootDir;
    private final PackDownloader downloader;
    private final Set<String> pinnedCertSha256Set;
    private final long currentBaseVersionCode;
    private final int supportedPackApiVersion;

    public static final class InstalledPack {
        public final PackMetadata metadata;
        public final Path archivePath;
        public final String sha256Hex;
        public final long sizeBytes;
        public final PackSignatureVerifier.Scheme verifiedScheme;

        InstalledPack(PackMetadata metadata, Path archivePath, String sha256Hex,
                      long sizeBytes, PackSignatureVerifier.Scheme verifiedScheme) {
            this.metadata = metadata;
            this.archivePath = archivePath;
            this.sha256Hex = sha256Hex;
            this.sizeBytes = sizeBytes;
            this.verifiedScheme = verifiedScheme;
        }
    }

    /**
     * Creates a production installer bound to {@code context.getNoBackupFilesDir()/packs},
     * pinned to the running base APK's signing certificate(s) and {@code versionCode}.
     */
    public static PackInstaller forApp(Context context) throws PackSecurityException {
        Context app = context.getApplicationContext();
        File noBackup = app.getNoBackupFilesDir();
        if (noBackup == null) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.STORAGE_ERROR,
                    "noBackupFilesDir is unavailable");
        }
        Path root = noBackup.toPath().resolve(PACKS_DIR_NAME);
        return new PackInstaller(
                root,
                new PackDownloader(),
                BaseAppCertPin.getBaseAppCertDigests(app),
                BaseAppCertPin.getBaseVersionCode(app),
                PackMetadata.SUPPORTED_PACK_API_VERSION
        );
    }

    /**
     * Constructor allowing custom storage directory, downloader, certificate pin, and version
     * parameters for deterministic JVM unit tests.
     */
    public PackInstaller(Path packsRootDir,
                         PackDownloader downloader,
                         Set<String> pinnedCertSha256Set,
                         long currentBaseVersionCode,
                         int supportedPackApiVersion) {
        this.packsRootDir = packsRootDir;
        this.downloader = downloader;
        this.pinnedCertSha256Set = pinnedCertSha256Set;
        this.currentBaseVersionCode = currentBaseVersionCode;
        this.supportedPackApiVersion = supportedPackApiVersion;
    }

    /**
     * Downloads, verifies, and atomically installs a pack from an allowlisted HTTPS URL.
     */
    public synchronized InstalledPack installFromUrl(String expectedPackId,
                                                     String archiveUrl,
                                                     long expectedBytes,
                                                     String expectedSha256Hex) throws IOException {
        Path stagingDir = ensureStagingDir();
        Path tmp = Files.createTempFile(stagingDir, "pack-", ".tmp");
        try {
            PackDownloader.DownloadResult dl = downloader.downloadToFile(
                    archiveUrl, tmp, expectedBytes, expectedSha256Hex);
            return verifyAndPromote(expectedPackId, tmp, dl.bytes, dl.sha256Hex);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Streams, verifies, and atomically installs a pack from an {@link InputStream}
     * (for example, local testing or pre-fetched stream).
     */
    public synchronized InstalledPack installFromStream(String expectedPackId,
                                                        InputStream stream,
                                                        long expectedBytes,
                                                        String expectedSha256Hex) throws IOException {
        Path stagingDir = ensureStagingDir();
        Path tmp = Files.createTempFile(stagingDir, "pack-", ".tmp");
        try {
            PackDownloader.DownloadResult dl = PackDownloader.streamAndVerify(
                    stream, tmp, expectedBytes, expectedSha256Hex, "stream");
            return verifyAndPromote(expectedPackId, tmp, dl.bytes, dl.sha256Hex);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Returns the currently installed state for {@code packId}, or {@code null} if not installed.
     */
    public synchronized InstalledRecord readInstalledRecord(String packId) throws IOException {
        Path stateFile = packsRootDir.resolve(packId).resolve(CURRENT_STATE_FILE);
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        String text = new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8);
        try {
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(text));
            int versionCode = ((BigDecimal) root.get("packVersionCode")).intValueExact();
            String sha256 = (String) root.get("sha256");
            String fileName = (String) root.get("fileName");
            return new InstalledRecord(versionCode, sha256, fileName);
        } catch (ToolException | RuntimeException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.STORAGE_ERROR,
                    "Corrupted pack installation state for " + packId, ex);
        }
    }

    public static final class InstalledRecord {
        public final int packVersionCode;
        public final String sha256Hex;
        public final String fileName;

        InstalledRecord(int packVersionCode, String sha256Hex, String fileName) {
            this.packVersionCode = packVersionCode;
            this.sha256Hex = sha256Hex;
            this.fileName = fileName;
        }
    }

    private InstalledPack verifyAndPromote(String expectedPackId,
                                           Path stagedTmp,
                                           long sizeBytes,
                                           String sha256Hex) throws IOException {
        // 1. Cryptographic signature verification + base app certificate pinning
        PackSignatureVerifier.VerificationResult sigResult =
                PackSignatureVerifier.verify(stagedTmp.toFile(), pinnedCertSha256Set);

        // 2. Read signed metadata AFTER cryptographic signature verification succeeds
        PackMetadata metadata = PackMetadata.readFromArchive(stagedTmp.toFile());

        // 3. Enforce API version, minBaseVersionCode, and anti-downgrade packVersionCode
        InstalledRecord existing = readInstalledRecord(metadata.packId);
        int installedVersion = existing != null ? existing.packVersionCode : 0;
        String installedSha = existing != null ? existing.sha256Hex : null;
        metadata.validateCompatibility(
                expectedPackId,
                currentBaseVersionCode,
                supportedPackApiVersion,
                installedVersion,
                installedSha,
                sha256Hex);

        // 4. fsync, mark read-only (0444), and publish atomically
        try (FileChannel channel = FileChannel.open(stagedTmp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        setReadOnly0444(stagedTmp);

        Path packDir = packsRootDir.resolve(metadata.packId);
        Files.createDirectories(packDir);
        String fileName = String.format(Locale.ROOT, "pack-v%d-%s.apk",
                metadata.packVersionCode, sha256Hex.substring(0, 12));
        Path target = packDir.resolve(fileName);

        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            // Idempotent re-install of exact same version & SHA-256: keep existing read-only file
            setReadOnly0444(target);
        } else {
            try {
                Files.move(stagedTmp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.STORAGE_ERROR,
                        "Atomic move not supported for pack publication", ex);
            }
        }

        // 5. Atomically update current.json pointer
        writeCurrentStateAtomically(packDir, metadata.packVersionCode, sha256Hex, fileName);

        return new InstalledPack(metadata, target, sha256Hex, sizeBytes, sigResult.scheme);
    }

    private Path ensureStagingDir() throws IOException {
        Path staging = packsRootDir.resolve(STAGING_DIR_NAME);
        Files.createDirectories(staging);
        return staging;
    }

    private static void writeCurrentStateAtomically(Path packDir,
                                                    int packVersionCode,
                                                    String sha256Hex,
                                                    String fileName) throws IOException {
        String json = String.format(
                Locale.ROOT,
                "{\"packVersionCode\":%d,\"sha256\":\"%s\",\"fileName\":\"%s\"}\n",
                packVersionCode, sha256Hex, fileName);
        Path tmpState = Files.createTempFile(packDir, "state-", ".tmp");
        try {
            Files.write(tmpState, json.getBytes(StandardCharsets.UTF_8));
            try (FileChannel channel = FileChannel.open(tmpState, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Path stateTarget = packDir.resolve(CURRENT_STATE_FILE);
            try {
                Files.move(tmpState, stateTarget,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.STORAGE_ERROR,
                        "Atomic move not supported for pack state", ex);
            }
        } finally {
            Files.deleteIfExists(tmpState);
        }
    }

    static void setReadOnly0444(Path path) throws PackSecurityException {
        try {
            Files.setPosixFilePermissions(path, MODE_0444);
        } catch (UnsupportedOperationException ex) {
            File f = path.toFile();
            boolean ro = f.setWritable(false, false);
            f.setReadable(true, false);
            if (!ro && f.canWrite()) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.STORAGE_ERROR,
                        "Failed to mark pack file read-only: " + path);
            }
        } catch (IOException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.STORAGE_ERROR,
                    "Failed to apply 0444 permissions to pack file: " + path, ex);
        }
    }
}
