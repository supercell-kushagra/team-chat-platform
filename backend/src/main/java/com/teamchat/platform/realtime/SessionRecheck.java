package com.teamchat.platform.realtime;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;

/**
 * A WebSocket outlives the HTTP request that opened it, so signing out or the session expiring
 * doesn't close it by itself (ARCHITECTURE §12). Every minute, each instance looks up the sign-in
 * session of each of its connections and closes those whose session is gone. The client then fails
 * to reconnect (401) and shows the sign-in page.
 *
 * <p>Safe on two instances: each checks only its own connections.
 */
@Component
class SessionRecheck {

    /** Close code for "signed out": 4000-4999 is for applications. The client stops reconnecting. */
    static final CloseStatus SESSION_ENDED = new CloseStatus(4401, "Session ended");

    private final ConnectionRegistry registry;
    private final SessionRepository<? extends Session> sessions;

    SessionRecheck(ConnectionRegistry registry, SessionRepository<? extends Session> sessions) {
        this.registry = registry;
        this.sessions = sessions;
    }

    @Scheduled(fixedDelayString = "${chat.websocket.session-recheck:PT1M}", initialDelayString = "${chat.websocket.session-recheck:PT1M}")
    void closeConnectionsWithEndedSessions() {
        for (Connection connection : registry.all()) {
            // findById returns null for a deleted or expired session.
            if (sessions.findById(connection.httpSessionId()) == null) {
                registry.close(connection, SESSION_ENDED);
            }
        }
    }
}
