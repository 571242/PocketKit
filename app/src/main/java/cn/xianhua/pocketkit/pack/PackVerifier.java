package cn.xianhua.pocketkit.pack;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import cn.xianhua.pocketkit.BuildConfig;
import cn.xianhua.pocketkit.pack.api.PackManifest;
import cn.xianhua.pocketkit.pack.api.PackValidationException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 独立 `.apk` 插件包的 fail-closed 校验器。
 *
 * <p>在任何 {@code DexClassLoader} 类加载或 {@code Resources} 反射桥接之前，严格执行：
 * <ol>
 *   <li>文件存在与 ZIP/APK 结构完整性检查；</li>
 *   <li>APK 签名证书 SHA-256 与可信签名集合比对（默认绑定宿主应用自身签名证书）；</li>
 *   <li>APK 完整文件 SHA-256 摘要校验（若调用方或本地安装记录提供了期望摘要）；</li>
 *   <li>{@code assets/pack-manifest.json} 解析、{@code packApiVersion} 兼容性与
 *       {@code minBaseVersionCode <= BuildConfig.VERSION_CODE} 校验。</li>
 * </ol>
 */
public final class PackVerifier {
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;

    /** 提取 APK 与宿主签名证书 SHA-256 集合的抽象，便于 JVM 单测注入与 Android 运行时解耦。 */
    public interface SignatureProvider {
        Set<String> extractApkSignerSha256(File apkFile) throws PackVerificationException;
        Set<String> trustedSignerSha256() throws PackVerificationException;
    }

    public static final class VerifiedPack {
        public final File apkFile;
        public final String sha256Hex;
        public final String matchedSignerSha256;
        public final PackManifest manifest;

        public VerifiedPack(File apkFile, String sha256Hex, String matchedSignerSha256, PackManifest manifest) {
            this.apkFile = apkFile;
            this.sha256Hex = sha256Hex;
            this.matchedSignerSha256 = matchedSignerSha256;
            this.manifest = manifest;
        }
    }

    private final SignatureProvider signatureProvider;
    private final int hostBaseVersionCode;

    public PackVerifier(Context context) {
        this(new AndroidPackageSignatureProvider(context.getApplicationContext()), BuildConfig.VERSION_CODE);
    }

    public PackVerifier(SignatureProvider signatureProvider, int hostBaseVersionCode) {
        this.signatureProvider = signatureProvider;
        this.hostBaseVersionCode = hostBaseVersionCode;
    }

