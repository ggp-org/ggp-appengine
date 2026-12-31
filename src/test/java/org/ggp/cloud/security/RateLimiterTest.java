package org.ggp.cloud.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class RateLimiterTest {
    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant start) {
            this.instant = start;
        }

        void advance(Duration duration) {
            this.instant = this.instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    @Test
    void enforcesBurstAndWindowRefill() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        RateLimiter limiter = new RateLimiter(3, Duration.ofSeconds(10), 100, clock);

        assertTrue(limiter.check("203.0.113.10").allowed());
        assertTrue(limiter.check("203.0.113.10").allowed());
        assertTrue(limiter.check("203.0.113.10").allowed());

        RateLimiter.Decision denied = limiter.check("203.0.113.10");
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterSeconds() >= 1);

        clock.advance(Duration.ofSeconds(11));
        assertTrue(limiter.check("203.0.113.10").allowed());
    }

    @Test
    void boundsTrackedKeyCapacity() {
        RateLimiter limiter = new RateLimiter(5, Duration.ofMinutes(1), 10, Clock.systemUTC());
        for (int i = 0; i < 50; i++) {
            limiter.check("client-" + i);
        }
        assertEquals(10, limiter.trackedKeyCount());
    }

    @Test
    void extractsRightmostUntrustedClientIp() {
        String xff = "1.2.3.4, 198.51.100.7, 10.0.0.1";
        assertEquals("198.51.100.7", RateLimiter.extractClientIp(xff, "127.0.0.1", 2));
        assertEquals("10.0.0.1", RateLimiter.extractClientIp(xff, "127.0.0.1", 1));
        assertEquals("192.0.2.5", RateLimiter.extractClientIp(null, "192.0.2.5", 1));
    }

    @Test
    void ipv6AddressesShareSlash64Bucket() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        RateLimiter limiter = new RateLimiter(2, Duration.ofMinutes(1), 100, clock);

        assertTrue(limiter.check("2001:db8:abcd:0012::1").allowed());
        assertTrue(limiter.check("2001:db8:abcd:0012::2").allowed());
        assertFalse(limiter.check("2001:db8:abcd:0012:ffff:ffff:ffff:ffff").allowed());
        assertTrue(limiter.check("2001:db8:abcd:0013::1").allowed());
        assertEquals(2, limiter.trackedKeyCount());
    }
}
