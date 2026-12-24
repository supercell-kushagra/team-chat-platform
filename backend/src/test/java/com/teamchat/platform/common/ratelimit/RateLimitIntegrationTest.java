package com.teamchat.platform.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.teamchat.platform.AppInstance;
import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The limits of PRD 4 hold across both instances together (acceptance criterion 9). */
class RateLimitIntegrationTest {

    private static AppInstance a;
    private static AppInstance b;

    @BeforeAll
    static void startBoth() {
        a = AppInstance.start("--chat.rate-limit.enabled=true");
        b = AppInstance.start("--chat.rate-limit.enabled=true");
    }

    @AfterAll
    static void stopBoth() {
        a.close();
        b.close();
    }

    @Test
    void theSendLimitIsSharedByBothInstancesEvenUnderConcurrency() throws Exception {
        TestUser asha = a.api().signUp("Asha");
        UUID workspace = a.api().createWorkspace(asha, "Acme");
        UUID general = a.api().generalChannel(asha, workspace);

        long started = System.nanoTime();
        int stored = 0;
        int refused = 0;
        try (var threads = Executors.newFixedThreadPool(10)) {
            var sends = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 40; i++) {
                AppInstance instance = i % 2 == 0 ? a : b;
                sends.add(threads.submit(() -> instance.api().send(asha, general, UUID.randomUUID(), "hi")
                        .andReturn().getResponse().getStatus()));
            }
            for (var send : sends) {
                switch (send.get()) {
                    case 201 -> stored++;
                    case 429 -> refused++;
                    default -> throw new AssertionError("Unexpected status " + send.get());
                }
            }
        }
        // One more token comes back for each second the test took.
        int refilled = (int) Duration.ofNanos(System.nanoTime() - started).toSeconds() + 1;
        assertThat(stored).isBetween(10, 10 + refilled);
        assertThat(refused).isEqualTo(40 - stored);

        // Refused on one instance: refused on the other, and told when to come back.
        var response = b.api().send(asha, general, UUID.randomUUID(), "hi");
        response.andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "1"));
        Thread.sleep(1100);
        b.api().send(asha, general, UUID.randomUUID(), "hi").andExpect(status().isCreated());
    }

    @Test
    void editsCountAsSendsAndUsersDoNotShareALimit() throws Exception {
        TestUser asha = a.api().signUp("Asha");
        TestUser bob = a.api().signUp("Bob");
        UUID workspace = a.api().createWorkspace(asha, "Acme");
        a.api().join(asha, workspace, bob);
        UUID general = a.api().generalChannel(asha, workspace);
        UUID message = TestApi.readId(a.api().send(asha, general, UUID.randomUUID(), "v0"), "$.id");

        int status = 200;
        for (int i = 1; i <= 15 && status == 200; i++) {
            status = b.api().patch(asha, "/api/conversations/{c}/messages/{m}", "{\"body\": \"v" + i + "\"}", general, message)
                    .andReturn().getResponse().getStatus();
        }
        assertThat(status).isEqualTo(429);
        a.api().send(bob, general, UUID.randomUUID(), "I can still send").andExpect(status().isCreated());
    }

    @Test
    void theSixthSignInAttemptIsRefusedEvenWithTheRightPassword() throws Exception {
        String email = "guess-" + UUID.randomUUID() + "@example.com";
        a.api().post(null, "/api/auth/register", """
                {"email": "%s", "password": "correct-horse", "displayName": "Target"}
                """.formatted(email)).andExpect(status().isCreated());
        for (int i = 0; i < 5; i++) {
            (i % 2 == 0 ? a : b).api().post(null, "/api/auth/login", login(email, "wrong-" + i))
                    .andExpect(status().isUnauthorized());
        }
        // The same address written differently is the same account.
        b.api().post(null, "/api/auth/login", login(" " + email.toUpperCase(), "correct-horse"))
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        a.api().post(null, "/api/auth/login", login("other-" + email, "x")).andExpect(status().isUnauthorized());
    }

    private static String login(String email, String password) {
        return "{\"email\": \"" + email + "\", \"password\": \"" + password + "\"}";
    }

    @Test
    void workspacesAndInvitesHaveDailyCaps() throws Exception {
        TestUser asha = a.api().signUp("Asha");
        UUID workspace = a.api().createWorkspace(asha, "One");
        b.api().createWorkspace(asha, "Two");
        a.api().createWorkspace(asha, "Three");
        b.api().post(asha, "/api/workspaces", "{\"name\": \"Four\"}").andExpect(status().isTooManyRequests());

        for (int i = 0; i < 20; i++) {
            a.api().post(asha, "/api/workspaces/{w}/invites", null, workspace).andExpect(status().isCreated());
        }
        b.api().post(asha, "/api/workspaces/{w}/invites", null, workspace).andExpect(status().isTooManyRequests());
    }

    @Test
    void oneAddressCantTryManyEmailsNorCreateManyAccounts() throws Exception {
        String address = "198.51.100.77";
        long started = System.nanoTime();
        int tried = 0;
        while (tried < 100 && (tried % 2 == 0 ? a : b).api().from(address)
                .post(null, "/api/auth/login", login("victim" + tried + "@example.com", "password1"))
                .andReturn().getResponse().getStatus() == 401) {
            tried++;
        }
        // Checking passwords is slow on purpose, and an attempt comes back every 2 seconds meanwhile.
        int refilled = (int) Duration.ofNanos(System.nanoTime() - started).toSeconds() / 2 + 1;
        assertThat(tried).isBetween(30, 30 + refilled);

        for (int i = 0; i < 10; i++) {
            (i % 2 == 0 ? a : b).api().from(address).post(null, "/api/auth/register", registration())
                    .andExpect(status().isCreated());
        }
        a.api().from(address).post(null, "/api/auth/register", registration())
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        a.api().from("198.51.100.78").post(null, "/api/auth/register", registration()).andExpect(status().isCreated());
    }

    private static String registration() {
        return """
                {"email": "%s@example.com", "password": "correct-horse", "displayName": "New"}
                """.formatted(UUID.randomUUID());
    }

    @Test
    void uploadsAndSearchesAreLimited() throws Exception {
        TestUser asha = a.api().signUp("Asha");
        UUID workspace = a.api().createWorkspace(asha, "Acme");
        UUID general = a.api().generalChannel(asha, workspace);

        // Refused files count too: checking them is work. (415: this isn't an image.)
        for (int i = 0; i < 10; i++) {
            (i % 2 == 0 ? a : b).api().upload(asha, general, "a.png", "text".getBytes())
                    .andExpect(status().isUnsupportedMediaType());
        }
        a.api().upload(asha, general, "a.png", "text".getBytes()).andExpect(status().isTooManyRequests());

        // Two tokens a second come back, so a few more than 30 may pass while this runs.
        int passed = 0;
        while (passed < 60 && (passed % 2 == 0 ? a : b).api().get(asha, "/api/workspaces/{w}/search?q=hi", workspace)
                .andReturn().getResponse().getStatus() == 200) {
            passed++;
        }
        assertThat(passed).isBetween(30, 59);
    }
}
