package com.teamchat.platform.identity;

import java.time.Clock;
import java.util.Collection;
import java.util.UUID;

import com.teamchat.platform.identity.api.DemoAccounts;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Both ways in, signing in and deleting, check that it really is a demo account they are used on. */
@Service
class DemoAccountService implements DemoAccounts {

    private final UserAccountRepository accounts;
    private final SignInSessions sessions;
    private final Clock clock;

    DemoAccountService(UserAccountRepository accounts, SignInSessions sessions, Clock clock) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.clock = clock;
    }

    @Override
    @Transactional
    public UUID create(String displayName) {
        // Flushed at once: the other modules refer to this row with plain SQL, which JPA knows nothing of.
        return accounts.saveAndFlush(UserAccount.createDemo(displayName, clock.instant())).getId();
    }

    @Override
    @Transactional(readOnly = true)
    public void signIn(UUID userId, HttpServletRequest request, HttpServletResponse response) {
        UserAccount account = accounts.findById(userId)
                .filter(UserAccount::isDemo)
                .orElseThrow(() -> new IllegalArgumentException("Not a demo account: " + userId));
        sessions.start(account.toAuthenticatedUser(), request, response);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void delete(Collection<UUID> userIds) {
        if (accounts.deleteDemoAccounts(userIds) != userIds.size()) {
            throw new IllegalArgumentException("Not all of these are demo accounts: " + userIds);
        }
        sessions.endAllOf(userIds);
    }
}
