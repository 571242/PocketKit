package cn.xianhua.pocketkit.llm;

/**
 * Immutable configuration for {@link OpenAiClient}.
 *
 * <p>{@link #toString()} deliberately redacts {@code apiKey} so credentials are never printed in
 * logs or diagnostics.
 */
public final class OpenAiConfig {

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 15_000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 60_000;
    public static final String DEFAULT_USER_AGENT = "PocketKit/1.0 (Android; llm)";

    private final String baseUrl;
    private final String apiKey;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final String userAgent;

    private OpenAiConfig(Builder builder) {
        this.baseUrl = OpenAiUrlNormalizer.normalizeBaseUrl(builder.baseUrl);
        this.apiKey = builder.apiKey == null ? "" : builder.apiKey.trim();
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.readTimeoutMs = builder.readTimeoutMs;
        this.userAgent = builder.userAgent;
    }

    public static Builder builder(String baseUrl) {
        return new Builder(baseUrl);
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public String getUserAgent() {
        return userAgent;
    }

    @Override
    public String toString() {
        return "OpenAiConfig{baseUrl='" + baseUrl
                + "', apiKey=" + (apiKey.isEmpty() ? "<none>" : "<redacted>")
                + ", connectTimeoutMs=" + connectTimeoutMs
                + ", readTimeoutMs=" + readTimeoutMs + '}';
    }

    public static final class Builder {
        private final String baseUrl;
        private String apiKey = "";
        private int connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private int readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;
        private String userAgent = DEFAULT_USER_AGENT;

        public Builder(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder connectTimeoutMs(int connectTimeoutMs) {
            if (connectTimeoutMs <= 0) {
                throw new IllegalArgumentException("connectTimeoutMs must be positive");
            }
            this.connectTimeoutMs = connectTimeoutMs;
            return this;
        }

        public Builder readTimeoutMs(int readTimeoutMs) {
            if (readTimeoutMs <= 0) {
                throw new IllegalArgumentException("readTimeoutMs must be positive");
            }
            this.readTimeoutMs = readTimeoutMs;
            return this;
        }

        public Builder userAgent(String userAgent) {
            if (userAgent == null || userAgent.trim().isEmpty()) {
                throw new IllegalArgumentException("userAgent must not be blank");
            }
            this.userAgent = userAgent.trim();
            return this;
        }

        public OpenAiConfig build() {
            return new OpenAiConfig(this);
        }
    }
}
