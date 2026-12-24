package com.teamchat.platform.realtime;

import java.util.UUID;

import org.springframework.web.socket.WebSocketSession;

/**
 * One open browser tab: a WebSocket for one workspace (ARCHITECTURE §6, "one connection per tab").
 *
 * @param session       wrapped in a {@code ConcurrentWebSocketSessionDecorator}, so several
 *                      threads may send to it and a slow client is cut off instead of holding them
 * @param httpSessionId the sign-in session the handshake was made with, re-checked periodically
 */
record Connection(WebSocketSession session, UUID userId, UUID workspaceId, String httpSessionId) {

    String id() {
        return session.getId();
    }
}
