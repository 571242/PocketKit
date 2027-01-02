package cn.xianhua.pocketkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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
        List<ToolRegistry.Entry> entries = new ArrayList<>(array.length());
        int hidden = 0;
        int aliases = 0;
        int archived = 0;
        Set<String> searchIdsFalse = new HashSet<>();
        Set<String> searchIdsTrue = new HashSet<>();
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

            String canonical = ToolCatalog.canonicalId(id);
            require(!canonical.isEmpty(), "empty canonical id for: " + id);
            require(ToolCatalog.canonicalId(canonical).equals(canonical),
                    "multi-hop canonical alias detected: " + id + " -> " + canonical + " -> " + ToolCatalog.canonicalId(canonical));
            require(!ToolCatalog.isAlias(canonical), "canonical target must not itself be an alias: " + id + " -> " + canonical);

            if (ToolCatalog.isAlias(id)) {
                aliases++;
                require(activeCategory.equals(ToolCatalog.category(canonical, "")),
                        "cross-category alias detected: " + id + " (" + activeCategory + ") -> "
                                + canonical + " (" + ToolCatalog.category(canonical, "") + ")");
            }
            boolean isArchived = ToolCatalog.archived(id);
            if (isArchived) archived++;

            boolean inSearchDefault = ToolCatalog.visibleInSearch(id, false);
            boolean inSearchLabs = ToolCatalog.visibleInSearch(id, true);
            require(inSearchDefault == !isArchived,
                    "visibleInSearch(false) must expose non-archived canonical and sub-tool entries only: " + id);
            require(inSearchLabs, "visibleInSearch(true) must expose all canonical, sub-tool, and archived entries: " + id);
            if (inSearchDefault) {
                require(!isArchived, "archived tool must not appear in default search: " + id);
                require(searchIdsFalse.add(id), "duplicate id in default search: " + id);
            }
            require(searchIdsTrue.add(id), "duplicate id in labs search: " + id);

            ToolRegistry.Entry entry = new ToolRegistry.Entry(obj);
            entries.add(entry);
            require(entry.rawName.equals(rawName), "entry.rawName must preserve selected-tools.json name for " + id);
            if (!ToolCatalog.visible(id)) {
                hidden++;
                require(ToolCatalog.isAlias(id) || isArchived, "hidden tool must be an alias or archived in Labs: " + id);
                if (ToolCatalog.isAlias(id)) {
                    require(!isArchived, "archived tool must not also be an alias: " + id);
                    require(!canonical.equals(id), "hidden alias must redirect to canonical id: " + id);
                    require(!ToolCatalog.keywords(canonical).trim().isEmpty(),
                            "canonical target missing keywords for hidden alias " + id + " -> " + canonical);
                } else {
                    require(ToolDescriptions.has(id), "missing description in ToolDescriptions.COPY for archived tool: " + id);
                    String desc = ToolDescriptions.get(entry).trim();
                    require(!desc.isEmpty(), "empty description for archived tool: " + id);
                    require(!desc.equals(entry.name) && !desc.equals(rawName),
                            "description duplicates title for archived tool: " + id + " (" + desc + ")");
                    require(!ToolCatalog.keywords(id).trim().isEmpty(),
                            "missing search keywords in ToolCatalog.keywords() for archived tool: " + id);
                    require(entry.searchText.contains(rawName.toLowerCase(Locale.ROOT)),
                            "searchText must preserve raw selected-tools.json name for archived tool " + id + ": " + rawName);
                }
            } else {
                require(!ToolCatalog.isAlias(id), "visible tool must not be an alias: " + id);
                require(!isArchived, "visible tool must not be archived: " + id);
                require(ToolDescriptions.has(id), "missing description in ToolDescriptions.COPY for visible tool: " + id);
                String desc = ToolDescriptions.get(entry).trim();
                require(!desc.isEmpty(), "empty description for visible tool: " + id);
                require(!desc.equals(entry.name) && !desc.equals(rawName),
                        "description duplicates title for visible tool: " + id + " (" + desc + ")");
                require(!ToolCatalog.keywords(id).trim().isEmpty(),
                        "missing search keywords in ToolCatalog.keywords() for visible tool: " + id);
                require(entry.searchText.contains(rawName.toLowerCase(Locale.ROOT)),
                        "searchText must preserve raw selected-tools.json name for " + id + ": " + rawName);
            }
        }
        for (ToolRegistry.Entry entry : entries) {
            String canonical = ToolCatalog.canonicalId(entry.id);
            require(found.contains(canonical), "canonical target absent from selected-tools.json: " + entry.id + " -> " + canonical);
            if (ToolCatalog.isAlias(entry.id)) {
                require(ToolCatalog.visible(canonical), "alias canonical target must be visible: " + entry.id + " -> " + canonical);
            }
            require(ToolCatalog.visibleInSearch(canonical, true), "canonical target must remain reachable: " + entry.id + " -> " + canonical);
        }
        for (String describedId : ToolDescriptions.definedIds()) {
            require(found.contains(describedId), "orphaned id in ToolDescriptions.COPY absent from selected-tools.json: " + describedId);
        }
        for (String removedId : Arrays.asList("009", "093", "095", "097", "098", "099", "106", "110", "111", "112")) {
            require(!found.contains(removedId), "retired/removed tool id must not remain in selected-tools.json: " + removedId);
            require(!ToolDescriptions.has(removedId), "removed tool id must not remain in ToolDescriptions.COPY: " + removedId);
            require(!ToolCatalog.archived(removedId), "removed tool id must not appear in ToolCatalog.ARCHIVED: " + removedId);
        }
        for (String retiredTierA : Arrays.asList("095", "097", "106", "111")) {
            require(!DeviceToolsActivity.supports(retiredTierA), "retired Tier A tool must not be supported in DeviceToolsActivity: " + retiredTierA);
        }
        require(!Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/device/DailyNews.java")),
                "retired 095 DailyNews.java must be removed");
        require(!Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/device/QqChatTool.java")),
                "retired 111 QqChatTool.java must be removed");

        // Dedicated protection assertions for owner-kept tools 072, 010, 022, 113.
        for (String protectedId : Arrays.asList("072", "010", "022", "113")) {
            require(found.contains(protectedId), "protected tool missing from selected-tools.json: " + protectedId);
            require(ToolDescriptions.has(protectedId), "protected tool missing description in ToolDescriptions.COPY: " + protectedId);
            require(!ToolCatalog.archived(protectedId), "protected tool must never be archived into Labs: " + protectedId);
        }
        for (String standaloneProtected : Arrays.asList("010", "022", "113")) {
            require(ToolCatalog.visible(standaloneProtected), "protected tool must stay visible in main grid: " + standaloneProtected);
            require(ToolCatalog.visibleInSearch(standaloneProtected, false) && ToolCatalog.visibleInSearch(standaloneProtected, true),
                    "protected tool must stay searchable: " + standaloneProtected);
        }
        require(DeviceToolsActivity.supports("072"), "protected ruler tool 072 must remain supported");
        require(DeviceToolsActivity.supports("113"), "protected anime search tool 113 must remain supported");
        require(Files.isRegularFile(root.resolve("app/src/main/java/cn/xianhua/pocketkit/device/RulerTool.java")),
                "protected RulerTool.java must exist");
        require(Files.isRegularFile(root.resolve("app/src/main/java/cn/xianhua/pocketkit/media/ImageLinkTool.java")),
                "protected ImageLinkTool.java must exist");
        require(Files.isRegularFile(root.resolve("app/src/main/java/cn/xianhua/pocketkit/media/Uploader.java")),
                "protected Uploader.java must exist");
        require(Files.isRegularFile(root.resolve("app/src/main/java/cn/xianhua/pocketkit/media/ImageSearchTool.java")),
                "protected ImageSearchTool.java must exist");
        require(Files.isRegularFile(root.resolve("app/src/main/java/cn/xianhua/pocketkit/device/AnimeSearchTool.java")),
                "protected AnimeSearchTool.java must exist");

        // Tier B reversible Labs demotion checks.
        Set<String> expectedArchived = new HashSet<>(Arrays.asList(
                "096", "054", "056", "060", "061", "027", "024", "042",
                "044", "046", "059", "035", "014", "033", "026", "105"));
        require(ToolCatalog.ARCHIVED.equals(expectedArchived),
                "ToolCatalog.ARCHIVED must match approved Tier B list, got " + ToolCatalog.ARCHIVED);
        for (String archivedId : ToolCatalog.ARCHIVED) {
            require(found.contains(archivedId), "archived id absent from selected-tools.json: " + archivedId);
            require(!ToolCatalog.isAlias(archivedId), "archived id must not collide with alias: " + archivedId);
            require(!ToolCatalog.visible(archivedId), "archived id must be hidden from main grid: " + archivedId);
            require(!ToolCatalog.visibleInSearch(archivedId, false), "archived id must be hidden in default search: " + archivedId);
            require(ToolCatalog.visibleInSearch(archivedId, true), "archived id must appear in Labs-enabled search: " + archivedId);
        }
        require(found.size() == 123, "catalog did not load expected 123 tools, got " + found.size());
        require(aliases == 56, "expected 3 legacy aliases + 53 consolidated tools = 56 aliases, got " + aliases);
        require(archived == 16, "expected 16 Tier B archived tools in Labs, got " + archived);
        require(hidden == aliases + archived && hidden == 72,
                "expected 56 aliases + 16 archived = 72 hidden in main grid, got " + hidden);
        require(found.size() - hidden == 51, "expected 51 visible tools in main grid, got " + (found.size() - hidden));
        require(searchIdsFalse.size() == 107 && searchIdsTrue.size() == 123,
                "expected 107 default searchable (51 canonical + 56 sub-tools) and 123 Labs-enabled searchable tools, got "
                        + searchIdsFalse.size() + " / " + searchIdsTrue.size());
        require(ToolCatalog.canonicalId("072").equals("067"), "ruler tool 072 belongs to sensor workbench 067");
        require(ToolCatalog.visibleInSearch("010", false) && ToolCatalog.visibleInSearch("010", true),
                "restored visible tool 010 must be searchable");
        require(ToolCatalog.visibleInSearch("048", false) && ToolCatalog.visibleInSearch("072", false)
                && ToolCatalog.visibleInSearch("065", false) && ToolCatalog.visibleInSearch("034", false),
                "merged sub-tools must be directly searchable");
        require(ToolCatalog.visible("D03") && !ToolCatalog.isAlias("D03") && ToolCatalog.canonicalId("D03").equals("D03"),
                "D03 must be standalone and visible in 安全与隐私");
        require(ToolCatalog.visibleInSearch("D03", false) && ToolCatalog.visibleInSearch("D03", true),
                "D03 must be searchable");
        require(ToolCatalog.tabsFor("D03").isEmpty(), "D03 must not be bound to D02 workbench tabs");
        for (ToolCatalog.TabSpec tab : ToolCatalog.tabsFor("D02")) {
            require(!"D03".equals(tab.id), "D02 workbench must not include D03 tab");
        }
        require(ToolCatalog.tabsFor("D02").size() == 4, "D02 workbench must retain its 4 tabs (D02, 036, 039, 043)");
        require(ToolCatalog.visible("A04") && ToolCatalog.visible("D03") && ToolCatalog.visible("D06")
                        && ToolCatalog.visible("D07") && ToolCatalog.visible("N02"),
                "all 5 安全与隐私 tools (A04, D03, D06, D07, N02) must be visible");
        require(found.contains("D06") && ToolCatalog.category("D06", "").equals("安全与隐私"), "offline password vault entry");
        require(ToolCatalog.keywords("D06").contains("vault") && ToolCatalog.keywords("D06").contains("pkv1"), "offline password vault searchable");
        require(found.contains("D07") && ToolCatalog.category("D07", "").equals("安全与隐私"), "TOTP authenticator entry");
        require(ToolCatalog.visibleInSearch("D07", false) && ToolCatalog.visibleInSearch("D07", true), "TOTP authenticator must be searchable");
        require(ToolCatalog.keywords("D07").contains("totp") && ToolCatalog.keywords("D07").contains("authenticator")
                && ToolCatalog.keywords("D07").contains("动态口令"), "TOTP authenticator keywords");
        boolean totpMatchedInSearch = false;
        for (ToolRegistry.Entry entry : entries) {
            if ("D07".equals(entry.id)) {
                require("totp.TotpActivity".equals(entry.module), "D07 must route to totp.TotpActivity");
                require(entry.activityClass() == cn.xianhua.pocketkit.totp.TotpActivity.class,
                        "D07 activityClass must resolve to TotpActivity");
                require(entry.searchText.contains("totp") && entry.searchText.contains("authenticator"),
                        "D07 searchText must match totp and authenticator queries");
                totpMatchedInSearch = true;
            } else if ("V04".equals(entry.id)) {
                require("AvWorkbenchActivity".equals(entry.module), "V04 must route to AvWorkbenchActivity");
                require(entry.activityClass() == AvWorkbenchActivity.class,
                        "V04 activityClass must resolve to AvWorkbenchActivity");
            }
        }
        require(totpMatchedInSearch, "D07 TOTP entry must exist in selected-tools.json");
        require(ToolCatalog.canonicalId("V04").equals("V04") && ToolCatalog.visible("V04")
                        && ToolCatalog.tabKeyFor("V04").equals("V04"),
                "V04 AvWorkbenchActivity must be the visible canonical AV workbench anchor");
        require(ToolCatalog.name("V04", "").equals("影音工作台") && ToolCatalog.name("V01", "").equals("声音工作台"),
                "V04 must display as 影音工作台 and V01 as 声音工作台");
        for (String avId : Arrays.asList("048", "080", "A08", "V01", "V02", "V03", "V04")) {
            require(found.contains(avId), "AV tool must remain in selected-tools.json: " + avId);
            require(ToolCatalog.visibleInSearch(avId, false) && ToolCatalog.visibleInSearch(avId, true),
                    "AV tool must remain searchable: " + avId);
            require(ToolCatalog.canonicalId(avId).equals("V04"), "AV tool must canonicalize to V04: " + avId);
        }
        require(found.contains("D05") && ToolCatalog.category("D05", "").equals("开发与文本"), "AI chat and API tester entry");
        require(ToolCatalog.keywords("D05").contains("openai") && ToolCatalog.keywords("D05").contains("sse"), "AI chat and API tester searchable");
        String[][] legacyWorkbenchNames = {
                {"图片拼接", "013"},
                {"计时器", "064"},
                {"大文件清理", "076"},
                {"汉语字典", "094"},
                {"修改定位", "L01"},
                {"双窗口文件管理", "M01"},
                {"浏览器局域网互传", "N01"},
                {"屏幕与输入测试", "D04"}
        };
        for (String[] pair : legacyWorkbenchNames) {
            String query = pair[0].toLowerCase(Locale.ROOT);
            String expectedId = pair[1];
            boolean matched = false;
            for (ToolRegistry.Entry entry : entries) {
                if (ToolCatalog.visibleInSearch(entry.id, false) && entry.searchText.contains(query) && expectedId.equals(entry.id)) {
                    matched = true;
                    break;
                }
            }
            require(matched, "legacy raw name '" + pair[0] + "' must match canonical workbench " + expectedId + " in search");
        }
        require(ToolCatalog.canonicalId("048").equals("V04") && ToolCatalog.canonicalId("V02").equals("V04")
                && ToolCatalog.canonicalId("V01").equals("V04"), "legacy voice pins canonicalize to V04");
        require(ToolCatalog.canonicalId("V03").equals("V04") && ToolCatalog.canonicalId("080").equals("V04")
                && ToolCatalog.canonicalId("A08").equals("V04"), "AV workbench aliases canonicalize to V04");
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
        require(ToolCatalog.canonicalId("072").equals("067") && ToolCatalog.resolveLaunchToolId("072").equals("072"), "ruler workbench alias");
        require(ToolCatalog.resolveLaunchToolId("A02").equals("A02") && ToolCatalog.resolveLaunchToolId("074").equals("074")
                && ToolCatalog.resolveLaunchToolId("023").equals("011") && ToolCatalog.resolveLaunchToolId("015").equals("015"), "legacy deep-link resolution");
        require(ToolCatalog.tabKeyFor("048").equals("V01") && ToolCatalog.tabKeyFor("023").equals("011")
                && ToolCatalog.tabKeyFor("A02").equals("A02"), "workbench tab key resolution");
        String[] anchors = {"V04", "011", "013", "002", "A01", "A03", "N04", "N01", "M01", "F03",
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
        require(ToolCatalog.keywords("067").contains("尺子"), "merged ruler title searchable on 067");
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
        boolean watermarkRouted = false;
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
            if ("015".equals(entry.id)) {
                require("StampStudioActivity".equals(entry.module),
                        "expected 015 to route to StampStudioActivity, got " + entry.module);
                require(entry.activityClass() == StampStudioActivity.class,
                        "expected 015 activityClass to be StampStudioActivity");
                require(StampStudioActivity.supports(entry.id), "StampStudioActivity must support 015");
                watermarkRouted = true;
            }
        }
        require(voiceRouted.size() == 3, "expected 048, V01, and V02 in catalog, found " + voiceRouted);
        require(watermarkRouted, "expected 015 in catalog routed to StampStudioActivity");
        require(!LocalToolsActivity.supports("048"), "dead 048 TTS code must be removed from LocalToolsActivity");
        require(ToolCatalog.keywords("D04").contains("坏点") && ToolCatalog.keywords("D04").contains("gamepad"), "screen and input test searchable");
        require(found.contains("I02") && ToolCatalog.category("I02", "").equals("图片处理"), "picture text repair entry");
        require(ToolCatalog.keywords("I02").contains("去字"), "picture text repair searchable");
        require(ToolDescriptions.has("N05") && ToolDescriptions.has("U01"), "flagship tools N05 and U01 have explicit descriptions");
        String manifest = new String(Files.readAllBytes(root.resolve("app/src/main/AndroidManifest.xml")), java.nio.charset.StandardCharsets.UTF_8);
        require(manifest.contains("android:name=\".PatchEditorActivity\""), "picture text repair activity registered");
        require(manifest.contains("android:name=\".ScreenTestActivity\""), "screen test activity registered");
        require(manifest.contains("android:name=\".VaultActivity\""), "vault activity registered");
        require(ToolCatalog.keywords("V04").contains("文字转语音") && ToolCatalog.keywords("V04").contains("视频提取音频")
                && ToolCatalog.keywords("V04").contains("声音工作台"), "merged AV search aliases on V04");
        String main = new String(Files.readAllBytes(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java")), java.nio.charset.StandardCharsets.UTF_8);
        require(main.contains("ToolCatalog.canonicalId(id)") && main.contains("putStringSet(\"pinned\""), "pin migration/persistence");
        require(main.contains("ToolCatalog.canonicalId(holder.entry.id)") && main.contains("ToolCatalog.canonicalId(entry.id)"),
                "card pin handlers must canonicalize pinned IDs immediately");
        require(main.contains("out.putString(\"category\"") && main.contains("out.putString(\"query\""), "rotation restores search/category");
        require(main.contains("SCOPE_HOME = \"首页\"") && main.contains("SCOPE_CATEGORIES = \"分类\"")
                && main.contains("SCOPE_FILES = \"文件\"") && main.contains("SCOPE_SECURITY = \"安全\""), "4-tab workbench navigation");
        System.out.println("ToolCatalogTest PASS: " + found.size() + " tools, " + ToolCatalog.CATEGORIES.size() + " purpose groups, " + (found.size() - hidden) + " visible, " + hidden + " aliased across " + anchors.length + " workbenches");
    }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
