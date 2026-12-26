package com.teamchat.platform.realtime.api;

import java.util.UUID;

/** What others notice of a member before any message: that they are there, and that they are typing. */
public interface LiveActivity {

    /** They are there now: online for the next minute, as after a heartbeat. Returns at once. */
    void seen(UUID workspaceId, UUID userId);

    /**
     * They are typing. Tells the other members of the conversation, after the current transaction commits.
     * Nobody is told if they may not write there.
     */
    void typing(UUID workspaceId, UUID conversationId, UUID userId);
}
