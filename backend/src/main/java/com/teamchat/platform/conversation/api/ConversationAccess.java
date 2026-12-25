package com.teamchat.platform.conversation.api;

import java.util.List;
import java.util.UUID;

/**
 * What the messaging module needs from conversations: access checks and the two counters.
 * Messaging never reads {@code conversation} or {@code conversation_member} itself (ARCHITECTURE §3).
 *
 * <p>Access failures: a conversation the user can't see at all is 404. A public channel the user
 * can see but hasn't joined is 403.
 */
public interface ConversationAccess {

    /**
     * Checks the user is a member now. For reads (history, catch-up). Joins the caller's
     * transaction, so a REPEATABLE READ caller gets {@code lastChangeSeq} from the same snapshot as
     * its other reads.
     */
    ConversationRef requireMember(UUID conversationId, UUID userId);

    /**
     * Starts a write to the conversation (send, edit, delete). Requires an existing transaction and
     * holds until it ends:
     * <ol>
     *   <li>{@code SELECT ... FOR UPDATE} on the conversation row. Writers to one conversation queue
     *       here, one at a time; writers to other conversations don't wait.</li>
     *   <li>{@code FOR SHARE} on the caller's membership row, so a removal can't complete in the
     *       middle of this write.</li>
     * </ol>
     *
     * <p>Archived channels are not refused here, because deleting, and answering a retry of a message
     * stored before, still work there. Everything else must call
     * {@link ConversationRef#requireNotArchived()}. Archiving takes the same row lock, so the answer
     * holds until the caller's transaction ends.
     *
     * <p>The order matters. Every writer takes the conversation lock before any other row lock, so
     * writers queue in one place and can't deadlock. Without step 1, two sends by the same user
     * deadlock: one holds the counter row and waits to update its membership row (read position), while
     * the other holds a shared lock on that membership row and waits for the counter row. PostgreSQL
     * then aborts one of them. (Found by the "remove the lock" drill: the concurrency tests failed
     * with deadlock errors.)
     */
    ConversationRef lockForWriting(UUID conversationId, UUID userId);

    /** Takes the next message number and the next change number. Call only after {@link #lockForWriting}. */
    MessageNumbers takeMessageNumbers(UUID conversationId);

    /** Takes the next change number, for an edit or delete. Call only after {@link #lockForWriting}. */
    long takeChangeNumber(UUID conversationId);

    /**
     * Who is in the conversation now: the recipients of a live event (ARCHITECTURE §6). Requires a
     * transaction; called inside the write, so the list matches what was committed with it.
     */
    List<UUID> memberIds(UUID conversationId);

    /**
     * Every conversation of the workspace this user can read now, archived ones included: where search
     * may look. 404 if they aren't in the workspace.
     */
    List<UUID> readableConversationIds(UUID workspaceId, UUID userId);

    /** Moves the user's read position forward to {@code seq}. Never moves it back. */
    void markReadUpTo(UUID conversationId, UUID userId, long seq);
}
