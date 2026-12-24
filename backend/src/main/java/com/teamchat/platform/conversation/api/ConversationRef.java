package com.teamchat.platform.conversation.api;

import java.util.UUID;

/**
 * A conversation the caller has been allowed into.
 *
 * @param lastChangeSeq the conversation's change counter when it was read: the catch-up cursor a
 *                      client starts from (ARCHITECTURE §6). Consistent with other reads only if
 *                      they share the caller's transaction snapshot.
 */
public record ConversationRef(UUID id, UUID workspaceId, ConversationKind kind, long lastChangeSeq) {
}
