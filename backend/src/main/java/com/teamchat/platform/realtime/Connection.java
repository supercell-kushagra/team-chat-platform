package com.teamchat.platform.realtime;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.web.socket.WebSocketSession;

/**
 * One open browser tab: a WebSocket for one workspace (ARCHITECTURE §6, "one connection per tab").
 *
 * @param session       wrapped in a {@code ConcurrentWebSocketSessionDecorator}, so several threads may
 *                      send to it: one writes, the others leave their frames with it and go on
 * @param httpSessionId the sign-in session the handshake was made with, re-checked periodically
 * @param lastHeartbeat when the client last answered a ping (or connected), in epoch milliseconds
 * @param lastTyping    when the client last said "typing"
 */
record Connection(WebSocketSession session, UUID userId, UUID workspaceId, String httpSessionId,
                  AtomicLong lastHeartbeat, AtomicLong lastTyping) {

    Connection(WebSocketSession session, UUID userId, UUID workspaceId, String httpSessionId, long now) {
        this(session, userId, workspaceId, httpSessionId, new AtomicLong(now), new AtomicLong());
    }

    String id() {
        return session.getId();
    }
}
