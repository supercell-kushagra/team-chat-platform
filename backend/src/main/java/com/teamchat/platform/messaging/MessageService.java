package com.teamchat.platform.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.teamchat.platform.attachment.api.MessageAttachments;
import com.teamchat.platform.common.web.BadRequestException;
import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.conversation.api.ConversationAccess;
import com.teamchat.platform.conversation.api.ConversationKind;
import com.teamchat.platform.conversation.api.ConversationRef;
import com.teamchat.platform.conversation.api.MessageNumbers;
import com.teamchat.platform.messaging.MessageRepository.MessageRow;
import com.teamchat.platform.messaging.api.ScriptedMessages;
import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveEvents;
import com.teamchat.platform.workspace.api.WorkspaceMembership;
import com.teamchat.platform.workspace.api.WorkspaceRole;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Sending, editing, deleting and reading messages (PRD 3.5, 5.1-5.3; ARCHITECTURE §5).
 *
 * <p>Every write runs the same way: lock the conversation row, check, take numbers, write, commit.
 * The lock queues writers to one conversation, which is what makes the numbers gapless and ordered
 * and the duplicate check reliable. Every change is announced to the conversation's members after
 * commit (ARCHITECTURE §6); clients that miss the announcement catch up with {@link #changesAfter}.
 */
@Service
class MessageService implements ScriptedMessages {

    static final int MAX_PAGE = 100;

    /** A client further behind than this reloads the latest page instead of catching up (PRD 5.5). */
    static final int MAX_CATCH_UP = 500;

    /** The stored message, and whether this call created it or found an earlier attempt's. */
    record SendResult(MessageView message, boolean created) {
    }

    /** A history page, and the change number it is up to date with (the client's catch-up cursor). */
    record Page(List<MessageView> messages, boolean hasMore, long lastChangeSeq) {
    }

    /**
     * The changes after the client's cursor, and the cursor to continue from. {@code reset} means the
     * client is too far behind (or ahead, which is a client bug): it should reload the latest page.
     */
    record Changes(List<MessageView> messages, long lastChangeSeq, boolean reset) {
    }

    private final MessageRepository messages;
    private final ConversationAccess conversations;
    private final WorkspaceMembership workspaces;
    private final MessageAttachments attachments;
    private final LiveEvents live;
    private final Clock clock;
    private final Counter sent;

    MessageService(MessageRepository messages, ConversationAccess conversations, WorkspaceMembership workspaces,
                   MessageAttachments attachments, LiveEvents live, Clock clock, MeterRegistry meters) {
        this.messages = messages;
        this.conversations = conversations;
        this.workspaces = workspaces;
        this.attachments = attachments;
        this.live = live;
        this.clock = clock;
        this.sent = Counter.builder("chat.messages.sent")
                .description("Messages stored, those of demo teammates included; retries of a stored one are not")
                .register(meters);
    }

    /**
     * Stores a message once, however many times the client sends it (PRD 5.2).
     *
     * <p>The duplicate check runs while holding the conversation lock. Two copies of one request
     * arriving together are therefore handled one after the other, and the second finds the first.
     * The unique index on (sender_id, client_message_id) is the backstop for the one case the lock
     * doesn't cover: the same client ID sent to two different conversations at once.
     *
     * <p>The files are attached in the same transaction: a message is never stored without the files it
     * was sent with, and if one can't be used, nothing is stored and no number is used.
     *
     * <p>A retry is answered before asking whether the channel is archived: the message was stored
     * before that, everyone can read it, and telling its sender "not sent" would be wrong.
     */
    @Transactional
    SendResult send(UUID conversationId, UUID senderId, UUID clientMessageId, String text, List<UUID> attachmentIds) {
        String body = textOrEmpty(text, !attachmentIds.isEmpty());
        ConversationRef conversation = conversations.lockForWriting(conversationId, senderId);

        Optional<MessageRow> earlier = messages.findByClientId(senderId, clientMessageId);
        if (earlier.isPresent()) {
            // Already announced when it was stored. If that announcement was lost, clients catch up.
            return new SendResult(view(replayOf(earlier.get(), conversationId)), false);
        }
        conversation.requireNotArchived();

        MessageNumbers numbers = conversations.takeMessageNumbers(conversationId);
        MessageRow message = new MessageRow(UUID.randomUUID(), conversationId, numbers.seq(), numbers.changeSeq(),
                senderId, clientMessageId, body, clock.instant(), null, null);
        try {
            messages.insert(message);
        } catch (DuplicateKeyException sameIdInAnotherConversation) {
            throw reusedClientId();
        }
        MessageView view = MessageView.of(message,
                attachments.attach(conversationId, senderId, message.id(), attachmentIds));
        // Your own messages are never unread.
        conversations.markReadUpTo(conversationId, senderId, numbers.seq());
        announce(conversation, view);
        countAfterCommit();
        return new SendResult(view, true);
    }

    @Override
    @Transactional
    public void post(UUID conversationId, UUID senderId, UUID clientMessageId, String text) {
        send(conversationId, senderId, clientMessageId, text, List.of());
    }

    @Override
    @Transactional
    public long importHistory(UUID conversationId, List<PastMessage> history) {
        long last = 0;
        for (PastMessage past : history) {
            conversations.lockForWriting(conversationId, past.senderId()).requireNotArchived();
            MessageNumbers numbers = conversations.takeMessageNumbers(conversationId);
            messages.insert(new MessageRow(UUID.randomUUID(), conversationId, numbers.seq(), numbers.changeSeq(),
                    past.senderId(), UUID.randomUUID(), textOrEmpty(past.text(), false), past.sentAt(), null, null));
            conversations.markReadUpTo(conversationId, past.senderId(), numbers.seq());
            last = numbers.seq();
        }
        return last;
    }

    /** A message needs text or a file (PRD 3.5). Only spaces is no text. */
    private static String textOrEmpty(String text, boolean hasFiles) {
        if (!text.isBlank()) {
            return text;
        }
        if (!hasFiles) {
            throw new BadRequestException("Write a message or attach a file");
        }
        return "";
    }

    /**
     * Tells the conversation's members, after commit. The recipients are read now, inside the
     * transaction: whoever is a member when this change commits gets it, and nobody else (PRD 5.4).
     * The sender is included, for their other tabs.
     */
    private void announce(ConversationRef conversation, MessageView message) {
        live.publishAfterCommit(conversation.workspaceId(), conversations.memberIds(conversation.id()),
                FrameTypes.MESSAGE, message);
    }

    private void countAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                sent.increment();
            }
        });
    }

    private MessageView view(MessageRow message) {
        return views(List.of(message)).getFirst();
    }

    /** Adds the attachments, with one query for the whole list. */
    private List<MessageView> views(List<MessageRow> rows) {
        var files = attachments.ofMessages(rows.stream().map(MessageRow::id).toList());
        return rows.stream().map(m -> MessageView.of(m, files.getOrDefault(m.id(), List.of()))).toList();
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
        return new Page(views(page), hasMore, conversation.lastChangeSeq());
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
        return new Changes(views(messages.findChangedAfter(conversationId, afterChangeSeq)), last, false);
    }

    /** Only the sender can edit. The message keeps its place (seq); it gets a new change number. */
    @Transactional
    MessageView edit(UUID conversationId, UUID messageId, UUID userId, String text) {
        ConversationRef conversation = conversations.lockForWriting(conversationId, userId);
        conversation.requireNotArchived();
        MessageRow message = find(conversationId, messageId);
        if (!message.senderId().equals(userId)) {
            throw new ForbiddenException("Only the sender can edit this message");
        }
        if (message.deletedAt() != null) {
            throw new ConflictException("This message was deleted");
        }
        String body = textOrEmpty(text, !view(message).attachments().isEmpty());
        if (Objects.equals(message.body(), body)) {
            return view(message);
        }
        long change = conversations.takeChangeNumber(conversationId);
        Instant now = clock.instant();
        messages.updateBody(messageId, body, change, now);
        MessageView edited = view(new MessageRow(message.id(), message.conversationId(), message.seq(), change,
                message.senderId(), message.clientMessageId(), body, message.createdAt(), now, null));
        announce(conversation, edited);
        return edited;
    }

    /**
     * The sender can delete a message, and in a channel the workspace owner can too. Its files go with
     * it. Both also work in an archived channel (D29): files count against the workspace's storage until
     * their message is deleted, so without this the files of an archived channel, or of someone who left,
     * would take up space for ever. Deleting twice is harmless.
     */
    @Transactional
    void delete(UUID conversationId, UUID messageId, UUID userId) {
        ConversationRef conversation = conversations.lockForWriting(conversationId, userId);
        MessageRow message = find(conversationId, messageId);
        if (!message.senderId().equals(userId) && !ownsChannel(conversation, userId)) {
            throw new ForbiddenException(conversation.kind() == ConversationKind.CHANNEL
                    ? "Only the sender or the workspace owner can delete this message"
                    : "Only the sender can delete this message");
        }
        if (message.deletedAt() != null) {
            return;
        }
        long change = conversations.takeChangeNumber(conversationId);
        Instant now = clock.instant();
        messages.markDeleted(messageId, change, now);
        attachments.removeFrom(messageId);
        announce(conversation, MessageView.of(new MessageRow(message.id(), message.conversationId(), message.seq(), change,
                message.senderId(), message.clientMessageId(), null, message.createdAt(), message.editedAt(), now), List.of()));
    }

    /** What two people write to each other is theirs alone, whoever owns the workspace. */
    private boolean ownsChannel(ConversationRef conversation, UUID userId) {
        return conversation.kind() == ConversationKind.CHANNEL
                && workspaces.roleOf(conversation.workspaceId(), userId).orElse(null) == WorkspaceRole.OWNER;
    }

    private MessageRow find(UUID conversationId, UUID messageId) {
        return messages.find(conversationId, messageId)
                .orElseThrow(() -> new NotFoundException("Message not found"));
    }
}
