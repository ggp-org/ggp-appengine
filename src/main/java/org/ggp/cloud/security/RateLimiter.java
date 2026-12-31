package org.ggp.cloud.security;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Thread-safe bounded per-key sliding-window rate limiter using O(1) memory per key
 * (approximate two-window counter). Uses an LRU cap and IPv6 /64 bucketing so
 * spoofed or rotating client IPs cannot exhaust heap memory.
 */
public final class RateLimiter {
    private static final int DEFAULT_MAX_KEYS = 10_000;

    private final int maxRequests;
    private final long windowMillis;
    private final int maxKeys;
    private final Clock clock;
    private final Map<String, WindowCounter> buckets;

    private static final class WindowCounter {
        long windowStart;
        int currentCount;
        int previousCount;

        WindowCounter(long windowStart) {
            this.windowStart = windowStart;
        }

        double estimateCount(long now, long windowMillis) {
            long currentWindowStart = Math.floorDiv(now, windowMillis) * windowMillis;
            if (currentWindowStart == windowStart) {
                long elapsed = Math.max(0L, now - currentWindowStart);
                double prevWeight = 1.0 - ((double) elapsed / windowMillis);
                return currentCount + previousCount * prevWeight;
            }
            if (currentWindowStart - windowStart == windowMillis) {
                previousCount = currentCount;
                currentCount = 0;
                windowStart = currentWindowStart;
                long elapsed = Math.max(0L, now - currentWindowStart);
                double prevWeight = 1.0 - ((double) elapsed / windowMillis);
                return previousCount * prevWeight;
            }
            previousCount = 0;
            currentCount = 0;
            windowStart = currentWindowStart;
            return 0.0;
        }
    }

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
        this.windowMillis = Math.max(1L, window.toMillis());
        this.maxKeys = maxKeys;
        this.clock = clock;
        this.buckets = new LinkedHashMap<>(128, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, WindowCounter> eldest) {
                return size() > RateLimiter.this.maxKeys;
            }
        };
    }

    public synchronized Decision check(String key) {
        String safeKey = normalizeKey(key);
        long now = clock.millis();
        long currentWindowStart = Math.floorDiv(now, windowMillis) * windowMillis;

        WindowCounter counter = buckets.computeIfAbsent(safeKey, k -> new WindowCounter(currentWindowStart));
        double estimated = counter.estimateCount(now, windowMillis);
        if (estimated >= maxRequests) {
            long waitMillis;
            if (counter.currentCount >= maxRequests) {
                waitMillis = (counter.windowStart + windowMillis) - now;
            } else if (counter.previousCount > 0) {
                // Estimate when the weighted previous window drops below maxRequests.
                double neededPrevWeight = Math.max(0.0, (maxRequests - counter.currentCount - 0.001) / counter.previousCount);
                long targetElapsed = (long) Math.ceil((1.0 - Math.min(1.0, neededPrevWeight)) * windowMillis);
                waitMillis = Math.max(1L, targetElapsed - (now - counter.windowStart));
            } else {
                waitMillis = windowMillis;
            }
            long retryAfter = (Math.max(1L, waitMillis) + 999) / 1000;
            return Decision.deny(retryAfter);
        }
        counter.currentCount++;
        int remaining = Math.max(0, maxRequests - (int) Math.ceil(estimated + 1.0));
        return Decision.allow(remaining);
    }

    public synchronized int trackedKeyCount() {
        return buckets.size();
    }

    /**
     * Normalizes a rate-limiter key, bucketing raw IPv6 addresses to their /64 prefix
     * to prevent cheap address rotation.
     */
    public static String normalizeKey(String key) {
        if (key == null || key.isBlank()) {
            return "unknown";
        }
        String trimmed = key.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        if (trimmed.indexOf(':') >= 0 && isIpLiteral(trimmed)) {
            try {
                InetAddress addr = InetAddress.getByName(trimmed);
                if (addr instanceof Inet6Address ipv6) {
                    byte[] b = ipv6.getAddress();
                    return String.format(
                        "%02x%02x:%02x%02x:%02x%02x:%02x%02x::/64",
                        b[0] & 0xFF, b[1] & 0xFF, b[2] & 0xFF, b[3] & 0xFF,
                        b[4] & 0xFF, b[5] & 0xFF, b[6] & 0xFF, b[7] & 0xFF
                    );
                }
            } catch (Exception ignored) {
                // Fall through to raw trimmed key.
            }
        }
        return trimmed;
    }

    private static boolean isIpLiteral(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F')
                || c == ':' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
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
