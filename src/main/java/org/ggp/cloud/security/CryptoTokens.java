package org.ggp.cloud.security;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Cryptographically strong token generation and constant-time comparison.
 */
public final class CryptoTokens {
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int DEFAULT_TOKEN_BYTES = 32; // 256 bits

    private CryptoTokens() {}

    /**
     * Generates a 256-bit URL-safe Base64 token without padding.
     */
    public static String generateToken() {
        return generateToken(DEFAULT_TOKEN_BYTES);
    }

    public static String generateToken(int numBytes) {
        if (numBytes < 16) {
            throw new IllegalArgumentException("numBytes must be at least 16 (128 bits)");
        }
        byte[] bytes = new byte[numBytes];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Constant-time comparison to prevent timing side-channel attacks.
     */
    public static boolean matches(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        byte[] a = expected.getBytes(StandardCharsets.UTF_8);
        byte[] b = actual.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }
}
