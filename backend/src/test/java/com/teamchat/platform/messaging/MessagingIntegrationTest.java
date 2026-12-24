package com.teamchat.platform.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.LongStream;

import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.TestcontainersConfiguration;
import com.teamchat.platform.messaging.MessageService.SendResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** Sending, numbering, de-duplication, history, edit and delete (PRD 3.5, 5.1-5.3; ARCHITECTURE §5). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MessagingIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MessageService messages;

    TestApi api;
    TestUser owner;
    TestUser bob;
    UUID workspaceId;
    UUID general;

    @BeforeEach
    void setUp() throws Exception {
        api = new TestApi(mvc);
        owner = api.signUp("Asha");
        bob = api.signUp("Bob");
        workspaceId = api.createWorkspace(owner, "Acme");
        api.join(owner, workspaceId, bob);
        general = api.generalChannel(owner, workspaceId);
    }

    private List<Long> column(String column) {
        return jdbc.sql("SELECT " + column + " FROM message WHERE conversation_id = :c ORDER BY seq")
                .param("c", general).query(Long.class).list();
    }

    private long counter(String column) {
        return jdbc.sql("SELECT " + column + " FROM conversation WHERE id = :c")
                .param("c", general).query(Long.class).single();
    }

    private static List<Long> oneTo(int n) {
        return LongStream.rangeClosed(1, n).boxed().toList();
    }

    @Test
    void messagesAreNumberedInOrderAndReturnedOldestFirst() throws Exception {
        api.send(owner, general, UUID.randomUUID(), "one")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.seq").value(1))
                .andExpect(jsonPath("$.changeSeq").value(1));
        api.send(bob, general, UUID.randomUUID(), "two").andExpect(jsonPath("$.seq").value(2));
        api.send(owner, general, UUID.randomUUID(), "three").andExpect(jsonPath("$.seq").value(3));

        api.get(bob, "/api/conversations/{id}/messages", general)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages[*].body", contains("one", "two", "three")))
                .andExpect(jsonPath("$.hasMore").value(false));
    }

    @Test
    void aRetryWithTheSameClientIdStoresTheMessageOnce() throws Exception {
        UUID clientId = UUID.randomUUID();
        UUID first = TestApi.readId(api.send(bob, general, clientId, "hello").andExpect(status().isCreated()), "$.id");
        UUID again = TestApi.readId(api.send(bob, general, clientId, "hello")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.seq").value(1)), "$.id");

        assertThat(again).isEqualTo(first);
        assertThat(column("seq")).containsExactly(1L);
        // The retry used no number: the next message is 2.
        api.send(bob, general, UUID.randomUUID(), "next").andExpect(jsonPath("$.seq").value(2));
    }

    @Test
    void reusingAClientIdInAnotherConversationIsRefused() throws Exception {
        UUID random = api.createChannel(owner, workspaceId, "random", false);
        UUID clientId = UUID.randomUUID();
        api.send(owner, general, clientId, "hello").andExpect(status().isCreated());
        api.send(owner, random, clientId, "hello").andExpect(status().isConflict());
    }

    @Test
    void fiftyConcurrentSendsGetExactlyTheNumbersOneToFifty() throws Exception {
        int senders = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<SendResult>> tasks = new ArrayList<>();
        for (int i = 0; i < senders; i++) {
            UUID sender = i % 2 == 0 ? owner.id() : bob.id();
            String body = "message " + i;
            tasks.add(() -> {
                start.await();
                return messages.send(general, sender, UUID.randomUUID(), body, List.of());
            });
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(senders)) {
            List<Future<SendResult>> results = tasks.stream().map(pool::submit).toList();
            start.countDown();
            for (Future<SendResult> result : results) {
                assertThat(result.get().created()).isTrue();
            }
        }

        assertThat(column("seq")).isEqualTo(oneTo(senders));
        assertThat(column("change_seq")).isEqualTo(oneTo(senders));
        assertThat(counter("last_message_seq")).isEqualTo(senders);
        assertThat(counter("last_change_seq")).isEqualTo(senders);
    }

    @Test
    void theSameMessageSentManyTimesAtOnceIsStoredOnce() throws Exception {
        int copies = 10;
        UUID clientId = UUID.randomUUID();
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<SendResult>> tasks = new ArrayList<>();
        for (int i = 0; i < copies; i++) {
            tasks.add(() -> {
                start.await();
                return messages.send(general, bob.id(), clientId, "only once", List.of());
            });
        }
        List<SendResult> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(copies)) {
            List<Future<SendResult>> futures = tasks.stream().map(pool::submit).toList();
            start.countDown();
            for (Future<SendResult> future : futures) {
                results.add(future.get());
            }
        }

        assertThat(results).filteredOn(SendResult::created).hasSize(1);
        assertThat(results).extracting(r -> r.message().id()).containsOnly(results.getFirst().message().id());
        assertThat(column("seq")).containsExactly(1L);
        assertThat(counter("last_message_seq")).isEqualTo(1);
    }

    @Test
    void aSendThatFailsAfterTakingItsNumberLeavesNoGap() throws Exception {
        api.send(owner, general, UUID.randomUUID(), "one").andExpect(status().isCreated());

        // Too long for the column. The API would reject it first; calling the service directly makes
        // the INSERT itself fail, after the counters were already moved in this transaction.
        assertThatThrownBy(() -> messages.send(general, owner.id(), UUID.randomUUID(), "x".repeat(4001), List.of()))
                .isInstanceOf(RuntimeException.class);

        assertThat(counter("last_message_seq")).isEqualTo(1);
        api.send(owner, general, UUID.randomUUID(), "two").andExpect(jsonPath("$.seq").value(2));
        assertThat(column("seq")).containsExactly(1L, 2L);
    }

    @Test
    void historyPagesWalkBackwardsWithoutOverlap() throws Exception {
        for (int i = 1; i <= 7; i++) {
            api.send(owner, general, UUID.randomUUID(), "m" + i).andExpect(status().isCreated());
        }
        String url = "/api/conversations/{id}/messages?limit=3";
        api.get(bob, url, general)
                .andExpect(jsonPath("$.messages[*].seq", contains(5, 6, 7)))
                .andExpect(jsonPath("$.hasMore").value(true));
        api.get(bob, url + "&before=5", general)
                .andExpect(jsonPath("$.messages[*].seq", contains(2, 3, 4)))
                .andExpect(jsonPath("$.hasMore").value(true));
        api.get(bob, url + "&before=2", general)
                .andExpect(jsonPath("$.messages[*].seq", contains(1)))
                .andExpect(jsonPath("$.hasMore").value(false));
    }

    @Test
    void onlyTheSenderEditsAndAnEditKeepsThePlaceButGetsANewChangeNumber() throws Exception {
        UUID id = TestApi.readId(api.send(bob, general, UUID.randomUUID(), "helo"), "$.id");
        api.send(owner, general, UUID.randomUUID(), "later message").andExpect(status().isCreated());

        api.patch(owner, "/api/conversations/{c}/messages/{m}", """
                {"body": "hijacked"}
                """, general, id).andExpect(status().isForbidden());
        api.patch(bob, "/api/conversations/{c}/messages/{m}", """
                        {"body": "hello"}
                        """, general, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body").value("hello"))
                .andExpect(jsonPath("$.seq").value(1))
                .andExpect(jsonPath("$.changeSeq").value(3))
                .andExpect(jsonPath("$.editedAt").isNotEmpty());

        assertThat(counter("last_message_seq")).isEqualTo(2);
        assertThat(counter("last_change_seq")).isEqualTo(3);
    }

    @Test
    void aDeletedMessageLosesItsTextButKeepsItsPlace() throws Exception {
        UUID id = TestApi.readId(api.send(bob, general, UUID.randomUUID(), "oops, wrong channel"), "$.id");

        api.delete(owner, "/api/conversations/{c}/messages/{m}", general, id).andExpect(status().isForbidden());
        api.delete(bob, "/api/conversations/{c}/messages/{m}", general, id).andExpect(status().isNoContent());
        api.delete(bob, "/api/conversations/{c}/messages/{m}", general, id).andExpect(status().isNoContent());

        api.get(owner, "/api/conversations/{id}/messages", general)
                .andExpect(jsonPath("$.messages", hasSize(1)))
                .andExpect(jsonPath("$.messages[0].deleted").value(true))
                .andExpect(jsonPath("$.messages[0].body").doesNotExist());
        assertThat(jdbc.sql("SELECT body FROM message WHERE id = :id").param("id", id)
                .query(String.class).optional()).isEmpty();
        // Deleting twice used one change number, not two.
        assertThat(counter("last_change_seq")).isEqualTo(2);

        api.patch(bob, "/api/conversations/{c}/messages/{m}", """
                {"body": "back"}
                """, general, id).andExpect(status().isConflict());
    }

    @Test
    void invalidMessagesAreRejected() throws Exception {
        api.send(owner, general, UUID.randomUUID(), "   ").andExpect(status().isBadRequest());
        api.send(owner, general, UUID.randomUUID(), "x".repeat(4001)).andExpect(status().isBadRequest());
        api.post(owner, "/api/conversations/{id}/messages", """
                {"body": "no client id"}
                """, general).andExpect(status().isBadRequest());
        api.send(owner, general, UUID.randomUUID(), "x".repeat(4000)).andExpect(status().isCreated());
    }

    @Test
    void aSendersOwnMessagesAreNeverUnread() throws Exception {
        api.send(bob, general, UUID.randomUUID(), "one").andExpect(status().isCreated());
        api.send(bob, general, UUID.randomUUID(), "two").andExpect(status().isCreated());

        api.get(bob, "/api/workspaces/{id}/conversations", workspaceId)
                .andExpect(jsonPath("$[0].lastMessageSeq").value(2))
                .andExpect(jsonPath("$[0].lastReadSeq").value(2));
        api.get(owner, "/api/workspaces/{id}/conversations", workspaceId)
                .andExpect(jsonPath("$[0].lastReadSeq").value(0));
    }
}
