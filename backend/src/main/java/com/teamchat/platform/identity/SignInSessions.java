package com.teamchat.platform.identity;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import com.teamchat.platform.identity.api.AuthenticatedUser;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Component;

/** Starts a sign-in session once it is known who is signing in, and ends all sessions of a user. */
@Component
class SignInSessions {

    private final SecurityContextRepository securityContextRepository;
    private final JdbcClient jdbc;
    private final SecurityContextHolderStrategy contextHolder = SecurityContextHolder.getContextHolderStrategy();

    SignInSessions(SecurityContextRepository securityContextRepository, JdbcClient jdbc) {
        this.securityContextRepository = securityContextRepository;
        this.jdbc = jdbc;
    }

    void start(AuthenticatedUser user, HttpServletRequest request, HttpServletResponse response) {
        // Session fixation protection: never keep a session ID that existed before sign-in.
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }

        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                user, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        SecurityContext context = contextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        contextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);
    }

    /**
     * Signs these users out everywhere. Plain SQL, because Spring Session deletes in a transaction of its
     * own, and this must happen together with whatever the caller's transaction does.
     */
    void endAllOf(Collection<UUID> userIds) {
        jdbc.sql("DELETE FROM spring_session WHERE principal_name IN (:names)")
                .param("names", userIds.stream().map(UUID::toString).toList())
                .update();
    }
}
