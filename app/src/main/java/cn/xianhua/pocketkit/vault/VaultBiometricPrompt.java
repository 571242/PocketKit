package cn.xianhua.pocketkit.vault;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;

import androidx.annotation.ChecksSdkIntAtLeast;
import androidx.annotation.RequiresApi;

import java.util.Objects;
import java.util.concurrent.Executor;

import javax.crypto.Cipher;

/**
 * Zero-dependency platform {@link BiometricPrompt} bridge gated at API 28+.
 *
 * <p>All references to {@link BiometricPrompt} and {@link BiometricManager} live inside
 * nested static helper classes that are only resolved when {@code Build.VERSION.SDK_INT >= 28}
 * (or {@code >= 29}/{@code >= 30}), preventing {@link NoClassDefFoundError} on API 26 and 27.
 */
public final class VaultBiometricPrompt {

    public static final int MIN_BIOMETRIC_API = 28;

    public enum Availability {
        AVAILABLE,
        UNSUPPORTED_API,
        NO_HARDWARE,
        NOT_ENROLLED,
        UNAVAILABLE
    }

    public enum FallbackReason {
        UNSUPPORTED_API,
        NO_BIOMETRICS_ENROLLED,
        USER_CANCELLED,
        KEY_INVALIDATED,
        AUTH_ERROR
    }

    public interface CryptoAuthCallback {
        void onSucceeded(Cipher authenticatedCipher);

        void onFallbackToPassword(FallbackReason reason, String userMessage);
    }

    private VaultBiometricPrompt() {
    }

    /**
     * Pure-Java API level check matching {@code BrowserHomeActivity}'s API 28 gating pattern.
     */
    @ChecksSdkIntAtLeast(api = MIN_BIOMETRIC_API)
    public static boolean isApiSupported() {
        return isApiSupported(Build.VERSION.SDK_INT);
    }

    public static boolean isApiSupported(int sdkInt) {
        return sdkInt >= MIN_BIOMETRIC_API;
    }

    public static String apiLimitationNotice() {
        return apiLimitationNotice(Build.VERSION.SDK_INT);
    }

    public static String apiLimitationNotice(int sdkInt) {
        return isApiSupported(sdkInt) ? "" : "生物识别解锁需要 Android 9 及以上，当前请使用主密码解锁。";
    }

    public static Availability checkAvailability(Context context) {
        if (!isApiSupported()) {
            return Availability.UNSUPPORTED_API;
        }
        Objects.requireNonNull(context, "context");
        if (Build.VERSION.SDK_INT >= 30) {
            return Api30Manager.check(context);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            return Api29Manager.check(context);
        }
        return Api28Hardware.check(context);
    }

    /**
     * Launches the platform biometric prompt bound to {@code cipher} inside
     * {@link BiometricPrompt.CryptoObject}. On API 26/27 or unavailable devices, immediately
     * invokes {@link CryptoAuthCallback#onFallbackToPassword(FallbackReason, String)}.
     */
    public static CancellationSignal authenticate(
            Context context,
            Cipher cipher,
            String title,
            String subtitle,
            String negativeButtonText,
            CryptoAuthCallback callback) {
        Objects.requireNonNull(callback, "callback");
        if (!isApiSupported()) {
            callback.onFallbackToPassword(FallbackReason.UNSUPPORTED_API, apiLimitationNotice());
            return null;
        }
        Objects.requireNonNull(context, "context");
        if (cipher == null) {
            callback.onFallbackToPassword(FallbackReason.AUTH_ERROR, "生物识别密钥未就绪，请使用主密码解锁。");
            return null;
        }
        Availability availability = checkAvailability(context);
        if (availability == Availability.NOT_ENROLLED) {
            callback.onFallbackToPassword(FallbackReason.NO_BIOMETRICS_ENROLLED, "设备尚未录入生物识别信息，请使用主密码解锁。");
            return null;
        }
        if (availability != Availability.AVAILABLE) {
            callback.onFallbackToPassword(FallbackReason.AUTH_ERROR, "当前设备不支持或暂不可用生物识别，请使用主密码解锁。");
            return null;
        }
        return Api28Prompt.authenticate(context, cipher, title, subtitle, negativeButtonText, callback);
    }

    private static final class Api28Hardware {
        static Availability check(Context context) {
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                return Availability.UNAVAILABLE;
            }
            if (pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)) {
                return Availability.AVAILABLE;
            }
            return Availability.NO_HARDWARE;
        }
    }

    @RequiresApi(29)
    private static final class Api29Manager {
        @SuppressWarnings("deprecation")
        static Availability check(Context context) {
            BiometricManager bm = context.getSystemService(BiometricManager.class);
            if (bm == null) {
                return Availability.UNAVAILABLE;
            }
            return mapBiometricStatus(bm.canAuthenticate());
        }
    }

    @RequiresApi(30)
    private static final class Api30Manager {
        static Availability check(Context context) {
            BiometricManager bm = context.getSystemService(BiometricManager.class);
            if (bm == null) {
                return Availability.UNAVAILABLE;
            }
            return mapBiometricStatus(bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG));
        }
    }

    private static Availability mapBiometricStatus(int status) {
        switch (status) {
            case BiometricManager.BIOMETRIC_SUCCESS:
                return Availability.AVAILABLE;
            case BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE:
                return Availability.NO_HARDWARE;
            case BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED:
                return Availability.NOT_ENROLLED;
            default:
                return Availability.UNAVAILABLE;
        }
    }

    @RequiresApi(28)
    private static final class Api28Prompt {
        static CancellationSignal authenticate(
                Context context,
                Cipher cipher,
                String title,
                String subtitle,
                String negativeButtonText,
                CryptoAuthCallback callback) {
            Executor executor = context.getMainExecutor();
            CancellationSignal cancellationSignal = new CancellationSignal();
            BiometricPrompt.Builder builder = new BiometricPrompt.Builder(context)
                    .setTitle(title == null || title.isEmpty() ? "生物识别验证" : title)
                    .setNegativeButton(
                            negativeButtonText == null || negativeButtonText.isEmpty() ? "使用主密码" : negativeButtonText,
                            executor,
                            (dialog, which) -> callback.onFallbackToPassword(
                                    FallbackReason.USER_CANCELLED, "已切换为主密码解锁。"));
            if (subtitle != null && !subtitle.isEmpty()) {
                builder.setSubtitle(subtitle);
            }
            BiometricPrompt prompt = builder.build();
            prompt.authenticate(
                    new BiometricPrompt.CryptoObject(cipher),
                    cancellationSignal,
                    executor,
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            BiometricPrompt.CryptoObject crypto = result == null ? null : result.getCryptoObject();
                            Cipher authed = crypto == null ? null : crypto.getCipher();
                            if (authed == null) {
                                callback.onFallbackToPassword(FallbackReason.AUTH_ERROR, "生物识别密钥校验失败，请使用主密码。");
                            } else {
                                callback.onSucceeded(authed);
                            }
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, CharSequence errString) {
                            if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS) {
                                callback.onFallbackToPassword(
                                        FallbackReason.NO_BIOMETRICS_ENROLLED, "设备未录入生物识别，请使用主密码。");
                            } else if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                                    || errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED) {
                                callback.onFallbackToPassword(
                                        FallbackReason.USER_CANCELLED, "已取消生物识别，请使用主密码。");
                            } else {
                                callback.onFallbackToPassword(
                                        FallbackReason.AUTH_ERROR, "生物识别暂不可用，请使用主密码。");
                            }
                        }
                    });
            return cancellationSignal;
        }
    }
}
