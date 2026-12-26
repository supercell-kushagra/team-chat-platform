package com.teamchat.platform.demo;

import static com.teamchat.platform.common.time.Timestamps.fromDb;
import static com.teamchat.platform.common.time.Timestamps.toDb;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.teamchat.platform.demo.DemoScript.Person;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for the demo module's tables.
 *
 * <p>Lock order: a demo's own row first, then its events, then anything in the other modules. Doing an
 * event starts at the second step and must never go back to the first.
 */
@Repository
class DemoRepository {

    /** @param scriptOver someone joined from a second browser */
    record DemoRow(UUID workspaceId, Instant endsAt, int answers, boolean scriptOver) {
    }

    /** @param body the message to post, or null for "is typing" */
    record DemoEvent(UUID id, UUID workspaceId, Instant dueAt, UUID userId, UUID conversationId, String body) {
    }

    private static final String COLUMNS = "d.workspace_id, d.ends_at, d.answers, d.joined_at IS NOT NULL AS script_over";

    private final JdbcClient jdbc;

    DemoRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static DemoRow row(ResultSet rs) throws SQLException {
        return new DemoRow(rs.getObject("workspace_id", UUID.class), fromDb(rs, "ends_at"), rs.getInt("answers"),
                rs.getBoolean("script_over"));
    }

    // ---- Demos and the people in them ----

    long count() {
        return jdbc.sql("SELECT count(*) FROM demo_workspace").query(Long.class).single();
    }

