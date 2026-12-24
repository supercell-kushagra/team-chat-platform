package com.teamchat.platform.messaging;

import java.util.List;
import java.util.UUID;

import com.teamchat.platform.attachment.api.MessageAttachments;
import com.teamchat.platform.conversation.api.ConversationAccess;
import com.teamchat.platform.messaging.MessageRepository.MessageRow;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Searching messages by words (PRD 3.9). */
@Service
class SearchService {

    static final int PAGE = 20;

    /** {@code next}: where the next page starts, or null if this was the last one. */
    record Results(List<MessageView> messages, String next) {
    }

    private final MessageRepository messages;
    private final ConversationAccess conversations;
    private final MessageAttachments attachments;

    SearchService(MessageRepository messages, ConversationAccess conversations, MessageAttachments attachments) {
        this.messages = messages;
        this.conversations = conversations;
        this.attachments = attachments;
    }

    /**
     * Searches every conversation of the workspace the user can read now. The list is read again for
     * each page, in the same snapshot as the messages, so leaving or being removed from a channel takes
     * its messages out of the very next request. Deleted messages have no text, so they can't match.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Results search(UUID workspaceId, UUID userId, String words, SearchCursor before) {
        List<UUID> readable = conversations.readableConversationIds(workspaceId, userId);
        List<MessageRow> rows = messages.search(readable, words, before.createdAt(), before.messageId(), PAGE + 1);
        boolean hasMore = rows.size() > PAGE;
        List<MessageRow> page = hasMore ? rows.subList(0, PAGE) : rows;
        var files = attachments.ofMessages(page.stream().map(MessageRow::id).toList());
        String next = hasMore ? new SearchCursor(page.getLast().createdAt(), page.getLast().id()).toString() : null;
        return new Results(page.stream().map(m -> MessageView.of(m, files.getOrDefault(m.id(), List.of()))).toList(), next);
    }
}
