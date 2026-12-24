package com.teamchat.platform.realtime;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Plain WebSocket at {@code /ws} (ARCHITECTURE §6, D4).
 *
 * <p><b>Origin check (D11).</b> Browsers send the session cookie with a WebSocket handshake from any
 * site, and CSRF tokens don't apply to it, so another site could open a socket as the user
 * ("cross-site WebSocket hijacking"). Spring's origin check refuses, with 403, any handshake whose
 * {@code Origin} isn't this site. With no extra origins configured, only same-origin is accepted:
 * in development Vite proxies {@code /ws} and keeps the Host, and in production Caddy does.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSocket
@EnableScheduling
class WebSocketConfig implements WebSocketConfigurer {

    private final LiveSocketHandler handler;
    private final HandshakeChecks checks;
    private final List<String> extraAllowedOrigins;

    WebSocketConfig(LiveSocketHandler handler, HandshakeChecks checks,
                    @Value("${chat.websocket.allowed-origins:}") List<String> extraAllowedOrigins) {
        this.handler = handler;
        this.checks = checks;
        this.extraAllowedOrigins = extraAllowedOrigins.stream().filter(o -> !o.isBlank()).toList();
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws")
                .addInterceptors(checks)
                .setAllowedOrigins(extraAllowedOrigins.toArray(String[]::new));
    }
}
