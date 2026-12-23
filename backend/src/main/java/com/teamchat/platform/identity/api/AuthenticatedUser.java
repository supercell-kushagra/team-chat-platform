package com.teamchat.platform.identity.api;

import java.io.Serial;
import java.io.Serializable;
import java.util.UUID;

import org.springframework.security.core.AuthenticatedPrincipal;

/**
 * The principal stored in the security context after sign-in. Other modules receive it with
 * {@code @AuthenticationPrincipal AuthenticatedUser user} and use {@link #id()} to check the
 * caller's memberships.
 *
 * <p>It is serialized into the PostgreSQL-backed session, so it deliberately holds no password
 * hash, and its fields should only change together with a {@code serialVersionUID} bump.
 *
 * <p>{@link #getName()} returns the user ID. Spring Session stores this name in a 100-character
 * column ({@code spring_session.principal_name}) to find all sessions of one user; without it,
 * Spring falls back to {@code toString()}, which is longer than the column allows (project 1,
 * handbook Bug 1).
 */
public record AuthenticatedUser(UUID id, String email, String displayName)
        implements AuthenticatedPrincipal, Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Override
    public String getName() {
        return id.toString();
    }
}
