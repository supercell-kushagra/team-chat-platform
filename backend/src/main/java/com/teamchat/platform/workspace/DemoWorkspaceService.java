package com.teamchat.platform.workspace;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveEvents;
import com.teamchat.platform.workspace.WorkspaceRepository.MemberRow;
import com.teamchat.platform.workspace.api.DemoWorkspaces;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(propagation = Propagation.MANDATORY)
class DemoWorkspaceService implements DemoWorkspaces {

    private final WorkspaceRepository workspaces;
    private final WorkspaceService workspaceService;
    private final LiveEvents live;

    DemoWorkspaceService(WorkspaceRepository workspaces, WorkspaceService workspaceService, LiveEvents live) {
        this.workspaces = workspaces;
        this.workspaceService = workspaceService;
        this.live = live;
    }

    @Override
    public UUID create(UUID ownerId, String name) {
        return workspaceService.insert(ownerId, name, true).id();
    }

    @Override
    public void addMember(UUID workspaceId, UUID userId) {
        workspaceService.addMember(workspaceId, userId);
    }

    @Override
    public void delete(UUID workspaceId) {
        List<UUID> members = workspaces.findMembers(workspaceId).stream().map(MemberRow::userId).toList();
        if (!workspaces.deleteDemo(workspaceId)) {
            throw new IllegalArgumentException("Not a demo workspace: " + workspaceId);
        }
        live.publishAfterCommit(workspaceId, members, FrameTypes.WORKSPACE_REMOVED, Map.of("workspaceId", workspaceId));
    }
}
