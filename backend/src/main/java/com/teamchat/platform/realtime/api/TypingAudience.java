package com.teamchat.platform.realtime.api;

import java.util.List;
import java.util.UUID;

/** Decides who sees "is typing". Implemented by the conversation module. */
public interface TypingAudience {

    /**
     * The other members of the conversation, or nobody if {@code typingUserId} may not write there now
     * (not a member, archived, or not a conversation of this workspace).
     */
    List<UUID> audienceOf(UUID workspaceId, UUID conversationId, UUID typingUserId);
}
