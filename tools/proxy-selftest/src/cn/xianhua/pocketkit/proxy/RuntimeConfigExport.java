package cn.xianhua.pocketkit.proxy;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/**
 * 导出各种分流模式与规则集组合（包括真实随包 .srs 二进制包与测速池配置），
 * 供外部 schema-check.py 与原生 sing-box check 执行完整语法与路径校验。
 */
public final class RuntimeConfigExport {
    public static void main(String[] args) throws Exception {
        Path output = Paths.get(args[0]);
        Path repoRoot = Paths.get(args[1]);
        Files.createDirectories(output);
        String outbound = new JSONObject()
                .put("type", "trojan").put("server", "t.example.com").put("server_port", 443)
                .put("password", "fixture-only")
                .put("tls", new JSONObject().put("enabled", true).put("server_name", "t.example.com"))
                .toString();

        Path rulesDir = repoRoot.resolve("app/src/main/assets/rules");
        Map<String, File> srsFiles = new LinkedHashMap<>();
        for (String tag : ProxyRules.CORE_TAGS) {
            srsFiles.put(tag, rulesDir.resolve(tag + ".srs").toAbsolutePath().toFile());
        }
        ProxyRules builtInSrs = ProxyRules.fromSrsFiles(
                srsFiles, "a".repeat(64), true, "MetaCubeX/meta-rules-dat@sing");
        ProxyRules fallback = ProxyRules.fallback();

        Map<String, String> pool = Collections.singletonMap("cand_0", outbound);

        write(output, "rule-srs.json", ProxyConfig.buildRuntimeConfig(outbound, "Rule", "s", builtInSrs));
        write(output, "rule-srs-pool.json", ProxyConfig.buildRuntimeConfigWithPool(outbound, pool, "Rule", "s", builtInSrs, 19091));
        write(output, "rule-fallback.json", ProxyConfig.buildRuntimeConfig(outbound, "Rule", "s", fallback));
        write(output, "rule-legacy.json", ProxyConfig.buildRuntimeConfig(outbound, "Rule", "s"));
        write(output, "global-srs.json", ProxyConfig.buildRuntimeConfig(outbound, "Global", "s", builtInSrs));
        write(output, "direct-srs.json", ProxyConfig.buildRuntimeConfig(null, "Direct", null, builtInSrs));
        System.out.println("Exported 6 runtime configs (incl. .srs rule_set & pool) for schema validation");
    }

    private static void write(Path output, String name, String config) throws Exception {
        Files.write(output.resolve(name), config.getBytes(StandardCharsets.UTF_8));
    }
}
