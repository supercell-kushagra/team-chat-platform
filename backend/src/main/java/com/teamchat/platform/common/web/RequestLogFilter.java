package com.teamchat.platform.common.web;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.core.AuthenticatedPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * One line per request (ARCHITECTURE §13), and an ID for it. The ID stands in every line logged while the
 * request is handled, and goes back to the client as {@code X-Request-Id}.
 *
 * <p>Logged are the method, the path, the status, the time and the user's ID. Never the query, which holds
 * search words, and never anything from the body. It runs inside the security filters, because the user is
 * known only there; so it also sees what those refuse.
 */
public class RequestLogFilter extends OncePerRequestFilter {

    /** Printed by {@code logging.pattern.correlation}. */
    private static final String REQUEST_ID = "requestId";

    private static final Logger log = LoggerFactory.getLogger(RequestLogFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Only has to differ from the others in the log, so nothing better than this is needed.
        String id = "%016x".formatted(ThreadLocalRandom.current().nextLong());
        long started = System.nanoTime();
        MDC.put(REQUEST_ID, id);
        response.setHeader("X-Request-Id", id);
        String failure = "";
        try {
            chain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException e) {
            // Tomcat answers with 500 and logs the stack trace, after this.
            Throwable cause = e instanceof ServletException && e.getCause() != null ? e.getCause() : e;
            failure = " failed=" + cause.getClass().getSimpleName();
            throw e;
        } finally {
            log.info("{} {} {} {} ms user={}{}", request.getMethod(), request.getRequestURI(),
                    failure.isEmpty() ? response.getStatus() : 500,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), user(), failure);
            MDC.remove(REQUEST_ID);
        }
    }

    /** Health checks and metrics are asked for every few seconds. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator/") || path.equals("/readyz"); // where the first one is forwarded to
    }

    private static String user() {
        Authentication who = SecurityContextHolder.getContext().getAuthentication();
        // Our own principal's name is the user's ID. Someone not signed in has another kind of principal, or none.
        return who != null && who.getPrincipal() instanceof AuthenticatedPrincipal user ? user.getName() : "-";
    }
}
