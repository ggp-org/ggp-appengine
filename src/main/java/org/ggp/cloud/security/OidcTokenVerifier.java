package org.ggp.cloud.security;

import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Verifies Google-signed OIDC Bearer JWTs sent by Cloud Scheduler, Cloud Tasks,
 * and Cloud Pub/Sub push subscriptions.
 */
public final class OidcTokenVerifier {
    private static final List<String> VALID_ISSUERS = List.of(
        "https://accounts.google.com",
        "accounts.google.com"
    );

    private final GoogleIdTokenVerifier verifier;
    private final Set<String> allowedEmails;

    public record VerifiedPrincipal(String email, String subject) {}

    public OidcTokenVerifier(String expectedAudience, Collection<String> allowedServiceAccountEmails) {
        if (expectedAudience == null || expectedAudience.isBlank()) {
            throw new IllegalArgumentException("expectedAudience is required");
        }
        this.verifier = new GoogleIdTokenVerifier.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance())
            .setAudience(List.of(expectedAudience))
            .setIssuers(VALID_ISSUERS)
            .build();
        this.allowedEmails = Set.copyOf(allowedServiceAccountEmails);
    }

    public Optional<VerifiedPrincipal> verifyAuthorizationHeader(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        String token = authorizationHeader.substring(7).trim();
        if (token.isEmpty()) {
            return Optional.empty();
        }
        return verifyToken(token);
    }

    public Optional<VerifiedPrincipal> verifyToken(String idTokenString) {
        try {
            GoogleIdToken idToken = verifier.verify(idTokenString);
            if (idToken == null) {
                return Optional.empty();
            }
            GoogleIdToken.Payload payload = idToken.getPayload();
            String email = payload.getEmail();
            Boolean emailVerified = payload.getEmailVerified();
            if (email == null || !Boolean.TRUE.equals(emailVerified)) {
                return Optional.empty();
            }
            if (!allowedEmails.isEmpty() && !allowedEmails.contains(email)) {
                return Optional.empty();
            }
            return Optional.of(new VerifiedPrincipal(email, payload.getSubject()));
        } catch (GeneralSecurityException | IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
