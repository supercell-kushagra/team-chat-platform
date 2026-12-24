package com.teamchat.platform.workspace;

import java.util.UUID;

import com.teamchat.platform.realtime.api.ConnectionGate;

import org.springframework.stereotype.Component;

/** Only members may open a live connection for a workspace (handshake returns 404 otherwise). */
@Component
class WorkspaceConnectionGate implements ConnectionGate {

    private final WorkspaceRepository workspaces;

    WorkspaceConnectionGate(WorkspaceRepository workspaces) {
        this.workspaces = workspaces;
    }

    @Override
    public boolean mayConnect(UUID workspaceId, UUID userId) {
        return workspaces.findRole(workspaceId, userId).isPresent();
    }
}
