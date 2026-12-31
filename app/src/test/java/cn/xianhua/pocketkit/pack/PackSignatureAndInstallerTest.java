package cn.xianhua.pocketkit.pack;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * End-to-end cryptographic signature verification, certificate pinning, metadata validation,
 * anti-downgrade, and atomic read-only staging tests using real keytool + apksigner + jarsigner.
 */
public class PackSignatureAndInstallerTest {
    private static final String KS_PASS = "test-store-pass";
    private static final String KEY_ALIAS = "pocketkit";

    private Path workDir;
    private Path releaseKeystore;
    private String releaseCertSha256;
    private Path rogueKeystore;
    private Path apksignerPath;

    @Before
    public void setUp() throws Exception {
        workDir = Files.createTempDirectory("pack-sig-installer-test-");
        releaseKeystore = workDir.resolve("release.p12");
        rogueKeystore = workDir.resolve("rogue.p12");

        generateKeystore(releaseKeystore, "CN=PocketKit Release, O=PocketKit, C=CN");
        generateKeystore(rogueKeystore, "CN=Rogue Attacker, O=Evil, C=US");
        releaseCertSha256 = extractCertSha256(releaseKeystore);
        apksignerPath = locateApksigner();
    }

    @After
    public void tearDown() throws Exception {
        deleteRecursively(workDir);
    }

    @Test
    public void validReleaseSignedApkInstallsAtomicallyAsReadOnly0444() throws Exception {
        Path signedApk = buildAndSignApk(
                "ocr-pack-v1.apk",
                metadataJson("ocr-pack", 1, 61, 1),
                "payload-v1".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);

        Path packsRoot = workDir.resolve("packs-root");
        PackInstaller installer = new PackInstaller(
                packsRoot,
                new PackDownloader(),
                Collections.singleton(releaseCertSha256),
                61,
                PackMetadata.SUPPORTED_PACK_API_VERSION);

        byte[] apkBytes = Files.readAllBytes(signedApk);
        String apkSha = sha256Hex(apkBytes);

        PackInstaller.InstalledPack installed = installer.installFromStream(
                "ocr-pack",
                new ByteArrayInputStream(apkBytes),
                apkBytes.length,
                apkSha);

        assertEquals("ocr-pack", installed.metadata.packId);
        assertEquals(1, installed.metadata.packVersionCode);
        assertEquals(apkSha, installed.sha256Hex);
        assertTrue(installed.verifiedScheme == PackSignatureVerifier.Scheme.V3
                || installed.verifiedScheme == PackSignatureVerifier.Scheme.V2);
        assertTrue(Files.isRegularFile(installed.archivePath));
        assertFalse("Installed pack must be read-only (0444)", installed.archivePath.toFile().canWrite());

        // Check POSIX 0444 permissions when supported
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(installed.archivePath);
            assertFalse(perms.contains(PosixFilePermission.OWNER_WRITE));
            assertFalse(perms.contains(PosixFilePermission.GROUP_WRITE));
            assertFalse(perms.contains(PosixFilePermission.OTHERS_WRITE));
            assertTrue(perms.contains(PosixFilePermission.OWNER_READ));
        } catch (UnsupportedOperationException ignored) {
        }

