package com.teamchat.platform.conversation;

import java.util.List;
import java.util.UUID;

import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
import com.teamchat.platform.conversation.ConversationService.ConversationView;
import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.identity.api.UserSummary;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ConversationController {

    record CreateChannelRequest(@NotBlank @Size(max = 41) String name, boolean privateChannel) {
    }

    record UserRequest(@NotNull UUID userId) {
    }

    /** {@code seq}: the newest message shown. */
    record ReadRequest(@NotNull @PositiveOrZero Long seq) {
    }

    record ReadResponse(long lastReadSeq) {
    }

    private final ConversationService conversations;
    private final RateLimiter rateLimiter;

    ConversationController(ConversationService conversations, RateLimiter rateLimiter) {
        this.conversations = conversations;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping("/api/workspaces/{workspaceId}/conversations")
    List<ConversationView> sidebar(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId) {
        return conversations.sidebar(workspaceId, user.id());
    }

    @GetMapping("/api/workspaces/{workspaceId}/channels")
    List<ConversationView> browse(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId) {
        return conversations.browseChannels(workspaceId, user.id());
    }

    @PostMapping("/api/workspaces/{workspaceId}/channels")
    @ResponseStatus(HttpStatus.CREATED)
    ConversationView createChannel(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId,
                                   @Valid @RequestBody CreateChannelRequest request) {
        rateLimiter.check(RateLimit.CREATE_CHANNEL, user.id().toString());
        return conversations.createChannel(workspaceId, user.id(), request.name(), request.privateChannel());
    }

    @PostMapping("/api/workspaces/{workspaceId}/dms")
    ConversationView openDm(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId,
                            @Valid @RequestBody UserRequest request) {
        return conversations.openDm(workspaceId, user.id(), request.userId());
    }

    @GetMapping("/api/conversations/{conversationId}")
    ConversationView get(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId) {
        return conversations.get(conversationId, user.id());
    }

    @GetMapping("/api/conversations/{conversationId}/members")
    List<UserSummary> members(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId) {
        return conversations.members(conversationId, user.id());
    }

    @PostMapping("/api/conversations/{conversationId}/join")
    ConversationView join(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId) {
        return conversations.join(conversationId, user.id());
    }

    @PostMapping("/api/conversations/{conversationId}/leave")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void leave(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId) {
        conversations.leave(conversationId, user.id());
    }

    @PostMapping("/api/conversations/{conversationId}/members")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void addMember(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId,
                   @Valid @RequestBody UserRequest request) {
        conversations.addMember(conversationId, user.id(), request.userId());
    }

    @PostMapping("/api/conversations/{conversationId}/archive")
    ConversationView archive(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId) {
        return conversations.archive(conversationId, user.id());
    }

    @PostMapping("/api/conversations/{conversationId}/read")
    ReadResponse markRead(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId,
                          @Valid @RequestBody ReadRequest request) {
        return new ReadResponse(conversations.markRead(conversationId, user.id(), request.seq()));
    }
}
