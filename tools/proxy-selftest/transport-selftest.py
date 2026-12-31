"""使用模拟物理网络与文件/资产桩验证 ProxyRulesStore V1/V2 (.srs) 安全传输与落盘校验。"""
import os
import pathlib
import shutil
import subprocess

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / '.scratch/cloud-transport-selftest'
JDK = pathlib.Path(os.environ.get('JAVA_HOME', 'F:/mlbuild/tools/jdk-17.0.20.1+1'))
ANDROID = pathlib.Path(os.environ.get('ANDROID_HOME', 'F:/mlbuild/sdk')) / 'platforms/android-36/android.jar'
JSON = ROOT / '.scratch/proxy-repair/org.json.jar'

SOURCES = {
'android/content/SharedPreferences.java': r'''
package android.content;
public interface SharedPreferences {
    String getString(String key, String defValue);
    int getInt(String key, int defValue);
    long getLong(String key, long defValue);
    boolean getBoolean(String key, boolean defValue);
    Editor edit();
    interface Editor {
        Editor putString(String key, String value);
        Editor putInt(String key, int value);
        Editor putLong(String key, long value);
        Editor putBoolean(String key, boolean value);
        Editor remove(String key);
        boolean commit();
        void apply();
    }
}
''',
'android/content/res/AssetManager.java': r'''
package android.content.res;
import java.io.IOException;
import java.io.InputStream;
public class AssetManager {
    public InputStream open(String fileName) throws IOException {
        throw new IOException("stub asset not found: " + fileName);
    }
}
''',
'android/content/Context.java': r'''
package android.content;
public abstract class Context {
    public static final int MODE_PRIVATE=0;
    public Context getApplicationContext(){return this;}
    public abstract <T> T getSystemService(Class<T> type);
    public abstract SharedPreferences getSharedPreferences(String n,int m);
    public abstract java.io.File getFilesDir();
    public abstract android.content.res.AssetManager getAssets();
}
''',
'android/net/Network.java': r'''
package android.net;
public abstract class Network {
    public abstract java.net.URLConnection openConnection(java.net.URL url) throws java.io.IOException;
}
''',
'android/net/NetworkCapabilities.java': r'''
package android.net;
public final class NetworkCapabilities {
    public static final int NET_CAPABILITY_NOT_VPN=15, NET_CAPABILITY_INTERNET=12;
    private final boolean physical;
    public NetworkCapabilities(boolean physical){this.physical=physical;}
    public boolean hasCapability(int c){return c==NET_CAPABILITY_INTERNET || (c==NET_CAPABILITY_NOT_VPN && physical);}
}
''',
'android/net/ConnectivityManager.java': r'''
package android.net;
public abstract class ConnectivityManager {
    public abstract Network getActiveNetwork();
    public abstract Network[] getAllNetworks();
    public abstract NetworkCapabilities getNetworkCapabilities(Network n);
}
''',
'cn/xianhua/pocketkit/proxy/CloudTransportSelfTest.java': r'''
package cn.xianhua.pocketkit.proxy;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.net.*;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.*;

public final class CloudTransportSelfTest {
    static int physicalCalls, activeCalls, checks;
    static String scenario="ok", location="";
    static byte[] body="{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
    static final Map<String, byte[]> pathPayloads = new HashMap<>();
    static final Map<String, byte[]> urlPayloads = new HashMap<>();
    static final String HUB="https://hub.example/api/check-update";

    static final class MemPrefs implements SharedPreferences {
        final Map<String, Object> data = new HashMap<>();
        boolean failNextCommit = false;
        public String getString(String k, String d) { Object v = data.get(k); return v instanceof String ? (String) v : d; }
        public int getInt(String k, int d) { Object v = data.get(k); return v instanceof Integer ? (Integer) v : d; }
        public long getLong(String k, long d) { Object v = data.get(k); return v instanceof Long ? (Long) v : d; }
        public boolean getBoolean(String k, boolean d) { Object v = data.get(k); return v instanceof Boolean ? (Boolean) v : d; }
        public Editor edit() {
            Map<String, Object> staged = new HashMap<>(data);
            return new Editor() {
                public Editor putString(String k, String v) { if (v == null) staged.remove(k); else staged.put(k, v); return this; }
                public Editor putInt(String k, int v) { staged.put(k, v); return this; }
                public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
                public Editor remove(String k) { staged.remove(k); return this; }
                public boolean commit() {
                    if (failNextCommit) {
                        failNextCommit = false;
                        // Simulate partial mutation before returning false so rollback must restore all keys
                        data.clear();
                        data.putAll(staged);
                        return false;
                    }
                    data.clear();
                    data.putAll(staged);
                    return true;
                }
                public void apply() { commit(); }
            };
        }
    }

    static final Network physical=new Network(){public URLConnection openConnection(URL u)throws IOException{
        physicalCalls++;
        if(scenario.equals("reset")||scenario.equals("both-reset"))throw new SocketException("Connection reset");
        return connection(u);
    }};
    static final Network vpn=new Network(){public URLConnection openConnection(URL u){throw new AssertionError("VPN chosen as physical");}};
    static HttpURLConnection connection(URL u){return new HttpURLConnection(u){
        public void connect(){} public void disconnect(){} public boolean usingProxy(){return false;}
        public int getResponseCode(){return location.isEmpty()?200:302;}
        public String getHeaderField(String k){return "Location".equals(k)?location:null;}
        public InputStream getInputStream(){
            if(scenario.equals("partial-reset"))return new InputStream(){int n;
                public int read()throws IOException{if(n++<5)return 'x';throw new SocketException("Connection reset");}};
            byte[] mapped = urlPayloads.get(u.toString());
            if (mapped == null) mapped = pathPayloads.get(u.getPath());
            return new ByteArrayInputStream(mapped != null ? mapped : body);
        }
    };}
    static final ConnectivityManager manager=new ConnectivityManager(){
        public Network getActiveNetwork(){return vpn;}
        public Network[] getAllNetworks(){return new Network[]{vpn,physical};}
        public NetworkCapabilities getNetworkCapabilities(Network n){return new NetworkCapabilities(n==physical);}
    };

    static void reset(String s){scenario=s;location="";physicalCalls=activeCalls=0;pathPayloads.clear();urlPayloads.clear();body="{\"ok\":true}".getBytes(StandardCharsets.UTF_8);}
    static void check(boolean value,String label){checks++;if(!value)throw new AssertionError(label);}
    interface Work{void run()throws Exception;}
    static void rejects(Work work,String label)throws Exception{try{work.run();throw new AssertionError(label);}catch(IOException expected){checks++;}}

    static void testV2SrsDownloadAndFallback(Path repoRoot, Path sandboxDir) throws Exception {
        Path assetsRules = repoRoot.resolve("app/src/main/assets/rules");
        Path filesDir = Files.createDirectories(sandboxDir.resolve("files"));
        MemPrefs prefs = new MemPrefs();
        AssetManager assets = new AssetManager() {
            @Override public InputStream open(String fileName) throws IOException {
                return Files.newInputStream(repoRoot.resolve("app/src/main/assets").resolve(fileName));
            }
        };
        Context ctx = new Context() {
            public <T> T getSystemService(Class<T> type) { return type.cast(manager); }
            public SharedPreferences getSharedPreferences(String n, int m) { return prefs; }
            public File getFilesDir() { return filesDir.toFile(); }
            public AssetManager getAssets() { return assets; }
        };

        ProxyRulesStore store = new ProxyRulesStore(ctx);
        // 1. 验证随包内置 .srs 自动释放与三层兜底加载
        ProxyRules builtIn = store.load();
        check(builtIn.hasBinaryRuleSets() && builtIn.isBuiltIn(), "首次加载应自动释放随包 .srs");
        check(builtIn.packageCount() == 5 && builtIn.entryCount() == 141422, "随包五包条目数与 manifest 一致");
        check(store.statusLine().contains("随包") && store.statusLine().contains("141422"), "状态文案含随包与总条数");

        // 2. 构造合法 V2 云端 .srs 清单并走真实物理网络下载验证
        reset("ok");
        JSONObject assetManifest = new JSONObject(Files.readString(assetsRules.resolve("manifest.json"), StandardCharsets.UTF_8));
        JSONArray srcFiles = assetManifest.getJSONArray("files");
        JSONArray v2Files = new JSONArray();
        for (int i = 0; i < srcFiles.length(); i++) {
            JSONObject item = srcFiles.getJSONObject(i);
            String sha = item.getString("sha256");
            byte[] srsBytes = Files.readAllBytes(assetsRules.resolve(item.getString("file")));
            String p = "/rules-srs/" + sha + ".srs";
            pathPayloads.put(p, srsBytes);
            v2Files.put(new JSONObject()
                    .put("tag", item.getString("tag"))
                    .put("file", item.getString("file"))
                    .put("sha256", sha)
                    .put("bytes", srsBytes.length)
                    .put("entries", item.getInt("entries"))
                    .put("url", "https://hub.example" + p));
        }
        String v2Version = ProxyRules.sha256Hex(v2Files.toString().getBytes(StandardCharsets.UTF_8));
        JSONObject v2Payload = new JSONObject()
                .put("rulesV2SchemaVersion", 2)
                .put("rulesV2MinAppCode", 41)
                .put("rulesV2Version", v2Version)
                .put("rulesV2Sha256", v2Version)
                .put("rulesV2Source", "MetaCubeX/meta-rules-dat")
                .put("rulesV2SourceCommit", assetManifest.getString("commit"))
                .put("rulesV2TotalEntries", 141422)
                .put("rulesV2Files", v2Files);

        ProxyRulesStore.PendingSrsBundle pending = store.downloadSrsBundle(HUB, v2Payload);
        check(physicalCalls == 5, "V2 首次下载五个 .srs 分包");
        check(pending.totalEntries == 141422 && pending.files.size() == 5, "V2 下载统计正确");
        check(store.commitSrsBundle(pending), "V2 原子提交成功");

        ProxyRules active = store.load();
        check(active.hasBinaryRuleSets() && !active.isBuiltIn() && v2Version.equals(active.sha256), "load() 切换为已验签云端 V2");
        check(store.statusLine().contains("云端") && store.statusLine().contains("141422"), "状态更新为云端规则");

        // 3. 再次下载同一版本时命中本地内容寻址缓存，零网络请求
        physicalCalls = 0;
        ProxyRulesStore.PendingSrsBundle cached = store.downloadSrsBundle(HUB, v2Payload);
        check(physicalCalls == 0 && cached.totalEntries == 141422, "V2 相同分包复用本地存储跳过重复下载");

        // 4. 错误路径拦截：错字节、跨源 URL、损坏 .srs 魔数、缺少核心分包
        JSONObject badSha = new JSONObject(v2Payload.toString());
        String fakeSha = "f".repeat(64);
        badSha.getJSONArray("rulesV2Files").getJSONObject(0)
                .put("sha256", fakeSha)
                .put("url", "https://hub.example/rules-srs/" + fakeSha + ".srs");
        pathPayloads.put("/rules-srs/" + fakeSha + ".srs", Files.readAllBytes(assetsRules.resolve("geosite-private.srs")));
        rejects(() -> store.downloadSrsBundle(HUB, badSha), "V2 SHA-256 不匹配必须拒绝");

        JSONObject badMagic = new JSONObject(v2Payload.toString());
        byte[] garbage = "BAD_SRS_BYTES_123456".getBytes(StandardCharsets.UTF_8);
        String gSha = ProxyRules.sha256Hex(garbage);
        badMagic.getJSONArray("rulesV2Files").getJSONObject(0)
                .put("sha256", gSha).put("bytes", garbage.length)
                .put("url", "https://hub.example/rules-srs/" + gSha + ".srs");
        pathPayloads.put("/rules-srs/" + gSha + ".srs", garbage);
        rejects(() -> store.downloadSrsBundle(HUB, badMagic), "V2 损坏 .srs 魔数必须拒绝");

        JSONObject crossOrigin = new JSONObject(v2Payload.toString());
        crossOrigin.getJSONArray("rulesV2Files").getJSONObject(0)
                .put("url", "https://evil.example/rules-srs/" + v2Files.getJSONObject(0).getString("sha256") + ".srs");
        rejects(() -> store.downloadSrsBundle(HUB, crossOrigin), "V2 跨源分包 URL 必须拒绝");

        // 5. 验证一键恢复随包内置兜底
        check(store.resetToBuiltIn(), "resetToBuiltIn() 成功");
        ProxyRules restored = store.load();
        check(restored.hasBinaryRuleSets() && restored.isBuiltIn(), "重置后恢复为随包内置 .srs 核心包");

        // 6. 验证直连 MetaCubeX/meta-rules-dat@sing 拉取、去重与“上游观察”彻底移除
        reset("ok");
        prefs.edit().putString("rules_upstream_summary", "上游观察：FlClash v0.9.5").commit();
        check(!store.statusLine().contains("上游观察") && !store.statusLine().contains("FlClash"),
                "statusLine 不得再显示上游观察或 FlClash");

        String newCommit = "1234567890abcdef1234567890abcdef12345678";
        urlPayloads.put("https://github.com/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack",
                ("001e# service=git-upload-pack\n00000040" + newCommit + " refs/heads/sing\n").getBytes(StandardCharsets.UTF_8));
        String[] rels = {
            "geo/geosite/private.srs",
            "geo/geosite/cn.srs",
            "geo/geosite/geolocation-!cn.srs",
            "geo/geoip/private.srs",
            "geo/geoip/cn.srs"
        };
        for (int i = 0; i < srcFiles.length(); i++) {
            JSONObject item = srcFiles.getJSONObject(i);
            byte[] srsBytes = Files.readAllBytes(assetsRules.resolve(item.getString("file")));
            urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + newCommit + "/" + rels[i], srsBytes);
        }
        // 首次 commit 不同但 5 包哈希与随包一致时，自动判为一致且清空历史错误
        store.recordFailure("云端暂不可达，继续使用原规则");
        ProxyRulesStore.PendingSrsBundle directSame = store.downloadDirectMetaBundle();
        check(directSame == null && store.getLastError().isEmpty(), "哈希一致时跳过重复写盘并清空失败状态");

        // 构造一个 >= 10 条规则的合法 geosite-private 变更包，触发真实更新提交
        ByteArrayOutputStream modPrivPayload = new ByteArrayOutputStream();
        modPrivPayload.write(1); modPrivPayload.write(0); modPrivPayload.write(3); modPrivPayload.write(12);
        for (int k = 0; k < 12; k++) {
            byte[] kw = ("privk" + k).getBytes(StandardCharsets.UTF_8);
            modPrivPayload.write(kw.length);
            modPrivPayload.write(kw);
        }
        modPrivPayload.write(0xFF); modPrivPayload.write(0);
        ByteArrayOutputStream modPrivSrs = new ByteArrayOutputStream();
        modPrivSrs.write('S'); modPrivSrs.write('R'); modPrivSrs.write('S'); modPrivSrs.write(2);
        try (java.util.zip.DeflaterOutputStream def = new java.util.zip.DeflaterOutputStream(modPrivSrs)) {
            def.write(modPrivPayload.toByteArray());
        }
        urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + newCommit + "/" + rels[0], modPrivSrs.toByteArray());

        ProxyRulesStore.PendingSrsBundle directUpdated = store.downloadDirectMetaBundle();
        check(directUpdated != null && newCommit.equals(directUpdated.sourceCommit), "直连镜像检测到新规则集并产出 PendingSrsBundle");
        check(store.commitSrsBundle(directUpdated), "直连拉取的规则提交成功");
        check(store.statusLine().contains("云端 Mihomo Geo") && !store.statusLine().contains("上游观察"),
                "提交后状态为云端 Mihomo Geo 且无上游观察行");

        // 相同 commit 再次检测应零文件下载短路返回 null
        physicalCalls = activeCalls = 0;
        check(store.downloadDirectMetaBundle() == null, "相同 commit 短路返回 null");
        check(physicalCalls == 1 && activeCalls == 0, "仅探测 1 次 refs 即短路，零 .srs 下载");

        // 7. 验证中途下载失败不残留任何新 .srs 或暂存目录
        File srsDir = filesDir.resolve("rules/srs").toFile();
        Set<String> beforeFailureFiles = listDirNames(srsDir);
        String failCommit = "abcdef1234567890abcdef1234567890abcdef12";
        urlPayloads.put("https://github.com/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack",
                ("001e# service=git-upload-pack\n00000040" + failCommit + " refs/heads/sing\n").getBytes(StandardCharsets.UTF_8));
        byte[] freshPriv = buildKeywordSrs("failpriv", 15);
        urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + failCommit + "/" + rels[0], freshPriv);
        urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + failCommit + "/" + rels[1], "CORRUPT".getBytes(StandardCharsets.UTF_8));
        urlPayloads.put("https://fastly.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + failCommit + "/" + rels[1], "CORRUPT".getBytes(StandardCharsets.UTF_8));
        urlPayloads.put("https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/" + failCommit + "/" + rels[1], "CORRUPT".getBytes(StandardCharsets.UTF_8));
        rejects(() -> store.downloadDirectMetaBundle(), "中途分包损坏必须失败");
        check(beforeFailureFiles.equals(listDirNames(srsDir)), "中途下载失败后 files/rules/srs/ 不得新增孤立文件或暂存目录");

        // 8. 验证内核校验回调拒绝后不残留新 .srs 或暂存目录
        String rejectCommit = "2234567890abcdef1234567890abcdef12345678";
        urlPayloads.put("https://github.com/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack",
                ("001e# service=git-upload-pack\n00000040" + rejectCommit + " refs/heads/sing\n").getBytes(StandardCharsets.UTF_8));
        byte[] rejectPriv = buildKeywordSrs("rejpriv", 16);
        urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + rejectCommit + "/" + rels[0], rejectPriv);
        for (int i = 1; i < srcFiles.length(); i++) {
            JSONObject item = srcFiles.getJSONObject(i);
            byte[] srsBytes = Files.readAllBytes(assetsRules.resolve(item.getString("file")));
            urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + rejectCommit + "/" + rels[i], srsBytes);
        }
        Set<String> beforeRejectFiles = listDirNames(srsDir);
        ProxyRulesStore.PendingSrsBundle rejectedPending = store.downloadDirectMetaBundle();
        check(rejectedPending != null, "新 commit 应产出待提交包");
        check(!store.commitSrsBundle(rejectedPending, (r, d) -> false), "内核校验拒绝必须阻止提交");
        check(beforeRejectFiles.equals(listDirNames(srsDir)), "内核拒绝后 files/rules/srs/ 不得新增孤立文件或暂存目录");

        // 9. 验证 commitSrsBundle 失败时完整回滚所有 V2 与旧版键（含 KEY_V2_COMMIT）且不留新 .srs
        prefs.edit()
                .putString("rules_upstream_summary", "legacy-upstream")
                .putString("rules_sha256", "a".repeat(64))
                .putLong("rules_updated_at", 123456789L)
                .putInt("rules_entry_count", 777)
                .commit();
        Map<String, Object> snapshotBeforeFail = new HashMap<>(prefs.data);
        Set<String> filesBeforeCommitFail = listDirNames(srsDir);
        ProxyRulesStore.PendingSrsBundle failCommitPending = store.downloadDirectMetaBundle();
        check(failCommitPending != null, "再次下载产出待提交包");
        prefs.failNextCommit = true;
        check(!store.commitSrsBundle(failCommitPending), "模拟 commit() 返回 false 时 commitSrsBundle 返回 false");
        check(snapshotBeforeFail.equals(prefs.data), "commit 失败后所有 V2 键（含 KEY_V2_COMMIT）与旧版键必须完整回滚");
        check(filesBeforeCommitFail.equals(listDirNames(srsDir)), "commit 失败后不得残留新晋升 .srs 或暂存目录");

        // 10. 验证增强广告 .srs 下载走暂存 + 内核校验回调，拒绝时不修改 KEY_DNS_ADS_SHA
        byte[] adsV1 = buildKeywordSrs("adsv1k", 520);
        String adsV1Sha = ProxyRules.sha256Hex(adsV1);
        urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + rejectCommit + "/geo/geosite/category-ads-all.srs", adsV1);
        Set<String> beforeAdsReject = listDirNames(srsDir);
        rejects(() -> store.downloadAdsRuleSet((r, d) -> false), "内核拒绝广告增强包时必须抛出异常");
        check(prefs.getString("dns_filter_ads_sha", "").isEmpty(), "内核拒绝广告增强包不得写入 KEY_DNS_ADS_SHA");
        check(!store.hasAdsRuleSet(), "内核拒绝后 hasAdsRuleSet 仍为 false");
        check(beforeAdsReject.equals(listDirNames(srsDir)), "广告增强包被拒后不得残留孤立文件或暂存目录");

        int adsCount = store.downloadAdsRuleSet((r, d) ->
                r != null && d != null && d.enabled && d.hasRuleSet() && new File(d.blockRuleSetPath).isFile());
        check(adsCount == 520, "通过内核校验后广告增强包成功提交");
        check(adsV1Sha.equals(prefs.getString("dns_filter_ads_sha", "")), "KEY_DNS_ADS_SHA 更新为新哈希");
        check(store.hasAdsRuleSet() && adsV1Sha.equals(store.getActiveAdsSha256()), "广告增强包状态健康且指纹匹配");

        byte[] adsV2 = buildKeywordSrs("adsv2k", 530);
        urlPayloads.put("https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@" + rejectCommit + "/geo/geosite/category-ads-all.srs", adsV2);
        Set<String> beforeAdsV2Reject = listDirNames(srsDir);
        rejects(() -> store.downloadAdsRuleSet((r, d) -> false), "新版广告包被内核拒绝必须抛错");
        check(adsV1Sha.equals(prefs.getString("dns_filter_ads_sha", "")), "新版广告包被拒后保留原 KEY_DNS_ADS_SHA");
        check(beforeAdsV2Reject.equals(listDirNames(srsDir)), "新版广告包被拒后不留孤立文件");

        // 11. 验证活动云端 .srs 文件被截断后 statusLine 回落内置，且同 commit 仍自动重下自愈
        urlPayloads.put("https://github.com/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack",
                ("001e# service=git-upload-pack\n00000040" + newCommit + " refs/heads/sing\n").getBytes(StandardCharsets.UTF_8));
        String activePrivSha = new JSONObject(prefs.getString("rules_v2_files", "{}")).getString(ProxyRules.TAG_GEOSITE_PRIVATE);
        File activePrivFile = new File(srsDir, activePrivSha + ".srs");
        check(activePrivFile.isFile(), "活动云端 geosite-private.srs 存在");
        Files.write(activePrivFile.toPath(), new byte[]{'S', 'R', 'S', 2, 0, 1, 2, 3, 4, 5});
        ProxyRules fallbackAfterCorrupt = store.load();
        check(fallbackAfterCorrupt.isBuiltIn(), "损坏云端 .srs 后 load() 必须回落随包内置规则");
        check(store.statusLine().contains("随包"), "损坏校验后 statusLine() 必须反映内置兜底");

        ProxyRulesStore.PendingSrsBundle repaired = store.downloadDirectMetaBundle();
        check(repaired != null, "文件损坏时即使 latestCommit == activeCommit 也必须绕过短路并重新拉取");
        check(store.commitSrsBundle(repaired), "修复后的云端规则提交成功");
        ProxyRules healed = store.load();
        check(!healed.isBuiltIn(), "自愈后 load() 恢复云端 V2 规则");
        check(store.statusLine().contains("云端"), "自愈后 statusLine() 恢复显示云端规则");
    }

    static Set<String> listDirNames(File dir) {
        Set<String> out = new TreeSet<>();
        File[] list = dir.listFiles();
        if (list != null) {
            for (File f : list) out.add(f.getName());
        }
        return out;
    }

    static byte[] buildKeywordSrs(String prefix, int count) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(1); // ruleCount = 1
        payload.write(0); // RULE_TYPE_DEFAULT
        payload.write(3); // ITEM_DOMAIN_KEYWORD
        writeUvarint(payload, count);
        for (int k = 0; k < count; k++) {
            byte[] kw = (prefix + k).getBytes(StandardCharsets.UTF_8);
            writeUvarint(payload, kw.length);
            payload.write(kw);
        }
        payload.write(0xFF); // ITEM_FINAL
        payload.write(0);    // invert = false
        ByteArrayOutputStream srs = new ByteArrayOutputStream();
        srs.write('S'); srs.write('R'); srs.write('S'); srs.write(2);
        try (java.util.zip.DeflaterOutputStream def = new java.util.zip.DeflaterOutputStream(srs)) {
            def.write(payload.toByteArray());
        }
        return srs.toByteArray();
    }

    static void writeUvarint(ByteArrayOutputStream out, int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    public static void main(String[]args)throws Exception{
        Path repoRoot = Paths.get(args[0]);
        Path sandboxDir = Files.createTempDirectory("transport-sandbox-");
        Context context = new Context(){
            public <T>T getSystemService(Class<T>type){return type.cast(manager);}
            public SharedPreferences getSharedPreferences(String n, int m){throw new UnsupportedOperationException();}
            public File getFilesDir(){return sandboxDir.toFile();}
            public AssetManager getAssets(){return new AssetManager();}
        };
        URL.setURLStreamHandlerFactory(protocol->"https".equals(protocol)?new URLStreamHandler(){
            protected URLConnection openConnection(URL u)throws IOException{activeCalls++;
                if(scenario.equals("both-reset"))throw new SocketException("Connection reset");
                return connection(u);
            }
        }:null);
        ProxyRulesStore store=new ProxyRulesStore(context);
        reset("ok");check(store.fetchManifest(HUB).getBoolean("ok"),"manifest decoded");
        check(physicalCalls==1&&activeCalls==0,"physical network first, VPN not selected");
        reset("reset");check(store.fetchManifest(HUB).getBoolean("ok"),"reset recovers via active network");
        check(physicalCalls==1&&activeCalls==1,"exactly one fresh fallback");
        reset("both-reset");rejects(()->store.fetchManifest(HUB),"persistent reset must fail");
        check(physicalCalls==1&&activeCalls==1,"persistent reset is bounded");
        reset("ok");location="https://evil.example/api/check-update";
        rejects(()->store.fetchManifest(HUB),"cross origin redirect refused");
        check(activeCalls==0,"security rejection is not retried");
        reset("ok");location=HUB;rejects(()->store.fetchManifest(HUB),"redirect loop bounded");
        check(physicalCalls==6&&activeCalls==0,"redirect budget maintained");
        reset("ok");rejects(()->store.fetchManifest("http://hub.example/api/check-update"),"plaintext refused");
        check(physicalCalls==0&&activeCalls==0,"plaintext never reaches network");
        reset("ok");body="{\"schemaVersion\":1,\"rules\":{\"direct\":{\"domain_suffix\":[\"baidu.com\"]},\"proxy\":{}}}".getBytes(StandardCharsets.UTF_8);
        String sha=ProxyRules.sha256Hex(body),url="https://hub.example/rules/"+sha+".json";
        check(store.download(HUB,url,sha,body.length,1).rules.directSuffix.contains("baidu.com"),"verified rules decode");
        int length=body.length;
        rejects(()->store.download(HUB,url,sha,length+1,1),"wrong length rejected");
        String wrong="0".repeat(64);
        rejects(()->store.download(HUB,"https://hub.example/rules/"+wrong+".json",wrong,length,1),"wrong digest rejected");
        reset("partial-reset");rejects(()->store.fetchManifest(HUB),"partial reset never accepted as data");
        check(physicalCalls==1&&activeCalls==1,"partial reset retries only once");
        reset("ok");body=new byte[ProxyRules.MAX_BYTES+1];
        rejects(()->store.fetchManifest(HUB),"oversized payload rejected");
        check(activeCalls==0,"size rejection is not retried");

        testV2SrsDownloadAndFallback(repoRoot, sandboxDir);
        System.out.println("Cloud transport self-test passed ("+checks+" checks)");
    }
}
'''
}


