package com.teamchat.platform.common.ratelimit;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Token buckets in this instance's memory: the fallback while Redis is down. The same arithmetic as
 * the script in {@link RateLimiter}. Each instance counts alone, so the effective limit is up to twice
 * as high: looser, but still a limit (ARCHITECTURE §9).
 */
class LocalBuckets {

    /** Beyond this many buckets, those that have refilled (and so say nothing) are dropped. */
    static final int CLEAN_UP_ABOVE = 10_000;

    private record Bucket(double tokens, long at, RateLimit limit) {

        double tokensAt(long now) {
            double refill = (double) Math.max(0, now - at) * limit.capacity / limit.period.toMillis();
            return Math.min(limit.capacity, tokens + refill);
        }
    }

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final Clock clock;

    LocalBuckets(Clock clock) {
        this.clock = clock;
    }

    /** Takes a token. Returns 0 if there was one, else the milliseconds until there will be. */
    long take(String key, RateLimit limit) {
        long now = clock.millis();
        if (buckets.size() > CLEAN_UP_ABOVE) {
            buckets.values().removeIf(b -> b.tokensAt(now) >= b.limit().capacity);
        }
        long[] wait = {0};
        // compute() is atomic per key, so two requests can't both take the last token.
        buckets.compute(key, (k, existing) -> {
            double tokens = existing == null ? limit.capacity : existing.tokensAt(now);
            if (tokens >= 1) {
                return new Bucket(tokens - 1, now, limit);
            }
            wait[0] = (long) Math.ceil((1 - tokens) * limit.period.toMillis() / limit.capacity);
            return new Bucket(tokens, now, limit);
        });
        return wait[0];
    }

    int size() {
        return buckets.size();
    }
}
