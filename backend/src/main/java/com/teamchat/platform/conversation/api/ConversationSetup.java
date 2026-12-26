package com.teamchat.platform.conversation.api;

import java.util.UUID;

/**
 * Fills a new workspace with conversations, for the demo (PRD 3.10). The same rules apply as when people
 * do it by hand.
 */
public interface ConversationSetup {

    /** The workspace's #general, which every member is in. */
    UUID generalChannel(UUID workspaceId);

    /** The owner is its first member. */
    UUID createChannel(UUID workspaceId, UUID ownerId, String name, boolean isPrivate);

    /** {@code actorId} must be in the channel already. */
    void addMember(UUID conversationId, UUID actorId, UUID newMemberId);

    UUID openDm(UUID workspaceId, UUID userId, UUID otherUserId);
}