def ensure_org_json():
    """若暂存目录缺少 org.json.jar，自动从本地 Gradle 缓存补齐。"""
    if JSON.is_file():
        return
    JSON.parent.mkdir(parents=True, exist_ok=True)
    candidates = []
    if os.environ.get('GRADLE_USER_HOME'):
        candidates.append(pathlib.Path(os.environ['GRADLE_USER_HOME']))
    candidates.extend([pathlib.Path('F:/.caches/gradle'), pathlib.Path.home() / '.gradle'])
    for base in candidates:
        root = base / 'caches/modules-2/files-2.1/org.json/json'
        if root.is_dir():
            jars = sorted(root.rglob('json-*.jar'))
            if jars:
                shutil.copy2(jars[-1], JSON)
                return
    raise SystemExit('缺少测试依赖 org.json.jar，且未在 Gradle 缓存中找到')


def main():
    ensure_org_json()
    OUT.mkdir(parents=True, exist_ok=True)
    sources = []
    for name, text in SOURCES.items():
        path = OUT / 'src' / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
        sources.append(str(path))
    classes = OUT / 'classes'
    classes.mkdir(exist_ok=True)
    source_dir = ROOT / 'app/src/main/java/cn/xianhua/pocketkit/proxy'
    exe = '.exe' if os.name == 'nt' else ''
    cp = os.pathsep.join([str(JSON), str(ANDROID)])
    subprocess.run([str(JDK / f'bin/javac{exe}'), '-encoding', 'UTF-8', '-cp', cp,
                    '-d', str(classes), *sources,
                    str(source_dir / 'SrsRuleSet.java'),
                    str(source_dir / 'ProxyRules.java'),
                    str(source_dir / 'ProxyRulesStore.java')], check=True)
    subprocess.run([str(JDK / f'bin/java{exe}'), '-Dfile.encoding=UTF-8',
                    '-Djava.io.tmpdir=' + str(OUT),
                    '-cp', os.pathsep.join([str(classes), cp]),
                    'cn.xianhua.pocketkit.proxy.CloudTransportSelfTest', str(ROOT)], check=True)


if __name__ == '__main__':
    main()
