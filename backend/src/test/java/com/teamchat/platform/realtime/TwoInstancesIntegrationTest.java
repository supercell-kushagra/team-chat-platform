package com.teamchat.platform.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import com.teamchat.platform.LiveClient;
import com.teamchat.platform.LiveClient.Frame;
import com.teamchat.platform.PlatformApplication;
import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.TestcontainersConfiguration;

import jakarta.servlet.Filter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.socket.CloseStatus;

/**
 * Two copies of the application, each on its own port, sharing one PostgreSQL and one Redis: the
 * production shape (PRD 5.6, acceptance criteria 5 and 6). Asha uses instance A and Bob instance B.
 */
class TwoInstancesIntegrationTest {

    private static final long QUIET_MS = 700;

    /** One running copy of the application, and an API client that talks to it. */
    private record Instance(ConfigurableApplicationContext context, TestApi api, int port) {

        static Instance start() {
            var properties = new ArrayList<>(TestcontainersConfiguration.connection());
            properties.add("--server.port=0");
            var context = new SpringApplicationBuilder(PlatformApplication.class).run(properties.toArray(String[]::new));
            // The session filter must run before Spring Security, as it does in the real server.
            DefaultMockMvcBuilder mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                    .addFilters(context.getBean("springSessionRepositoryFilter", Filter.class));
            return new Instance(context, new TestApi(mvc.apply(springSecurity()).build()),
                    context.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
        }
    }

    private Instance a;
    private Instance b;
    private TestUser asha;
    private TestUser bob;
    private UUID workspaceId;
    private UUID general;
    private final List<LiveClient> clients = new ArrayList<>();

    @BeforeEach
    void startBoth() throws Exception {
        a = Instance.start();
        b = Instance.start();
        asha = a.api().signUp("Asha");
        bob = b.api().signUp("Bob");
        workspaceId = a.api().createWorkspace(asha, "Acme");
        a.api().join(asha, workspaceId, bob);
        general = a.api().generalChannel(asha, workspaceId);
    }

    @AfterEach
    void stopBoth() {
        clients.forEach(LiveClient::close);
        a.context().close();
        b.context().close();
    }

    private LiveClient connect(Instance instance, TestUser user) {
        LiveClient client = LiveClient.connect(instance.port(), user, workspaceId);
        clients.add(client);
        return client;
    }

    private static void send(Instance instance, TestUser sender, UUID conversation, String body) throws Exception {
        instance.api().send(sender, conversation, UUID.randomUUID(), body).andExpect(status().isCreated());
    }

    @Test
    void usersOnDifferentInstancesReceiveEachOthersMessagesOnce() throws Exception {
        LiveClient ashaOnA = connect(a, asha);
        LiveClient bobOnB = connect(b, bob);

        send(a, asha, general, "from A");
        assertThat((String) bobOnB.next().read("$.data.body")).isEqualTo("from A");
        assertThat((String) ashaOnA.next().read("$.data.body")).isEqualTo("from A");

        send(b, bob, general, "from B");
        assertThat((String) ashaOnA.next().read("$.data.body")).isEqualTo("from B");
        assertThat((String) bobOnB.next().read("$.data.body")).isEqualTo("from B");

        assertThat(ashaOnA.poll(QUIET_MS)).isNull();
        assertThat(bobOnB.poll(QUIET_MS)).isNull();
    }

    @Test
    void theRecipientListIsHonouredOnTheOtherInstance() throws Exception {
        LiveClient bobOnB = connect(b, bob);
        UUID secret = a.api().createChannel(asha, workspaceId, "secret", true);

        send(a, asha, secret, "not for bob");
        assertThat(bobOnB.poll(QUIET_MS)).isNull();

        // Removed through A while connected to B: told, then silent (acceptance criterion 7).
        a.api().delete(asha, "/api/workspaces/{w}/members/{u}", workspaceId, bob.id()).andExpect(status().isNoContent());
        assertThat(bobOnB.next().type()).isEqualTo("workspace.removed");
        send(a, asha, general, "after bob left");
        assertThat(bobOnB.poll(QUIET_MS)).isNull();
    }

    @Test
    void sendsSplitAcrossBothInstancesAreNumberedWithoutGapsOrRepeats() throws Exception {
        LiveClient bobOnB = connect(b, bob);
        int each = 20;

        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var sends = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < each; i++) {
                String n = String.valueOf(i);
                sends.add(threads.submit(() -> { send(a, asha, general, "a" + n); return null; }));
                sends.add(threads.submit(() -> { send(b, bob, general, "b" + n); return null; }));
            }
            for (var s : sends) {
                s.get();
            }
        }

        var numbers = new ArrayList<Integer>();
        for (int i = 0; i < 2 * each; i++) {
            numbers.add(bobOnB.next().read("$.data.seq"));
        }
        assertThat(numbers).containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, 2 * each).boxed().toList());
    }

    @Test
    void whenAnInstanceStopsItsClientsContinueOnTheOtherAndMissNothing() throws Exception {
        LiveClient bobOnB = connect(b, bob);
        send(a, asha, general, "one");
        int cursor = bobOnB.next().read("$.data.changeSeq");

        b.context().close();
        assertThat(bobOnB.awaitClose(10)).isEqualTo(CloseStatus.SERVICE_RESTARTED.getCode());

        // Sent while Bob is connected to nothing.
        send(a, asha, general, "two");
        send(a, asha, general, "three");

        // Same session cookie, other instance: sessions are in PostgreSQL.
        LiveClient bobOnA = connect(a, bob);
        List<String> missed = TestApi.read(a.api().get(bob,
                "/api/conversations/{c}/messages/changes?after={n}", general, cursor).andExpect(status().isOk()),
                "$.messages[*].body");
        assertThat(missed).containsExactly("two", "three");

        send(a, asha, general, "four");
        Frame live = bobOnA.next();
        assertThat((String) live.read("$.data.body")).isEqualTo("four");
    }
}
