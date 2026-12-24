package com.teamchat.platform.realtime;

import java.io.IOException;
import java.util.UUID;

import com.teamchat.platform.realtime.api.FrameTypes;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * The {@code /ws} endpoint. Push only, in this step: the server sends frames; anything the client
 * sends is ignored. Heartbeats and "typing" arrive in build step 5 (ARCHITECTURE §8).
 */
@Component
class LiveSocketHandler extends TextWebSocketHandler {

    /** A send blocked longer than this, or more than this much waiting, closes the connection (ARCHITECTURE §6, slow clients). */
    static final int SEND_TIME_LIMIT_MS = 10_000;
    static final int BUFFER_LIMIT_BYTES = 512 * 1024;

    /** Frames from the client will be tiny (heartbeat, "typing"); a bigger one closes the connection. */
    static final int MAX_INCOMING_FRAME_BYTES = 4 * 1024;

    private final ConnectionRegistry registry;

    LiveSocketHandler(ConnectionRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        session.setTextMessageSizeLimit(MAX_INCOMING_FRAME_BYTES);
        session.setBinaryMessageSizeLimit(MAX_INCOMING_FRAME_BYTES);
        var attributes = session.getAttributes();
        Connection connection = new Connection(
                new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, BUFFER_LIMIT_BYTES),
                (UUID) attributes.get(HandshakeChecks.USER_ID),
                (UUID) attributes.get(HandshakeChecks.WORKSPACE_ID),
                (String) attributes.get(HandshakeChecks.HTTP_SESSION_ID));
        registry.add(connection);
        // Registered first, then "ready": see FrameTypes.READY for why the order matters.
        connection.session().sendMessage(READY);
    }

    private static final TextMessage READY = new TextMessage("{\"type\":\"" + FrameTypes.READY + "\"}");

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // Nothing to do yet (step 5 adds heartbeat and typing).
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        registry.remove(session.getId());
    }
}
