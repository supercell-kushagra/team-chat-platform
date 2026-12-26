package com.teamchat.platform.realtime;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveActivity;
import com.teamchat.platform.realtime.api.LiveEvents;
import com.teamchat.platform.realtime.api.TypingAudience;

import org.springframework.stereotype.Service;

/** Nothing here is stored in PostgreSQL, and nothing depends on it arriving (ARCHITECTURE §8). */
@Service
class LiveActivityService implements LiveActivity {

    private final Presence presence;
    private final TypingAudience typingAudience;
    private final LiveEvents live;

    LiveActivityService(Presence presence, TypingAudience typingAudience, LiveEvents live) {
        this.presence = presence;
        this.typingAudience = typingAudience;
        this.live = live;
    }

    /** Redis is called on another thread, so the caller doesn't wait for it. */
    @Override
    public void seen(UUID workspaceId, UUID userId) {
        Thread.startVirtualThread(() -> presence.beat(workspaceId, userId));
    }

    @Override
    public void typing(UUID workspaceId, UUID conversationId, UUID userId) {
        List<UUID> audience = typingAudience.audienceOf(workspaceId, conversationId, userId);
        if (!audience.isEmpty()) {
            live.publishAfterCommit(workspaceId, audience, FrameTypes.TYPING,
                    Map.of("conversationId", conversationId, "userId", userId));
        }
    }
}
