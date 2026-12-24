package com.teamchat.platform.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.teamchat.platform.AppInstance;
import com.teamchat.platform.LiveClient;
import com.teamchat.platform.LiveClient.Frame;
import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Online status and typing across two instances (PRD 3.6, acceptance criterion 12), with the times
 * shortened: ping every 0.2 s, offline after 1.5 s without an answer, sweep every 0.2 s on both.
 */
class PresenceAndTypingIntegrationTest {

    private static final String[] FAST = {"--chat.presence.ping-interval=PT0.2S",
            "--chat.presence.online-window=PT1.5S", "--chat.presence.sweep-interval=PT0.2S"};
    private static final long QUIET_MS = 700;
    /** Longer than the online window plus a sweep. */
    private static final long PAST_WINDOW_MS = 2500;

    private static AppInstance a;
    private static AppInstance b;

    private TestUser asha;
    private TestUser bob;
    private UUID workspaceId;
    private UUID general;
    private final List<LiveClient> clients = new ArrayList<>();

    @BeforeAll
    static void startBoth() {
        a = AppInstance.start(FAST);
        b = AppInstance.start(FAST);
    }

    @AfterAll
    static void stopBoth() {
        a.close();
        b.close();
    }

    @BeforeEach
    void setUp() throws Exception {
        asha = a.api().signUp("Asha");
        bob = a.api().signUp("Bob");
        workspaceId = a.api().createWorkspace(asha, "Acme");
        a.api().join(asha, workspaceId, bob);
        general = a.api().generalChannel(asha, workspaceId);
    }

    @AfterEach
    void closeClients() {
        clients.forEach(LiveClient::close);
    }

    private LiveClient connect(AppInstance instance, TestUser user) {
        LiveClient client = LiveClient.connect(instance.port(), user, workspaceId);
        clients.add(client);
        return client;
    }

    private List<String> online(AppInstance instance, TestUser as) throws Exception {
        return TestApi.read(instance.api().get(as, "/api/workspaces/{w}/presence", workspaceId)
                .andExpect(status().isOk()), "$.online");
    }

    private static String typing(UUID conversationId) {
        return "{\"type\":\"typing\",\"conversationId\":\"" + conversationId + "\"}";
    }

    @Test
    void comingOnlineAndGoingOfflineAreEachAnnouncedOnceAcrossInstances() throws Exception {
        LiveClient ashaOnA = connect(a, asha);
        assertThat(ashaOnA.pollPresence(3000)).isEqualTo(asha.id() + " online");

        LiveClient bobTab1 = connect(b, bob);
        assertThat(ashaOnA.pollPresence(3000)).isEqualTo(bob.id() + " online");
        LiveClient bobTab2 = connect(a, bob);
        assertThat(ashaOnA.pollPresence(QUIET_MS)).as("a second tab changes nothing").isNull();
        assertThat(online(a, asha)).containsExactlyInAnyOrder(asha.id().toString(), bob.id().toString());
        assertThat(online(b, asha)).containsExactlyInAnyOrder(asha.id().toString(), bob.id().toString());

        bobTab1.close();
        assertThat(ashaOnA.pollPresence(PAST_WINDOW_MS)).as("still online in the other tab").isNull();

        bobTab2.close();
        assertThat(ashaOnA.pollPresence(5000)).isEqualTo(bob.id() + " offline");
        assertThat(ashaOnA.pollPresence(QUIET_MS)).as("both instances sweep, one announces").isNull();
        assertThat(online(b, asha)).containsExactly(asha.id().toString());
    }

    @Test
    void aConnectionThatStopsAnsweringIsClosed() throws Exception {
        LiveClient bobTab = connect(b, bob);
        bobTab.stopAnsweringPings();
        assertThat(bobTab.awaitClose(5)).isEqualTo(Heartbeats.NO_HEARTBEAT.getCode());
    }

    @Test
    void onlyMembersSeeWhoIsOnlineAndARemovedMemberIsNotListed() throws Exception {
        TestUser stranger = a.api().signUp("Stranger");
        a.api().get(stranger, "/api/workspaces/{w}/presence", workspaceId).andExpect(status().isNotFound());

        LiveClient ashaTab = connect(a, asha);
        LiveClient bobTab = connect(b, bob);
        while (online(a, asha).size() < 2) {
            Thread.sleep(50);
        }
        a.api().delete(asha, "/api/workspaces/{w}/members/{u}", workspaceId, bob.id()).andExpect(status().isNoContent());
        assertThat(online(a, asha)).containsExactly(asha.id().toString());

        // Bob ignores the "removed" frame and stays connected: he hears nothing about others.
        while (bobTab.pollPresence(300) != null) { }
        TestUser carol = a.api().signUp("Carol");
        a.api().join(asha, workspaceId, carol);
        connect(a, carol);
        while (!(carol.id() + " online").equals(ashaTab.pollPresence(3000))) { }
        assertThat(bobTab.pollPresence(QUIET_MS)).isNull();
    }

    @Test
    void typingReachesTheOtherMembersOnTheOtherInstance() throws Exception {
        LiveClient ashaOnA = connect(a, asha);
        LiveClient bobOnB = connect(b, bob);

        ashaOnA.send(typing(general));

        Frame frame = bobOnB.next();
        assertThat(frame.type()).isEqualTo("typing");
        assertThat((String) frame.read("$.data.conversationId")).isEqualTo(general.toString());
        assertThat((String) frame.read("$.data.userId")).isEqualTo(asha.id().toString());
        assertThat(ashaOnA.poll(QUIET_MS)).as("not to the person typing").isNull();
    }

    @Test
    void typingIsIgnoredWhereTheUserMayNotWriteOrWhenSentTooOften() throws Exception {
        UUID secret = a.api().createChannel(asha, workspaceId, "secret", true);
        LiveClient ashaOnA = connect(a, asha);
        LiveClient bobOnB = connect(b, bob);

        bobOnB.send(typing(secret));
        assertThat(ashaOnA.poll(QUIET_MS)).isNull();

        ashaOnA.send(typing(secret));
        assertThat(bobOnB.poll(QUIET_MS)).as("a private channel stays invisible").isNull();

        Thread.sleep(LiveSocketHandler.MIN_TYPING_INTERVAL_MS);
        for (int i = 0; i < 20; i++) {
            ashaOnA.send(typing(general));
        }
        assertThat(bobOnB.next().type()).isEqualTo("typing");
        assertThat(bobOnB.poll(QUIET_MS)).as("a flood is cut to one").isNull();
    }

    @Test
    void unknownAndBrokenFramesAreIgnored() throws Exception {
        LiveClient bobTab = connect(b, bob);
        for (String frame : List.of("not json", "[]", "null", "{}", "{\"type\":7}", "{\"type\":\"typing\"}",
                "{\"type\":\"typing\",\"conversationId\":\"x\"}", "{\"type\":\"launch\"}")) {
            bobTab.send(frame);
        }
        a.api().send(asha, general, UUID.randomUUID(), "still there?").andExpect(status().isCreated());
        assertThat((String) bobTab.next().read("$.data.body")).isEqualTo("still there?");
    }
}
