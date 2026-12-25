package com.teamchat.platform.messaging;

import static org.assertj.core.api.Assertions.assertThat;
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

/** Search (PRD 3.9, acceptance criteria 7, 11 and 14). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SearchIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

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

    private UUID say(TestUser user, UUID conversation, String text) throws Exception {
        return TestApi.readId(api.send(user, conversation, UUID.randomUUID(), text).andExpect(status().isCreated()), "$.id");
    }

    private List<String> find(TestUser user, String words) throws Exception {
        return TestApi.read(api.get(user, "/api/workspaces/{w}/search?q={q}", workspaceId, words)
                .andExpect(status().isOk()), "$.messages[*].body");
    }

    @Test
    void findsWholeWordsInAnyCaseNewestFirst() throws Exception {
        say(owner, general, "Deploy on Friday");
        say(bob, general, "no deploy today");
        say(bob, general, "deployment is another word");

        assertThat(find(bob, "DEPLOY")).containsExactly("no deploy today", "Deploy on Friday");
        assertThat(find(bob, "deploy friday")).containsExactly("Deploy on Friday");
        assertThat(find(bob, "\"on friday\"")).containsExactly("Deploy on Friday");
        assertThat(find(bob, "deploy -friday")).containsExactly("no deploy today");
        assertThat(find(bob, "nothing")).isEmpty();
    }

    @Test
    void findsHindiAndMixedText() throws Exception {
        say(owner, general, "नमस्ते team, कल meeting है");
        say(owner, general, "कल छुट्टी है");

        assertThat(find(bob, "नमस्ते")).containsExactly("नमस्ते team, कल meeting है");
        assertThat(find(bob, "कल meeting")).containsExactly("नमस्ते team, कल meeting है");
        assertThat(find(bob, "कल")).hasSize(2);
        assertThat(find(bob, "छुट्टी")).containsExactly("कल छुट्टी है");
    }

    @Test
    void oddInputIsNotAnError() throws Exception {
        say(owner, general, "hello");
        for (String words : List.of("!!!", "\"", "' OR 1=1 --", "a & | ! b:*", "-", "\\")) {
            assertThat(find(owner, words)).as(words).isEmpty();
        }
        for (String url : List.of("search?q= ", "search", "search?q=" + "x".repeat(201), "search?q=a&before=x",
                "search?q=a&before=1", "search?q=a&before=999999999999999999_" + UUID.randomUUID(),
                "search?q=a&before=9999999999999999999999_" + UUID.randomUUID())) {
            api.get(owner, "/api/workspaces/" + workspaceId + "/" + url).andExpect(result ->
                    assertThat(result.getResponse().getStatus()).as(url).isEqualTo(400));
        }
        // PostgreSQL can't store this character, or search for it.
        api.get(owner, "/api/workspaces/{w}/search?q={q}", workspaceId, "a\0b").andExpect(status().isBadRequest());
    }

    @Test
    void onlyMessagesTheUserCanReadNowAreFound() throws Exception {
        TestUser carol = api.signUp("Carol");
        api.join(owner, workspaceId, carol);
        UUID secret = api.createChannel(owner, workspaceId, "secret", true);
        UUID open = api.createChannel(owner, workspaceId, "open", false);
        UUID dm = TestApi.readId(api.post(owner, "/api/workspaces/{w}/dms", "{\"userId\": \"" + carol.id() + "\"}", workspaceId), "$.id");
        UUID otherWorkspace = api.createWorkspace(owner, "Other");
        say(owner, general, "pineapple general");
        say(owner, secret, "pineapple secret");
        say(owner, open, "pineapple open");
        say(owner, dm, "pineapple dm");
        say(owner, api.generalChannel(owner, otherWorkspace), "pineapple elsewhere");

        assertThat(find(owner, "pineapple")).containsExactly("pineapple dm", "pineapple open", "pineapple secret", "pineapple general");
        assertThat(find(bob, "pineapple")).containsExactly("pineapple general");

        api.post(owner, "/api/conversations/{c}/members", "{\"userId\": \"" + bob.id() + "\"}", secret).andExpect(status().is2xxSuccessful());
        assertThat(find(bob, "pineapple")).containsExactly("pineapple secret", "pineapple general");
        api.post(bob, "/api/conversations/{c}/leave", null, secret).andExpect(status().is2xxSuccessful());
        assertThat(find(bob, "pineapple")).containsExactly("pineapple general");

        api.delete(owner, "/api/workspaces/{w}/members/{u}", workspaceId, bob.id()).andExpect(status().isNoContent());
        api.get(bob, "/api/workspaces/{w}/search?q=pineapple", workspaceId).andExpect(status().isNotFound());
    }

    @Test
    void editsDeletesAndArchivingAreReflected() throws Exception {
        UUID channel = api.createChannel(owner, workspaceId, "plans", false);
        UUID message = say(owner, channel, "budget draft");
        api.patch(owner, "/api/conversations/{c}/messages/{m}", "{\"body\": \"budget final\"}", channel, message)
                .andExpect(status().isOk());
        assertThat(find(owner, "draft")).isEmpty();
        assertThat(find(owner, "final")).containsExactly("budget final");

        UUID mistake = say(owner, channel, "final mistake");
        api.delete(owner, "/api/conversations/{c}/messages/{m}", channel, mistake).andExpect(status().isNoContent());
        assertThat(find(owner, "mistake")).isEmpty();

        api.post(owner, "/api/conversations/{c}/archive", null, channel).andExpect(status().is2xxSuccessful());
        assertThat(find(owner, "budget")).containsExactly("budget final");
    }

    @Test
    void pagesContinueExactlyWhereTheLastOneEnded() throws Exception {
        for (int i = 1; i <= 45; i++) {
            say(owner, general, "item " + i);
        }
        // All in one instant: the hardest case for "continue after the last one shown".
        jdbc.sql("UPDATE message SET created_at = '2026-01-01T10:00:00.123456Z' WHERE conversation_id = :c")
                .param("c", general).update();

        List<String> all = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String next = null;
        do {
            var page = next == null
                    ? api.get(bob, "/api/workspaces/{w}/search?q=item", workspaceId)
                    : api.get(bob, "/api/workspaces/{w}/search?q=item&before={b}", workspaceId, next);
            List<String> bodies = TestApi.read(page.andExpect(status().isOk()), "$.messages[*].body");
            sizes.add(bodies.size());
            all.addAll(bodies);
            next = TestApi.read(page, "$.next");
            say(owner, general, "item new " + sizes.size()); // must not shift the pages
        } while (next != null);

        assertThat(sizes).containsExactly(20, 20, 5);
        assertThat(all).containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, 45).mapToObj(i -> "item " + i).toList());
    }
}
