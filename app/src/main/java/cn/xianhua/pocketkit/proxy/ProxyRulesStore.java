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
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final String KEY_V2_COMMIT = "rules_v2_commit";

    // 本地 DNS 过滤与防追踪（可选扩展，默认关闭，不影响核心分流规则包）
    private static final String KEY_DNS_FILTER_ENABLED = "dns_filter_enabled";
    private static final String KEY_DNS_FILTER_WHITELIST = "dns_filter_whitelist";
    private static final String KEY_DNS_ADS_SHA = "dns_filter_ads_sha";
    private static final String KEY_DNS_ADS_ENTRIES = "dns_filter_ads_entries";
    private static final String KEY_DNS_ADS_UPDATED_AT = "dns_filter_ads_updated_at";
    private static final String KEY_DNS_ADS_BYTES = "dns_filter_ads_bytes";
    private static final SrsSpec ADS_SRS_SPEC =
            new SrsSpec(ProxyRules.TAG_GEOSITE_ADS, "geo/geosite/category-ads-all.srs", 500);
    private static final int MAX_ADS_SRS_BYTES = 4 * 1024 * 1024;

    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    static final String RULES_PATH_PREFIX = "/rules/";
    static final String SRS_PATH_PREFIX = "/rules-srs/";

    private static final String BUILTIN_ASSET_DIR = "rules";
    private static final String BUILTIN_MANIFEST = "manifest.json";
    private static final java.util.regex.Pattern GIT_SING_REF_PATTERN =
            java.util.regex.Pattern.compile("([0-9a-f]{40})\\s+refs/heads/sing");

    private static final class SrsSpec {
        final String tag;
        final String relPath;
        final int minEntries;

        SrsSpec(String tag, String relPath, int minEntries) {
            this.tag = tag;
            this.relPath = relPath;
            this.minEntries = minEntries;
        }
    }

    private static final SrsSpec[] META_SRS_SPECS = {
            new SrsSpec(ProxyRules.TAG_GEOSITE_PRIVATE, "geo/geosite/private.srs", 10),
            new SrsSpec(ProxyRules.TAG_GEOSITE_CN, "geo/geosite/cn.srs", 10_000),
            new SrsSpec(ProxyRules.TAG_GEOSITE_GEOLOCATION_NOT_CN, "geo/geosite/geolocation-!cn.srs", 5_000),
            new SrsSpec(ProxyRules.TAG_GEOIP_PRIVATE, "geo/geoip/private.srs", 5),
            new SrsSpec(ProxyRules.TAG_GEOIP_CN, "geo/geoip/cn.srs", 500),
    };
    private static final int DIRECT_FETCH_POOL_SIZE = Math.min(5, Math.max(3, META_SRS_SPECS.length));

    private static final class ValidatedSrsPayload {
        final byte[] data;
        final String sha256;
        final int entryCount;

        ValidatedSrsPayload(byte[] data, String sha256, int entryCount) {
            this.data = data;
            this.sha256 = sha256;
            this.entryCount = entryCount;
        }
    }

    private static final class IndexedSrsPayload {
        final int index;
        final ValidatedSrsPayload payload;

        IndexedSrsPayload(int index, ValidatedSrsPayload payload) {
            this.index = index;
            this.payload = payload;
        }
    }

    private static final class NonRetriableIOException extends IOException {
        NonRetriableIOException(String message) {
            super(message);
        }
    }
    private static volatile ProxyRules BUILT_IN;
    private static volatile int BUILT_IN_ENTRIES = -1;
    private static volatile int BUILT_IN_PACKAGES = 5;
    private static final class CachedVerification {
        final String sig;
        final boolean valid;

        CachedVerification(String sig, boolean valid) {
            this.sig = sig;
            this.valid = valid;
        }
    }

    /** 串行化 .srs 文件晋升、SharedPreferences 落盘提交、回滚与清理的进程内互斥锁（不可在持锁期间执行网络 I/O 或内核校验）。 */
    private static final Object STORE_LOCK = new Object();

    /** 缓存进程内已通过或未通过 SHA-256 + 结构校验的 .srs 文件指纹（path -> sig/valid），避免重复重解析。 */
    private static final ConcurrentHashMap<String, CachedVerification> VERIFIED_SRS_CACHE =
            new ConcurrentHashMap<>();

    /**
     * 纯 Java 候选规则校验回调（由调用方注入 {@code PocketVpnService.candidateAccepted}），
     * 保持 {@link ProxyRulesStore} 不引入 Android UI 或 {@code libbox} 依赖。
     */
    @FunctionalInterface
    public interface CandidateValidator {
        boolean accept(ProxyRules rules, ProxyRules.DnsFilterOptions dnsFilter);
    }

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
        final File stagingDir;

        PendingSrsBundle(String version, String sourceCommit, String sourceSummary,
                         Map<String, String> tagToSha256, Map<String, File> files,
                         int totalEntries, long totalBytes, ProxyRules rules, File stagingDir) {
            this.version = version;
            this.sourceCommit = sourceCommit;
            this.sourceSummary = sourceSummary;
            this.tagToSha256 = Collections.unmodifiableMap(new LinkedHashMap<>(tagToSha256));
            this.files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
            this.totalEntries = totalEntries;
            this.totalBytes = totalBytes;
            this.rules = rules;
            this.stagingDir = stagingDir;
        }
    }

    private final Context context;
    private final File filesDirOverride;
    private final SharedPreferences prefsOverride;

    public ProxyRulesStore(Context context) {
        this.context = context.getApplicationContext();
        this.filesDirOverride = null;
        this.prefsOverride = null;
    }

    /** 仅限同包纯 Java 单元测试注入临时目录与内存偏好，避免依赖 Android Context 桩。 */
    ProxyRulesStore(File filesDir, SharedPreferences prefs) {
        this.context = null;
        this.filesDirOverride = filesDir;
        this.prefsOverride = prefs;
    }

    private SharedPreferences prefs() {
        return prefsOverride != null ? prefsOverride : context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private File rulesRootDir() {
        File base = filesDirOverride != null ? filesDirOverride : context.getFilesDir();
        return new File(base, "rules");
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

    private File createStagingDir() throws IOException {
        File dir = new File(srsStoreDir(), ".staging-" + UUID.randomUUID().toString());
        if (!dir.mkdirs()) {
            throw new IOException("无法创建规则暂存目录");
        }
        return dir;
    }

    private static void deleteRecursively(File path) {
        if (path == null || !path.exists()) return;
        if (path.isDirectory()) {
            File[] children = path.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        VERIFIED_SRS_CACHE.remove(path.getPath());
        path.delete();
    }

    private static boolean promoteStagedFile(File staged, File target) {
        if (staged == null || target == null || !staged.isFile()) return false;
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
        try {
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return target.isFile();
        } catch (IOException moveError) {
            try {
                byte[] bytes = Files.readAllBytes(staged.toPath());
                return ProxyRules.writeAtomic(target, bytes);
            } catch (IOException readError) {
                return false;
            }
        }
    }

    /** 释放未提交或校验未通过的暂存规则目录，确保不遗留孤立 .srs 文件。 */
    public void discardSrsBundle(PendingSrsBundle pending) {
        if (pending != null && pending.stagingDir != null) {
            deleteRecursively(pending.stagingDir);
        }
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

    /** 构造规则对象对应的稳定版本指纹，用于检测运行内核与磁盘规则是否一致。 */
    public static String ruleVersionFingerprint(ProxyRules rules) {
        if (rules == null) return "";
        String sha = rules.sha256 == null ? "" : rules.sha256;
        return (rules.isBuiltIn() ? "builtin:" : "cloud:") + sha;
    }

    /** 后台线程调用：读取当前磁盘上实际会生效的核心规则版本指纹（含完整性校验）。 */
    public String getActiveRuleVersionFingerprint() {
        if (isActiveCloudV2Verified()) {
            return "cloud:" + getActiveV2Version();
        }
        return ruleVersionFingerprint(builtIn());
    }

    /** 后台线程调用：读取当前已校验生效的广告/追踪增强 .srs 哈希；未启用或损坏时返回空串。 */
    public String getActiveAdsSha256() {
        String sha = prefs().getString(KEY_DNS_ADS_SHA, "");
        if (!ProxyRules.isSha256Hex(sha)) return "";
        return isVerifiedSrsFast(srsArtifact(sha), sha) ? sha : "";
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
        boolean saved;
        synchronized (STORE_LOCK) {
            Map<String, String> previousMap = readV2TagMap();
            SharedPreferences state = prefs();
            saved = state.edit()
                    .remove(KEY_V2_VERSION)
                    .remove(KEY_V2_FILES)
                    .remove(KEY_V2_UPDATED_AT)
                    .remove(KEY_V2_ENTRIES)
                    .remove(KEY_V2_SOURCE)
                    .remove(KEY_V2_PACKAGES)
                    .remove(KEY_V2_COMMIT)
                    .remove(KEY_UPSTREAM)
                    .remove(KEY_SHA)
                    .remove(KEY_UPDATED_AT)
                    .remove(KEY_ENTRIES)
                    .putString(KEY_ERROR, "")
                    .commit();
            if (saved) {
                pruneSrsArtifacts(Collections.emptyMap(), previousMap);
                cleanLegacyJsonArtifacts();
            }
        }
        if (saved) {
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
            if (!isVerifiedSrsFast(f, sha)) return null;
            files.put(tag, f);
        }
        int entries = prefs().getInt(KEY_V2_ENTRIES, -1);
        String source = prefs().getString(KEY_V2_SOURCE, "MetaCubeX/meta-rules-dat@sing");
        return ProxyRules.fromSrsFiles(files, version, false, source, entries);
    }

    private static String fileSignature(File file, String expectedSha) {
        return expectedSha + ":" + file.length() + ":" + file.lastModified();
    }

    private static void markVerifiedSrs(File file, String expectedSha) {
        if (file == null || !file.isFile() || !ProxyRules.isSha256Hex(expectedSha)) return;
        long len = file.length();
        if (len < 4 || len > ProxyRules.MAX_BYTES) return;
        VERIFIED_SRS_CACHE.put(file.getPath(), new CachedVerification(fileSignature(file, expectedSha), true));
    }

    private static boolean isVerifiedSrsFast(File file, String expectedSha) {
        if (file == null || !file.isFile() || !ProxyRules.isSha256Hex(expectedSha)) return false;
        long len = file.length();
        String key = file.getPath();
        String sig = expectedSha + ":" + len + ":" + file.lastModified();
        if (len < 4 || len > ProxyRules.MAX_BYTES) {
            VERIFIED_SRS_CACHE.put(key, new CachedVerification(sig, false));
            return false;
        }
        CachedVerification cached = VERIFIED_SRS_CACHE.get(key);
        if (cached != null && sig.equals(cached.sig)) {
            return cached.valid;
        }
        boolean ok = ProxyRules.verifySrsFile(file, expectedSha);
        VERIFIED_SRS_CACHE.put(key, new CachedVerification(sig, ok));
        return ok;
    }

    /**
     * 主线程安全健康检查：不做重文件解析与全量哈希，仅校验文件存在、体积范围以及进程内缓存的校验状态。
     * 若文件此前已被校验失败，或校验后尺寸/时间戳发生变化（如磁盘截断），立即判定不健康。
     */
    private static boolean isCachedSrsHealthy(File file, String expectedSha) {
        if (file == null || !file.isFile() || !ProxyRules.isSha256Hex(expectedSha)) return false;
        long len = file.length();
        if (len < 4 || len > ProxyRules.MAX_BYTES) return false;
        CachedVerification cached = VERIFIED_SRS_CACHE.get(file.getPath());
        if (cached != null) {
            String sig = expectedSha + ":" + len + ":" + file.lastModified();
            return sig.equals(cached.sig) && cached.valid;
        }
        return true;
    }

    static void clearVerifiedSrsCacheForTest() {
        VERIFIED_SRS_CACHE.clear();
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
        if (context == null) {
            throw new IOException("测试模式无随包资产");
        }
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
            throw new NonRetriableIOException("规则地址必须使用 HTTPS");
        }
        if (hub.getUserInfo() != null || target.getUserInfo() != null) {
            throw new NonRetriableIOException("地址不能包含账户信息");
        }
        if (!sameOrigin(hub, target)) throw new NonRetriableIOException("规则地址必须与更新源同源");
        if (!target.getPath().matches(pathRegex)
                || target.getQuery() != null || target.getRef() != null) {
            throw new NonRetriableIOException("规则地址路径不合法");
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
        if (raw == null || raw.trim().isEmpty()) throw new NonRetriableIOException(label + "为空");
        try {
            return new URL(raw.trim());
        } catch (Exception error) {
            throw new NonRetriableIOException(label + "不是合法 URL");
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
        File stagingDir = null;
        long sumBytes = 0;
        int sumEntries = 0;

        try {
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

                File existing = srsArtifact(sha);
                File stagedTarget;
                if (!isVerifiedSrsFast(existing, sha) || existing.length() != declaredBytes) {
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
                    if (stagingDir == null) stagingDir = createStagingDir();
                    stagedTarget = new File(stagingDir, sha + ".srs");
                    if (!ProxyRules.writeAtomic(stagedTarget, data)) {
                        throw new IOException("V2 分包写入暂存目录失败");
                    }
                    markVerifiedSrs(stagedTarget, sha);
                    sumEntries += parsed.entryCount();
                } else {
                    stagedTarget = existing;
                    int declaredEntries = item.optInt("entries", -1);
                    sumEntries += declaredEntries > 0 ? declaredEntries : SrsRuleSet.parseFile(existing).entryCount();
                }

                tagToSha.put(tag, sha);
                stagedFiles.put(tag, stagedTarget);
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
                    finalEntries, sumBytes, rules, stagingDir);
        } catch (IOException | RuntimeException error) {
            deleteRecursively(stagingDir);
            throw error;
        }
    }

    /** 获取云端更新清单（同样使用物理网卡优先 + 一次回退通道，避免受故障 TUN 阻断）。 */
    public JSONObject fetchManifest(String hubUrl) throws IOException {
        URL hub = parseUrl(hubUrl, "更新接口地址");
        if (!"https".equals(hub.getProtocol()) || hub.getUserInfo() != null) {
            throw new NonRetriableIOException("更新接口必须使用无凭据的 HTTPS 地址");
        }
        byte[] bytes = fetchWithFallback(hubUrl, hub, null);
        try {
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception malformed) {
            throw new IOException("云端清单不是合法 JSON");
        }
    }

    /**
     * 直接从官方上游 {@code MetaCubeX/meta-rules-dat}（{@code sing} 分支）检测并拉取 5 个核心
     * {@code .srs} 二进制规则集，内置 jsDelivr / GitHub Raw 多镜像回退与物理网卡/VPN 双通道回退。
     *
     * @return 若存在新版本则返回待提交包组；若本地规则与云端完全一致则返回 {@code null}
     */
    public PendingSrsBundle downloadDirectMetaBundle() throws IOException {
        String latestCommit = resolveLatestMetaSingCommit();
        boolean hasCloudPointer = ProxyRules.isSha256Hex(getActiveV2Version());
        boolean cloudReady = isActiveCloudV2Verified();
        boolean cloudDamaged = hasCloudPointer && !cloudReady;
        String activeCommit = cloudReady
                ? prefs().getString(KEY_V2_COMMIT, "")
                : readBuiltInManifestCommit();

        if (!cloudDamaged && !latestCommit.isEmpty() && latestCommit.equals(activeCommit)
                && (cloudReady || builtIn().hasBinaryRuleSets())) {
            recordFailure("");
            return null;
        }

        ValidatedSrsPayload[] payloads = fetchDirectMetaPayloads(latestCommit);

        Map<String, String> tagToSha = new LinkedHashMap<>();
        Map<String, File> stagedFiles = new LinkedHashMap<>();
        File stagingDir = createStagingDir();
        long sumBytes = 0;
        int sumEntries = 0;

        try {
            for (int i = 0; i < META_SRS_SPECS.length; i++) {
                SrsSpec spec = META_SRS_SPECS[i];
                ValidatedSrsPayload payload = payloads[i];
                if (payload == null || payload.entryCount < spec.minEntries) {
                    throw new IOException("云端规则分包条目异常: " + spec.tag);
                }
                sumBytes += payload.data.length;
                if (sumBytes > ProxyRules.MAX_BYTES) {
                    throw new IOException("规则总体积超过上限");
                }
                sumEntries += payload.entryCount;
                if (sumEntries > ProxyRules.MAX_ENTRIES) {
                    throw new IOException("规则总条目超过上限");
                }

                String sha = payload.sha256;
                File existing = srsArtifact(sha);
                File stagedTarget;
                if (isVerifiedSrsFast(existing, sha) && existing.length() == payload.data.length) {
                    stagedTarget = existing;
                } else {
                    stagedTarget = new File(stagingDir, sha + ".srs");
                    if (!ProxyRules.writeAtomic(stagedTarget, payload.data)) {
                        throw new IOException("规则文件写入暂存目录失败");
                    }
                    markVerifiedSrs(stagedTarget, sha);
                }
                tagToSha.put(spec.tag, sha);
                stagedFiles.put(spec.tag, stagedTarget);
            }

            Map<String, String> activeTagShas = cloudReady ? readV2TagMap() : readBuiltInTagShas();
            if (!cloudDamaged && allTagsMatch(tagToSha, activeTagShas)) {
                deleteRecursively(stagingDir);
                if (cloudReady && !latestCommit.isEmpty()) {
                    prefs().edit().putString(KEY_V2_COMMIT, latestCommit).remove(KEY_UPSTREAM).apply();
                }
                recordFailure("");
                return null;
            }

            String version = computeV2Version(tagToSha);
            String summary = "MetaCubeX/meta-rules-dat@sing"
                    + (latestCommit.length() >= 7 ? " (" + latestCommit.substring(0, 7) + ")" : "");
            ProxyRules rules = ProxyRules.fromSrsFiles(stagedFiles, version, false, summary, sumEntries);
            return new PendingSrsBundle(version, latestCommit, summary, tagToSha, stagedFiles,
                    sumEntries, sumBytes, rules, stagingDir);
        } catch (IOException | RuntimeException error) {
            deleteRecursively(stagingDir);
            throw error;
        }
    }

    private String resolveLatestMetaSingCommit() {
        try {
            byte[] adv = fetchTrustedMeta(
                    "https://github.com/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack");
            java.util.regex.Matcher matcher = GIT_SING_REF_PATTERN.matcher(
                    new String(adv, StandardCharsets.UTF_8));
            if (matcher.find()) {
                return matcher.group(1);
            }
        } catch (IOException ignored) {
        }
        try {
            byte[] jsonBytes = fetchTrustedMeta(
                    "https://api.github.com/repos/MetaCubeX/meta-rules-dat/git/ref/heads/sing");
            JSONObject obj = new JSONObject(new String(jsonBytes, StandardCharsets.UTF_8));
            JSONObject refObj = obj.optJSONObject("object");
            String sha = refObj == null ? "" : refObj.optString("sha", "").trim();
            if (sha.matches("[0-9a-f]{40}")) {
                return sha;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private ValidatedSrsPayload[] fetchDirectMetaPayloads(String latestCommit) throws IOException {
        ValidatedSrsPayload[] payloads = new ValidatedSrsPayload[META_SRS_SPECS.length];
        AtomicInteger threadSeq = new AtomicInteger(1);
        ExecutorService executor = Executors.newFixedThreadPool(DIRECT_FETCH_POOL_SIZE, runnable -> {
            Thread thread = new Thread(runnable, "pocketkit-srs-fetch-" + threadSeq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
        CompletionService<IndexedSrsPayload> completionService = new ExecutorCompletionService<>(executor);
        List<Future<IndexedSrsPayload>> futures = new ArrayList<>(META_SRS_SPECS.length);
        Set<HttpURLConnection> activeConnections = ConcurrentHashMap.newKeySet();
        boolean allSucceeded = false;
        try {
            for (int i = 0; i < META_SRS_SPECS.length; i++) {
                final int index = i;
                final SrsSpec spec = META_SRS_SPECS[i];
                futures.add(completionService.submit(() ->
                        new IndexedSrsPayload(index, fetchSrsFromMirrors(spec, latestCommit, activeConnections))));
            }
            for (int completed = 0; completed < META_SRS_SPECS.length; completed++) {
                Future<IndexedSrsPayload> finished = completionService.take();
                IndexedSrsPayload result = finished.get();
                payloads[result.index] = result.payload;
            }
            allSucceeded = true;
            return payloads;
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IOException("云端规则拉取失败", cause);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("云端规则拉取已中断");
        } finally {
            if (!allSucceeded) {
                for (Future<IndexedSrsPayload> future : futures) {
                    future.cancel(true);
                }
                for (HttpURLConnection conn : activeConnections) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {
                    }
                }
            }
            executor.shutdownNow();
            boolean callerInterrupted = Thread.interrupted();
            try {
                executor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                callerInterrupted = true;
            } finally {
                if (callerInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private ValidatedSrsPayload fetchSrsFromMirrors(SrsSpec spec, String commit) throws IOException {
        return fetchSrsFromMirrors(spec, commit, null);
    }

    private ValidatedSrsPayload fetchSrsFromMirrors(
            SrsSpec spec, String commit, Set<HttpURLConnection> activeConnections) throws IOException {
        String[] candidates = commit.isEmpty()
                ? new String[]{
                        "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@sing/" + spec.relPath,
                        "https://fastly.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@sing/" + spec.relPath
                }
                : new String[]{
                        "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + commit + "/" + spec.relPath,
                        "https://fastly.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + commit + "/" + spec.relPath,
                        "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/" + commit + "/" + spec.relPath
                };
        IOException lastError = null;
        for (String url : candidates) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("云端规则拉取已取消");
            }
            try {
                byte[] data = fetchTrustedMeta(url, activeConnections);
                SrsRuleSet parsed = SrsRuleSet.parse(data);
                if (!parsed.isEmpty() && parsed.entryCount() >= spec.minEntries) {
                    String sha = ProxyRules.sha256Hex(data);
                    return new ValidatedSrsPayload(data, sha, parsed.entryCount());
                }
                lastError = new IOException("规则分包内容不完整");
            } catch (InterruptedIOException cancelled) {
                throw cancelled;
            } catch (IOException error) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("云端规则拉取已取消");
                }
                lastError = error;
            }
        }
        throw lastError != null ? lastError : new IOException("云端暂不可达，继续使用原规则");
    }

    private static boolean allTagsMatch(Map<String, String> a, Map<String, String> b) {
        if (a == null || b == null || a.size() < ProxyRules.CORE_TAGS.size()
                || b.size() < ProxyRules.CORE_TAGS.size()) {
            return false;
        }
        for (String tag : ProxyRules.CORE_TAGS) {
            String shaA = a.get(tag);
            String shaB = b.get(tag);
            if (!ProxyRules.isSha256Hex(shaA) || !shaA.equals(shaB)) {
                return false;
            }
        }
        return true;
    }

    private static String computeV2Version(Map<String, String> tagToSha) {
        StringBuilder sb = new StringBuilder();
        for (String tag : ProxyRules.CORE_TAGS) {
            sb.append(tag).append('=').append(tagToSha.get(tag)).append('\n');
        }
        return ProxyRules.sha256Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private String readBuiltInManifestCommit() {
        try {
            byte[] bytes = readAssetBytes(BUILTIN_ASSET_DIR + "/" + BUILTIN_MANIFEST);
            JSONObject manifest = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            return manifest.optString("commit", "").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private Map<String, String> readBuiltInTagShas() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            byte[] bytes = readAssetBytes(BUILTIN_ASSET_DIR + "/" + BUILTIN_MANIFEST);
            JSONObject manifest = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            JSONArray files = manifest.optJSONArray("files");
            if (files == null) return out;
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.optJSONObject(i);
                if (item == null) continue;
                String tag = item.optString("tag", "").trim();
                String sha = item.optString("sha256", "").trim();
                if (!tag.isEmpty() && ProxyRules.isSha256Hex(sha)) {
                    out.put(tag, sha);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean isTrustedMetaHost(String host) {
        if (host == null) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return "github.com".equals(lower)
                || "api.github.com".equals(lower)
                || "raw.githubusercontent.com".equals(lower)
                || "objects.githubusercontent.com".equals(lower)
                || "cdn.jsdelivr.net".equals(lower)
                || "fastly.jsdelivr.net".equals(lower);
    }

    private byte[] fetchTrustedMeta(String targetUrl) throws IOException {
        return fetchTrustedMeta(targetUrl, null);
    }

    private byte[] fetchTrustedMeta(String targetUrl, Set<HttpURLConnection> activeConnections) throws IOException {
        URL parsed = parseUrl(targetUrl, "规则源地址");
        if (!"https".equals(parsed.getProtocol()) || parsed.getUserInfo() != null
                || !isTrustedMetaHost(parsed.getHost())) {
            throw new NonRetriableIOException("不受信任的规则源地址");
        }
        try {
            return fetchTrusted(targetUrl, true, activeConnections);
        } catch (NonRetriableIOException fatal) {
            throw fatal;
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException transientFailure) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("云端规则拉取已取消");
            }
            return fetchTrusted(targetUrl, false, activeConnections);
        }
    }

    private byte[] fetchTrusted(
            String start, boolean physicalFirst, Set<HttpURLConnection> activeConnections) throws IOException {
        String current = start;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("云端规则拉取已取消");
            }
            HttpURLConnection conn = null;
            try {
                conn = openConnection(new URL(current), physicalFirst);
                if (activeConnections != null) {
                    activeConnections.add(conn);
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException("云端规则拉取已取消");
                    }
                }
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "PocketKit-Rules/2");
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        throw new NonRetriableIOException("跳转缺少目标");
                    }
                    URL next = new URL(new URL(current), location.trim());
                    if (!"https".equals(next.getProtocol()) || next.getUserInfo() != null
                            || !isTrustedMetaHost(next.getHost())) {
                        throw new NonRetriableIOException("拒绝跳转至非白名单规则源");
                    }
                    current = next.toString();
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new IOException("HTTP " + status);
                }
                return readBounded(conn);
            } finally {
                if (conn != null) {
                    if (activeConnections != null) {
                        activeConnections.remove(conn);
                    }
                    conn.disconnect();
                }
            }
        }
        throw new NonRetriableIOException("跳转次数超过 " + MAX_REDIRECTS);
    }

    private byte[] fetchWithFallback(String start, URL hub, String pathRegex) throws IOException {
        try {
            return fetch(start, hub, pathRegex, true);
        } catch (NonRetriableIOException fatal) {
            throw fatal;
        } catch (IOException transientFailure) {
            return fetch(start, hub, pathRegex, false);
        }
    }

    private HttpURLConnection openConnection(URL url, boolean physicalFirst) throws IOException {
        if (physicalFirst && context != null) {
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
                    if (location == null || location.trim().isEmpty()) {
                        throw new NonRetriableIOException("跳转缺少目标");
                    }
                    URL next = new URL(new URL(current), location.trim());
                    if (!"https".equals(next.getProtocol()) || next.getUserInfo() != null
                            || !sameOrigin(hub, next)) {
                        throw new NonRetriableIOException("拒绝跨源跳转");
                    }
                    if (pathRegex != null) {
                        current = sameOriginTypedUrl(hub.toString(), next.toString(), pathRegex);
                    } else {
                        current = next.toString();
                    }
                    if (!new URL(start).getPath().equals(next.getPath())) {
                        throw new NonRetriableIOException("跳转规则版本不一致");
                    }
                    continue;
                }
                if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
                return readBounded(conn);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw new NonRetriableIOException("跳转次数超过 " + MAX_REDIRECTS);
    }

    private static byte[] readBounded(HttpURLConnection conn) throws IOException {
        InputStream in = conn.getInputStream();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("云端规则拉取已取消");
                }
                if (out.size() + read > ProxyRules.MAX_BYTES) {
                    throw new NonRetriableIOException("规则体积超过上限");
                }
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
        return commitSrsBundle(pending, null);
    }

    /**
     * 原子激活 V2 Mihomo Geo (.srs) 规则包组：先校验暂存文件及可选内核回调，再晋升至正式目录并原子落盘偏好，
     * 任一步骤失败均立即清理暂存目录与新晋升文件并完整回滚所有 V2/旧版偏好键。
     */
    public boolean commitSrsBundle(PendingSrsBundle pending, CandidateValidator validator) {
        if (pending == null || !ProxyRules.isSha256Hex(pending.version)
                || pending.tagToSha256.size() < ProxyRules.CORE_TAGS.size()) {
            discardSrsBundle(pending);
            return false;
        }
        try {
            for (String tag : ProxyRules.CORE_TAGS) {
                String sha = pending.tagToSha256.get(tag);
                File f = pending.files.get(tag);
                if (!isVerifiedSrsFast(f, sha)) {
                    return false;
                }
            }
            if (validator != null && !validator.accept(pending.rules, loadDnsFilterOptions())) {
                return false;
            }

            synchronized (STORE_LOCK) {
                List<File> newlyPromoted = new ArrayList<>();
                Map<String, File> promotedFiles = new LinkedHashMap<>();
                for (Map.Entry<String, String> entry : pending.tagToSha256.entrySet()) {
                    String tag = entry.getKey();
                    String sha = entry.getValue();
                    File staged = pending.files.get(tag);
                    File dest = srsArtifact(sha);
                    if (staged == null || !ProxyRules.isSha256Hex(sha)) {
                        cleanupPromotedFiles(newlyPromoted);
                        return false;
                    }
                    if (staged.equals(dest)) {
                        if (!isVerifiedSrsFast(dest, sha)) {
                            cleanupPromotedFiles(newlyPromoted);
                            return false;
                        }
                    } else {
                        boolean existedBefore = dest.exists();
                        long stagedLen = staged.length();
                        if (!isVerifiedSrsFast(dest, sha) || dest.length() != stagedLen) {
                            if (!promoteStagedFile(staged, dest) || !dest.isFile() || dest.length() != stagedLen) {
                                if (!existedBefore) {
                                    dest.delete();
                                    VERIFIED_SRS_CACHE.remove(dest.getPath());
                                }
                                cleanupPromotedFiles(newlyPromoted);
                                return false;
                            }
                            VERIFIED_SRS_CACHE.remove(staged.getPath());
                            if (!existedBefore) {
                                newlyPromoted.add(dest);
                            }
                        }
                    }
                    promotedFiles.put(tag, dest);
                }

                SharedPreferences state = prefs();
                String prevVersion = state.getString(KEY_V2_VERSION, null);
                String prevFilesJson = state.getString(KEY_V2_FILES, null);
                long prevTime = state.getLong(KEY_V2_UPDATED_AT, Long.MIN_VALUE);
                int prevEntries = state.getInt(KEY_V2_ENTRIES, Integer.MIN_VALUE);
                String prevSource = state.getString(KEY_V2_SOURCE, null);
                int prevPackages = state.getInt(KEY_V2_PACKAGES, Integer.MIN_VALUE);
                String prevCommit = state.getString(KEY_V2_COMMIT, null);
                String prevUpstream = state.getString(KEY_UPSTREAM, null);
                String prevSha = state.getString(KEY_SHA, null);
                long prevLegacyTime = state.getLong(KEY_UPDATED_AT, Long.MIN_VALUE);
                int prevLegacyEntries = state.getInt(KEY_ENTRIES, Integer.MIN_VALUE);
                String prevError = state.getString(KEY_ERROR, null);
                Map<String, String> previousMap = readV2TagMap();

                String filesJson = new JSONObject(pending.tagToSha256).toString();
                boolean saved = state.edit()
                        .putString(KEY_V2_VERSION, pending.version)
                        .putString(KEY_V2_FILES, filesJson)
                        .putLong(KEY_V2_UPDATED_AT, System.currentTimeMillis())
                        .putInt(KEY_V2_ENTRIES, pending.totalEntries)
                        .putString(KEY_V2_SOURCE, pending.sourceSummary)
                        .putInt(KEY_V2_PACKAGES, pending.files.size())
                        .putString(KEY_V2_COMMIT, pending.sourceCommit == null ? "" : pending.sourceCommit)
                        .remove(KEY_UPSTREAM)
                        .remove(KEY_SHA)
                        .remove(KEY_UPDATED_AT)
                        .remove(KEY_ENTRIES)
                        .putString(KEY_ERROR, "")
                        .commit();
                if (!saved) {
                    SharedPreferences.Editor rollback = state.edit();
                    restoreString(rollback, KEY_V2_VERSION, prevVersion);
                    restoreString(rollback, KEY_V2_FILES, prevFilesJson);
                    restoreLong(rollback, KEY_V2_UPDATED_AT, prevTime);
                    restoreInt(rollback, KEY_V2_ENTRIES, prevEntries);
                    restoreString(rollback, KEY_V2_SOURCE, prevSource);
                    restoreInt(rollback, KEY_V2_PACKAGES, prevPackages);
                    restoreString(rollback, KEY_V2_COMMIT, prevCommit);
                    restoreString(rollback, KEY_UPSTREAM, prevUpstream);
                    restoreString(rollback, KEY_SHA, prevSha);
                    restoreLong(rollback, KEY_UPDATED_AT, prevLegacyTime);
                    restoreInt(rollback, KEY_ENTRIES, prevLegacyEntries);
                    restoreString(rollback, KEY_ERROR, prevError);
                    rollback.commit();
                    cleanupPromotedFiles(newlyPromoted);
                    return false;
                }
                for (Map.Entry<String, File> entry : promotedFiles.entrySet()) {
                    markVerifiedSrs(entry.getValue(), pending.tagToSha256.get(entry.getKey()));
                }
                pruneSrsArtifacts(pending.tagToSha256, previousMap);
                cleanLegacyJsonArtifacts();
                return true;
            }
        } finally {
            discardSrsBundle(pending);
        }
    }

    private static void cleanupPromotedFiles(List<File> files) {
        if (files == null) return;
        for (File f : files) {
            if (f != null) {
                f.delete();
                VERIFIED_SRS_CACHE.remove(f.getPath());
            }
        }
    }

    private static void restoreString(SharedPreferences.Editor editor, String key, String value) {
        if (value == null) editor.remove(key);
        else editor.putString(key, value);
    }

    private static void restoreLong(SharedPreferences.Editor editor, String key, long value) {
        if (value == Long.MIN_VALUE) editor.remove(key);
        else editor.putLong(key, value);
    }

    private static void restoreInt(SharedPreferences.Editor editor, String key, int value) {
        if (value == Integer.MIN_VALUE) editor.remove(key);
        else editor.putInt(key, value);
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
        String adsSha = prefs().getString(KEY_DNS_ADS_SHA, "");
        if (ProxyRules.isSha256Hex(adsSha)) keep.add(adsSha);
        File[] files = srsStoreDir().listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (!name.endsWith(".srs")) continue;
            String sha = name.substring(0, name.length() - ".srs".length());
            if (!keep.contains(sha)) {
                f.delete();
                VERIFIED_SRS_CACHE.remove(f.getPath());
            }
        }
    }

    /**
     * 仅删除不再被当前核心 V2 规则或增强广告规则引用的旧增强规则 {@code .srs} 文件，
     * 避免影响上一代核心回滚（LKG）{@code .srs} 文件。调用方须持有 {@link #STORE_LOCK}。
     */
    private void deleteUnreferencedAdsArtifactLocked(String prevSha) {
        if (!ProxyRules.isSha256Hex(prevSha)) return;
        String activeAdsSha = prefs().getString(KEY_DNS_ADS_SHA, "");
        if (prevSha.equals(activeAdsSha)) return;
        if (readV2TagMap().containsValue(prevSha)) return;
        File prevFile = srsArtifact(prevSha);
        prevFile.delete();
        VERIFIED_SRS_CACHE.remove(prevFile.getPath());
    }

    // ---------------------------------------------------------------- 本地 DNS 过滤与防追踪

    public boolean isDnsFilterEnabled() {
        return prefs().getBoolean(KEY_DNS_FILTER_ENABLED, false);
    }

    public void setDnsFilterEnabled(boolean enabled) {
        prefs().edit().putBoolean(KEY_DNS_FILTER_ENABLED, enabled).commit();
    }

    public String getDnsFilterWhitelistRaw() {
        return prefs().getString(KEY_DNS_FILTER_WHITELIST, "");
    }

    public void setDnsFilterWhitelistRaw(String raw) {
        java.util.List<String> normalized = ProxyRules.normalizeWhitelist(raw);
        String joined = String.join("\n", normalized);
        prefs().edit().putString(KEY_DNS_FILTER_WHITELIST, joined).commit();
    }

    public ProxyRules.DnsFilterOptions loadDnsFilterOptions() {
        boolean enabled = isDnsFilterEnabled();
        java.util.List<String> whitelist = ProxyRules.normalizeWhitelist(getDnsFilterWhitelistRaw());
        String adsPath = "";
        if (enabled) {
            String sha = prefs().getString(KEY_DNS_ADS_SHA, "");
            if (ProxyRules.isSha256Hex(sha)) {
                File f = srsArtifact(sha);
                if (isVerifiedSrsFast(f, sha)) {
                    adsPath = f.getAbsolutePath();
                }
            }
        }
        return new ProxyRules.DnsFilterOptions(enabled, whitelist, adsPath);
    }

    public boolean hasAdsRuleSet() {
        String sha = prefs().getString(KEY_DNS_ADS_SHA, "");
        return ProxyRules.isSha256Hex(sha) && isCachedSrsHealthy(srsArtifact(sha), sha);
    }

    /** 按需从已信任的 MetaCubeX/meta-rules-dat@sing 镜像拉取并验签广告/追踪 .srs 增强包。 */
    public int downloadAdsRuleSet() throws IOException {
        return downloadAdsRuleSet(null);
    }

    /**
     * 按需拉取广告/追踪 {@code .srs} 增强包：先落盘至暂存目录，经纯 Java 解析与可选内核校验回调通过后
     * 再晋升并原子更新偏好；任一步失败均立即清理暂存目录并保留上一版增强包配置。
     */
    public int downloadAdsRuleSet(CandidateValidator validator) throws IOException {
        String commit = resolveLatestMetaSingCommit();
        ValidatedSrsPayload payload = fetchSrsFromMirrors(ADS_SRS_SPEC, commit);
        return commitAdsRuleSetPayload(payload.data, payload.sha256, payload.entryCount, validator);
    }

    /** 暂存、校验并在 {@link #STORE_LOCK} 下原子晋升广告/追踪 {@code .srs} 增强包（包内可见供并发单测直接调用）。 */
    int commitAdsRuleSetPayload(byte[] data, String sha, int entryCount, CandidateValidator validator)
            throws IOException {
        if (data == null || data.length > MAX_ADS_SRS_BYTES) {
            throw new IOException("增强规则包体积超过 4 MiB 上限，已跳过");
        }
        if (entryCount < ADS_SRS_SPEC.minEntries) {
            throw new IOException("增强规则包条目异常");
        }
        File stagingDir = createStagingDir();
        try {
            File staged = new File(stagingDir, sha + ".srs");
            if (!ProxyRules.writeAtomic(staged, data)) {
                throw new IOException("增强规则暂存文件写入失败");
            }
            markVerifiedSrs(staged, sha);
            if (validator != null) {
                ProxyRules activeRules = load();
                ProxyRules.DnsFilterOptions candidateFilter = new ProxyRules.DnsFilterOptions(
                        true,
                        ProxyRules.normalizeWhitelist(getDnsFilterWhitelistRaw()),
                        staged.getAbsolutePath());
                if (!validator.accept(activeRules, candidateFilter)) {
                    throw new IOException("增强规则包未通过内核校验，已保留原配置");
                }
            }
            synchronized (STORE_LOCK) {
                File target = srsArtifact(sha);
                boolean existedBefore = target.exists();
                boolean promotedNew = false;
                if (!isVerifiedSrsFast(target, sha) || target.length() != data.length) {
                    if (!promoteStagedFile(staged, target) || !target.isFile() || target.length() != data.length) {
                        if (!existedBefore) {
                            target.delete();
                            VERIFIED_SRS_CACHE.remove(target.getPath());
                        }
                        throw new IOException("增强规则文件写入失败");
                    }
                    VERIFIED_SRS_CACHE.remove(staged.getPath());
                    promotedNew = !existedBefore;
                }
                SharedPreferences state = prefs();
                String prevSha = state.getString(KEY_DNS_ADS_SHA, null);
                int prevEntries = state.getInt(KEY_DNS_ADS_ENTRIES, Integer.MIN_VALUE);
                long prevUpdatedAt = state.getLong(KEY_DNS_ADS_UPDATED_AT, Long.MIN_VALUE);
                long prevBytes = state.getLong(KEY_DNS_ADS_BYTES, Long.MIN_VALUE);
                boolean saved = state.edit()
                        .putString(KEY_DNS_ADS_SHA, sha)
                        .putInt(KEY_DNS_ADS_ENTRIES, entryCount)
                        .putLong(KEY_DNS_ADS_UPDATED_AT, System.currentTimeMillis())
                        .putLong(KEY_DNS_ADS_BYTES, data.length)
                        .commit();
                if (!saved) {
                    SharedPreferences.Editor rollback = state.edit();
                    restoreString(rollback, KEY_DNS_ADS_SHA, prevSha);
                    restoreInt(rollback, KEY_DNS_ADS_ENTRIES, prevEntries);
                    restoreLong(rollback, KEY_DNS_ADS_UPDATED_AT, prevUpdatedAt);
                    restoreLong(rollback, KEY_DNS_ADS_BYTES, prevBytes);
                    rollback.commit();
                    if (promotedNew) {
                        target.delete();
                        VERIFIED_SRS_CACHE.remove(target.getPath());
                    }
                    throw new IOException("增强规则状态保存失败");
                }
                markVerifiedSrs(target, sha);
                if (prevSha != null && !prevSha.equals(sha)) {
                    deleteUnreferencedAdsArtifactLocked(prevSha);
                }
            }
            return entryCount;
        } finally {
            deleteRecursively(stagingDir);
        }
    }

    public void clearAdsRuleSet() {
        synchronized (STORE_LOCK) {
            SharedPreferences state = prefs();
            String prevSha = state.getString(KEY_DNS_ADS_SHA, "");
            boolean cleared = state.edit()
                    .remove(KEY_DNS_ADS_SHA)
                    .remove(KEY_DNS_ADS_ENTRIES)
                    .remove(KEY_DNS_ADS_UPDATED_AT)
                    .remove(KEY_DNS_ADS_BYTES)
                    .commit();
            if (cleared) {
                deleteUnreferencedAdsArtifactLocked(prevSha);
            }
        }
    }

    /** 主线程安全的 DNS 过滤状态摘要。 */
    public String dnsFilterStatusSummary() {
        boolean on = isDnsFilterEnabled();
        int whitelistCount = ProxyRules.normalizeWhitelist(getDnsFilterWhitelistRaw()).size();
        StringBuilder sb = new StringBuilder();
        sb.append(on ? "已开启" : "已关闭");
        sb.append(" · 内置 ").append(ProxyRules.DEFAULT_TRACKER_SUFFIXES.size()).append(" 条追踪域");
        if (hasAdsRuleSet()) {
            int entries = prefs().getInt(KEY_DNS_ADS_ENTRIES, 0);
            long kb = Math.max(1L, prefs().getLong(KEY_DNS_ADS_BYTES, 0L) / 1024L);
            long updatedAt = prefs().getLong(KEY_DNS_ADS_UPDATED_AT, 0L);
            String date = updatedAt > 0
                    ? new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(updatedAt))
                    : "";
            sb.append(" + 增强 .srs");
            if (entries > 0) sb.append(" ").append(entries).append(" 条");
            sb.append(" (").append(kb).append(" KB");
            if (!date.isEmpty()) sb.append(" · ").append(date);
            sb.append(")");
        } else {
            sb.append("（未下载增强 .srs，可按需拉取）");
        }
        if (whitelistCount > 0) {
            sb.append(" · 白名单 ").append(whitelistCount).append(" 项");
        }
        return sb.toString();
    }

    public void recordFailure(String reason) {
        prefs().edit().putString(KEY_ERROR, reason == null ? "" : reason).remove(KEY_UPSTREAM).apply();
    }

    private boolean isActiveCloudV2Ready() {
        String v2 = getActiveV2Version();
        if (!ProxyRules.isSha256Hex(v2)) return false;
        Map<String, String> tagMap = readV2TagMap();
        if (tagMap.size() < ProxyRules.CORE_TAGS.size()) return false;
        for (String tag : ProxyRules.CORE_TAGS) {
            String sha = tagMap.get(tag);
            if (!ProxyRules.isSha256Hex(sha) || !isCachedSrsHealthy(srsArtifact(sha), sha)) return false;
        }
        return true;
    }

    private boolean isActiveCloudV2Verified() {
        String v2 = getActiveV2Version();
        if (!ProxyRules.isSha256Hex(v2)) return false;
        Map<String, String> tagMap = readV2TagMap();
        if (tagMap.size() < ProxyRules.CORE_TAGS.size()) return false;
        for (String tag : ProxyRules.CORE_TAGS) {
            String sha = tagMap.get(tag);
            if (!ProxyRules.isSha256Hex(sha) || !isVerifiedSrsFast(srsArtifact(sha), sha)) return false;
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
        String suffix = error.isEmpty() ? "" : " · 最近失败：" + error;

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
