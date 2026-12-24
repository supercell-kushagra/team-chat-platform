package com.teamchat.platform.realtime;

import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;

/**
 * Asks every connection of this instance "are you there?" every 20 seconds. The client's answer is its
 * heartbeat (ARCHITECTURE §8).
 *
 * <p>The server asks, rather than the client running its own timer, because browsers slow timers in
 * hidden tabs down to one a minute: people with the chat in a background tab would keep dropping
 * offline. Answering a message isn't slowed down. Clients also use the pings to notice a dead
 * connection.
 *
 * <p>A connection that hasn't answered for the whole online window is closed. That is a machine that
 * went to sleep or lost its network: TCP alone could take many minutes to notice.
 */
@Component
class Heartbeats {

    /** In the application range; the client reconnects, as for any code but 4401. */
    static final CloseStatus NO_HEARTBEAT = new CloseStatus(4408, "No heartbeat");

    private final ConnectionRegistry registry;
    private final Clock clock;
    private final Duration onlineWindow;

    Heartbeats(ConnectionRegistry registry, Clock clock,
               @Value("${chat.presence.online-window:PT60S}") Duration onlineWindow) {
        this.registry = registry;
        this.clock = clock;
        this.onlineWindow = onlineWindow;
    }

    @Scheduled(fixedRateString = "${chat.presence.ping-interval:PT20S}",
            initialDelayString = "${chat.presence.ping-interval:PT20S}")
    void pingAll() {
        long cutoff = clock.millis() - onlineWindow.toMillis();
        for (Connection connection : registry.all()) {
            // Each on its own thread: a socket that blocks must not hold up the others.
            Thread.startVirtualThread(() -> {
                if (connection.lastHeartbeat().get() < cutoff) {
                    registry.close(connection, NO_HEARTBEAT);
                } else {
                    registry.ping(connection);
                }
            });
        }
    }
}
