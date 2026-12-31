package org.ggp.cloud.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MatchUrlsTest {
    @Test
    void validatesAllowedMatchUrls() {
        assertTrue(MatchUrls.isAllowedMatchUrl("http://matches.ggp.org/matches/abc123/"));
        assertTrue(MatchUrls.isAllowedMatchUrl("https://matches.ggp.org/matches/abc123/"));
        assertTrue(MatchUrls.isAllowedMatchUrl("http://matchbox.ggp.org/matches/abc123/"));
        assertTrue(MatchUrls.isAllowedMatchUrl("https://matchbox.ggp.org/matches/abc123"));

        assertFalse(MatchUrls.isAllowedMatchUrl(null));
        assertFalse(MatchUrls.isAllowedMatchUrl(""));
        assertFalse(MatchUrls.isAllowedMatchUrl("ftp://matches.ggp.org/matches/abc/"));
        assertFalse(MatchUrls.isAllowedMatchUrl("https://user:pass@matches.ggp.org/matches/abc/"));
        assertFalse(MatchUrls.isAllowedMatchUrl("https://evil.example/matches/abc/"));
        assertFalse(MatchUrls.isAllowedMatchUrl("https://matches.ggp.org/other/abc/"));
    }

    @Test
    void extractsMatchKey() {
        assertEquals("abc123", MatchUrls.extractMatchKey("https://matches.ggp.org/matches/abc123/"));
        assertEquals("abc123", MatchUrls.extractMatchKey("http://matchbox.ggp.org/matches/abc123/feed.atom"));
        assertEquals("abc123", MatchUrls.extractMatchKey("https://matches.ggp.org/matches/abc123"));
        assertEquals("", MatchUrls.extractMatchKey("https://matches.ggp.org/other/abc123"));
        assertEquals("", MatchUrls.extractMatchKey(null));
        assertEquals("", MatchUrls.extractMatchKey("not a valid uri :::"));
    }
}
