package cn.xianhua.pocketkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

/** Pure JVM assertions for catalog coverage and old voice-shortcut compatibility. */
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
        Matcher ids = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        Set<String> found = new HashSet<>(); int hidden = 0;
        while (ids.find()) {
            String id = ids.group(1);
            require(found.add(id), "duplicate id: " + id);
            require(ToolCatalog.CATEGORIES.contains(ToolCatalog.category(id, "UNMAPPED")), "unmapped tool: " + id);
            if (!ToolCatalog.visible(id)) hidden++;
        }
        require(found.size() > 80, "catalog did not load");
        require(hidden == 3, "only merged voice and watermark aliases should be hidden");
        require(ToolCatalog.canonicalId("048").equals("V01") && ToolCatalog.canonicalId("V02").equals("V01"), "legacy voice pins");
        require(ToolCatalog.canonicalId("015").equals("I03"), "legacy watermark pin redirects to unified stamp studio");
        require(ToolCatalog.keywords("I03").contains("水印") && ToolCatalog.keywords("I03").contains("加密"), "unified stamp/watermark/PDF security searchable");
        require(ToolCatalog.canonicalId("034").equals("034"), "normal pin preserved");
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
        require(ToolCatalog.keywords("D04").contains("坏点") && ToolCatalog.keywords("D04").contains("gamepad"), "screen and input test searchable");
        require(found.contains("I02") && ToolCatalog.category("I02", "").equals("图片处理"), "picture text repair entry");
        require(ToolCatalog.keywords("I02").contains("去字"), "picture text repair searchable");
        String manifest = new String(Files.readAllBytes(root.resolve("app/src/main/AndroidManifest.xml")), java.nio.charset.StandardCharsets.UTF_8);
        require(manifest.contains("android:name=\".PatchEditorActivity\""), "picture text repair activity registered");
        require(manifest.contains("android:name=\".ScreenTestActivity\""), "screen test activity registered");
        require(ToolCatalog.keywords("V01").contains("文字转语音"), "merged voice search alias");
        String main = new String(Files.readAllBytes(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java")), java.nio.charset.StandardCharsets.UTF_8);
        require(main.contains("ToolCatalog.canonicalId(id)") && main.contains("putStringSet(\"pinned\""), "pin migration/persistence");
        require(main.contains("out.putString(\"category\"") && main.contains("out.putString(\"query\""), "rotation restores search/category");
        require(main.contains("SCOPE_HOME = \"首页\"") && main.contains("SCOPE_CATEGORIES = \"分类\"")
                && main.contains("SCOPE_FILES = \"文件\"") && main.contains("SCOPE_SECURITY = \"安全\""), "4-tab workbench navigation");
        System.out.println("ToolCatalogTest PASS: " + found.size() + " tools, " + ToolCatalog.CATEGORIES.size() + " purpose groups, 3 hidden aliases");
    }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
