package cn.xianhua.pocketkit.vault;

import cn.xianhua.pocketkit.remote.RemoteSession;
import cn.xianhua.pocketkit.remote.WebDavClient;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dedicated pure-Java 17 WebDAV sync client for encrypted {@code PKV1} vault files.
 *
 * <p>Reuses {@link WebDavClient} OkHttp construction, URL normalization, path decoding, and
 * XXE-hardened XML parsing without modifying {@link cn.xianhua.pocketkit.remote.RemoteClient}.
 *
 * <p>Supports:
 * <ul>
 *   <li>{@code PROPFIND} ({@code Depth: 0}) and {@code HEAD} metadata checks with quoted/weak
 *       {@code ETag} parsing.</li>
 *   <li>{@code GET} download returning both payload stream and response {@code ETag}.</li>
 *   <li>Conditional {@code PUT} with {@code If-Match} / {@code If-None-Match: *} and typed
 *       {@link VaultSyncConflictException} on HTTP 412.</li>
 *   <li>Automatic timestamped encrypted backups under {@code backups/vault-<timestamp>-<shortsha>.pkv}
 *       before overwrites, with post-upload retention pruning.</li>
 *   <li>Content SHA-256 fallback when a WebDAV server omits {@code ETag} headers.</li>
 *   <li>HTTPS-by-default enforcement with explicit opt-in and security warning for cleartext HTTP.</li>
 * </ul>
 */
public final class VaultWebDavSyncClient implements Closeable {

    private static final MediaType OCTET_STREAM = MediaType.parse("application/octet-stream");
    private static final MediaType XML = MediaType.parse("application/xml; charset=utf-8");

    private static final String PROPFIND_METADATA_BODY = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
            + "<d:getetag/><d:getcontentlength/><d:getlastmodified/><d:resourcetype/>"
            + "</d:prop></d:propfind>";

    private static final String PROPFIND_LIST_BODY = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
            + "<d:displayname/><d:getetag/><d:getcontentlength/><d:getlastmodified/><d:resourcetype/>"
            + "</d:prop></d:propfind>";

    public static final String BACKUPS_DIR_NAME = "backups";
    private static final String BACKUP_TIMESTAMP_PATTERN = "yyyyMMdd'T'HHmmssSSS'Z'";
    private static final Pattern BACKUP_FILE_PATTERN =
            Pattern.compile("^vault-([0-9]{8}T[0-9]{6}(?:[0-9]{3})?Z)-([0-9a-fA-F]{8})\\.pkv$");

    private final String rootUrl;
    private final String rootPath;
    private final OkHttpClient http;
    private final boolean cleartextHttp;

    public VaultWebDavSyncClient(VaultSyncConfig config, String password) throws IOException {
        this(Objects.requireNonNull(config, "config").toRemoteSession(),
                password,
                config.isAllowCleartextHttp());
    }

    public VaultWebDavSyncClient(RemoteSession session, String password, boolean allowCleartextHttp)
            throws IOException {
        String resolved = WebDavClient.resolveRootUrl(session);
        boolean isHttp = resolved.toLowerCase(Locale.ROOT).startsWith("http://");
        if (isHttp && !allowCleartextHttp) {
            throw new IOException("HTTPS is required for vault WebDAV sync; enable cleartext HTTP "
                    + "explicitly only for local LAN testing");
        }
        this.rootUrl = resolved;
        this.rootPath = WebDavClient.pathOfUrl(resolved);
        this.cleartextHttp = isHttp;
        OkHttpClient baseHttp = WebDavClient.createHttpClient(session, password);
        if (!isHttp) {
            this.http = baseHttp.newBuilder()
                    .followSslRedirects(false)
                    .addInterceptor(HttpsOnlyInterceptor.INSTANCE)
                    .addNetworkInterceptor(HttpsOnlyInterceptor.INSTANCE)
                    .build();
        } else {
            this.http = baseHttp;
        }
    }

    /** Returns true if this client is connected over cleartext HTTP (explicitly opted-in). */
    public boolean isCleartextHttp() {
        return cleartextHttp;
    }

