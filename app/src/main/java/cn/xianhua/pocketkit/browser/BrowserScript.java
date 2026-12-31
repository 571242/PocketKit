package cn.xianhua.pocketkit.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Pure-Java userscript model, metadata parser, URL pattern matcher, and built-in script presets.
 * Kept Android-free so JVM selftests can verify matching, parsing, and presets directly.
 */
public final class BrowserScript {
    public static final String RUN_AT_START = "start";
    public static final String RUN_AT_END = "end";
    public static final String RUN_AT_INTERVAL = "interval";

    public static final String ID_BUILTIN_VIDEO = "builtin_video_helper";
    public static final String ID_BUILTIN_UNLOCK_COPY = "builtin_unlock_copy";
    public static final String ID_BUILTIN_KEEP_AWAKE = "builtin_keep_awake";
    public static final String ID_BUILTIN_AUTO_CLICK = "builtin_auto_click";
    public static final String ID_BUILTIN_PAGE_MONITOR = "builtin_page_monitor";
    public static final String ID_BUILTIN_DAILY_CHECKIN = "builtin_daily_checkin";

    public String id;
    public String name;
    public boolean enabled = true;
    public boolean builtin;
    public String match = "*";
    public String runAt = RUN_AT_END;
    public int intervalSec;
    public String code = "";
    public long updatedAt;

    public BrowserScript() {
        this.id = UUID.randomUUID().toString().replace("-", "");
        this.updatedAt = System.currentTimeMillis();
    }

    public static BrowserScript fromJson(JSONObject json) {
        BrowserScript s = new BrowserScript();
        String rawId = json.optString("id", "").trim();
        if (!rawId.isEmpty()) s.id = rawId;
        s.name = json.optString("name", "未命名脚本");
        s.enabled = json.optBoolean("enabled", true);
        s.builtin = json.optBoolean("builtin", s.id.startsWith("builtin_"));
        s.match = json.optString("match", "*");
        s.runAt = normalizeRunAt(json.optString("runAt", RUN_AT_END));
        s.intervalSec = Math.max(0, json.optInt("intervalSec", 0));
        s.code = json.optString("code", "");
        s.updatedAt = json.optLong("updatedAt", System.currentTimeMillis());
        return s;
    }

