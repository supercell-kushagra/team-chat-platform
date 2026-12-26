package com.teamchat.platform.workspace;

import static com.teamchat.platform.TestApi.read;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.TestcontainersConfiguration;
import com.teamchat.platform.common.security.LinkTokens;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** Workspaces, invite links and member removal through the real API (PRD 3.2, 5.4). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class WorkspaceFlowIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    TestApi api;
    TestUser owner;

    @BeforeEach
    void setUp() throws Exception {
        api = new TestApi(mvc);
        owner = api.signUp("Asha");
    }

    private String createInvite(UUID workspaceId) throws Exception {
        return read(api.post(owner, "/api/workspaces/{id}/invites", null, workspaceId)
                .andExpect(status().isCreated()), "$.token");
    }

    private static String token(String token) {
        return """
                {"token": "%s"}
                """.formatted(token);
    }

    @Test
    void creatorBecomesOwnerAndGetsAGeneralChannel() throws Exception {
        api.post(owner, "/api/workspaces", """
                        {"name": "  Design Team  "}
                        """)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Design Team"))
                .andExpect(jsonPath("$.role").value("OWNER"));

        UUID workspaceId = TestApi.readId(api.get(owner, "/api/workspaces"), "$[0].id");
        api.get(owner, "/api/workspaces/{id}/conversations", workspaceId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].name").value("general"))
                .andExpect(jsonPath("$[0].defaultChannel").value(true))
                .andExpect(jsonPath("$[0].joined").value(true));
    }

    @Test
    void anInviteLinkLetsSomeoneJoinAndPutsThemInGeneral() throws Exception {
        UUID workspaceId = api.createWorkspace(owner, "Acme");
        String invite = createInvite(workspaceId);
        TestUser bob = api.signUp("Bob");

        api.post(bob, "/api/invites/preview", token(invite))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceName").value("Acme"))
                .andExpect(jsonPath("$.alreadyMember").value(false));

        api.post(bob, "/api/invites/accept", token(invite))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("MEMBER"));
        // A double click, or opening the link again, changes nothing.
        api.post(bob, "/api/invites/accept", token(invite))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("MEMBER"));

        api.get(owner, "/api/workspaces/{id}/members", workspaceId)
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[1].displayName").value("Bob"));

        UUID general = api.generalChannel(bob, workspaceId);
        api.get(bob, "/api/conversations/{id}/members", general)
                .andExpect(jsonPath("$", hasSize(2)));
    }

    @Test
    void anInviteLinkWorksForManyPeople() throws Exception {
        UUID workspaceId = api.createWorkspace(owner, "Acme");
        String invite = createInvite(workspaceId);
        for (int i = 0; i < 3; i++) {
            api.post(api.signUp("Joiner " + i), "/api/invites/accept", token(invite)).andExpect(status().isOk());
        }
        api.get(owner, "/api/workspaces/{id}/members", workspaceId).andExpect(jsonPath("$", hasSize(4)));
    }

    @Test
    void outsidersGetNotFoundAndMembersCantDoOwnerOnlyThings() throws Exception {
        UUID workspaceId = api.createWorkspace(owner, "Acme");
        TestUser bob = api.signUp("Bob");
        TestUser outsider = api.signUp("Eve");
        api.join(owner, workspaceId, bob);

        // Someone outside can't even learn that the workspace exists.
        api.get(outsider, "/api/workspaces/{id}", workspaceId).andExpect(status().isNotFound());
        api.get(outsider, "/api/workspaces/{id}/members", workspaceId).andExpect(status().isNotFound());
        api.post(outsider, "/api/workspaces/{id}/invites", null, workspaceId).andExpect(status().isNotFound());

        // A member knows it exists, but can't do what only the owner may.
        api.post(bob, "/api/workspaces/{id}/invites", null, workspaceId).andExpect(status().isForbidden());
        api.get(bob, "/api/workspaces/{id}/invites", workspaceId).andExpect(status().isForbidden());
        api.delete(bob, "/api/workspaces/{id}/members/{m}", workspaceId, owner.id()).andExpect(status().isForbidden());
    }

    @Test
    void revokedAndExpiredInvitesStopWorkingWithTheSameAnswerAsAnUnknownOne() throws Exception {
        UUID workspaceId = api.createWorkspace(owner, "Acme");
        TestUser bob = api.signUp("Bob");

        String revoked = createInvite(workspaceId);
        UUID revokedId = TestApi.readId(api.get(owner, "/api/workspaces/{id}/invites", workspaceId), "$[0].id");
        api.delete(owner, "/api/workspaces/{id}/invites/{inviteId}", workspaceId, revokedId).andExpect(status().isNoContent());
        api.delete(owner, "/api/workspaces/{id}/invites/{inviteId}", workspaceId, revokedId).andExpect(status().isNoContent());

        String expired = createInvite(workspaceId);
        jdbc.sql("UPDATE invite SET created_at = now() - interval '8 days', expires_at = now() - interval '1 day' WHERE token_hash = :h")
                .param("h", LinkTokens.hash(expired)).update();

        String unknownDetail = read(api.post(bob, "/api/invites/accept", token("no-such-token"))
                .andExpect(status().isNotFound()), "$.detail");
        for (String invite : new String[] {revoked, expired}) {
            api.post(bob, "/api/invites/preview", token(invite)).andExpect(status().isNotFound());
            api.post(bob, "/api/invites/accept", token(invite))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.detail").value(unknownDetail));
        }
        api.get(bob, "/api/workspaces/{id}", workspaceId).andExpect(status().isNotFound());
        api.get(owner, "/api/workspaces/{id}/invites", workspaceId).andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void onlyAHashOfTheInviteTokenIsStored() throws Exception {
        UUID workspaceId = api.createWorkspace(owner, "Acme");
        String invite = createInvite(workspaceId);

        String stored = jdbc.sql("SELECT token_hash FROM invite WHERE workspace_id = :ws")
                .param("ws", workspaceId).query(String.class).single();
        assertThat(stored).isNotEqualTo(invite).hasSize(64).isEqualTo(LinkTokens.hash(invite));
    }

    @Test
    void aRemovedMemberLosesAccessAtOnce() throws Exception {
        UUID workspaceId = api.createWorkspace(owner, "Acme");
        TestUser bob = api.signUp("Bob");
        api.join(owner, workspaceId, bob);
        UUID general = api.generalChannel(bob, workspaceId);
        api.send(bob, general, UUID.randomUUID(), "hello").andExpect(status().isCreated());

        api.delete(owner, "/api/workspaces/{id}/members/{m}", workspaceId, bob.id()).andExpect(status().isNoContent());

        api.get(bob, "/api/workspaces/{id}", workspaceId).andExpect(status().isNotFound());
        api.get(bob, "/api/workspaces/{id}/conversations", workspaceId).andExpect(status().isNotFound());
        api.get(bob, "/api/conversations/{id}/messages", general).andExpect(status().isNotFound());
        api.send(bob, general, UUID.randomUUID(), "still here?").andExpect(status().isNotFound());
        api.post(bob, "/api/conversations/{id}/join", null, general).andExpect(status().isNotFound());
        assertThat(jdbc.sql("SELECT count(*) FROM conversation_member WHERE user_id = :u")
                .param("u", bob.id()).query(Long.class).single()).isZero();
        // Their message stays for everyone else.
        api.get(owner, "/api/conversations/{id}/messages", general).andExpect(jsonPath("$.messages", hasSize(1)));
    }

    @Test
    void theOwnerCantBeRemovedAndUnknownMembersAreNotFound() throws Exception {
        UUID workspaceId = api.createWorkspace(owner, "Acme");
        api.delete(owner, "/api/workspaces/{id}/members/{m}", workspaceId, owner.id()).andExpect(status().isBadRequest());
        api.delete(owner, "/api/workspaces/{id}/members/{m}", workspaceId, UUID.randomUUID()).andExpect(status().isNotFound());
    }

    @Test
    void invalidWorkspaceNamesAreRejected() throws Exception {
        api.post(owner, "/api/workspaces", """
                {"name": "   "}
                """).andExpect(status().isBadRequest());
        api.post(owner, "/api/workspaces", """
                {"name": "%s"}
                """.formatted("x".repeat(81))).andExpect(status().isBadRequest());
        api.post(owner, "/api/workspaces", "{\"name\": \"a\\u0000b\"}").andExpect(status().isBadRequest());
    }

    @Test
    void onePersonCanOwnAtMostThreeWorkspacesEvenWhenCreatingThemAtOnce() throws Exception {
        TestApi client = new TestApi(mvc);
        TestApi.TestUser owner = client.signUp("Collector");
        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var attempts = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 8; i++) {
                attempts.add(threads.submit(() -> client.post(owner, "/api/workspaces", "{\"name\": \"Mine\"}")
                        .andReturn().getResponse().getStatus()));
            }
            var statuses = new java.util.ArrayList<Integer>();
            for (var attempt : attempts) {
                statuses.add(attempt.get());
            }
            assertThat(statuses).containsOnly(201, 409);
            assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(3);
        }
        // Joining other people's is not limited.
        TestApi.TestUser other = client.signUp("Other");
        client.join(other, client.createWorkspace(other, "Theirs"), owner);
    }
}
