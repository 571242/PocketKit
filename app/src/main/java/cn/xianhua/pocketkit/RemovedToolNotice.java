package cn.xianhua.pocketkit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 已下线工具的迁移说明注册表（纯 Java 17，无 Android UI 依赖，便于 JVM 单测）。
 *
 * <p>当旧版本的置顶记录、最近使用记录或桌面快捷方式（OPEN_TOOL）指向已下线工具时，
 * 应用展示清晰的中文迁移说明，不静默失败，也不自动清除用户的本地数据或偏好设置。
 */
public final class RemovedToolNotice {
    public static final String DATA_SAFE_NOTE = "你的本地文件和个人数据未被删除。";

    public static final class Entry {
        public final String id;
        public final String name;
        public final String reason;
        public final String alternative;
        public final String suggestedToolId;

        Entry(String id, String name, String reason, String alternative, String suggestedToolId) {
            this.id = id;
            this.name = name;
            this.reason = reason;
            this.alternative = alternative;
            this.suggestedToolId = suggestedToolId;
        }

        public String dialogMessage() {
            StringBuilder sb = new StringBuilder();
            sb.append("工具「").append(name).append("」（编号 ").append(id).append("）已从拾用移除。\n\n");
            sb.append("下线原因：").append(reason);
            if (alternative != null && !alternative.isEmpty()) {
                sb.append("\n\n替代建议：").append(alternative);
            }
            sb.append("\n\n").append(DATA_SAFE_NOTE);
            return sb.toString();
        }
    }

    private static final Map<String, Entry> REGISTRY;

    static {
        Map<String, Entry> map = new LinkedHashMap<>();
        register(map, "010", "图片转链接",
                "该工具会将图片上传至公开第三方图床，存在隐私外泄与外链失效风险。",
                "如需在设备间分享图片，可改用「浏览器局域网互传（N01）」或「实验室 / 归档工具」中的「图片转Base64（014）」。",
                "N01");
        register(map, "022", "以图搜图",
                "该工具需将图片上传至公开第三方图床才能构造搜图链接，存在隐私外传风险。",
                "建议直接在系统相册中将图片分享给已安装的识图或搜索应用，无需经过第三方图床中转。",
                null);
        register(map, "095", "每日60s看世界",
                "该工具依赖易变动的第三方外部资讯接口，与拾用专注本地离线工具的定位不符。",
                "可使用「无痕浏览（N02）」或「脚本浏览器（N05）」直接访问你信赖的新闻来源。",
                "N02");
        register(map, "097", "快递查询",
                "该工具依赖第三方外部快递抓取接口，易受限流或接口变更影响而失效。",
                "建议使用快递官方渠道或「无痕浏览（N02）」查询物流进度。",
                "N02");
        register(map, "106", "历史上的今天",
                "该工具依赖第三方外部百科接口，在网络受限时易失效，已从本地工具库移除。",
                "可通过「无痕浏览（N02）」查阅历史资料。",
                "N02");
        register(map, "111", "QQ 会话跳转",
                "该工具依赖第三方社交应用私有协议跳转，受平台策略变化影响易失效。",
                "请直接在对应通讯应用中搜索或发起会话。",
                null);
        register(map, "113", "以图搜番",
                "该工具需将图片上传至第三方外部识番接口，存在隐私外传与外部接口不稳定风险。",
                "请通过浏览器或专门的识图应用自行选择上传。",
                null);
        register(map, "072", "尺子",
                "该工具已从默认目录精简下线，以聚焦高频实用工具。",
                "如需测量距离或物体尺寸，可使用「相机测距（D01）」。",
                "D01");
        REGISTRY = Collections.unmodifiableMap(map);
    }

    private RemovedToolNotice() { }

    private static void register(Map<String, Entry> map, String id, String name,
                                 String reason, String alternative, String suggestedToolId) {
        map.put(id, new Entry(id, name, reason, alternative, suggestedToolId));
    }

    public static boolean isRemoved(String id) {
        return id != null && REGISTRY.containsKey(id);
    }

    public static Entry get(String id) {
        return id == null ? null : REGISTRY.get(id);
    }

    public static Set<String> allIds() {
        return REGISTRY.keySet();
    }
}
