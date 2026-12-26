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
 * <p>It is serialized into the PostgreSQL-backed session, so it deliberately holds no password hash.
 * A new field is safe to add: it is a record, and Java gives a record's missing fields their default when
 * it reads a session stored by an older version, and leaves out unknown ones, whatever the
 * {@code serialVersionUID} says. So during a deploy both versions can read each other's sessions.
 *
 * <p>{@link #getName()} returns the user ID. Spring Session stores this name in a 100-character
 * column ({@code spring_session.principal_name}) to find all sessions of one user; without it,
 * Spring falls back to {@code toString()}, which is longer than the column allows (project 1,
 * handbook Bug 1).
 *
 * @param demo the account of a demo's visitor or sample teammate, which can do less (PRD 3.10). Known from
 *             the session, so checking it costs no query.
 */
public record AuthenticatedUser(UUID id, String email, String displayName, boolean demo)
        implements AuthenticatedPrincipal, Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Override
    public String getName() {
        return id.toString();
    }
}
