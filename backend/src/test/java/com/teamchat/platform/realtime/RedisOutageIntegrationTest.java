package com.teamchat.platform.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.teamchat.platform.LiveClient;
import com.teamchat.platform.LiveClient.Frame;
import com.teamchat.platform.PlatformApplication;
import com.teamchat.platform.PostgresTestConfiguration;
import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.TestcontainersConfiguration;

import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;

/**
 * Redis really stopped and started again (PRD 5.1, 6.2, acceptance criterion 16). This class has its
 * own Redis container, on a fixed host port, because a restarted container would otherwise get a new
 * port and look like a different server.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "chat.rate-limit.enabled=true")
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration.class)
class RedisOutageIntegrationTest {

    private static final int REDIS_PORT = freePort();
    private static final GenericContainer<?> REDIS = new GenericContainer<>(TestcontainersConfiguration.REDIS_IMAGE)
            .withExposedPorts(6379);

    static {
        REDIS.setPortBindings(List.of(REDIS_PORT + ":6379"));
        REDIS.start();
    }

    @DynamicPropertySource
    static void redis(DynamicPropertyRegistry properties) {
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS_PORT);
    }

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mvc;

    @Autowired
    MeterRegistry meters;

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

    @Test
    void sendingWorksWithoutRedisAndLivePushResumesWithAResync() throws Exception {
        try (LiveClient bobTab = LiveClient.connect(port, bob, workspaceId)) {
            send("before");
            int cursor = bobTab.next().read("$.data.changeSeq");
            double failuresBefore = publishFailures();

            stopRedis();
            try {
                long started = System.nanoTime();
                send("during");
                assertThat(Duration.ofNanos(System.nanoTime() - started))
                        .as("the sender doesn't wait for Redis").isLessThan(Duration.ofSeconds(1));
                assertThat(bobTab.poll(1500)).as("no live push without Redis").isNull();
                assertThat(publishFailures()).isEqualTo(failuresBefore + 1);

                // A load balancer must keep using this instance.
                api.get(null, "/actuator/health/readiness").andExpect(status().isOk());
            } finally {
                startRedis();
            }

            Frame resync = awaitFrame(bobTab, 15_000);
            assertThat(resync.type()).isEqualTo("resync");
            // What the client does on resync: exactly the message it missed.
            List<String> missed = TestApi.read(api.get(bob,
                    "/api/conversations/{c}/messages/changes?after={n}", general, cursor), "$.messages[*].body");
            assertThat(missed).containsExactly("during");

            send("after");
            assertThat((String) awaitFrame(bobTab, 5_000).read("$.data.body")).isEqualTo("after");
        }
    }

    @Test
    void anInstanceStartedDuringAnOutageServesRequestsAndPushesOnceRedisIsBack() throws Exception {
        stopRedis();
        boolean redisBack = false;
        var properties = new ArrayList<>(PostgresTestConfiguration.connection());
        properties.addAll(List.of("--server.port=0", "--spring.data.redis.port=" + REDIS_PORT,
                "--spring.data.redis.host=" + REDIS.getHost()));
        try (var second = new SpringApplicationBuilder(PlatformApplication.class).run(properties.toArray(String[]::new))) {
            int secondPort = second.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
            try (LiveClient bobTab = LiveClient.connect(secondPort, bob, workspaceId)) {
                startRedis();
                redisBack = true;
                assertThat(awaitFrame(bobTab, 15_000).type()).isEqualTo("resync");
                awaitSubscribers(2);
                send("through redis");
                assertThat((String) awaitFrame(bobTab, 5_000).read("$.data.body")).isEqualTo("through redis");
            }
        } finally {
            if (!redisBack) {
                startRedis();
            }
        }
    }

    @Test
    void limitsStillApplyInMemoryWithoutRedis() throws Exception {
        stopRedis();
        try {
            int status = 201;
            int stored = -1;
            for (int i = 0; i < 40 && status == 201; i++) {
                status = api.send(asha, general, UUID.randomUUID(), "hi").andReturn().getResponse().getStatus();
                stored++;
            }
            assertThat(status).isEqualTo(429);
            assertThat(stored).isGreaterThanOrEqualTo(10);
            assertThat(meters.get("chat.ratelimit.fallback").counter().count()).isPositive();
        } finally {
            startRedis();
        }
    }

    private void send(String body) throws Exception {
        api.send(asha, general, UUID.randomUUID(), body).andExpect(status().isCreated());
    }

    private double publishFailures() {
        return meters.get("chat.redis.publish.failures").counter().count();
    }

    private static Frame awaitFrame(LiveClient client, long millis) throws InterruptedException {
        Frame frame = client.poll(millis);
        assertThat(frame).as("a frame within %d ms", millis).isNotNull();
        return frame;
    }

    /** Both applications must be subscribed (and so connected) before a publish is expected to work. */
    private static void awaitSubscribers(int count) throws Exception {
        for (int i = 0; i < 100; i++) {
            String out = REDIS.execInContainer("redis-cli", "PUBSUB", "NUMSUB", LiveEventEnvelope.CHANNEL).getStdout();
            if (out.strip().endsWith(String.valueOf(count))) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Not all instances subscribed");
    }

    private static void stopRedis() {
        REDIS.getDockerClient().stopContainerCmd(REDIS.getContainerId()).withTimeout(2).exec();
    }

    private static void startRedis() {
        REDIS.getDockerClient().startContainerCmd(REDIS.getContainerId()).exec();
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
