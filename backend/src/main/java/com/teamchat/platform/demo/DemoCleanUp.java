package com.teamchat.platform.demo;

import java.time.Clock;
import java.util.UUID;

import com.teamchat.platform.identity.api.DemoAccounts;
import com.teamchat.platform.workspace.api.DemoWorkspaces;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Deletes demos whose 24 hours are over (ARCHITECTURE §11, §19). Both instances run it. */
@Component
class DemoCleanUp {

    private static final Logger log = LoggerFactory.getLogger(DemoCleanUp.class);

    private final DemoRepository demos;
    private final DemoWorkspaces workspaces;
    private final DemoAccounts accounts;
    private final TransactionTemplate transaction;
    private final Clock clock;

    DemoCleanUp(DemoRepository demos, DemoWorkspaces workspaces, DemoAccounts accounts,
                TransactionTemplate transaction, Clock clock) {
        this.demos = demos;
        this.workspaces = workspaces;
        this.accounts = accounts;
        this.transaction = transaction;
        this.clock = clock;
    }

    /** One transaction for each demo: one that can't be deleted doesn't keep the others. */
    @Scheduled(fixedDelayString = "${chat.demo.clean-up-interval:PT10M}",
            initialDelayString = "${chat.demo.clean-up-interval:PT10M}")
    void run() {
        int deleted = 0;
        for (UUID workspaceId : demos.findEnded(clock.instant())) {
            try {
                deleted += transaction.execute(status -> delete(workspaceId)) ? 1 : 0;
            } catch (RuntimeException e) {
                log.warn("A demo was not deleted; trying again at the next run", e);
            }
        }
        if (deleted > 0) {
            log.info("Deleted {} demos that had ended", deleted);
        }
    }

    /**
     * A demo that somebody is busy with is left for the next run. Its events go first: that waits for a
     * teammate's message being stored at this moment, before anything is locked that storing it needs.
     */
    private boolean delete(UUID workspaceId) {
        if (!demos.claim(workspaceId)) {
            return false;
        }
        demos.deleteEventsOf(workspaceId);
        var people = demos.people(workspaceId).values();
        workspaces.delete(workspaceId);
        accounts.delete(people);
        return true;
    }
}
