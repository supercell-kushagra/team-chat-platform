package com.teamchat.platform.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import com.teamchat.platform.LiveClient;
import com.teamchat.platform.LiveClient.Frame;
import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.TestcontainersConfiguration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Read positions and unread counts (PRD 3.7, acceptance criterion 10). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class UnreadIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mvc;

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

    private UUID send(TestUser sender, UUID conversation, String body) throws Exception {
        return TestApi.readId(api.send(sender, conversation, UUID.randomUUID(), body).andExpect(status().isCreated()), "$.id");
    }

    private int unread(TestUser user, UUID conversation) throws Exception {
        net.minidev.json.JSONArray counts = TestApi.read(api.get(user, "/api/workspaces/{w}/conversations", workspaceId)
                .andExpect(status().isOk()), "$[?(@.id == '" + conversation + "')].unreadCount");
        return (Integer) counts.getFirst();
    }

    private ResultActions markRead(TestUser user, UUID conversation, long seq) throws Exception {
        return api.post(user, "/api/conversations/{c}/read", "{\"seq\": " + seq + "}", conversation);
    }

    @Test
    void countsOthersMessagesPerConversationAndClearsWhenRead() throws Exception {
        UUID dm = TestApi.readId(api.post(asha, "/api/workspaces/{w}/dms",
                "{\"userId\": \"" + bob.id() + "\"}", workspaceId), "$.id");
        send(asha, general, "one");
        send(asha, general, "two");
        send(asha, dm, "psst");

        assertThat(unread(bob, general)).isEqualTo(2);
        assertThat(unread(bob, dm)).isEqualTo(1);
        assertThat(unread(asha, general)).as("your own messages are never unread").isZero();

        markRead(bob, general, 1).andExpect(status().isOk()).andExpect(jsonPath("$.lastReadSeq").value(1));
        assertThat(unread(bob, general)).isEqualTo(1);
        markRead(bob, general, 2).andExpect(status().isOk());
        assertThat(unread(bob, general)).isZero();
        assertThat(unread(bob, dm)).as("the other conversation is untouched").isEqualTo(1);
    }

    @Test
    void deletedMessagesAreNotUnread() throws Exception {
        UUID message = send(asha, general, "oops");
        send(asha, general, "kept");
        api.delete(asha, "/api/conversations/{c}/messages/{m}", general, message).andExpect(status().isNoContent());
        assertThat(unread(bob, general)).isEqualTo(1);
    }

    @Test
    void countingStopsAtTheCap() throws Exception {
        for (int i = 0; i < 103; i++) {
            send(asha, general, "m" + i);
        }
        assertThat(unread(bob, general)).isEqualTo(100);
    }

    @Test
    void theReadPositionNeverMovesBackNorPastTheLastMessage() throws Exception {
        send(asha, general, "one");
        send(asha, general, "two");
        markRead(bob, general, 2).andExpect(jsonPath("$.lastReadSeq").value(2));
        markRead(bob, general, 1).andExpect(status().isOk()).andExpect(jsonPath("$.lastReadSeq").value(2));

        markRead(bob, general, 1_000_000).andExpect(jsonPath("$.lastReadSeq").value(2));
        send(asha, general, "three");
        assertThat(unread(bob, general)).as("a message sent later is still unread").isEqualTo(1);
        markRead(bob, general, -1).andExpect(status().isBadRequest());
    }

    @Test
    void readingInOneTabTellsTheUsersOtherTabsOnlyOnce() throws Exception {
        send(asha, general, "one");
        try (LiveClient bobOtherTab = LiveClient.connect(port, bob, workspaceId);
             LiveClient ashaTab = LiveClient.connect(port, asha, workspaceId)) {
            markRead(bob, general, 1).andExpect(status().isOk());

            Frame frame = bobOtherTab.next();
            assertThat(frame.type()).isEqualTo("read.updated");
            assertThat((String) frame.read("$.data.conversationId")).isEqualTo(general.toString());
            assertThat((Integer) frame.read("$.data.lastReadSeq")).isEqualTo(1);

            markRead(bob, general, 1).andExpect(status().isOk()); // nothing moved, nothing to tell
            assertThat(bobOtherTab.poll(500)).isNull();
            assertThat(ashaTab.poll(1)).as("what Bob has read is not shown to others").isNull();
        }
    }

    @Test
    void onlyMembersCanMarkRead() throws Exception {
        UUID secret = api.createChannel(asha, workspaceId, "secret", true);
        UUID open = api.createChannel(asha, workspaceId, "open", false);
        markRead(bob, secret, 0).andExpect(status().isNotFound());
        markRead(bob, open, 0).andExpect(status().isForbidden());
        markRead(api.signUp("Stranger"), general, 0).andExpect(status().isNotFound());
    }
}
