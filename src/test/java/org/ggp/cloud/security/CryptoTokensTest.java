package org.ggp.cloud.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CryptoTokensTest {
    @Test
    void generatesUrlSafe256BitUniqueTokens() {
        String t1 = CryptoTokens.generateToken();
        String t2 = CryptoTokens.generateToken();
        assertNotEquals(t1, t2);
        // 32 bytes base64url without padding == 43 characters
        assertEquals(43, t1.length());
        assertTrue(t1.matches("[A-Za-z0-9_-]+"));
    }

    @Test
    void matchesConstantTime() {
        String token = CryptoTokens.generateToken();
        assertTrue(CryptoTokens.matches(token, token));
        assertFalse(CryptoTokens.matches(token, token + "x"));
        assertFalse(CryptoTokens.matches(token, null));
        assertFalse(CryptoTokens.matches(null, token));
    }
}
