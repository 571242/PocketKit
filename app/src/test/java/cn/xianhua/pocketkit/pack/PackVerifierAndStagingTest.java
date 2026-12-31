package cn.xianhua.pocketkit.pack;

import cn.xianhua.pocketkit.BuildConfig;
import cn.xianhua.pocketkit.pack.api.PackManifest;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Pure JVM tests for fail-closed PackVerifier, read-only PackStager, and PackStore. */
public final class PackVerifierAndStagingTest {
    private static final String TRUSTED_CERT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String UNTRUSTED_CERT = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void verifiesValidSignedApkStagesReadOnlyAndPersistsInStore() throws Exception {
        File apk = createFakeApk(validManifestJson(1, BuildConfig.VERSION_CODE), true);
        String sha256 = PackVerifier.computeSha256Hex(apk);

        PackVerifier verifier = new PackVerifier(fixedSigners(Collections.singleton(TRUSTED_CERT), Collections.singleton(TRUSTED_CERT)), BuildConfig.VERSION_CODE);
        PackVerifier.VerifiedPack verified = verifier.verify(apk, sha256);
        assertEquals("cn.xianhua.pocketkit.pack.sample", verified.manifest.packId);
        assertEquals(sha256, verified.sha256Hex);

        File codeCache = temp.newFolder("code_cache");
        PackStager stager = new PackStager(codeCache);
        PackStager.StagedApk staged = stager.stage(verified.apkFile, verified.manifest.packId, verified.sha256Hex);
        assertTrue("Staged APK must exist", staged.apkFile.isFile());
        assertFalse("Staged APK must be read-only for Android 14+ DCL", staged.apkFile.canWrite());
        assertTrue("Staged APK must reside under codeCacheDir",
                staged.apkFile.getAbsolutePath().startsWith(codeCache.getAbsolutePath()));

        File storeDir = temp.newFolder("pack_store");
        PackStore store = new PackStore(storeDir);
        PackStore.InstalledPackRecord record = store.installVerified(verified);
        assertEquals(verified.manifest.packId, record.packId);
        assertNotNull(store.findTool("P901"));
        assertEquals(1, store.listInstalled().size());

        assertTrue(store.remove(record.packId));
        assertNull(store.findTool("P901"));
        stager.evict(record.packId);
        assertFalse(staged.apkFile.exists());
    }

    @Test
    public void failsClosedOnTamperedHashOrUntrustedSignatureOrBadManifest() throws Exception {
        File apk = createFakeApk(validManifestJson(1, BuildConfig.VERSION_CODE), true);

        PackVerifier trustedVerifier = new PackVerifier(
                fixedSigners(Collections.singleton(TRUSTED_CERT), Collections.singleton(TRUSTED_CERT)),
                BuildConfig.VERSION_CODE);
        assertVerifyFails(trustedVerifier, new File(temp.getRoot(), "missing.apk"), null,
                PackVerificationException.Code.FILE_MISSING);
        assertVerifyFails(trustedVerifier, apk, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                PackVerificationException.Code.SHA256_MISMATCH);

        PackVerifier unsignedVerifier = new PackVerifier(
                fixedSigners(Collections.emptySet(), Collections.singleton(TRUSTED_CERT)),
                BuildConfig.VERSION_CODE);
        assertVerifyFails(unsignedVerifier, apk, null, PackVerificationException.Code.SIGNATURE_MISSING);

        PackVerifier untrustedVerifier = new PackVerifier(
                fixedSigners(Collections.singleton(UNTRUSTED_CERT), Collections.singleton(TRUSTED_CERT)),
                BuildConfig.VERSION_CODE);
        assertVerifyFails(untrustedVerifier, apk, null, PackVerificationException.Code.SIGNATURE_UNTRUSTED);

        File noManifestApk = createFakeApk(null, true);
        assertVerifyFails(trustedVerifier, noManifestApk, null, PackVerificationException.Code.MANIFEST_MISSING);

        File noDexApk = createFakeApk(validManifestJson(1, BuildConfig.VERSION_CODE), false);
        assertVerifyFails(trustedVerifier, noDexApk, null, PackVerificationException.Code.INVALID_ARCHIVE);

        File futureBaseApk = createFakeApk(validManifestJson(1, BuildConfig.VERSION_CODE + 10), true);
        assertVerifyFails(trustedVerifier, futureBaseApk, null, PackVerificationException.Code.MANIFEST_INVALID);

        File badApiApk = createFakeApk(validManifestJson(99, BuildConfig.VERSION_CODE), true);
        assertVerifyFails(trustedVerifier, badApiApk, null, PackVerificationException.Code.MANIFEST_INVALID);

        File corruptZip = temp.newFile("corrupt.apk");
        Files.write(corruptZip.toPath(), "not-a-zip".getBytes(StandardCharsets.UTF_8));
        assertVerifyFails(trustedVerifier, corruptZip, null, PackVerificationException.Code.INVALID_ARCHIVE);
    }

    private File createFakeApk(String manifestJson, boolean includeDex) throws Exception {
        File file = temp.newFile("plugin-" + System.nanoTime() + ".apk");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(file))) {
            if (includeDex) {
                zos.putNextEntry(new ZipEntry("classes.dex"));
                zos.write("dex\n035\0fake".getBytes(StandardCharsets.US_ASCII));
                zos.closeEntry();
            }
            if (manifestJson != null) {
                zos.putNextEntry(new ZipEntry(PackManifest.ASSET_PATH));
                zos.write(manifestJson.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return file;
    }

    private static String validManifestJson(int apiVersion, int minBaseVersion) {
        return "{\"packId\":\"cn.xianhua.pocketkit.pack.sample\",\"packVersion\":1,\"packVersionName\":\"1.0.0\","
                + "\"packApiVersion\":" + apiVersion + ",\"minBaseVersionCode\":" + minBaseVersion + ","
                + "\"tools\":[{\"id\":\"P901\",\"name\":\"示例插件\",\"category\":\"开发与文本\","
                + "\"description\":\"测试插件\",\"entryClass\":\"cn.xianhua.pocketkit.pack.sample.SamplePackTool\"}]}";
    }

    private static PackVerifier.SignatureProvider fixedSigners(Set<String> apkSigners, Set<String> trustedSigners) {
        return new PackVerifier.SignatureProvider() {
            @Override
            public Set<String> extractApkSignerSha256(File apkFile) {
                return apkSigners;
            }

            @Override
            public Set<String> trustedSignerSha256() {
                return trustedSigners;
            }
        };
    }

    private static void assertVerifyFails(PackVerifier verifier, File apk, String expectedSha,
                                          PackVerificationException.Code expectedCode) {
        try {
            verifier.verify(apk, expectedSha);
            fail("Expected " + expectedCode);
        } catch (PackVerificationException ex) {
            assertEquals(expectedCode, ex.code);
        }
    }
}
