package cn.xianhua.pocketkit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 已下线工具的迁移说明注册表（纯 Java 17，无 Android UI 依赖，便于 JVM 单测）。
 *
 * <p>当旧版本的桌面快捷方式（OPEN_TOOL）或历史记录指向已下线工具时，
 * 应用展示清晰的中文下线说明与替代建议，不静默失败，也不自动删除用户本地文件或偏好设置。
 */
public final class RetiredToolNotice {
    public static final String DATA_SAFE_NOTE = "你的本地文件和个人数据未被删除。";

    public static final class Entry {
        public final String id;
        public final String title;
        public final String reason;
        public final String alternative;
        public final String suggestedToolId;

        Entry(String id, String title, String reason, String alternative, String suggestedToolId) {
            this.id = id;
            this.title = title;
            this.reason = reason;
            this.alternative = alternative;
            this.suggestedToolId = suggestedToolId;
        }

        public boolean hasSuggestedTool() {
            return suggestedToolId != null && !suggestedToolId.isEmpty();
        }

        public String dialogMessage() {
            StringBuilder sb = new StringBuilder();
            sb.append("工具「").append(title).append("」（编号 ").append(id).append("）已从拾用下线。\n\n");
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
        register(map, "095", "每日60s看世界",
                "该工具依赖不稳定的第三方外部资讯接口，与拾用专注本地离线工具的定位不符。",
                "可使用「无痕浏览（N02）」或「脚本浏览器（N05）」直接访问你信赖的新闻来源。",
                "N02");
        register(map, "097", "快递查询",
                "该工具依赖易受限流与改版影响的第三方外部快递查询接口，稳定性不足。",
                "建议使用快递官方渠道或「无痕浏览（N02）」查询物流进度。",
                "N02");
        register(map, "106", "历史上的今天",
                "该工具依赖第三方外部百科接口，在网络受限时易失效。",
                "可通过「无痕浏览（N02）」查阅历史资料。",
                "N02");
        register(map, "111", "QQ强制会话",
                "该工具依赖第三方社交应用私有跳转协议，受平台策略限制易失效。",
                "请直接在对应通讯应用中搜索或发起会话。",
                null);
        REGISTRY = Collections.unmodifiableMap(map);
    }

    private RetiredToolNotice() { }

    private static void register(Map<String, Entry> map, String id, String title,
                                 String reason, String alternative, String suggestedToolId) {
        map.put(id, new Entry(id, title, reason, alternative, suggestedToolId));
    }

    public static boolean isRetired(String id) {
        return id != null && REGISTRY.containsKey(id);
    }

    public static Entry get(String id) {
        return id == null ? null : REGISTRY.get(id);
    }

    public static Set<String> allIds() {
        return REGISTRY.keySet();
    }
}
