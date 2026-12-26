package com.teamchat.platform.messaging.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Messages that no person types: the demo's sample history, and what its sample teammates say
 * (PRD 3.10). The sender must be in the conversation, and the messages get the same numbers as any others.
 */
public interface ScriptedMessages {

    record PastMessage(UUID senderId, Instant sentAt, String text) {
    }

    /**
     * Stores messages of the past, in this order, without telling anyone. For a conversation nobody has
     * open yet. Returns the number of the last one.
     */
    long importHistory(UUID conversationId, List<PastMessage> history);

    /**
     * Sends a message now, exactly as if this person had: the same checks, and everyone in the
     * conversation is told. Sending with the same {@code clientMessageId} again changes nothing.
     */
    void post(UUID conversationId, UUID senderId, UUID clientMessageId, String text);
}
