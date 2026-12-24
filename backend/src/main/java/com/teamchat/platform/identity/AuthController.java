package com.teamchat.platform.identity;

import com.teamchat.platform.common.ratelimit.RateLimit;
import com.teamchat.platform.common.ratelimit.RateLimiter;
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
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * JSON sign-up and sign-in for the single-page app. Sign-out is handled by Spring Security at
 * {@code POST /api/auth/logout}.
 */
@RestController
@RequestMapping("/api/auth")
class AuthController {

    private final UserAccountService accounts;
    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final RateLimiter rateLimiter;
    private final SecurityContextHolderStrategy contextHolder = SecurityContextHolder.getContextHolderStrategy();

    AuthController(UserAccountService accounts,
                   AuthenticationManager authenticationManager,
                   SecurityContextRepository securityContextRepository,
                   RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
        this.accounts = accounts;
        this.authenticationManager = authenticationManager;
        this.securityContextRepository = securityContextRepository;
    }

    record RegisterRequest(
            @NotBlank @Email @Size(max = 320) String email,
            // BCrypt only uses the first 72 bytes of a password, so longer passwords are rejected.
            @NotBlank @Size(min = 8, max = 72) String password,
            @NotBlank @Size(max = 100) String displayName) {
    }

    record LoginRequest(@NotBlank String email, @NotBlank String password) {
    }

    record UserResponse(String id, String email, String displayName) {
    }

    private static UserResponse response(AuthenticatedUser user) {
        return new UserResponse(user.id().toString(), user.email(), user.displayName());
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    UserResponse register(@Valid @RequestBody RegisterRequest request) {
        return response(accounts.register(request.email(), request.password(), request.displayName()));
    }

    @PostMapping("/login")
    UserResponse login(@Valid @RequestBody LoginRequest request,
                       HttpServletRequest httpRequest,
                       HttpServletResponse httpResponse) {
        // Before the password is checked: an attempt over the limit learns nothing, not even whether
        // the password was right, and costs no BCrypt work.
        rateLimiter.check(RateLimit.SIGN_IN, signInSubject(request.email(), httpRequest.getRemoteAddr()));
        // Throws AuthenticationException on bad credentials; mapped to 401 by IdentityExceptionHandler.
        authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(request.email(), request.password()));

        return response(signIn(accounts.findAuthenticatedUser(request.email()), httpRequest, httpResponse));
    }

    /** Email and address together (PRD 4), hashed so that no email addresses are stored in Redis. */
    private static String signInSubject(String email, String address) {
        String subject = UserAccountService.normalizeEmail(email) + "|" + address;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(subject.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java platform has SHA-256
        }
    }

    private AuthenticatedUser signIn(AuthenticatedUser user, HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        // Session fixation protection: never keep a session ID that existed before sign-in.
        if (httpRequest.getSession(false) != null) {
            httpRequest.changeSessionId();
        }

        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                user, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        SecurityContext context = contextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        contextHolder.setContext(context);
        securityContextRepository.saveContext(context, httpRequest, httpResponse);
        return user;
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
