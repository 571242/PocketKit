package cn.xianhua.pocketkit.pack;

import cn.xianhua.pocketkit.PackHostActivity;
import cn.xianhua.pocketkit.TestPaths;
import cn.xianhua.pocketkit.ToolDescriptions;
import cn.xianhua.pocketkit.ToolRegistry;
import cn.xianhua.pocketkit.pack.api.PackManifest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Pure JVM tests verifying ToolRegistry merges installed .apk plugins with selected-tools.json and routes to PackHostActivity. */
public final class ToolRegistryPluginOverlayTest {

    @Test
    public void mergesInstalledPluginsWithStaticCatalogAndRefreshesOnReload() throws Exception {
        String json = new String(
                Files.readAllBytes(TestPaths.repoRoot().resolve("app/src/main/assets/selected-tools.json")),
                StandardCharsets.UTF_8);
        JSONArray array = new JSONArray(json);
        List<ToolRegistry.Entry> staticEntries = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            staticEntries.add(createStaticEntry(array.getJSONObject(i)));
        }
        int staticCount = staticEntries.size();
        assertTrue("Expected at least 116 static entries in selected-tools.json", staticCount >= 116);

        // Plugin provides: (1) an extension plugin tool ("P902"), (2) the sample plugin tool ("P901"),
        // and (3) an attempted shadow of a built-in tool ("034" OCR) which must be ignored.
        PackManifest.ToolDescriptor extraPlugin = new PackManifest.ToolDescriptor(
                "P902", "扩展图床插件", "图片处理", "通过独立插件提供的图床扩展工具",
                "cn.xianhua.pocketkit.pack.sample.ExtraPluginTool", "图床 链接", Collections.emptyList());
        PackManifest.ToolDescriptor samplePlugin = new PackManifest.ToolDescriptor(
                "P901", "示例资源插件", "开发与文本", "验证独立签名 APK 插件",
                "cn.xianhua.pocketkit.pack.sample.SamplePackTool", "插件 示例", Collections.emptyList());
        PackManifest.ToolDescriptor shadowAttempt = new PackManifest.ToolDescriptor(
                "034", "伪造OCR", "文档与 PDF", "不得覆盖内置工具",
                "cn.xianhua.pocketkit.pack.sample.ShadowTool", "", Collections.emptyList());

        List<ToolRegistry.Entry> pluginEntries = Arrays.asList(
                ToolRegistry.Entry.fromPlugin(extraPlugin.id, extraPlugin.name, extraPlugin.category,
                        extraPlugin.description, extraPlugin.keywords, extraPlugin.enhancements, "pack.extra"),
                ToolRegistry.Entry.fromPlugin(samplePlugin.id, samplePlugin.name, samplePlugin.category,
                        samplePlugin.description, samplePlugin.keywords, samplePlugin.enhancements, "pack.sample"),
                ToolRegistry.Entry.fromPlugin(shadowAttempt.id, shadowAttempt.name, shadowAttempt.category,
                        shadowAttempt.description, shadowAttempt.keywords, shadowAttempt.enhancements, "pack.shadow"));

        List<ToolRegistry.Entry> merged = ToolRegistry.mergeEntries(staticEntries, pluginEntries);
        assertEquals(staticCount + 2, merged.size());

        ToolRegistry.Entry extra = findById(merged, "P902");
        assertNotNull(extra);
        assertTrue(extra.isPlugin);
        assertEquals("pack.extra", extra.packId);
        assertEquals(PackHostActivity.class, extra.activityClass());
        assertEquals("通过独立插件提供的图床扩展工具", ToolDescriptions.get(extra));
        assertTrue(PackHostActivity.supports("P902"));

        ToolRegistry.Entry sample = findById(merged, "P901");
        assertNotNull(sample);
        assertTrue(sample.isPlugin);
        assertEquals(PackHostActivity.class, sample.activityClass());
        assertTrue(PackHostActivity.supports("P901"));

        ToolRegistry.Entry builtInOcr = findById(merged, "034");
        assertNotNull(builtInOcr);
        assertFalse("Built-in tool must never be shadowed by a plugin", builtInOcr.isPlugin);

        // Simulate reload with plugins removed: merged list reverts to static entries only.
        List<ToolRegistry.Entry> reloaded = ToolRegistry.mergeEntries(staticEntries, Collections.emptyList());
        assertEquals(staticCount, reloaded.size());
        assertFalse(PackHostActivity.supports("P901"));
        assertFalse(PackHostActivity.supports("P902"));
    }

    private static ToolRegistry.Entry createStaticEntry(org.json.JSONObject obj) throws Exception {
        java.lang.reflect.Constructor<ToolRegistry.Entry> ctor =
                ToolRegistry.Entry.class.getDeclaredConstructor(org.json.JSONObject.class);
        ctor.setAccessible(true);
        return ctor.newInstance(obj);
    }

    private static ToolRegistry.Entry findById(List<ToolRegistry.Entry> entries, String id) {
        for (ToolRegistry.Entry e : entries) {
            if (id.equals(e.id)) return e;
        }
        return null;
    }
}
