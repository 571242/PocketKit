package cn.xianhua.pocketkit.pack.api;

/**
 * 宿主与独立 `.apk` 插件包之间的稳定 SPI 协议版本。
 *
 * <p>仅在发生破坏性接口变更时递增 {@link #CURRENT}。验证器会拒绝任何不在
 * [{@link #MIN_SUPPORTED}, {@link #CURRENT}] 区间内的插件包。
 */
public final class PackApiVersion {
    public static final int CURRENT = 1;
    public static final int MIN_SUPPORTED = 1;

    private PackApiVersion() {}

    public static boolean isCompatible(int version) {
        return version >= MIN_SUPPORTED && version <= CURRENT;
    }
}