    /** Returns an explicit security warning when cleartext HTTP is active, or {@code null} for HTTPS. */
    public String getSecurityWarning() {
        return cleartextHttp ? VaultSyncConfig.CLEARTEXT_WARNING : null;
    }

    public String getRootUrl() {
        return rootUrl;
    }

    /** Joins the WebDAV root URL with {@code path} using {@link WebDavClient#urlFor(String, String)}. */
    public String urlFor(String path) {
        return WebDavClient.urlFor(rootUrl, path);
    }

    /** Converts a server {@code href} back into a normalized path relative to {@link #rootPath}. */
    public String pathOf(String href) {
        return WebDavClient.pathOf(rootPath, href);
    }

    /**
     * Fetches remote vault metadata via {@code PROPFIND} ({@code Depth: 0}).
     *
     * <p>Falls back to {@code HEAD} if the server rejects {@code PROPFIND} with HTTP 405 or omits
     * {@code getetag} in the multistatus response.
     */
    public RemoteVaultMetadata fetchMetadata(String remotePath) throws IOException {
        String normalizedPath = WebDavClient.normalize(remotePath);
        Request request = new Request.Builder()
                .url(urlFor(normalizedPath))
                .method("PROPFIND", RequestBody.create(XML, PROPFIND_METADATA_BODY))
                .header("Depth", "0")
                .build();
        Response response = http.newCall(request).execute();
        RemoteVaultMetadata parsed;
        try {
            int status = response.code();
            if (status == 404) {
                return RemoteVaultMetadata.notFound(normalizedPath);
            }
            if (status == 401) {
                throw new IOException("WebDAV authentication failed");
            }
            if (status == 405) {
                return fetchMetadataHead(normalizedPath);
            }
            if (status >= 400) {
                throw new IOException("WebDAV PROPFIND failed: HTTP " + status);
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("WebDAV PROPFIND returned empty body");
            }
            parsed = parseSingleMetadata(body.byteStream(), normalizedPath);
        } finally {
            WebDavClient.closeResponse(response);
        }

        if (parsed.exists() && !parsed.isDirectory() && parsed.getEtag() == null) {
            // Some servers omit getetag in PROPFIND but include ETag on HEAD.
            try {
                RemoteVaultMetadata head = fetchMetadataHead(normalizedPath);
                if (head.exists() && head.getEtag() != null) {
                    return new RemoteVaultMetadata(
                            true,
                            normalizedPath,
                            false,
                            head.getEtag(),
                            parsed.getContentLength() >= 0 ? parsed.getContentLength() : head.getContentLength(),
                            parsed.getLastModifiedEpochMs() > 0 ? parsed.getLastModifiedEpochMs() : head.getLastModifiedEpochMs());
                }
            } catch (IOException ignored) {
                // Keep the PROPFIND metadata and fall back to SHA-256 comparison.
            }
        }
        return parsed;
    }

    /** Fetches remote vault metadata via HTTP {@code HEAD}. */
    public RemoteVaultMetadata fetchMetadataHead(String remotePath) throws IOException {
        String normalizedPath = WebDavClient.normalize(remotePath);
        Request request = new Request.Builder()
                .url(urlFor(normalizedPath))
                .head()
                .build();
        Response response = http.newCall(request).execute();
        try {
            int status = response.code();
            if (status == 404) {
                return RemoteVaultMetadata.notFound(normalizedPath);
            }
            if (status == 401) {
                throw new IOException("WebDAV authentication failed");
            }
            if (status >= 400) {
                throw new IOException("WebDAV HEAD failed: HTTP " + status);
            }
            String etag = cleanHeader(response.header("ETag"));
            long length = WebDavClient.parseLong(response.header("Content-Length"));
            long modified = WebDavClient.parseDate(response.header("Last-Modified"));
            return new RemoteVaultMetadata(true, normalizedPath, false, etag, length, modified);
        } finally {
            WebDavClient.closeResponse(response);
        }
    }

