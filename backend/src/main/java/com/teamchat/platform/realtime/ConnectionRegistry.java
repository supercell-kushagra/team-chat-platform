package com.teamchat.platform.realtime;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import com.teamchat.platform.realtime.api.FrameTypes;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;

/**
 * The open connections on this instance, by user. Delivering an event means: for each recipient,
 * send the frame to their connections for that workspace. Users with no connection here are
 * skipped: the other instance receives the same event from Redis and serves them.
 *
 * <p>Nothing here waits for a client. Writing to a client that has stopped reading blocks as soon as the
 * buffers on the way are full, so every write and every close has its own virtual thread, and the only
 * one that waits is that client's own. Two frames to one client may therefore overtake each other, as
 * events always could, and clients are ready for that (ARCHITECTURE §6).
 *
 * <p>On shutdown it closes every connection with 1012 ("service restart") before the web server
 * stops, so clients reconnect (to the other instance) and catch up.
 */
@Component
class ConnectionRegistry implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ConnectionRegistry.class);

    private static final TextMessage RESYNC = new TextMessage("{\"type\":\"" + FrameTypes.RESYNC + "\"}");

    private static final TextMessage PING = new TextMessage("{\"type\":\"" + FrameTypes.PING + "\"}");

    private final Map<UUID, Set<Connection>> byUser = new ConcurrentHashMap<>();
    private final Map<String, Connection> byId = new ConcurrentHashMap<>();
    private volatile boolean running;

    ConnectionRegistry(MeterRegistry meters) {
        Gauge.builder("chat.ws.connections", byId, Map::size)
                .description("Open WebSocket connections on this instance")
                .register(meters);
    }

    /**
     * Fetching the user's set and adding to it is one step: compute() is atomic per key. As two steps,
     * remove() could drop the set in between, because the user's last other tab had just closed, and
     * this connection would be in a set nobody looks at: open, answering pings, and never sent an event.
     */
    void add(Connection connection) {
        byId.put(connection.id(), connection);
        byUser.compute(connection.userId(), (id, set) -> {
            Set<Connection> connections = set == null ? ConcurrentHashMap.newKeySet() : set;
            connections.add(connection);
            return connections;
        });
    }

    void remove(String connectionId) {
        Connection connection = byId.remove(connectionId);
        if (connection == null) {
            return;
        }
        byUser.computeIfPresent(connection.userId(), (id, set) -> {
            set.remove(connection);
            return set.isEmpty() ? null : set;
        });
    }

    /** @param afterEach called for each connection once the frame has been written to it */
    void deliver(UUID workspaceId, Collection<UUID> recipients, String frame, Runnable afterEach) {
        TextMessage message = new TextMessage(frame);
        for (UUID userId : recipients) {
            for (Connection connection : byUser.getOrDefault(userId, Set.of())) {
                if (connection.workspaceId().equals(workspaceId)) {
                    send(connection, message, afterEach);
                }
            }
        }
    }

    /** Null once the connection is closed. */
    Connection find(String connectionId) {
        return byId.get(connectionId);
    }

    void ping(Connection connection) {
        send(connection, PING, () -> { });
    }

    /** Tells every connection here that events may have been missed (FrameTypes.RESYNC). */
    void resyncAll() {
        all().forEach(connection -> send(connection, RESYNC, () -> { }));
    }

    List<Connection> all() {
        return List.copyOf(byId.values());
    }

    int size() {
        return byId.size();
    }

    private void send(Connection connection, TextMessage message, Runnable afterwards) {
        Thread.startVirtualThread(() -> {
            try {
                connection.session().sendMessage(message);
                afterwards.run();
            } catch (IOException | RuntimeException e) {
                // Gone, or too slow: LiveSocketHandler sets the limits. It reconnects and catches up.
                log.debug("Could not send to connection {}: {}", connection.id(), e.toString());
                close(connection, CloseStatus.SERVER_ERROR);
            }
        });
    }

    void close(Connection connection, CloseStatus status) {
        remove(connection.id()); // at once: it gets no more events
        Thread.startVirtualThread(() -> closeSocket(connection, status));
    }

    private void closeSocket(Connection connection, CloseStatus status) {
        try {
            connection.session().close(status);
        } catch (IOException | RuntimeException e) {
            log.debug("Could not close connection {}: {}", connection.id(), e.toString());
        }
    }

    @Override
    public void start() {
        running = true;
    }

    /**
     * Runs before the web server's graceful shutdown (higher phases stop first), and returns when all
     * clients have been told. One that doesn't take the message is given 50 ms by Tomcat, then cut off.
     */
    @Override
    public void stop() {
        running = false;
        List<Connection> open = all();
        try (var closing = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Connection connection : open) {
                remove(connection.id());
                closing.execute(() -> closeSocket(connection, CloseStatus.SERVICE_RESTARTED));
            }
        }
        if (!open.isEmpty()) {
            log.info("Closed {} WebSocket connections for shutdown", open.size());
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
