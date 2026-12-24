package com.teamchat.platform.identity;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.teamchat.platform.identity.api.UserDirectory;
import com.teamchat.platform.identity.api.UserSummary;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class UserDirectoryService implements UserDirectory {

    private final UserAccountRepository accounts;

    UserDirectoryService(UserAccountRepository accounts) {
        this.accounts = accounts;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, UserSummary> findByIds(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return accounts.findAllById(ids).stream()
                .map(account -> new UserSummary(account.getId(), account.getDisplayName()))
                .collect(Collectors.toMap(UserSummary::id, Function.identity()));
    }
}