    /**
     * Downloads the remote encrypted vault file via OkHttp {@code GET}, returning both the payload
     * stream and the response {@code ETag} header. Caller must close the returned
     * {@link DownloadedVault}.
     */
    public DownloadedVault download(String remotePath) throws IOException {
        String normalizedPath = WebDavClient.normalize(remotePath);
        Request request = new Request.Builder()
                .url(urlFor(normalizedPath))
                .get()
                .build();
        Response response = http.newCall(request).execute();
        int status = response.code();
        if (status == 401) {
            WebDavClient.closeResponse(response);
            throw new IOException("WebDAV authentication failed");
        }
        if (status == 404) {
            WebDavClient.closeResponse(response);
            throw new IOException("Remote vault not found: " + normalizedPath);
        }
        if (status >= 400) {
            WebDavClient.closeResponse(response);
            throw new IOException("WebDAV download failed: HTTP " + status);
        }
        ResponseBody body = response.body();
        if (body == null) {
            WebDavClient.closeResponse(response);
            throw new IOException("WebDAV download returned empty body");
        }
        String etag = cleanHeader(response.header("ETag"));
        long contentLength = WebDavClient.parseLong(response.header("Content-Length"));
        long lastModified = WebDavClient.parseDate(response.header("Last-Modified"));
        InputStream stream = new FilterInputStream(body.byteStream()) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    WebDavClient.closeResponse(response);
                }
            }
        };
        return new DownloadedVault(stream, etag, contentLength, lastModified);
    }

    /**
     * Downloads the remote encrypted vault into memory (bounded by
     * {@link Pkv1Envelope#MAX_ENVELOPE_BYTES}) together with its {@code ETag} and SHA-256 hash.
     */
    public DownloadedVaultBytes downloadBytes(String remotePath) throws IOException {
        try (DownloadedVault downloaded = download(remotePath)) {
            byte[] data = readBounded(downloaded.getStream(), Pkv1Envelope.MAX_ENVELOPE_BYTES);
            return new DownloadedVaultBytes(
                    data,
                    downloaded.getEtag(),
                    sha256Hex(data),
                    downloaded.getLastModifiedEpochMs());
        }
    }

    /**
     * Uploads validated encrypted {@code PKV1} vault bytes via conditional OkHttp {@code PUT}.
     *
     * @param remotePath          target remote path (e.g. {@code /vault.pkv})
     * @param encryptedVaultBytes encrypted {@code PKV1} bytes (header is verified before upload)
     * @param expectedEtag        required {@code If-Match} value for updates, or {@code null} when
     *                            {@code createOnly} is true or weak-ETag fallback is active
     * @param createOnly          if true, sends {@code If-None-Match: *} to enforce first creation
     * @throws VaultSyncConflictException on HTTP 412 Precondition Failed
     */
    public UploadResult putConditional(
            String remotePath,
            byte[] encryptedVaultBytes,
            String expectedEtag,
            boolean createOnly) throws IOException {
        validateEncryptedVaultBytes(encryptedVaultBytes);
        String normalizedPath = WebDavClient.normalize(remotePath);
        String sha256 = sha256Hex(encryptedVaultBytes);

        Request.Builder reqBuilder = new Request.Builder()
                .url(urlFor(normalizedPath))
                .put(RequestBody.create(OCTET_STREAM, encryptedVaultBytes));
        if (createOnly) {
            reqBuilder.header("If-None-Match", "*");
        } else if (expectedEtag != null && !expectedEtag.isEmpty()) {
            reqBuilder.header("If-Match", expectedEtag);
        }

        Response response = http.newCall(reqBuilder.build()).execute();
        int status;
        String newEtag;
        try {
            status = response.code();
            if (status == 412) {
                throw new VaultSyncConflictException(
                        createOnly
                                ? VaultSyncConflictException.ConflictReason.REMOTE_ALREADY_EXISTS
                                : VaultSyncConflictException.ConflictReason.HTTP_412_PRECONDITION_FAILED,
                        "WebDAV conditional upload rejected (HTTP 412 Precondition Failed)",
                        normalizedPath,
                        expectedEtag,
                        cleanHeader(response.header("ETag")),
                        null,
                        null,
                        412,
                        false);
            }
            if (status == 401) {
                throw new IOException("WebDAV authentication failed");
            }
            if (status == 409) {
                throw new IOException("WebDAV upload failed: parent directory does not exist");
            }
            if (status != 200 && status != 201 && status != 204) {
                throw new IOException("WebDAV upload failed: HTTP " + status);
            }
            newEtag = cleanHeader(response.header("ETag"));
        } finally {
            WebDavClient.closeResponse(response);
        }

        if (newEtag == null) {
            // Some WebDAV servers return 201/204 without an ETag header; check HEAD once.
            try {
                RemoteVaultMetadata after = fetchMetadataHead(normalizedPath);
                if (after.exists()) {
                    newEtag = after.getEtag();
                }
            } catch (IOException ignored) {
                // Weak conflict detection fallback remains available via SHA-256.
            }
        }
        return new UploadResult(normalizedPath, status, newEtag, sha256, null, newEtag == null);
    }

    /**
     * Performs a safe vault upload with conflict detection, automatic pre-overwrite backup under
     * {@code backups/vault-<timestamp>-<shortsha>.pkv}, and post-success backup retention pruning.
     */
    public UploadResult uploadWithBackupAndPruning(
            String remotePath,
            byte[] encryptedVaultBytes,
            String lastKnownEtag,
            String lastKnownSha256,
            int retentionCount) throws IOException {
        validateEncryptedVaultBytes(encryptedVaultBytes);
        String normalizedPath = WebDavClient.normalize(remotePath);
        ensureDirectories(parentOf(normalizedPath));

        RemoteVaultMetadata remoteMeta = fetchMetadata(normalizedPath);
        if (!remoteMeta.exists()) {
            return putConditional(normalizedPath, encryptedVaultBytes, null, true);
        }

        String remoteEtag = remoteMeta.getEtag();
        if (remoteEtag != null) {
            if (lastKnownEtag == null || lastKnownEtag.isEmpty()) {
                throw new VaultSyncConflictException(
                        VaultSyncConflictException.ConflictReason.REMOTE_ALREADY_EXISTS,
                        "Remote vault already exists and no local sync ETag is recorded",
                        normalizedPath,
                        null,
                        remoteEtag,
                        lastKnownSha256,
                        null,
                        412,
                        false);
            }
            if (!etagEquals(lastKnownEtag, remoteEtag)) {
                throw new VaultSyncConflictException(
                        VaultSyncConflictException.ConflictReason.ETAG_MISMATCH,
                        "Remote vault ETag changed since last sync",
                        normalizedPath,
                        lastKnownEtag,
                        remoteEtag,
                        lastKnownSha256,
                        null,
                        412,
                        false);
            }
            DownloadedVaultBytes prior = downloadBytes(normalizedPath);
            String backupPath = writeBackupSnapshot(normalizedPath, prior.getBytes(), "vault", System.currentTimeMillis());
            UploadResult uploaded = putConditional(normalizedPath, encryptedVaultBytes, lastKnownEtag, false);
            pruneBackups(normalizedPath, retentionCount);
            return new UploadResult(
                    uploaded.getRemotePath(),
                    uploaded.getHttpStatus(),
                    uploaded.getEtag(),
                    uploaded.getContentSha256Hex(),
                    backupPath,
                    uploaded.isWeakConflictDetection());
        }

        // Weak conflict detection fallback: server omits ETag, so compare SHA-256 of remote bytes.
        DownloadedVaultBytes prior = downloadBytes(normalizedPath);
        if (lastKnownSha256 == null || !lastKnownSha256.equalsIgnoreCase(prior.getSha256Hex())) {
            throw new VaultSyncConflictException(
                    VaultSyncConflictException.ConflictReason.CONTENT_HASH_MISMATCH,
                    "Remote vault content hash changed (server omits ETag; weak conflict detection active)",
                    normalizedPath,
                    lastKnownEtag,
                    null,
                    lastKnownSha256,
                    prior.getSha256Hex(),
                    412,
                    true);
        }
        String backupPath = writeBackupSnapshot(normalizedPath, prior.getBytes(), "vault", System.currentTimeMillis());
        UploadResult uploaded = putConditional(normalizedPath, encryptedVaultBytes, null, false);
        pruneBackups(normalizedPath, retentionCount);
        return new UploadResult(
                uploaded.getRemotePath(),
                uploaded.getHttpStatus(),
                uploaded.getEtag(),
                uploaded.getContentSha256Hex(),
                backupPath,
                true);
    }

    /**
     * Writes an encrypted backup or conflict copy under {@code backups/} (creating {@code backups/}
     * with {@code MKCOL} if needed).
     */
    public String writeBackupSnapshot(
            String vaultPath,
            byte[] encryptedBytes,
            String prefix,
            long timestampEpochMs) throws IOException {
        validateEncryptedVaultBytes(encryptedBytes);
        String backupsDir = backupsDirFor(vaultPath);
        ensureDirectories(backupsDir);
        String safePrefix = (prefix == null || prefix.isEmpty()) ? "vault" : prefix;
        String fileName = formatSnapshotFileName(safePrefix, timestampEpochMs, encryptedBytes);
        String backupPath = joinPath(backupsDir, fileName);

        Request request = new Request.Builder()
                .url(urlFor(backupPath))
                .put(RequestBody.create(OCTET_STREAM, encryptedBytes))
                .build();
        Response response = http.newCall(request).execute();
        try {
            int status = response.code();
            if (status == 401) {
                throw new IOException("WebDAV authentication failed");
            }
            if (status != 200 && status != 201 && status != 204) {
                throw new IOException("WebDAV backup upload failed: HTTP " + status);
            }
        } finally {
            WebDavClient.closeResponse(response);
        }
        return backupPath;
    }

    /**
     * Lists timestamped encrypted backup snapshots under {@code backups/} sorted newest-first.
     */
    public List<BackupSnapshot> listBackups(String vaultPath) throws IOException {
        String backupsDir = backupsDirFor(vaultPath);
        Request request = new Request.Builder()
                .url(urlFor(backupsDir))
                .method("PROPFIND", RequestBody.create(XML, PROPFIND_LIST_BODY))
                .header("Depth", "1")
                .build();
        Response response = http.newCall(request).execute();
        try {
            int status = response.code();
            if (status == 404) {
                return Collections.emptyList();
            }
            if (status == 401) {
                throw new IOException("WebDAV authentication failed");
            }
            if (status >= 400) {
                throw new IOException("WebDAV list backups failed: HTTP " + status);
            }
            ResponseBody body = response.body();
            if (body == null) {
                return Collections.emptyList();
            }
            return parseBackupSnapshots(body.byteStream(), backupsDir);
        } finally {
            WebDavClient.closeResponse(response);
        }
    }

    /**
     * Deletes oldest snapshots under {@code backups/} beyond {@code retentionCount}, keeping the
     * newest backups intact.
     *
     * @return list of deleted snapshot paths
     */
    public List<String> pruneBackups(String vaultPath, int retentionCount) throws IOException {
        int keep = Math.max(0, retentionCount);
        List<BackupSnapshot> snapshots = listBackups(vaultPath);
        if (snapshots.size() <= keep) {
            return Collections.emptyList();
        }
        List<String> deleted = new ArrayList<>();
        for (int i = keep; i < snapshots.size(); i++) {
            BackupSnapshot old = snapshots.get(i);
            delete(old.getPath());
            deleted.add(old.getPath());
        }
        return deleted;
    }

    /** Recursively ensures that {@code remoteDirectoryPath} exists using {@code MKCOL}. */
    public void ensureDirectories(String remoteDirectoryPath) throws IOException {
        String normalized = WebDavClient.normalize(remoteDirectoryPath);
        if ("/".equals(normalized)) {
            return;
        }
        String[] segments = normalized.substring(1).split("/");
        StringBuilder current = new StringBuilder();
        for (String segment : segments) {
            if (segment.isEmpty()) continue;
            current.append('/').append(segment);
            mkcolIfAbsent(current.toString());
        }
    }

    private void mkcolIfAbsent(String directoryPath) throws IOException {
        Request request = new Request.Builder()
                .url(urlFor(directoryPath))
                .method("MKCOL", null)
                .build();
        Response response = http.newCall(request).execute();
        try {
            int status = response.code();
            // 201 Created, 405 Method Not Allowed (already exists), 301/302 (existing collection)
            if (status == 200 || status == 201 || status == 204 || status == 405
                    || status == 301 || status == 302) {
                return;
            }
            if (status == 401) {
                throw new IOException("WebDAV authentication failed");
            }
            throw new IOException("WebDAV MKCOL failed for " + directoryPath + ": HTTP " + status);
        } finally {
            WebDavClient.closeResponse(response);
        }
    }

    /** Deletes a remote file or backup snapshot via OkHttp {@code DELETE}. */
    public void delete(String remotePath) throws IOException {
        String normalized = WebDavClient.normalize(remotePath);
        Request request = new Request.Builder()
                .url(urlFor(normalized))
                .delete()
                .build();
        Response response = http.newCall(request).execute();
        try {
            int status = response.code();
            if (status == 401) {
                throw new IOException("WebDAV authentication failed");
            }
            if (status == 404) {
                return;
            }
            if (status >= 400) {
                throw new IOException("WebDAV DELETE failed: HTTP " + status);
            }
        } finally {
            WebDavClient.closeResponse(response);
        }
    }

    @Override
    public void close() {
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    @Override
    public String toString() {
        return "VaultWebDavSyncClient{rootUrl='" + rootUrl + "', cleartextHttp=" + cleartextHttp + "}";
    }

    private RemoteVaultMetadata parseSingleMetadata(InputStream in, String requestedPath) throws IOException {
        try {
            Document doc = WebDavClient.newXxeSafeDocumentBuilderFactory()
                    .newDocumentBuilder()
                    .parse(in);
            NodeList responses = doc.getElementsByTagNameNS("DAV:", "response");
            if (responses.getLength() == 0) {
                return RemoteVaultMetadata.notFound(requestedPath);
            }
            Element selected = (Element) responses.item(0);
            String targetNorm = WebDavClient.normalize(requestedPath);
            for (int i = 0; i < responses.getLength(); i++) {
                Element candidate = (Element) responses.item(i);
                String href = davText(candidate, "href");
                if (href != null && WebDavClient.normalize(pathOf(href)).equals(targetNorm)) {
                    selected = candidate;
                    break;
                }
            }
            boolean directory = selected.getElementsByTagNameNS("DAV:", "collection").getLength() > 0;
            String etag = cleanHeader(davText(selected, "getetag"));
            long length = WebDavClient.parseLong(davText(selected, "getcontentlength"));
            long modified = WebDavClient.parseDate(davText(selected, "getlastmodified"));
            return new RemoteVaultMetadata(true, targetNorm, directory, etag, length, modified);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse WebDAV PROPFIND metadata response", e);
        }
    }

    private List<BackupSnapshot> parseBackupSnapshots(InputStream in, String backupsDir) throws IOException {
        List<BackupSnapshot> snapshots = new ArrayList<>();
        try {
            Document doc = WebDavClient.newXxeSafeDocumentBuilderFactory()
                    .newDocumentBuilder()
                    .parse(in);
            NodeList responses = doc.getElementsByTagNameNS("DAV:", "response");
            String selfNorm = WebDavClient.normalize(backupsDir);
            for (int i = 0; i < responses.getLength(); i++) {
                Element response = (Element) responses.item(i);
                String href = davText(response, "href");
                if (href == null || href.isEmpty()) continue;
                String path = pathOf(href);
                if (WebDavClient.normalize(path).equals(selfNorm)) continue;
                boolean directory = response.getElementsByTagNameNS("DAV:", "collection").getLength() > 0;
                if (directory) continue;
                String name = WebDavClient.nameOf(href);
                Matcher matcher = BACKUP_FILE_PATTERN.matcher(name);
                if (!matcher.matches()) continue;
                String timestamp = matcher.group(1);
                String shortSha = matcher.group(2).toLowerCase(Locale.ROOT);
                long size = WebDavClient.parseLong(davText(response, "getcontentlength"));
                long modified = WebDavClient.parseDate(davText(response, "getlastmodified"));
                String etag = cleanHeader(davText(response, "getetag"));
                snapshots.add(new BackupSnapshot(name, path, timestamp, shortSha, size, modified, etag));
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse WebDAV backup listing response", e);
        }
        // Sort newest-first by timestamp, breaking ties by filename descending.
        snapshots.sort((a, b) -> {
            int cmp = b.getTimestamp().compareTo(a.getTimestamp());
            return cmp != 0 ? cmp : b.getName().compareTo(a.getName());
        });
        return snapshots;
    }

    private static String davText(Element parent, String localName) {
        NodeList nodes = parent.getElementsByTagNameNS("DAV:", localName);
        if (nodes.getLength() == 0) return null;
        String value = nodes.item(0).getTextContent();
        return value == null ? null : value.trim();
    }

    private static String cleanHeader(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void validateEncryptedVaultBytes(byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            throw new IOException("Refusing to upload empty vault payload");
        }
        try {
            Pkv1Envelope.inspectHeader(data);
        } catch (VaultException ex) {
            throw new IOException("Refusing to upload non-PKV1 or invalid vault data", ex);
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Remote vault exceeds maximum allowed size");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static String backupsDirFor(String vaultPath) {
        return joinPath(parentOf(WebDavClient.normalize(vaultPath)), BACKUPS_DIR_NAME);
    }

    public static String formatBackupFileName(long timestampEpochMs, byte[] content) {
        return formatSnapshotFileName("vault", timestampEpochMs, content);
    }

    static String formatSnapshotFileName(String prefix, long timestampEpochMs, byte[] content) {
        SimpleDateFormat fmt = new SimpleDateFormat(BACKUP_TIMESTAMP_PATTERN, Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        String ts = fmt.format(new Date(timestampEpochMs));
        String shortSha = sha256Hex(content).substring(0, 8);
        return prefix + "-" + ts + "-" + shortSha + ".pkv";
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data == null ? new byte[0] : data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >>> 4) & 0x0F, 16));
                sb.append(Character.forDigit(b & 0x0F, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Compares two HTTP {@code ETag} values using RFC 7232 weak comparison semantics (strips
     * optional {@code W/} prefix while preserving quoted entity-tag comparison).
     */
    public static boolean etagEquals(String a, String b) {
        if (a == null || b == null) return false;
        return stripWeakPrefix(a.trim()).equals(stripWeakPrefix(b.trim()));
    }

    private static String stripWeakPrefix(String etag) {
        if (etag.startsWith("W/") || etag.startsWith("w/")) {
            return etag.substring(2).trim();
        }
        return etag;
    }

    static String parentOf(String path) {
        String norm = WebDavClient.normalize(path);
        if ("/".equals(norm)) return "/";
        int slash = norm.lastIndexOf('/');
        return slash <= 0 ? "/" : norm.substring(0, slash);
    }

    static String joinPath(String parent, String child) {
        String base = WebDavClient.normalize(parent);
        String cleanChild = child == null ? "" : child;
        while (cleanChild.startsWith("/")) cleanChild = cleanChild.substring(1);
        return "/".equals(base) ? "/" + cleanChild : base + "/" + cleanChild;
    }

    /** Metadata returned by {@code PROPFIND} ({@code Depth: 0}) or {@code HEAD}. */
    public static final class RemoteVaultMetadata {
        private final boolean exists;
        private final String path;
        private final boolean directory;
        private final String etag;
        private final long contentLength;
        private final long lastModifiedEpochMs;

        public RemoteVaultMetadata(
                boolean exists,
                String path,
                boolean directory,
                String etag,
                long contentLength,
                long lastModifiedEpochMs) {
            this.exists = exists;
            this.path = path;
            this.directory = directory;
            this.etag = etag;
            this.contentLength = contentLength;
            this.lastModifiedEpochMs = lastModifiedEpochMs;
        }

        public static RemoteVaultMetadata notFound(String path) {
            return new RemoteVaultMetadata(false, path, false, null, -1L, 0L);
        }

        public boolean exists() {
            return exists;
        }

        public String getPath() {
            return path;
        }

        public boolean isDirectory() {
            return directory;
        }

        public String getEtag() {
            return etag;
        }

        public long getContentLength() {
            return contentLength;
        }

        public long getLastModifiedEpochMs() {
            return lastModifiedEpochMs;
        }
    }

    /** Streaming download result pairing the encrypted vault payload stream with its {@code ETag}. */
    public static final class DownloadedVault implements Closeable {
        private final InputStream stream;
        private final String etag;
        private final long contentLength;
        private final long lastModifiedEpochMs;

        DownloadedVault(InputStream stream, String etag, long contentLength, long lastModifiedEpochMs) {
            this.stream = stream;
            this.etag = etag;
            this.contentLength = contentLength;
            this.lastModifiedEpochMs = lastModifiedEpochMs;
        }

        public InputStream getStream() {
            return stream;
        }

        public String getEtag() {
            return etag;
        }

        public long getContentLength() {
            return contentLength;
        }

        public long getLastModifiedEpochMs() {
            return lastModifiedEpochMs;
        }

        @Override
        public void close() throws IOException {
            stream.close();
        }
    }

    /** Bounded in-memory download result pairing encrypted bytes with {@code ETag} and SHA-256. */
    public static final class DownloadedVaultBytes {
        private final byte[] bytes;
        private final String etag;
        private final String sha256Hex;
        private final long lastModifiedEpochMs;

        DownloadedVaultBytes(byte[] bytes, String etag, String sha256Hex, long lastModifiedEpochMs) {
            this.bytes = bytes;
            this.etag = etag;
            this.sha256Hex = sha256Hex;
            this.lastModifiedEpochMs = lastModifiedEpochMs;
        }

        public byte[] getBytes() {
            return bytes;
        }

        public String getEtag() {
            return etag;
        }

        public String getSha256Hex() {
            return sha256Hex;
        }

        public long getLastModifiedEpochMs() {
            return lastModifiedEpochMs;
        }
    }

    /** Result of a successful conditional {@code PUT} upload. */
    public static final class UploadResult {
        private final String remotePath;
        private final int httpStatus;
        private final String etag;
        private final String contentSha256Hex;
        private final String backupPath;
        private final boolean weakConflictDetection;

        public UploadResult(
                String remotePath,
                int httpStatus,
                String etag,
                String contentSha256Hex,
                String backupPath,
                boolean weakConflictDetection) {
            this.remotePath = remotePath;
            this.httpStatus = httpStatus;
            this.etag = etag;
            this.contentSha256Hex = contentSha256Hex;
            this.backupPath = backupPath;
            this.weakConflictDetection = weakConflictDetection;
        }

        public String getRemotePath() {
            return remotePath;
        }

        public int getHttpStatus() {
            return httpStatus;
        }

        public String getEtag() {
            return etag;
        }

        public String getContentSha256Hex() {
            return contentSha256Hex;
        }

        public String getBackupPath() {
            return backupPath;
        }

        public boolean isWeakConflictDetection() {
            return weakConflictDetection;
        }
    }

    /** Metadata for one encrypted snapshot under {@code backups/vault-<timestamp>-<shortsha>.pkv}. */
    public static final class BackupSnapshot {
        private final String name;
        private final String path;
        private final String timestamp;
        private final String shortSha;
        private final long size;
        private final long lastModifiedEpochMs;
        private final String etag;

        public BackupSnapshot(
                String name,
                String path,
                String timestamp,
                String shortSha,
                long size,
                long lastModifiedEpochMs,
                String etag) {
            this.name = name;
            this.path = path;
            this.timestamp = timestamp;
            this.shortSha = shortSha;
            this.size = size;
            this.lastModifiedEpochMs = lastModifiedEpochMs;
            this.etag = etag;
        }

        public String getName() {
            return name;
        }

        public String getPath() {
            return path;
        }

        public String getTimestamp() {
            return timestamp;
        }

        public String getShortSha() {
            return shortSha;
        }

        public long getSize() {
            return size;
        }

        public long getLastModifiedEpochMs() {
            return lastModifiedEpochMs;
        }

        public String getEtag() {
            return etag;
        }
    }
}
