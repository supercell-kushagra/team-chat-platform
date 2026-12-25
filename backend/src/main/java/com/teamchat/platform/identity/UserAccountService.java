package com.teamchat.platform.identity;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;

import com.teamchat.platform.common.web.BadRequestException;
import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.identity.api.AuthenticatedUser;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creates accounts and supplies credentials to Spring Security.
 *
 * <p>Emails are normalized (trimmed, lower-cased) before every lookup and insert, and the
 * database enforces uniqueness. The {@code existsByEmail} pre-check only gives a friendly error;
 * the unique index is what actually prevents two concurrent sign-ups with the same email.
 */
@Service
class UserAccountService implements UserDetailsService {

    /** BCrypt uses no more of a password than this, and Spring refuses to hash a longer one. */
    static final int MAX_PASSWORD_BYTES = 72;

    private final UserAccountRepository accounts;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;

    UserAccountService(UserAccountRepository accounts, PasswordEncoder passwordEncoder, Clock clock) {
        this.accounts = accounts;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
    }

    static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    @Transactional
    AuthenticatedUser register(String email, String rawPassword, String displayName) {
        if (rawPassword.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new BadRequestException("This password is too long. It can have " + MAX_PASSWORD_BYTES
                    + " English letters or digits; letters of other scripts count as two to four");
        }
        String normalized = normalizeEmail(email);
        if (accounts.existsByEmail(normalized)) {
            throw new ConflictException("An account with this email already exists");
        }
        UserAccount account = UserAccount.create(
                normalized, passwordEncoder.encode(rawPassword), displayName.trim(), clock.instant());
        try {
            accounts.saveAndFlush(account);
        } catch (DataIntegrityViolationException raceLost) {
            // Another request registered the same email between our check and our insert.
            throw new ConflictException("An account with this email already exists");
        }
        return account.toAuthenticatedUser();
    }

    @Transactional(readOnly = true)
    AuthenticatedUser findAuthenticatedUser(String email) {
        return accounts.findByEmail(normalizeEmail(email))
                .map(UserAccount::toAuthenticatedUser)
                .orElseThrow(() -> new UsernameNotFoundException("Unknown account"));
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String email) {
        UserAccount account = accounts.findByEmail(normalizeEmail(email))
                .orElseThrow(() -> new UsernameNotFoundException("Unknown account"));
        return User.withUsername(account.getEmail())
                .password(account.getPasswordHash())
                .roles("USER")
                .build();
    }
}
