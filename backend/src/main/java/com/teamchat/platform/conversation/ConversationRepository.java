package com.teamchat.platform.conversation;

import static com.teamchat.platform.common.time.Timestamps.fromDb;
import static com.teamchat.platform.common.time.Timestamps.toDb;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.teamchat.platform.conversation.api.ConversationKind;
import com.teamchat.platform.conversation.api.MessageNumbers;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code conversation} and {@code conversation_member}. */
@Repository
class ConversationRepository {

    record ConversationRow(UUID id, UUID workspaceId, ConversationKind kind, String name,
                           boolean isPrivate, boolean isDefault, Instant archivedAt,
                           long lastMessageSeq, long lastChangeSeq,
                           UUID dmUserLow, UUID dmUserHigh) {

        boolean isPublicChannel() {
            return kind == ConversationKind.CHANNEL && !isPrivate;
        }

        UUID otherDmUser(UUID userId) {
            return userId.equals(dmUserLow) ? dmUserHigh : dmUserLow;
        }
    }

    /** A conversation as one member sees it, for the sidebar. */
    record MembershipRow(ConversationRow conversation, long lastReadSeq) {
    }

    /** A channel in the "browse channels" list. */
    record ChannelListingRow(ConversationRow conversation, boolean joined, long memberCount) {
    }

    private static final String COLUMNS = """
            c.id, c.workspace_id, c.kind, c.name, c.is_private, c.is_default, c.archived_at,
            c.last_message_seq, c.last_change_seq, c.dm_user_low, c.dm_user_high""";

    private final JdbcClient jdbc;

    ConversationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static ConversationRow row(ResultSet rs) throws SQLException {
        return new ConversationRow(
                rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class),
                ConversationKind.valueOf(rs.getString("kind")), rs.getString("name"),
                rs.getBoolean("is_private"), rs.getBoolean("is_default"), fromDb(rs, "archived_at"),
                rs.getLong("last_message_seq"), rs.getLong("last_change_seq"),
                rs.getObject("dm_user_low", UUID.class), rs.getObject("dm_user_high", UUID.class));
    }

    Optional<ConversationRow> find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM conversation c WHERE c.id = :id")
                .param("id", id).query((rs, n) -> row(rs)).optional();
    }

    /** Locks the row until the transaction ends (ARCHITECTURE §5, step 1). */
    Optional<ConversationRow> findForUpdate(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM conversation c WHERE c.id = :id FOR UPDATE")
                .param("id", id).query((rs, n) -> row(rs)).optional();
    }

    boolean isMember(UUID conversationId, UUID userId) {
        return jdbc.sql("SELECT count(*) FROM conversation_member WHERE conversation_id = :c AND user_id = :u")
                .param("c", conversationId).param("u", userId).query(Long.class).single() == 1;
    }

    /** Membership check that also holds a shared lock on the membership row until the transaction ends. */
    boolean lockMembership(UUID conversationId, UUID userId) {
        return jdbc.sql("SELECT 1 FROM conversation_member WHERE conversation_id = :c AND user_id = :u FOR SHARE")
                .param("c", conversationId).param("u", userId).query(Integer.class).optional().isPresent();
    }

    /** Returns false if the workspace already has a channel with this name. */
    boolean insertChannel(UUID id, UUID workspaceId, String name, boolean isPrivate, boolean isDefault,
                          UUID createdBy, Instant now) {
        return jdbc.sql("""
                INSERT INTO conversation (id, workspace_id, kind, name, is_private, is_default, created_by, created_at)
                VALUES (:id, :ws, 'CHANNEL', :name, :private, :default, :by, :now)
                ON CONFLICT (workspace_id, name) WHERE kind = 'CHANNEL' DO NOTHING
                """)
                .param("id", id).param("ws", workspaceId).param("name", name)
                .param("private", isPrivate).param("default", isDefault)
                .param("by", createdBy).param("now", toDb(now))
                .update() == 1;
    }

    /**
     * Finds or creates the DM between two users. Two requests at once both run the INSERT; the
     * unique index makes the second wait for the first and then do nothing, and both then read the
     * same row. No duplicate, no error (ARCHITECTURE §4).
     */
    UUID findOrCreateDm(UUID workspaceId, UUID low, UUID high, UUID createdBy, Instant now) {
        jdbc.sql("""
                INSERT INTO conversation (id, workspace_id, kind, dm_user_low, dm_user_high, created_by, created_at)
                VALUES (:id, :ws, 'DM', :low, :high, :by, :now)
                ON CONFLICT (workspace_id, dm_user_low, dm_user_high) WHERE kind = 'DM' DO NOTHING
                """)
                .param("id", UUID.randomUUID()).param("ws", workspaceId).param("low", low).param("high", high)
                .param("by", createdBy).param("now", toDb(now))
                .update();
        return jdbc.sql("""
                SELECT id FROM conversation
                WHERE workspace_id = :ws AND kind = 'DM' AND dm_user_low = :low AND dm_user_high = :high
                """)
                .param("ws", workspaceId).param("low", low).param("high", high)
                .query(UUID.class).single();
    }

    /**
     * Adds a member. A new member starts with everything already in the conversation marked as read,
     * so joining doesn't produce a wall of unread messages. Returns false if already a member.
     *
     * <p>{@code FOR KEY SHARE} makes the read of {@code last_message_seq} wait for a send in progress,
     * and then see its message. Without it the number is read first, and only the foreign key check
     * waits: the newcomer would start with that one message unread.
     */
    boolean addMember(UUID conversationId, UUID userId, Instant now) {
        return jdbc.sql("""
                INSERT INTO conversation_member (conversation_id, user_id, last_read_seq, joined_at)
                SELECT c.id, :u, c.last_message_seq, :now FROM conversation c WHERE c.id = :c FOR KEY SHARE
                ON CONFLICT (conversation_id, user_id) DO NOTHING
                """)
                .param("c", conversationId).param("u", userId).param("now", toDb(now))
                .update() == 1;
    }

    boolean removeMember(UUID conversationId, UUID userId) {
        return jdbc.sql("DELETE FROM conversation_member WHERE conversation_id = :c AND user_id = :u")
                .param("c", conversationId).param("u", userId).update() == 1;
    }

    /** Removes the user from every channel and DM of the workspace (member removed, PRD 3.2). */
    void removeFromWorkspace(UUID workspaceId, UUID userId) {
        jdbc.sql("""
                DELETE FROM conversation_member m
                USING conversation c
                WHERE m.conversation_id = c.id AND c.workspace_id = :ws AND m.user_id = :u
                """)
                .param("ws", workspaceId).param("u", userId).update();
    }

    Optional<UUID> findDefaultChannel(UUID workspaceId) {
        return jdbc.sql("SELECT id FROM conversation WHERE workspace_id = :ws AND is_default")
                .param("ws", workspaceId).query(UUID.class).optional();
    }

    /** Every conversation of the workspace the user is in: the sidebar. */
    List<MembershipRow> findMemberships(UUID workspaceId, UUID userId) {
        return jdbc.sql("SELECT " + COLUMNS + """
                , m.last_read_seq
                FROM conversation c
                JOIN conversation_member m ON m.conversation_id = c.id AND m.user_id = :u
                WHERE c.workspace_id = :ws
                ORDER BY c.kind, c.name, c.created_at, c.id
                """)
                .param("ws", workspaceId).param("u", userId)
                .query((rs, n) -> new MembershipRow(row(rs), rs.getLong("last_read_seq")))
                .list();
    }

    List<UUID> findMembershipIds(UUID workspaceId, UUID userId) {
        return jdbc.sql("""
                SELECT c.id FROM conversation c
                JOIN conversation_member m ON m.conversation_id = c.id AND m.user_id = :u
                WHERE c.workspace_id = :ws
                """)
                .param("ws", workspaceId).param("u", userId).query(UUID.class).list();
    }

    /** Public channels, plus private channels the user is in. Other private channels stay invisible. */
    List<ChannelListingRow> findVisibleChannels(UUID workspaceId, UUID userId) {
        return jdbc.sql("SELECT " + COLUMNS + """
                , (m.user_id IS NOT NULL) AS joined,
                  (SELECT count(*) FROM conversation_member x WHERE x.conversation_id = c.id) AS member_count
                FROM conversation c
                LEFT JOIN conversation_member m ON m.conversation_id = c.id AND m.user_id = :u
                WHERE c.workspace_id = :ws AND c.kind = 'CHANNEL' AND (NOT c.is_private OR m.user_id IS NOT NULL)
                ORDER BY c.name
                """)
                .param("ws", workspaceId).param("u", userId)
                .query((rs, n) -> new ChannelListingRow(row(rs), rs.getBoolean("joined"), rs.getLong("member_count")))
                .list();
    }

    Optional<Long> findLastReadSeq(UUID conversationId, UUID userId) {
        return jdbc.sql("SELECT last_read_seq FROM conversation_member WHERE conversation_id = :c AND user_id = :u")
                .param("c", conversationId).param("u", userId).query(Long.class).optional();
    }

    List<UUID> findMemberIds(UUID conversationId) {
        return jdbc.sql("SELECT user_id FROM conversation_member WHERE conversation_id = :c ORDER BY joined_at, user_id")
                .param("c", conversationId).query(UUID.class).list();
    }

    /** Returns false if it was already archived. */
    boolean archive(UUID conversationId, Instant now) {
        return jdbc.sql("UPDATE conversation SET archived_at = :now WHERE id = :c AND archived_at IS NULL")
                .param("c", conversationId).param("now", toDb(now)).update() == 1;
    }

    /**
     * Both counters move inside the send transaction, so a rollback undoes them too: no gaps
     * (ARCHITECTURE §5, step 3). A PostgreSQL SEQUENCE would not roll back.
     */
    MessageNumbers nextMessageNumbers(UUID conversationId) {
        return jdbc.sql("""
                UPDATE conversation
                SET last_message_seq = last_message_seq + 1, last_change_seq = last_change_seq + 1
                WHERE id = :c
                RETURNING last_message_seq, last_change_seq
                """)
                .param("c", conversationId)
                .query((rs, n) -> new MessageNumbers(rs.getLong("last_message_seq"), rs.getLong("last_change_seq")))
                .single();
    }

    long nextChangeNumber(UUID conversationId) {
        return jdbc.sql("""
                UPDATE conversation SET last_change_seq = last_change_seq + 1
                WHERE id = :c
                RETURNING last_change_seq
                """)
                .param("c", conversationId).query(Long.class).single();
    }

    /**
     * Moves the read position forward, never back: two tabs reporting out of order are harmless
     * (ARCHITECTURE §7). The second of two concurrent updates waits for the first and then compares
     * with its result. Returns false if the position was already there or further, or not a member.
     */
    boolean advanceReadPosition(UUID conversationId, UUID userId, long seq) {
        return jdbc.sql("""
                UPDATE conversation_member SET last_read_seq = :seq
                WHERE conversation_id = :c AND user_id = :u AND last_read_seq < :seq
                """)
                .param("seq", seq).param("c", conversationId).param("u", userId).update() == 1;
    }
}
