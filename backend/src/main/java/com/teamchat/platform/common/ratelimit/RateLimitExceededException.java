package com.teamchat.platform.common.ratelimit;

import java.time.Duration;

/** Too many requests. Mapped to HTTP 429 with a {@code Retry-After} header. */
public class RateLimitExceededException extends RuntimeException {

    private final Duration retryAfter;

    RateLimitExceededException(Duration retryAfter) {
        super("Too many requests");
        this.retryAfter = retryAfter;
    }

    /** Whole seconds, rounded up: retrying after this long works. */
    public long retryAfterSeconds() {
        return Math.max(1, Math.ceilDiv(retryAfter.toMillis(), 1000));
    }
}
