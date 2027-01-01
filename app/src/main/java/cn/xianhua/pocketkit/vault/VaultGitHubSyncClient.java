package cn.xianhua.pocketkit.vault;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Pure Java 17 zero-knowledge GitHub REST Contents API client for encrypted {@code PKV1} vaults.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Uses only the bundled OkHttp 4.12.0 dependency with explicit timeouts matching {@code WebDavClient}.</li>
 *   <li>Sends requests exclusively to {@code https://api.github.com} over TLS and disables automatic
 *       redirects ({@code followRedirects(false)}, {@code followSslRedirects(false)}) so the
 *       {@code Authorization} header can never leak across hosts.</li>
 *   <li>Verifies {@code GET /repos/{owner}/{repo}} reports {@code "private": true} before any {@code PUT}.</li>
 *   <li>Validates {@code PKV1} header magic via {@link Pkv1Envelope#inspectHeader(byte[])} before any
 *       upload and after any download so plaintext vault data is never transmitted.</li>
 *   <li>Never logs the PAT, {@code Authorization} header, request bodies, or decrypted vault content,
 *       and scrubs any secret tokens from exception messages.</li>
 * </ul>
 */
public final class VaultGitHubSyncClient {

    public static final String API_SCHEME = "https";
    public static final String API_HOST = "api.github.com";
    public static final String API_VERSION = "2022-11-28";
    public static final String MEDIA_TYPE_JSON = "application/vnd.github+json";
    public static final String MEDIA_TYPE_RAW = "application/vnd.github.raw+json";
    public static final String USER_AGENT = "PocketKit-VaultSync";

    /** GitHub Contents API JSON endpoint inline-content limit (1 MiB). */
    public static final int CONTENTS_JSON_MAX_BYTES = 1024 * 1024;

    /**
     * Threshold above which a non-fatal warning is attached to {@link SyncPushResult} because
     * the Base64-encoded ciphertext is approaching Contents API / envelope upload limits.
     */
    public static final int DEFAULT_UPLOAD_WARNING_BYTES = 10 * 1024 * 1024;

    public static final int DEFAULT_COMMITS_PER_PAGE = 30;
    public static final int MAX_COMMITS_PER_PAGE = 100;

    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");
    private static final DateTimeFormatter BACKUP_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final OkHttpClient httpClient;
    private final int uploadWarningBytes;

    public VaultGitHubSyncClient() {
        this(buildDefaultClient(null), DEFAULT_UPLOAD_WARNING_BYTES);
    }

    /** Package-private constructor for deterministic unit tests with a mocked OkHttp transport interceptor. */
    VaultGitHubSyncClient(Interceptor testTransportInterceptor) {
        this(buildDefaultClient(testTransportInterceptor), DEFAULT_UPLOAD_WARNING_BYTES);
    }

    VaultGitHubSyncClient(Interceptor testTransportInterceptor, int uploadWarningBytes) {
        this(buildDefaultClient(testTransportInterceptor), uploadWarningBytes);
    }

    private VaultGitHubSyncClient(OkHttpClient httpClient, int uploadWarningBytes) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.uploadWarningBytes = Math.max(1, uploadWarningBytes);
    }

    private static OkHttpClient buildDefaultClient(Interceptor testTransportInterceptor) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(HttpsOnlyInterceptor.INSTANCE)
                .addNetworkInterceptor(HttpsOnlyInterceptor.INSTANCE)
                .addInterceptor(VaultGitHubSyncClient::enforceGitHubApiHost);
        if (testTransportInterceptor != null) {
            builder.addInterceptor(testTransportInterceptor);
        }
        return builder.build();
    }

    private static Response enforceGitHubApiHost(Interceptor.Chain chain) throws IOException {
        Request request = chain.request();
        HttpUrl url = request.url();
        if (!API_SCHEME.equalsIgnoreCase(url.scheme()) || !API_HOST.equalsIgnoreCase(url.host())) {
            throw new VaultSyncException(
                    VaultSyncException.ErrorCode.INVALID_CONFIG,
                    "Refused to send GitHub sync request to non-GitHub endpoint");
        }
        return chain.proceed(request);
    }

    /** Repository metadata returned by the pre-flight privacy check. */
    public static final class RepositoryStatus {
        public final String repository;
        public final boolean isPrivate;
        public final String defaultBranch;

        public RepositoryStatus(String repository, boolean isPrivate, String defaultBranch) {
            this.repository = repository;
            this.isPrivate = isPrivate;
            this.defaultBranch = defaultBranch == null ? "" : defaultBranch;
        }
    }

    /** Encrypted vault ciphertext downloaded from GitHub together with its blob SHA. */
    public static final class RemoteVaultFile {
        private final byte[] ciphertext;
        public final String blobSha;
        public final String path;
        public final int sizeBytes;
        public final boolean fetchedViaRawMediaType;

        public RemoteVaultFile(
                byte[] ciphertext,
                String blobSha,
                String path,
                int sizeBytes,
                boolean fetchedViaRawMediaType) {
            this.ciphertext = Arrays.copyOf(ciphertext, ciphertext.length);
            this.blobSha = blobSha == null ? "" : blobSha;
            this.path = path == null ? "" : path;
            this.sizeBytes = sizeBytes;
            this.fetchedViaRawMediaType = fetchedViaRawMediaType;
        }

        public byte[] getCiphertext() {
            return Arrays.copyOf(ciphertext, ciphertext.length);
        }
    }

    /** Structured outcome of an encrypted vault or backup upload, including HTTP 409/422 conflicts. */
    public static final class SyncPushResult {
        public enum Status {
            CREATED,
            UPDATED,
            CONFLICT
        }

        public final Status status;
        public final String blobSha;
        public final String commitSha;
        public final String path;
        public final int httpStatus;
        public final String sizeWarning;
        public final String message;

        private SyncPushResult(
                Status status,
                String blobSha,
                String commitSha,
                String path,
                int httpStatus,
                String sizeWarning,
                String message) {
            this.status = status;
            this.blobSha = blobSha == null ? "" : blobSha;
            this.commitSha = commitSha == null ? "" : commitSha;
            this.path = path == null ? "" : path;
            this.httpStatus = httpStatus;
            this.sizeWarning = sizeWarning == null ? "" : sizeWarning;
            this.message = message == null ? "" : message;
        }

        public static SyncPushResult success(
                boolean created,
                String blobSha,
                String commitSha,
                String path,
                int httpStatus,
                String sizeWarning) {
            return new SyncPushResult(
                    created ? Status.CREATED : Status.UPDATED,
                    blobSha,
                    commitSha,
                    path,
                    httpStatus,
                    sizeWarning,
                    "");
        }

        public static SyncPushResult conflict(int httpStatus, String path, String message) {
            return new SyncPushResult(
                    Status.CONFLICT,
                    "",
                    "",
                    path,
                    httpStatus,
                    "",
                    message);
        }

        public boolean isSuccess() {
            return status == Status.CREATED || status == Status.UPDATED;
        }

        public boolean isConflict() {
            return status == Status.CONFLICT;
        }

        public boolean hasSizeWarning() {
            return !sizeWarning.isEmpty();
        }
    }

    /** Summary of a single GitHub commit touching the encrypted vault file. */
    public static final class VaultCommitSummary {
        public final String commitSha;
        public final String timestampIso;
        public final long epochMillis;
        public final String message;
        public final String authorName;

        public VaultCommitSummary(
                String commitSha,
                String timestampIso,
                long epochMillis,
                String message,
                String authorName) {
            this.commitSha = commitSha;
            this.timestampIso = timestampIso == null ? "" : timestampIso;
            this.epochMillis = epochMillis;
            this.message = message == null ? "" : message;
            this.authorName = authorName == null ? "" : authorName;
        }
    }

    /** Formats a deterministic UTC versioned backup path: {@code backups/vault-<timestamp>.pkv}. */
    public static String formatBackupPath(Instant timestamp) {
        Objects.requireNonNull(timestamp, "timestamp");
        return "backups/vault-" + BACKUP_TIMESTAMP_FORMAT.format(timestamp) + ".pkv";
    }

    /** Returns true if the encrypted vault size is approaching the GitHub Contents API upload limit. */
    public boolean isApproachingUploadLimit(int ciphertextBytes) {
        return ciphertextBytes >= uploadWarningBytes;
    }

    /**
     * Performs the mandatory pre-flight {@code GET /repos/{owner}/{repo}} privacy check.
     *
     * @throws VaultSyncException with {@link VaultSyncException.ErrorCode#PUBLIC_REPOSITORY_REJECTED}
     *                            unless the JSON field {@code private} is strictly {@code true}.
     */
    public RepositoryStatus verifyPrivateRepository(VaultGitHubConfig config, String pat)
            throws VaultSyncException {
        Objects.requireNonNull(config, "config");
        String token = requirePat(pat);

        HttpUrl url = new HttpUrl.Builder()
                .scheme(API_SCHEME)
                .host(API_HOST)
                .addPathSegment("repos")
                .addPathSegment(config.getOwner())
                .addPathSegment(config.getRepo())
                .build();

        Request request = baseRequestBuilder(url, token, MEDIA_TYPE_JSON)
                .get()
                .build();

        try (Response response = execute(request, token)) {
            int code = response.code();
            if (isRedirect(code)) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.REDIRECT_BLOCKED,
                        code,
                        "GitHub API redirect blocked to protect credentials");
            }
            String body = readBodyString(response, token);
            if (code != 200) {
                throw mapHttpError(code, response, "Failed to verify repository privacy");
            }
            JSONObject json = parseJsonObject(body, "Repository metadata response is not valid JSON");
            boolean isPrivate = Boolean.TRUE.equals(json.opt("private"));
            String defaultBranch = json.optString("default_branch", VaultGitHubConfig.DEFAULT_BRANCH);
            if (!isPrivate) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.PUBLIC_REPOSITORY_REJECTED,
                        code,
                        "Refused to sync vault to a non-private GitHub repository");
            }
            return new RepositoryStatus(config.getRepository(), true, defaultBranch);
        }
    }

    /**
     * Downloads the current encrypted vault ciphertext from the configured branch and path.
     * Automatically falls back to {@code application/vnd.github.raw+json} for files over 1 MiB.
     */
    public RemoteVaultFile pullVault(VaultGitHubConfig config, String pat) throws VaultSyncException {
        Objects.requireNonNull(config, "config");
        return fetchContentsAtRef(config, pat, config.getVaultPath(), config.getBranch());
    }

    /**
     * Downloads a historical encrypted vault snapshot at the given commit SHA for local decryption
     * verification and rollback.
     */
    public RemoteVaultFile fetchSnapshotAtCommit(
            VaultGitHubConfig config,
            String pat,
            String commitSha) throws VaultSyncException {
        Objects.requireNonNull(config, "config");
        String validatedSha;
        try {
            validatedSha = VaultGitHubConfig.validateCommitSha(commitSha);
        } catch (IllegalArgumentException ex) {
            throw new VaultSyncException(VaultSyncException.ErrorCode.INVALID_CONFIG, ex.getMessage());
        }
        return fetchContentsAtRef(config, pat, config.getVaultPath(), validatedSha);
    }

    /**
     * Uploads encrypted {@code PKV1} vault ciphertext to the live sync path after validating
     * the {@code PKV1} header magic and confirming repository privacy.
     *
     * <p>Includes {@code expectedBlobSha} when updating an existing remote file so GitHub enforces
     * optimistic concurrency; HTTP 409 or 422 returns a structured {@link SyncPushResult} with
     * {@link SyncPushResult#isConflict()} equal to {@code true}.
     */
    public SyncPushResult pushVault(
            VaultGitHubConfig config,
            String pat,
            byte[] encryptedVault,
            String expectedBlobSha,
            String commitMessage) throws VaultSyncException {
        Objects.requireNonNull(config, "config");
        return putEncryptedFile(
                config,
                pat,
                config.getVaultPath(),
                encryptedVault,
                expectedBlobSha,
                commitMessage == null || commitMessage.trim().isEmpty()
                        ? "PocketKit encrypted vault sync"
                        : commitMessage.trim());
    }

    /**
     * Uploads an explicit versioned encrypted backup snapshot under
     * {@code backups/vault-<timestamp>.pkv} without modifying the live sync file.
     */
    public SyncPushResult uploadBackupSnapshot(
            VaultGitHubConfig config,
            String pat,
            byte[] encryptedVault,
            Instant timestamp) throws VaultSyncException {
        Objects.requireNonNull(config, "config");
        Instant ts = timestamp == null ? Instant.now() : timestamp;
        String backupPath = formatBackupPath(ts);
        return putEncryptedFile(
                config,
                pat,
                backupPath,
                encryptedVault,
                null,
                "PocketKit encrypted vault backup " + BACKUP_TIMESTAMP_FORMAT.format(ts));
    }

    /**
     * Lists commit history for the configured encrypted vault file path on the configured branch.
     */
    public List<VaultCommitSummary> listCommits(
            VaultGitHubConfig config,
            String pat,
            int perPage) throws VaultSyncException {
        Objects.requireNonNull(config, "config");
        String token = requirePat(pat);
        int clampedPerPage = Math.max(1, Math.min(perPage <= 0 ? DEFAULT_COMMITS_PER_PAGE : perPage, MAX_COMMITS_PER_PAGE));

        HttpUrl url = new HttpUrl.Builder()
                .scheme(API_SCHEME)
                .host(API_HOST)
                .addPathSegment("repos")
                .addPathSegment(config.getOwner())
                .addPathSegment(config.getRepo())
                .addPathSegment("commits")
                .addQueryParameter("path", config.getVaultPath())
                .addQueryParameter("sha", config.getBranch())
                .addQueryParameter("per_page", Integer.toString(clampedPerPage))
                .build();

        Request request = baseRequestBuilder(url, token, MEDIA_TYPE_JSON)
                .get()
                .build();

        try (Response response = execute(request, token)) {
            int code = response.code();
            if (isRedirect(code)) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.REDIRECT_BLOCKED,
                        code,
                        "GitHub API redirect blocked to protect credentials");
            }
            String body = readBodyString(response, token);
            if (code != 200) {
                throw mapHttpError(code, response, "Failed to list vault commit history");
            }
            JSONArray array;
            try {
                array = new JSONArray(body);
            } catch (Exception ex) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.API_ERROR,
                        code,
                        "Commit history response is not a valid JSON array");
            }
            List<VaultCommitSummary> commits = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String sha = item.optString("sha", "").trim();
                if (sha.isEmpty()) {
                    continue;
                }
                JSONObject commitObj = item.optJSONObject("commit");
                String message = commitObj == null ? "" : firstLine(commitObj.optString("message", ""));
                JSONObject committer = commitObj == null ? null : commitObj.optJSONObject("committer");
                JSONObject author = commitObj == null ? null : commitObj.optJSONObject("author");
                String dateIso = committer != null && !committer.optString("date", "").isEmpty()
                        ? committer.optString("date", "")
                        : (author == null ? "" : author.optString("date", ""));
                String authorName = author != null && !author.optString("name", "").isEmpty()
                        ? author.optString("name", "")
                        : (committer == null ? "" : committer.optString("name", ""));
                long epochMillis = parseIsoMillis(dateIso);
                commits.add(new VaultCommitSummary(sha, dateIso, epochMillis, message, authorName));
            }
            return Collections.unmodifiableList(commits);
        }
    }

    private SyncPushResult putEncryptedFile(
            VaultGitHubConfig config,
            String pat,
            String targetPath,
            byte[] encryptedVault,
            String expectedBlobSha,
            String commitMessage) throws VaultSyncException {
        String token = requirePat(pat);
        validatePkv1Ciphertext(encryptedVault, "Refused to upload non-PKV1 or invalid vault payload");
        // Mandatory pre-flight privacy check before any PUT executes.
        verifyPrivateRepository(config, token);

        String sizeWarning = isApproachingUploadLimit(encryptedVault.length)
                ? "Encrypted vault size (" + encryptedVault.length + " bytes) is approaching GitHub Contents API upload limits"
                : "";

        String encodedContent = Base64.getEncoder().encodeToString(encryptedVault);
        JSONObject payload = new JSONObject();
        try {
            payload.put("message", sanitizeCommitMessage(commitMessage));
            payload.put("content", encodedContent);
            payload.put("branch", config.getBranch());
            if (expectedBlobSha != null && !expectedBlobSha.trim().isEmpty()) {
                payload.put("sha", expectedBlobSha.trim());
            }
        } catch (Exception ex) {
            throw new VaultSyncException(VaultSyncException.ErrorCode.API_ERROR, "Failed to encode upload request");
        }

        HttpUrl url = buildContentsUrl(config, targetPath, null);
        Request request = baseRequestBuilder(url, token, MEDIA_TYPE_JSON)
                .put(RequestBody.create(payload.toString().getBytes(StandardCharsets.UTF_8), JSON_MEDIA_TYPE))
                .build();

        try (Response response = execute(request, token)) {
            int code = response.code();
            if (isRedirect(code)) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.REDIRECT_BLOCKED,
                        code,
                        "GitHub API redirect blocked to protect credentials");
            }
            String body = readBodyString(response, token);
            if (code == 409 || code == 422) {
                return SyncPushResult.conflict(
                        code,
                        targetPath,
                        "Remote vault has newer changes (HTTP " + code + "); pull remote changes or save a conflict copy");
            }
            if (code != 200 && code != 201) {
                throw mapHttpError(code, response, "Failed to upload encrypted vault");
            }
            JSONObject json = parseJsonObject(body, "Upload response is not valid JSON");
            JSONObject contentObj = json.optJSONObject("content");
            JSONObject commitObj = json.optJSONObject("commit");
            String newBlobSha = contentObj == null ? "" : contentObj.optString("sha", "").trim();
            String commitSha = commitObj == null ? "" : commitObj.optString("sha", "").trim();
            return SyncPushResult.success(code == 201, newBlobSha, commitSha, targetPath, code, sizeWarning);
        }
    }

    private RemoteVaultFile fetchContentsAtRef(
            VaultGitHubConfig config,
            String pat,
            String targetPath,
            String ref) throws VaultSyncException {
        String token = requirePat(pat);
        HttpUrl url = buildContentsUrl(config, targetPath, ref);

        Request jsonRequest = baseRequestBuilder(url, token, MEDIA_TYPE_JSON)
                .get()
                .build();

        try (Response response = execute(jsonRequest, token)) {
            int code = response.code();
            if (isRedirect(code)) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.REDIRECT_BLOCKED,
                        code,
                        "GitHub API redirect blocked to protect credentials");
            }
            String body = readBodyString(response, token);
            if (code == 403 && isTooLargeContentsError(body)) {
                return fetchRawContents(url, token, targetPath, "");
            }
            if (code != 200) {
                throw mapHttpError(code, response, "Failed to download encrypted vault");
            }

            JSONObject json = parseJsonObject(body, "Vault contents response is not valid JSON");
            String blobSha = json.optString("sha", "").trim();
            int reportedSize = json.optInt("size", 0);
            String encoding = json.optString("encoding", "").trim();
            String encodedContent = json.optString("content", "");

            boolean needsRawFallback = "none".equalsIgnoreCase(encoding)
                    || (encodedContent.trim().isEmpty() && reportedSize > CONTENTS_JSON_MAX_BYTES);
            if (needsRawFallback) {
                return fetchRawContents(url, token, targetPath, blobSha);
            }
            if (!"base64".equalsIgnoreCase(encoding) || encodedContent.trim().isEmpty()) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.API_ERROR,
                        code,
                        "Unexpected GitHub Contents API encoding");
            }

            byte[] decoded;
            try {
                decoded = Base64.getMimeDecoder().decode(encodedContent);
            } catch (IllegalArgumentException ex) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.INVALID_CIPHERTEXT,
                        code,
                        "Remote vault Base64 payload is malformed");
            }
            validatePkv1Ciphertext(decoded, "Downloaded remote file is not a valid PKV1 encrypted vault");
            return new RemoteVaultFile(decoded, blobSha, targetPath, decoded.length, false);
        }
    }

    private RemoteVaultFile fetchRawContents(
            HttpUrl url,
            String token,
            String targetPath,
            String knownBlobSha) throws VaultSyncException {
        Request rawRequest = baseRequestBuilder(url, token, MEDIA_TYPE_RAW)
                .get()
                .build();

        try (Response response = execute(rawRequest, token)) {
            int code = response.code();
            if (isRedirect(code)) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.REDIRECT_BLOCKED,
                        code,
                        "GitHub API redirect blocked to protect credentials");
            }
            if (code != 200) {
                throw mapHttpError(code, response, "Failed to download raw encrypted vault");
            }
            byte[] rawBytes = readBodyBytesBounded(response, Pkv1Envelope.MAX_ENVELOPE_BYTES, token);
            validatePkv1Ciphertext(rawBytes, "Downloaded raw remote file is not a valid PKV1 encrypted vault");
            String resolvedSha = knownBlobSha;
            if (resolvedSha == null || resolvedSha.isEmpty()) {
                resolvedSha = extractShaFromEtag(response.header("ETag"));
            }
            return new RemoteVaultFile(rawBytes, resolvedSha, targetPath, rawBytes.length, true);
        }
    }

    private HttpUrl buildContentsUrl(VaultGitHubConfig config, String targetPath, String ref) {
        HttpUrl.Builder builder = new HttpUrl.Builder()
                .scheme(API_SCHEME)
                .host(API_HOST)
                .addPathSegment("repos")
                .addPathSegment(config.getOwner())
                .addPathSegment(config.getRepo())
                .addPathSegment("contents");
        for (String segment : targetPath.split("/")) {
            if (!segment.isEmpty()) {
                builder.addPathSegment(segment);
            }
        }
        if (ref != null && !ref.isEmpty()) {
            builder.addQueryParameter("ref", ref);
        }
        return builder.build();
    }

    private Request.Builder baseRequestBuilder(HttpUrl url, String token, String acceptMediaType) {
        return new Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + token)
                .header("Accept", acceptMediaType)
                .header("X-GitHub-Api-Version", API_VERSION)
                .header("User-Agent", USER_AGENT);
    }

    private Response execute(Request request, String secretToken) throws VaultSyncException {
        try {
            return httpClient.newCall(request).execute();
        } catch (VaultSyncException ex) {
            throw ex;
        } catch (IOException ex) {
            throw VaultSyncException.sanitized(
                    VaultSyncException.ErrorCode.NETWORK_ERROR,
                    -1,
                    "GitHub network request failed: " + ex.getMessage(),
                    secretToken);
        }
    }

    private static void validatePkv1Ciphertext(byte[] data, String errorMessage) throws VaultSyncException {
        try {
            Pkv1Envelope.inspectHeader(data);
        } catch (VaultException ex) {
            throw new VaultSyncException(VaultSyncException.ErrorCode.INVALID_CIPHERTEXT, errorMessage);
        }
    }

    private static String requirePat(String pat) throws VaultSyncException {
        if (pat == null || pat.trim().isEmpty()) {
            throw new VaultSyncException(
                    VaultSyncException.ErrorCode.INVALID_CONFIG,
                    "GitHub personal access token is required");
        }
        String trimmed = pat.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.INVALID_CONFIG,
                        "GitHub personal access token contains invalid characters");
            }
        }
        return trimmed;
    }

    private static String readBodyString(Response response, String secretToken) throws VaultSyncException {
        ResponseBody body = response.body();
        if (body == null) {
            return "";
        }
        try {
            return body.string();
        } catch (IOException ex) {
            throw VaultSyncException.sanitized(
                    VaultSyncException.ErrorCode.NETWORK_ERROR,
                    response.code(),
                    "Failed to read GitHub API response: " + ex.getMessage(),
                    secretToken);
        }
    }

    private static byte[] readBodyBytesBounded(Response response, int maxBytes, String secretToken)
            throws VaultSyncException {
        ResponseBody body = response.body();
        if (body == null) {
            throw new VaultSyncException(
                    VaultSyncException.ErrorCode.INVALID_CIPHERTEXT,
                    response.code(),
                    "Empty raw vault response body");
        }
        long contentLength = body.contentLength();
        if (contentLength > maxBytes) {
            throw new VaultSyncException(
                    VaultSyncException.ErrorCode.PAYLOAD_TOO_LARGE,
                    response.code(),
                    "Remote vault exceeds maximum allowed size");
        }
        try {
            byte[] bytes = body.bytes();
            if (bytes.length > maxBytes) {
                throw new VaultSyncException(
                        VaultSyncException.ErrorCode.PAYLOAD_TOO_LARGE,
                        response.code(),
                        "Remote vault exceeds maximum allowed size");
            }
            return bytes;
        } catch (VaultSyncException ex) {
            throw ex;
        } catch (IOException ex) {
            throw VaultSyncException.sanitized(
                    VaultSyncException.ErrorCode.NETWORK_ERROR,
                    response.code(),
                    "Failed to read raw GitHub vault response: " + ex.getMessage(),
                    secretToken);
        }
    }

    private static VaultSyncException mapHttpError(int code, Response response, String prefix) {
        if (code == 401) {
            return new VaultSyncException(
                    VaultSyncException.ErrorCode.UNAUTHORIZED,
                    code,
                    prefix + ": authentication failed (HTTP 401)");
        }
        if (code == 403) {
            String remaining = response.header("X-RateLimit-Remaining");
            if ("0".equals(remaining)) {
                return new VaultSyncException(
                        VaultSyncException.ErrorCode.RATE_LIMITED,
                        code,
                        prefix + ": GitHub API rate limit exceeded (HTTP 403)");
            }
            return new VaultSyncException(
                    VaultSyncException.ErrorCode.UNAUTHORIZED,
                    code,
                    prefix + ": access forbidden or insufficient PAT scope (HTTP 403)");
        }
        if (code == 404) {
            return new VaultSyncException(
                    VaultSyncException.ErrorCode.NOT_FOUND,
                    code,
                    prefix + ": repository, branch, or vault file not found (HTTP 404)");
        }
        if (code == 413) {
            return new VaultSyncException(
                    VaultSyncException.ErrorCode.PAYLOAD_TOO_LARGE,
                    code,
                    prefix + ": payload exceeds GitHub API size limit (HTTP 413)");
        }
        if (code == 429) {
            return new VaultSyncException(
                    VaultSyncException.ErrorCode.RATE_LIMITED,
                    code,
                    prefix + ": GitHub API rate limit exceeded (HTTP 429)");
        }
        return new VaultSyncException(
                VaultSyncException.ErrorCode.API_ERROR,
                code,
                prefix + " (HTTP " + code + ")");
    }

    private static boolean isRedirect(int code) {
        return code >= 300 && code < 400;
    }

    private static boolean isTooLargeContentsError(String body) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        try {
            JSONObject json = new JSONObject(body);
            JSONArray errors = json.optJSONArray("errors");
            if (errors != null) {
                for (int i = 0; i < errors.length(); i++) {
                    JSONObject err = errors.optJSONObject(i);
                    if (err != null && "too_large".equalsIgnoreCase(err.optString("code", ""))) {
                        return true;
                    }
                }
            }
            String message = json.optString("message", "").toLowerCase(Locale.ROOT);
            return message.contains("too large") || message.contains("1 mb");
        } catch (Exception ex) {
            return false;
        }
    }

    private static JSONObject parseJsonObject(String body, String errorMessage) throws VaultSyncException {
        try {
            return new JSONObject(body);
        } catch (Exception ex) {
            throw new VaultSyncException(VaultSyncException.ErrorCode.API_ERROR, errorMessage);
        }
    }

    private static String extractShaFromEtag(String etag) {
        if (etag == null || etag.trim().isEmpty()) {
            return "";
        }
        String cleaned = etag.trim();
        if (cleaned.startsWith("W/")) {
            cleaned = cleaned.substring(2).trim();
        }
        if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() >= 2) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        return cleaned;
    }

    private static String sanitizeCommitMessage(String message) {
        String clean = message == null ? "" : message.replace('\r', ' ').replace('\n', ' ').trim();
        if (clean.isEmpty()) {
            return "PocketKit encrypted vault sync";
        }
        return clean.length() > 140 ? clean.substring(0, 140) : clean;
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        int nl = text.indexOf('\n');
        return (nl >= 0 ? text.substring(0, nl) : text).trim();
    }

    private static long parseIsoMillis(String iso) {
        if (iso == null || iso.trim().isEmpty()) {
            return 0L;
        }
        try {
            return Instant.parse(iso.trim()).toEpochMilli();
        } catch (DateTimeParseException ex) {
            return 0L;
        }
    }
}