    public JSONObject toJson() {
        try {
            return new JSONObject()
                    .put("id", id)
                    .put("name", name == null ? "未命名脚本" : name)
                    .put("enabled", enabled)
                    .put("builtin", builtin)
                    .put("match", match == null || match.trim().isEmpty() ? "*" : match)
                    .put("runAt", normalizeRunAt(runAt))
                    .put("intervalSec", Math.max(0, intervalSec))
                    .put("code", code == null ? "" : code)
                    .put("updatedAt", updatedAt);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static String normalizeRunAt(String value) {
        if (value == null) return RUN_AT_END;
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (RUN_AT_START.equals(v) || "document-start".equals(v)) return RUN_AT_START;
        if (RUN_AT_INTERVAL.equals(v) || "interval".equals(v)) return RUN_AT_INTERVAL;
        return RUN_AT_END;
    }

    public String runAtLabel() {
        String r = normalizeRunAt(runAt);
        if (RUN_AT_START.equals(r)) return "页面开始";
        if (RUN_AT_INTERVAL.equals(r)) return "定时每 " + Math.max(3, intervalSec) + " 秒";
        return "页面完成";
    }

    public boolean matches(String url) {
        if (!BrowserUrls.allowed(url)) return false;
        return matchesPatternList(match, url);
    }

    public static boolean matchesPatternList(String rawPatterns, String url) {
        if (!BrowserUrls.allowed(url)) return false;
        if (rawPatterns == null || rawPatterns.trim().isEmpty()) return true;
        String[] parts = rawPatterns.split("[,\\n\\r;]+");
        boolean hadAny = false;
        for (String part : parts) {
            String pattern = part.trim();
            if (pattern.isEmpty()) continue;
            hadAny = true;
            if (matchesSingle(pattern, url)) return true;
        }
        return !hadAny;
    }

    static boolean matchesSingle(String pattern, String url) {
        if ("*".equals(pattern) || "*://*/*".equals(pattern) || "<all_urls>".equals(pattern)) return true;
        String normalizedUrl = url.toLowerCase(Locale.ROOT);
        String p = pattern.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty()) return false;
        // Pure host or *.host shorthand (e.g. "example.com" or "*.example.com")
        if (!p.contains("://") && !p.contains("/")) {
            String host = extractHost(url);
            if (host.isEmpty()) return false;
            if (p.startsWith("*.")) {
                String root = p.substring(2);
                return host.equals(root) || host.endsWith("." + root);
            }
            if (!p.contains("*")) {
                return host.equals(p) || host.endsWith("." + p);
            }
        }
        if (!p.contains("*") && (p.startsWith("http://") || p.startsWith("https://"))) {
            return normalizedUrl.startsWith(p);
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '*') regex.append(".*");
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        regex.append('$');
        return Pattern.compile(regex.toString()).matcher(normalizedUrl).matches();
    }

    private static String extractHost(String url) {
        try {
            String origin = BrowserUrls.origin(url);
            int scheme = origin.indexOf("://");
            String rest = scheme < 0 ? origin : origin.substring(scheme + 3);
            if (rest.startsWith("[")) {
                int end = rest.indexOf(']');
                return end > 0 ? rest.substring(0, end + 1).toLowerCase(Locale.ROOT) : "";
            }
            int colon = rest.lastIndexOf(':');
            return (colon > 0 ? rest.substring(0, colon) : rest).toLowerCase(Locale.ROOT);
        } catch (RuntimeException ex) {
            return "";
        }
    }

    public static final class UserScriptMeta {
        public String name = "";
        public String match = "";
        public String runAt = "";
        public int intervalSec;
        public String taskUrl = "";
        public String taskMode = "";
    }

    /** Extracts @name, @match/@include, @run-at, @interval, @task-url, @task-mode from ==UserScript== headers. */
    public static UserScriptMeta parseUserScriptMetadata(String code) {
        UserScriptMeta meta = new UserScriptMeta();
        if (code == null) return meta;
        int start = code.indexOf("==UserScript==");
        int end = code.indexOf("==/UserScript==");
        if (start < 0 || end <= start) return meta;
        String header = code.substring(start, end);
        List<String> matches = new ArrayList<>();
        Matcher lineMatcher = Pattern.compile("^\\s*//\\s*@([a-zA-Z0-9_-]+)\\s+(.+?)\\s*$", Pattern.MULTILINE).matcher(header);
        while (lineMatcher.find()) {
            String key = lineMatcher.group(1).toLowerCase(Locale.ROOT);
            String val = lineMatcher.group(2).trim();
            if ("name".equals(key) && meta.name.isEmpty()) meta.name = val;
            else if ("match".equals(key) || "include".equals(key)) matches.add(val);
            else if ("run-at".equals(key) && meta.runAt.isEmpty()) meta.runAt = normalizeRunAt(val);
            else if ("interval".equals(key) && meta.intervalSec == 0) {
                try { meta.intervalSec = Math.max(3, Integer.parseInt(val.replaceAll("[^0-9]", ""))); }
                catch (NumberFormatException ignored) { }
            }
            else if ("task-url".equals(key) && meta.taskUrl.isEmpty()) meta.taskUrl = val;
            else if ("task-mode".equals(key) && meta.taskMode.isEmpty()) meta.taskMode = BrowserTask.normalizeMode(val);
        }
        if (!matches.isEmpty()) meta.match = String.join("\n", matches);
        if (meta.intervalSec > 0 && meta.runAt.isEmpty()) meta.runAt = RUN_AT_INTERVAL;
        return meta;
    }

    public static final class ImportResult {
        public BrowserScript script;
        public BrowserTask task;
    }

    /** Strips an outer markdown code fence (```js / ```json / ```) if the user pasted an AI reply directly. */
    public static String stripMarkdownFence(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        Matcher fence = Pattern.compile("```[a-zA-Z0-9_-]*\\s*\\R([\\s\\S]*?)\\R```").matcher(trimmed);
        if (fence.find()) return fence.group(1).trim();
        return trimmed;
    }

    /**
     * Parses pasted text (JSON script/task object, UserScript with optional @task-url, or plain JS)
     * into an importable BrowserScript and/or BrowserTask.
     */
    public static ImportResult parseImport(String rawInput, String fallbackName, String fallbackUrl) {
        String body = stripMarkdownFence(rawInput);
        if (body.isEmpty()) throw new IllegalArgumentException("请先粘贴脚本或 JSON 内容");
        ImportResult result = new ImportResult();

        if (body.startsWith("{")) {
            try {
                JSONObject json = new JSONObject(body);
                String type = json.optString("type", "").trim().toLowerCase(Locale.ROOT);
                boolean looksLikeTask = "task".equals(type) || (!"script".equals(type) && json.has("url"));
                if (looksLikeTask) {
                    BrowserTask task = BrowserTask.fromJson(json);
                    if (task.url.isEmpty() && fallbackUrl != null && !fallbackUrl.isEmpty()) task.url = fallbackUrl;
                    task.url = BrowserUrls.network(task.url);
                    if (json.has("code") && task.inlineCode.trim().isEmpty()) {
                        task.inlineCode = json.optString("code", "");
                    }
                    if (task.name == null || task.name.trim().isEmpty() || "未命名任务".equals(task.name)) {
                        task.name = (fallbackName != null && !fallbackName.trim().isEmpty()) ? fallbackName.trim() : task.url;
                    }
                    result.task = task;
                    return result;
                }
                BrowserScript script = BrowserScript.fromJson(json);
                if (script.code.trim().isEmpty()) throw new IllegalArgumentException("JSON 中缺少 code 字段");
                result.script = script;
                return result;
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalArgumentException("JSON 格式无效：" + ex.getMessage());
            }
        }

        UserScriptMeta meta = parseUserScriptMetadata(body);
        if (!meta.taskUrl.isEmpty()) {
            BrowserTask task = new BrowserTask();
            task.url = BrowserUrls.network(meta.taskUrl);
            task.name = !meta.name.isEmpty() ? meta.name : (!fallbackName.isEmpty() ? fallbackName : task.url);
            task.mode = meta.taskMode.isEmpty() ? BrowserTask.MODE_KEEP_ALIVE : meta.taskMode;
            task.intervalSec = BrowserTask.clampInterval(meta.intervalSec > 0 ? meta.intervalSec : 15);
            task.inlineCode = body;
            result.task = task;
            return result;
        }

        BrowserScript script = new BrowserScript();
        script.name = !meta.name.isEmpty() ? meta.name : (fallbackName != null && !fallbackName.trim().isEmpty() ? fallbackName.trim() : "导入脚本");
        script.match = !meta.match.isEmpty() ? meta.match
                : (BrowserUrls.allowed(fallbackUrl) ? BrowserUrls.origin(fallbackUrl) + "/*" : "*");
        script.runAt = !meta.runAt.isEmpty() ? meta.runAt : RUN_AT_END;
        script.intervalSec = RUN_AT_INTERVAL.equals(script.runAt) ? Math.max(3, meta.intervalSec > 0 ? meta.intervalSec : 15) : 0;
        script.code = body;
        result.script = script;
        return result;
    }

    /** Wrap user JS with the PK helper bridge, top-frame safety, async support, and error capture. */
    public static String wrapExecutable(String sourceLabel, String taskId, String userCode, boolean topFrameOnly) {
        String safeCode = userCode == null ? "" : userCode;
        String frameGuard = topFrameOnly ? "if(window!==window.top)return;\n" : "";
        return "(async()=>{\n"
                + frameGuard
                + "const __src=" + JSONObject.quote(sourceLabel == null ? "脚本" : sourceLabel) + ";\n"
                + "const __tid=" + JSONObject.quote(taskId == null ? "" : taskId) + ";\n"
                + "const __b=window.__pkBridge;\n"
                + "const PK={\n"
                + "  url:()=>location.href,\n"
                + "  sleep:(ms)=>new Promise(r=>setTimeout(r,Math.max(0,Number(ms)||0))),\n"
                + "  log:(...a)=>{try{if(__b)__b.log(__src,a.map(x=>{try{return typeof x==='object'?JSON.stringify(x):String(x);}catch(e){return String(x);}}).join(' '));}catch(e){}},\n"
                + "  notify:(t,m)=>{try{if(__b)__b.notify(__src,String(t||'网页脚本提醒'),String(m||''));}catch(e){}},\n"
                + "  reload:()=>{try{if(__b&&__tid)__b.reload(__tid);else location.reload();}catch(e){location.reload();}},\n"
                + "  get:(k,d)=>{try{if(!__b)return d;const v=__b.getValue(String(k));return v===null?d:v;}catch(e){return d;}},\n"
                + "  set:(k,v)=>{try{if(__b)__b.setValue(String(k),v===undefined||v===null?'':String(v));}catch(e){}}\n"
                + "};\n"
                + "try{\n"
                + "  const __res=await (async()=>{\n"
                + safeCode + "\n"
                + "  })();\n"
                + "  if(__res!==undefined)PK.log('结果: '+(typeof __res==='object'?JSON.stringify(__res):String(__res)));\n"
                + "}catch(err){\n"
                + "  const msg=(err&&err.message)?err.message:String(err);\n"
                + "  try{if(__b)__b.error(__src,msg);}catch(e){}\n"
                + "}\n"
                + "})();";
    }

    /** Built-in general-purpose scripts seeded (disabled by default) into Script Browser. */
    public static List<BrowserScript> builtinScripts() {
        List<BrowserScript> list = new ArrayList<>();

        list.add(makeBuiltin(
                ID_BUILTIN_VIDEO,
                "通用视频助手（倍速 / 抖动保护 / 暂停续播）",
                "*",
                RUN_AT_INTERVAL,
                3,
                VIDEO_HELPER_SCRIPT));

        list.add(makeBuiltin(
                ID_BUILTIN_KEEP_AWAKE,
                "切后台防暂停与页面常亮保活",
                "*",
                RUN_AT_START,
                0,
                KEEP_AWAKE_SCRIPT));

        list.add(makeBuiltin(
                ID_BUILTIN_UNLOCK_COPY,
                "解除网页复制与右键选中限制",
                "*",
                RUN_AT_END,
                0,
                UNLOCK_COPY_SCRIPT));

        list.add(makeBuiltin(
                ID_BUILTIN_AUTO_CLICK,
                "通用自动跳过与续播点击助手",
                "*",
                RUN_AT_INTERVAL,
                5,
                AUTO_CLICK_SCRIPT));

        list.add(makeBuiltin(
                ID_BUILTIN_PAGE_MONITOR,
                "页面内容变化监控与推送提醒",
                "*",
                RUN_AT_INTERVAL,
                30,
                PAGE_MONITOR_SCRIPT));

        list.add(makeBuiltin(
                ID_BUILTIN_DAILY_CHECKIN,
                "每日自动签到打卡模板（防重复）",
                "*",
                RUN_AT_END,
                0,
                DAILY_CHECKIN_SCRIPT));

        return list;
    }

    /** Copies of built-in scripts usable as templates when creating custom scripts. */
    public static List<BrowserScript> templates() {
        List<BrowserScript> result = new ArrayList<>();
        for (BrowserScript preset : builtinScripts()) {
            BrowserScript copy = BrowserScript.fromJson(preset.toJson());
            copy.id = UUID.randomUUID().toString().replace("-", "");
            copy.builtin = false;
            copy.enabled = true;
            result.add(copy);
        }
        return result;
    }

    private static BrowserScript makeBuiltin(String id, String name, String match, String runAt, int intervalSec, String code) {
        BrowserScript s = new BrowserScript();
        s.id = id;
        s.name = name;
        s.enabled = false;
        s.builtin = true;
        s.match = match;
        s.runAt = runAt;
        s.intervalSec = intervalSec;
        s.code = code;
        return s;
    }

    // ---------------------------------------------------------------- built-in JS presets

    private static final String VIDEO_HELPER_SCRIPT =
            "// ==UserScript==\n"
            + "// @name         通用视频助手（倍速 / 抖动保护 / 暂停续播）\n"
            + "// @match        *\n"
            + "// @run-at       interval\n"
            + "// @interval     3\n"
            + "// ==/UserScript==\n"
            + "if (!document.body) {\n"
            + "  await PK.sleep(350);\n"
            + "  if (!document.body) return;\n"
            + "}\n"
            + "\n"
            + "const KEYS = {\n"
            + "  speedOn: 'pk_vh_speed_on',\n"
            + "  speedVal: 'pk_vh_speed_val',\n"
            + "  jitterOn: 'pk_vh_jitter_on',\n"
            + "  resumeOn: 'pk_vh_resume_on',\n"
            + "};\n"
            + "const clampSpeed = (v) => {\n"
            + "  const n = Number(v);\n"
            + "  if (!Number.isFinite(n)) return 1.5;\n"
            + "  return Math.min(16, Math.max(0.25, Math.round(n * 100) / 100));\n"
            + "};\n"
            + "const loadConfig = () => ({\n"
            + "  speedOn: PK.get(KEYS.speedOn, '1') === '1',\n"
            + "  speed: clampSpeed(PK.get(KEYS.speedVal, '1.5')),\n"
            + "  jitterOn: PK.get(KEYS.jitterOn, '1') === '1',\n"
            + "  resumeOn: PK.get(KEYS.resumeOn, '1') === '1',\n"
            + "});\n"
            + "const saveConfig = (cfg) => {\n"
            + "  PK.set(KEYS.speedOn, cfg.speedOn ? '1' : '0');\n"
            + "  PK.set(KEYS.speedVal, String(clampSpeed(cfg.speed)));\n"
            + "  PK.set(KEYS.jitterOn, cfg.jitterOn ? '1' : '0');\n"
            + "  PK.set(KEYS.resumeOn, cfg.resumeOn ? '1' : '0');\n"
            + "};\n"
            + "\n"
            + "const STATE_KEY = '__PK_VIDEO_HELPER_V2__';\n"
            + "const state = (window[STATE_KEY] = window[STATE_KEY] || {\n"
            + "  hookedShadow: false,\n"
            + "  hookedVisibility: false,\n"
            + "  shadowRoots: new Set(),\n"
            + "  lastDeepScanAt: 0,\n"
            + "  boundVideos: new WeakSet(),\n"
            + "  playedVideos: new WeakSet(),\n"
            + "  resumingVideos: new WeakSet(),\n"
            + "  lastTimeMap: new WeakMap(),\n"
            + "  stallTicks: new WeakMap(),\n"
            + "  effectiveRate: 1.5,\n"
            + "  jitterSign: 1,\n"
            + "  jitterCount: 0,\n"
            + "  resumeCount: 0,\n"
            + "  videoCount: 0,\n"
            + "  expanded: false,\n"
            + "  lastBlockedUrl: '',\n"
            + "  config: loadConfig(),\n"
            + "  updateUI: () => {},\n"
            + "});\n"
            + "state.config = loadConfig();\n"
            + "\n"
            + "// 一次性劫持 attachShadow，O(1) 捕获后续创建的开放 Shadow DOM\n"
            + "if (!state.hookedShadow && Element.prototype.attachShadow) {\n"
            + "  state.hookedShadow = true;\n"
            + "  const rawAttach = Element.prototype.attachShadow;\n"
            + "  Element.prototype.attachShadow = function (init) {\n"
            + "    const root = rawAttach.call(this, init);\n"
            + "    if (this.id !== 'pk-vh-host' && root) state.shadowRoots.add(root);\n"
            + "    return root;\n"
            + "  };\n"
            + "}\n"
            + "\n"
            + "// 一次性屏蔽切后台触发的自动暂停事件\n"
            + "if (!state.hookedVisibility) {\n"
            + "  state.hookedVisibility = true;\n"
            + "  const guardEvent = (ev) => {\n"
            + "    if (state.config.resumeOn || state.config.jitterOn) {\n"
            + "      ev.stopImmediatePropagation();\n"
            + "    }\n"
            + "  };\n"
            + "  document.addEventListener('visibilitychange', guardEvent, true);\n"
            + "  document.addEventListener('webkitvisibilitychange', guardEvent, true);\n"
            + "  window.addEventListener('blur', guardEvent, true);\n"
            + "}\n"
            + "\n"
            + "// 低开销收集 video：优先直接查 video/iframe + 已知 shadowRoot，避免每 3 秒全量扫 *\n"
            + "const collectFromRoot = (root, list, seen) => {\n"
            + "  if (!root || !root.querySelectorAll) return;\n"
            + "  try {\n"
            + "    for (const v of root.querySelectorAll('video')) {\n"
            + "      if (!seen.has(v)) { seen.add(v); list.push(v); }\n"
            + "    }\n"
            + "    for (const f of root.querySelectorAll('iframe')) {\n"
            + "      try { if (f.contentDocument) collectFromRoot(f.contentDocument, list, seen); } catch (_) {}\n"
            + "    }\n"
            + "  } catch (_) {}\n"
            + "};\n"
            + "\n"
            + "const discoverShadowRoots = (root) => {\n"
            + "  if (!root || !root.querySelectorAll) return;\n"
            + "  try {\n"
            + "    const nodes = root.querySelectorAll('*');\n"
            + "    const limit = Math.min(nodes.length, 2500);\n"
            + "    for (let i = 0; i < limit; i++) {\n"
            + "      const el = nodes[i];\n"
            + "      if (el.id === 'pk-vh-host') continue;\n"
            + "      if (el.shadowRoot && !state.shadowRoots.has(el.shadowRoot)) {\n"
            + "        state.shadowRoots.add(el.shadowRoot);\n"
            + "        discoverShadowRoots(el.shadowRoot);\n"
            + "      }\n"
            + "    }\n"
            + "  } catch (_) {}\n"
            + "};\n"
            + "\n"
            + "const collectVideos = () => {\n"
            + "  const list = [];\n"
            + "  const seen = new Set();\n"
            + "  collectFromRoot(document, list, seen);\n"
            + "  const now = Date.now();\n"
            + "  if (list.length === 0 && now - state.lastDeepScanAt > 15000) {\n"
            + "    state.lastDeepScanAt = now;\n"
            + "    discoverShadowRoots(document);\n"
            + "  }\n"
            + "  for (const sr of Array.from(state.shadowRoots)) {\n"
            + "    if (!sr.host || !sr.host.isConnected) { state.shadowRoots.delete(sr); continue; }\n"
            + "    collectFromRoot(sr, list, seen);\n"
            + "  }\n"
            + "  return list;\n"
            + "};\n"
            + "\n"
            + "const computeTargetRate = (advanceJitter) => {\n"
            + "  if (!state.config.speedOn) return 1.0;\n"
            + "  let target = clampSpeed(state.config.speed);\n"
            + "  if (state.config.jitterOn && target > 1.0) {\n"
            + "    if (advanceJitter) {\n"
            + "      state.jitterSign = -state.jitterSign;\n"
            + "      state.jitterCount += 1;\n"
            + "    }\n"
            + "    target = clampSpeed(target + state.jitterSign * 0.02);\n"
            + "  }\n"
            + "  return target;\n"
            + "};\n"
            + "\n"
            + "const applySpeed = (video, target) => {\n"
            + "  if (!video) return;\n"
            + "  const rate = target === undefined ? state.effectiveRate : target;\n"
            + "  try {\n"
            + "    if ('preservesPitch' in video) video.preservesPitch = true;\n"
            + "    if ('webkitPreservesPitch' in video) video.webkitPreservesPitch = true;\n"
            + "    if (Math.abs((video.playbackRate || 1) - rate) > 0.005) {\n"
            + "      video.playbackRate = rate;\n"
            + "    }\n"
            + "  } catch (_) {}\n"
            + "};\n"
            + "\n"
            + "const resumeVideo = async (video, trigger) => {\n"
            + "  if (!state.config.resumeOn || !video) return false;\n"
            + "  if (!video.paused || video.ended || video.seeking || video.readyState < 2) return false;\n"
            + "  if (state.resumingVideos.has(video)) return false;\n"
            + "  state.resumingVideos.add(video);\n"
            + "  try {\n"
            + "    await video.play();\n"
            + "    state.resumeCount += 1;\n"
            + "    applySpeed(video);\n"
            + "    PK.log(`自动续播成功（${trigger}，累计 ${state.resumeCount} 次）`);\n"
            + "    state.updateUI();\n"
            + "    return true;\n"
            + "  } catch (err) {\n"
            + "    if (err && err.name === 'NotAllowedError' && !video.muted) {\n"
            + "      try {\n"
            + "        video.muted = true;\n"
            + "        await video.play();\n"
            + "        state.resumeCount += 1;\n"
            + "        applySpeed(video);\n"
            + "        PK.log(`有声自动播受限，已静音续播（累计 ${state.resumeCount} 次）`);\n"
            + "        state.updateUI();\n"
            + "        return true;\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "    const curUrl = PK.url();\n"
            + "    PK.log(`自动续播失败: ${err ? err.name || err.message : '未知错误'}`);\n"
            + "    if (state.lastBlockedUrl !== curUrl) {\n"
            + "      state.lastBlockedUrl = curUrl;\n"
            + "      PK.notify('视频自动续播受限', '请先手动点击播放一次以完成授权');\n"
            + "    }\n"
            + "    return false;\n"
            + "  } finally {\n"
            + "    state.resumingVideos.delete(video);\n"
            + "  }\n"
            + "};\n"
            + "\n"
            + "const bindVideo = (video) => {\n"
            + "  if (!video || state.boundVideos.has(video)) return;\n"
            + "  state.boundVideos.add(video);\n"
            + "  if (!video.paused || video.currentTime > 0) state.playedVideos.add(video);\n"
            + "  video.addEventListener('play', () => { state.playedVideos.add(video); applySpeed(video); });\n"
            + "  video.addEventListener('playing', () => { state.playedVideos.add(video); applySpeed(video); });\n"
            + "  video.addEventListener('loadedmetadata', () => applySpeed(video));\n"
            + "  video.addEventListener('ratechange', () => {\n"
            + "    if (!state.config.speedOn) return;\n"
            + "    if (Math.abs((video.playbackRate || 1) - state.effectiveRate) > 0.005) {\n"
            + "      applySpeed(video, state.effectiveRate);\n"
            + "    }\n"
            + "  });\n"
            + "  video.addEventListener('pause', async () => {\n"
            + "    if (!state.config.resumeOn || video.ended) return;\n"
            + "    await PK.sleep(600);\n"
            + "    if (!state.config.resumeOn || !video.paused || video.ended || video.seeking) return;\n"
            + "    if (state.playedVideos.has(video)) await resumeVideo(video, '暂停事件');\n"
            + "  });\n"
            + "};\n"
            + "\n"
            + "// 极简可拖拽 Shadow DOM 悬浮控制球（仅在检测到视频且页面可见时渲染）\n"
            + "const ensureUI = () => {\n"
            + "  if (window.innerWidth <= 0) return;\n"
            + "  let host = document.getElementById('pk-vh-host');\n"
            + "  if (!host) {\n"
            + "    host = document.createElement('div');\n"
            + "    host.id = 'pk-vh-host';\n"
            + "    host.style.cssText = 'position:fixed;right:10px;top:42%;z-index:2147483647;font-family:system-ui,-apple-system,sans-serif;touch-action:none;';\n"
            + "    const shadow = host.attachShadow({ mode: 'open' });\n"
            + "    shadow.innerHTML = `\n"
            + "      <style>\n"
            + "        .pill{background:rgba(20,30,48,.88);color:#fff;border:1px solid rgba(155,188,255,.45);border-radius:999px;padding:6px 11px;font-size:12px;font-weight:600;box-shadow:0 4px 12px rgba(0,0,0,.28);user-select:none;cursor:pointer;display:inline-flex;align-items:center;gap:4px}\n"
            + "        .panel{background:rgba(18,27,42,.95);color:#eef4ff;border:1px solid rgba(155,188,255,.35);border-radius:14px;padding:10px;width:214px;box-shadow:0 8px 24px rgba(0,0,0,.4);font-size:12px}\n"
            + "        .row{display:flex;align-items:center;justify-content:space-between;gap:6px;margin-bottom:7px}\n"
            + "        .title{font-weight:700;font-size:13px;color:#9bbcff}\n"
            + "        .btn{background:#243652;color:#eef4ff;border:1px solid #3c547a;border-radius:8px;padding:4px 7px;min-width:28px;min-height:28px;font-size:11px;cursor:pointer}\n"
            + "        .btn.on{background:#2264dc;border-color:#5b94ff;color:#fff}\n"
            + "        .pill:focus-visible,.btn:focus-visible{outline:2px solid #9bbcff;outline-offset:2px}\n"
            + "        .grid{display:flex;flex-wrap:wrap;gap:4px;margin-bottom:8px}\n"
            + "        .stat{color:#9fb2cf;font-size:11px;line-height:1.4}\n"
            + "      </style>\n"
            + "      <aside aria-label=\"视频助手\">\n"
            + "        <button type=\"button\" class=\"pill\" id=\"pill\" aria-expanded=\"false\" aria-controls=\"panel\">1.5x</button>\n"
            + "        <div class=\"panel\" id=\"panel\" style=\"display:none\">\n"
            + "          <div class=\"row\"><span class=\"title\">视频助手</span><button type=\"button\" class=\"btn\" id=\"close\">收起</button></div>\n"
            + "          <div class=\"grid\" id=\"presets\">\n"
            + "            <button type=\"button\" class=\"btn\" data-s=\"1\">1x</button>\n"
            + "            <button type=\"button\" class=\"btn\" data-s=\"1.25\">1.25x</button>\n"
            + "            <button type=\"button\" class=\"btn\" data-s=\"1.5\">1.5x</button>\n"
            + "            <button type=\"button\" class=\"btn\" data-s=\"2\">2x</button>\n"
            + "            <button type=\"button\" class=\"btn\" data-s=\"3\">3x</button>\n"
            + "            <button type=\"button\" class=\"btn\" id=\"minus\" aria-label=\"减速 0.25x\">-</button>\n"
            + "            <button type=\"button\" class=\"btn\" id=\"plus\" aria-label=\"加速 0.25x\">+</button>\n"
            + "          </div>\n"
            + "          <div class=\"row\">\n"
            + "            <button type=\"button\" class=\"btn\" id=\"tSpeed\">倍速</button>\n"
            + "            <button type=\"button\" class=\"btn\" id=\"tJitter\">抖动</button>\n"
            + "            <button type=\"button\" class=\"btn\" id=\"tResume\">续播</button>\n"
            + "          </div>\n"
            + "          <div class=\"stat\" id=\"stat\" role=\"status\" aria-live=\"polite\" aria-atomic=\"true\"></div>\n"
            + "        </div>\n"
            + "      </aside>\n"
            + "    `;\n"
            + "    const pill = shadow.getElementById('pill');\n"
            + "    const panel = shadow.getElementById('panel');\n"
            + "    const closeBtn = shadow.getElementById('close');\n"
            + "    const presetBtns = shadow.querySelectorAll('#presets [data-s]');\n"
            + "    const stat = shadow.getElementById('stat');\n"
            + "    const tSpeed = shadow.getElementById('tSpeed');\n"
            + "    const tJitter = shadow.getElementById('tJitter');\n"
            + "    const tResume = shadow.getElementById('tResume');\n"
            + "    let dragY = 0, moved = false;\n"
            + "    pill.addEventListener('touchstart', (e) => { dragY = e.touches[0].clientY; moved = false; }, { passive: true });\n"
            + "    pill.addEventListener('touchmove', (e) => {\n"
            + "      const y = e.touches[0].clientY;\n"
            + "      if (Math.abs(y - dragY) > 6) moved = true;\n"
            + "      host.style.top = Math.max(48, Math.min(window.innerHeight - 64, y - 16)) + 'px';\n"
            + "    }, { passive: true });\n"
            + "    pill.addEventListener('click', () => {\n"
            + "      if (moved) { moved = false; return; }\n"
            + "      state.expanded = true;\n"
            + "      state.updateUI();\n"
            + "      closeBtn.focus();\n"
            + "    });\n"
            + "    const collapsePanel = () => {\n"
            + "      state.expanded = false;\n"
            + "      state.updateUI();\n"
            + "      pill.focus();\n"
            + "    };\n"
            + "    closeBtn.addEventListener('click', collapsePanel);\n"
            + "    panel.addEventListener('keydown', (e) => {\n"
            + "      if (e.key === 'Escape') {\n"
            + "        e.preventDefault();\n"
            + "        e.stopPropagation();\n"
            + "        collapsePanel();\n"
            + "      }\n"
            + "    });\n"
            + "    const applyNow = () => {\n"
            + "      saveConfig(state.config);\n"
            + "      state.effectiveRate = computeTargetRate(false);\n"
            + "      for (const v of collectVideos()) applySpeed(v, state.effectiveRate);\n"
            + "      state.updateUI();\n"
            + "    };\n"
            + "    shadow.getElementById('presets').addEventListener('click', (e) => {\n"
            + "      const s = e.target && e.target.getAttribute && e.target.getAttribute('data-s');\n"
            + "      if (!s) return;\n"
            + "      state.config.speed = clampSpeed(s);\n"
            + "      state.config.speedOn = true;\n"
            + "      applyNow();\n"
            + "    });\n"
            + "    shadow.getElementById('minus').addEventListener('click', () => { state.config.speed = clampSpeed(state.config.speed - 0.25); state.config.speedOn = true; applyNow(); });\n"
            + "    shadow.getElementById('plus').addEventListener('click', () => { state.config.speed = clampSpeed(state.config.speed + 0.25); state.config.speedOn = true; applyNow(); });\n"
            + "    tSpeed.addEventListener('click', () => { state.config.speedOn = !state.config.speedOn; applyNow(); });\n"
            + "    tJitter.addEventListener('click', () => { state.config.jitterOn = !state.config.jitterOn; applyNow(); });\n"
            + "    tResume.addEventListener('click', () => { state.config.resumeOn = !state.config.resumeOn; applyNow(); });\n"
            + "    state.updateUI = () => {\n"
            + "      const visible = state.videoCount > 0;\n"
            + "      host.style.display = visible ? 'block' : 'none';\n"
            + "      pill.style.display = state.expanded ? 'none' : 'inline-flex';\n"
            + "      panel.style.display = state.expanded ? 'block' : 'none';\n"
            + "      pill.setAttribute('aria-expanded', String(state.expanded));\n"
            + "      pill.textContent = (state.config.speedOn ? state.config.speed + 'x' : '1x') + (state.config.resumeOn ? ' ▶' : '');\n"
            + "      for (const b of presetBtns) {\n"
            + "        const active = !!(state.config.speedOn && Math.abs(state.config.speed - parseFloat(b.getAttribute('data-s'))) < 0.005);\n"
            + "        b.className = 'btn' + (active ? ' on' : '');\n"
            + "        b.setAttribute('aria-pressed', String(active));\n"
            + "      }\n"
            + "      tSpeed.className = 'btn' + (state.config.speedOn ? ' on' : '');\n"
            + "      tSpeed.setAttribute('aria-pressed', String(!!state.config.speedOn));\n"
            + "      tJitter.className = 'btn' + (state.config.jitterOn ? ' on' : '');\n"
            + "      tJitter.setAttribute('aria-pressed', String(!!state.config.jitterOn));\n"
            + "      tResume.className = 'btn' + (state.config.resumeOn ? ' on' : '');\n"
            + "      tResume.setAttribute('aria-pressed', String(!!state.config.resumeOn));\n"
            + "      const nextStat = `视频 ${state.videoCount} · 实际 ${state.effectiveRate}x · 续播 ${state.resumeCount} · 抖动 ${state.jitterCount}`;\n"
            + "      if (stat.textContent !== nextStat) stat.textContent = nextStat;\n"
            + "    };\n"
            + "    document.body.appendChild(host);\n"
            + "  }\n"
            + "};\n"
            + "\n"
            + "const videos = collectVideos();\n"
            + "state.videoCount = videos.length;\n"
            + "const anyPlaying = videos.some((v) => !v.paused && !v.ended);\n"
            + "state.effectiveRate = computeTargetRate(anyPlaying);\n"
            + "\n"
            + "for (const v of videos) {\n"
            + "  bindVideo(v);\n"
            + "  applySpeed(v, state.effectiveRate);\n"
            + "  if (state.config.resumeOn) {\n"
            + "    if (v.paused && !v.ended && !v.seeking && v.readyState >= 2 && (state.playedVideos.has(v) || videos.length === 1)) {\n"
            + "      await resumeVideo(v, '定时巡检');\n"
            + "    } else if (!v.paused && !v.ended && v.readyState >= 2) {\n"
            + "      const prev = state.lastTimeMap.get(v);\n"
            + "      if (prev !== undefined && Math.abs(v.currentTime - prev) < 0.05) {\n"
            + "        const ticks = (state.stallTicks.get(v) || 0) + 1;\n"
            + "        state.stallTicks.set(v, ticks);\n"
            + "        if (ticks >= 3) {\n"
            + "          state.stallTicks.set(v, 0);\n"
            + "          try { await v.play(); } catch (_) {}\n"
            + "        }\n"
            + "      } else {\n"
            + "        state.stallTicks.set(v, 0);\n"
            + "      }\n"
            + "      state.lastTimeMap.set(v, v.currentTime);\n"
            + "    }\n"
            + "  }\n"
            + "}\n"
            + "if (videos.length > 0) {\n"
            + "  ensureUI();\n"
            + "  state.updateUI();\n"
            + "} else {\n"
            + "  state.updateUI();\n"
            + "}";

    private static final String KEEP_AWAKE_SCRIPT =
            "// ==UserScript==\n"
            + "// @name         切后台防暂停与页面常亮保活\n"
            + "// @match        *\n"
            + "// @run-at       document-start\n"
            + "// ==/UserScript==\n"
            + "if (window.__PK_KEEP_AWAKE__) return;\n"
            + "window.__PK_KEEP_AWAKE__ = true;\n"
            + "\n"
            + "const defineRO = (obj, prop, val) => {\n"
            + "  try {\n"
            + "    Object.defineProperty(obj, prop, { configurable: true, get: () => val });\n"
            + "  } catch (_) {}\n"
            + "};\n"
            + "defineRO(document, 'hidden', false);\n"
            + "defineRO(document, 'webkitHidden', false);\n"
            + "defineRO(document, 'visibilityState', 'visible');\n"
            + "defineRO(document, 'webkitVisibilityState', 'visible');\n"
            + "try { document.hasFocus = () => true; } catch (_) {}\n"
            + "\n"
            + "const swallow = (e) => { e.stopImmediatePropagation(); };\n"
            + "for (const ev of ['visibilitychange', 'webkitvisibilitychange', 'pagehide', 'freeze']) {\n"
            + "  document.addEventListener(ev, swallow, true);\n"
            + "  window.addEventListener(ev, swallow, true);\n"
            + "}\n"
            + "window.addEventListener('blur', swallow, true);\n"
            + "PK.log('已注入切后台防暂停保活钩子');";

    private static final String UNLOCK_COPY_SCRIPT =
            "// ==UserScript==\n"
            + "// @name         解除网页复制与右键选中限制\n"
            + "// @match        *\n"
            + "// @run-at       document-end\n"
            + "// ==/UserScript==\n"
            + "if (window.__PK_UNLOCK_COPY__) return;\n"
            + "window.__PK_UNLOCK_COPY__ = true;\n"
            + "\n"
            + "const style = document.createElement('style');\n"
            + "style.id = 'pk-unlock-copy-style';\n"
            + "style.textContent = '*,*::before,*::after{-webkit-user-select:text!important;user-select:text!important;-webkit-touch-callout:default!important;}';\n"
            + "(document.head || document.documentElement).appendChild(style);\n"
            + "\n"
            + "const allow = (e) => { e.stopImmediatePropagation(); };\n"
            + "for (const ev of ['copy', 'cut', 'selectstart', 'contextmenu', 'dragstart']) {\n"
            + "  window.addEventListener(ev, allow, true);\n"
            + "  document.addEventListener(ev, allow, true);\n"
            + "}\n"
            + "for (const target of [document, document.body]) {\n"
            + "  if (!target) continue;\n"
            + "  target.oncopy = null;\n"
            + "  target.oncut = null;\n"
            + "  target.onselectstart = null;\n"
            + "  target.oncontextmenu = null;\n"
            + "}\n"
            + "PK.log('已解除当前页面复制与选中限制');";

    private static final String AUTO_CLICK_SCRIPT =
            "// ==UserScript==\n"
            + "// @name         通用自动跳过与续播点击助手\n"
            + "// @match        *\n"
            + "// @run-at       interval\n"
            + "// @interval     5\n"
            + "// ==/UserScript==\n"
            + "if (!document.body) return;\n"
            + "// 可按需增删关键词，或在 PK.set('pk_ac_selector', '你的CSS选择器') 中自定义目标\n"
            + "const KEYWORDS = ['继续播放', '继续观看', '下一集', '下一节', '跳过广告', '我知道了'];\n"
            + "const customSelector = PK.get('pk_ac_selector', '').trim();\n"
            + "const cooldown = (window.__PK_AC_CD__ = window.__PK_AC_CD__ || new WeakMap());\n"
            + "const now = Date.now();\n"
            + "\n"
            + "const isVisible = (el) => {\n"
            + "  if (!el || el.disabled) return false;\n"
            + "  const rect = el.getBoundingClientRect();\n"
            + "  if (rect.width < 12 || rect.height < 12) return false;\n"
            + "  const cs = getComputedStyle(el);\n"
            + "  return cs.display !== 'none' && cs.visibility !== 'hidden' && Number(cs.opacity) > 0.05;\n"
            + "};\n"
            + "\n"
            + "const tryClick = (el, reason) => {\n"
            + "  if (!isVisible(el)) return false;\n"
            + "  const last = cooldown.get(el) || 0;\n"
            + "  if (now - last < 15000) return false;\n"
            + "  cooldown.set(el, now);\n"
            + "  el.click();\n"
            + "  PK.log(`已自动点击（${reason}）: ${(el.innerText || el.textContent || '').trim().slice(0, 24)}`);\n"
            + "  return true;\n"
            + "};\n"
            + "\n"
            + "if (customSelector) {\n"
            + "  const el = document.querySelector(customSelector);\n"
            + "  if (tryClick(el, '自定义选择器')) return;\n"
            + "}\n"
            + "const candidates = document.querySelectorAll('button, a, [role=\"button\"], .btn, .button');\n"
            + "for (const el of candidates) {\n"
            + "  const txt = (el.innerText || el.textContent || '').trim();\n"
            + "  if (!txt || txt.length > 16) continue;\n"
            + "  const hit = KEYWORDS.find((k) => txt === k || txt.includes(k));\n"
            + "  if (hit && tryClick(el, hit)) break;\n"
            + "}";

    private static final String PAGE_MONITOR_SCRIPT =
            "// ==UserScript==\n"
            + "// @name         页面内容变化监控与推送提醒\n"
            + "// @match        *\n"
            + "// @run-at       interval\n"
            + "// @interval     30\n"
            + "// ==/UserScript==\n"
            + "const hostKey = 'pk_watch_sel_' + location.hostname;\n"
            + "const selector = PK.get(hostKey, '').trim() || 'main, article, [role=\"main\"], body';\n"
            + "const node = document.querySelector(selector);\n"
            + "if (!node) {\n"
            + "  PK.log('未找到监控区域: ' + selector);\n"
            + "  return;\n"
            + "}\n"
            + "const text = (node.innerText || '').replace(/\\s+/g, ' ').trim().slice(0, 180);\n"
            + "if (!text) return;\n"
            + "const snapKey = 'pk_watch_snap_' + location.hostname + location.pathname.slice(0, 48);\n"
            + "const prev = PK.get(snapKey, '');\n"
            + "if (prev && prev !== text) {\n"
            + "  PK.notify('页面内容已更新', (document.title || location.hostname) + '\\n' + text.slice(0, 90));\n"
            + "  PK.log('检测到变化: ' + text.slice(0, 80));\n"
            + "} else {\n"
            + "  PK.log('无变化: ' + (document.title || location.hostname));\n"
            + "}\n"
            + "PK.set(snapKey, text);";

    private static final String DAILY_CHECKIN_SCRIPT =
            "// ==UserScript==\n"
            + "// @name         每日自动签到打卡模板（防重复）\n"
            + "// @match        *\n"
            + "// @run-at       document-end\n"
            + "// ==/UserScript==\n"
            + "const today = new Date().toISOString().slice(0, 10);\n"
            + "const doneKey = 'pk_checkin_date_' + location.hostname;\n"
            + "if (PK.get(doneKey, '') === today) {\n"
            + "  PK.log('今日已签到，跳过: ' + location.hostname);\n"
            + "  return;\n"
            + "}\n"
            + "const SELECTORS = ['button.checkin', '.sign-btn', '[data-action=\"checkin\"]'];\n"
            + "const LABELS = ['立即签到', '每日签到', '签到领', '签到', '打卡'];\n"
            + "let btn = null;\n"
            + "for (let attempt = 0; attempt < 6 && !btn; attempt++) {\n"
            + "  for (const sel of SELECTORS) {\n"
            + "    const el = document.querySelector(sel);\n"
            + "    if (el && !el.disabled) { btn = el; break; }\n"
            + "  }\n"
            + "  if (!btn) {\n"
            + "    for (const el of document.querySelectorAll('button, a, [role=\"button\"]')) {\n"
            + "      const txt = (el.innerText || '').trim();\n"
            + "      if (txt.length > 0 && txt.length <= 10 && !txt.includes('已签') && LABELS.some((k) => txt.includes(k))) {\n"
            + "        btn = el;\n"
            + "        break;\n"
            + "      }\n"
            + "    }\n"
            + "  }\n"
            + "  if (!btn) await PK.sleep(800);\n"
            + "}\n"
            + "if (btn) {\n"
            + "  btn.click();\n"
            + "  PK.set(doneKey, today);\n"
            + "  PK.notify('自动签到已触发', `${document.title || location.hostname} (${today})`);\n"
            + "} else {\n"
            + "  PK.log('未发现可点击的签到按钮');\n"
            + "}";
}
