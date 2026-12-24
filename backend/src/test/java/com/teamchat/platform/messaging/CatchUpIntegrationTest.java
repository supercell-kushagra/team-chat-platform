package com.teamchat.platform.messaging;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.TestcontainersConfiguration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Catch-up by change number (PRD 5.5, ARCHITECTURE §6) and the cursor on history pages. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CatchUpIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    TestApi api;
    TestUser asha;
    TestUser bob;
    UUID workspaceId;
    UUID general;

    @BeforeEach
    void setUp() throws Exception {
        api = new TestApi(mvc);
        asha = api.signUp("Asha");
        bob = api.signUp("Bob");
        workspaceId = api.createWorkspace(asha, "Acme");
        api.join(asha, workspaceId, bob);
        general = api.generalChannel(asha, workspaceId);
    }

    private UUID send(TestUser sender, String body) throws Exception {
        return TestApi.readId(api.send(sender, general, UUID.randomUUID(), body).andExpect(status().isCreated()), "$.id");
    }

    private ResultActions changes(TestUser user, UUID conversation, long after) throws Exception {
        return api.get(user, "/api/conversations/{c}/messages/changes?after={a}", conversation, after);
    }

    @Test
    void historyCarriesTheCursorItIsUpToDateWith() throws Exception {
        UUID first = send(asha, "one");
        send(asha, "two");
        api.patch(asha, "/api/conversations/{c}/messages/{m}", """
                {"body": "one, edited"}
                """, general, first).andExpect(status().isOk());

        api.get(bob, "/api/conversations/{c}/messages", general)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastChangeSeq").value(3))
                .andExpect(jsonPath("$.messages[*].changeSeq", contains(3, 2)));
    }

    /** Acceptance criterion 4: a client away while 20 messages are sent gets exactly those 20, in order. */
    @Test
    void aClientAwayFor20MessagesGetsExactlyThose20InOrder() throws Exception {
        send(asha, "before 1");
        send(bob, "before 2");
        long cursor = TestApi.<Integer>read(api.get(bob, "/api/conversations/{c}/messages", general), "$.lastChangeSeq");

        List<String> sentWhileAway = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            String body = "while away " + i;
            send(i % 2 == 0 ? asha : bob, body);
            sentWhileAway.add(body);
        }

        changes(bob, general, cursor)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reset").value(false))
                .andExpect(jsonPath("$.lastChangeSeq").value(22))
                .andExpect(jsonPath("$.messages", hasSize(20)))
                .andExpect(jsonPath("$.messages[*].body", contains(sentWhileAway.toArray())))
                .andExpect(jsonPath("$.messages[*].seq", contains(IntStream.rangeClosed(3, 22).boxed().toArray())));
    }

    @Test
    void editsAndDeletesComeBackInChangeOrderWithTheirLatestState() throws Exception {
        UUID a = send(asha, "a");          // change 1
        UUID b = send(asha, "b");          // change 2
        send(asha, "c");                   // change 3
        api.patch(asha, "/api/conversations/{c}/messages/{m}", """
                {"body": "a2"}
                """, general, a).andExpect(status().isOk());          // change 4
        api.delete(asha, "/api/conversations/{c}/messages/{m}", general, b)
                .andExpect(status().isNoContent());                    // change 5
        api.patch(asha, "/api/conversations/{c}/messages/{m}", """
                {"body": "a3"}
                """, general, a).andExpect(status().isOk());          // change 6

        // After change 2: c (3), b deleted (5), a in its latest state (6). Change 4 was superseded
        // by 6, so there are three rows for four changes; the cursor still moves to 6.
        changes(bob, general, 2)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastChangeSeq").value(6))
                .andExpect(jsonPath("$.messages[*].changeSeq", contains(3, 5, 6)))
                .andExpect(jsonPath("$.messages[*].body", contains("c", null, "a3")))
                .andExpect(jsonPath("$.messages[*].deleted", contains(false, true, false)));
    }

    @Test
    void aClientThatIsUpToDateGetsNothing() throws Exception {
        send(asha, "only");
        changes(bob, general, 1)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages", empty()))
                .andExpect(jsonPath("$.lastChangeSeq").value(1))
                .andExpect(jsonPath("$.reset").value(false));
    }

    @Test
    void moreThan500ChangesBehindMeansReloadInstead() throws Exception {
        // Move the counters directly: 501 real sends would only slow the test down.
        jdbc.sql("UPDATE conversation SET last_message_seq = 501, last_change_seq = 501 WHERE id = :c")
                .param("c", general).update();

        changes(bob, general, 0)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reset").value(true))
                .andExpect(jsonPath("$.messages", empty()))
                .andExpect(jsonPath("$.lastChangeSeq").value(501));
        changes(bob, general, 1)
                .andExpect(jsonPath("$.reset").value(false));
    }

    @Test
    void aCursorAheadOfTheServerMeansReload() throws Exception {
        send(asha, "one");
        changes(bob, general, 7)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reset").value(true))
                .andExpect(jsonPath("$.lastChangeSeq").value(1));
    }

    @Test
    void aNegativeCursorIsABadRequest() throws Exception {
        changes(bob, general, -1).andExpect(status().isBadRequest());
    }

    @Test
    void catchUpChecksMembershipLikeEveryOtherRead() throws Exception {
        UUID secret = api.createChannel(asha, workspaceId, "secret", true);
        UUID open = api.createChannel(asha, workspaceId, "open", false);
        TestUser stranger = api.signUp("Stranger");

        changes(bob, secret, 0).andExpect(status().isNotFound());
        changes(bob, open, 0).andExpect(status().isForbidden());
        changes(stranger, general, 0).andExpect(status().isNotFound());

        api.delete(asha, "/api/workspaces/{w}/members/{u}", workspaceId, bob.id()).andExpect(status().isNoContent());
        changes(bob, general, 0).andExpect(status().isNotFound());
    }
}
