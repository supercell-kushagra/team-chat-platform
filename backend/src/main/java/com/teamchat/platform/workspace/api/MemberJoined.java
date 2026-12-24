package com.teamchat.platform.workspace.api;

import java.time.Instant;
import java.util.UUID;

/** A new member joined. Published inside the joining transaction; listeners run in it. */
public record MemberJoined(UUID workspaceId, UUID userId, Instant at) {
}
