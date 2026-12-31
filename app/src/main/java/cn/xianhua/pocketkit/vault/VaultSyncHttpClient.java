package cn.xianhua.pocketkit.vault;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionSpec;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/**
 * Factory for fail-closed HTTPS-only OkHttp clients used by vault WebDAV and GitHub sync.
 *
 * <p>PocketKit's global manifest keeps {@code usesCleartextTraffic="true"} for local LAN tools.
 * Vault sync clients therefore enforce transport security directly via:
 * <ul>
 *   <li>{@link ConnectionSpec#MODERN_TLS} only (no {@link ConnectionSpec#CLEARTEXT})</li>
 *   <li>{@link OkHttpClient.Builder#followSslRedirects(boolean)} set to {@code false}</li>
 *   <li>{@link HttpsOnlyInterceptor} registered as both application and network interceptor
 *       ahead of any authentication interceptor so credentials are never sent over HTTP.</li>
 * </ul>
 */
public final class VaultSyncHttpClient {

    private VaultSyncHttpClient() {
    }

    /**
     * Validates that {@code url} is a well-formed {@code https://} URL.
     * Never includes the raw URL or embedded credentials in the exception message.
     */
    public static HttpUrl validateHttpsUrl(String url) throws IOException {
        if (url == null || url.trim().isEmpty()) {
            throw new IOException("Vault sync URL must not be empty");
        }
        HttpUrl parsed = HttpUrl.parse(url.trim());
        if (parsed == null || !parsed.isHttps()) {
            throw new IOException("Vault sync requires a valid HTTPS URL");
        }
        return parsed;
    }

    /**
     * Returns an {@link OkHttpClient.Builder} pre-hardened for vault sync.
     */
    public static OkHttpClient.Builder newBuilder() {
        return new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .connectionSpecs(Collections.singletonList(ConnectionSpec.MODERN_TLS))
                .followRedirects(true)
                .followSslRedirects(false)
                .addInterceptor(HttpsOnlyInterceptor.INSTANCE)
                .addNetworkInterceptor(HttpsOnlyInterceptor.INSTANCE);
    }

    public static OkHttpClient createClient() {
        return newBuilder().build();
    }

    /**
     * Creates an HTTPS-only OkHttp client for vault WebDAV sync with Basic authentication.
     * {@link HttpsOnlyInterceptor} runs before the Authorization header is attached.
     */
    public static OkHttpClient createWebDavSyncClient(String username, char[] password) {
        OkHttpClient.Builder builder = newBuilder();
        if (username != null && !username.isEmpty()) {
            final String secret = password == null ? "" : new String(password);
            final String authHeader = Credentials.basic(username, secret);
            builder.addInterceptor(chain -> chain.proceed(
                    chain.request().newBuilder().header("Authorization", authHeader).build()));
        }
        return builder.build();
    }

    /**
     * Creates an HTTPS-only OkHttp client for vault GitHub sync with Bearer token authentication.
     * {@link HttpsOnlyInterceptor} runs before the Authorization header is attached.
     */
    public static OkHttpClient createGitHubSyncClient(char[] personalAccessToken) {
        OkHttpClient.Builder builder = newBuilder();
        if (personalAccessToken != null && personalAccessToken.length > 0) {
            final String authHeader = "Bearer " + new String(personalAccessToken);
            builder.addInterceptor(chain -> chain.proceed(
                    chain.request().newBuilder()
                            .header("Authorization", authHeader)
                            .header("Accept", "application/vnd.github+json")
                            .build()));
        }
        return builder.build();
    }
}
