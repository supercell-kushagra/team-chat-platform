package com.teamchat.platform.realtime;

import java.util.Set;
import java.util.UUID;

import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.realtime.api.ConnectionGate;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PresenceController {

    record PresenceResponse(Set<UUID> online) {
    }

    private final Presence presence;
    private final ConnectionGate gate;

    PresenceController(Presence presence, ConnectionGate gate) {
        this.presence = presence;
        this.gate = gate;
    }

    /** Who is online now. Changes after this arrive as {@code presence} frames. */
    @GetMapping("/api/workspaces/{workspaceId}/presence")
    PresenceResponse online(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId) {
        if (!gate.mayConnect(workspaceId, user.id())) {
            throw new NotFoundException("Workspace not found");
        }
        return new PresenceResponse(presence.online(workspaceId));
    }
}
