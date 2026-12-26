package com.teamchat.platform.workspace.api;

import java.util.UUID;

/**
 * Creates and deletes demo workspaces (PRD 3.10). In one, files can't be attached and invite links can't
 * be created. Every method requires an existing transaction.
 */
public interface DemoWorkspaces {

    /** With its #general channel, like any workspace. The limit on owned workspaces doesn't apply. */
    UUID create(UUID ownerId, String name);

    /** Also adds them to #general, as accepting an invite would. */
    void addMember(UUID workspaceId, UUID userId);

    /**
     * Deletes a demo workspace with its conversations and messages, and tells its members' open tabs.
     * Refuses any other workspace.
     */
    void delete(UUID workspaceId);
}
