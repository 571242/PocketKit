package cn.xianhua.pocketkit.vault;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Zero-knowledge GitHub Contents API sync transport over OkHttp for private repositories.
 *
 * <p>Uses {@code GET /repos/{owner}/{repo}/contents/{path}?ref={branch}} and
 * {@code PUT /repos/{owner}/{repo}/contents/{path}} with Base64-encoded encrypted {@code PKV1}
 * bytes only. Validates {@link Pkv1Envelope#inspectHeader(byte[])} before any upload so
 * plaintext secrets can never be committed to GitHub.
 */
public final class GitHubVaultSyncTransport implements VaultSyncTransport {

    public static final String DEFAULT_API_BASE_URL = "https://api.github.com";
    public static final String DEFAULT_BRANCH = "main";
    public static final String DEFAULT_COMMIT_MESSAGE = "Sync encrypted PocketKit PKV1 vault";

    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient http;
    private final String apiBaseUrl;
    private final String owner;
    private final String repo;
    private final String filePath;
    private final String branch;
    private final String token;
    private final String commitMessage;

    public GitHubVaultSyncTransport(
            String owner,
            String repo,
            String filePath,
            String branch,
            String personalAccessToken) {
        this(defaultClient(), DEFAULT_API_BASE_URL, owner, repo, filePath, branch, personalAccessToken, DEFAULT_COMMIT_MESSAGE);
    }

    public GitHubVaultSyncTransport(
            OkHttpClient http,
            String apiBaseUrl,
            String owner,
            String repo,
            String filePath,
            String branch,
            String personalAccessToken,
            String commitMessage) {
        this.http = Objects.requireNonNull(http, "http");
        this.apiBaseUrl = trimTrailingSlash(requireNonEmpty(apiBaseUrl, "apiBaseUrl"));
        this.owner = requireNonEmpty(owner, "owner");
        this.repo = requireNonEmpty(repo, "repo");
        this.filePath = trimLeadingSlash(requireNonEmpty(filePath, "filePath"));
        this.branch = (branch == null || branch.trim().isEmpty()) ? DEFAULT_BRANCH : branch.trim();
        this.token = requireNonEmpty(personalAccessToken, "personalAccessToken");
        this.commitMessage = (commitMessage == null || commitMessage.trim().isEmpty())
                ? DEFAULT_COMMIT_MESSAGE : commitMessage.trim();
    }

    private static OkHttpClient defaultClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followSslRedirects(false)
                .addInterceptor(HttpsOnlyInterceptor.INSTANCE)
                .addNetworkInterceptor(HttpsOnlyInterceptor.INSTANCE)
                .build();
    }

    @Override
    public RemoteSnapshot download() throws VaultException {
        String url = contentsUrl() + "?ref=" + encodeSegment(branch);
        Request request = baseRequestBuilder(url).get().build();
        try (Response response = http.newCall(request).execute()) {
            int code = response.code();
            if (code == 404) {
                return RemoteSnapshot.notFound();
            }
            if (code == 401 || code == 403) {
                throw new VaultException(VaultException.ErrorCode.SYNC_AUTH_FAILED, "GitHub authentication failed");
            }
            if (code < 200 || code >= 300) {
                throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "GitHub download failed with HTTP " + code);
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "GitHub download returned empty body");
            }
            String jsonStr = body.string();
            JSONObject obj = new JSONObject(jsonStr);
            String sha = obj.optString("sha", "");
            String encodedContent = obj.optString("content", "");
            if (encodedContent.isEmpty()) {
                throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "GitHub contents payload missing content");
            }
            byte[] decoded = Base64.getMimeDecoder().decode(encodedContent);
            if (decoded.length > Pkv1Envelope.MAX_ENVELOPE_BYTES) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Remote vault exceeds maximum allowed size");
            }
            Pkv1Envelope.inspectHeader(decoded);
            return RemoteSnapshot.of(decoded, sha.isEmpty() ? null : sha);
        } catch (VaultException ex) {
            throw ex;
        } catch (IllegalArgumentException | JSONException ex) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Failed to parse GitHub contents response");
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "GitHub download network error");
        }
    }

    @Override
    public RemoteSnapshot upload(byte[] pkv1Bytes, String expectedSha) throws VaultException {
        // Hard zero-knowledge guard: refuse to upload anything that is not a valid PKV1 envelope.
        Pkv1Envelope.inspectHeader(pkv1Bytes);

        String payloadJson;
        try {
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("message", commitMessage);
            bodyObj.put("content", Base64.getEncoder().encodeToString(pkv1Bytes));
            bodyObj.put("branch", branch);
            if (expectedSha != null && !expectedSha.isEmpty()) {
                bodyObj.put("sha", expectedSha);
            }
            payloadJson = bodyObj.toString();
        } catch (JSONException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to build GitHub upload payload");
        }

        Request request = baseRequestBuilder(contentsUrl())
                .put(RequestBody.create(payloadJson, JSON_MEDIA_TYPE))
                .build();
        try (Response response = http.newCall(request).execute()) {
            int code = response.code();
            if (code == 401 || code == 403) {
                throw new VaultException(VaultException.ErrorCode.SYNC_AUTH_FAILED, "GitHub authentication failed");
            }
            if (code == 409 || code == 422) {
                throw new VaultException(VaultException.ErrorCode.SYNC_CONFLICT, "GitHub remote vault changed concurrently");
            }
            if (code < 200 || code >= 300) {
                throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "GitHub upload failed with HTTP " + code);
            }
            String newSha = expectedSha;
            ResponseBody respBody = response.body();
            if (respBody != null) {
                String respStr = respBody.string();
                if (!respStr.isEmpty()) {
                    JSONObject respObj = new JSONObject(respStr);
                    JSONObject contentObj = respObj.optJSONObject("content");
                    if (contentObj != null) {
                        String parsedSha = contentObj.optString("sha", "");
                        if (!parsedSha.isEmpty()) {
                            newSha = parsedSha;
                        }
                    }
                }
            }
            return RemoteSnapshot.of(pkv1Bytes, newSha);
        } catch (VaultException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Failed to parse GitHub upload response");
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "GitHub upload network error");
        }
    }

    private Request.Builder baseRequestBuilder(String url) {
        return new Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28");
    }

    private String contentsUrl() {
        StringBuilder sb = new StringBuilder();
        sb.append(apiBaseUrl)
                .append("/repos/")
                .append(encodeSegment(owner))
                .append("/")
                .append(encodeSegment(repo))
                .append("/contents/");
        String[] parts = filePath.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(encodeSegment(parts[i]));
        }
        return sb.toString();
    }

    static String encodeSegment(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20");
        } catch (UnsupportedEncodingException ex) {
            throw new AssertionError("UTF-8 must be supported", ex);
        }
    }

    private static String requireNonEmpty(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return value.trim();
    }

    private static String trimTrailingSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String trimLeadingSlash(String value) {
        int start = 0;
        while (start < value.length() && value.charAt(start) == '/') {
            start++;
        }
        return value.substring(start);
    }
}
