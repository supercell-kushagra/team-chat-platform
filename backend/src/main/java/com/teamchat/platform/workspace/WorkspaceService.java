package com.teamchat.platform.workspace;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.teamchat.platform.common.web.BadRequestException;
import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.identity.api.UserDirectory;
import com.teamchat.platform.identity.api.UserSummary;
import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveEvents;
import com.teamchat.platform.workspace.WorkspaceRepository.MyWorkspaceRow;
import com.teamchat.platform.workspace.api.MemberJoined;
import com.teamchat.platform.workspace.api.MemberRemoved;
import com.teamchat.platform.workspace.api.WorkspaceCreated;
import com.teamchat.platform.workspace.api.WorkspaceMembership;
import com.teamchat.platform.workspace.api.WorkspaceRole;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workspaces and their members (PRD 3.2).
 *
 * <p>Access rule used throughout: someone who isn't a member gets 404 for everything in the
 * workspace, so workspace IDs can't be probed. A member who isn't the owner gets 403 for owner-only
 * actions, because they already know the workspace exists.
 */
@Service
class WorkspaceService implements WorkspaceMembership {

    static final int MAX_OWNED = 3;

    record MemberView(UUID userId, String displayName, WorkspaceRole role, Instant joinedAt) {
    }

    private final WorkspaceRepository workspaces;
    private final UserDirectory users;
    private final ApplicationEventPublisher events;
    private final LiveEvents live;
    private final Clock clock;

    WorkspaceService(WorkspaceRepository workspaces, UserDirectory users, ApplicationEventPublisher events,
                     LiveEvents live, Clock clock) {
        this.workspaces = workspaces;
        this.users = users;
        this.events = events;
        this.live = live;
        this.clock = clock;
    }

    /** One person can own at most {@link #MAX_OWNED} (PRD 3.2). */
    @Transactional
    MyWorkspaceRow create(UUID ownerId, String name) {
        workspaces.lockOwner(ownerId);
        if (workspaces.countOwned(ownerId) >= MAX_OWNED) {
            throw new ConflictException("You can own at most " + MAX_OWNED + " workspaces");
        }
        return insert(ownerId, name.strip(), false);
    }

    /**
     * Creates the workspace, makes the creator its owner, and (through {@link WorkspaceCreated})
     * creates #general, all in the caller's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    MyWorkspaceRow insert(UUID ownerId, String name, boolean demo) {
        Instant now = clock.instant();
        UUID id = UUID.randomUUID();
        workspaces.insertWorkspace(id, name, ownerId, demo, now);
        workspaces.insertMember(id, ownerId, WorkspaceRole.OWNER, now);
        events.publishEvent(new WorkspaceCreated(id, ownerId, now));
        return new MyWorkspaceRow(id, name, WorkspaceRole.OWNER, demo, now);
    }

    /**
     * Doing it twice is harmless: the insert is ON CONFLICT DO NOTHING, and {@link MemberJoined} is
     * published only when a row was really inserted.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void addMember(UUID workspaceId, UUID userId) {
        Instant now = clock.instant();
        if (workspaces.insertMember(workspaceId, userId, WorkspaceRole.MEMBER, now)) {
            events.publishEvent(new MemberJoined(workspaceId, userId, now));
        }
    }

    @Transactional(readOnly = true)
    List<MyWorkspaceRow> listMine(UUID userId) {
        return workspaces.findForUser(userId);
    }

    @Transactional(readOnly = true)
    MyWorkspaceRow get(UUID workspaceId, UUID userId) {
        WorkspaceRole role = requireMember(workspaceId, userId);
        var workspace = workspaces.findWorkspace(workspaceId).orElseThrow(WorkspaceService::notFound);
        return new MyWorkspaceRow(workspace.id(), workspace.name(), role, workspace.demo(), workspace.createdAt());
    }

    @Transactional(readOnly = true)
    List<MemberView> members(UUID workspaceId, UUID userId) {
        requireMember(workspaceId, userId);
        var members = workspaces.findMembers(workspaceId);
        Map<UUID, UserSummary> names = users.findByIds(members.stream().map(WorkspaceRepository.MemberRow::userId).toList());
        return members.stream()
                .map(m -> new MemberView(m.userId(),
                        Optional.ofNullable(names.get(m.userId())).map(UserSummary::displayName).orElse("Unknown user"),
                        m.role(), m.joinedAt()))
                .toList();
    }

    /**
     * Removes a member. Through {@link MemberRemoved}, the same transaction also removes them from
     * every channel and DM in the workspace, so their next request is refused (PRD 3.2, 5.4).
     *
     * <p>Live events stop at once without any extra step: every later event's recipient list is read
     * from membership, which no longer includes them. The {@code workspace.removed} frame only tells
     * their open tabs to leave; it is not what protects the data.
     */
    @Transactional
    void removeMember(UUID workspaceId, UUID actorId, UUID memberId) {
        requireOwner(workspaceId, actorId);
        if (actorId.equals(memberId)) {
            throw new BadRequestException("The owner can't be removed from their own workspace");
        }
        if (!workspaces.deleteMember(workspaceId, memberId)) {
            throw new NotFoundException("Member not found");
        }
        events.publishEvent(new MemberRemoved(workspaceId, memberId));
        live.publishAfterCommit(workspaceId, List.of(memberId), FrameTypes.WORKSPACE_REMOVED,
                Map.of("workspaceId", workspaceId));
    }

    WorkspaceRole requireMember(UUID workspaceId, UUID userId) {
        return workspaces.findRole(workspaceId, userId).orElseThrow(WorkspaceService::notFound);
    }

    void requireOwner(UUID workspaceId, UUID userId) {
        if (requireMember(workspaceId, userId) != WorkspaceRole.OWNER) {
            throw new ForbiddenException("Only the workspace owner can do this");
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<WorkspaceRole> roleOf(UUID workspaceId, UUID userId) {
        return workspaces.findRole(workspaceId, userId);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isDemo(UUID workspaceId) {
        return workspaces.isDemo(workspaceId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<WorkspaceRole> lockRoleOf(UUID workspaceId, UUID userId) {
        return workspaces.lockRole(workspaceId, userId);
    }

    static NotFoundException notFound() {
        return new NotFoundException("Workspace not found");
    }
}
