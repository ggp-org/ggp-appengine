package org.ggp.cloud.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class SecurityHeadersTest {
    @Test
    void apiDefaultsNeverEmitHsts() {
        Map<String, String> headers = SecurityHeaders.apiDefaults();
        for (String key : headers.keySet()) {
            assertFalse(
                key.equalsIgnoreCase("Strict-Transport-Security"),
                "apiDefaults() must never emit HSTS header"
            );
        }
        assertEquals("nosniff", headers.get(SecurityHeaders.X_CONTENT_TYPE_OPTIONS));
    }

    @Test
    void publicReadOnlyCorsHeadersExcludePostAndAuthorization() {
        Map<String, String> headers = SecurityHeaders.publicReadOnlyCorsHeaders();
        assertEquals("*", headers.get("Access-Control-Allow-Origin"));
        assertEquals("GET, HEAD, OPTIONS", headers.get("Access-Control-Allow-Methods"));
        assertFalse(headers.get("Access-Control-Allow-Headers").contains("Authorization"));
        assertTrue(headers.get("Access-Control-Allow-Headers").contains("Content-Type"));
    }
}
