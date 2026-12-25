package com.teamchat.platform.attachment;

import java.net.URI;
import java.util.UUID;

import com.teamchat.platform.attachment.api.AttachmentView;
import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
import com.teamchat.platform.identity.api.AuthenticatedUser;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@RestController
class AttachmentController {

    private final AttachmentService attachments;
    private final RateLimiter rateLimiter;

    AttachmentController(AttachmentService attachments, RateLimiter rateLimiter) {
        this.attachments = attachments;
        this.rateLimiter = rateLimiter;
    }

    /** Uploads one file. It becomes visible to others when a message is sent with its ID. */
    @PostMapping("/api/conversations/{conversationId}/attachments")
    @ResponseStatus(HttpStatus.CREATED)
    AttachmentView upload(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID conversationId,
                          @RequestParam MultipartFile file) {
        rateLimiter.check(RateLimit.UPLOAD, user.id().toString());
        return attachments.upload(conversationId, user.id(), file);
    }

    /**
     * Redirects to a fresh five-minute link. So {@code <img src="/api/attachments/ID">} just works, and
     * membership is checked each time the file is opened. Spring Security's no-store header keeps the
     * browser from remembering the redirect.
     */
    @GetMapping("/api/attachments/{attachmentId}")
    ResponseEntity<Void> open(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID attachmentId) {
        URI siteOrigin = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUri();
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(attachments.link(attachmentId, user.id(), siteOrigin)).build();
    }

    /** Takes back an upload that was not sent with a message. */
    @DeleteMapping("/api/attachments/{attachmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void discard(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID attachmentId) {
        attachments.discard(attachmentId, user.id());
    }

    @ExceptionHandler(AttachmentService.UnsupportedFileException.class)
    ProblemDetail handleUnsupported(AttachmentService.UnsupportedFileException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNSUPPORTED_MEDIA_TYPE, ex.getMessage());
    }

    @ExceptionHandler(AttachmentService.FileTooLargeException.class)
    ProblemDetail handleTooLarge(AttachmentService.FileTooLargeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, ex.getMessage());
    }

    @ExceptionHandler(FileStore.UnavailableException.class)
    ProblemDetail handleStoreDown() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Files can't be uploaded right now. Try again in a moment");
    }
}
