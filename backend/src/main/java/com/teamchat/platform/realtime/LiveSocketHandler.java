package com.teamchat.platform.realtime;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveActivity;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import jakarta.websocket.Session;

import org.apache.tomcat.websocket.Constants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code /ws} endpoint. The server pushes; the client only sends two small frames (ARCHITECTURE
 * §8): {@code {"type":"heartbeat"}}, the answer to a ping, and
 * {@code {"type":"typing","conversationId":"..."}}. Neither changes anything that is stored. Anything
 * else is ignored.
 */
@Component
class LiveSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(LiveSocketHandler.class);

    /**
     * More than this waiting to be written closes the connection, and so does a write that takes longer
     * than the send time limit (ARCHITECTURE §6, slow clients).
     */
    static final int BUFFER_LIMIT_BYTES = 512 * 1024;

    /** Frames from the client are tiny (heartbeat, "typing"); a bigger one closes the connection. */
    static final int MAX_INCOMING_FRAME_BYTES = 4 * 1024;

    /**
     * Our client says "typing" at most every 3 seconds. One that says it more often than this is
     * ignored: each costs a database read and an event to every member.
     */
    static final int MIN_TYPING_INTERVAL_MS = 1000;

    private static final TextMessage READY = new TextMessage("{\"type\":\"" + FrameTypes.READY + "\"}");

    private final ConnectionRegistry registry;
    private final LiveActivity activity;
    private final JsonMapper json;
    private final Clock clock;
    private final Duration sendTimeLimit;
    private final Counter reconnects;

    LiveSocketHandler(ConnectionRegistry registry, LiveActivity activity, JsonMapper json, Clock clock,
                      MeterRegistry meters,
                      @Value("${chat.websocket.send-time-limit:PT5S}") Duration sendTimeLimit) {
        this.registry = registry;
        this.activity = activity;
        this.json = json;
        this.clock = clock;
        this.sendTimeLimit = sendTimeLimit;
        this.reconnects = Counter.builder("chat.ws.reconnects")
                .description("Connections opened by clients that had lost one")
                .register(meters);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        session.setTextMessageSizeLimit(MAX_INCOMING_FRAME_BYTES);
        session.setBinaryMessageSizeLimit(MAX_INCOMING_FRAME_BYTES);
        // The decorator below looks at the time only when the next frame comes. This ends the write itself,
        // which Tomcat would otherwise let block for 20 seconds.
        ((NativeWebSocketSession) session).getNativeSession(Session.class).getUserProperties()
                .put(Constants.BLOCKING_SEND_TIMEOUT_PROPERTY, sendTimeLimit.toMillis());
        var attributes = session.getAttributes();
        Connection connection = new Connection(
                new ConcurrentWebSocketSessionDecorator(session, (int) sendTimeLimit.toMillis(), BUFFER_LIMIT_BYTES),
                (UUID) attributes.get(HandshakeChecks.USER_ID),
                (UUID) attributes.get(HandshakeChecks.WORKSPACE_ID),
                (String) attributes.get(HandshakeChecks.HTTP_SESSION_ID),
                clock.millis());
        boolean reconnect = Boolean.TRUE.equals(attributes.get(HandshakeChecks.RECONNECT));
        if (reconnect) {
            reconnects.increment();
        }
        log.info("Connection {} opened, user={}{}", connection.id(), connection.userId(), reconnect ? ", reconnect" : "");
        registry.add(connection);
        // Registered first, then "ready": see FrameTypes.READY for why the order matters.
        connection.session().sendMessage(READY);
        beat(connection); // online at once, not at the first ping
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Connection connection = registry.find(session.getId());
        if (connection == null) {
            return;
        }
        JsonNode frame;
        try {
            frame = json.readTree(message.getPayload());
        } catch (JacksonException notJson) {
            return;
        }
        switch (frame.path("type").asString("")) {
            case "heartbeat" -> {
                connection.lastHeartbeat().set(clock.millis());
                beat(connection);
            }
            case FrameTypes.TYPING -> typing(connection, frame.path("conversationId").asString(""));
            default -> { }
        }
    }

    private void beat(Connection connection) {
        activity.seen(connection.workspaceId(), connection.userId());
    }

    private void typing(Connection connection, String rawConversationId) {
        UUID conversationId;
        try {
            conversationId = UUID.fromString(rawConversationId);
        } catch (IllegalArgumentException e) {
            return;
        }
        // One connection's frames are handled one at a time, so this read and write can't race.
        long now = clock.millis();
        if (now - connection.lastTyping().get() < MIN_TYPING_INTERVAL_MS) {
            return;
        }
        connection.lastTyping().set(now);
        try {
            activity.typing(connection.workspaceId(), conversationId, connection.userId());
        } catch (RuntimeException e) {
            // Otherwise Spring would close the connection over a lost "is typing".
            log.debug("Typing not announced: {}", e.toString());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        registry.remove(session.getId());
        log.info("Connection {} closed, user={}, code={}", session.getId(),
                session.getAttributes().get(HandshakeChecks.USER_ID), status.getCode());
    }
}
