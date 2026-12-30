import cn.xianhua.pocketkit.browser.BrowserScript;
import cn.xianhua.pocketkit.browser.BrowserTask;
import org.json.JSONObject;

/** Standalone JVM checks for BrowserScript and BrowserTask models, matching, and UserScript parsing. */
public final class BrowserScriptTest {
    private static int checks;

    private static void check(String name, boolean cond) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + name);
    }

    public static void main(String[] args) throws Exception {
        BrowserScript s = new BrowserScript();
        s.name = "测试脚本";
        s.match = "*.example.com\nhttps://sub.test.org/app/*";
        s.runAt = BrowserScript.RUN_AT_INTERVAL;
        s.intervalSec = 10;
        s.code = "PK.log('ok');";

        check("exact host match", s.matches("https://example.com/path"));
        check("subdomain match", s.matches("https://a.b.example.com/hello"));
        check("url glob match", s.matches("https://sub.test.org/app/home"));
        check("non-matching host rejected", !s.matches("https://notexample.com/"));
        check("non-http scheme rejected", !s.matches("file:///sdcard/test.html"));
        check("javascript scheme rejected", !s.matches("javascript:alert(1)"));

        BrowserScript wild = new BrowserScript();
        wild.match = "*";
        check("wildcard matches https", wild.matches("https://any.site/page"));
        check("wildcard rejects about:blank", !wild.matches("about:blank"));

        JSONObject sJson = s.toJson();
        BrowserScript sRound = BrowserScript.fromJson(sJson);
        check("script JSON roundtrip name", s.name.equals(sRound.name));
        check("script JSON roundtrip match", s.match.equals(sRound.match));
        check("script JSON roundtrip runAt", BrowserScript.RUN_AT_INTERVAL.equals(sRound.runAt));
        check("script JSON roundtrip interval", sRound.intervalSec == 10);

        String userScript = "// ==UserScript==\n"
                + "// @name         自动签到\n"
                + "// @match        https://bbs.example.com/*\n"
                + "// @include      *.helper.org\n"
                + "// @run-at       document-start\n"
                + "// ==/UserScript==\n"
                + "console.log('hi');";
        BrowserScript.UserScriptMeta meta = BrowserScript.parseUserScriptMetadata(userScript);
        check("userscript @name parsed", "自动签到".equals(meta.name));
        check("userscript @match/@include parsed", meta.match.contains("https://bbs.example.com/*") && meta.match.contains("*.helper.org"));
        check("userscript @run-at parsed", BrowserScript.RUN_AT_START.equals(meta.runAt));

        String wrapped = BrowserScript.wrapExecutable("后台:测试", "t1", "await PK.sleep(10);", true);
        check("wrapped includes top-frame guard", wrapped.contains("window!==window.top"));
        check("wrapped exposes PK bridge", wrapped.contains("__pkBridge") && wrapped.contains("const PK="));

        check("templates non-empty", BrowserScript.templates().size() >= 6);
        java.util.List<BrowserScript> builtins = BrowserScript.builtinScripts();
        check("builtin presets count", builtins.size() == 6);
        boolean hasVideoHelper = false;
        boolean allDisabledByDefault = true;
        String videoHelperCode = "";
        for (BrowserScript b : builtins) {
            if (!b.builtin) throw new AssertionError("FAILED: builtin flag missing on " + b.id);
            if (b.enabled) allDisabledByDefault = false;
            if (BrowserScript.ID_BUILTIN_VIDEO.equals(b.id)
                    && b.code.contains("__PK_VIDEO_HELPER_V2__")
                    && b.code.contains("attachShadow")
                    && b.intervalSec == 3) {
                hasVideoHelper = true;
                videoHelperCode = b.code;
            }
        }
        check("builtin video helper optimized present", hasVideoHelper);
        check("video helper pill is semantic button", videoHelperCode.contains("<button type=\"button\" class=\"pill\""));
        check("video helper exposes aria-expanded", videoHelperCode.contains("aria-expanded"));
        check("video helper exposes aria-controls", videoHelperCode.contains("aria-controls=\"panel\""));
        check("video helper exposes aria-pressed", videoHelperCode.contains("aria-pressed"));
        check("video helper minus button has aria-label", videoHelperCode.contains("aria-label=\"减速 0.25x\""));
        check("video helper plus button has aria-label", videoHelperCode.contains("aria-label=\"加速 0.25x\""));
        check("video helper buttons meet min-height target size", videoHelperCode.contains("min-height:28px"));
        check("video helper defines focus-visible outline", videoHelperCode.contains(":focus-visible"));
        check("video helper status uses role=status", videoHelperCode.contains("role=\"status\""));
        check("builtins disabled by default", allDisabledByDefault);

        BrowserTask task = new BrowserTask();
        task.name = "挂机任务";
        task.url = "https://example.com/dashboard";
        task.mode = BrowserTask.MODE_RELOAD_LOOP;
        task.intervalSec = 1; // should clamp to MIN_INTERVAL_SEC (3)
        task.scriptId = s.id;
        BrowserTask tRound = BrowserTask.fromJson(task.toJson());
        check("task interval clamped", tRound.intervalSec == BrowserTask.MIN_INTERVAL_SEC);
        check("task mode preserved", BrowserTask.MODE_RELOAD_LOOP.equals(tRound.mode));
        check("task scriptId preserved", s.id.equals(tRound.scriptId));

        String fencedTaskUserScript = "```javascript\n"
                + "// ==UserScript==\n"
                + "// @name         自动抢券监控\n"
                + "// @interval     25\n"
                + "// @task-url     https://shop.example.com/deals\n"
                + "// @task-mode    reload_loop\n"
                + "// ==/UserScript==\n"
                + "PK.log('check');\n"
                + "```";
        BrowserScript.ImportResult rTask = BrowserScript.parseImport(fencedTaskUserScript, "", "");
        check("fenced userscript imported as task", rTask.task != null && rTask.script == null);
        check("imported task name", "自动抢券监控".equals(rTask.task.name));
        check("imported task url", "https://shop.example.com/deals".equals(rTask.task.url));
        check("imported task mode", BrowserTask.MODE_RELOAD_LOOP.equals(rTask.task.mode));
        check("imported task interval", rTask.task.intervalSec == 25);

        String fencedJsonTask = "```json\n"
                + "{\"type\":\"task\",\"name\":\"JSON任务\",\"url\":\"https://a.example.org/ping\",\"mode\":\"keep_alive\",\"intervalSec\":45,\"code\":\"PK.log(1);\"}\n"
                + "```";
        BrowserScript.ImportResult rJsonTask = BrowserScript.parseImport(fencedJsonTask, "", "");
        check("fenced json imported as task", rJsonTask.task != null && "JSON任务".equals(rJsonTask.task.name));
        check("fenced json task code", "PK.log(1);".equals(rJsonTask.task.inlineCode));
        check("fenced json task interval", rJsonTask.task.intervalSec == 45);

        String jsonScript = "{\"type\":\"script\",\"name\":\"纯净脚本\",\"match\":\"*.demo.cn\",\"runAt\":\"start\",\"code\":\"document.title='x';\"}";
        BrowserScript.ImportResult rScript = BrowserScript.parseImport(jsonScript, "", "");
        check("json imported as script", rScript.script != null && rScript.task == null);
        check("json script runAt", BrowserScript.RUN_AT_START.equals(rScript.script.runAt));
        check("json script match", "*.demo.cn".equals(rScript.script.match));

        boolean rejected = false;
        try { BrowserScript.parseImport("   ", "", ""); }
        catch (IllegalArgumentException expected) { rejected = true; }
        check("blank import rejected", rejected);

        System.out.println("PASS " + checks + " browser script & task checks");
    }
}
