package cn.xianhua.pocketkit.pack;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Streaming HTTPS pack downloader using {@link OkHttpClient} with manual redirect validation
 * against {@link PackHostPolicy}, exact byte size enforcement, and SHA-256 verification.
 */
public final class PackDownloader {
    public static final long MAX_PACK_BYTES = 100L * 1024 * 1024;
    public static final int MAX_REDIRECTS = 5;
    private static final Pattern SHA256_SIDECAR_PATTERN = Pattern.compile("^\\s*([0-9a-fA-F]{64})(?:\\s+.*)?$");

    private final OkHttpClient client;
    private final PackHostPolicy hostPolicy;

    public PackDownloader() {
        this(defaultClient(), PackHostPolicy.production());
    }

    public PackDownloader(OkHttpClient baseClient, PackHostPolicy hostPolicy) {
        // Always disable automatic redirects so every hop is validated before any connection is opened.
        this.client = baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        this.hostPolicy = hostPolicy;
    }

    private static OkHttpClient defaultClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    public static final class DownloadResult {
        public final long bytes;
        public final String sha256Hex;
        public final String finalUrl;

        DownloadResult(long bytes, String sha256Hex, String finalUrl) {
            this.bytes = bytes;
            this.sha256Hex = sha256Hex;
            this.finalUrl = finalUrl;
        }
    }

    /**
     * Fetches small UTF-8 text payloads (release JSON or {@code .sha256} sidecar) strictly
     * within the host allowlist across all redirects.
     */
    public String fetchText(String url, long maxBytes) throws IOException {
        try (Response response = executeWithAllowlistedRedirects(url)) {
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty HTTP response body");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = body.byteStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > maxBytes) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.SIZE_MISMATCH,
                                "Text response exceeds max size (" + maxBytes + " bytes)");
                    }
                    out.write(buf, 0, n);
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Streams a pack archive directly into {@code destinationTempFile} while enforcing
     * exact byte size and SHA-256 digest matching.
     *
     * @param url allowlisted pack URL
     * @param destinationTempFile private temporary file to write into
     * @param expectedBytes exact expected byte count, or {@code <= 0} if only bounded by {@link #MAX_PACK_BYTES}
     * @param expectedSha256Hex required 64-char hex SHA-256 digest
     */
    public DownloadResult downloadToFile(String url,
                                         Path destinationTempFile,
                                         long expectedBytes,
                                         String expectedSha256Hex) throws IOException {
        String normalizedExpectedSha = normalizeSha256Hex(expectedSha256Hex);
        if (expectedBytes > MAX_PACK_BYTES) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIZE_MISMATCH,
                    "Expected pack size exceeds limit: " + expectedBytes);
        }
        try (Response response = executeWithAllowlistedRedirects(url)) {
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty pack download response");
            }
            long contentLength = body.contentLength();
            if (expectedBytes > 0 && contentLength >= 0 && contentLength != expectedBytes) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIZE_MISMATCH,
                        "Content-Length mismatch: expected " + expectedBytes + ", got " + contentLength);
            }
            if (contentLength > MAX_PACK_BYTES) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIZE_MISMATCH,
                        "Content-Length exceeds limit: " + contentLength);
            }
            DownloadResult result = streamAndVerify(
                    body.byteStream(),
                    destinationTempFile,
                    expectedBytes,
                    normalizedExpectedSha,
                    response.request().url().toString());
            return result;
        }
    }

    /**
     * Streams an arbitrary {@link InputStream} to {@code destinationTempFile} while enforcing
     * exact byte size and constant-time SHA-256 verification.
     */
    public static DownloadResult streamAndVerify(InputStream in,
                                                 Path destinationTempFile,
                                                 long expectedBytes,
                                                 String expectedSha256Hex,
                                                 String sourceLabel) throws IOException {
        String normalizedExpectedSha = normalizeSha256Hex(expectedSha256Hex);
        if (expectedBytes > MAX_PACK_BYTES) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIZE_MISMATCH,
                    "Expected pack size exceeds limit: " + expectedBytes);
        }
        long maxAllowed = expectedBytes > 0 ? expectedBytes : MAX_PACK_BYTES;
        MessageDigest md = sha256Digest();
        long total = 0L;
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(destinationTempFile))) {
            byte[] buf = new byte[32768];
            int count;
            while ((count = in.read(buf)) != -1) {
                total += count;
                if (total > maxAllowed || total > MAX_PACK_BYTES) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIZE_MISMATCH,
                            "Downloaded stream exceeded allowed byte limit (" + maxAllowed + ")");
                }
                md.update(buf, 0, count);
                out.write(buf, 0, count);
            }
            out.flush();
        }
        if (total <= 0) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIZE_MISMATCH,
                    "Downloaded pack is empty");
        }
        if (expectedBytes > 0 && total != expectedBytes) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIZE_MISMATCH,
                    "Pack byte size mismatch: expected " + expectedBytes + ", got " + total);
        }
        byte[] actualDigest = md.digest();
        byte[] expectedDigest = fromHex(normalizedExpectedSha);
        if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SHA256_MISMATCH,
                    "Pack SHA-256 mismatch: expected " + normalizedExpectedSha + ", got " + toHex(actualDigest));
        }
        return new DownloadResult(total, toHex(actualDigest), sourceLabel);
    }

    /**
     * Parses a {@code .sha256} sidecar file (e.g. {@code <64-hex>} or {@code <64-hex>  pack.apk}).
     */
    public static String parseSha256Sidecar(String sidecarText) throws PackSecurityException {
        if (sidecarText == null) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SHA256_MISMATCH,
                    "SHA-256 sidecar is null");
        }
        String firstLine = sidecarText.split("\\r?\\n", 2)[0];
        Matcher m = SHA256_SIDECAR_PATTERN.matcher(firstLine);
        if (!m.matches()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SHA256_MISMATCH,
                    "Invalid SHA-256 sidecar format");
        }
        return m.group(1).toLowerCase(Locale.ROOT);
    }

    private Response executeWithAllowlistedRedirects(String initialUrl) throws IOException {
        HttpUrl current = hostPolicy.validate(initialUrl);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            Request request = new Request.Builder()
                    .url(current)
                    .header("Accept", "application/octet-stream, application/vnd.github+json")
                    .header("User-Agent", "PocketKit-PackDownloader")
                    .get()
                    .build();
            Response response = client.newCall(request).execute();
            int code = response.code();
            if (isRedirect(code)) {
                String location = response.header("Location");
                response.close();
                if (location == null || location.trim().isEmpty()) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.HOST_NOT_ALLOWED,
                            "Redirect response missing Location header");
                }
                if (hop == MAX_REDIRECTS) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.REDIRECT_LIMIT,
                            "Exceeded maximum redirect hops (" + MAX_REDIRECTS + ")");
                }
                HttpUrl resolved = current.resolve(location.trim());
                current = hostPolicy.validate(resolved);
                continue;
            }
            if (!response.isSuccessful()) {
                response.close();
                throw new IOException("HTTP " + code + " fetching " + current);
            }
            return response;
        }
        throw new PackSecurityException(
                PackSecurityException.Reason.REDIRECT_LIMIT,
                "Exceeded maximum redirect hops");
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    static String normalizeSha256Hex(String hex) throws PackSecurityException {
        if (hex == null || !hex.trim().matches("[0-9a-fA-F]{64}")) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SHA256_MISMATCH,
                    "Expected SHA-256 must be a 64-character hex string");
        }
        return hex.trim().toLowerCase(Locale.ROOT);
    }

    static MessageDigest sha256Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 unavailable", ex);
        }
    }

    static byte[] fromHex(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
