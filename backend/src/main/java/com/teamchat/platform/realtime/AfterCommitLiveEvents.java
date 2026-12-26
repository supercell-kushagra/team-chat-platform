package com.teamchat.platform.realtime;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.teamchat.platform.realtime.api.LiveEvents;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import tools.jackson.databind.json.JsonMapper;

/**
 * Publishes live events to Redis after commit (ARCHITECTURE §6, D5). Every instance, this one
 * included, receives them in {@link LiveEventSubscriber} and sends them to its own connections. There
 * is no local short cut: one path means what works on one instance works on two.
 *
 * <p>Publishing happens on virtual threads, not on the request thread: the message is already
 * committed, so the sender's response must not wait for Redis, least of all when Redis is down. A
 * failed publish is counted and otherwise ignored. Clients recover from PostgreSQL: at the next event
 * (gap), at a reconnect, or at the {@code resync} sent once Redis is back.
 */
@Component
class AfterCommitLiveEvents implements LiveEvents, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AfterCommitLiveEvents.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final DeliveryTimes times;
    private final Counter failures;
    private volatile ExecutorService publishers;

    AfterCommitLiveEvents(StringRedisTemplate redis, JsonMapper json, DeliveryTimes times, MeterRegistry meters) {
        this.redis = redis;
        this.json = json;
        this.times = times;
        this.failures = Counter.builder("chat.redis.publish.failures")
                .description("Live events that could not be published to Redis")
                .register(meters);
    }

    @Override
    public void publishAfterCommit(UUID workspaceId, Collection<UUID> recipients, String type, Object data) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("type", type);
        content.put("data", data);
        // Serialised now, while the data is known to be what the transaction wrote.
        String frame = json.writeValueAsString(content);
        List<UUID> to = List.copyOf(recipients);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publishInBackground(new LiveEventEnvelope(workspaceId, to, frame, times.committedNow()));
                }
            });
        } else {
            publishInBackground(new LiveEventEnvelope(workspaceId, to, frame, null));
        }
    }

    private void publishInBackground(LiveEventEnvelope event) {
        publishers.execute(() -> {
            try {
                redis.convertAndSend(LiveEventEnvelope.CHANNEL, json.writeValueAsString(event));
            } catch (RuntimeException e) {
                failures.increment();
                // One line per lost hint, no stack trace: an outage would otherwise flood the log.
                log.warn("Live event not published: {}", e.toString());
            }
        });
    }

    @Override
    public void start() {
        publishers = Executors.newVirtualThreadPerTaskExecutor();
    }

    /** Waits for publishes in progress. Each is bounded by the Redis command timeout. */
    @Override
    public void stop() {
        publishers.close();
        publishers = null;
    }

    @Override
    public boolean isRunning() {
        return publishers != null;
    }

    /**
     * Higher phases stop first. This stops after the web server (so requests finishing during a
     * graceful shutdown still announce their messages, to the clients now on the other instance) and
     * before the Redis connection, which is phase 0.
     */
    @Override
    public int getPhase() {
        return 1;
    }
}
