package com.teamchat.platform.identity;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

interface UserAccountRepository extends JpaRepository<UserAccount, UUID> {

    Optional<UserAccount> findByEmail(String normalizedEmail);

    boolean existsByEmail(String normalizedEmail);

    /** Returns how many were deleted. Accounts of real people never are. */
    @Modifying
    @Query("DELETE FROM UserAccount a WHERE a.demo = true AND a.id IN :ids")
    int deleteDemoAccounts(Collection<UUID> ids);
}
