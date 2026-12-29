package org.ggp.cloud.security;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Thread-safe bounded per-key sliding-window rate limiter.
 * Uses an LRU cap so spoofed client IPs cannot exhaust heap memory.
 */
public final class RateLimiter {
    private static final int DEFAULT_MAX_KEYS = 10_000;

    private final int maxRequests;
    private final long windowMillis;
    private final int maxKeys;
    private final Clock clock;
    private final Map<String, Deque<Long>> buckets;

    public record Decision(boolean allowed, int remaining, long retryAfterSeconds) {
        public static Decision allow(int remaining) {
            return new Decision(true, remaining, 0);
        }

        public static Decision deny(long retryAfterSeconds) {
            return new Decision(false, 0, Math.max(1, retryAfterSeconds));
        }
    }

    public RateLimiter(int maxRequests, Duration window) {
        this(maxRequests, window, DEFAULT_MAX_KEYS, Clock.systemUTC());
    }

    public RateLimiter(int maxRequests, Duration window, int maxKeys, Clock clock) {
        if (maxRequests <= 0) {
            throw new IllegalArgumentException("maxRequests must be positive");
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window must be positive");
        }
        if (maxKeys <= 0) {
            throw new IllegalArgumentException("maxKeys must be positive");
        }
        this.maxRequests = maxRequests;
        this.windowMillis = window.toMillis();
        this.maxKeys = maxKeys;
        this.clock = clock;
        this.buckets = new LinkedHashMap<>(128, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> eldest) {
                return size() > RateLimiter.this.maxKeys;
            }
        };
    }

    public synchronized Decision check(String key) {
        String safeKey = (key == null || key.isBlank()) ? "unknown" : key;
        long now = clock.millis();
        long cutoff = now - windowMillis;

        Deque<Long> timestamps = buckets.computeIfAbsent(safeKey, k -> new ArrayDeque<>());
        while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
            timestamps.pollFirst();
        }
        if (timestamps.size() >= maxRequests) {
            long oldest = timestamps.peekFirst();
            long waitMillis = (oldest + windowMillis) - now;
            long retryAfter = (waitMillis + 999) / 1000;
            return Decision.deny(retryAfter);
        }
        timestamps.addLast(now);
        return Decision.allow(maxRequests - timestamps.size());
    }

    public synchronized int trackedKeyCount() {
        return buckets.size();
    }

    /**
     * Safely extracts client IP from {@code X-Forwarded-For} by counting back
     * {@code trustedProxyHops} from the right, avoiding client-spoofed left entries.
     */
    public static String extractClientIp(String xForwardedFor, String remoteAddr, int trustedProxyHops) {
        if (xForwardedFor != null && !xForwardedFor.isBlank()) {
            String[] parts = xForwardedFor.split(",");
            int index = parts.length - Math.max(1, trustedProxyHops);
            if (index >= 0 && index < parts.length) {
                String candidate = parts[index].trim();
                if (!candidate.isEmpty()) {
                    return candidate;
                }
            }
        }
        return (remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr.trim();
    }
}
