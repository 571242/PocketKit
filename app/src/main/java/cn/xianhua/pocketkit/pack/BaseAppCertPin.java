package cn.xianhua.pocketkit.pack;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Extracts the running PocketKit base APK's own signing certificate SHA-256 digest(s)
 * and {@code versionCode} from {@link PackageManager}.
 *
 * <p>Because pinning reads the installed base APK's certificate dynamically, release builds
 * signed with {@code POCKETKIT_KEYSTORE_B64} pin to the release certificate while local
 * debug builds pin to the local debug keystore certificate.
 */
public final class BaseAppCertPin {
    private BaseAppCertPin() { }

    /**
     * Returns the lowercase hex SHA-256 digest(s) of the running base APK's signing certificate(s).
     */
    @SuppressWarnings("deprecation")
    public static Set<String> getBaseAppCertDigests(Context context) throws PackSecurityException {
        Context app = context.getApplicationContext();
        PackageManager pm = app.getPackageManager();
        String pkg = app.getPackageName();
        Signature[] signatures;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageInfo info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo signingInfo = info.signingInfo;
                if (signingInfo == null) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                            "Base app SigningInfo is null");
                }
                signatures = signingInfo.hasMultipleSigners()
                        ? signingInfo.getApkContentsSigners()
                        : signingInfo.getSigningCertificateHistory();
            } else {
                PackageInfo info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
                signatures = info.signatures;
            }
        } catch (PackageManager.NameNotFoundException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                    "Failed to resolve base app package info", ex);
        }

        if (signatures == null || signatures.length == 0) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                    "Base app has no signing certificates");
        }

        Set<String> digests = new LinkedHashSet<>();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature sig : signatures) {
                if (sig != null) {
                    digests.add(PackDownloader.toHex(md.digest(sig.toByteArray())));
                }
            }
        } catch (NoSuchAlgorithmException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                    "SHA-256 unavailable", ex);
        }
        if (digests.isEmpty()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                    "Base app signing certificates list is empty");
        }
        return Collections.unmodifiableSet(digests);
    }

    /**
     * Returns the running base APK's {@code versionCode} across API 26–36.
     */
    @SuppressWarnings("deprecation")
    public static long getBaseVersionCode(Context context) throws PackSecurityException {
        Context app = context.getApplicationContext();
        try {
            PackageInfo info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return info.getLongVersionCode();
            }
            return info.versionCode;
        } catch (PackageManager.NameNotFoundException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.BASE_VERSION_TOO_OLD,
                    "Failed to read base app versionCode", ex);
        }
    }
}
