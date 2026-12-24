package com.teamchat.platform.workspace.api;

import java.util.Optional;
import java.util.UUID;

/** Workspace membership checks for other modules. */
public interface WorkspaceMembership {

    /** The user's current role, or empty if they are not a member (or the workspace doesn't exist). */
    Optional<WorkspaceRole> roleOf(UUID workspaceId, UUID userId);

    /** Whether this is a visitor's demo workspace, where some features are off (PRD 3.10). */
    boolean isDemo(UUID workspaceId);

    /**
     * Like {@link #roleOf}, but also takes a shared lock on the membership row until the caller's
     * transaction ends. Use it before granting access that depends on membership (joining a channel,
     * opening a DM): removing the member has to wait for that transaction, and then its clean-up
     * sees the new access and removes it too. Without the lock, a join racing a removal could leave
     * a removed user inside a channel.
     *
     * <p>Requires an existing transaction.
     */
    Optional<WorkspaceRole> lockRoleOf(UUID workspaceId, UUID userId);
}
