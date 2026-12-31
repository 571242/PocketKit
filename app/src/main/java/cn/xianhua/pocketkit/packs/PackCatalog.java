package cn.xianhua.pocketkit.packs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可选扩展工具包静态目录（纯 Java 17，无 Android UI 依赖）。
 *
 * <p>收录已从默认内置目录迁出、可按需静默安装与卸载的可选扩展包元数据。
 * 签名校验、清单托管与动态类加载由配套安全/运行时组件提供。
 */
public final class PackCatalog {
    public static final String DEFAULT_PACK_VERSION = "1.0.0";

    public static final class PackSpec {
        public final String packId;
        public final String toolId;
        public final String name;
        public final String category;
        public final String description;
        public final String version;
        public final long expectedBytes;
        public final String sha256;
        public final String downloadUrl;
        public final String module;

        public PackSpec(String packId, String toolId, String name, String category,
                        String description, String version, long expectedBytes,
                        String sha256, String downloadUrl, String module) {
            this.packId = packId;
            this.toolId = toolId;
            this.name = name;
            this.category = category;
            this.description = description;
            this.version = version;
            this.expectedBytes = expectedBytes;
            this.sha256 = sha256;
            this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
            this.module = module == null ? "" : module;
        }

        public String assetFileName() {
            return packId + "-" + version + ".pkpack";
        }
    }

    private static final List<PackSpec> ALL;
    private static final Map<String, PackSpec> BY_PACK_ID;
    private static final Map<String, PackSpec> BY_TOOL_ID;

    // Placeholder digests for catalog entries whose remote release assets are supplied by companion manifest hosting.
    private static final String PLACEHOLDER_SHA_010 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    static {
        List<PackSpec> list = new ArrayList<>();
        list.add(new PackSpec(
                "pack-010-image-link", "010", "图片转链接", "图片处理",
                "按需安装的可选图床上传扩展包（支持自定义图床接口）",
                DEFAULT_PACK_VERSION, 49_152L, PLACEHOLDER_SHA_010, "", ""));
        list.add(new PackSpec(
                "pack-022-reverse-image", "022", "以图搜图", "图片处理",
                "按需安装的可选多引擎识图与反查扩展包",
                DEFAULT_PACK_VERSION, 53_248L, PLACEHOLDER_SHA_010, "", ""));
        list.add(new PackSpec(
                "pack-095-daily-60s", "095", "每日60s看世界", "日常效率",
                "按需安装的可选每日资讯速览扩展包",
                DEFAULT_PACK_VERSION, 40_960L, PLACEHOLDER_SHA_010, "", ""));
        list.add(new PackSpec(
                "pack-097-express-track", "097", "快递查询", "日常效率",
                "按需安装的可选物流单号查询扩展包",
                DEFAULT_PACK_VERSION, 45_056L, PLACEHOLDER_SHA_010, "", ""));
        list.add(new PackSpec(
                "pack-106-history-today", "106", "历史上的今天", "日常效率",
                "按需安装的可选历史事件速查扩展包",
                DEFAULT_PACK_VERSION, 36_864L, PLACEHOLDER_SHA_010, "", ""));
        list.add(new PackSpec(
                "pack-111-qq-jump", "111", "QQ 会话跳转", "日常效率",
                "按需安装的可选外部会话快捷跳转扩展包",
                DEFAULT_PACK_VERSION, 32_768L, PLACEHOLDER_SHA_010, "", ""));
        list.add(new PackSpec(
                "pack-113-anime-search", "113", "以图搜番", "图片处理",
                "按需安装的可选番剧截图检索扩展包",
                DEFAULT_PACK_VERSION, 57_344L, PLACEHOLDER_SHA_010, "", ""));

        Map<String, PackSpec> byPack = new LinkedHashMap<>();
        Map<String, PackSpec> byTool = new LinkedHashMap<>();
        for (PackSpec spec : list) {
            byPack.put(spec.packId, spec);
            byTool.put(spec.toolId, spec);
        }
        ALL = Collections.unmodifiableList(list);
        BY_PACK_ID = Collections.unmodifiableMap(byPack);
        BY_TOOL_ID = Collections.unmodifiableMap(byTool);
    }

    private PackCatalog() { }

    public static List<PackSpec> all() {
        return ALL;
    }

    public static PackSpec findByPackId(String packId) {
        return packId == null ? null : BY_PACK_ID.get(packId);
    }

    public static PackSpec findByToolId(String toolId) {
        return toolId == null ? null : BY_TOOL_ID.get(toolId);
    }
}
