package com.teamchat.platform.messaging;

import java.util.Map;
import java.util.UUID;

import com.teamchat.platform.conversation.api.UnreadCounts;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class UnreadCountsService implements UnreadCounts {

    private final MessageRepository messages;

    UnreadCountsService(MessageRepository messages) {
        this.messages = messages;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Integer> countUnread(UUID userId, Map<UUID, Long> readPositions) {
        return readPositions.isEmpty() ? Map.of() : messages.countUnread(userId, readPositions, CAP);
    }
}
