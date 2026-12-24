package com.teamchat.platform.conversation;

import java.util.List;
import java.util.UUID;

import com.teamchat.platform.realtime.api.TypingAudience;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class ConversationTypingAudience implements TypingAudience {

    private final ConversationRepository conversations;

    ConversationTypingAudience(ConversationRepository conversations) {
        this.conversations = conversations;
    }

    @Override
    @Transactional(readOnly = true)
    public List<UUID> audienceOf(UUID workspaceId, UUID conversationId, UUID typingUserId) {
        var conversation = conversations.find(conversationId)
                .filter(c -> c.workspaceId().equals(workspaceId) && c.archivedAt() == null);
        if (conversation.isEmpty()) {
            return List.of();
        }
        List<UUID> members = conversations.findMemberIds(conversationId);
        return members.contains(typingUserId)
                ? members.stream().filter(id -> !id.equals(typingUserId)).toList()
                : List.of();
    }
}
