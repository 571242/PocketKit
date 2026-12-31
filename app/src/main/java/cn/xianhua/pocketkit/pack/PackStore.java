package cn.xianhua.pocketkit.pack;

import android.content.Context;
import cn.xianhua.pocketkit.pack.api.PackManifest;
import cn.xianhua.pocketkit.pack.api.PackValidationException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 管理应用私有目录下已安装 `.apk` 插件包的本地索引（{@code files/packs/installed-packs.json}）。
 *
 * <p>不修改系统包管理器或宿主 {@code AndroidManifest.xml}，仅在应用私有空间记录已通过签名与摘要
 * 校验的插件包位置、期望 SHA-256 及清单元数据。
 */
public final class PackStore {
    public static final class InstalledPackRecord {
        public final String packId;
        public final String apkPath;
        public final String sha256Hex;
        public final PackManifest manifest;

        public InstalledPackRecord(String packId, String apkPath, String sha256Hex, PackManifest manifest) {
            this.packId = packId;
            this.apkPath = apkPath;
            this.sha256Hex = sha256Hex;
            this.manifest = manifest;
        }
    }

    public static final class ToolLookup {
        public final InstalledPackRecord pack;
        public final PackManifest.ToolDescriptor tool;

        public ToolLookup(InstalledPackRecord pack, PackManifest.ToolDescriptor tool) {
            this.pack = pack;
            this.tool = tool;
        }
    }

    private final File packsDir;
    private final File indexFile;

    public PackStore(Context context) {
        this(new File(context.getFilesDir(), "packs"));
    }

    public PackStore(File packsDir) {
        this.packsDir = packsDir;
        this.indexFile = new File(packsDir, "installed-packs.json");
    }

    /**
     * 将已校验的插件 `.apk` 复制到应用私有存储并登记到索引文件。
     */
    public synchronized InstalledPackRecord installVerified(PackVerifier.VerifiedPack verified) throws IOException, JSONException {
        if (!packsDir.isDirectory() && !packsDir.mkdirs()) {
            throw new IOException("无法创建插件存储目录：" + packsDir.getAbsolutePath());
        }
        String safePackId = verified.manifest.packId.replaceAll("[^a-zA-Z0-9._-]", "_");
        File storedApk = new File(packsDir, safePackId + ".apk");
        File tempApk = new File(packsDir, safePackId + ".apk.tmp." + System.nanoTime());
        try {
            copyFile(verified.apkFile, tempApk);
            if (storedApk.exists() && !storedApk.delete()) {
                throw new IOException("无法覆盖旧版插件文件：" + storedApk.getAbsolutePath());
            }
            if (!tempApk.renameTo(storedApk)) {
                throw new IOException("无法保存插件文件：" + storedApk.getAbsolutePath());
            }
        } finally {
            if (tempApk.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tempApk.delete();
            }
        }

        Map<String, InstalledPackRecord> all = loadMap();
        InstalledPackRecord record = new InstalledPackRecord(
                verified.manifest.packId,
                storedApk.getAbsolutePath(),
                verified.sha256Hex,
                verified.manifest);
        all.put(record.packId, record);
        saveMap(all);
        return record;
    }

    public synchronized boolean remove(String packId) throws IOException, JSONException {
        Map<String, InstalledPackRecord> all = loadMap();
        InstalledPackRecord removed = all.remove(packId);
        if (removed == null) return false;
        File apk = new File(removed.apkPath);
        if (apk.exists()) {
            //noinspection ResultOfMethodCallIgnored
            apk.delete();
        }
        saveMap(all);
        return true;
    }

    public synchronized List<InstalledPackRecord> listInstalled() {
        return Collections.unmodifiableList(new ArrayList<>(loadMap().values()));
    }

    public synchronized ToolLookup findTool(String toolId) {
        if (toolId == null || toolId.isEmpty()) return null;
        for (InstalledPackRecord record : loadMap().values()) {
            PackManifest.ToolDescriptor descriptor = record.manifest.findTool(toolId);
            if (descriptor != null) {
                return new ToolLookup(record, descriptor);
            }
        }
        return null;
    }

    private Map<String, InstalledPackRecord> loadMap() {
        Map<String, InstalledPackRecord> result = new LinkedHashMap<>();
        if (!indexFile.isFile()) return result;
        try {
            String raw = readText(indexFile);
            if (raw.trim().isEmpty()) return result;
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String packId = item.optString("packId", "").trim();
                String apkPath = item.optString("apkPath", "").trim();
                String sha256 = item.optString("sha256", "").trim();
                String manifestJson = item.optString("manifestJson", "");
                if (packId.isEmpty() || apkPath.isEmpty() || sha256.isEmpty() || manifestJson.isEmpty()) {
                    continue;
                }
                if (!new File(apkPath).isFile()) {
                    continue;
                }
                try {
                    PackManifest manifest = PackManifest.parse(manifestJson);
                    result.put(packId, new InstalledPackRecord(packId, apkPath, sha256, manifest));
                } catch (PackValidationException ignored) {
                    // 跳过损坏记录，保持 fail-closed 且不影响其他已安装插件与内置工具。
                }
            }
        } catch (IOException | JSONException ignored) {
            return result;
        }
        return result;
    }

    private void saveMap(Map<String, InstalledPackRecord> records) throws IOException, JSONException {
        if (!packsDir.isDirectory() && !packsDir.mkdirs()) {
            throw new IOException("无法创建插件存储目录：" + packsDir.getAbsolutePath());
        }
        JSONArray array = new JSONArray();
        for (InstalledPackRecord record : records.values()) {
            JSONObject item = new JSONObject();
            item.put("packId", record.packId);
            item.put("apkPath", record.apkPath);
            item.put("sha256", record.sha256Hex);
            item.put("manifestJson", record.manifest.toJsonString());
            array.put(item);
        }
        File temp = new File(packsDir, "installed-packs.json.tmp." + System.nanoTime());
        try (OutputStream out = new FileOutputStream(temp)) {
            out.write(array.toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        if (indexFile.exists() && !indexFile.delete()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            throw new IOException("无法更新插件索引文件。");
        }
        if (!temp.renameTo(indexFile)) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            throw new IOException("无法提交插件索引文件。");
        }
    }

    private static String readText(File file) throws IOException {
        byte[] bytes = new byte[(int) Math.min(file.length(), 2 * 1024 * 1024)];
        int offset = 0;
        try (InputStream in = new FileInputStream(file)) {
            int read;
            while (offset < bytes.length && (read = in.read(bytes, offset, bytes.length - offset)) != -1) {
                offset += read;
            }
        }
        return new String(bytes, 0, offset, StandardCharsets.UTF_8);
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
            out.flush();
        }
    }
}
