package com.teamchat.platform.realtime;

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * This instance's end of the Redis channel: sends each event to the recipients connected here, and
 * ignores the rest (the other instance has them).
 *
 * <p>Redis pub/sub keeps nothing: whatever was published while this instance wasn't subscribed is
 * gone, and nothing says how much. So every time the subscription is confirmed, all connected clients
 * are told to {@code resync}. Subscribed first, told second: anything committed after a client's fetch
 * reaches it live. It is the same order, for the same reason, as {@code ready} (D18).
 */
@Component
class LiveEventSubscriber implements MessageListener, SubscriptionListener {

    private static final Logger log = LoggerFactory.getLogger(LiveEventSubscriber.class);

    private final ConnectionRegistry registry;
    private final Presence presence;
    private final DeliveryTimes times;
    private final JsonMapper json;

    LiveEventSubscriber(ConnectionRegistry registry, Presence presence, DeliveryTimes times, JsonMapper json) {
        this.registry = registry;
        this.presence = presence;
        this.times = times;
        this.json = json;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        LiveEventEnvelope event = json.readValue(message.getBody(), LiveEventEnvelope.class);
        registry.deliver(event.workspaceId(), event.recipients(), event.frame(),
                () -> times.delivered(event.commit()));
    }

    /**
     * Called for the first subscription (normally nobody is connected yet) and again after every
     * reconnect. It runs on the Redis client's own thread, which must not block on sockets.
     */
    @Override
    public void onChannelSubscribed(byte[] channel, long count) {
        log.info("Subscribed to {}; asking {} connections to catch up",
                new String(channel, StandardCharsets.UTF_8), registry.size());
        Thread.startVirtualThread(() -> {
            // If Redis restarted, the online list is empty. Put this instance's users back before
            // clients reload it, or everyone would look offline until the next ping.
            registry.all().forEach(c -> presence.beat(c.workspaceId(), c.userId()));
            registry.resyncAll();
        });
    }
}