        // Verify current.json state and zero leftover temp files
        PackInstaller.InstalledRecord rec = installer.readInstalledRecord("ocr-pack");
        assertNotNull(rec);
        assertEquals(1, rec.packVersionCode);
        assertEquals(apkSha, rec.sha256Hex);
        assertStagingEmpty(packsRoot);
    }

    @Test
    public void validV1SignedJarInstallsCleanly() throws Exception {
        Path unsignedJar = createUnsignedArchive(
                workDir.resolve("jar-pack-unsigned.jar"),
                metadataJson("jar-pack", 1, 60, 1),
                "jar-payload".getBytes(StandardCharsets.UTF_8));
        Path signedJar = workDir.resolve("jar-pack-signed.jar");
        signWithJarsigner(unsignedJar, signedJar, releaseKeystore);

        Path packsRoot = workDir.resolve("packs-jar");
        PackInstaller installer = new PackInstaller(
                packsRoot,
                new PackDownloader(),
                Collections.singleton(releaseCertSha256),
                61,
                PackMetadata.SUPPORTED_PACK_API_VERSION);

        byte[] jarBytes = Files.readAllBytes(signedJar);
        PackInstaller.InstalledPack installed = installer.installFromStream(
                "jar-pack",
                new ByteArrayInputStream(jarBytes),
                jarBytes.length,
                sha256Hex(jarBytes));

        assertEquals(PackSignatureVerifier.Scheme.V1_JAR, installed.verifiedScheme);
        assertEquals("jar-pack", installed.metadata.packId);
        assertStagingEmpty(packsRoot);
    }

    @Test
    public void rejectsUnsignedMismatchedCertAndTamperedArchivesAndCleansTempFiles() throws Exception {
        Path packsRoot = workDir.resolve("packs-reject-crypto");
        PackInstaller installer = new PackInstaller(
                packsRoot,
                new PackDownloader(),
                Collections.singleton(releaseCertSha256),
                61,
                PackMetadata.SUPPORTED_PACK_API_VERSION);

        // 1. Unsigned archive
        Path unsigned = createUnsignedArchive(
                workDir.resolve("unsigned.apk"),
                metadataJson("ocr-pack", 1, 61, 1),
                "unsigned".getBytes(StandardCharsets.UTF_8));
        assertInstallRejected(installer, "ocr-pack", unsigned, PackSecurityException.Reason.SIGNATURE_INVALID);
        assertStagingEmpty(packsRoot);

        // 2. Mismatched certificate (signed with rogue keystore)
        Path rogueSigned = buildAndSignApk(
                "rogue.apk",
                metadataJson("ocr-pack", 1, 61, 1),
                "rogue".getBytes(StandardCharsets.UTF_8),
                rogueKeystore);
        assertInstallRejected(installer, "ocr-pack", rogueSigned, PackSecurityException.Reason.CERTIFICATE_MISMATCH);
        assertStagingEmpty(packsRoot);

        // 3. Tampered ZIP entry in V2/V3 APK (flip 1 byte inside payload after signing)
        Path validApk = buildAndSignApk(
                "to-tamper.apk",
                metadataJson("ocr-pack", 1, 61, 1),
                "ORIGINAL_PAYLOAD_MARKER_12345".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);
        Path tamperedApk = workDir.resolve("tampered.apk");
        byte[] validBytes = Files.readAllBytes(validApk);
        int idx = indexOf(validBytes, "ORIGINAL_PAYLOAD_MARKER_12345".getBytes(StandardCharsets.UTF_8));
        assertTrue("Expected stored payload marker in APK", idx >= 0);
        validBytes[idx] = 'X';
        Files.write(tamperedApk, validBytes);
        assertInstallRejected(installer, "ocr-pack", tamperedApk, PackSecurityException.Reason.SIGNATURE_INVALID);
        assertStagingEmpty(packsRoot);

        // 4. Tampered ZIP entry in V1 JAR (flip 1 byte after jarsigner)
        Path unsignedJar = createUnsignedArchive(
                workDir.resolve("v1-tamper-in.jar"),
                metadataJson("jar-pack", 1, 61, 1),
                "JAR_STORED_MARKER_98765".getBytes(StandardCharsets.UTF_8));
        Path signedJar = workDir.resolve("v1-tamper-signed.jar");
        signWithJarsigner(unsignedJar, signedJar, releaseKeystore);
        byte[] jarBytes = Files.readAllBytes(signedJar);
        int jarIdx = indexOf(jarBytes, "JAR_STORED_MARKER_98765".getBytes(StandardCharsets.UTF_8));
        assertTrue("Expected stored payload marker in JAR", jarIdx >= 0);
        jarBytes[jarIdx] = 'Z';
        Path tamperedJar = workDir.resolve("v1-tampered.jar");
        Files.write(tamperedJar, jarBytes);
        assertInstallRejected(installer, "jar-pack", tamperedJar, PackSecurityException.Reason.SIGNATURE_INVALID);
        assertStagingEmpty(packsRoot);

        // 5. Stripped APK Signature Scheme v2/v3 block (repacked V1-only with X-Android-APK-Signed header)
        Path strippedV2 = stripApkSigningBlockKeepingV1(validApk, workDir.resolve("stripped-v2.apk"));
        assertInstallRejected(installer, "ocr-pack", strippedV2, PackSecurityException.Reason.SIGNATURE_INVALID);
        assertStagingEmpty(packsRoot);

        // 6. SHA-256 mismatch
        byte[] goodBytes = Files.readAllBytes(validApk);
        String wrongSha = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        try {
            installer.installFromStream("ocr-pack", new ByteArrayInputStream(goodBytes), goodBytes.length, wrongSha);
            fail("Expected SHA256_MISMATCH");
        } catch (PackSecurityException ex) {
            assertEquals(PackSecurityException.Reason.SHA256_MISMATCH, ex.getReason());
        }
        assertStagingEmpty(packsRoot);
    }

    @Test
    public void rejectsIncompatibleApiOldBaseAndDowngradeAndCleansTempFiles() throws Exception {
        Path packsRoot = workDir.resolve("packs-version-rules");
        PackInstaller installer = new PackInstaller(
                packsRoot,
                new PackDownloader(),
                Collections.singleton(releaseCertSha256),
                61,
                PackMetadata.SUPPORTED_PACK_API_VERSION);

        // 1. Incompatible packApiVersion
        Path badApi = buildAndSignApk(
                "bad-api.apk",
                metadataJson("ocr-pack", 99, 61, 1),
                "bad-api".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);
        assertInstallRejected(installer, "ocr-pack", badApi, PackSecurityException.Reason.API_VERSION_UNSUPPORTED);
        assertStagingEmpty(packsRoot);

        // 2. Unsupported minBaseVersionCode (requires 100, host is 61)
        Path tooNewBase = buildAndSignApk(
                "too-new-base.apk",
                metadataJson("ocr-pack", 1, 100, 1),
                "too-new-base".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);
        assertInstallRejected(installer, "ocr-pack", tooNewBase, PackSecurityException.Reason.BASE_VERSION_TOO_OLD);
        assertStagingEmpty(packsRoot);

        // 3. Install versionCode 2 cleanly
        Path v2 = buildAndSignApk(
                "v2.apk",
                metadataJson("ocr-pack", 1, 61, 2),
                "payload-v2".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);
        byte[] v2Bytes = Files.readAllBytes(v2);
        PackInstaller.InstalledPack installedV2 = installer.installFromStream(
                "ocr-pack", new ByteArrayInputStream(v2Bytes), v2Bytes.length, sha256Hex(v2Bytes));
        assertEquals(2, installedV2.metadata.packVersionCode);

        // 4. Lower packVersionCode (v1 < v2) rejected as downgrade
        Path v1 = buildAndSignApk(
                "v1.apk",
                metadataJson("ocr-pack", 1, 61, 1),
                "payload-v1".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);
        assertInstallRejected(installer, "ocr-pack", v1, PackSecurityException.Reason.VERSION_DOWNGRADE);
        assertStagingEmpty(packsRoot);

        // 5. Same packVersionCode (v2) with different content/SHA-256 rejected
        Path v2Different = buildAndSignApk(
                "v2-alt.apk",
                metadataJson("ocr-pack", 1, 61, 2),
                "payload-v2-different".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);
        assertInstallRejected(installer, "ocr-pack", v2Different, PackSecurityException.Reason.VERSION_DOWNGRADE);
        assertStagingEmpty(packsRoot);

        // 6. Higher packVersionCode (v3 > v2) succeeds
        Path v3 = buildAndSignApk(
                "v3.apk",
                metadataJson("ocr-pack", 1, 61, 3),
                "payload-v3".getBytes(StandardCharsets.UTF_8),
                releaseKeystore);
        byte[] v3Bytes = Files.readAllBytes(v3);
        PackInstaller.InstalledPack installedV3 = installer.installFromStream(
                "ocr-pack", new ByteArrayInputStream(v3Bytes), v3Bytes.length, sha256Hex(v3Bytes));
        assertEquals(3, installedV3.metadata.packVersionCode);
        assertEquals(3, installer.readInstalledRecord("ocr-pack").packVersionCode);
        assertStagingEmpty(packsRoot);
    }

    private void assertInstallRejected(PackInstaller installer,
                                       String packId,
                                       Path archive,
                                       PackSecurityException.Reason expectedReason) throws Exception {
        byte[] bytes = Files.readAllBytes(archive);
        String sha = sha256Hex(bytes);
        try {
            installer.installFromStream(packId, new ByteArrayInputStream(bytes), bytes.length, sha);
            fail("Expected PackSecurityException(" + expectedReason + ") for " + archive.getFileName());
        } catch (PackSecurityException ex) {
            assertEquals("Unexpected failure reason for " + archive.getFileName() + ": " + ex.getMessage(),
                    expectedReason, ex.getReason());
        }
    }

    private void assertStagingEmpty(Path packsRoot) throws IOException {
        Path staging = packsRoot.resolve(".staging");
        if (!Files.exists(staging)) return;
        try (Stream<Path> s = Files.list(staging)) {
            assertEquals("Staging temp files must be deleted after install/abort", 0, s.count());
        }
    }

    private Path buildAndSignApk(String name, String metaJson, byte[] payload, Path keystore) throws Exception {
        Path unsigned = createUnsignedArchive(workDir.resolve("unsigned-" + name), metaJson, payload);
        Path signed = workDir.resolve(name);
        runProcess(
                apksignerPath.toString(),
                "sign",
                "--min-sdk-version", "26",
                "--ks", keystore.toString(),
                "--ks-type", "PKCS12",
                "--ks-key-alias", KEY_ALIAS,
                "--ks-pass", "pass:" + KS_PASS,
                "--key-pass", "pass:" + KS_PASS,
                "--out", signed.toString(),
                unsigned.toString());
        return signed;
    }

    private static Path createUnsignedArchive(Path target, String metaJson, byte[] payload) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(target.toFile()))) {
            // Store entries uncompressed so tests can deterministically flip a single byte in-place
            writeStoredEntry(zos, PackMetadata.ARCHIVE_ENTRY_PATH, metaJson.getBytes(StandardCharsets.UTF_8));
            writeStoredEntry(zos, "classes.dex", payload);
        }
        return target;
    }

    private static void writeStoredEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(data.length);
        entry.setCompressedSize(data.length);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data);
        entry.setCrc(crc.getValue());
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
    }

    private static Path stripApkSigningBlockKeepingV1(Path signedApk, Path output) throws IOException {
        try (ZipFile zin = new ZipFile(signedApk.toFile());
             ZipOutputStream zout = new ZipOutputStream(new FileOutputStream(output.toFile()))) {
            Enumeration<? extends ZipEntry> entries = zin.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                zout.putNextEntry(new ZipEntry(e.getName()));
                try (InputStream in = zin.getInputStream(e)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        zout.write(buf, 0, n);
                    }
                }
                zout.closeEntry();
            }
        }
        return output;
    }

    private static void generateKeystore(Path ksPath, String dname) throws Exception {
        runProcess(
                "keytool",
                "-genkeypair",
                "-keystore", ksPath.toString(),
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keypass", KS_PASS,
                "-alias", KEY_ALIAS,
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "30",
                "-dname", dname);
    }

    private static void signWithJarsigner(Path unsignedJar, Path signedJar, Path keystore) throws Exception {
        runProcess(
                "jarsigner",
                "-keystore", keystore.toString(),
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keypass", KS_PASS,
                "-signedjar", signedJar.toString(),
                unsignedJar.toString(),
                KEY_ALIAS);
    }

    private static String extractCertSha256(Path ksPath) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ksPath)) {
            ks.load(in, KS_PASS.toCharArray());
        }
        Certificate cert = ks.getCertificate(KEY_ALIAS);
        return sha256Hex(cert.getEncoded());
    }

    private static Path locateApksigner() {
        String androidHome = System.getenv("ANDROID_HOME");
        if (androidHome == null || androidHome.isEmpty()) {
            androidHome = System.getenv("ANDROID_SDK_ROOT");
        }
        if (androidHome != null && !androidHome.isEmpty()) {
            File btRoot = new File(androidHome, "build-tools");
            File[] versions = btRoot.listFiles(File::isDirectory);
            if (versions != null && versions.length > 0) {
                Arrays.sort(versions, (a, b) -> b.getName().compareTo(a.getName()));
                for (File v : versions) {
                    File bin = new File(v, "apksigner");
                    if (bin.isFile()) return bin.toPath();
                }
            }
        }
        throw new IllegalStateException("apksigner not found under ANDROID_HOME=" + androidHome);
    }

    private static void runProcess(String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        byte[] output = p.getInputStream().readAllBytes();
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException("Command failed (exit " + code + "): " + Arrays.toString(cmd)
                    + "\n" + new String(output, StandardCharsets.UTF_8));
        }
    }

    private static String metadataJson(String packId, int apiVersion, int minBase, int versionCode) {
        return String.format(
                Locale.ROOT,
                "{\"packId\":\"%s\",\"packApiVersion\":%d,\"minBaseVersionCode\":%d,\"packVersionCode\":%d}",
                packId, apiVersion, minBase, versionCode);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return PackDownloader.toHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        Files.walk(root)
                .sorted((a, b) -> b.compareTo(a))
                .forEach(p -> {
                    p.toFile().setWritable(true, false);
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
    }
}
