package com.teamchat.platform.realtime.api;

import java.util.Set;
import java.util.UUID;

/**
 * Decides whether a user may open a live connection for a workspace. Implemented by the workspace
 * module, so realtime needs no business module (ArchitectureTest).
 *
 * <p>This check is a courtesy, not the protection: what a connection receives is decided per event
 * by its recipient list. It makes a non-member's connection fail at once with 404 instead of
 * staying open and receiving nothing.
 */
public interface ConnectionGate {

    boolean mayConnect(UUID workspaceId, UUID userId);

    /** Everyone in the workspace now: who sees online status, and whose status is shown. */
    Set<UUID> memberIds(UUID workspaceId);
}
