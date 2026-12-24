package com.teamchat.platform.realtime.api;

import java.util.Collection;
import java.util.UUID;

/**
 * How business modules announce changes to open browser tabs (ARCHITECTURE §6). They never touch
 * WebSockets or Redis themselves.
 *
 * <p>An event is a hint, not the truth: it may be lost, duplicated or arrive out of order. Clients
 * notice a missing change number and read the truth from PostgreSQL (catch-up), so no guarantee
 * depends on an event arriving.
 */
public interface LiveEvents {

    /**
     * Sends {@code {"type": type, "data": data}} to every open connection of these users for this
     * workspace, once the current transaction commits. If it rolls back, nothing is sent: a change
     * that never happened is never announced. Without a transaction, it is sent at once.
     *
     * <p>The recipients are decided by the caller, inside its transaction, from current membership.
     * So a removed member is simply not in the next event's list (PRD 5.4).
     */
    void publishAfterCommit(UUID workspaceId, Collection<UUID> recipients, String type, Object data);
}
