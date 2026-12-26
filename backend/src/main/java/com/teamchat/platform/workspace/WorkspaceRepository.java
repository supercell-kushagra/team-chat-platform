package com.teamchat.platform.workspace;

import static com.teamchat.platform.common.time.Timestamps.fromDb;
import static com.teamchat.platform.common.time.Timestamps.toDb;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.teamchat.platform.workspace.api.WorkspaceRole;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for the workspace module's tables. Plain SQL rather than JPA because the important statements
 * here are ones JPA doesn't express directly: {@code ON CONFLICT DO NOTHING} and {@code FOR SHARE}.
 */
@Repository
class WorkspaceRepository {

    record WorkspaceRow(UUID id, String name, UUID ownerId, boolean demo, Instant createdAt) {
    }

    record MyWorkspaceRow(UUID id, String name, WorkspaceRole role, boolean demo, Instant createdAt) {
    }

    record MemberRow(UUID userId, WorkspaceRole role, Instant joinedAt) {
    }

    record InviteRow(UUID id, UUID workspaceId, Instant createdAt, Instant expiresAt) {
    }

    record ValidInvite(UUID inviteId, UUID workspaceId, String workspaceName) {
    }

    private final JdbcClient jdbc;

    WorkspaceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Makes this user's workspace creations run one at a time, until the transaction ends. There is no
     * row to lock: the rule is about how many rows exist, and two requests at once could otherwise both
     * count two and both add a third. An advisory lock is a lock on a number, here a hash of the user.
     * (A hash shared by two users would only make one wait briefly for the other.)
     */
    void lockOwner(UUID ownerId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('workspace-owner:' || :owner, 0))")
                .param("owner", ownerId.toString()).query(rs -> { });
    }

    long countOwned(UUID ownerId) {
        return jdbc.sql("SELECT count(*) FROM workspace WHERE owner_id = :owner")
                .param("owner", ownerId).query(Long.class).single();
    }

    void insertWorkspace(UUID id, String name, UUID ownerId, boolean demo, Instant now) {
        jdbc.sql("""
                INSERT INTO workspace (id, name, owner_id, is_demo, created_at)
                VALUES (:id, :name, :owner, :demo, :now)
                """)
                .param("id", id).param("name", name).param("owner", ownerId).param("demo", demo)
                .param("now", toDb(now))
                .update();
    }

    /** Returns false if the user was already a member: joining twice is harmless. */
    boolean insertMember(UUID workspaceId, UUID userId, WorkspaceRole role, Instant now) {
        return jdbc.sql("""
                INSERT INTO workspace_member (workspace_id, user_id, role, joined_at)
                VALUES (:ws, :user, :role, :now)
                ON CONFLICT (workspace_id, user_id) DO NOTHING
                """)
                .param("ws", workspaceId).param("user", userId).param("role", role.name()).param("now", toDb(now))
                .update() == 1;
    }

    Optional<WorkspaceRole> findRole(UUID workspaceId, UUID userId) {
        return jdbc.sql("SELECT role FROM workspace_member WHERE workspace_id = :ws AND user_id = :user")
                .param("ws", workspaceId).param("user", userId)
                .query((rs, n) -> WorkspaceRole.valueOf(rs.getString("role")))
                .optional();
    }

    Optional<WorkspaceRole> lockRole(UUID workspaceId, UUID userId) {
        return jdbc.sql("SELECT role FROM workspace_member WHERE workspace_id = :ws AND user_id = :user FOR SHARE")
                .param("ws", workspaceId).param("user", userId)
                .query((rs, n) -> WorkspaceRole.valueOf(rs.getString("role")))
                .optional();
    }

    Optional<WorkspaceRow> findWorkspace(UUID workspaceId) {
        return jdbc.sql("SELECT id, name, owner_id, is_demo, created_at FROM workspace WHERE id = :id")
                .param("id", workspaceId)
                .query((rs, n) -> new WorkspaceRow(
                        rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getObject("owner_id", UUID.class), rs.getBoolean("is_demo"), fromDb(rs, "created_at")))
                .optional();
    }

    List<MyWorkspaceRow> findForUser(UUID userId) {
        return jdbc.sql("""
                SELECT w.id, w.name, m.role, w.is_demo, w.created_at
                FROM workspace_member m
                JOIN workspace w ON w.id = m.workspace_id
                WHERE m.user_id = :user
                ORDER BY lower(w.name), w.id
                """)
                .param("user", userId)
                .query((rs, n) -> new MyWorkspaceRow(
                        rs.getObject("id", UUID.class), rs.getString("name"),
                        WorkspaceRole.valueOf(rs.getString("role")), rs.getBoolean("is_demo"), fromDb(rs, "created_at")))
                .list();
    }

    List<MemberRow> findMembers(UUID workspaceId) {
        return jdbc.sql("""
                SELECT user_id, role, joined_at FROM workspace_member
                WHERE workspace_id = :ws
                ORDER BY joined_at, user_id
                """)
                .param("ws", workspaceId)
                .query((rs, n) -> new MemberRow(
                        rs.getObject("user_id", UUID.class),
                        WorkspaceRole.valueOf(rs.getString("role")), fromDb(rs, "joined_at")))
                .list();
    }

    boolean deleteMember(UUID workspaceId, UUID userId) {
        return jdbc.sql("DELETE FROM workspace_member WHERE workspace_id = :ws AND user_id = :user")
                .param("ws", workspaceId).param("user", userId)
                .update() == 1;
    }

    void insertInvite(UUID id, UUID workspaceId, String tokenHash, UUID createdBy, Instant now, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO invite (id, workspace_id, token_hash, created_by, created_at, expires_at)
                VALUES (:id, :ws, :hash, :by, :now, :expires)
                """)
                .param("id", id).param("ws", workspaceId).param("hash", tokenHash).param("by", createdBy)
                .param("now", toDb(now)).param("expires", toDb(expiresAt))
                .update();
    }

    List<InviteRow> findActiveInvites(UUID workspaceId, Instant now) {
        return jdbc.sql("""
                SELECT id, workspace_id, created_at, expires_at FROM invite
                WHERE workspace_id = :ws AND revoked_at IS NULL AND expires_at > :now
                ORDER BY created_at DESC, id
                """)
                .param("ws", workspaceId).param("now", toDb(now))
                .query((rs, n) -> new InviteRow(
                        rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class),
                        fromDb(rs, "created_at"), fromDb(rs, "expires_at")))
                .list();
    }

    /** Revokes an invite of this workspace. Returns false if there is no such invite in this workspace. */
    boolean revokeInvite(UUID workspaceId, UUID inviteId, Instant now) {
        int updated = jdbc.sql("""
                UPDATE invite SET revoked_at = :now
                WHERE id = :id AND workspace_id = :ws AND revoked_at IS NULL
                """)
                .param("now", toDb(now)).param("id", inviteId).param("ws", workspaceId)
                .update();
        if (updated == 1) {
            return true;
        }
        // Already revoked counts as success: revoking twice is harmless.
        return jdbc.sql("SELECT count(*) FROM invite WHERE id = :id AND workspace_id = :ws")
                .param("id", inviteId).param("ws", workspaceId)
                .query(Long.class).single() == 1;
    }

    Optional<ValidInvite> findValidInvite(String tokenHash, Instant now) {
        return jdbc.sql("""
                SELECT i.id, i.workspace_id, w.name
                FROM invite i JOIN workspace w ON w.id = i.workspace_id
                WHERE i.token_hash = :hash AND i.revoked_at IS NULL AND i.expires_at > :now
                """)
                .param("hash", tokenHash).param("now", toDb(now))
                .query((rs, n) -> new ValidInvite(
                        rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class), rs.getString("name")))
                .optional();
    }

    /** With everything in it: members, conversations and messages go too. Returns false if it is not a demo. */
    boolean deleteDemo(UUID workspaceId) {
        return jdbc.sql("DELETE FROM workspace WHERE id = :id AND is_demo").param("id", workspaceId).update() == 1;
    }

    boolean isDemo(UUID workspaceId) {
        return jdbc.sql("SELECT is_demo FROM workspace WHERE id = :id")
                .param("id", workspaceId).query(Boolean.class).optional().orElse(false);
    }
}
