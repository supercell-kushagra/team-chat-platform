package com.teamchat.platform.demo;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.demo.DemoRepository.DemoEvent;
import com.teamchat.platform.messaging.api.ScriptedMessages;
import com.teamchat.platform.realtime.api.LiveActivity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Does what the sample teammates have planned, when it is due (ARCHITECTURE §11, §19). Both instances run
 * it.
 *
 * <p>Each event has a transaction of its own, in which the message is stored and the event deleted. So it
 * happens exactly once: if the instance dies in between, neither has happened, and the other instance does
 * it.
 */
@Component
class DemoActivity {

    /** The page shows "is typing" for five seconds. Later than that, it would only be confusing. */
    private static final Duration TYPING_WORTH_SHOWING = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(DemoActivity.class);

    private final DemoRepository demos;
    private final ScriptedMessages messages;
    private final LiveActivity activity;
    private final TransactionTemplate transaction;
    private final Clock clock;

    DemoActivity(DemoRepository demos, ScriptedMessages messages, LiveActivity activity,
                 TransactionTemplate transaction, Clock clock) {
        this.demos = demos;
        this.messages = messages;
        this.activity = activity;
        this.transaction = transaction;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${chat.demo.activity-interval:PT1S}",
            initialDelayString = "${chat.demo.activity-interval:PT1S}")
    void run() {
        try {
            while (doNext()) {
                // until nothing is due
            }
        } catch (RuntimeException e) {
            // The database is unavailable. One line, no stack trace: this runs every second.
            log.warn("The demos' teammates are waiting for the database: {}", e.toString());
        }
    }

    /** Returns false if nothing was due. */
    private boolean doNext() {
        var claimed = new AtomicReference<DemoEvent>();
        try {
            transaction.executeWithoutResult(status -> demos.claimNextDue(clock.instant()).ifPresent(event -> {
                claimed.set(event);
                act(event);
                demos.deleteEvent(event.id());
            }));
        } catch (NotFoundException | ForbiddenException | ConflictException refused) {
            // The visitor removed this teammate, or archived the channel.
            log.debug("A teammate's action was refused: {}", refused.getMessage());
            drop(claimed.get());
            return true;
        } catch (RuntimeException e) {
            if (claimed.get() == null) {
                throw e;
            }
            log.warn("A teammate's action failed", e);
            drop(claimed.get());
            return true;
        }
        DemoEvent done = claimed.get();
        if (done == null) {
            return false;
        }
        activity.seen(done.workspaceId(), done.userId());
        return true;
    }

    private void act(DemoEvent event) {
        if (event.body() != null) {
            // With the event's ID as the client message ID, even doing it twice would store it once.
            messages.post(event.conversationId(), event.userId(), event.id(), event.body());
        } else if (event.dueAt().isAfter(clock.instant().minus(TYPING_WORTH_SHOWING))) {
            activity.typing(event.workspaceId(), event.conversationId(), event.userId());
        }
    }

    /**
     * What failed is not tried again: a line missing from a demo is no loss, but one that is tried for ever
     * would hold up every line after it. Its own transaction, because the failed one was rolled back.
     */
    private void drop(DemoEvent event) {
        demos.deleteEvent(event.id());
    }
}
