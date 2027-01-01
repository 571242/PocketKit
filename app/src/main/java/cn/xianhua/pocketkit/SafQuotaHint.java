package cn.xianhua.pocketkit;

/**
 * Pure-Java helper for Android Storage Access Framework (SAF) persisted URI grant limits.
 *
 * <p>Android enforces a hard per-app cap of 128 persisted URI permissions on Android 10
 * (API 29) and earlier, and 512 persisted URI permissions on Android 11 (API 30) and higher.
 * Exceeding the limit causes {@code takePersistableUriPermission} to throw
 * {@link SecurityException}.
 */
public final class SafQuotaHint {

    /** Android 10 (API 29) and earlier limit per app. */
    public static final int LIMIT_PRE_API_30 = 128;

    /** Android 11 (API 30) and higher limit per app. */
    public static final int LIMIT_API_30_PLUS = 512;

    /** First API level that raised the persisted URI grant quota to 512. */
    public static final int API_30 = 30;

    /** Headroom threshold below the hard limit at which quota pressure should be reported. */
    public static final int NEAR_LIMIT_MARGIN = 8;

    private SafQuotaHint() {}

    /** Returns the per-app persisted SAF URI permission quota for the given Android SDK level. */
    public static int limitForSdk(int sdkInt) {
        return sdkInt >= API_30 ? LIMIT_API_30_PLUS : LIMIT_PRE_API_30;
    }

    /** Returns true when {@code persistedCount} has reached or exceeded the OS quota. */
    public static boolean isAtLimit(int persistedCount, int sdkInt) {
        return persistedCount >= limitForSdk(sdkInt);
    }

    /** Returns true when {@code persistedCount} is at or near the OS quota. */
    public static boolean isAtOrNearLimit(int persistedCount, int sdkInt) {
        return persistedCount >= limitForSdk(sdkInt) - NEAR_LIMIT_MARGIN;
    }

    /**
     * Returns a user-facing message for a {@link SecurityException} thrown while taking a
     * persistable URI permission. Reports quota exhaustion when at or near the OS limit
     * instead of blaming the storage provider.
     */
    public static String securityExceptionMessage(int persistedCount, int sdkInt) {
        int limit = limitForSdk(sdkInt);
        if (isAtOrNearLimit(persistedCount, sdkInt)) {
            return "长期目录授权数量已接近或达到系统上限（" + persistedCount + "/" + limit
                    + "），请先删除不用的书签或授权目录后重试";
        }
        return "此来源只提供临时授权";
    }
}
