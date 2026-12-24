package com.teamchat.platform.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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

/** Channels and DMs through the real API (PRD 3.3, 3.4, 5.4). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ConversationIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    TestApi api;
    TestUser owner;
    TestUser bob;
    TestUser carol;
    UUID workspaceId;

    @BeforeEach
    void setUp() throws Exception {
        api = new TestApi(mvc);
        owner = api.signUp("Asha");
        bob = api.signUp("Bob");
        carol = api.signUp("Carol");
        workspaceId = api.createWorkspace(owner, "Acme");
        api.join(owner, workspaceId, bob);
        api.join(owner, workspaceId, carol);
    }

    @Test
    void onlyTheOwnerCreatesChannelsAndNamesAreNormalisedAndUnique() throws Exception {
        api.post(owner, "/api/workspaces/{id}/channels", """
                        {"name": " #Design ", "privateChannel": false}
                        """, workspaceId)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("design"))
                .andExpect(jsonPath("$.joined").value(true));

        api.post(owner, "/api/workspaces/{id}/channels", """
                {"name": "design", "privateChannel": true}
                """, workspaceId).andExpect(status().isConflict());
        api.post(owner, "/api/workspaces/{id}/channels", """
                {"name": "no spaces allowed", "privateChannel": false}
                """, workspaceId).andExpect(status().isBadRequest());
        api.post(bob, "/api/workspaces/{id}/channels", """
                {"name": "bobs-channel", "privateChannel": false}
                """, workspaceId).andExpect(status().isForbidden());
    }

    @Test
    void aPrivateChannelIsInvisibleToEveryoneOutsideIt() throws Exception {
        UUID secret = api.createChannel(owner, workspaceId, "secret", true);

        api.get(bob, "/api/workspaces/{id}/channels", workspaceId)
                .andExpect(jsonPath("$[*].name", not(hasItem("secret"))));
        api.get(bob, "/api/conversations/{id}", secret).andExpect(status().isNotFound());
        api.get(bob, "/api/conversations/{id}/messages", secret).andExpect(status().isNotFound());
        api.post(bob, "/api/conversations/{id}/join", null, secret).andExpect(status().isNotFound());
        api.send(bob, secret, UUID.randomUUID(), "let me in").andExpect(status().isNotFound());

        // Someone inside can bring others in (PRD 3.3).
        api.post(owner, "/api/conversations/{id}/members", """
                {"userId": "%s"}
                """.formatted(bob.id()), secret).andExpect(status().isNoContent());
        api.post(bob, "/api/conversations/{id}/members", """
                {"userId": "%s"}
                """.formatted(carol.id()), secret).andExpect(status().isNoContent());
        api.get(carol, "/api/workspaces/{id}/channels", workspaceId)
                .andExpect(jsonPath("$[*].name", hasItem("secret")));
        api.send(carol, secret, UUID.randomUUID(), "thanks").andExpect(status().isCreated());
    }

    @Test
    void peopleOutsideTheWorkspaceCantBeAddedToChannels() throws Exception {
        UUID secret = api.createChannel(owner, workspaceId, "secret", true);
        TestUser outsider = api.signUp("Eve");
        api.post(owner, "/api/conversations/{id}/members", """
                {"userId": "%s"}
                """.formatted(outsider.id()), secret).andExpect(status().isNotFound());
    }

    @Test
    void publicChannelsAreJoinedBeforeReadingAndGeneralCantBeLeft() throws Exception {
        UUID random = api.createChannel(owner, workspaceId, "random", false);

        // Bob can see the channel exists, so the answer is "join first", not "not found".
        api.get(bob, "/api/conversations/{id}/messages", random).andExpect(status().isForbidden());
        api.send(bob, random, UUID.randomUUID(), "hi").andExpect(status().isForbidden());

        api.post(bob, "/api/conversations/{id}/join", null, random)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.joined").value(true));
        api.post(bob, "/api/conversations/{id}/join", null, random).andExpect(status().isOk());
        api.send(bob, random, UUID.randomUUID(), "hi").andExpect(status().isCreated());

        api.post(bob, "/api/conversations/{id}/leave", null, random).andExpect(status().isNoContent());
        api.get(bob, "/api/conversations/{id}/messages", random).andExpect(status().isForbidden());

        UUID general = api.generalChannel(bob, workspaceId);
        api.post(bob, "/api/conversations/{id}/leave", null, general).andExpect(status().isBadRequest());
    }

    @Test
    void anArchivedChannelIsReadOnlyButStillReadable() throws Exception {
        UUID random = api.createChannel(owner, workspaceId, "random", false);
        api.send(owner, random, UUID.randomUUID(), "before archiving").andExpect(status().isCreated());

        api.post(bob, "/api/conversations/{id}/archive", null, random).andExpect(status().isForbidden());
        api.post(owner, "/api/conversations/{id}/archive", null, random)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.archived").value(true));

        api.send(owner, random, UUID.randomUUID(), "after archiving").andExpect(status().isConflict());
        api.get(owner, "/api/conversations/{id}/messages", random)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages", hasSize(1)));

        UUID general = api.generalChannel(owner, workspaceId);
        api.post(owner, "/api/conversations/{id}/archive", null, general).andExpect(status().isBadRequest());
    }

    @Test
    void aDirectMessageIsPrivateToItsTwoPeople() throws Exception {
        UUID dm = TestApi.readId(api.post(bob, "/api/workspaces/{id}/dms", """
                        {"userId": "%s"}
                        """.formatted(carol.id()), workspaceId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("DM"))
                .andExpect(jsonPath("$.otherUser.displayName").value("Carol")), "$.id");

        api.send(bob, dm, UUID.randomUUID(), "psst").andExpect(status().isCreated());
        api.get(carol, "/api/conversations/{id}/messages", dm).andExpect(jsonPath("$.messages", hasSize(1)));
        api.get(owner, "/api/conversations/{id}/messages", dm).andExpect(status().isNotFound());
        api.post(owner, "/api/conversations/{id}/join", null, dm).andExpect(status().isNotFound());

        api.post(bob, "/api/workspaces/{id}/dms", """
                {"userId": "%s"}
                """.formatted(bob.id()), workspaceId).andExpect(status().isBadRequest());
        api.post(bob, "/api/workspaces/{id}/dms", """
                {"userId": "%s"}
                """.formatted(api.signUp("Eve").id()), workspaceId).andExpect(status().isNotFound());
    }

    @Test
    void openingTheSameDmManyTimesAtOnceCreatesOneConversation() throws Exception {
        int attempts = 12;
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<UUID>> tasks = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            // Both directions: Bob opening it with Carol and Carol opening it with Bob are the same DM.
            TestUser from = i % 2 == 0 ? bob : carol;
            TestUser to = i % 2 == 0 ? carol : bob;
            tasks.add(() -> {
                start.await();
                return TestApi.readId(api.post(from, "/api/workspaces/{id}/dms", """
                        {"userId": "%s"}
                        """.formatted(to.id()), workspaceId).andExpect(status().isOk()), "$.id");
            });
        }
        Set<UUID> ids = new HashSet<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(attempts)) {
            List<Future<UUID>> results = tasks.stream().map(pool::submit).toList();
            start.countDown();
            for (Future<UUID> result : results) {
                ids.add(result.get());
            }
        }

        assertThat(ids).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM conversation WHERE workspace_id = :ws AND kind = 'DM'")
                .param("ws", workspaceId).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void theDmPairIsOrderedTheWayPostgresOrdersUuids() {
        // Java's UUID.compareTo compares signed longs, so it puts 8000... before 0000...1.
        UUID high = UUID.fromString("80000000-0000-0000-0000-000000000000");
        UUID low = UUID.fromString("00000000-0000-0000-0000-000000000001");
        assertThat(high.compareTo(low)).isNegative();

        assertThat(ConversationService.lower(high, low)).isEqualTo(low);
        assertThat(ConversationService.lower(low, high)).isEqualTo(low);
        assertThat(jdbc.sql("SELECT CAST(:low AS uuid) < CAST(:high AS uuid)")
                .param("low", low.toString()).param("high", high.toString())
                .query(Boolean.class).single()).isTrue();

        for (int i = 0; i < 200; i++) {
            UUID a = UUID.randomUUID();
            UUID b = UUID.randomUUID();
            UUID lower = ConversationService.lower(a, b);
            UUID other = lower.equals(a) ? b : a;
            assertThat(jdbc.sql("SELECT CAST(:l AS uuid) <= CAST(:o AS uuid)")
                    .param("l", lower.toString()).param("o", other.toString())
                    .query(Boolean.class).single()).isTrue();
        }
    }
}
