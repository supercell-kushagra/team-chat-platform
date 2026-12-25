package com.teamchat.platform.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketSession;

/** One user's tabs opening and closing at the same moment, as every page reload does. */
class ConnectionRegistryTest {

    /** Forgetting the new tab needs an exact collision. In this many rounds it happens many times. */
    private static final int ROUNDS = 200_000;

    private final ConnectionRegistry registry = new ConnectionRegistry(new SimpleMeterRegistry());
    private final UUID user = UUID.randomUUID();
    private final UUID workspace = UUID.randomUUID();

    /** A tab that only counts the frames sent to it. */
    private Connection tab(String id, AtomicInteger received) throws Exception {
        WebSocketSession session = mock(WebSocketSession.class, withSettings().stubOnly());
        when(session.getId()).thenReturn(id);
        doAnswer(call -> received.incrementAndGet()).when(session).sendMessage(any());
        return new Connection(session, user, workspace, "sign-in", 0);
    }

    @Test
    void aTabOpenedWhileTheUsersLastOneClosesStillGetsEvents() throws Exception {
        AtomicInteger received = new AtomicInteger();
        Connection oldTab = tab("old", new AtomicInteger());
        Connection newTab = tab("new", received);
        AtomicInteger started = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();

        // Both threads spin, not sleep, so that closing and opening really coincide.
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            for (int round = 1; round <= ROUNDS; round++) {
                while (started.get() < round) {
                    Thread.onSpinWait();
                }
                registry.remove("old");
                closed.set(round);
            }
        });
        for (int round = 1; round <= ROUNDS; round++) {
            registry.add(oldTab);
            started.set(round);
            registry.add(newTab);
            while (closed.get() < round) {
                Thread.onSpinWait();
            }
            registry.deliver(workspace, List.of(user), "{}");
            registry.remove("new");
        }
        closer.join();

        assertThat(received.get()).as("rounds in which the open tab got the event").isEqualTo(ROUNDS);
        registry.deliver(workspace, List.of(user), "{}");
        assertThat(received.get()).as("nothing is sent to closed tabs").isEqualTo(ROUNDS);
    }
}
