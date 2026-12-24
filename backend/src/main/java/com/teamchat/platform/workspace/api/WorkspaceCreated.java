package com.teamchat.platform.workspace.api;

import java.time.Instant;
import java.util.UUID;

/**
 * Published inside the creating transaction. Listeners run synchronously in that same transaction,
 * so the workspace and its #general channel are committed together or not at all.
 */
public record WorkspaceCreated(UUID workspaceId, UUID ownerId, Instant at) {
}
