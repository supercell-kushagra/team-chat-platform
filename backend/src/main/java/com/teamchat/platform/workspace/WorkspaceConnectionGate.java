package com.teamchat.platform.workspace;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.teamchat.platform.realtime.api.ConnectionGate;
import com.teamchat.platform.workspace.WorkspaceRepository.MemberRow;

import org.springframework.stereotype.Component;

/** Only members may open a live connection for a workspace (404 otherwise) and see who is online. */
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

    @Override
    public Set<UUID> memberIds(UUID workspaceId) {
        return workspaces.findMembers(workspaceId).stream().map(MemberRow::userId).collect(Collectors.toSet());
    }
}
