package org.ggp.cloud.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Outbound HTTP client hardened against Server-Side Request Forgery (SSRF),
 * oversized responses, and unbounded redirects.
 */
public final class SsrfSafeHttpClient {
    private static final Set<String> BLOCKED_HOSTNAMES = Set.of(
        "metadata",
        "metadata.google.internal",
        "metadata.goog",
        "localhost"
    );

    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int maxRedirects;
    private final boolean allowLoopbackForTests;

    public SsrfSafeHttpClient() {
        this(Duration.ofSeconds(5), Duration.ofSeconds(10), 2 * 1024 * 1024, 3, false);
    }

    public SsrfSafeHttpClient(
        Duration connectTimeout,
        Duration requestTimeout,
        int maxResponseBytes,
        int maxRedirects
    ) {
        this(connectTimeout, requestTimeout, maxResponseBytes, maxRedirects, false);
    }

    // Package-private test constructor allowing loopback HttpServer testing.
    SsrfSafeHttpClient(
        Duration connectTimeout,
        Duration requestTimeout,
        int maxResponseBytes,
        int maxRedirects,
        boolean allowLoopbackForTests
    ) {
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.maxRedirects = maxRedirects;
        this.allowLoopbackForTests = allowLoopbackForTests;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    public static SsrfSafeHttpClient forLoopbackTests(int maxResponseBytes) {
        return new SsrfSafeHttpClient(Duration.ofSeconds(2), Duration.ofSeconds(5), maxResponseBytes, 3, true);
    }

    public record HttpResult(int statusCode, String contentType, byte[] body, URI finalUri) {
        public String bodyUtf8() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    public HttpResult get(URI uri) throws IOException, InterruptedException {
        return get(uri, Map.of());
    }

    public HttpResult get(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        return sendWithRedirects("GET", uri, null, null, headers, null);
    }

    public HttpResult post(URI uri, String contentType, byte[] payload, Map<String, String> headers)
        throws IOException, InterruptedException {
        return sendWithRedirects("POST", uri, contentType, payload, headers, null);
    }

    public HttpResult post(
        URI uri,
        String contentType,
        byte[] payload,
        Map<String, String> headers,
        Duration timeoutOverride
    ) throws IOException, InterruptedException {
        return sendWithRedirects("POST", uri, contentType, payload, headers, timeoutOverride);
    }

    public void validateTargetUri(URI uri) throws SsrfBlockedException {
        if (uri == null || uri.getScheme() == null) {
            throw new SsrfBlockedException("URI and scheme are required");
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new SsrfBlockedException("Disallowed scheme: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SsrfBlockedException("URI host is required");
        }
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (normalizedHost.endsWith(".")) {
            normalizedHost = normalizedHost.substring(0, normalizedHost.length() - 1);
        }
        // Strip IPv6 brackets if present
        if (normalizedHost.startsWith("[") && normalizedHost.endsWith("]")) {
            normalizedHost = normalizedHost.substring(1, normalizedHost.length() - 1);
        }
        if (!allowLoopbackForTests && (BLOCKED_HOSTNAMES.contains(normalizedHost)
            || normalizedHost.endsWith(".localhost")
            || normalizedHost.endsWith(".internal")
            || normalizedHost.endsWith(".local"))) {
            throw new SsrfBlockedException("Blocked host: " + normalizedHost);
        }
        if (uri.getRawUserInfo() != null) {
            throw new SsrfBlockedException("User-info in URI is not allowed");
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(normalizedHost);
        } catch (UnknownHostException e) {
            throw new SsrfBlockedException("Could not resolve host: " + normalizedHost, e);
        }
        if (addresses.length == 0) {
            throw new SsrfBlockedException("No addresses resolved for host: " + normalizedHost);
        }
        for (InetAddress address : addresses) {
            if (isDisallowedAddress(address)) {
                throw new SsrfBlockedException("Blocked target address for host: " + normalizedHost);
            }
        }
    }

    private boolean isDisallowedAddress(InetAddress address) {
        if (allowLoopbackForTests && address.isLoopbackAddress()) {
            return false;
        }
        if (address.isAnyLocalAddress()
            || address.isLoopbackAddress()
            || address.isLinkLocalAddress()
            || address.isSiteLocalAddress()
            || address.isMulticastAddress()) {
            return true;
        }
        if (address instanceof Inet4Address ipv4) {
            byte[] b = ipv4.getAddress();
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // 0.0.0.0/8 ("this host"), 100.64.0.0/10 (CGNAT), 169.254.0.0/16 (link-local/metadata),
            // 192.0.0.0/24, 198.18.0.0/15 (benchmarking), 240.0.0.0/4 (reserved)
            if (b0 == 0) return true;
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
            if (b0 == 169 && b1 == 254) return true;
            if (b0 == 192 && b1 == 0 && (b[2] & 0xFF) == 0) return true;
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;
            if (b0 >= 240) return true;
        } else if (address instanceof Inet6Address ipv6) {
            byte[] b = ipv6.getAddress();
            int b0 = b[0] & 0xFF;
            // Unique local fc00::/7
            if ((b0 & 0xFE) == 0xFC) return true;
            // IPv4-mapped IPv6 ::ffff:0:0/96 -> inspect embedded IPv4
            boolean v4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (b[i] != 0) {
                    v4Mapped = false;
                    break;
                }
            }
            if (v4Mapped && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
                try {
                    InetAddress embedded = InetAddress.getByAddress(new byte[] { b[12], b[13], b[14], b[15] });
                    return isDisallowedAddress(embedded);
                } catch (UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }

    private HttpResult sendWithRedirects(
        String method,
        URI initialUri,
        String contentType,
        byte[] payload,
        Map<String, String> headers,
        Duration timeoutOverride
    ) throws IOException, InterruptedException {
        URI current = initialUri;
        String currentMethod = method;
        byte[] currentPayload = payload;
        Duration effectiveTimeout = (timeoutOverride != null && !timeoutOverride.isNegative() && !timeoutOverride.isZero())
            ? timeoutOverride
            : requestTimeout;
        for (int hops = 0; hops <= maxRedirects; hops++) {
            validateTargetUri(current);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(current)
                .timeout(effectiveTimeout);
            if ("POST".equals(currentMethod)) {
                if (contentType != null && !contentType.isBlank()) {
                    reqBuilder.header("Content-Type", contentType);
                }
                reqBuilder.POST(HttpRequest.BodyPublishers.ofByteArray(currentPayload != null ? currentPayload : new byte[0]));
            } else {
                reqBuilder.GET();
            }
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    reqBuilder.header(e.getKey(), e.getValue());
                }
            }

            HttpResponse<InputStream> response = httpClient.send(
                reqBuilder.build(),
                HttpResponse.BodyHandlers.ofInputStream()
            );
            int status = response.statusCode();
            if (isRedirect(status)) {
                // Close unused redirect body stream promptly
                try (InputStream ignored = response.body()) {
                    // drained/closed
                }
                if (hops == maxRedirects) {
                    throw new IOException("Too many redirects (max " + maxRedirects + ")");
                }
                String location = response.headers().firstValue("Location").orElseThrow(
                    () -> new IOException("Redirect status " + status + " without Location header")
                );
                current = current.resolve(location);
                if (status == 303 || ((status == 301 || status == 302) && "POST".equals(currentMethod))) {
                    currentMethod = "GET";
                    currentPayload = null;
                }
                continue;
            }

            byte[] bodyBytes = readBounded(response.body(), maxResponseBytes);
            String respContentType = response.headers().firstValue("Content-Type").orElse("application/octet-stream");
            return new HttpResult(status, respContentType, bodyBytes, current);
        }
        throw new IOException("Exceeded redirect limit");
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = stream.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Response body exceeded max size of " + maxBytes + " bytes");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    public static final class SsrfBlockedException extends IOException {
        public SsrfBlockedException(String message) {
            super(message);
        }

        public SsrfBlockedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
