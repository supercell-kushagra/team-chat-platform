package com.teamchat.platform.identity.api;

import java.util.Collection;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * The accounts of a demo: its visitor and the sample teammates (PRD 3.10). They have no password, so the
 * demo module decides who may use one.
 */
public interface DemoAccounts {

    UUID create(String displayName);

    /** Signs the browser behind this request in as a demo account. Refuses any other account. */
    void signIn(UUID userId, HttpServletRequest request, HttpServletResponse response);

    /**
     * Deletes these accounts and signs them out everywhere. Everything that refers to them must be gone
     * by now. Requires an existing transaction.
     */
    void delete(Collection<UUID> userIds);
}
