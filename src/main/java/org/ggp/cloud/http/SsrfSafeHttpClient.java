package org.ggp.cloud.http;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Outbound HTTP/1.1 client hardened against Server-Side Request Forgery (SSRF),
 * DNS rebinding (connects directly to the validated IP), oversized responses,
 * sensitive header leakage across redirects, and unbounded redirects.
 */
public final class SsrfSafeHttpClient {
    private static final Set<String> BLOCKED_HOSTNAMES = Set.of(
        "metadata",
        "metadata.google.internal",
        "metadata.goog",
        "localhost"
    );
    private static final Set<String> SENSITIVE_REDIRECT_HEADERS = Set.of(
        "authorization",
        "proxy-authorization",
        "cookie"
    );
    private static final int MAX_HEADER_LINE_BYTES = 16 * 1024;
    private static final int MAX_HEADER_COUNT = 200;

    private static final ScheduledExecutorService DEADLINE_SCHEDULER =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ssrf-http-deadline");
            t.setDaemon(true);
            return t;
        });
    private static final ExecutorService DNS_EXECUTOR = createDnsExecutor();

    private static ExecutorService createDnsExecutor() {
        AtomicInteger seq = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            16,
            16,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, "ssrf-http-dns-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        );
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private final Duration connectTimeout;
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
        this.connectTimeout = connectTimeout;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.maxRedirects = maxRedirects;
        this.allowLoopbackForTests = allowLoopbackForTests;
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
        return sendWithRedirects("GET", uri, null, null, headers, null, 0);
    }

    public HttpResult post(URI uri, String contentType, byte[] payload, Map<String, String> headers)
        throws IOException, InterruptedException {
        return sendWithRedirects("POST", uri, contentType, payload, headers, null, 0);
    }

    public HttpResult post(
        URI uri,
        String contentType,
        byte[] payload,
        Map<String, String> headers,
        Duration timeoutOverride
    ) throws IOException, InterruptedException {
        return sendWithRedirects("POST", uri, contentType, payload, headers, timeoutOverride, 0);
    }

    public HttpResult post(
        URI uri,
        String contentType,
        byte[] payload,
        Map<String, String> headers,
        Duration timeoutOverride,
        int maxResponseBytesOverride
    ) throws IOException, InterruptedException {
        return sendWithRedirects("POST", uri, contentType, payload, headers, timeoutOverride, maxResponseBytesOverride);
    }

    public void validateTargetUri(URI uri) throws SsrfBlockedException {
        resolveAndValidateTargetUri(uri);
    }

    InetAddress[] resolveAndValidateTargetUri(URI uri) throws SsrfBlockedException {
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
        String normalizedHost = normalizeHost(host);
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
        return addresses;
    }

    private static String normalizeHost(String host) {
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (normalizedHost.endsWith(".")) {
            normalizedHost = normalizedHost.substring(0, normalizedHost.length() - 1);
        }
        if (normalizedHost.startsWith("[") && normalizedHost.endsWith("]")) {
            normalizedHost = normalizedHost.substring(1, normalizedHost.length() - 1);
        }
        return normalizedHost;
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
            int b1 = b[1] & 0xFF;
            // Unique local fc00::/7
            if ((b0 & 0xFE) == 0xFC) return true;
            // Teredo 2001:0000::/32
            if (b0 == 0x20 && b1 == 0x01 && (b[2] & 0xFF) == 0x00 && (b[3] & 0xFF) == 0x00) {
                return true;
            }
            // 6to4 2002::/16 -> inspect embedded IPv4 in bytes 2..5
            if (b0 == 0x20 && b1 == 0x02) {
                return isEmbeddedV4Disallowed(b, 2);
            }
            // NAT64 well-known prefix 64:ff9b::/96 and local-use 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B) {
                return true;
            }
            // IPv4-mapped ::ffff:0:0/96 -> inspect embedded IPv4
            boolean prefixZero10 = true;
            for (int i = 0; i < 10; i++) {
                if (b[i] != 0) {
                    prefixZero10 = false;
                    break;
                }
            }
            if (prefixZero10 && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
                return isEmbeddedV4Disallowed(b, 12);
            }
            // Deprecated IPv4-compatible ::a.b.c.d (bytes 0..11 zero)
            if (prefixZero10 && b[10] == 0 && b[11] == 0) {
                return true;
            }
        }
        return false;
    }

    private boolean isEmbeddedV4Disallowed(byte[] b, int offset) {
        try {
            InetAddress embedded = InetAddress.getByAddress(
                new byte[] { b[offset], b[offset + 1], b[offset + 2], b[offset + 3] }
            );
            return isDisallowedAddress(embedded);
        } catch (UnknownHostException e) {
            return true;
        }
    }

    private HttpResult sendWithRedirects(
        String method,
        URI initialUri,
        String contentType,
        byte[] payload,
        Map<String, String> headers,
        Duration timeoutOverride,
        int maxResponseBytesOverride
    ) throws IOException, InterruptedException {
        URI current = initialUri;
        String currentMethod = method;
        byte[] currentPayload = payload;
        Map<String, String> currentHeaders = headers != null ? new LinkedHashMap<>(headers) : new LinkedHashMap<>();
        Duration effectiveTimeout = (timeoutOverride != null && !timeoutOverride.isNegative() && !timeoutOverride.isZero())
            ? timeoutOverride
            : requestTimeout;
        int effectiveMaxBytes = (maxResponseBytesOverride > 0)
            ? Math.min(maxResponseBytesOverride, maxResponseBytes)
            : maxResponseBytes;
        long totalNanos = effectiveTimeout.toNanos();
        long deadlineNanos = System.nanoTime() + totalNanos;

        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicReference<Socket> activeSocket = new AtomicReference<>();
        ScheduledFuture<?> timeoutTask = DEADLINE_SCHEDULER.schedule(() -> {
            timedOut.set(true);
            closeQuietly(activeSocket.get());
        }, totalNanos, TimeUnit.NANOSECONDS);

        try {
            for (int hops = 0; hops <= maxRedirects; hops++) {
                long remainingNanos = remainingOrTimeout(deadlineNanos, timedOut, effectiveTimeout);
                InetAddress[] resolved = resolveWithDeadline(current, remainingNanos, timedOut, effectiveTimeout);

                remainingNanos = remainingOrTimeout(deadlineNanos, timedOut, effectiveTimeout);
                RawResponse response = executeHttp11Pinned(
                    currentMethod,
                    current,
                    resolved[0],
                    contentType,
                    currentPayload,
                    currentHeaders,
                    remainingNanos,
                    effectiveMaxBytes,
                    timedOut,
                    activeSocket,
                    effectiveTimeout
                );

                int status = response.statusCode;
                if (isRedirect(status)) {
                    if (hops == maxRedirects) {
                        throw new IOException("Too many redirects (max " + maxRedirects + ")");
                    }
                    String location = response.headers.get("location");
                    if (location == null || location.isBlank()) {
                        throw new IOException("Redirect status " + status + " without Location header");
                    }
                    URI next;
                    try {
                        next = current.resolve(location.trim());
                    } catch (IllegalArgumentException e) {
                        throw new IOException("Malformed redirect Location header: " + location, e);
                    }
                    if (!sameOrigin(current, next)) {
                        currentHeaders.entrySet().removeIf(
                            e -> e.getKey() != null && SENSITIVE_REDIRECT_HEADERS.contains(e.getKey().toLowerCase(Locale.ROOT))
                        );
                    }
                    current = next;
                    if (status == 303 || ((status == 301 || status == 302) && "POST".equals(currentMethod))) {
                        currentMethod = "GET";
                        currentPayload = null;
                    }
                    continue;
                }

                String respContentType = response.headers.getOrDefault("content-type", "application/octet-stream");
                return new HttpResult(status, respContentType, response.body, current);
            }
            throw new IOException("Exceeded redirect limit");
        } finally {
            timeoutTask.cancel(false);
            closeQuietly(activeSocket.getAndSet(null));
        }
    }

    private static boolean sameOrigin(URI a, URI b) {
        if (a == null || b == null) {
            return false;
        }
        String sa = a.getScheme() == null ? "" : a.getScheme().toLowerCase(Locale.ROOT);
        String sb = b.getScheme() == null ? "" : b.getScheme().toLowerCase(Locale.ROOT);
        String ha = a.getHost() == null ? "" : normalizeHost(a.getHost());
        String hb = b.getHost() == null ? "" : normalizeHost(b.getHost());
        return sa.equals(sb) && ha.equals(hb) && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private record RawResponse(int statusCode, Map<String, String> headers, byte[] body) {}

    private RawResponse executeHttp11Pinned(
        String method,
        URI uri,
        InetAddress pinnedAddress,
        String contentType,
        byte[] payload,
        Map<String, String> headers,
        long remainingNanos,
        int maxBytes,
        AtomicBoolean timedOut,
        AtomicReference<Socket> activeSocket,
        Duration effectiveTimeout
    ) throws IOException {
        boolean isHttps = "https".equalsIgnoreCase(uri.getScheme());
        int port = effectivePort(uri);
        String hostForHeader = uri.getHost();
        String sniHost = normalizeHost(hostForHeader);
        int defaultPort = isHttps ? 443 : 80;
        String hostHeaderValue = port == defaultPort ? hostForHeader : hostForHeader + ":" + port;

        long connectMs = Math.min(
            Math.max(1L, connectTimeout.toMillis()),
            Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))
        );

        Socket socket = null;
        try {
            Socket plain = new Socket();
            activeSocket.set(plain);
            if (timedOut.get()) {
                throw timeoutException(effectiveTimeout);
            }
            plain.connect(new InetSocketAddress(pinnedAddress, port), (int) connectMs);
            long afterConnectRemaining = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
            plain.setSoTimeout((int) Math.min(Integer.MAX_VALUE, afterConnectRemaining));

            if (isHttps) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket sslSocket = (SSLSocket) factory.createSocket(plain, sniHost, port, true);
                SSLParameters params = sslSocket.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                if (!(isIpLiteral(sniHost))) {
                    params.setServerNames(List.of(new SNIHostName(sniHost)));
                }
                sslSocket.setSSLParameters(params);
                activeSocket.set(sslSocket);
                sslSocket.startHandshake();
                socket = sslSocket;
            } else {
                socket = plain;
            }

            // Build HTTP/1.1 request without Upgrade: h2c headers.
            String rawPath = uri.getRawPath();
            String path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
            if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
                path = path + "?" + uri.getRawQuery();
            }

            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(hostHeaderValue).append("\r\n");
            req.append("Connection: close\r\n");

            boolean hasContentType = false;
            boolean hasContentLength = false;
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || v == null) {
                    continue;
                }
                String safeK = k.replace("\r", "").replace("\n", "");
                String safeV = v.replace("\r", "").replace("\n", "");
                String lower = safeK.toLowerCase(Locale.ROOT);
                if (lower.equals("host") || lower.equals("connection") || lower.equals("transfer-encoding")) {
                    continue;
                }
                if (lower.equals("content-type")) hasContentType = true;
                if (lower.equals("content-length")) hasContentLength = true;
                req.append(safeK).append(": ").append(safeV).append("\r\n");
            }

            byte[] bodyBytes = "POST".equals(method) ? (payload != null ? payload : new byte[0]) : null;
            if (bodyBytes != null) {
                if (!hasContentType && contentType != null && !contentType.isBlank()) {
                    req.append("Content-Type: ").append(contentType.replace("\r", "").replace("\n", "")).append("\r\n");
                }
                if (!hasContentLength) {
                    req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
                }
            }
            req.append("\r\n");

            OutputStream os = socket.getOutputStream();
            os.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (bodyBytes != null && bodyBytes.length > 0) {
                os.write(bodyBytes);
            }
            os.flush();

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            String statusLine = readLineBounded(in, MAX_HEADER_LINE_BYTES);
            if (statusLine == null || !statusLine.startsWith("HTTP/")) {
                throw new IOException("Invalid HTTP response status line");
            }
            int sp1 = statusLine.indexOf(' ');
            if (sp1 < 0) {
                throw new IOException("Malformed HTTP status line: " + statusLine);
            }
            int sp2 = statusLine.indexOf(' ', sp1 + 1);
            String codeStr = (sp2 < 0 ? statusLine.substring(sp1 + 1) : statusLine.substring(sp1 + 1, sp2)).trim();
            int statusCode;
            try {
                statusCode = Integer.parseInt(codeStr);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid HTTP status code: " + codeStr, e);
            }

            Map<String, String> respHeaders = new LinkedHashMap<>();
            for (int count = 0; count < MAX_HEADER_COUNT; count++) {
                String line = readLineBounded(in, MAX_HEADER_LINE_BYTES);
                if (line == null || line.isEmpty()) {
                    break;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String val = line.substring(colon + 1).trim();
                    respHeaders.putIfAbsent(name, val);
                }
            }

            byte[] responseBody;
            if (isRedirect(statusCode) || statusCode == 204 || statusCode == 304 || (statusCode >= 100 && statusCode < 200)) {
                responseBody = new byte[0];
            } else if (isChunked(respHeaders.get("transfer-encoding"))) {
                responseBody = readChunkedBounded(in, maxBytes, timedOut, effectiveTimeout);
            } else {
                String cl = respHeaders.get("content-length");
                if (cl != null) {
                    long contentLength;
                    try {
                        contentLength = Long.parseLong(cl.trim());
                    } catch (NumberFormatException e) {
                        throw new IOException("Invalid Content-Length: " + cl, e);
                    }
                    if (contentLength < 0 || contentLength > maxBytes) {
                        throw new IOException("Response body exceeded max size of " + maxBytes + " bytes");
                    }
                    responseBody = readExactBounded(in, (int) contentLength, timedOut, effectiveTimeout);
                } else {
                    responseBody = readBounded(in, maxBytes, timedOut, effectiveTimeout);
                }
            }

            return new RawResponse(statusCode, respHeaders, responseBody);
        } catch (java.net.SocketTimeoutException e) {
            timedOut.set(true);
            throw timeoutException(effectiveTimeout);
        } catch (IOException e) {
            if (timedOut.get() && !(e instanceof HttpTimeoutException)) {
                throw timeoutException(effectiveTimeout);
            }
            throw e;
        } finally {
            Socket toClose = activeSocket.getAndSet(null);
            closeQuietly(toClose);
            if (socket != null && socket != toClose) {
                closeQuietly(socket);
            }
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                return false;
            }
        }
        return !host.isEmpty();
    }

    private static boolean isChunked(String transferEncoding) {
        return transferEncoding != null && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked");
    }

    private static String readLineBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        int prev = -1;
        int count = 0;
        while (true) {
            int b = in.read();
            if (b == -1) {
                if (count == 0) {
                    return null;
                }
                break;
            }
            if (b == '\n') {
                byte[] arr = out.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (++count > maxBytes) {
                throw new IOException("HTTP header line exceeded max size");
            }
            out.write(b);
            prev = b;
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExactBounded(
        InputStream in,
        int expectedBytes,
        AtomicBoolean timedOut,
        Duration effectiveTimeout
    ) throws IOException {
        byte[] result = new byte[expectedBytes];
        int offset = 0;
        while (offset < expectedBytes) {
            if (timedOut.get()) {
                throw timeoutException(effectiveTimeout);
            }
            int read = in.read(result, offset, expectedBytes - offset);
            if (read == -1) {
                throw new IOException("Unexpected EOF reading HTTP response body");
            }
            offset += read;
        }
        return result;
    }

    private static byte[] readChunkedBounded(
        InputStream in,
        int maxBytes,
        AtomicBoolean timedOut,
        Duration effectiveTimeout
    ) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        int total = 0;
        while (true) {
            if (timedOut.get()) {
                throw timeoutException(effectiveTimeout);
            }
            String sizeLine = readLineBounded(in, MAX_HEADER_LINE_BYTES);
            if (sizeLine == null) {
                throw new IOException("Unexpected EOF reading chunk size");
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize;
            try {
                chunkSize = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid chunk size: " + hex, e);
            }
            if (chunkSize < 0) {
                throw new IOException("Negative chunk size");
            }
            if (chunkSize == 0) {
                // Consume trailing headers/CRLF.
                readLineBounded(in, MAX_HEADER_LINE_BYTES);
                break;
            }
            if (total + chunkSize > maxBytes) {
                throw new IOException("Response body exceeded max size of " + maxBytes + " bytes");
            }
            byte[] chunk = readExactBounded(in, chunkSize, timedOut, effectiveTimeout);
            out.write(chunk);
            total += chunkSize;
            // Consume CRLF after chunk data.
            readLineBounded(in, 4);
        }
        return out.toByteArray();
    }

    private static HttpTimeoutException timeoutException(Duration effectiveTimeout) {
        return new HttpTimeoutException("Request exceeded total deadline of " + effectiveTimeout.toMillis() + "ms");
    }

    private long remainingOrTimeout(long deadlineNanos, AtomicBoolean timedOut, Duration effectiveTimeout)
        throws HttpTimeoutException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L || timedOut.get()) {
            timedOut.set(true);
            throw timeoutException(effectiveTimeout);
        }
        return remainingNanos;
    }

    private InetAddress[] resolveWithDeadline(
        URI uri,
        long remainingNanos,
        AtomicBoolean timedOut,
        Duration effectiveTimeout
    ) throws IOException, InterruptedException {
        CompletableFuture<InetAddress[]> dnsFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return resolveAndValidateTargetUri(uri);
            } catch (SsrfBlockedException e) {
                throw new CompletionException(e);
            }
        }, DNS_EXECUTOR);
        try {
            return dnsFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            timedOut.set(true);
            dnsFuture.cancel(true);
            throw new HttpTimeoutException(
                "Request exceeded total deadline of " + effectiveTimeout.toMillis() + "ms during DNS validation"
            );
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SsrfBlockedException sbe) {
                throw sbe;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IOException("Target validation failed", cause);
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static byte[] readBounded(
        InputStream in,
        int maxBytes,
        AtomicBoolean timedOut,
        Duration effectiveTimeout
    ) throws IOException {
        if (timedOut.get()) {
            throw timeoutException(effectiveTimeout);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            if (timedOut.get()) {
                throw timeoutException(effectiveTimeout);
            }
            total += read;
            if (total > maxBytes) {
                throw new IOException("Response body exceeded max size of " + maxBytes + " bytes");
            }
            out.write(buf, 0, read);
        }
        if (timedOut.get()) {
            throw timeoutException(effectiveTimeout);
        }
        return out.toByteArray();
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // Best-effort close on timeout/cleanup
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
