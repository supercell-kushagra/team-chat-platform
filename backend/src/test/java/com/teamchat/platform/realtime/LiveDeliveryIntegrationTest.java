package com.teamchat.platform.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.teamchat.platform.LiveClient;
import com.teamchat.platform.LiveClient.Frame;
import com.teamchat.platform.LiveClient.HandshakeRefused;
import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.TestcontainersConfiguration;
import com.teamchat.platform.realtime.api.LiveEvents;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

/**
 * Live delivery over a real WebSocket on a real port (ARCHITECTURE §14; project 1's Bug 2 lesson:
 * MockMvc doesn't run what a real server runs). Commands go through MockMvc against the same
 * application, so the session cookie it gets is valid for the socket too.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"chat.websocket.session-recheck=PT0.3S", "chat.websocket.send-time-limit=PT2S"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LiveDeliveryIntegrationTest {

    /** How long "nothing arrives" is given to prove itself. */
    private static final long QUIET_MS = 700;

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mvc;

    @Autowired
    LiveEvents liveEvents;

    @Autowired
    ConnectionRegistry registry;

    @Autowired
    TransactionTemplate transactions;

    TestApi api;
    TestUser asha;
    TestUser bob;
    UUID workspaceId;
    UUID general;
    final List<LiveClient> clients = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        api = new TestApi(mvc);
        asha = api.signUp("Asha");
        bob = api.signUp("Bob");
        workspaceId = api.createWorkspace(asha, "Acme");
        api.join(asha, workspaceId, bob);
        general = api.generalChannel(asha, workspaceId);
    }

    @AfterEach
    void closeClients() {
        clients.forEach(LiveClient::close);
    }

    private LiveClient connect(TestUser user, UUID workspace) {
        LiveClient client = LiveClient.connect(port, user, workspace);
        clients.add(client);
        return client;
    }

    private UUID send(TestUser sender, UUID conversation, String body) throws Exception {
        return TestApi.readId(api.send(sender, conversation, UUID.randomUUID(), body).andExpect(status().isCreated()), "$.id");
    }

    @Test
    void aSentMessageReachesOtherMembersAndTheSendersOtherTabs() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);
        LiveClient ashaOtherTab = connect(asha, workspaceId);

        UUID id = send(asha, general, "hello bob");

        for (LiveClient tab : List.of(bobTab, ashaOtherTab)) {
            Frame frame = tab.next();
            assertThat(frame.type()).isEqualTo("message");
            assertThat((String) frame.read("$.data.id")).isEqualTo(id.toString());
            assertThat((String) frame.read("$.data.body")).isEqualTo("hello bob");
            assertThat((Integer) frame.read("$.data.seq")).isEqualTo(1);
            assertThat((Integer) frame.read("$.data.changeSeq")).isEqualTo(1);
        }
    }

    @Test
    void editsAndDeletesArriveWithNewChangeNumbers() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);
        UUID id = send(asha, general, "first");
        bobTab.next();

        api.patch(asha, "/api/conversations/{c}/messages/{m}", """
                {"body": "first, edited"}
                """, general, id).andExpect(status().isOk());
        Frame edited = bobTab.next();
        assertThat((String) edited.read("$.data.body")).isEqualTo("first, edited");
        assertThat((Integer) edited.read("$.data.seq")).isEqualTo(1);
        assertThat((Integer) edited.read("$.data.changeSeq")).isEqualTo(2);

        api.delete(asha, "/api/conversations/{c}/messages/{m}", general, id).andExpect(status().isNoContent());
        Frame deleted = bobTab.next();
        assertThat((Boolean) deleted.read("$.data.deleted")).isTrue();
        assertThat((Object) deleted.read("$.data.body")).isNull();
        assertThat((Integer) deleted.read("$.data.changeSeq")).isEqualTo(3);
    }

    @Test
    void aRetriedSendIsNotAnnouncedAgain() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);
        UUID clientId = UUID.randomUUID();
        api.send(asha, general, clientId, "once").andExpect(status().isCreated());
        api.send(asha, general, clientId, "once").andExpect(status().isOk());

        assertThat(bobTab.next().type()).isEqualTo("message");
        assertThat(bobTab.poll(QUIET_MS)).isNull();
    }

    @Test
    void privateChannelMessagesReachOnlyItsMembers() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);
        UUID secret = api.createChannel(asha, workspaceId, "secret", true);

        send(asha, secret, "not for bob");
        send(asha, general, "for everyone");

        // The first thing Bob receives is the #general message: the private one never came.
        assertThat((String) bobTab.next().read("$.data.body")).isEqualTo("for everyone");
        assertThat(bobTab.poll(QUIET_MS)).isNull();
    }

    @Test
    void aConnectionOnlyReceivesItsOwnWorkspace() throws Exception {
        UUID otherWorkspace = api.createWorkspace(asha, "Other");
        api.join(asha, otherWorkspace, bob);
        LiveClient bobInAcme = connect(bob, workspaceId);

        send(asha, api.generalChannel(asha, otherWorkspace), "elsewhere");

        assertThat(bobInAcme.poll(QUIET_MS)).isNull();
    }

    @Test
    void aRemovedMemberIsToldAndReceivesNothingMore() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);

        api.delete(asha, "/api/workspaces/{w}/members/{u}", workspaceId, bob.id()).andExpect(status().isNoContent());
        Frame removed = bobTab.next();
        assertThat(removed.type()).isEqualTo("workspace.removed");
        assertThat((String) removed.read("$.data.workspaceId")).isEqualTo(workspaceId.toString());

        // Even if a client ignores that frame and keeps its socket open, events no longer list Bob.
        send(asha, general, "after bob left");
        assertThat(bobTab.poll(QUIET_MS)).isNull();

        // And he can't connect again.
        assertThatThrownBy(() -> connect(bob, workspaceId))
                .isInstanceOfSatisfying(HandshakeRefused.class, e -> assertThat(e.status).isEqualTo(404));
    }

    @Test
    void anEventPublishedInARolledBackTransactionIsNeverSent() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);

        transactions.executeWithoutResult(tx -> {
            liveEvents.publishAfterCommit(workspaceId, List.of(bob.id()), "test", "rolled back");
            tx.setRollbackOnly();
        });
        transactions.executeWithoutResult(tx ->
                liveEvents.publishAfterCommit(workspaceId, List.of(bob.id()), "test", "committed"));

        assertThat((String) bobTab.next().read("$.data")).isEqualTo("committed");
        assertThat(bobTab.poll(QUIET_MS)).isNull();
    }

    @Test
    void aForeignOriginIsRefused() {
        // Cross-site WebSocket hijacking: another site opening a socket with the user's cookie (D11).
        assertThatThrownBy(() -> LiveClient.connect(port, bob, "workspaceId=" + workspaceId, "https://evil.example"))
                .isInstanceOfSatisfying(HandshakeRefused.class, e -> assertThat(e.status).isEqualTo(403));
    }

    @Test
    void aHandshakeWithoutASessionIsUnauthorized() {
        assertThatThrownBy(() -> LiveClient.connect(port, null, "workspaceId=" + workspaceId, "http://localhost:" + port))
                .isInstanceOfSatisfying(HandshakeRefused.class, e -> assertThat(e.status).isEqualTo(401));
    }

    @Test
    void aNonMemberCantConnectToAWorkspace() throws Exception {
        TestUser stranger = api.signUp("Stranger");
        assertThatThrownBy(() -> connect(stranger, workspaceId))
                .isInstanceOfSatisfying(HandshakeRefused.class, e -> assertThat(e.status).isEqualTo(404));
        assertThatThrownBy(() -> LiveClient.connect(port, bob, "workspaceId=not-a-uuid", "http://localhost:" + port))
                .isInstanceOfSatisfying(HandshakeRefused.class, e -> assertThat(e.status).isEqualTo(400));
    }

    @Test
    void signingOutClosesTheSocket() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);

        api.post(bob, "/api/auth/logout", null).andExpect(status().isNoContent());

        assertThat(bobTab.awaitClose(5)).isEqualTo(SessionRecheck.SESSION_ENDED.getCode());
    }

    /** A tab on a connection that takes nothing any more: it connects, and never reads. */
    private Socket connectWithoutReading(TestUser user) throws IOException {
        int before = registry.size();
        Socket socket = new Socket();
        socket.setReceiveBufferSize(4096); // before connecting, or the system chooses a large one
        socket.connect(new InetSocketAddress("localhost", port));
        socket.getOutputStream().write("""
                GET /ws?workspaceId=%s HTTP/1.1
                Host: localhost:%d
                Origin: http://localhost:%2$d
                Cookie: SESSION=%s
                Connection: Upgrade
                Upgrade: websocket
                Sec-WebSocket-Version: 13
                Sec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==

                """.formatted(workspaceId, port, user.session().getValue())
                .replace("\n", "\r\n").getBytes(StandardCharsets.US_ASCII));
        await().until(() -> registry.size() == before + 1);
        return socket;
    }

    /** Something is being written to one of the tabs, and has been for a while. */
    private boolean someoneIsStuck() {
        return registry.all().stream().map(c -> (ConcurrentWebSocketSessionDecorator) c.session())
                .anyMatch(session -> session.getTimeSinceSendStarted() > 100);
    }

    @Test
    void aTabThatTakesNothingAnyMoreDelaysNobodyAndIsCutOff() throws Exception {
        LiveClient ashaTab = connect(asha, workspaceId);
        String frame = "{\"type\": \"test\", \"data\": \"" + "x".repeat(400_000) + "\"}";
        try (Socket ignored = connectWithoutReading(bob)) {
            // Bob comes first each time. At some point the buffers on the way to him are full.
            for (int sent = 0; !someoneIsStuck(); sent++) {
                assertThat(sent).as("frames sent without Bob getting stuck").isLessThan(100);
                long start = System.nanoTime();
                registry.deliver(workspaceId, List.of(bob.id(), asha.id()), frame, () -> { });
                ashaTab.next();
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
                Thread.sleep(150);
            }
            // Nothing more is sent to him, so it is the write itself that has to give up, after 2 seconds.
            await().atMost(Duration.ofSeconds(5)).until(() -> registry.size() == 1);
        }
        registry.deliver(workspaceId, List.of(bob.id(), asha.id()), "{\"type\": \"test\"}", () -> { });
        ashaTab.next();
    }

    @Test
    void shuttingDownClosesSocketsWithServiceRestart() throws Exception {
        LiveClient bobTab = connect(bob, workspaceId);
        try {
            registry.stop();
            assertThat(bobTab.awaitClose(5)).isEqualTo(CloseStatus.SERVICE_RESTARTED.getCode());
        } finally {
            registry.start();
        }
    }
}
