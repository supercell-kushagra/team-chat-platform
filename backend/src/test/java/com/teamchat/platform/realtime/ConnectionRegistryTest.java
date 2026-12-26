package com.teamchat.platform.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

/** Tabs opening and closing at the same moment, as every page reload does, and tabs that take nothing. */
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
            registry.deliver(workspace, List.of(user), "{}", () -> { });
            registry.remove("new");
        }
        closer.join();

        await("the open tab got the event in every round").untilAtomic(received, equalTo(ROUNDS));
        registry.deliver(workspace, List.of(user), "{}", () -> { });
        Thread.sleep(100);
        assertThat(received.get()).as("nothing is sent to closed tabs").isEqualTo(ROUNDS);
    }

    /** A real connection behaves like this once the buffers on the way to a client that doesn't read are full. */
    @Test
    void aTabThatTakesNothingHoldsUpNobody() throws Exception {
        CountDownLatch end = new CountDownLatch(1);
        WebSocketSession blocked = mock(WebSocketSession.class);
        when(blocked.getId()).thenReturn("blocked");
        doAnswer(call -> end.await(20, TimeUnit.SECONDS)).when(blocked).sendMessage(any());
        doAnswer(call -> end.await(20, TimeUnit.SECONDS)).when(blocked).close(any());
        UUID other = UUID.randomUUID();
        Connection blockedTab = new Connection(blocked, other, workspace, "sign-in", 0);
        AtomicInteger received = new AtomicInteger();
        registry.add(blockedTab);
        registry.add(tab("open", received));
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                registry.deliver(workspace, List.of(other, user), "{}", () -> { });
                registry.resyncAll();
                registry.all().forEach(registry::ping);
                registry.close(blockedTab, CloseStatus.NORMAL);
            }, "the caller had to wait");
            await().atMost(Duration.ofSeconds(2)).untilAtomic(received, equalTo(3));
        } finally {
            end.countDown();
        }
    }

    @Test
    void shuttingDownTellsAllTabsAtOnceAndWaitsUntilTheyAreTold() throws Exception {
        // Each close ends only when the others have begun too. One after another, the first would wait alone.
        CyclicBarrier together = new CyclicBarrier(3);
        AtomicInteger told = new AtomicInteger();
        for (String id : List.of("a", "b", "c")) {
            WebSocketSession session = mock(WebSocketSession.class);
            when(session.getId()).thenReturn(id);
            doAnswer(call -> {
                together.await(5, TimeUnit.SECONDS);
                return told.incrementAndGet();
            }).when(session).close(CloseStatus.SERVICE_RESTARTED);
            registry.add(new Connection(session, user, workspace, "sign-in", 0));
        }
        registry.stop();
        assertThat(told.get()).isEqualTo(3);
        assertThat(registry.size()).isZero();
    }
}
