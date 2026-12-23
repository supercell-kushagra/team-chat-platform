package com.teamchat.platform.common.time;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Every component reads the current time from this {@link Clock} instead of calling
 * {@code Instant.now()} directly. Tests replace it with a fixed or adjustable clock, which is
 * what makes time-based rules (invite expiry, online status, demo clean-up) testable.
 */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
