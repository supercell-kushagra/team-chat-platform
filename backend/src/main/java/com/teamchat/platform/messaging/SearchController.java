package com.teamchat.platform.messaging;

import java.util.UUID;

import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
import com.teamchat.platform.common.web.StorableText;
import com.teamchat.platform.identity.api.AuthenticatedUser;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SearchController {

    private final SearchService search;
    private final RateLimiter rateLimiter;

    SearchController(SearchService search, RateLimiter rateLimiter) {
        this.search = search;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping("/api/workspaces/{workspaceId}/search")
    SearchService.Results search(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable UUID workspaceId,
                                 @RequestParam @NotBlank @Size(max = 200) @StorableText String q,
                                 @RequestParam(required = false) String before) {
        rateLimiter.check(RateLimit.SEARCH, user.id().toString());
        return search.search(workspaceId, user.id(), q, SearchCursor.parse(before));
    }
}
