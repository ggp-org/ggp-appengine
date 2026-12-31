package org.ggp.cloud.security;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class OidcTokenVerifierTest {
    @Test
    void rejectsBlankAudienceOnConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new OidcTokenVerifier("", List.of()));
        assertThrows(IllegalArgumentException.class, () -> new OidcTokenVerifier("   ", List.of()));
    }

    @Test
    void rejectsMissingOrMalformedAuthorizationHeaders() {
        OidcTokenVerifier verifier = new OidcTokenVerifier("https://example.invalid", List.of("svc@example.invalid"));
        assertTrue(verifier.verifyAuthorizationHeader(null).isEmpty());
        assertTrue(verifier.verifyAuthorizationHeader("").isEmpty());
        assertTrue(verifier.verifyAuthorizationHeader("Basic abc123").isEmpty());
        assertTrue(verifier.verifyAuthorizationHeader("Bearer ").isEmpty());
        assertTrue(verifier.verifyAuthorizationHeader("Bearer not-a-jwt").isEmpty());
        assertTrue(verifier.verifyToken("a.b.c").isEmpty());
    }
}
