package cn.xianhua.pocketkit.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 代理分流规则的持久化、内置资产释放与云端安全下载中心。
 *
 * <p>采用三层兜底设计：
 * <ol>
 *   <li>云端已验签激活的 Mihomo Geo（{@code .srs}）二进制规则集；</li>
 *   <li>随 APK {@code assets/rules/} 释放到私有目录的内置核心包（{@code private}、{@code cn}、{@code geolocation-!cn}）；</li>
 *   <li>极端 I/O 异常时的纯内存 {@link ProxyRules#fallback()}（私网 CIDR + {@code .cn} 直连）。</li>
 * </ol>
 *
 * <p>保留旧版 {@link #download} / {@link #sameOriginRulesUrl} 接口，以确保桌面 {@code transport-selftest}
 * 与 {@code ProxyRulesSelfTest} 现有校验契约持续生效。
 */
public final class ProxyRulesStore {
    private static final String PREF = "pocketkit_proxy_rules";
    // 旧版 V1 JSON 规则键（用于迁移清理）
    private static final String KEY_SHA = "rules_sha256";
    private static final String KEY_UPDATED_AT = "rules_updated_at";
    private static final String KEY_ERROR = "rules_last_error";
    private static final String KEY_ENTRIES = "rules_entry_count";
    private static final String KEY_UPSTREAM = "rules_upstream_summary";

    // 新版 V2 Mihomo Geo (.srs) 规则集键
    private static final String KEY_V2_VERSION = "rules_v2_version";
    private static final String KEY_V2_FILES = "rules_v2_files";
    private static final String KEY_V2_UPDATED_AT = "rules_v2_updated_at";
    private static final String KEY_V2_ENTRIES = "rules_v2_entries";
    private static final String KEY_V2_SOURCE = "rules_v2_source";
    private static final String KEY_V2_PACKAGES = "rules_v2_packages";

    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    static final String RULES_PATH_PREFIX = "/rules/";
    static final String SRS_PATH_PREFIX = "/rules-srs/";

    private static final String BUILTIN_ASSET_DIR = "rules";
    private static final String BUILTIN_MANIFEST = "manifest.json";
    private static volatile ProxyRules BUILT_IN;
    private static volatile int BUILT_IN_ENTRIES = -1;
    private static volatile int BUILT_IN_PACKAGES = 5;

    /** 旧版 V1 候选结构（兼容既有测试）。 */
    public static final class Pending {
        public final String sha256;
        public final byte[] bytes;
        public final ProxyRules rules;

        Pending(String sha256, byte[] bytes, ProxyRules rules) {
            this.sha256 = sha256;
            this.bytes = bytes;
            this.rules = rules;
        }
    }

    /** 新版 V2 Mihomo Geo (.srs) 云端验证后待提交的规则包组。 */
    public static final class PendingSrsBundle {
        public final String version;
        public final String sourceCommit;
        public final String sourceSummary;
        public final Map<String, String> tagToSha256;
        public final Map<String, File> files;
        public final int totalEntries;
        public final long totalBytes;
        public final ProxyRules rules;

        PendingSrsBundle(String version, String sourceCommit, String sourceSummary,
                         Map<String, String> tagToSha256, Map<String, File> files,
                         int totalEntries, long totalBytes, ProxyRules rules) {
            this.version = version;
            this.sourceCommit = sourceCommit;
            this.sourceSummary = sourceSummary;
            this.tagToSha256 = Collections.unmodifiableMap(new LinkedHashMap<>(tagToSha256));
            this.files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
            this.totalEntries = totalEntries;
            this.totalBytes = totalBytes;
            this.rules = rules;
        }
    }

    private final Context context;

    public ProxyRulesStore(Context context) {
        this.context = context.getApplicationContext();
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private File rulesRootDir() {
        return new File(context.getFilesDir(), "rules");
    }

    private File srsStoreDir() {
        return new File(rulesRootDir(), "srs");
    }

    private File builtInStoreDir() {
        return new File(rulesRootDir(), "builtin");
    }

    private File srsArtifact(String sha256) {
        return new File(srsStoreDir(), sha256 + ".srs");
    }

    public File file() {
        String sha = getActiveSha256();
        return new File(rulesRootDir(), ProxyRules.isSha256Hex(sha) ? sha + ".json" : "rules.json");
    }

    public String getActiveSha256() {
        return prefs().getString(KEY_SHA, "");
    }

    public String getActiveV2Version() {
        return prefs().getString(KEY_V2_VERSION, "");
    }

    public boolean hasVerifiedRules(String sha) {
        if (!ProxyRules.isSha256Hex(sha)) return false;
        ProxyRules active = ProxyRules.verifyFile(file(), getActiveSha256());
        return active != null ? sha.equals(active.sha256) : sha.equals(builtIn().sha256);
    }

    /** 检查当前磁盘中激活的云端 V2 .srs 规则包是否与声明版本及各分包 SHA-256 完全匹配。 */
    public boolean hasVerifiedV2Rules(String v2Version, Map<String, String> expectedTagShas) {
        if (!ProxyRules.isSha256Hex(v2Version) || expectedTagShas == null || expectedTagShas.isEmpty()) {
            return false;
        }
        if (!v2Version.equals(getActiveV2Version())) return false;
        Map<String, String> activeMap = readV2TagMap();
        if (activeMap.size() < ProxyRules.CORE_TAGS.size()) return false;
        for (String tag : ProxyRules.CORE_TAGS) {
            String expected = expectedTagShas.get(tag);
            String actual = activeMap.get(tag);
            if (!ProxyRules.isSha256Hex(expected) || !expected.equals(actual)) return false;
            if (!ProxyRules.verifySrsFile(srsArtifact(actual), actual)) return false;
        }
        return true;
    }

    public long getUpdatedAt() {
        long v2 = prefs().getLong(KEY_V2_UPDATED_AT, 0);
        return v2 > 0 ? v2 : prefs().getLong(KEY_UPDATED_AT, 0);
    }

    public String getLastError() {
        return prefs().getString(KEY_ERROR, "");
    }

    public int getEntryCount() {
        int v2 = prefs().getInt(KEY_V2_ENTRIES, 0);
        return v2 > 0 ? v2 : prefs().getInt(KEY_ENTRIES, 0);
    }

    /**
     * 加载当前生效的分流规则（三层兜底：云端验签 V2 .srs -> 随包释放内置 .srs -> 内存终极兜底）。
     */
    public ProxyRules load() {
        ProxyRules cloudV2 = loadActiveV2();
        if (cloudV2 != null) return cloudV2;
        return builtIn();
    }

    /**
     * 清除云端 V2 指针与最近失败记录，立即恢复为随包内置 Mihomo Geo (.srs) 核心包。
     */
    public boolean resetToBuiltIn() {
        Map<String, String> previousMap = readV2TagMap();
        SharedPreferences state = prefs();
        boolean saved = state.edit()
                .remove(KEY_V2_VERSION)
                .remove(KEY_V2_FILES)
                .remove(KEY_V2_UPDATED_AT)
                .remove(KEY_V2_ENTRIES)
                .remove(KEY_V2_SOURCE)
                .remove(KEY_V2_PACKAGES)
                .remove(KEY_SHA)
                .remove(KEY_UPDATED_AT)
                .remove(KEY_ENTRIES)
                .putString(KEY_ERROR, "")
                .commit();
        if (saved) {
            pruneSrsArtifacts(Collections.emptyMap(), previousMap);
            cleanLegacyJsonArtifacts();
            synchronized (ProxyRulesStore.class) {
                BUILT_IN = null;
            }
            builtIn();
        }
        return saved;
    }

    private ProxyRules loadActiveV2() {
        String version = getActiveV2Version();
        if (!ProxyRules.isSha256Hex(version)) return null;
        Map<String, String> tagMap = readV2TagMap();
        if (tagMap.isEmpty()) return null;
        Map<String, File> files = new LinkedHashMap<>();
        for (String tag : ProxyRules.CORE_TAGS) {
            String sha = tagMap.get(tag);
            if (!ProxyRules.isSha256Hex(sha)) return null;
            File f = srsArtifact(sha);
            if (!ProxyRules.verifySrsFile(f, sha)) return null;
            files.put(tag, f);
        }
        int entries = prefs().getInt(KEY_V2_ENTRIES, -1);
        String source = prefs().getString(KEY_V2_SOURCE, "MetaCubeX/meta-rules-dat@sing");
        return ProxyRules.fromSrsFiles(files, version, false, source, entries);
    }

    private Map<String, String> readV2TagMap() {
        String raw = prefs().getString(KEY_V2_FILES, "");
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        try {
            JSONObject obj = new JSONObject(raw);
            Map<String, String> out = new LinkedHashMap<>();
            for (String tag : ProxyRules.CORE_TAGS) {
                String sha = obj.optString(tag, "").trim();
                if (ProxyRules.isSha256Hex(sha)) out.put(tag, sha);
            }
            return out;
        } catch (Exception ignored) {
            return Collections.emptyMap();
        }
    }

    private ProxyRules builtIn() {
        ProxyRules cached = BUILT_IN;
        if (cached != null && allFilesExist(cached)) return cached;
        synchronized (ProxyRulesStore.class) {
            if (BUILT_IN == null || !allFilesExist(BUILT_IN)) {
                BUILT_IN = readAndExtractBuiltIn();
            }
            return BUILT_IN;
        }
    }

    private static boolean allFilesExist(ProxyRules rules) {
        if (rules == null || !rules.hasBinaryRuleSets()) return false;
        for (String tag : ProxyRules.CORE_TAGS) {
            File f = rules.ruleSetFile(tag);
            if (f == null || !f.isFile() || f.length() < 4) return false;
        }
        return true;
    }

    /**
     * 从 APK {@code assets/rules/} 读取 {@code manifest.json}，在版本变更或本地损坏时原子释放
     * 五个核心 {@code .srs} 文件到 {@code files/rules/builtin/} 并清理旧版遗留 {@code .json}。
     */
    private ProxyRules readAndExtractBuiltIn() {
        try {
            byte[] assetManifestBytes = readAssetBytes(BUILTIN_ASSET_DIR + "/" + BUILTIN_MANIFEST);
            String manifestSha = ProxyRules.sha256Hex(assetManifestBytes);
            JSONObject manifest = new JSONObject(new String(assetManifestBytes, StandardCharsets.UTF_8));
            JSONArray filesArr = manifest.optJSONArray("files");
            if (filesArr == null || filesArr.length() < ProxyRules.CORE_TAGS.size()) {
                return ProxyRules.fallback();
            }

            int totalEntries = manifest.optInt("totalEntries", -1);
            String source = manifest.optString("source", "MetaCubeX/meta-rules-dat");
            String branch = manifest.optString("branch", "sing");
            String commit = manifest.optString("commit", "");
            String summary = source + "@" + branch
                    + (commit.length() >= 7 ? " (" + commit.substring(0, 7) + ")" : "");

            File dir = builtInStoreDir();
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return ProxyRules.fallback();
            }

            File localManifest = new File(dir, BUILTIN_MANIFEST);
            boolean manifestMatches = localManifest.isFile()
                    && manifestSha.equals(fileSha256(localManifest));

            Map<String, File> resultFiles = new LinkedHashMap<>();
            boolean needsExtract = !manifestMatches;
            if (!needsExtract) {
                for (int i = 0; i < filesArr.length(); i++) {
                    JSONObject item = filesArr.optJSONObject(i);
                    if (item == null) { needsExtract = true; break; }
                    String tag = item.optString("tag", "");
                    String fileName = item.optString("file", "");
                    long bytes = item.optLong("bytes", -1);
                    if (tag.isEmpty() || !isSafeAssetFileName(fileName) || bytes <= 4) {
                        needsExtract = true;
                        break;
                    }
                    File target = new File(dir, fileName);
                    if (!target.isFile() || target.length() != bytes) {
                        needsExtract = true;
                        break;
                    }
                    resultFiles.put(tag, target);
                }
                for (String coreTag : ProxyRules.CORE_TAGS) {
                    if (!resultFiles.containsKey(coreTag)) {
                        needsExtract = true;
                        break;
                    }
                }
            }

            if (needsExtract) {
                resultFiles.clear();
                for (int i = 0; i < filesArr.length(); i++) {
                    JSONObject item = filesArr.getJSONObject(i);
                    String tag = item.getString("tag");
                    String fileName = item.getString("file");
                    String expectedSha = item.getString("sha256");
                    long expectedBytes = item.getLong("bytes");
                    if (!isSafeAssetFileName(fileName) || !ProxyRules.isSha256Hex(expectedSha)) {
                        return ProxyRules.fallback();
                    }
                    byte[] srsBytes = readAssetBytes(BUILTIN_ASSET_DIR + "/" + fileName);
                    if (srsBytes.length != expectedBytes
                            || !expectedSha.equals(ProxyRules.sha256Hex(srsBytes))) {
                        return ProxyRules.fallback();
                    }
                    File target = new File(dir, fileName);
                    if (!ProxyRules.writeAtomic(target, srsBytes)) {
                        return ProxyRules.fallback();
                    }
                    resultFiles.put(tag, target);
                }
                for (String coreTag : ProxyRules.CORE_TAGS) {
                    if (!resultFiles.containsKey(coreTag)) return ProxyRules.fallback();
                }
                if (!ProxyRules.writeAtomic(localManifest, assetManifestBytes)) {
                    return ProxyRules.fallback();
                }
                cleanLegacyJsonArtifacts();
            }

            BUILT_IN_ENTRIES = totalEntries;
            BUILT_IN_PACKAGES = resultFiles.size();
            return ProxyRules.fromSrsFiles(resultFiles, manifestSha, true, summary, totalEntries);
        } catch (Exception error) {
            return ProxyRules.fallback();
        }
    }

    private static boolean isSafeAssetFileName(String name) {
        return name != null && name.matches("[A-Za-z0-9._!-]+\\.srs");
    }

    private byte[] readAssetBytes(String assetPath) throws IOException {
        try (InputStream in = context.getAssets().open(assetPath)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > ProxyRules.MAX_BYTES) {
                    throw new IOException("随包资产体积超过上限");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static String fileSha256(File file) {
        try {
            if (!file.isFile() || file.length() > ProxyRules.MAX_BYTES) return "";
            byte[] data = java.nio.file.Files.readAllBytes(file.toPath());
            return ProxyRules.sha256Hex(data);
        } catch (Exception ignored) {
            return "";
        }
    }

    /** 清理旧版本 0.9.4~0.14.0 遗留在 files/rules/ 根目录下的大 JSON 规则文件。 */
    private void cleanLegacyJsonArtifacts() {
        File[] files = rulesRootDir().listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.endsWith(".json") || name.endsWith(".json.tmp")) {
                f.delete();
            }
        }
    }

    // ---------------------------------------------------------------- URL 校验（V1 与 V2）

    /** 旧版 V1 JSON 规则同源 URL 校验（保留以供 ProxyRulesSelfTest 回归验证）。 */
    static String sameOriginRulesUrl(String hubUrl, String rulesUrl) throws IOException {
        return sameOriginTypedUrl(hubUrl, rulesUrl, "/rules/[0-9a-f]{64}\\.json");
    }

    /** 新版 V2 二进制 .srs 规则包同源 URL 校验（限制为 /rules-srs/<64hex>.srs）。 */
    static String sameOriginSrsUrl(String hubUrl, String srsUrl) throws IOException {
        return sameOriginTypedUrl(hubUrl, srsUrl, "/rules-srs/[0-9a-f]{64}\\.srs");
    }

    private static String sameOriginTypedUrl(String hubUrl, String targetUrl, String pathRegex) throws IOException {
        URL hub = parseUrl(hubUrl, "更新接口地址");
        URL target = parseUrl(targetUrl, "规则地址");
        if (!"https".equals(hub.getProtocol()) || !"https".equals(target.getProtocol())) {
            throw new IOException("规则地址必须使用 HTTPS");
        }
        if (hub.getUserInfo() != null || target.getUserInfo() != null) {
            throw new IOException("地址不能包含账户信息");
        }
        if (!sameOrigin(hub, target)) throw new IOException("规则地址必须与更新源同源");
        if (!target.getPath().matches(pathRegex)
                || target.getQuery() != null || target.getRef() != null) {
            throw new IOException("规则地址路径不合法");
        }
        return target.toString();
    }

    private static boolean sameOrigin(URL a, URL b) {
        return a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URL url) {
        return url.getPort() >= 0 ? url.getPort() : "https".equalsIgnoreCase(url.getProtocol()) ? 443 : 80;
    }

    private static URL parseUrl(String raw, String label) throws IOException {
        if (raw == null || raw.trim().isEmpty()) throw new IOException(label + "为空");
        try {
            return new URL(raw.trim());
        } catch (Exception error) {
            throw new IOException(label + "不是合法 URL");
        }
    }

    // ---------------------------------------------------------------- 下载与校验

    /** 旧版 V1 单文件下载与校验（保留供 transport-selftest.py 校验）。 */
    public Pending download(String hubUrl, String rulesUrl, String expectedSha, long declaredBytes,
                            int schemaVersion) throws IOException {
        if (!ProxyRules.isSha256Hex(expectedSha)) throw new IOException("规则版本号格式不正确");
        if (schemaVersion != ProxyRules.SCHEMA_VERSION) throw new IOException("不支持的规则版本");
        if (declaredBytes <= 0 || declaredBytes > ProxyRules.MAX_BYTES) throw new IOException("规则体积声明不合法");
        String start = sameOriginRulesUrl(hubUrl, rulesUrl);
        if (!new URL(start).getPath().equals(RULES_PATH_PREFIX + expectedSha + ".json")) {
            throw new IOException("规则文件名与版本不一致");
        }
        URL hub = parseUrl(hubUrl, "更新接口地址");

        byte[] data = fetchWithFallback(start, hub, "/rules/[0-9a-f]{64}\\.json");
        if (declaredBytes != data.length) {
            throw new IOException("规则体积与声明不一致");
        }
        String actual = ProxyRules.sha256Hex(data);
        if (!actual.equals(expectedSha)) throw new IOException("规则校验和不匹配");
        ProxyRules parsed = ProxyRules.parse(new String(data, StandardCharsets.UTF_8));
        if (parsed.isEmpty()) throw new IOException("规则内容为空");
        return new Pending(actual, data, parsed);
    }

    /**
     * 解析并校验服务端 V2 清单中的五个核心 {@code .srs} 分包，增量下载缺失/更新的文件，
     * 落盘到内容寻址存储并逐一完成结构解码与哈希验证后返回待提交的候选包。
     */
    public PendingSrsBundle downloadSrsBundle(String hubUrl, JSONObject payload) throws IOException {
        if (payload == null) throw new IOException("云端清单为空");
        if (payload.optInt("rulesV2SchemaVersion", 0) != ProxyRules.SCHEMA_VERSION_V2) {
            throw new IOException("不支持的 V2 规则版本");
        }
        String v2Version = payload.optString("rulesV2Version", "").trim();
        String v2Sha = payload.optString("rulesV2Sha256", "").trim();
        if (!ProxyRules.versionsAgree(v2Version, v2Sha)) {
            throw new IOException("V2 规则版本与校验和不一致");
        }
        String effectiveVersion = v2Sha.isEmpty() ? v2Version : v2Sha;
        JSONArray filesArr = payload.optJSONArray("rulesV2Files");
        if (filesArr == null || filesArr.length() < ProxyRules.CORE_TAGS.size() || filesArr.length() > 16) {
            throw new IOException("V2 规则文件清单不完整");
        }

        URL hub = parseUrl(hubUrl, "更新接口地址");
        Map<String, String> tagToSha = new LinkedHashMap<>();
        Map<String, File> stagedFiles = new LinkedHashMap<>();
        long sumBytes = 0;
        int sumEntries = 0;

        for (int i = 0; i < filesArr.length(); i++) {
            JSONObject item = filesArr.optJSONObject(i);
            if (item == null) throw new IOException("V2 规则项为空");
            String tag = item.optString("tag", "").trim();
            String sha = item.optString("sha256", "").trim();
            long declaredBytes = item.optLong("bytes", 0);
            String url = item.optString("url", "").trim();
            if (tag.isEmpty() || tagToSha.containsKey(tag)) {
                throw new IOException("V2 规则标签无效或重复");
            }
            if (!ProxyRules.isSha256Hex(sha)) {
                throw new IOException("V2 分包校验和格式不正确");
            }
            if (declaredBytes < 4 || declaredBytes > ProxyRules.MAX_BYTES) {
                throw new IOException("V2 分包体积声明不合法");
            }
            sumBytes += declaredBytes;
            if (sumBytes > ProxyRules.MAX_BYTES) {
                throw new IOException("V2 规则总体积超过上限");
            }
            String verifiedUrl = sameOriginSrsUrl(hubUrl, url);
            if (!new URL(verifiedUrl).getPath().equals(SRS_PATH_PREFIX + sha + ".srs")) {
                throw new IOException("V2 分包路径与校验和不一致");
            }

            File target = srsArtifact(sha);
            if (!ProxyRules.verifySrsFile(target, sha) || target.length() != declaredBytes) {
                byte[] data = fetchWithFallback(verifiedUrl, hub, "/rules-srs/[0-9a-f]{64}\\.srs");
                if (data.length != declaredBytes) {
                    throw new IOException("V2 分包体积与声明不一致");
                }
                if (!sha.equals(ProxyRules.sha256Hex(data))) {
                    throw new IOException("V2 分包 SHA-256 不匹配");
                }
                SrsRuleSet parsed = SrsRuleSet.parse(data);
                if (parsed.isEmpty()) {
                    throw new IOException("V2 分包内容为空: " + tag);
                }
                if (!ProxyRules.writeAtomic(target, data)) {
                    throw new IOException("V2 分包写入磁盘失败");
                }
                sumEntries += parsed.entryCount();
            } else {
                int declaredEntries = item.optInt("entries", -1);
                sumEntries += declaredEntries > 0 ? declaredEntries : SrsRuleSet.parseFile(target).entryCount();
            }

            tagToSha.put(tag, sha);
            stagedFiles.put(tag, target);
        }

        for (String coreTag : ProxyRules.CORE_TAGS) {
            if (!stagedFiles.containsKey(coreTag)) {
                throw new IOException("V2 规则缺少核心分包: " + coreTag);
            }
        }

        int finalEntries = payload.optInt("rulesV2TotalEntries", sumEntries);
        if (finalEntries <= 0) finalEntries = sumEntries;
        String source = payload.optString("rulesV2Source", "MetaCubeX/meta-rules-dat");
        String commit = payload.optString("rulesV2SourceCommit", "");
        String summary = source + "@sing"
                + (commit.length() >= 7 ? " (" + commit.substring(0, 7) + ")" : "");

        ProxyRules rules = ProxyRules.fromSrsFiles(stagedFiles, effectiveVersion, false, summary, finalEntries);
        return new PendingSrsBundle(effectiveVersion, commit, summary, tagToSha, stagedFiles,
                finalEntries, sumBytes, rules);
    }

    /** 获取云端更新清单（同样使用物理网卡优先 + 一次回退通道，避免受故障 TUN 阻断）。 */
    public JSONObject fetchManifest(String hubUrl) throws IOException {
        URL hub = parseUrl(hubUrl, "更新接口地址");
        if (!"https".equals(hub.getProtocol()) || hub.getUserInfo() != null) {
            throw new IOException("更新接口必须使用无凭据的 HTTPS 地址");
        }
        byte[] bytes = fetchWithFallback(hubUrl, hub, null);
        try {
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception malformed) {
            throw new IOException("云端清单不是合法 JSON");
        }
    }

    private byte[] fetchWithFallback(String start, URL hub, String pathRegex) throws IOException {
        try {
            return fetch(start, hub, pathRegex, true);
        } catch (java.net.SocketException | java.net.SocketTimeoutException | javax.net.ssl.SSLException transientFailure) {
            return fetch(start, hub, pathRegex, false);
        }
    }

    private HttpURLConnection openConnection(URL url, boolean physicalFirst) throws IOException {
        if (physicalFirst) {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            if (manager != null) {
                Network active = manager.getActiveNetwork();
                NetworkCapabilities caps = active == null ? null : manager.getNetworkCapabilities(active);
                if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return (HttpURLConnection) active.openConnection(url);
                }
                for (Network network : manager.getAllNetworks()) {
                    caps = manager.getNetworkCapabilities(network);
                    if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        return (HttpURLConnection) network.openConnection(url);
                    }
                }
            }
        }
        return (HttpURLConnection) url.openConnection();
    }

    private byte[] fetch(String start, URL hub, String pathRegex, boolean physicalFirst) throws IOException {
        String current = start;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = openConnection(new URL(current), physicalFirst);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) throw new IOException("跳转缺少目标");
                    URL next = new URL(new URL(current), location.trim());
                    if (!"https".equals(next.getProtocol()) || next.getUserInfo() != null
                            || !sameOrigin(hub, next)) {
                        throw new IOException("拒绝跨源跳转");
                    }
                    if (pathRegex != null) {
                        current = sameOriginTypedUrl(hub.toString(), next.toString(), pathRegex);
                    } else {
                        current = next.toString();
                    }
                    if (!new URL(start).getPath().equals(next.getPath())) throw new IOException("跳转规则版本不一致");
                    continue;
                }
                if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
                return readBounded(conn);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw new IOException("跳转次数超过 " + MAX_REDIRECTS);
    }

    private static byte[] readBounded(HttpURLConnection conn) throws IOException {
        InputStream in = conn.getInputStream();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > ProxyRules.MAX_BYTES) throw new IOException("规则体积超过上限");
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- 原子提交与清理

    /** 旧版 V1 提交入口（保留以兼容旧测试逻辑）。 */
    public boolean commit(Pending pending) {
        if (pending == null || !ProxyRules.isSha256Hex(pending.sha256)
                || !pending.sha256.equals(ProxyRules.sha256Hex(pending.bytes))) return false;
        File target = new File(rulesRootDir(), pending.sha256 + ".json");
        if (ProxyRules.verifyFile(target, pending.sha256) == null
                && !ProxyRules.writeAtomic(target, pending.bytes)) return false;
        ProxyRules verified = ProxyRules.verifyFile(target, pending.sha256);
        if (verified == null || verified.isEmpty()) return false;
        SharedPreferences state = prefs();
        String previousSha = getActiveSha256();
        long previousTime = state.getLong(KEY_UPDATED_AT, 0);
        int previousEntries = state.getInt(KEY_ENTRIES, 0);
        boolean saved = state.edit().putString(KEY_SHA, pending.sha256)
                .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
                .putInt(KEY_ENTRIES, verified.entryCount()).putString(KEY_ERROR, "").commit();
        if (!saved) {
            state.edit().putString(KEY_SHA, previousSha).putLong(KEY_UPDATED_AT, previousTime)
                    .putInt(KEY_ENTRIES, previousEntries).commit();
        } else {
            pruneArtifacts(pending.sha256, previousSha);
        }
        return saved;
    }

    /** 原子激活 V2 Mihomo Geo (.srs) 规则包组，并保留上一代 LKG .srs 文件防回退失败。 */
    public boolean commitSrsBundle(PendingSrsBundle pending) {
        if (pending == null || !ProxyRules.isSha256Hex(pending.version)
                || pending.tagToSha256.size() < ProxyRules.CORE_TAGS.size()) {
            return false;
        }
        for (String tag : ProxyRules.CORE_TAGS) {
            String sha = pending.tagToSha256.get(tag);
            File f = pending.files.get(tag);
            if (!ProxyRules.verifySrsFile(f, sha)) return false;
        }

        SharedPreferences state = prefs();
        String prevVersion = state.getString(KEY_V2_VERSION, "");
        String prevFilesJson = state.getString(KEY_V2_FILES, "");
        long prevTime = state.getLong(KEY_V2_UPDATED_AT, 0);
        int prevEntries = state.getInt(KEY_V2_ENTRIES, 0);
        String prevSource = state.getString(KEY_V2_SOURCE, "");
        int prevPackages = state.getInt(KEY_V2_PACKAGES, 0);
        Map<String, String> previousMap = readV2TagMap();

        String filesJson = new JSONObject(pending.tagToSha256).toString();
        boolean saved = state.edit()
                .putString(KEY_V2_VERSION, pending.version)
                .putString(KEY_V2_FILES, filesJson)
                .putLong(KEY_V2_UPDATED_AT, System.currentTimeMillis())
                .putInt(KEY_V2_ENTRIES, pending.totalEntries)
                .putString(KEY_V2_SOURCE, pending.sourceSummary)
                .putInt(KEY_V2_PACKAGES, pending.files.size())
                .remove(KEY_SHA)
                .remove(KEY_UPDATED_AT)
                .remove(KEY_ENTRIES)
                .putString(KEY_ERROR, "")
                .commit();
        if (!saved) {
            state.edit()
                    .putString(KEY_V2_VERSION, prevVersion)
                    .putString(KEY_V2_FILES, prevFilesJson)
                    .putLong(KEY_V2_UPDATED_AT, prevTime)
                    .putInt(KEY_V2_ENTRIES, prevEntries)
                    .putString(KEY_V2_SOURCE, prevSource)
                    .putInt(KEY_V2_PACKAGES, prevPackages)
                    .commit();
        } else {
            pruneSrsArtifacts(pending.tagToSha256, previousMap);
            cleanLegacyJsonArtifacts();
        }
        return saved;
    }

    private void pruneArtifacts(String active, String previous) {
        File[] files = rulesRootDir().listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith(".json")) continue;
            String sha = name.substring(0, name.length() - ".json".length());
            if (sha.equals(active) || sha.equals(previous)) continue;
            file.delete();
        }
    }

    private void pruneSrsArtifacts(Map<String, String> active, Map<String, String> previous) {
        Set<String> keep = new HashSet<>();
        if (active != null) keep.addAll(active.values());
        if (previous != null) keep.addAll(previous.values());
        File[] files = srsStoreDir().listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (!name.endsWith(".srs")) continue;
            String sha = name.substring(0, name.length() - ".srs".length());
            if (!keep.contains(sha)) {
                f.delete();
            }
        }
    }

    public void recordUpstreams(JSONObject payload) {
        String summary = upstreamSummary(payload);
        if (!summary.isEmpty()) prefs().edit().putString(KEY_UPSTREAM, summary).apply();
    }

    static String upstreamSummary(JSONObject payload) {
        JSONObject releases = payload.optJSONObject("upstreamReleases");
        if (releases == null) return "";
        StringBuilder summary = new StringBuilder();
        for (String[] watch : new String[][]{{"flclash", "FlClash"}, {"mihomo", "Mihomo"}, {"singbox", "sing-box"}}) {
            JSONObject release = releases.optJSONObject(watch[0]);
            String tag = release == null ? "" : release.optString("tag", "");
            if (!tag.matches("[A-Za-z0-9._+-]{1,64}")) continue;
            if (summary.length() > 0) summary.append(" · ");
            summary.append(watch[1]).append(' ').append(tag);
        }
        return summary.length() == 0 ? "" : "上游观察：" + summary + "（协议变更需升级 APK）";
    }

    public void recordFailure(String reason) {
        prefs().edit().putString(KEY_ERROR, reason == null ? "" : reason).apply();
    }

    private boolean isActiveCloudV2Ready() {
        String v2 = getActiveV2Version();
        if (!ProxyRules.isSha256Hex(v2)) return false;
        Map<String, String> tagMap = readV2TagMap();
        if (tagMap.size() < ProxyRules.CORE_TAGS.size()) return false;
        for (String tag : ProxyRules.CORE_TAGS) {
            String sha = tagMap.get(tag);
            if (!ProxyRules.isSha256Hex(sha) || !srsArtifact(sha).isFile()) return false;
        }
        return true;
    }

    private void ensureBuiltInSummaryCached() {
        if (BUILT_IN_ENTRIES >= 0) return;
        try {
            byte[] bytes = readAssetBytes(BUILTIN_ASSET_DIR + "/" + BUILTIN_MANIFEST);
            JSONObject manifest = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            int entries = manifest.optInt("totalEntries", -1);
            JSONArray arr = manifest.optJSONArray("files");
            if (arr != null && arr.length() > 0) BUILT_IN_PACKAGES = arr.length();
            if (entries > 0) BUILT_IN_ENTRIES = entries;
        } catch (Exception ignored) {
        }
    }

    /**
     * 主线程安全读取的状态摘要行（绝不打印 URL 或凭据，不在主线程做重文件解析）。
     */
    public String statusLine() {
        String error = getLastError();
        String upstream = prefs().getString(KEY_UPSTREAM, "");
        String suffix = (error.isEmpty() ? "" : " · 最近失败：" + error)
                + (upstream.isEmpty() ? "" : "\n" + upstream);

        if (isActiveCloudV2Ready()) {
            String v2 = getActiveV2Version();
            int pkgs = prefs().getInt(KEY_V2_PACKAGES, 5);
            int entries = prefs().getInt(KEY_V2_ENTRIES, 0);
            long updatedAt = prefs().getLong(KEY_V2_UPDATED_AT, 0);
            String updated = updatedAt > 0
                    ? new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(updatedAt))
                    : "";
            return "云端 Mihomo Geo (.srs) " + v2.substring(0, 8)
                    + " · " + pkgs + " 包"
                    + (entries > 0 ? " / " + entries + " 条" : "")
                    + (updated.isEmpty() ? "" : " · " + updated) + suffix;
        }

        ensureBuiltInSummaryCached();
        int entries = BUILT_IN_ENTRIES;
        int pkgs = BUILT_IN_PACKAGES;
        return "随包 Mihomo Geo (.srs)"
                + (entries > 0 ? " · " + pkgs + " 包 / " + entries + " 条" : "（核心兜底）")
                + suffix;
    }
}
