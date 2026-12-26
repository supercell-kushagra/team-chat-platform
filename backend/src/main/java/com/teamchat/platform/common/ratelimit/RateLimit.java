package com.teamchat.platform.common.ratelimit;

import java.time.Duration;

/**
 * The limits of PRD 4, and those of the demo (ARCHITECTURE §19). Each is a token bucket:
 * {@code capacity} actions at once, refilled evenly over {@code period}. So "10 per 10 seconds" allows a
 * burst of 10 and then one per second.
 */
public enum RateLimit {

    /** Sending or editing a message, per user. */
    MESSAGE(10, Duration.ofSeconds(10)),
    /** Uploading a file, per user. */
    UPLOAD(10, Duration.ofMinutes(1)),
    /** Searching messages, per user. */
    SEARCH(30, Duration.ofMinutes(1)),
    /** Sign-in attempts, per email and IP address. */
    SIGN_IN(5, Duration.ofMinutes(1)),
    /**
     * Sign-in attempts from one address, whatever the email: stops one machine trying a common password
     * on many accounts. Loose enough for an office behind one address.
     */
    SIGN_IN_ADDRESS(30, Duration.ofMinutes(1)),
    /** New accounts from one address. */
    SIGN_UP(10, Duration.ofHours(1)),
    /** Creating a workspace, per user. */
    CREATE_WORKSPACE(3, Duration.ofDays(1)),
    /** Creating a channel, per user. */
    CREATE_CHANNEL(20, Duration.ofHours(1)),
    /** Creating an invite link, or a demo's link for a second browser, per user. */
    CREATE_INVITE(20, Duration.ofDays(1)),
    /** Starting a demo, from one address. */
    DEMO_START(10, Duration.ofDays(1)),
    /** For a demo account, instead of {@link #MESSAGE}. */
    DEMO_MESSAGE(5, Duration.ofSeconds(10)),
    /** For a demo account, on top of {@link #DEMO_MESSAGE}. */
    DEMO_MESSAGES_A_DAY(300, Duration.ofDays(1));

    final int capacity;
    final Duration period;

    RateLimit(int capacity, Duration period) {
        this.capacity = capacity;
        this.period = period;
    }

    String tag() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