    /** Until the transaction ends, no other one gets past this: a limit on how many rows exist has no row to lock. */
    void lockStarting() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('demo-start', 0))").query(rs -> { });
    }

    void insert(UUID workspaceId, Instant endsAt) {
        jdbc.sql("INSERT INTO demo_workspace (workspace_id, ends_at) VALUES (:ws, :ends)")
                .param("ws", workspaceId).param("ends", toDb(endsAt)).update();
    }

    void insertPerson(UUID workspaceId, Person person, UUID userId) {
        jdbc.sql("INSERT INTO demo_person (user_id, workspace_id, person) VALUES (:user, :ws, :person)")
                .param("user", userId).param("ws", workspaceId).param("person", person.name()).update();
    }

    /** Everyone's account, including teammates the visitor has removed from the workspace. */
    Map<Person, UUID> people(UUID workspaceId) {
        Map<Person, UUID> people = new EnumMap<>(Person.class);
        jdbc.sql("SELECT person, user_id FROM demo_person WHERE workspace_id = :ws")
                .param("ws", workspaceId)
                .query(rs -> {
                    people.put(Person.valueOf(rs.getString("person")), rs.getObject("user_id", UUID.class));
                });
        return people;
    }

    /** The demo this account belongs to, whoever it plays. */
    Optional<DemoRow> findOf(UUID userId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM demo_workspace d JOIN demo_person p USING (workspace_id)"
                        + " WHERE p.user_id = :user")
                .param("user", userId).query((rs, n) -> row(rs)).optional();
    }

    /** As {@link #findOf}, and locks the demo's row until the transaction ends. */
    Optional<DemoRow> lockOf(UUID userId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM demo_workspace d JOIN demo_person p USING (workspace_id)"
                        + " WHERE p.user_id = :user FOR UPDATE OF d")
                .param("user", userId).query((rs, n) -> row(rs)).optional();
    }

    Optional<DemoRow> lockByJoinToken(String tokenHash, Instant now) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM demo_workspace d"
                        + " WHERE d.join_token_hash = :hash AND d.ends_at > :now FOR UPDATE OF d")
                .param("hash", tokenHash).param("now", toDb(now)).query((rs, n) -> row(rs)).optional();
    }

    /** Replaces the token of an earlier link, which stops working. */
    void setJoinToken(UUID workspaceId, String tokenHash) {
        jdbc.sql("UPDATE demo_workspace SET join_token_hash = :hash WHERE workspace_id = :ws")
                .param("hash", tokenHash).param("ws", workspaceId).update();
    }

    void setJoined(UUID workspaceId, Instant now) {
        jdbc.sql("UPDATE demo_workspace SET joined_at = :now WHERE workspace_id = :ws AND joined_at IS NULL")
                .param("now", toDb(now)).param("ws", workspaceId).update();
    }

    void countAnswer(UUID workspaceId) {
        jdbc.sql("UPDATE demo_workspace SET answers = answers + 1 WHERE workspace_id = :ws")
                .param("ws", workspaceId).update();
    }

    List<UUID> findEnded(Instant now) {
        return jdbc.sql("SELECT workspace_id FROM demo_workspace WHERE ends_at <= :now ORDER BY ends_at")
                .param("now", toDb(now)).query(UUID.class).list();
    }

    /**
     * Locks the demo's row. False if it is gone, or if someone is busy with it: the other instance's
     * clean-up, or an answer being planned for the visitor's last message.
     */
    boolean claim(UUID workspaceId) {
        return jdbc.sql("SELECT 1 FROM demo_workspace WHERE workspace_id = :ws FOR UPDATE SKIP LOCKED")
                .param("ws", workspaceId).query(Integer.class).optional().isPresent();
    }

    // ---- What the teammates do next ----

    void insertEvent(DemoEvent event) {
        jdbc.sql("""
                INSERT INTO demo_event (id, workspace_id, due_at, user_id, conversation_id, body)
                VALUES (:id, :ws, :due, :user, :conversation, :body)
                """)
                .param("id", event.id()).param("ws", event.workspaceId()).param("due", toDb(event.dueAt()))
                .param("user", event.userId()).param("conversation", event.conversationId())
                .param("body", event.body()).update();
    }

    /** Whether a teammate is going to say something in this conversation by then. */
    boolean hasMessageDueBy(UUID workspaceId, UUID conversationId, Instant time) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM demo_event
                               WHERE workspace_id = :ws AND conversation_id = :conversation
                                 AND body IS NOT NULL AND due_at <= :time)
                """)
                .param("ws", workspaceId).param("conversation", conversationId).param("time", toDb(time))
                .query(Boolean.class).single();
    }

    /**
     * The next event that is due, locked until the transaction ends. The other instance skips locked rows,
     * so no event is done by both.
     *
     * <p>Only the first event of each demo can be claimed, so its events happen in order: while one
     * instance is busy with it, the other sees that the next one isn't first yet. (Both would otherwise be
     * free to take one each, and an answer could be stored before the one it follows.)
     */
    Optional<DemoEvent> claimNextDue(Instant now) {
        return jdbc.sql("""
                SELECT e.id, e.workspace_id, e.due_at, e.user_id, e.conversation_id, e.body
                FROM demo_event e
                WHERE e.due_at <= :now
                  AND NOT EXISTS (SELECT 1 FROM demo_event earlier
                                  WHERE earlier.workspace_id = e.workspace_id
                                    AND (earlier.due_at, earlier.id) < (e.due_at, e.id))
                ORDER BY e.due_at, e.id
                LIMIT 1
                FOR UPDATE OF e SKIP LOCKED
                """)
                .param("now", toDb(now))
                .query((rs, n) -> new DemoEvent(rs.getObject("id", UUID.class),
                        rs.getObject("workspace_id", UUID.class), fromDb(rs, "due_at"),
                        rs.getObject("user_id", UUID.class), rs.getObject("conversation_id", UUID.class),
                        rs.getString("body")))
                .optional();
    }

    void deleteEvent(UUID id) {
        jdbc.sql("DELETE FROM demo_event WHERE id = :id").param("id", id).update();
    }

    /** Waits for an event that is being done right now. */
    void deleteEventsOf(UUID workspaceId) {
        jdbc.sql("DELETE FROM demo_event WHERE workspace_id = :ws").param("ws", workspaceId).update();
    }
}
