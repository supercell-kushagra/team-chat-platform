package com.teamchat.platform.attachment;

import static com.teamchat.platform.common.time.Timestamps.fromDb;
import static com.teamchat.platform.common.time.Timestamps.toDb;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code attachment}. */
@Repository
class AttachmentRepository {

    record AttachmentRow(UUID id, UUID uploaderId, UUID workspaceId, UUID conversationId, UUID messageId,
                         String objectKey, String fileName, String contentType, long sizeBytes) {
    }

    record RemovedFile(UUID id, String objectKey, Instant removedAt) {
    }

    private static final String COLUMNS =
            "id, uploader_id, workspace_id, conversation_id, message_id, object_key, file_name, content_type, size_bytes";

    private final JdbcClient jdbc;

    AttachmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static AttachmentRow row(ResultSet rs) throws SQLException {
        return new AttachmentRow(rs.getObject("id", UUID.class), rs.getObject("uploader_id", UUID.class),
                rs.getObject("workspace_id", UUID.class), rs.getObject("conversation_id", UUID.class),
                rs.getObject("message_id", UUID.class),
                rs.getString("object_key"), rs.getString("file_name"), rs.getString("content_type"),
                rs.getLong("size_bytes"));
    }

    /**
     * Makes uploads to one workspace wait for each other until the transaction ends. The limit is about
     * a sum over rows, so there is no single row to lock.
     */
    void lockStorage(UUID workspaceId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('workspace-files:' || :ws, 0))")
                .param("ws", workspaceId.toString()).query(rs -> { });
    }

    /** Files waiting for the clean-up count too: they still take up space. */
    long storedBytes(UUID workspaceId) {
        return jdbc.sql("SELECT coalesce(sum(size_bytes), 0) FROM attachment WHERE workspace_id = :ws")
                .param("ws", workspaceId).query(Long.class).single();
    }

    void insert(AttachmentRow a, Instant now) {
        jdbc.sql("""
                INSERT INTO attachment (id, uploader_id, workspace_id, conversation_id, object_key, file_name, content_type,
                                        size_bytes, created_at)
                VALUES (:id, :uploader, :ws, :c, :key, :name, :type, :size, :now)
                """)
                .param("id", a.id()).param("uploader", a.uploaderId())
                .param("ws", a.workspaceId()).param("c", a.conversationId())
                .param("key", a.objectKey()).param("name", a.fileName()).param("type", a.contentType())
                .param("size", a.sizeBytes()).param("now", toDb(now))
                .update();
    }

    Optional<AttachmentRow> findAvailable(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM attachment WHERE id = :id AND removed_at IS NULL")
                .param("id", id).query((rs, n) -> row(rs)).optional();
    }

    /**
     * Every condition is in the UPDATE itself, so checking and taking are one step: if the clean-up is
     * removing this file at the same moment, one of the two waits and then finds the row changed.
     */
    Optional<AttachmentRow> attach(UUID id, UUID uploaderId, UUID conversationId, UUID messageId, int position) {
        return jdbc.sql("""
                UPDATE attachment SET message_id = :m, position = :position
                WHERE id = :id AND uploader_id = :uploader AND conversation_id = :c
                  AND message_id IS NULL AND removed_at IS NULL
                RETURNING """ + " " + COLUMNS)
                .param("m", messageId).param("position", position).param("id", id)
                .param("uploader", uploaderId).param("c", conversationId)
                .query((rs, n) -> row(rs)).optional();
    }

    List<AttachmentRow> findForMessages(Collection<UUID> messageIds) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM attachment
                WHERE message_id IN (:ids) AND removed_at IS NULL
                ORDER BY message_id, position
                """)
                .param("ids", messageIds).query((rs, n) -> row(rs)).list();
    }

    void markRemoved(UUID id, Instant now) {
        jdbc.sql("UPDATE attachment SET removed_at = :now WHERE id = :id AND removed_at IS NULL")
                .param("now", toDb(now)).param("id", id).update();
    }

    void markRemovedFromMessage(UUID messageId, Instant now) {
        jdbc.sql("UPDATE attachment SET removed_at = :now WHERE message_id = :m AND removed_at IS NULL")
                .param("now", toDb(now)).param("m", messageId).update();
    }

    /** Returns false if this is not an upload of theirs waiting to be sent. */
    boolean markUnsentRemoved(UUID id, UUID uploaderId, Instant now) {
        return jdbc.sql("""
                UPDATE attachment SET removed_at = :now
                WHERE id = :id AND uploader_id = :uploader AND message_id IS NULL AND removed_at IS NULL
                """)
                .param("now", toDb(now)).param("id", id).param("uploader", uploaderId).update() == 1;
    }

    int markUnsentRemoved(Instant uploadedBefore, Instant now) {
        return jdbc.sql("""
                UPDATE attachment SET removed_at = :now
                WHERE message_id IS NULL AND removed_at IS NULL AND created_at < :before
                """)
                .param("now", toDb(now)).param("before", toDb(uploadedBefore)).update();
    }

    /**
     * The next files to delete, oldest first, after the given one. Locks the rows until the transaction
     * ends. Rows the other instance has locked are skipped.
     */
    List<RemovedFile> claimRemovedAfter(Instant removedAt, UUID id, int limit) {
        return jdbc.sql("""
                SELECT id, object_key, removed_at FROM attachment
                WHERE removed_at IS NOT NULL AND (removed_at, id) > (:removedAt, :id)
                ORDER BY removed_at, id
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
                """)
                .param("removedAt", toDb(removedAt)).param("id", id).param("limit", limit)
                .query((rs, n) -> new RemovedFile(rs.getObject("id", UUID.class), rs.getString("object_key"),
                        fromDb(rs, "removed_at")))
                .list();
    }

    void delete(UUID id) {
        jdbc.sql("DELETE FROM attachment WHERE id = :id").param("id", id).update();
    }
}
