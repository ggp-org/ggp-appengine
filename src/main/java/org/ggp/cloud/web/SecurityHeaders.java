package org.ggp.cloud.web;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Standard HTTP security and CORS headers aligned with modern browser security guidance.
 */
public final class SecurityHeaders {
    private SecurityHeaders() {}

    public static final String X_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    public static final String REFERRER_POLICY = "Referrer-Policy";
    public static final String X_FRAME_OPTIONS = "X-Frame-Options";
    public static final String CONTENT_SECURITY_POLICY = "Content-Security-Policy";
    public static final String CROSS_ORIGIN_OPENER_POLICY = "Cross-Origin-Opener-Policy";
    public static final String CROSS_ORIGIN_RESOURCE_POLICY = "Cross-Origin-Resource-Policy";
    public static final String PERMISSIONS_POLICY = "Permissions-Policy";

    /**
     * Baseline headers for JSON / plain-text API endpoints.
     */
    public static Map<String, String> apiDefaults() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(X_CONTENT_TYPE_OPTIONS, "nosniff");
        headers.put(REFERRER_POLICY, "strict-origin-when-cross-origin");
        headers.put(X_FRAME_OPTIONS, "DENY");
        headers.put(CONTENT_SECURITY_POLICY, "default-src 'none'; frame-ancestors 'none'");
        headers.put(CROSS_ORIGIN_RESOURCE_POLICY, "cross-origin");
        return headers;
    }

    /**
     * Baseline headers for HTML application responses.
     */
    public static Map<String, String> htmlDefaults(String csp) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(X_CONTENT_TYPE_OPTIONS, "nosniff");
        headers.put(REFERRER_POLICY, "strict-origin-when-cross-origin");
        headers.put(X_FRAME_OPTIONS, "DENY");
        headers.put(CROSS_ORIGIN_OPENER_POLICY, "same-origin-allow-popups");
        headers.put(CROSS_ORIGIN_RESOURCE_POLICY, "same-origin");
        headers.put(PERMISSIONS_POLICY, "camera=(), geolocation=(), microphone=()");
        if (csp != null && !csp.isBlank()) {
            headers.put(CONTENT_SECURITY_POLICY, csp);
        }
        return headers;
    }

    /**
     * Public read-only CORS headers (note: fixes legacy typo {@code Access-Control-Allow-Age}).
     */
    public static Map<String, String> publicCorsHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.put("Access-Control-Allow-Headers", "Content-Type, Authorization, Last-Event-ID");
        headers.put("Access-Control-Max-Age", "86400");
        return headers;
    }

    /**
     * Strict read-only CORS headers for GET/HEAD/OPTIONS endpoints (no POST, no Authorization).
     */
    public static Map<String, String> publicReadOnlyCorsHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
        headers.put("Access-Control-Allow-Headers", "Content-Type, Last-Event-ID");
        headers.put("Access-Control-Max-Age", "86400");
        return headers;
    }

    /**
     * Dynamic CORS headers allowing only an explicit origin allowlist (for credentialed/auth APIs).
     */
    public static Map<String, String> allowlistedCorsHeaders(String requestOrigin, Set<String> allowedOrigins) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Vary", "Origin");
        if (requestOrigin != null && allowedOrigins.contains(requestOrigin)) {
            headers.put("Access-Control-Allow-Origin", requestOrigin);
            headers.put("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
            headers.put("Access-Control-Allow-Headers", "Content-Type, Authorization, Last-Event-ID");
            headers.put("Access-Control-Max-Age", "86400");
            headers.put("Access-Control-Allow-Credentials", "true");
        }
        return headers;
    }
}
