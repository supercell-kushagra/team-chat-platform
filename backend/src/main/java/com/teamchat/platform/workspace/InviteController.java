package com.teamchat.platform.workspace;

import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.workspace.InviteService.InvitePreview;
import com.teamchat.platform.workspace.WorkspaceController.WorkspaceResponse;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Using an invite link. The token travels in the request body, never in a URL path or query, so it
 * doesn't end up in access logs. The browser link itself is {@code /join#<token>}: the part after
 * {@code #} is never sent to any server.
 */
@RestController
@RequestMapping("/api/invites")
class InviteController {

    record TokenRequest(@NotBlank @Size(max = 100) String token) {
    }

    private final InviteService invites;

    InviteController(InviteService invites) {
        this.invites = invites;
    }

    @PostMapping("/preview")
    InvitePreview preview(@AuthenticationPrincipal AuthenticatedUser user, @Valid @RequestBody TokenRequest request) {
        return invites.preview(request.token(), user.id());
    }

    @PostMapping("/accept")
    WorkspaceResponse accept(@AuthenticationPrincipal AuthenticatedUser user, @Valid @RequestBody TokenRequest request) {
        if (user.demo()) {
            throw new ForbiddenException("Demo accounts can't join other workspaces");
        }
        return WorkspaceResponse.of(invites.accept(request.token(), user.id()));
    }
}
