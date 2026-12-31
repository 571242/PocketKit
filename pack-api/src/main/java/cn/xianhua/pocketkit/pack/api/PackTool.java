package cn.xianhua.pocketkit.pack.api;

/**
 * 独立 `.apk` 插件工具的统一入口 SPI。
 *
 * <p>每个在 {@code assets/pack-manifest.json} 中声明的 {@code entryClass} 必须提供公开无参构造器
 * 并实现本接口。宿主通过 {@code DexClassLoader} 反射实例化后，在主线程调用 {@link #build(String, PackHostBridge)}。
 */
public interface PackTool {

    /**
     * 构建工具界面并绑定交互逻辑。
     *
     * @param toolId 当前启动的工具编号
     * @param host   宿主桥接接口（包含程序化控件助手与 {@code PackResourceContext}）
     */
    void build(String toolId, PackHostBridge host);

    /** 声明该入口实现是否支持指定的工具编号。 */
    default boolean supports(String toolId) {
        return true;
    }

    /** 不可用或存在边界限制时的中文说明。 */
    default String limitation(String toolId) {
        return "";
    }
}
