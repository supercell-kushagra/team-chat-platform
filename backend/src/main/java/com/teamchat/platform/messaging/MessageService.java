package com.teamchat.platform.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.conversation.api.ConversationAccess;
import com.teamchat.platform.conversation.api.ConversationRef;
import com.teamchat.platform.conversation.api.MessageNumbers;
import com.teamchat.platform.messaging.MessageRepository.MessageRow;
import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveEvents;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sending, editing, deleting and reading messages (PRD 3.5, 5.1-5.3; ARCHITECTURE §5).
 *
 * <p>Every write runs the same way: lock the conversation row, check, take numbers, write, commit.
 * The lock queues writers to one conversation, which is what makes the numbers gapless and ordered
 * and the duplicate check reliable. Every change is announced to the conversation's members after
 * commit (ARCHITECTURE §6); clients that miss the announcement catch up with {@link #changesAfter}.
 */
@Service
class MessageService {

    static final int MAX_PAGE = 100;

    /** A client further behind than this reloads the latest page instead of catching up (PRD 5.5). */
    static final int MAX_CATCH_UP = 500;

    /** The stored message, and whether this call created it or found an earlier attempt's. */
    record SendResult(MessageRow message, boolean created) {
    }

    /** A history page, and the change number it is up to date with (the client's catch-up cursor). */
    record Page(List<MessageRow> messages, boolean hasMore, long lastChangeSeq) {
    }

    /**
     * The changes after the client's cursor, and the cursor to continue from. {@code reset} means the
     * client is too far behind (or ahead, which is a client bug): it should reload the latest page.
     */
    record Changes(List<MessageRow> messages, long lastChangeSeq, boolean reset) {
    }

    private final MessageRepository messages;
    private final ConversationAccess conversations;
    private final LiveEvents live;
    private final Clock clock;

    MessageService(MessageRepository messages, ConversationAccess conversations, LiveEvents live, Clock clock) {
        this.messages = messages;
        this.conversations = conversations;
        this.live = live;
        this.clock = clock;
    }

    /**
     * Stores a message once, however many times the client sends it (PRD 5.2).
     *
     * <p>The duplicate check runs while holding the conversation lock. Two copies of one request
     * arriving together are therefore handled one after the other, and the second finds the first.
     * The unique index on (sender_id, client_message_id) is the backstop for the one case the lock
     * doesn't cover: the same client ID sent to two different conversations at once.
     */
    @Transactional
    SendResult send(UUID conversationId, UUID senderId, UUID clientMessageId, String body) {
        ConversationRef conversation = conversations.lockForWriting(conversationId, senderId);

        Optional<MessageRow> earlier = messages.findByClientId(senderId, clientMessageId);
        if (earlier.isPresent()) {
            // Already announced when it was stored. If that announcement was lost, clients catch up.
            return new SendResult(replayOf(earlier.get(), conversationId), false);
        }

        MessageNumbers numbers = conversations.takeMessageNumbers(conversationId);
        MessageRow message = new MessageRow(UUID.randomUUID(), conversationId, numbers.seq(), numbers.changeSeq(),
                senderId, clientMessageId, body, clock.instant(), null, null);
        try {
            messages.insert(message);
        } catch (DuplicateKeyException sameIdInAnotherConversation) {
            throw reusedClientId();
        }
        // Your own messages are never unread.
        conversations.markReadUpTo(conversationId, senderId, numbers.seq());
        announce(conversation, message);
        return new SendResult(message, true);
    }

    /**
     * Tells the conversation's members, after commit. The recipients are read now, inside the
     * transaction: whoever is a member when this change commits gets it, and nobody else (PRD 5.4).
     * The sender is included, for their other tabs.
     */
    private void announce(ConversationRef conversation, MessageRow message) {
        live.publishAfterCommit(conversation.workspaceId(), conversations.memberIds(conversation.id()),
                FrameTypes.MESSAGE, MessageView.of(message));
    }

    /**
     * A retry returns the original message. A client ID already used in another conversation is a
     * client bug, not a retry: 409 rather than silently returning a message from somewhere else.
     */
    private static MessageRow replayOf(MessageRow earlier, UUID conversationId) {
        if (!earlier.conversationId().equals(conversationId)) {
            throw reusedClientId();
        }
        return earlier;
    }

    private static ConflictException reusedClientId() {
        return new ConflictException("This client message ID was already used for another message");
    }

    /**
     * History, oldest first within the page. {@code beforeSeq} null means "the latest messages".
     *
     * <p>REPEATABLE READ: the page and {@code lastChangeSeq} come from one snapshot. Under READ
     * COMMITTED a message committed between the two statements could be in neither the page (read
     * first) nor the changes after the cursor (read second, already past it), and the client would
     * never fetch it.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page history(UUID conversationId, UUID userId, Long beforeSeq, int limit) {
        ConversationRef conversation = conversations.requireMember(conversationId, userId);
        int size = Math.clamp(limit, 1, MAX_PAGE);
        long before = beforeSeq == null ? Long.MAX_VALUE : beforeSeq;
        // Ask for one extra row to learn whether an older page exists, without a COUNT query.
        List<MessageRow> rows = messages.findPageBefore(conversationId, before, size + 1);
        boolean hasMore = rows.size() > size;
        List<MessageRow> page = (hasMore ? rows.subList(0, size) : rows).reversed();
        return new Page(List.copyOf(page), hasMore, conversation.lastChangeSeq());
    }

    /**
     * Catch-up: everything that changed after the client's cursor (PRD 5.5, ARCHITECTURE §6). Same
     * snapshot rule as {@link #history}: the changes and the new cursor must agree.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Changes changesAfter(UUID conversationId, UUID userId, long afterChangeSeq) {
        ConversationRef conversation = conversations.requireMember(conversationId, userId);
        long last = conversation.lastChangeSeq();
        if (afterChangeSeq > last || last - afterChangeSeq > MAX_CATCH_UP) {
            return new Changes(List.of(), last, true);
        }
        return new Changes(messages.findChangedAfter(conversationId, afterChangeSeq), last, false);
    }

    /** Only the sender can edit. The message keeps its place (seq); it gets a new change number. */
    @Transactional
    MessageRow edit(UUID conversationId, UUID messageId, UUID userId, String body) {
        ConversationRef conversation = conversations.lockForWriting(conversationId, userId);
        MessageRow message = ownMessage(conversationId, messageId, userId);
        if (message.deletedAt() != null) {
            throw new ConflictException("This message was deleted");
        }
        if (Objects.equals(message.body(), body)) {
            return message;
        }
        long change = conversations.takeChangeNumber(conversationId);
        Instant now = clock.instant();
        messages.updateBody(messageId, body, change, now);
        MessageRow edited = new MessageRow(message.id(), message.conversationId(), message.seq(), change,
                message.senderId(), message.clientMessageId(), body, message.createdAt(), now, null);
        announce(conversation, edited);
        return edited;
    }

    /** Only the sender can delete. Deleting twice is harmless. */
    @Transactional
    void delete(UUID conversationId, UUID messageId, UUID userId) {
        ConversationRef conversation = conversations.lockForWriting(conversationId, userId);
        MessageRow message = ownMessage(conversationId, messageId, userId);
        if (message.deletedAt() != null) {
            return;
        }
        long change = conversations.takeChangeNumber(conversationId);
        Instant now = clock.instant();
        messages.markDeleted(messageId, change, now);
        announce(conversation, new MessageRow(message.id(), message.conversationId(), message.seq(), change,
                message.senderId(), message.clientMessageId(), null, message.createdAt(), message.editedAt(), now));
    }

    private MessageRow ownMessage(UUID conversationId, UUID messageId, UUID userId) {
        MessageRow message = messages.find(conversationId, messageId)
                .orElseThrow(() -> new NotFoundException("Message not found"));
        if (!message.senderId().equals(userId)) {
            throw new ForbiddenException("Only the sender can change this message");
        }
        return message;
    }
}
