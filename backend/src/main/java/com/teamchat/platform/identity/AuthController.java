package com.teamchat.platform.identity;

import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
import com.teamchat.platform.common.security.ClientAddress;
import com.teamchat.platform.common.web.StorableText;
import com.teamchat.platform.identity.api.AuthenticatedUser;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * JSON sign-up and sign-in for the single-page app. Sign-out is handled by Spring Security at
 * {@code POST /api/auth/logout}.
 */
@RestController
@RequestMapping("/api/auth")
class AuthController {

    private final UserAccountService accounts;
    private final AuthenticationManager authenticationManager;
    private final SignInSessions sessions;
    private final RateLimiter rateLimiter;

    AuthController(UserAccountService accounts,
                   AuthenticationManager authenticationManager,
                   SignInSessions sessions,
                   RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
        this.accounts = accounts;
        this.authenticationManager = authenticationManager;
        this.sessions = sessions;
    }

    record RegisterRequest(
            @NotBlank @Email @Size(max = 320) @StorableText String email,
            // The upper limit is in bytes, not characters: UserAccountService checks it.
            @NotBlank @Size(min = 8) String password,
            @NotBlank @Size(max = 100) @StorableText String displayName) {
    }

    record LoginRequest(@NotBlank @StorableText String email, @NotBlank String password) {
    }

    /** {@code demo}: the account of a demo, which can do less (PRD 3.10). */
    record UserResponse(String id, String email, String displayName, boolean demo) {
    }

    private static UserResponse response(AuthenticatedUser user) {
        return new UserResponse(user.id().toString(), user.email(), user.displayName(), user.demo());
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    UserResponse register(@Valid @RequestBody RegisterRequest request, HttpServletRequest httpRequest) {
        rateLimiter.check(RateLimit.SIGN_UP,
                ClientAddress.subject(ClientAddress.network(httpRequest.getRemoteAddr())));
        return response(accounts.register(request.email(), request.password(), request.displayName()));
    }

    @PostMapping("/login")
    UserResponse login(@Valid @RequestBody LoginRequest request,
                       HttpServletRequest httpRequest,
                       HttpServletResponse httpResponse) {
        // Before the password is checked: an attempt over the limit learns nothing, not even whether
        // the password was right, and costs no BCrypt work.
        String network = ClientAddress.network(httpRequest.getRemoteAddr());
        rateLimiter.check(RateLimit.SIGN_IN_ADDRESS, ClientAddress.subject(network));
        rateLimiter.check(RateLimit.SIGN_IN,
                ClientAddress.subject(UserAccountService.normalizeEmail(request.email()), network));
        // Throws AuthenticationException on bad credentials; mapped to 401 by IdentityExceptionHandler.
        authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(request.email(), request.password()));

        AuthenticatedUser user = accounts.findAuthenticatedUser(request.email());
        sessions.start(user, httpRequest, httpResponse);
        return response(user);
    }

    @GetMapping("/me")
    UserResponse me(@AuthenticationPrincipal AuthenticatedUser user) {
        return response(user);
    }

    /**
     * The SPA calls this once on start-up. Resolving the deferred token makes Spring Security set the
     * {@code XSRF-TOKEN} cookie, which the SPA echoes back in the {@code X-XSRF-TOKEN} header.
     */
    @GetMapping("/csrf")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void csrf(CsrfToken token) {
        token.getToken();
    }
}
