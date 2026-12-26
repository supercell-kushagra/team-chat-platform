package com.teamchat.platform.demo;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.util.UUID;

import com.teamchat.platform.identity.api.AuthenticatedUser;
import com.teamchat.platform.messaging.api.MessageSent;

import org.junit.jupiter.api.Test;

class VisitorMessagesTest {

    private final DemoService demos = mock();
    private final VisitorMessages listener = new VisitorMessages(demos);
    private final UUID conversation = UUID.randomUUID();

    private static AuthenticatedUser user(boolean demo) {
        return new AuthenticatedUser(UUID.randomUUID(), "asha@example.com", "Asha", demo);
    }

    /** A chat that isn't a demo must not pay for it: no query, no lock, no thread. */
    @Test
    void realMessagesAreIgnoredWithoutAskingAnyone() {
        listener.on(new MessageSent(user(false), conversation));
        verify(demos, after(300).never()).answer(any(), any()); // asking would happen on another thread
    }

    @Test
    void aFailureNeverReachesTheSender() {
        AuthenticatedUser visitor = user(true);
        doThrow(new IllegalStateException("no database")).when(demos).answer(visitor.id(), conversation);
        listener.on(new MessageSent(visitor, conversation));
        verify(demos, timeout(5000)).answer(visitor.id(), conversation);
    }
}
