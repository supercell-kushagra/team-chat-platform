package com.teamchat.platform.conversation;

import com.teamchat.platform.workspace.api.MemberJoined;
import com.teamchat.platform.workspace.api.MemberRemoved;
import com.teamchat.platform.workspace.api.WorkspaceCreated;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps conversations in step with workspace membership. The workspace module publishes these
 * events; this module reacts. So conversation depends on workspace, never the other way round, and
 * the module graph has no cycle (ArchitectureTest).
 *
 * <p>Plain {@link EventListener}s run synchronously, inside the publisher's transaction. MANDATORY
 * makes that a rule: these changes commit or roll back together with the workspace change, never on
 * their own.
 */
@Component
class WorkspaceEventsListener {

    private final ConversationRepository conversations;
    private final ConversationService conversationService;

    WorkspaceEventsListener(ConversationRepository conversations, ConversationService conversationService) {
        this.conversations = conversations;
        this.conversationService = conversationService;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void on(WorkspaceCreated event) {
        conversationService.createGeneralChannel(event.workspaceId(), event.ownerId(), event.at());
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void on(MemberJoined event) {
        conversations.findDefaultChannel(event.workspaceId())
                .ifPresent(general -> conversations.addMember(general, event.userId(), event.at()));
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void on(MemberRemoved event) {
        conversations.removeFromWorkspace(event.workspaceId(), event.userId());
    }
}
