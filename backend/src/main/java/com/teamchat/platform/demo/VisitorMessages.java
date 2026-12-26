package com.teamchat.platform.demo;

import com.teamchat.platform.messaging.api.MessageSent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Hears of every message, and lets a teammate answer the ones from a demo. On another thread, so that not
 * even the visitor waits for it, and nothing that goes wrong here can turn a stored message into an error.
 */
@Component
class VisitorMessages {

    private static final Logger log = LoggerFactory.getLogger(VisitorMessages.class);

    private final DemoService demos;

    VisitorMessages(DemoService demos) {
        this.demos = demos;
    }

    @EventListener
    void on(MessageSent event) {
        if (!event.sender().demo()) {
            return; // a real chat: known from the session, without asking the database
        }
        Thread.startVirtualThread(() -> {
            try {
                demos.answer(event.sender().id(), event.conversationId());
            } catch (RuntimeException e) {
                log.warn("No answer planned for a demo's visitor", e);
            }
        });
    }
}
