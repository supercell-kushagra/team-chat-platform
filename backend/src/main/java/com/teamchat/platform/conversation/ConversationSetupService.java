package com.teamchat.platform.conversation;

import java.util.UUID;

import com.teamchat.platform.conversation.api.ConversationSetup;

import org.springframework.stereotype.Service;

@Service
class ConversationSetupService implements ConversationSetup {

    private final ConversationRepository conversations;
    private final ConversationService service;

    ConversationSetupService(ConversationRepository conversations, ConversationService service) {
        this.conversations = conversations;
        this.service = service;
    }

    @Override
    public UUID generalChannel(UUID workspaceId) {
        return conversations.findDefaultChannel(workspaceId).orElseThrow(ConversationService::workspaceNotFound);
    }

    @Override
    public UUID createChannel(UUID workspaceId, UUID ownerId, String name, boolean isPrivate) {
        return service.createChannel(workspaceId, ownerId, name, isPrivate).id();
    }

    @Override
    public void addMember(UUID conversationId, UUID actorId, UUID newMemberId) {
        service.addMember(conversationId, actorId, newMemberId);
    }

    @Override
    public UUID openDm(UUID workspaceId, UUID userId, UUID otherUserId) {
        return service.openDm(workspaceId, userId, otherUserId).id();
    }
}
