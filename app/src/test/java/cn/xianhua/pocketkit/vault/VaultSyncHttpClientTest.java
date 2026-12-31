package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.ConnectionSpec;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VaultSyncHttpClientTest {

    private static final class StubChain implements Interceptor.Chain {
        private final Request request;
        private final Response responseToReturn;
        final AtomicBoolean proceeded = new AtomicBoolean(false);

        StubChain(Request request, Response responseToReturn) {
            this.request = request;
            this.responseToReturn = responseToReturn;
        }

        @Override
        public Request request() {
            return request;
        }

        @Override
        public Response proceed(Request request) {
            proceeded.set(true);
            return responseToReturn;
        }

        @Override
        public Connection connection() {
            return null;
        }

        @Override
        public Call call() {
            return null;
        }

        @Override
        public int connectTimeoutMillis() {
            return 0;
        }

        @Override
        public Interceptor.Chain withConnectTimeout(int timeout, TimeUnit unit) {
            return this;
        }

        @Override
        public int readTimeoutMillis() {
            return 0;
        }

        @Override
        public Interceptor.Chain withReadTimeout(int timeout, TimeUnit unit) {
            return this;
        }

        @Override
        public int writeTimeoutMillis() {
            return 0;
        }

        @Override
        public Interceptor.Chain withWriteTimeout(int timeout, TimeUnit unit) {
            return this;
        }
    }

    @Test
    public void clientUsesModernTlsOnlyAndDisablesSslRedirects() {
        OkHttpClient webDavClient = VaultSyncHttpClient.createWebDavSyncClient(
                "user", "SuperSecretWebDavPass".toCharArray());
        OkHttpClient githubClient = VaultSyncHttpClient.createGitHubSyncClient(
                "ghp_SuperSecretGitHubToken".toCharArray());

        for (OkHttpClient client : new OkHttpClient[]{webDavClient, githubClient}) {
            List<ConnectionSpec> specs = client.connectionSpecs();
            assertEquals(1, specs.size());
            assertEquals(ConnectionSpec.MODERN_TLS, specs.get(0));
            assertFalse("SSL downgrade redirects must be disabled", client.followSslRedirects());
            assertTrue("HttpsOnlyInterceptor must be installed as application interceptor",
                    client.interceptors().contains(HttpsOnlyInterceptor.INSTANCE));
            assertTrue("HttpsOnlyInterceptor must be installed as network interceptor",
                    client.networkInterceptors().contains(HttpsOnlyInterceptor.INSTANCE));
        }
    }

    @Test
    public void blocksDirectCleartextHttpRequestsBeforeNetworkIo() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            String secretToken = "ghp_NeverLeakThisToken12345";
            OkHttpClient client = VaultSyncHttpClient.createGitHubSyncClient(secretToken.toCharArray());

            Request httpReq = new Request.Builder()
                    .url("http://127.0.0.1:" + port + "/vault.pkv1?token=" + secretToken)
                    .get()
                    .build();
            try {
                client.newCall(httpReq).execute();
                fail("Cleartext http:// request must be blocked");
            } catch (IOException ex) {
                assertTrue(ex.getMessage().contains("HTTPS"));
                assertFalse("Exception message must never leak secret token",
                        ex.getMessage().contains(secretToken));
            }
        }
    }

    @Test
    public void interceptorBlocksHttpRequestWithoutCallingProceed() {
        Request httpReq = new Request.Builder()
                .url("http://vault.example.com/vault.pkv1")
                .build();
        StubChain chain = new StubChain(httpReq, null);
        try {
            HttpsOnlyInterceptor.INSTANCE.intercept(chain);
            fail("Expected IOException for http:// request");
        } catch (IOException ex) {
            assertFalse("Interceptor must fail before chain.proceed", chain.proceeded.get());
            assertTrue(ex.getMessage().contains("HTTPS"));
        }
    }

    @Test
    public void interceptorBlocksHttpsToHttpRedirects() {
        int[] redirectCodes = {301, 302, 303, 307, 308};
        for (int code : redirectCodes) {
            Request httpsReq = new Request.Builder()
                    .url("https://vault.example.com/vault.pkv1")
                    .build();
            Response downgrade = new Response.Builder()
                    .request(httpsReq)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Moved")
                    .header("Location", "http://vault.example.com/vault.pkv1")
                    .body(ResponseBody.create("", MediaType.parse("text/plain")))
                    .build();
            StubChain chain = new StubChain(httpsReq, downgrade);
            try {
                HttpsOnlyInterceptor.INSTANCE.intercept(chain);
                fail("Expected IOException for https -> http redirect code " + code);
            } catch (IOException ex) {
                assertTrue(ex.getMessage().contains("non-HTTPS redirect"));
            }
        }
    }

    @Test
    public void interceptorAllowsHttpsToHttpsRedirectsAndNormalResponses() throws Exception {
        Request httpsReq = new Request.Builder()
                .url("https://vault.example.com/v1/vault.pkv1")
                .build();
        Response httpsRedirect = new Response.Builder()
                .request(httpsReq)
                .protocol(Protocol.HTTP_1_1)
                .code(302)
                .message("Found")
                .header("Location", "https://cdn.example.com/v2/vault.pkv1")
                .body(ResponseBody.create("", MediaType.parse("text/plain")))
                .build();
        StubChain chain = new StubChain(httpsReq, httpsRedirect);
        Response result = HttpsOnlyInterceptor.INSTANCE.intercept(chain);
        assertEquals(302, result.code());
        assertTrue(chain.proceeded.get());
        result.close();
    }

    @Test
    public void validateHttpsUrlRejectsCleartextAndRedactsCredentials() {
        String credUrl = "http://alice:TopSecretPass99@vault.example.com/dav";
        try {
            VaultSyncHttpClient.validateHttpsUrl(credUrl);
            fail("Expected IOException for http:// URL");
        } catch (IOException ex) {
            assertFalse("URL credentials must never appear in error message",
                    ex.getMessage().contains("TopSecretPass99"));
            assertFalse(ex.getMessage().contains("alice"));
        }
    }
}
