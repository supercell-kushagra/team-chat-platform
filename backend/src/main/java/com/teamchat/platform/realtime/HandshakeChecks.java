package com.teamchat.platform.realtime;

import java.util.Map;
import java.util.UUID;

import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.realtime.api.ConnectionGate;

import jakarta.servlet.http.HttpSession;

import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Checks run on the HTTP request that opens {@code /ws?workspaceId=...}, after the origin check
 * (WebSocketConfig) and Spring Security (which already refused anyone not signed in):
 * <ul>
 *   <li>a valid workspace ID, else 400;</li>
 *   <li>the user is a member of it, else 404, as for every other request into a workspace.</li>
 * </ul>
 * It also records who the connection belongs to, which sign-in session opened it, and whether the client
 * says ({@code &reconnect=true}) that it had one before and lost it. That is only counted.
 */
@Component
class HandshakeChecks implements HandshakeInterceptor {

    static final String USER_ID = "chat.userId";
    static final String WORKSPACE_ID = "chat.workspaceId";
    static final String HTTP_SESSION_ID = "chat.httpSessionId";
    static final String RECONNECT = "chat.reconnect";

    private final ConnectionGate gate;

    HandshakeChecks(ConnectionGate gate) {
        this.gate = gate;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        if (!(request.getPrincipal() instanceof Authentication auth
                && auth.getPrincipal() instanceof AuthenticatedUser user)
                || !(request instanceof ServletServerHttpRequest servlet)) {
            return refuse(response, HttpStatus.UNAUTHORIZED);
        }
        HttpSession session = servlet.getServletRequest().getSession(false);
        if (session == null) {
            return refuse(response, HttpStatus.UNAUTHORIZED);
        }
        UUID workspaceId = parseWorkspaceId(request);
        if (workspaceId == null) {
            return refuse(response, HttpStatus.BAD_REQUEST);
        }
        if (!gate.mayConnect(workspaceId, user.id())) {
            return refuse(response, HttpStatus.NOT_FOUND);
        }
        attributes.put(USER_ID, user.id());
        attributes.put(WORKSPACE_ID, workspaceId);
        attributes.put(HTTP_SESSION_ID, session.getId());
        attributes.put(RECONNECT, "true".equals(queryParameter(request, "reconnect")));
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) {
    }

    private static UUID parseWorkspaceId(ServerHttpRequest request) {
        String raw = queryParameter(request, "workspaceId");
        try {
            return raw == null ? null : UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String queryParameter(ServerHttpRequest request, String name) {
        return UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams().getFirst(name);
    }

    private static boolean refuse(ServerHttpResponse response, HttpStatus status) {
        response.setStatusCode(status);
        return false;
    }
}
