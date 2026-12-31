package cn.xianhua.pocketkit.pack;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import okhttp3.HttpUrl;

/**
 * Strict HTTPS host and repository allowlist for tool pack downloads.
 *
 * <p>Always pins packs to {@value #PACK_REPOSITORY} and ignores {@code RepositoryUpdater}'s
 * user-editable repository preference.
 */
public final class PackHostPolicy {
    /** Hardcoded canonical PocketKit repository for signed tool packs. */
    public static final String PACK_REPOSITORY = "571242/PocketKit";

    public static final String HOST_API_GITHUB = "api.github.com";
    public static final String HOST_GITHUB = "github.com";
    public static final String HOST_OBJECTS_GITHUB = "objects.githubusercontent.com";

    private static final String API_REPO_PREFIX = "/repos/" + PACK_REPOSITORY + "/";
    private static final String WEB_REPO_PREFIX = "/" + PACK_REPOSITORY + "/";

    private static final PackHostPolicy DEFAULT_POLICY = new PackHostPolicy(
            true,
            true,
            new HashSet<>(Arrays.asList(HOST_API_GITHUB, HOST_GITHUB, HOST_OBJECTS_GITHUB))
    );

    private final boolean requireHttps;
    private final boolean enforceRepoPathPrefix;
    private final Set<String> allowedHosts;

    PackHostPolicy(boolean requireHttps, boolean enforceRepoPathPrefix, Set<String> allowedHosts) {
        this.requireHttps = requireHttps;
        this.enforceRepoPathPrefix = enforceRepoPathPrefix;
        Set<String> normalized = new HashSet<>();
        for (String host : allowedHosts) {
            normalized.add(host.toLowerCase(Locale.ROOT));
        }
        this.allowedHosts = Collections.unmodifiableSet(normalized);
    }

    /** Returns the production policy hardcoded to {@value #PACK_REPOSITORY} over HTTPS. */
    public static PackHostPolicy production() {
        return DEFAULT_POLICY;
    }

    public Set<String> allowedHosts() {
        return allowedHosts;
    }

    /**
     * Validates a raw URL string against the strict scheme, host, and repository path policy.
     */
    public HttpUrl validate(String rawUrl) throws PackSecurityException {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.HOST_NOT_ALLOWED,
                    "Pack URL must not be empty");
        }
        HttpUrl parsed = HttpUrl.parse(rawUrl.trim());
        if (parsed == null) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.HOST_NOT_ALLOWED,
                    "Malformed pack URL: " + rawUrl);
        }
        return validate(parsed);
    }

    /**
     * Validates a parsed {@link HttpUrl} against the strict scheme, host, and repository path policy.
     */
    public HttpUrl validate(HttpUrl url) throws PackSecurityException {
        if (url == null) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.HOST_NOT_ALLOWED,
                    "Pack URL must not be null");
        }
        if (requireHttps && !url.isHttps()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.INSECURE_SCHEME,
                    "Pack downloads require HTTPS: " + url.scheme());
        }
        if (!requireHttps && !"http".equalsIgnoreCase(url.scheme()) && !"https".equalsIgnoreCase(url.scheme())) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.INSECURE_SCHEME,
                    "Unsupported URL scheme: " + url.scheme());
        }
        if (!url.username().isEmpty() || !url.password().isEmpty()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.HOST_NOT_ALLOWED,
                    "Embedded URL credentials are forbidden");
        }
        if (requireHttps && url.port() != 443) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.HOST_NOT_ALLOWED,
                    "Non-standard HTTPS port rejected: " + url.port());
        }

        String host = url.host().toLowerCase(Locale.ROOT);
        if (!allowedHosts.contains(host)) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.HOST_NOT_ALLOWED,
                    "Host not in pack allowlist: " + host);
        }

        List<String> segments = url.encodedPathSegments();
        for (String seg : segments) {
            if ("..".equals(seg) || ".".equals(seg)) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.REPO_NOT_ALLOWED,
                        "Path traversal segment rejected in pack URL");
            }
        }

        if (enforceRepoPathPrefix) {
            String path = url.encodedPath();
            if (HOST_API_GITHUB.equals(host)) {
                if (!path.startsWith(API_REPO_PREFIX)) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.REPO_NOT_ALLOWED,
                            "api.github.com URL must target " + PACK_REPOSITORY + ": " + path);
                }
            } else if (HOST_GITHUB.equals(host)) {
                if (!path.startsWith(WEB_REPO_PREFIX)) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.REPO_NOT_ALLOWED,
                            "github.com URL must target " + PACK_REPOSITORY + ": " + path);
                }
            }
        }
        return url;
    }

    public static String latestReleaseApiUrl() {
        return "https://" + HOST_API_GITHUB + API_REPO_PREFIX + "releases/latest";
    }

    public static String releaseByTagApiUrl(String tag) throws PackSecurityException {
        if (tag == null || !tag.matches("[A-Za-z0-9._-]{1,100}")) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.REPO_NOT_ALLOWED,
                    "Invalid release tag: " + tag);
        }
        return "https://" + HOST_API_GITHUB + API_REPO_PREFIX + "releases/tags/" + tag;
    }
}
