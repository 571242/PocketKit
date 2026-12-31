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
        require(found.size() == 123, "catalog did not load expected 123 tools, got " + found.size());
        require(hidden == 56, "expected 3 legacy aliases + 53 consolidated tools = 56 hidden, got " + hidden);
        require(found.size() - hidden == 67, "expected 67 visible tools after 53-entry consolidation");
        require(ToolCatalog.canonicalId("048").equals("V01") && ToolCatalog.canonicalId("V02").equals("V01"), "legacy voice pins");
        require(ToolCatalog.canonicalId("V03").equals("V01") && ToolCatalog.canonicalId("080").equals("V01") && ToolCatalog.canonicalId("A08").equals("V01"), "AV workbench aliases");
        require(ToolCatalog.canonicalId("015").equals("I03"), "legacy watermark pin redirects to unified stamp studio");
        require(ToolCatalog.keywords("I03").contains("水印") && ToolCatalog.keywords("I03").contains("加密"), "unified stamp/watermark/PDF security searchable");
        require(ToolCatalog.canonicalId("020").equals("020"), "normal pin preserved");
        require(ToolCatalog.canonicalId("034").equals("A03") && ToolCatalog.canonicalId("031").equals("A03"), "doc scan & OCR workbench aliases");
        require(ToolCatalog.canonicalId("A02").equals("A01"), "PDF suite alias");
        require(ToolCatalog.canonicalId("023").equals("011") && ToolCatalog.canonicalId("029").equals("011")
                && ToolCatalog.canonicalId("030").equals("011") && ToolCatalog.canonicalId("032").equals("011"), "image editor aliases");
        require(ToolCatalog.canonicalId("018").equals("013") && ToolCatalog.canonicalId("019").equals("013")
                && ToolCatalog.canonicalId("025").equals("013"), "image layout aliases");
        require(ToolCatalog.canonicalId("074").equals("076") && ToolCatalog.canonicalId("078").equals("076")
                && ToolCatalog.canonicalId("079").equals("076") && ToolCatalog.canonicalId("F01").equals("076"), "storage cleaner aliases");
        require(ToolCatalog.canonicalId("M04").equals("M01") && ToolCatalog.canonicalId("M05").equals("M01")
                && ToolCatalog.canonicalId("M06").equals("M01"), "dual-pane manager aliases");
        require(ToolCatalog.canonicalId("M02").equals("F03") && ToolCatalog.canonicalId("M03").equals("075"), "archive and app manager aliases");
        require(ToolCatalog.canonicalId("104").equals("094") && ToolCatalog.canonicalId("L02").equals("L01"), "dict and mock location aliases");
        require(ToolCatalog.canonicalId("071").equals("C01") && ToolCatalog.canonicalId("081").equals("N01"), "automation and LAN transfer aliases");
        require(ToolCatalog.canonicalId("073").equals("D04") && ToolCatalog.canonicalId("077").equals("D04"), "hardware test aliases");
        require(ToolCatalog.resolveLaunchToolId("A02").equals("A02") && ToolCatalog.resolveLaunchToolId("074").equals("074")
                && ToolCatalog.resolveLaunchToolId("023").equals("011") && ToolCatalog.resolveLaunchToolId("015").equals("I03"), "legacy deep-link resolution");
        require(ToolCatalog.tabKeyFor("048").equals("V01") && ToolCatalog.tabKeyFor("023").equals("011")
                && ToolCatalog.tabKeyFor("A02").equals("A02"), "workbench tab key resolution");
        String[] anchors = {"V01", "011", "013", "002", "A01", "A03", "N04", "N01", "M01", "F03",
                "075", "076", "D02", "094", "C01", "D04", "L01", "067", "051", "064"};
        for (String anchor : anchors) {
            require(ToolCatalog.visible(anchor), "canonical anchor must be visible: " + anchor);
            java.util.List<ToolCatalog.TabSpec> tabs = ToolCatalog.tabsFor(anchor);
            require(tabs.size() >= 2, "anchor must expose >= 2 workbench tabs: " + anchor);
            for (ToolCatalog.TabSpec tab : tabs) {
                require(found.contains(tab.id), "tab id missing from catalog: " + tab.id);
                require(ToolCatalog.canonicalId(tab.id).equals(anchor), "tab id must map to anchor " + anchor + ": " + tab.id);
            }
        }
        require(ToolCatalog.keywords("013").contains("九格切图"), "merged child title searchable on 013");
        require(ToolCatalog.keywords("076").contains("安装包清理") && ToolCatalog.keywords("076").contains("重复文件"), "merged child titles searchable on 076");
        require(ToolCatalog.keywords("064").contains("番茄时钟"), "merged child title searchable on 064");
        require(ToolCatalog.keywords("094").contains("近反义词"), "merged child title searchable on 094");
        require(ToolCatalog.CATEGORIES.size() == 9, "expected 9 balanced categories");
        require(ToolCatalog.category("071", "").equals("设备与系统"), "ticket helper purpose");
        require(ToolCatalog.category("C01", "").equals("设备与系统"), "autoclicker demoted to device & system");
        require(ToolCatalog.category("A08", "").equals("影音工作台"), "video purpose");
        require(ToolCatalog.category("034", "").equals("文档与 PDF"), "OCR purpose");
        require(ToolCatalog.category("A04", "").equals("安全与隐私"), "privacy redaction in security category");
        require(ToolCatalog.category("D03", "").equals("安全与隐私"), "secret generator in security category");
        require(ToolCatalog.category("N02", "").equals("安全与隐私"), "private browser in security category");
        require(found.contains("D01") && ToolCatalog.category("D01", "").equals("设备与系统"), "camera rangefinder entry");
        require(found.contains("D04") && ToolCatalog.category("D04", "").equals("设备与系统"), "screen and input test entry");

        // Behavioral routing checks for 048, V01, and V02 (migrated from standalone VoiceSelfTest).
        require(!Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/voice/ai")), "AI voice package removed");
        require(!Files.exists(root.resolve("app/src/main/assets/voice-ai")), "AI voice assets removed");
        require(!json.contains("OpenVoice"), "catalog names no AI engine");
        require(AiVoiceToolsActivity.class.getSuperclass() == VoiceToolsActivity.class, "legacy voice route aliases VoiceToolsActivity");
        Set<String> voiceRouted = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            ToolRegistry.Entry entry = new ToolRegistry.Entry(array.getJSONObject(i));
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
        require(ToolCatalog.keywords("D04").contains("坏点") && ToolCatalog.keywords("D04").contains("gamepad"), "screen and input test searchable");
        require(found.contains("I02") && ToolCatalog.category("I02", "").equals("图片处理"), "picture text repair entry");
        require(ToolCatalog.keywords("I02").contains("去字"), "picture text repair searchable");
        require(ToolDescriptions.has("N05") && ToolDescriptions.has("U01"), "flagship tools N05 and U01 have explicit descriptions");
        String manifest = new String(Files.readAllBytes(root.resolve("app/src/main/AndroidManifest.xml")), java.nio.charset.StandardCharsets.UTF_8);
        require(manifest.contains("android:name=\".PatchEditorActivity\""), "picture text repair activity registered");
        require(manifest.contains("android:name=\".ScreenTestActivity\""), "screen test activity registered");
        require(ToolCatalog.keywords("V01").contains("文字转语音") && ToolCatalog.keywords("V01").contains("视频提取音频"), "merged AV search aliases");
        String main = new String(Files.readAllBytes(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java")), java.nio.charset.StandardCharsets.UTF_8);
        require(main.contains("ToolCatalog.canonicalId(id)") && main.contains("putStringSet(\"pinned\""), "pin migration/persistence");
        require(main.contains("out.putString(\"category\"") && main.contains("out.putString(\"query\""), "rotation restores search/category");
        require(main.contains("SCOPE_HOME = \"首页\"") && main.contains("SCOPE_CATEGORIES = \"分类\"")
                && main.contains("SCOPE_FILES = \"文件\"") && main.contains("SCOPE_SECURITY = \"安全\""), "4-tab workbench navigation");
        System.out.println("ToolCatalogTest PASS: " + found.size() + " tools, " + ToolCatalog.CATEGORIES.size() + " purpose groups, " + (found.size() - hidden) + " visible, " + hidden + " aliased across " + anchors.length + " workbenches");
    }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
