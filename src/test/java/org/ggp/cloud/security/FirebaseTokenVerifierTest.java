package org.ggp.cloud.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class FirebaseTokenVerifierTest {
    @Test
    void rejectsNullFirebaseAuth() {
        assertThrows(IllegalArgumentException.class, () -> new FirebaseTokenVerifier(null));
    }

    @Test
    void resolveAdminHandlesClaimsAndVerifiedEmailAllowlist() {
        assertTrue(FirebaseTokenVerifier.resolveAdmin(true, null, false, Set.of()));
        assertTrue(FirebaseTokenVerifier.resolveAdmin(false, "Admin@Example.com", true, Set.of("admin@example.com")));
        assertFalse(FirebaseTokenVerifier.resolveAdmin(false, "admin@example.com", false, Set.of("admin@example.com")));
        assertFalse(FirebaseTokenVerifier.resolveAdmin(false, "other@example.com", true, Set.of("admin@example.com")));
        assertFalse(FirebaseTokenVerifier.resolveAdmin(false, "", true, Set.of("admin@example.com")));
        assertFalse(FirebaseTokenVerifier.resolveAdmin(false, "admin@example.com", true, Set.of()));
    }
}
