package org.ggp.cloud.security;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Verifies Firebase Authentication ID tokens and extracts verified identity and admin status.
 */
public final class FirebaseTokenVerifier {
    private final FirebaseAuth firebaseAuth;
    private final Set<String> adminEmails;

    public record VerifiedUser(String uid, String email, boolean emailVerified, boolean admin) {}

    public FirebaseTokenVerifier(FirebaseAuth firebaseAuth) {
        this(firebaseAuth, Set.of());
    }

    public FirebaseTokenVerifier(FirebaseAuth firebaseAuth, Set<String> adminEmails) {
        if (firebaseAuth == null) {
            throw new IllegalArgumentException("firebaseAuth must not be null");
        }
        this.firebaseAuth = firebaseAuth;
        this.adminEmails = adminEmails == null
            ? Set.of()
            : adminEmails.stream()
                .filter(e -> e != null && !e.isBlank())
                .map(e -> e.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    public Optional<VerifiedUser> verifyAuthorizationHeader(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        String token = authorizationHeader.substring(7).trim();
        if (token.isEmpty()) {
            return Optional.empty();
        }
        return verifyToken(token);
    }

    public Optional<VerifiedUser> verifyToken(String idToken) {
        try {
            FirebaseToken decoded = firebaseAuth.verifyIdToken(idToken, true);
            boolean hasAdminClaim = Boolean.TRUE.equals(decoded.getClaims().get("admin"));
            boolean admin = resolveAdmin(hasAdminClaim, decoded.getEmail(), decoded.isEmailVerified(), adminEmails);
            return Optional.of(new VerifiedUser(
                decoded.getUid(),
                decoded.getEmail(),
                decoded.isEmailVerified(),
                admin
            ));
        } catch (FirebaseAuthException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public static boolean resolveAdmin(
        boolean hasAdminClaim,
        String email,
        boolean emailVerified,
        Set<String> adminEmails
    ) {
        if (hasAdminClaim) {
            return true;
        }
        if (!emailVerified || email == null || email.isBlank() || adminEmails == null || adminEmails.isEmpty()) {
            return false;
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        for (String allowed : adminEmails) {
            if (allowed != null && allowed.trim().toLowerCase(Locale.ROOT).equals(normalized)) {
                return true;
            }
        }
        return false;
    }
}
