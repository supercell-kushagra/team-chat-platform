package com.teamchat.platform.conversation;

import java.util.List;
import java.util.UUID;

import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.conversation.ConversationRepository.ConversationRow;
import com.teamchat.platform.conversation.api.ConversationAccess;
import com.teamchat.platform.conversation.api.ConversationRef;
import com.teamchat.platform.conversation.api.MessageNumbers;
import com.teamchat.platform.workspace.api.WorkspaceMembership;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class ConversationAccessService implements ConversationAccess {

    private final ConversationRepository conversations;
    private final WorkspaceMembership workspaces;

    ConversationAccessService(ConversationRepository conversations, WorkspaceMembership workspaces) {
        this.conversations = conversations;
        this.workspaces = workspaces;
    }

    @Override
    @Transactional(readOnly = true)
    public ConversationRef requireMember(UUID conversationId, UUID userId) {
        ConversationRow conversation = conversations.find(conversationId).orElseThrow(ConversationAccessService::notFound);
        if (!conversations.isMember(conversationId, userId)) {
            throw refusal(conversation, userId);
        }
        return ref(conversation);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ConversationRef lockForWriting(UUID conversationId, UUID userId) {
        ConversationRow conversation = conversations.findForUpdate(conversationId)
                .orElseThrow(ConversationAccessService::notFound);
        if (!conversations.lockMembership(conversationId, userId)) {
            throw refusal(conversation, userId);
        }
        // Checked after membership, so a non-member can't learn that a private channel was archived.
        if (conversation.archivedAt() != null) {
            throw new ConflictException("This channel is archived and read-only");
        }
        return ref(conversation);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public MessageNumbers takeMessageNumbers(UUID conversationId) {
        return conversations.nextMessageNumbers(conversationId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public long takeChangeNumber(UUID conversationId) {
        return conversations.nextChangeNumber(conversationId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> memberIds(UUID conversationId) {
        return conversations.findMemberIds(conversationId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<UUID> readableConversationIds(UUID workspaceId, UUID userId) {
        if (workspaces.roleOf(workspaceId, userId).isEmpty()) {
            throw new NotFoundException("Workspace not found");
        }
        return conversations.findMembershipIds(workspaceId, userId);
    }

    @Override
    @Transactional
    public void markReadUpTo(UUID conversationId, UUID userId, long seq) {
        conversations.advanceReadPosition(conversationId, userId, seq);
    }

    /**
     * Why a non-member is refused. A workspace member looking at a public channel already knows it
     * exists: 403, "join first". In every other case the conversation must stay invisible: 404.
     * (Membership of a conversation implies workspace membership: removing a workspace member
     * removes their conversation memberships in the same transaction.)
     */
    private RuntimeException refusal(ConversationRow conversation, UUID userId) {
        if (conversation.isPublicChannel() && workspaces.roleOf(conversation.workspaceId(), userId).isPresent()) {
            return new ForbiddenException("Join this channel first");
        }
        return notFound();
    }

    static ConversationRef ref(ConversationRow row) {
        return new ConversationRef(row.id(), row.workspaceId(), row.kind(), row.lastChangeSeq());
    }

    static NotFoundException notFound() {
        return new NotFoundException("Conversation not found");
    }
}
