package com.teamchat.platform.workspace;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.StorableText;
import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.workspace.WorkspaceRepository.MyWorkspaceRow;
import com.teamchat.platform.workspace.WorkspaceService.MemberView;
import com.teamchat.platform.workspace.api.WorkspaceRole;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/workspaces")
class WorkspaceController {

    record CreateWorkspaceRequest(@NotBlank @Size(max = 80) @StorableText String name) {
    }

    /** {@code demo}: a visitor's sample workspace, where some features are off (PRD 3.10). */
    record WorkspaceResponse(UUID id, String name, WorkspaceRole role, boolean demo, Instant createdAt) {
        static WorkspaceResponse of(MyWorkspaceRow row) {
            return new WorkspaceResponse(row.id(), row.name(), row.role(), row.demo(), row.createdAt());
        }
    }

    record InviteCreatedResponse(UUID id, String token, Instant expiresAt) {
    }

    record InviteResponse(UUID id, Instant createdAt, Instant expiresAt) {
    }

    private final WorkspaceService workspaces;
    private final InviteService invites;
    private final RateLimiter rateLimiter;

    WorkspaceController(WorkspaceService workspaces, InviteService invites, RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
        this.workspaces = workspaces;
        this.invites = invites;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WorkspaceResponse create(@AuthenticationPrincipal AuthenticatedUser user,
                             @Valid @RequestBody CreateWorkspaceRequest request) {
        if (user.demo()) {
            throw new ForbiddenException("Demo accounts can't create workspaces");
        }
        rateLimiter.check(RateLimit.CREATE_WORKSPACE, user.id().toString());
        return WorkspaceResponse.of(workspaces.create(user.id(), request.name()));
    }

    @GetMapping
    List<WorkspaceResponse> mine(@AuthenticationPrincipal AuthenticatedUser user) {
        return workspaces.listMine(user.id()).stream().map(WorkspaceResponse::of).toList();
    }

    @GetMapping("/{workspaceId}")
    WorkspaceResponse get(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId) {
        return WorkspaceResponse.of(workspaces.get(workspaceId, user.id()));
    }

    @GetMapping("/{workspaceId}/members")
    List<MemberView> members(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId) {
        return workspaces.members(workspaceId, user.id());
    }

    @DeleteMapping("/{workspaceId}/members/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeMember(@AuthenticationPrincipal AuthenticatedUser user,
                      @PathVariable UUID workspaceId, @PathVariable UUID memberId) {
        workspaces.removeMember(workspaceId, user.id(), memberId);
    }

    @PostMapping("/{workspaceId}/invites")
    @ResponseStatus(HttpStatus.CREATED)
    InviteCreatedResponse createInvite(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId) {
        rateLimiter.check(RateLimit.CREATE_INVITE, user.id().toString());
        var invite = invites.create(workspaceId, user.id());
        return new InviteCreatedResponse(invite.id(), invite.token(), invite.expiresAt());
    }

    @GetMapping("/{workspaceId}/invites")
    List<InviteResponse> activeInvites(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId) {
        return invites.listActive(workspaceId, user.id()).stream()
                .map(i -> new InviteResponse(i.id(), i.createdAt(), i.expiresAt()))
                .toList();
    }

    @DeleteMapping("/{workspaceId}/invites/{inviteId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeInvite(@AuthenticationPrincipal AuthenticatedUser user,
                      @PathVariable UUID workspaceId, @PathVariable UUID inviteId) {
        invites.revoke(workspaceId, inviteId, user.id());
    }
}
