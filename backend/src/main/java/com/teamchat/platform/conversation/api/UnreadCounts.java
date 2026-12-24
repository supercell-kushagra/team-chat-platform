package com.teamchat.platform.conversation.api;

import java.util.Map;
import java.util.UUID;

/**
 * Counts unread messages for the sidebar. Implemented by the messaging module, which owns the
 * messages: so conversation still depends on no other business module but workspace.
 */
public interface UnreadCounts {

    /** Counting stops here; the client shows "99+". A long-neglected channel costs no more than this. */
    int CAP = 100;

    /**
     * For each conversation, the messages after the given read position that are not deleted and not
     * sent by this user, at most {@link #CAP}. Joins the caller's transaction, so the counts belong to
     * the same snapshot as the read positions.
     *
     * @param readPositions last read message number, by conversation
     */
    Map<UUID, Integer> countUnread(UUID userId, Map<UUID, Long> readPositions);
}
