package cn.xianhua.pocketkit.vault;

import java.io.IOException;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Fail-closed OkHttp interceptor for password vault cloud sync (WebDAV / GitHub).
 *
 * <p>Rejects every non-HTTPS request before credentials or ciphertext leave the device,
 * and rejects any HTTP redirect ({@code 301/302/303/307/308}) whose {@code Location} header
 * resolves to a non-HTTPS URL. Exception messages intentionally omit URLs, query parameters,
 * and authorization headers to guarantee zero secret leakage.
 */
public final class HttpsOnlyInterceptor implements Interceptor {

    public static final HttpsOnlyInterceptor INSTANCE = new HttpsOnlyInterceptor();

    public HttpsOnlyInterceptor() {
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        if (!request.isHttps()) {
            throw new IOException("Vault sync requires HTTPS; cleartext HTTP requests are blocked");
        }

        Response response = chain.proceed(request);
        if (isRedirectCode(response.code())) {
            String location = response.header("Location");
            if (location != null && !location.trim().isEmpty()) {
                HttpUrl resolved = request.url().resolve(location.trim());
                if (resolved == null || !resolved.isHttps()) {
                    response.close();
                    throw new IOException("Vault sync blocked non-HTTPS redirect");
                }
            }
        }
        return response;
    }

    private static boolean isRedirectCode(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }
}
