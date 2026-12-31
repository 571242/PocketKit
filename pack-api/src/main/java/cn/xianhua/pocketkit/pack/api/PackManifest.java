package cn.xianhua.pocketkit.pack.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 独立 `.apk` 插件包内的 {@code assets/pack-manifest.json} 不可变清单模型与 fail-closed 校验器。
 */
public final class PackManifest {
    public static final String ASSET_PATH = "assets/pack-manifest.json";

    private static final Pattern SAFE_PACK_ID = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$");
    private static final Pattern SAFE_CLASS_NAME = Pattern.compile("^[a-zA-Z_$][a-zA-Z0-9_$]*(\\.[a-zA-Z_$][a-zA-Z0-9_$]*)+$");

    public static final class ToolDescriptor {
        public final String id;
        public final String name;
        public final String category;
        public final String description;
        public final String entryClass;
        public final String keywords;
        public final List<String> enhancements;

        public ToolDescriptor(String id, String name, String category, String description,
                              String entryClass, String keywords, List<String> enhancements) {
            this.id = id;
            this.name = name;
            this.category = category;
            this.description = description;
            this.entryClass = entryClass;
            this.keywords = keywords == null ? "" : keywords;
            this.enhancements = enhancements == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(enhancements));
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("name", name);
            obj.put("category", category);
            obj.put("description", description);
            obj.put("entryClass", entryClass);
            if (!keywords.isEmpty()) obj.put("keywords", keywords);
            if (!enhancements.isEmpty()) obj.put("enhancements", new JSONArray(enhancements));
            return obj;
        }
    }

    public final String packId;
    public final int packVersion;
    public final String packVersionName;
    public final int packApiVersion;
    public final int minBaseVersionCode;
    public final List<ToolDescriptor> tools;

    public PackManifest(String packId, int packVersion, String packVersionName,
                        int packApiVersion, int minBaseVersionCode, List<ToolDescriptor> tools) {
        this.packId = packId;
        this.packVersion = packVersion;
        this.packVersionName = packVersionName;
        this.packApiVersion = packApiVersion;
        this.minBaseVersionCode = minBaseVersionCode;
        this.tools = Collections.unmodifiableList(new ArrayList<>(tools));
    }

    /**
     * 解析 {@code assets/pack-manifest.json} 并校验必需字段与结构完整性（不校验宿主版本号）。
     */
    public static PackManifest parse(String jsonText) throws PackValidationException {
        if (jsonText == null || jsonText.trim().isEmpty()) {
            throw new PackValidationException(PackValidationException.Code.MALFORMED_JSON,
                    "插件清单为空，无法解析。");
        }
        final JSONObject root;
        try {
            root = new JSONObject(jsonText);
        } catch (JSONException ex) {
            throw new PackValidationException(PackValidationException.Code.MALFORMED_JSON,
                    "插件清单 JSON 格式无效：" + ex.getMessage(), ex);
        }

        String packId = requireNonEmptyString(root, "packId");
        if (!SAFE_PACK_ID.matcher(packId).matches()) {
            throw new PackValidationException(PackValidationException.Code.INVALID_PACK_ID,
                    "插件 packId 包含非法字符：" + packId);
        }

        int packVersion = requireInt(root, "packVersion");
        if (packVersion < 1) {
            throw new PackValidationException(PackValidationException.Code.INVALID_PACK_VERSION,
                    "插件 packVersion 必须大于等于 1，实际为：" + packVersion);
        }

        String packVersionName = requireNonEmptyString(root, "packVersionName");
        int packApiVersion = requireInt(root, "packApiVersion");
        int minBaseVersionCode = requireInt(root, "minBaseVersionCode");
        if (minBaseVersionCode < 1) {
            throw new PackValidationException(PackValidationException.Code.MISSING_FIELD,
                    "插件 minBaseVersionCode 必须大于等于 1，实际为：" + minBaseVersionCode);
        }

        JSONArray toolsArray = root.optJSONArray("tools");
        if (toolsArray == null || toolsArray.length() == 0) {
            throw new PackValidationException(PackValidationException.Code.EMPTY_TOOLS,
                    "插件清单未声明任何工具条目（tools 不能为空）。");
        }

        List<ToolDescriptor> parsedTools = new ArrayList<>(toolsArray.length());
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < toolsArray.length(); i++) {
            JSONObject item = toolsArray.optJSONObject(i);
            if (item == null) {
                throw new PackValidationException(PackValidationException.Code.MALFORMED_JSON,
                        "插件清单 tools[" + i + "] 不是有效的 JSON 对象。");
            }
            String id = requireNonEmptyString(item, "id");
            if (!seenIds.add(id)) {
                throw new PackValidationException(PackValidationException.Code.DUPLICATE_TOOL_ID,
                        "插件清单包含重复的工具编号：" + id);
            }
            String name = requireNonEmptyString(item, "name");
            String category = requireNonEmptyString(item, "category");
            String description = requireNonEmptyString(item, "description");
            String entryClass = requireNonEmptyString(item, "entryClass");
            if (!SAFE_CLASS_NAME.matcher(entryClass).matches()) {
                throw new PackValidationException(PackValidationException.Code.INVALID_ENTRY_CLASS,
                        "插件入口类名无效：" + entryClass);
            }
            String keywords = item.optString("keywords", "").trim();
            List<String> enhancements = new ArrayList<>();
            JSONArray extras = item.optJSONArray("enhancements");
            if (extras != null) {
                for (int j = 0; j < extras.length(); j++) {
                    String value = extras.optString(j, "").trim();
                    if (!value.isEmpty()) enhancements.add(value);
                }
            }
            parsedTools.add(new ToolDescriptor(id, name, category, description, entryClass, keywords, enhancements));
        }

        return new PackManifest(packId, packVersion, packVersionName, packApiVersion, minBaseVersionCode, parsedTools);
    }

    /**
     * 校验插件清单与当前宿主版本的兼容性（fail-closed）。
     */
    public void validate(int hostBaseVersionCode) throws PackValidationException {
        if (!PackApiVersion.isCompatible(packApiVersion)) {
            throw new PackValidationException(PackValidationException.Code.UNSUPPORTED_API_VERSION,
                    "插件协议版本不兼容：插件要求 packApiVersion=" + packApiVersion
                            + "，当前宿主支持 " + PackApiVersion.MIN_SUPPORTED + ".." + PackApiVersion.CURRENT + "。");
        }
        if (minBaseVersionCode > hostBaseVersionCode) {
            throw new PackValidationException(PackValidationException.Code.BASE_VERSION_TOO_OLD,
                    "当前拾用版本过低：插件要求最低版本码 " + minBaseVersionCode
                            + "，当前宿主版本码为 " + hostBaseVersionCode + "，请先更新主程序。");
        }
    }

    public ToolDescriptor findTool(String toolId) {
        if (toolId == null) return null;
        for (ToolDescriptor tool : tools) {
            if (toolId.equals(tool.id)) return tool;
        }
        return null;
    }

    public String toJsonString() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("packId", packId);
        obj.put("packVersion", packVersion);
        obj.put("packVersionName", packVersionName);
        obj.put("packApiVersion", packApiVersion);
        obj.put("minBaseVersionCode", minBaseVersionCode);
        JSONArray array = new JSONArray();
        for (ToolDescriptor tool : tools) {
            array.put(tool.toJson());
        }
        obj.put("tools", array);
        return obj.toString();
    }

    private static String requireNonEmptyString(JSONObject obj, String key) throws PackValidationException {
        if (!obj.has(key) || obj.isNull(key)) {
            throw new PackValidationException(PackValidationException.Code.MISSING_FIELD,
                    "插件清单缺少必需字段：" + key);
        }
        Object raw = obj.opt(key);
        if (!(raw instanceof String)) {
            throw new PackValidationException(PackValidationException.Code.MISSING_FIELD,
                    "插件清单字段类型错误（需要字符串）：" + key);
        }
        String value = ((String) raw).trim();
        if (value.isEmpty()) {
            throw new PackValidationException(PackValidationException.Code.MISSING_FIELD,
                    "插件清单字段不能为空：" + key);
        }
        return value;
    }

    private static int requireInt(JSONObject obj, String key) throws PackValidationException {
        if (!obj.has(key) || obj.isNull(key)) {
            throw new PackValidationException(PackValidationException.Code.MISSING_FIELD,
                    "插件清单缺少必需整数字段：" + key);
        }
        Object raw = obj.opt(key);
        if (!(raw instanceof Number)) {
            throw new PackValidationException(PackValidationException.Code.MISSING_FIELD,
                    "插件清单字段类型错误（需要整数）：" + key);
        }
        double d = ((Number) raw).doubleValue();
        int i = ((Number) raw).intValue();
        if (d != i) {
            throw new PackValidationException(PackValidationException.Code.MISSING_FIELD,
                    "插件清单字段必须为整数：" + key);
        }
        return i;
    }
}
