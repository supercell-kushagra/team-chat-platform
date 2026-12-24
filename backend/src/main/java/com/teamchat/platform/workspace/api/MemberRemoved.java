package com.teamchat.platform.workspace.api;

import java.util.UUID;

/** A member was removed. Published inside the removing transaction; listeners run in it. */
public record MemberRemoved(UUID workspaceId, UUID userId) {
}
