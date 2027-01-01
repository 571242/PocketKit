package cn.xianhua.pocketkit.vault;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Zero-knowledge WebDAV sync transport over OkHttp ({@code GET}/{@code PUT}/{@code MKCOL}).
 *
 * <p>Uses OkHttp rather than {@code HttpURLConnection} per PocketKit architecture rules so
 * WebDAV methods like {@code MKCOL} work reliably on Android. Validates the {@code PKV1}
 * binary header client-side before any upload so plaintext can never cross the network.
 */
public final class WebDavVaultSyncTransport implements VaultSyncTransport {

    private static final MediaType OCTET_STREAM = MediaType.parse("application/octet-stream");

    private final OkHttpClient http;
    private final String fileUrl;
    private final String authHeader;
    private final boolean allowCleartextHttp;

    public WebDavVaultSyncTransport(String fileUrl, String username, String password) {
        this(defaultClient(false), fileUrl, username, password, false);
    }

    public WebDavVaultSyncTransport(
            String fileUrl,
            String username,
            String password,
            boolean allowCleartextHttp) {
        this(defaultClient(allowCleartextHttp), fileUrl, username, password, allowCleartextHttp);
    }

    public WebDavVaultSyncTransport(OkHttpClient http, String fileUrl, String username, String password) {
        this(http, fileUrl, username, password, false);
    }

    public WebDavVaultSyncTransport(
            OkHttpClient http,
            String fileUrl,
            String username,
            String password,
            boolean allowCleartextHttp) {
        this.http = Objects.requireNonNull(http, "http");
        this.allowCleartextHttp = allowCleartextHttp;
        this.fileUrl = validateEndpointUrl(fileUrl, allowCleartextHttp, "WebDAV file URL");
        if (username != null && !username.isEmpty()) {
            this.authHeader = Credentials.basic(username, password == null ? "" : password);
        } else {
            this.authHeader = null;
        }
    }

    public boolean isCleartextHttpAllowed() {
        return allowCleartextHttp;
    }

    private static String validateEndpointUrl(String rawUrl, boolean allowCleartextHttp, String label) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IllegalArgumentException(label + " must not be empty");
        }
        String trimmed = rawUrl.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://")) {
            return trimmed;
        }
        if (lower.startsWith("http://")) {
            if (!allowCleartextHttp) {
                throw new IllegalArgumentException(
                        "HTTPS is required for WebDAV vault sync; enable cleartext HTTP explicitly only for local LAN testing");
            }
            return trimmed;
        }
        throw new IllegalArgumentException(label + " must start with https://");
    }

    private static OkHttpClient defaultClient(boolean allowCleartextHttp) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS);
        if (!allowCleartextHttp) {
            builder.followSslRedirects(false)
                    .addInterceptor(HttpsOnlyInterceptor.INSTANCE)
                    .addNetworkInterceptor(HttpsOnlyInterceptor.INSTANCE);
        }
        return builder.build();
    }

    @Override
    public RemoteSnapshot download() throws VaultException {
        Request.Builder req = new Request.Builder().url(fileUrl).get();
        applyAuth(req);
        try (Response response = http.newCall(req.build()).execute()) {
            int code = response.code();
            if (code == 404) {
                return RemoteSnapshot.notFound();
            }
            if (code == 401 || code == 403) {
                throw new VaultException(VaultException.ErrorCode.SYNC_AUTH_FAILED, "WebDAV authentication failed");
            }
            if (code < 200 || code >= 300) {
                throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "WebDAV download failed with HTTP " + code);
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "WebDAV download returned empty body");
            }
            byte[] bytes = readBounded(body.byteStream(), Pkv1Envelope.MAX_ENVELOPE_BYTES);
            // Validate remote file is a valid PKV1 envelope before handing it to sync engine.
            Pkv1Envelope.inspectHeader(bytes);
            String etag = response.header("ETag");
            return RemoteSnapshot.of(bytes, etag);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "WebDAV download network error");
        }
    }

    @Override
    public RemoteSnapshot upload(byte[] pkv1Bytes, String expectedVersionToken) throws VaultException {
        // Hard zero-knowledge guard: refuse to upload anything that is not a valid PKV1 envelope.
        Pkv1Envelope.inspectHeader(pkv1Bytes);

        Request.Builder req = new Request.Builder()
                .url(fileUrl)
                .put(RequestBody.create(pkv1Bytes, OCTET_STREAM));
        applyAuth(req);
        if (expectedVersionToken != null && !expectedVersionToken.isEmpty()) {
            req.header("If-Match", expectedVersionToken);
        }

        try (Response response = http.newCall(req.build()).execute()) {
            int code = response.code();
            if (code == 401 || code == 403) {
                throw new VaultException(VaultException.ErrorCode.SYNC_AUTH_FAILED, "WebDAV authentication failed");
            }
            if (code == 412 || code == 409) {
                throw new VaultException(VaultException.ErrorCode.SYNC_CONFLICT, "WebDAV remote vault changed concurrently");
            }
            if (code < 200 || code >= 300) {
                throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "WebDAV upload failed with HTTP " + code);
            }
            String newEtag = response.header("ETag");
            return RemoteSnapshot.of(pkv1Bytes, newEtag);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "WebDAV upload network error");
        }
    }

    /**
     * Ensures the given WebDAV collection URL exists via {@code MKCOL} (OkHttp).
     * Treats 201 Created and 405 Method Not Allowed (already exists) as success.
     */
    public void ensureCollection(String collectionUrl) throws VaultException {
        final String validatedUrl;
        try {
            validatedUrl = validateEndpointUrl(collectionUrl, allowCleartextHttp, "Collection URL");
        } catch (IllegalArgumentException ex) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, ex.getMessage());
        }
        Request.Builder req = new Request.Builder()
                .url(validatedUrl)
                .method("MKCOL", null);
        applyAuth(req);
        try (Response response = http.newCall(req.build()).execute()) {
            int code = response.code();
            if (code == 401 || code == 403) {
                throw new VaultException(VaultException.ErrorCode.SYNC_AUTH_FAILED, "WebDAV authentication failed");
            }
            if (code != 201 && code != 200 && code != 204 && code != 405) {
                throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "WebDAV MKCOL failed with HTTP " + code);
            }
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.SYNC_NETWORK_ERROR, "WebDAV MKCOL network error");
        }
    }

    private void applyAuth(Request.Builder builder) {
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws VaultException, IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Remote vault exceeds maximum allowed size");
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }
}
