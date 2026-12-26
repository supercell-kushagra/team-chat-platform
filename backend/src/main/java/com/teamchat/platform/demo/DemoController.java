package com.teamchat.platform.demo;

import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
import com.teamchat.platform.common.security.ClientAddress;
import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.demo.DemoService.DemoView;
import com.teamchat.platform.demo.DemoService.Entry;
import com.teamchat.platform.demo.DemoService.JoinLink;
import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.identity.api.DemoAccounts;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The public demo (PRD 3.10). Starting one and joining one need no account: each signs this browser in
 * with one of the demo's own. A browser that is signed in already is never signed in as someone else.
 */
@RestController
@RequestMapping("/api/demo")
class DemoController {

    record JoinRequest(@NotBlank @Size(max = 100) String token) {
    }

    private final DemoService demos;
    private final DemoAccounts accounts;
    private final RateLimiter rateLimiter;

    DemoController(DemoService demos, DemoAccounts accounts, RateLimiter rateLimiter) {
        this.demos = demos;
        this.accounts = accounts;
        this.rateLimiter = rateLimiter;
    }

    /** 201 with a new demo; 200 with the one this browser is in already. */
    @PostMapping
    ResponseEntity<DemoView> start(@AuthenticationPrincipal AuthenticatedUser user,
                                   HttpServletRequest request, HttpServletResponse response) {
        if (user != null) {
            if (!user.demo()) {
                throw new ConflictException("You are signed in. Sign out first to try the demo");
            }
            var current = demos.find(user.id());
            if (current.isPresent()) {
                return ResponseEntity.ok(current.get());
            }
        }
        rateLimiter.check(RateLimit.DEMO_START, address(request));
        return ResponseEntity.status(HttpStatus.CREATED).body(enter(demos.start(), request, response));
    }

    @GetMapping
    DemoView current(@AuthenticationPrincipal AuthenticatedUser user) {
        return demos.find(user.id()).orElseThrow(() -> new NotFoundException("You are not in a demo"));
    }

    /** The browser link is {@code /demo#<token>}: as with invites, no server ever sees the token in a URL. */
    @PostMapping("/link")
    @ResponseStatus(HttpStatus.CREATED)
    JoinLink createJoinLink(@AuthenticationPrincipal AuthenticatedUser user) {
        rateLimiter.check(RateLimit.CREATE_INVITE, user.id().toString());
        return demos.createJoinLink(user.id());
    }

    @PostMapping("/join")
    DemoView join(@AuthenticationPrincipal AuthenticatedUser user, @Valid @RequestBody JoinRequest join,
                  HttpServletRequest request, HttpServletResponse response) {
        if (user != null) {
            throw new ConflictException(
                    "You are signed in here already. Open this link in another browser, or in a private window");
        }
        rateLimiter.check(RateLimit.SIGN_IN_ADDRESS, address(request));
        return enter(demos.join(join.token()), request, response);
    }

    private DemoView enter(Entry entry, HttpServletRequest request, HttpServletResponse response) {
        accounts.signIn(entry.userId(), request, response);
        return entry.demo();
    }

    private static String address(HttpServletRequest request) {
        return ClientAddress.subject(ClientAddress.network(request.getRemoteAddr()));
    }
}
