package cn.xianhua.pocketkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Pure JVM assertions for catalog coverage, metadata completeness, and legacy alias compatibility. */
public final class ToolCatalogTest {
    @Test
    public void verifyToolCatalog() throws Exception {
        verify(TestPaths.repoRoot());
    }

    public static void main(String[] args) throws Exception {
        verify(args.length == 0 ? TestPaths.repoRoot() : Path.of(args[0]));
    }

    private static void verify(Path root) throws Exception {
        String json = new String(Files.readAllBytes(root.resolve("app/src/main/assets/selected-tools.json")), java.nio.charset.StandardCharsets.UTF_8);
        JSONArray array = new JSONArray(json);
        Set<String> found = new HashSet<>();
        int hidden = 0;
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.getJSONObject(i);
            String id = obj.getString("id");
            String rawName = obj.getString("name");
            String rawCategory = obj.getString("category");
            require(found.add(id), "duplicate id: " + id);

            String activeCategory = ToolCatalog.category(id, "UNMAPPED");
            require(ToolCatalog.CATEGORIES.contains(activeCategory), "unmapped tool: " + id);
            require(activeCategory.equals(rawCategory),
                    "stale raw category in selected-tools.json for " + id + ": expected " + activeCategory + ", got " + rawCategory);

            ToolRegistry.Entry entry = new ToolRegistry.Entry(obj);
            if (!ToolCatalog.visible(id)) {
                hidden++;
                String canonical = ToolCatalog.canonicalId(id);
                require(!canonical.equals(id), "hidden tool must redirect to canonical id: " + id);
                require(!ToolCatalog.keywords(canonical).trim().isEmpty(),
                        "canonical target missing keywords for hidden alias " + id + " -> " + canonical);
            } else {
                require(ToolDescriptions.has(id), "missing description in ToolDescriptions.COPY for visible tool: " + id);
                String desc = ToolDescriptions.get(entry).trim();
                require(!desc.isEmpty(), "empty description for visible tool: " + id);
                require(!desc.equals(entry.name) && !desc.equals(rawName),
                        "description duplicates title for visible tool: " + id + " (" + desc + ")");
                require(!ToolCatalog.keywords(id).trim().isEmpty(),
                        "missing search keywords in ToolCatalog.keywords() for visible tool: " + id);
            }
        }
        for (String describedId : ToolDescriptions.definedIds()) {
            require(found.contains(describedId), "orphaned id in ToolDescriptions.COPY absent from selected-tools.json: " + describedId);
        }
        for (String removedId : Arrays.asList("009", "093", "098", "099", "110", "112")) {
            require(!ToolDescriptions.has(removedId), "removed tool id must not remain in ToolDescriptions.COPY: " + removedId);
        }
        require(found.size() > 80, "catalog did not load");
        require(hidden == 3, "only merged voice and watermark aliases should be hidden");
        require(ToolCatalog.canonicalId("048").equals("V01") && ToolCatalog.canonicalId("V02").equals("V01"), "legacy voice pins");
        require(ToolCatalog.canonicalId("015").equals("I03"), "legacy watermark pin redirects to unified stamp studio");
        require(ToolCatalog.keywords("I03").contains("水印") && ToolCatalog.keywords("I03").contains("加密"), "unified stamp/watermark/PDF security searchable");
        require(ToolCatalog.canonicalId("034").equals("034"), "normal pin preserved");
        require(ToolCatalog.category("071", "").equals("自动化"), "ticket helper purpose");
        require(ToolCatalog.category("A08", "").equals("影音变声"), "video purpose");
        require(ToolCatalog.category("034", "").equals("文档扫描"), "OCR purpose");

        // Behavioral routing checks for 048, V01, and V02 (migrated from standalone VoiceSelfTest).
        require(!Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/voice/ai")), "AI voice package removed");
        require(!Files.exists(root.resolve("app/src/main/assets/voice-ai")), "AI voice assets removed");
        require(!json.contains("OpenVoice"), "catalog names no AI engine");
        require(AiVoiceToolsActivity.class.getSuperclass() == VoiceToolsActivity.class, "legacy voice route aliases VoiceToolsActivity");
        org.json.JSONArray catalogArray = new org.json.JSONArray(json);
        Set<String> voiceRouted = new HashSet<>();
        for (int i = 0; i < catalogArray.length(); i++) {
            ToolRegistry.Entry entry = new ToolRegistry.Entry(catalogArray.getJSONObject(i));
            if ("048".equals(entry.id) || "V01".equals(entry.id) || "V02".equals(entry.id)) {
                require("AiVoiceToolsActivity".equals(entry.module),
                        "expected " + entry.id + " to route to AiVoiceToolsActivity, got " + entry.module);
                require(entry.activityClass() == AiVoiceToolsActivity.class,
                        "expected " + entry.id + " activityClass to be AiVoiceToolsActivity");
                require(AiVoiceToolsActivity.supports(entry.id), "AiVoiceToolsActivity must support " + entry.id);
                require(!VoiceToolsActivity.limitation(entry.id).isEmpty(), "VoiceToolsActivity must describe " + entry.id);
                voiceRouted.add(entry.id);
            }
        }
        require(voiceRouted.size() == 3, "expected 048, V01, and V02 in catalog, found " + voiceRouted);
        require(!LocalToolsActivity.supports("048"), "dead 048 TTS code must be removed from LocalToolsActivity");
        require(found.contains("D01") && ToolCatalog.category("D01", "").equals("设备测量"), "camera rangefinder entry");
        require(found.contains("D04") && ToolCatalog.category("D04", "").equals("设备测量"), "screen and input test entry");
        require(ToolCatalog.keywords("D04").contains("坏点") && ToolCatalog.keywords("D04").contains("gamepad"), "screen and input test searchable");
        require(found.contains("I02") && ToolCatalog.category("I02", "").equals("图片编辑"), "picture text repair entry");
        require(ToolCatalog.keywords("I02").contains("去字"), "picture text repair searchable");
        require(ToolDescriptions.has("N05") && ToolDescriptions.has("U01"), "flagship tools N05 and U01 have explicit descriptions");
        String manifest = new String(Files.readAllBytes(root.resolve("app/src/main/AndroidManifest.xml")), java.nio.charset.StandardCharsets.UTF_8);
        require(manifest.contains("android:name=\".PatchEditorActivity\""), "picture text repair activity registered");
        require(manifest.contains("android:name=\".ScreenTestActivity\""), "screen test activity registered");
        require(ToolCatalog.keywords("V01").contains("文字转语音"), "merged voice search alias");
        String main = new String(Files.readAllBytes(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java")), java.nio.charset.StandardCharsets.UTF_8);
        require(main.contains("ToolCatalog.canonicalId(id)") && main.contains("putStringSet(\"pinned\""), "pin migration/persistence");
        require(main.contains("out.putString(\"category\"") && main.contains("out.putString(\"query\""), "rotation restores search/category");
        System.out.println("ToolCatalogTest PASS: " + found.size() + " tools, " + ToolCatalog.CATEGORIES.size() + " purpose groups, 2 voice aliases");
    }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
