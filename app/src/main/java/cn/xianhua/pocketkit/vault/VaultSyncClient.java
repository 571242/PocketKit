package cn.xianhua.pocketkit.vault;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Zero-knowledge encrypted vault sync transport over OkHttp (WebDAV and GitHub Contents API).
 *
 * <p>Only opaque encrypted {@code PKV1} envelope bytes ever leave the device. Credentials and
 * tokens are supplied per operation and never written to disk or logged.
 */
public final class VaultSyncClient {

    private static final MediaType OCTET_STREAM = MediaType.parse("application/octet-stream");
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient http;

    public VaultSyncClient() {
        this(new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build());
    }

    public VaultSyncClient(OkHttpClient http) {
        this.http = http;
    }

    public void uploadWebDav(String fullFileUrl, String username, String password, byte[] encryptedPkv1) throws IOException {
        validateEncryptedBytes(encryptedPkv1);
        String url = requireHttpsOrHttpUrl(fullFileUrl);
        Request.Builder rb = new Request.Builder()
                .url(url)
                .put(RequestBody.create(encryptedPkv1, OCTET_STREAM));
        if (username != null && !username.isEmpty()) {
            rb.header("Authorization", Credentials.basic(username, password == null ? "" : password, StandardCharsets.UTF_8));
        }
        try (Response resp = http.newCall(rb.build()).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("WebDAV 上传失败：HTTP " + resp.code());
            }
        }
    }

    public byte[] downloadWebDav(String fullFileUrl, String username, String password) throws IOException {
        String url = requireHttpsOrHttpUrl(fullFileUrl);
        Request.Builder rb = new Request.Builder().url(url).get();
        if (username != null && !username.isEmpty()) {
            rb.header("Authorization", Credentials.basic(username, password == null ? "" : password, StandardCharsets.UTF_8));
        }
        try (Response resp = http.newCall(rb.build()).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("WebDAV 下载失败：HTTP " + resp.code());
            }
            ResponseBody body = resp.body();
            if (body == null) {
                throw new IOException("WebDAV 返回空内容");
            }
            byte[] bytes = body.bytes();
            validateEncryptedBytes(bytes);
            return bytes;
        }
    }

    public void uploadGitHub(
            String ownerRepo,
            String branch,
            String filePath,
            String personalAccessToken,
            byte[] encryptedPkv1) throws IOException {
        validateEncryptedBytes(encryptedPkv1);
        String apiUrl = buildGitHubContentsUrl(ownerRepo, filePath);
        String safeBranch = (branch == null || branch.trim().isEmpty()) ? "main" : branch.trim();
        if (personalAccessToken == null || personalAccessToken.trim().isEmpty()) {
            throw new IOException("请填写 GitHub Personal Access Token");
        }
        String token = personalAccessToken.trim();

        // Fetch existing SHA if the encrypted file already exists so GitHub accepts the update.
        String existingSha = fetchGitHubFileSha(apiUrl, safeBranch, token);
        try {
            JSONObject payload = new JSONObject();
            payload.put("message", "chore(vault): sync encrypted PKV1 vault");
            payload.put("content", Base64.getEncoder().encodeToString(encryptedPkv1));
            payload.put("branch", safeBranch);
            if (existingSha != null && !existingSha.isEmpty()) {
                payload.put("sha", existingSha);
            }
            Request req = new Request.Builder()
                    .url(apiUrl)
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .put(RequestBody.create(payload.toString(), JSON_MEDIA))
                    .build();
            try (Response resp = http.newCall(req).execute()) {
                if (!resp.isSuccessful()) {
                    throw new IOException("GitHub 上传失败：HTTP " + resp.code());
                }
            }
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("构造 GitHub 上传请求失败");
        }
    }

    public byte[] downloadGitHub(
            String ownerRepo,
            String branch,
            String filePath,
            String personalAccessToken) throws IOException {
        String apiUrl = buildGitHubContentsUrl(ownerRepo, filePath);
        String safeBranch = (branch == null || branch.trim().isEmpty()) ? "main" : branch.trim();
        Request.Builder rb = new Request.Builder()
                .url(apiUrl + "?ref=" + safeBranch)
                .header("Accept", "application/vnd.github.raw+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .get();
        if (personalAccessToken != null && !personalAccessToken.trim().isEmpty()) {
            rb.header("Authorization", "Bearer " + personalAccessToken.trim());
        }
        try (Response resp = http.newCall(rb.build()).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("GitHub 下载失败：HTTP " + resp.code());
            }
            ResponseBody body = resp.body();
            if (body == null) {
                throw new IOException("GitHub 返回空内容");
            }
            byte[] bytes = body.bytes();
            validateEncryptedBytes(bytes);
            return bytes;
        }
    }

    private String fetchGitHubFileSha(String apiUrl, String branch, String token) throws IOException {
        Request req = new Request.Builder()
                .url(apiUrl + "?ref=" + branch)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .get()
                .build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.code() == 404) {
                return null;
            }
            if (!resp.isSuccessful()) {
                throw new IOException("GitHub 查询远端文件失败：HTTP " + resp.code());
            }
            ResponseBody body = resp.body();
            if (body == null) {
                return null;
            }
            JSONObject obj = new JSONObject(body.string());
            return obj.optString("sha", null);
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("解析 GitHub 元数据失败");
        }
    }

    static String buildGitHubContentsUrl(String ownerRepo, String filePath) throws IOException {
        String repo = ownerRepo == null ? "" : ownerRepo.trim();
        if (!repo.matches("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")) {
            throw new IOException("仓库格式应为 owner/repo");
        }
        String path = filePath == null ? "" : filePath.trim();
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.isEmpty() || path.contains("..")) {
            throw new IOException("远端文件路径无效");
        }
        return "https://api.github.com/repos/" + repo + "/contents/" + path;
    }

    private static String requireHttpsOrHttpUrl(String rawUrl) throws IOException {
        String url = rawUrl == null ? "" : rawUrl.trim();
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            throw new IOException("WebDAV 地址需以 https:// 或 http:// 开头");
        }
        return url;
    }

    private static void validateEncryptedBytes(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("密文数据为空");
        }
        // Validate PKV1 envelope header so plaintext is never accidentally uploaded or accepted.
        Pkv1Envelope.inspectHeader(bytes);
    }
}