    /**
     * 校验指定 `.apk` 插件文件；任一检查失败立即抛出 {@link PackVerificationException}。
     *
     * @param apkFile        待校验的插件 `.apk` 文件
     * @param expectedSha256 可选的期望 SHA-256 十六进制摘要（若非空则强制常时间比对）
     */
    public VerifiedPack verify(File apkFile, String expectedSha256) throws PackVerificationException {
        if (apkFile == null || !apkFile.isFile() || !apkFile.canRead()) {
            throw new PackVerificationException(PackVerificationException.Code.FILE_MISSING,
                    "插件 APK 文件不存在或不可读。");
        }

        final String actualSha256 = computeSha256Hex(apkFile);
        if (expectedSha256 != null && !expectedSha256.trim().isEmpty()) {
            String normalizedExpected = expectedSha256.trim().toLowerCase(Locale.ROOT);
            if (!MessageDigest.isEqual(
                    actualSha256.getBytes(StandardCharsets.US_ASCII),
                    normalizedExpected.getBytes(StandardCharsets.US_ASCII))) {
                throw new PackVerificationException(PackVerificationException.Code.SHA256_MISMATCH,
                        "插件 APK 摘要校验失败，文件可能已被篡改或损坏。");
            }
        }

        final Set<String> apkSigners = signatureProvider.extractApkSignerSha256(apkFile);
        if (apkSigners == null || apkSigners.isEmpty()) {
            throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_MISSING,
                    "插件 APK 缺少有效数字签名，已拒绝加载。");
        }
        final Set<String> trustedSigners = signatureProvider.trustedSignerSha256();
        if (trustedSigners == null || trustedSigners.isEmpty()) {
            throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_UNTRUSTED,
                    "宿主可信签名证书不可用，已拒绝加载插件。");
        }

        String matchedSigner = null;
        for (String signer : apkSigners) {
            String norm = signer == null ? "" : signer.trim().toLowerCase(Locale.ROOT);
            if (!norm.isEmpty() && trustedSigners.contains(norm)) {
                matchedSigner = norm;
                break;
            }
        }
        if (matchedSigner == null) {
            throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_UNTRUSTED,
                    "插件 APK 签名与宿主可信证书不匹配，已拒绝加载。");
        }

        final PackManifest manifest = readAndValidateManifest(apkFile);
        return new VerifiedPack(apkFile, actualSha256, matchedSigner, manifest);
    }

    private PackManifest readAndValidateManifest(File apkFile) throws PackVerificationException {
        try (ZipFile zip = new ZipFile(apkFile)) {
            ZipEntry dexEntry = zip.getEntry("classes.dex");
            if (dexEntry == null || dexEntry.isDirectory()) {
                throw new PackVerificationException(PackVerificationException.Code.INVALID_ARCHIVE,
                        "插件 APK 缺少 classes.dex，无法作为可执行插件加载。");
            }
            ZipEntry manifestEntry = zip.getEntry(PackManifest.ASSET_PATH);
            if (manifestEntry == null || manifestEntry.isDirectory()) {
                throw new PackVerificationException(PackVerificationException.Code.MANIFEST_MISSING,
                        "插件 APK 缺少清单文件：" + PackManifest.ASSET_PATH);
            }
            String jsonText;
            try (InputStream in = zip.getInputStream(manifestEntry)) {
                jsonText = readBoundedUtf8(in, MAX_MANIFEST_BYTES);
            }
            PackManifest manifest = PackManifest.parse(jsonText);
            manifest.validate(hostBaseVersionCode);
            return manifest;
        } catch (PackVerificationException ex) {
            throw ex;
        } catch (PackValidationException ex) {
            throw new PackVerificationException(PackVerificationException.Code.MANIFEST_INVALID,
                    ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new PackVerificationException(PackVerificationException.Code.INVALID_ARCHIVE,
                    "插件 APK 压缩结构损坏或无法读取：" + ex.getMessage(), ex);
        }
    }

    public static String computeSha256Hex(File file) throws PackVerificationException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[16384];
            try (InputStream in = new FileInputStream(file)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            return toHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new PackVerificationException(PackVerificationException.Code.INVALID_ARCHIVE,
                    "无法计算插件 APK 的 SHA-256 摘要：" + ex.getMessage(), ex);
        }
    }

    public static String sha256Hex(byte[] data) throws PackVerificationException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_UNTRUSTED,
                    "系统缺少 SHA-256 摘要算法。", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String readBoundedUtf8(InputStream in, int maxBytes) throws IOException, PackVerificationException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new PackVerificationException(PackVerificationException.Code.MANIFEST_INVALID,
                        "插件清单体积超过上限（256 KB）。");
            }
            out.write(buf, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * 基于 Android {@link PackageManager} 的默认签名提取器：同时校验 APK 签名并将宿主自身证书作为可信集。
     */
    public static final class AndroidPackageSignatureProvider implements SignatureProvider {
        private final Context context;
        private final Set<String> explicitTrustedSigners;

        public AndroidPackageSignatureProvider(Context context) {
            this(context, null);
        }

        public AndroidPackageSignatureProvider(Context context, Set<String> explicitTrustedSigners) {
            this.context = context.getApplicationContext();
            if (explicitTrustedSigners == null) {
                this.explicitTrustedSigners = null;
            } else {
                Set<String> normalized = new LinkedHashSet<>();
                for (String s : explicitTrustedSigners) {
                    if (s != null && !s.trim().isEmpty()) {
                        normalized.add(s.trim().toLowerCase(Locale.ROOT));
                    }
                }
                this.explicitTrustedSigners = Collections.unmodifiableSet(normalized);
            }
        }

        @Override
        @SuppressWarnings("deprecation")
        public Set<String> extractApkSignerSha256(File apkFile) throws PackVerificationException {
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_MISSING,
                        "PackageManager 不可用，无法校验插件签名。");
            }
            int flags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo info = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (info == null) {
                throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_MISSING,
                        "系统无法解析插件 APK 签名（文件可能未签名或已被篡改）。");
            }
            return collectSignatures(info);
        }

        @Override
        @SuppressWarnings("deprecation")
        public Set<String> trustedSignerSha256() throws PackVerificationException {
            if (explicitTrustedSigners != null) {
                return explicitTrustedSigners;
            }
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_UNTRUSTED,
                        "PackageManager 不可用，无法读取宿主签名证书。");
            }
            int flags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            try {
                PackageInfo hostInfo = pm.getPackageInfo(context.getPackageName(), flags);
                return collectSignatures(hostInfo);
            } catch (PackageManager.NameNotFoundException ex) {
                throw new PackVerificationException(PackVerificationException.Code.SIGNATURE_UNTRUSTED,
                        "无法获取宿主应用签名证书。", ex);
            }
        }

        @SuppressWarnings("deprecation")
        private static Set<String> collectSignatures(PackageInfo info) throws PackVerificationException {
            Set<String> hashes = new LinkedHashSet<>();
            if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
                SigningInfo signingInfo = info.signingInfo;
                Signature[] sigs = signingInfo.hasMultipleSigners()
                        ? signingInfo.getApkContentsSigners()
                        : signingInfo.getSigningCertificateHistory();
                if (sigs != null) {
                    for (Signature sig : sigs) {
                        if (sig != null) hashes.add(sha256Hex(sig.toByteArray()));
                    }
                }
            }
            if (hashes.isEmpty() && info.signatures != null) {
                for (Signature sig : info.signatures) {
                    if (sig != null) hashes.add(sha256Hex(sig.toByteArray()));
                }
            }
            return Collections.unmodifiableSet(hashes);
        }
    }
}
