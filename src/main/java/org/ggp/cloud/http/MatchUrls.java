package org.ggp.cloud.http;

import java.net.URI;

/**
 * Shared allowlist validation and key extraction for {@code matches.ggp.org}
 * and legacy alias {@code matchbox.ggp.org} URLs (both http and https).
 */
public final class MatchUrls {
    private static final String MATCHES_PREFIX = "/matches/";

    private MatchUrls() {}

    public static boolean isAllowedMatchUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                return false;
            }
            if (uri.getRawUserInfo() != null) {
                return false;
            }
            String host = uri.getHost();
            return host != null
                && (host.equalsIgnoreCase("matches.ggp.org") || host.equalsIgnoreCase("matchbox.ggp.org"))
                && uri.getPath() != null
                && uri.getPath().startsWith(MATCHES_PREFIX);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static String extractMatchKey(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        try {
            String path = URI.create(rawUrl.trim()).getPath();
            if (path == null) {
                return "";
            }
            int idx = path.indexOf(MATCHES_PREFIX);
            if (idx < 0) {
                return "";
            }
            String rest = path.substring(idx + MATCHES_PREFIX.length());
            int slash = rest.indexOf('/');
            String key = slash >= 0 ? rest.substring(0, slash) : rest;
            return key.trim();
        } catch (IllegalArgumentException e) {
            return "";
        }
    }
}
