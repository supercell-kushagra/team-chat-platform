package com.teamchat.platform.realtime;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

/**
 * How long a committed change takes until it has been written to a client's connection (PRD 6.3), for
 * events from this instance and from the other one. Both instances run on one machine, so they read the
 * same clock.
 */
@Component
class DeliveryTimes {

    /** Few and fixed, because each is a time series in Prometheus, for each instance and origin. */
    private static final Duration[] STEPS = java.util.stream.LongStream
            .of(1, 2, 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000)
            .mapToObj(Duration::ofMillis).toArray(Duration[]::new);

    /** Says which events are this instance's own. New at every start. */
    private final UUID instanceId = UUID.randomUUID();
    private final Clock clock;
    private final Timer fromHere;
    private final Timer fromTheOther;

    DeliveryTimes(Clock clock, MeterRegistry meters) {
        this.clock = clock;
        this.fromHere = timer("here", meters);
        this.fromTheOther = timer("other", meters);
    }

    private static Timer timer(String origin, MeterRegistry meters) {
        return Timer.builder("chat.delivery.latency")
                .description("From the commit of a change to the frame being written to a client")
                .tag("origin", origin)
                .serviceLevelObjectives(STEPS)
                .register(meters);
    }

    LiveEventEnvelope.Commit committedNow() {
        return new LiveEventEnvelope.Commit(instanceId, clock.millis());
    }

    /** @param commit null for an event that announces nothing stored, such as "is typing" */
    void delivered(LiveEventEnvelope.Commit commit) {
        if (commit != null) {
            Timer timer = instanceId.equals(commit.instanceId()) ? fromHere : fromTheOther;
            timer.record(Duration.ofMillis(Math.max(0, clock.millis() - commit.atMillis())));
        }
    }
}
