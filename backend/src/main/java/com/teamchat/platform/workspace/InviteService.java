package com.teamchat.platform.workspace;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.workspace.WorkspaceRepository.InviteRow;
import com.teamchat.platform.workspace.WorkspaceRepository.MyWorkspaceRow;
import com.teamchat.platform.workspace.WorkspaceRepository.ValidInvite;
import com.teamchat.platform.workspace.api.MemberJoined;
import com.teamchat.platform.workspace.api.WorkspaceRole;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Invite links (PRD 3.2): valid for 7 days, usable any number of times, until the owner revokes them.
 *
 * <p>An unknown, expired and revoked token all give the same 404, so a caller learns nothing about
 * which tokens once existed.
 */
@Service
class InviteService {

    static final Duration VALID_FOR = Duration.ofDays(7);

    record CreatedInvite(UUID id, String token, Instant expiresAt) {
    }

    record InvitePreview(UUID workspaceId, String workspaceName, boolean alreadyMember) {
    }

    private final WorkspaceRepository workspaces;
    private final WorkspaceService workspaceService;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    InviteService(WorkspaceRepository workspaces, WorkspaceService workspaceService,
                  ApplicationEventPublisher events, Clock clock) {
        this.workspaces = workspaces;
        this.workspaceService = workspaceService;
        this.events = events;
        this.clock = clock;
    }

    /** The token is returned only here, once. The database keeps only its hash. */
    @Transactional
    CreatedInvite create(UUID workspaceId, UUID actorId) {
        workspaceService.requireOwner(workspaceId, actorId);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(VALID_FOR);
        UUID id = UUID.randomUUID();
        String token = InviteTokens.newToken();
        workspaces.insertInvite(id, workspaceId, InviteTokens.hash(token), actorId, now, expiresAt);
        return new CreatedInvite(id, token, expiresAt);
    }

    @Transactional(readOnly = true)
    List<InviteRow> listActive(UUID workspaceId, UUID actorId) {
        workspaceService.requireOwner(workspaceId, actorId);
        return workspaces.findActiveInvites(workspaceId, clock.instant());
    }

    @Transactional
    void revoke(UUID workspaceId, UUID inviteId, UUID actorId) {
        workspaceService.requireOwner(workspaceId, actorId);
        if (!workspaces.revokeInvite(workspaceId, inviteId, clock.instant())) {
            throw new NotFoundException("Invite not found");
        }
    }

    @Transactional(readOnly = true)
    InvitePreview preview(String token, UUID userId) {
        ValidInvite invite = findValid(token);
        boolean member = workspaces.findRole(invite.workspaceId(), userId).isPresent();
        return new InvitePreview(invite.workspaceId(), invite.workspaceName(), member);
    }

    /**
     * Joins the workspace. Accepting twice (a double click, or an existing member opening the link)
     * returns the workspace without changing anything: the insert is ON CONFLICT DO NOTHING, and
     * {@link MemberJoined} is published only when a row was really inserted.
     */
    @Transactional
    MyWorkspaceRow accept(String token, UUID userId) {
        ValidInvite invite = findValid(token);
        Instant now = clock.instant();
        if (workspaces.insertMember(invite.workspaceId(), userId, WorkspaceRole.MEMBER, now)) {
            events.publishEvent(new MemberJoined(invite.workspaceId(), userId, now));
        }
        return workspaceService.get(invite.workspaceId(), userId);
    }

    private ValidInvite findValid(String token) {
        return workspaces.findValidInvite(InviteTokens.hash(token), clock.instant())
                .orElseThrow(() -> new NotFoundException("This invite link is invalid or has expired"));
    }
}
