package com.teamchat.platform.messaging;

import java.time.Instant;
import java.util.UUID;

import com.teamchat.platform.messaging.MessageRepository.MessageRow;

/**
 * A message as clients see it: in REST responses, catch-up results and live {@code message} frames
 * alike, so the client merges them all the same way. A deleted message has no body.
 */
record MessageView(UUID id, UUID conversationId, long seq, long changeSeq, UUID senderId,
                   UUID clientMessageId, String body, boolean deleted,
                   Instant createdAt, Instant editedAt) {

    static MessageView of(MessageRow m) {
        return new MessageView(m.id(), m.conversationId(), m.seq(), m.changeSeq(), m.senderId(),
                m.clientMessageId(), m.body(), m.deletedAt() != null, m.createdAt(), m.editedAt());
    }
}
