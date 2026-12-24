package com.teamchat.platform.messaging;

import static com.teamchat.platform.common.time.Timestamps.fromDb;
import static com.teamchat.platform.common.time.Timestamps.toDb;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class MessageRepository {

    record MessageRow(UUID id, UUID conversationId, long seq, long changeSeq, UUID senderId,
                      UUID clientMessageId, String body, Instant createdAt, Instant editedAt, Instant deletedAt) {
    }

    private static final String COLUMNS = """
            id, conversation_id, seq, change_seq, sender_id, client_message_id,
            body, created_at, edited_at, deleted_at""";

    private final JdbcClient jdbc;

    MessageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static MessageRow row(ResultSet rs) throws SQLException {
        return new MessageRow(
                rs.getObject("id", UUID.class), rs.getObject("conversation_id", UUID.class),
                rs.getLong("seq"), rs.getLong("change_seq"), rs.getObject("sender_id", UUID.class),
                rs.getObject("client_message_id", UUID.class), rs.getString("body"),
                fromDb(rs, "created_at"), fromDb(rs, "edited_at"), fromDb(rs, "deleted_at"));
    }

    Optional<MessageRow> findByClientId(UUID senderId, UUID clientMessageId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message WHERE sender_id = :s AND client_message_id = :cid")
                .param("s", senderId).param("cid", clientMessageId)
                .query((rs, n) -> row(rs)).optional();
    }

    Optional<MessageRow> find(UUID conversationId, UUID messageId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message WHERE id = :id AND conversation_id = :c")
                .param("id", messageId).param("c", conversationId)
                .query((rs, n) -> row(rs)).optional();
    }

    void insert(MessageRow m) {
        jdbc.sql("""
                INSERT INTO message (id, conversation_id, seq, change_seq, sender_id, client_message_id, body, created_at)
                VALUES (:id, :c, :seq, :change, :sender, :cid, :body, :now)
                """)
                .param("id", m.id()).param("c", m.conversationId()).param("seq", m.seq())
                .param("change", m.changeSeq()).param("sender", m.senderId()).param("cid", m.clientMessageId())
                .param("body", m.body()).param("now", toDb(m.createdAt()))
                .update();
    }

    /**
     * One page of history, newest first, before message number {@code beforeSeq}: keyset pagination.
     * It walks the (conversation_id, seq) index from a known point, so page 500 costs the same as
     * page 1, and a message arriving meanwhile can't shift the pages (OFFSET would do both badly).
     */
    List<MessageRow> findPageBefore(UUID conversationId, long beforeSeq, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """

                FROM message
                WHERE conversation_id = :c AND seq < :before
                ORDER BY seq DESC
                LIMIT :limit
                """)
                .param("c", conversationId).param("before", beforeSeq).param("limit", limit)
                .query((rs, n) -> row(rs)).list();
    }

    /**
     * Every message whose latest change is after {@code afterChangeSeq}, in change order: new
     * messages, edits and deletes in one list (ARCHITECTURE §5, §6). Walks the
     * (conversation_id, change_seq) index. A message changed twice appears once, with its latest
     * state, so the result can have fewer rows than changes.
     */
    List<MessageRow> findChangedAfter(UUID conversationId, long afterChangeSeq) {
        return jdbc.sql("SELECT " + COLUMNS + """

                FROM message
                WHERE conversation_id = :c AND change_seq > :after
                ORDER BY change_seq
                """)
                .param("c", conversationId).param("after", afterChangeSeq)
                .query((rs, n) -> row(rs)).list();
    }

    /**
     * Unread messages per conversation (ARCHITECTURE §7), in one query. For each conversation it walks
     * the (conversation_id, seq) index from the read position and stops after {@code cap} matches.
     */
    Map<UUID, Integer> countUnread(UUID userId, Map<UUID, Long> readPositions, int cap) {
        List<UUID> ids = List.copyOf(readPositions.keySet());
        Map<UUID, Integer> counts = new HashMap<>();
        jdbc.sql("""
                SELECT p.id, (SELECT count(*) FROM (
                                SELECT 1 FROM message m
                                WHERE m.conversation_id = p.id AND m.seq > p.read_seq
                                  AND m.sender_id <> :u AND m.deleted_at IS NULL
                                LIMIT :cap) unread) AS unread
                FROM unnest(string_to_array(:ids, ',')::uuid[],
                            string_to_array(:positions, ',')::bigint[]) AS p (id, read_seq)
                """)
                .param("u", userId).param("cap", cap)
                .param("ids", ids.stream().map(UUID::toString).collect(Collectors.joining(",")))
                .param("positions", ids.stream().map(id -> readPositions.get(id).toString()).collect(Collectors.joining(",")))
                .query(rs -> {
                    counts.put(rs.getObject("id", UUID.class), rs.getInt("unread"));
                });
        return counts;
    }

    /**
     * Messages containing the searched words, newest first, only from the given conversations.
     * {@code websearch_to_tsquery} accepts anything a person types (quotes for a phrase, minus to
     * exclude) and never fails on odd input. Pages continue from the last message shown, like
     * {@link #findPageBefore}; the ID breaks ties between messages of the same instant.
     */
    List<MessageRow> search(List<UUID> conversationIds, String words, Instant beforeTime, UUID beforeId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """

                FROM message
                WHERE search_vector @@ websearch_to_tsquery('simple', :words)
                  AND conversation_id = ANY (string_to_array(:ids, ',')::uuid[])
                  AND (created_at, id) < (:beforeTime, :beforeId)
                ORDER BY created_at DESC, id DESC
                LIMIT :limit
                """)
                .param("words", words).param("limit", limit)
                .param("ids", conversationIds.stream().map(UUID::toString).collect(Collectors.joining(",")))
                .param("beforeTime", toDb(beforeTime)).param("beforeId", beforeId)
                .query((rs, n) -> row(rs)).list();
    }

    void updateBody(UUID messageId, String body, long changeSeq, Instant now) {
        jdbc.sql("UPDATE message SET body = :body, edited_at = :now, change_seq = :change WHERE id = :id")
                .param("body", body).param("now", toDb(now)).param("change", changeSeq).param("id", messageId)
                .update();
    }

    /** The text is removed, not hidden: the row and its numbers stay so the order has no hole (PRD 3.5). */
    void markDeleted(UUID messageId, long changeSeq, Instant now) {
        jdbc.sql("UPDATE message SET body = NULL, deleted_at = :now, change_seq = :change WHERE id = :id")
                .param("now", toDb(now)).param("change", changeSeq).param("id", messageId)
                .update();
    }
}
