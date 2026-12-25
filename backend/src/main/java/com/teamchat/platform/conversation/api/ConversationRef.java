package com.teamchat.platform.conversation.api;

import java.util.UUID;

import com.teamchat.platform.common.web.ConflictException;

/**
 * A conversation the caller has been allowed into.
 *
 * @param lastChangeSeq the conversation's change counter when it was read: the catch-up cursor a
 *                      client starts from (ARCHITECTURE §6). Consistent with other reads only if
 *                      they share the caller's transaction snapshot.
 */
public record ConversationRef(UUID id, UUID workspaceId, ConversationKind kind, boolean archived, long lastChangeSeq) {

    /** An archived channel takes nothing new and no edits (PRD 3.3): 409. Messages can still be deleted. */
    public void requireNotArchived() {
        if (archived) {
            throw new ConflictException("This channel is archived and read-only");
        }
    }
}
