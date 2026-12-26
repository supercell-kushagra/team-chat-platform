package com.teamchat.platform.common.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Token buckets in Redis, shared by both instances (PRD 4, ARCHITECTURE §9).
 *
 * <p>Counting in memory would let a user send twice the limit by alternating between instances. The
 * whole read-refill-take-write is one Lua script, which Redis runs without anything in between, so
 * requests arriving together at both instances can't take the same token.
 *
 * <p>Call it before starting a transaction: a refused request then costs no database work, and no
 * transaction is held open while talking to Redis.
 */
@Component
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    /**
     * Returns 0 when a token was taken, else the milliseconds until there is one. The time is Redis's
     * own, so the instances' clocks don't have to agree. A bucket nobody uses for a whole period is
     * full again, which is the same as not existing, so it expires.
     */
    private static final RedisScript<Long> TAKE = RedisScript.of("""
            local capacity = tonumber(ARGV[1])
            local period = tonumber(ARGV[2])
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'at')
            local tokens = tonumber(bucket[1]) or capacity
            local at = tonumber(bucket[2]) or now
            tokens = math.min(capacity, tokens + math.max(0, now - at) * capacity / period)
            local wait = 0
            if tokens >= 1 then
              tokens = tokens - 1
            else
              wait = math.ceil((1 - tokens) * period / capacity)
            end
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'at', now)
            redis.call('PEXPIRE', KEYS[1], period)
            return wait
            """, Long.class);

    private final StringRedisTemplate redis;
    private final LocalBuckets fallback;
    private final Map<RateLimit, Counter> refusals = new EnumMap<>(RateLimit.class);
    private final Counter fallbacks;
    private final boolean enabled;

    RateLimiter(StringRedisTemplate redis, Clock clock, MeterRegistry meters,
                @Value("${chat.rate-limit.enabled:true}") boolean enabled) {
        this.redis = redis;
        this.fallback = new LocalBuckets(clock);
        this.enabled = enabled;
        this.fallbacks = Counter.builder("chat.ratelimit.fallback")
                .description("Rate-limit checks made in memory because Redis was unavailable")
                .register(meters);
        // All of them from the start: Prometheus can't see an increase from "not there" to 1.
        for (RateLimit limit : RateLimit.values()) {
            refusals.put(limit, Counter.builder("chat.rate.limited")
                    .description("Requests refused because of a rate limit")
                    .tag("action", limit.tag())
                    .register(meters));
        }
    }

    /**
     * Counts one action by {@code subject} (a user ID, for example).
     *
     * @throws RateLimitExceededException if it is over the limit (HTTP 429)
     */
    public void check(RateLimit limit, String subject) {
        if (!enabled) {
            return;
        }
        long wait = take(limit, "ratelimit:" + limit.tag() + ":" + subject);
        if (wait > 0) {
            refusals.get(limit).increment();
            throw new RateLimitExceededException(Duration.ofMillis(wait));
        }
    }

    private long take(RateLimit limit, String key) {
        try {
            return redis.execute(TAKE, List.of(key), String.valueOf(limit.capacity),
                    String.valueOf(limit.period.toMillis()));
        } catch (RuntimeException e) {
            // Sending must work without Redis (PRD 5.1), so a limit check never fails a request.
            fallbacks.increment();
            log.debug("Rate limit checked in memory: {}", e.toString());
            return fallback.take(key, limit);
        }
    }
}
