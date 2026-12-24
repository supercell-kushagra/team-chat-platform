package com.teamchat.platform.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class LocalBucketsTest {

    private long now = 1_000_000;

    private final LocalBuckets buckets = new LocalBuckets(new Clock() {
        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    });

    private long take(String key) {
        return buckets.take(key, RateLimit.MESSAGE);
    }

    @Test
    void allowsABurstThenOnePerSecond() {
        for (int i = 0; i < 10; i++) {
            assertThat(take("u")).isZero();
        }
        assertThat(take("u")).isEqualTo(1000);
        now += 400;
        assertThat(take("u")).as("being refused costs nothing").isEqualTo(600);
        now += 600;
        assertThat(take("u")).isZero();
        assertThat(take("u")).isEqualTo(1000);
    }

    @Test
    void neverHoldsMoreThanTheCapacity() {
        take("u");
        now += 3_600_000;
        for (int i = 0; i < 10; i++) {
            assertThat(take("u")).isZero();
        }
        assertThat(take("u")).isPositive();
    }

    @Test
    void subjectsDoNotShareABucketAndFullOnesAreForgotten() {
        for (int i = 0; i <= LocalBuckets.CLEAN_UP_ABOVE; i++) {
            assertThat(take("user" + i)).isZero();
        }
        now += 10_000;
        take("another");
        assertThat(buckets.size()).isEqualTo(1);
    }
}
