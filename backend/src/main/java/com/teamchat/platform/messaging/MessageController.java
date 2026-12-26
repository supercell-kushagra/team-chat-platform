package com.teamchat.platform.messaging;

import java.util.List;
import java.util.UUID;

import com.teamchat.platform.attachment.api.MessageAttachments;
import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
import com.teamchat.platform.common.web.StorableText;
import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.messaging.api.MessageSent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/conversations/{conversationId}/messages")
class MessageController {

    /** Length is checked in UTF-16 units, which is never less than PostgreSQL's character count. */
    private static final int MAX_TEXT = 4000;

    record SendRequest(@NotNull UUID clientMessageId,
                       @NotNull @Size(max = MAX_TEXT) @StorableText String body,
                       @Size(max = MessageAttachments.MAX_PER_MESSAGE) List<@NotNull UUID> attachmentIds) {

        /** Optional: absent means none. */
        SendRequest {
            attachmentIds = attachmentIds == null ? List.of() : attachmentIds;
        }
    }

    record EditRequest(@NotNull @Size(max = MAX_TEXT) @StorableText String body) {
    }

    /** {@code lastChangeSeq}: the change number this page is up to date with; the client's catch-up cursor. */
    record PageResponse(List<MessageView> messages, boolean hasMore, long lastChangeSeq) {
    }

    /** {@code reset}: too far behind to catch up; reload the latest page instead (PRD 5.5). */
    record ChangesResponse(List<MessageView> messages, long lastChangeSeq, boolean reset) {
    }

    private final MessageService messages;
    private final RateLimiter rateLimiter;
    private final ApplicationEventPublisher events;

    MessageController(MessageService messages, RateLimiter rateLimiter, ApplicationEventPublisher events) {
        this.messages = messages;
        this.rateLimiter = rateLimiter;
        this.events = events;
    }

    /** 201 when stored now; 200 when this is a retry of a message already stored. Same body either way. */
    @PostMapping
    ResponseEntity<MessageView> send(@AuthenticationPrincipal AuthenticatedUser user,
                                         @PathVariable UUID conversationId,
                                         @Valid @RequestBody SendRequest request) {
        checkRate(user);
        var result = messages.send(conversationId, user.id(), request.clientMessageId(), request.body(),
                request.attachmentIds());
        if (result.created()) {
            events.publishEvent(new MessageSent(user, conversationId));
        }
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(result.message());
    }

    /** Demo accounts, which anyone gets without signing up, may write less (PRD 3.10). */
    private void checkRate(AuthenticatedUser user) {
        String subject = user.id().toString();
        if (user.demo()) {
            rateLimiter.check(RateLimit.DEMO_MESSAGE, subject);
            rateLimiter.check(RateLimit.DEMO_MESSAGES_A_DAY, subject);
        } else {
            rateLimiter.check(RateLimit.MESSAGE, subject);
        }
    }

    @GetMapping
    PageResponse history(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId,
                         @RequestParam(required = false) Long before,
                         @RequestParam(defaultValue = "50") int limit) {
        var page = messages.history(conversationId, user.id(), before, limit);
        return new PageResponse(page.messages(), page.hasMore(),
                page.lastChangeSeq());
    }

    /**
     * Catch-up (PRD 5.5): every message created, edited or deleted after change number {@code after},
     * in change order. A message changed several times appears once, in its latest state.
     */
    @GetMapping("/changes")
    ChangesResponse changes(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId,
                            @RequestParam @PositiveOrZero long after) {
        var changes = messages.changesAfter(conversationId, user.id(), after);
        return new ChangesResponse(changes.messages(),
                changes.lastChangeSeq(), changes.reset());
    }

    @PatchMapping("/{messageId}")
    MessageView edit(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId,
                         @PathVariable UUID messageId, @Valid @RequestBody EditRequest request) {
        checkRate(user);
        return messages.edit(conversationId, messageId, user.id(), request.body());
    }

    @DeleteMapping("/{messageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId,
                @PathVariable UUID messageId) {
        messages.delete(conversationId, messageId, user.id());
    }
}
