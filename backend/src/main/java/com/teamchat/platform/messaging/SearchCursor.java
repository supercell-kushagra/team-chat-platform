package com.teamchat.platform.messaging;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.teamchat.platform.common.web.BadRequestException;

/**
 * Where a page of search results ended: the next page starts after this message. Clients pass the text
 * back unchanged. It grants nothing: every page checks again what the user may read.
 */
record SearchCursor(Instant createdAt, UUID messageId) {

    /** Later than any message (and within PostgreSQL's range), so the first page starts at the newest. */
    static final SearchCursor START = new SearchCursor(Instant.parse("9999-12-31T00:00:00Z"), new UUID(-1, -1));

    static SearchCursor parse(String text) {
        if (text == null) {
            return START;
        }
        try {
            String[] parts = text.split("_", 2);
            // Microseconds, PostgreSQL's precision: rounding to milliseconds would skip messages.
            Instant at = Instant.EPOCH.plus(Long.parseLong(parts[0]), ChronoUnit.MICROS);
            if (parts.length != 2 || at.isAfter(START.createdAt()) || at.isBefore(Instant.EPOCH)) {
                throw invalid();
            }
            return new SearchCursor(at, UUID.fromString(parts[1]));
        } catch (IllegalArgumentException | DateTimeException | ArithmeticException e) {
            throw invalid();
        }
    }

    private static BadRequestException invalid() {
        return new BadRequestException("Invalid search cursor");
    }

    @Override
    public String toString() {
        return ChronoUnit.MICROS.between(Instant.EPOCH, createdAt) + "_" + messageId;
    }
}
