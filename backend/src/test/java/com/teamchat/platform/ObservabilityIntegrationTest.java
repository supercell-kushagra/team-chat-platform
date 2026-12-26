package com.teamchat.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.jayway.jsonpath.JsonPath;
import com.teamchat.platform.TestApi.TestUser;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

/** What can be seen from outside about the running instances: health, metrics, log (ARCHITECTURE §13). */
@ExtendWith(OutputCaptureExtension.class)
class ObservabilityIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static AppInstance a;
    private static AppInstance b;

    private TestUser asha;
    private TestUser bob;
    private UUID workspace;
    private UUID general;

    @BeforeAll
    static void startBoth() {
        a = AppInstance.start();
        b = AppInstance.start();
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
        workspace = a.api().createWorkspace(asha, "Acme");
        a.api().join(asha, workspace, bob);
        general = a.api().generalChannel(asha, workspace);
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static int managementPort(AppInstance instance) {
        return instance.context().getEnvironment().getRequiredProperty("local.management.port", Integer.class);
    }

    /** The value of one line of what Prometheus reads, for example {@code chat_messages_sent_total}. */
    private static double metric(AppInstance instance, String name) throws Exception {
        String all = get(managementPort(instance), "/actuator/prometheus").body();
        return all.lines().filter(line -> line.startsWith(name + " ")).findFirst()
                .map(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .orElseThrow(() -> new AssertionError(name + " is not in\n" + all));
    }

    private static void awaitMetric(AppInstance instance, String name, double value) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(metric(instance, name)).isEqualTo(value));
    }

    @Test
    void thePublicPortOffersReadinessAndNothingElse() throws Exception {
        assertThat(get(a.port(), "/actuator/health/readiness").body()).isEqualTo("{\"status\":\"UP\"}");
        for (String path : List.of("/actuator", "/actuator/health", "/actuator/prometheus", "/actuator/info", "/livez")) {
            assertThat(get(a.port(), path).statusCode()).as(path).isEqualTo(401);
        }
        assertThat(get(managementPort(a), "/actuator/health/readiness").statusCode()).isEqualTo(200);
        assertThat(get(managementPort(a), "/actuator/prometheus").statusCode()).isEqualTo(200);
        assertThat(get(managementPort(a), "/api/auth/me").statusCode()).as("the app itself").isNotEqualTo(200);
    }

    @Test
    void anInstanceThatIsNotReadySaysSoOnThePublicPort() throws Exception {
        try {
            AvailabilityChangeEvent.publish(a.context(), ReadinessState.REFUSING_TRAFFIC);
            assertThat(get(a.port(), "/actuator/health/readiness").statusCode()).isEqualTo(503);
        } finally {
            AvailabilityChangeEvent.publish(a.context(), ReadinessState.ACCEPTING_TRAFFIC);
        }
        assertThat(get(a.port(), "/actuator/health/readiness").statusCode()).isEqualTo(200);
    }

    @Test
    void deliveryIsTimedApartForOwnEventsAndThoseOfTheOtherInstance() throws Exception {
        String here = "chat_delivery_latency_seconds_count{origin=\"here\"}";
        String other = "chat_delivery_latency_seconds_count{origin=\"other\"}";
        try (LiveClient onA = LiveClient.connect(a.port(), asha, workspace);
             LiveClient onB = LiveClient.connect(b.port(), bob, workspace)) {
            double hereOnA = metric(a, here);
            double otherOnA = metric(a, other);
            double hereOnB = metric(b, here);
            double otherOnB = metric(b, other);

            a.api().send(asha, general, UUID.randomUUID(), "hi").andExpect(status().isCreated());
            assertThat(onA.next().type()).isEqualTo("message");
            assertThat(onB.next().type()).isEqualTo("message");
            awaitMetric(a, here, hereOnA + 1);
            awaitMetric(b, other, otherOnB + 1);

            // Nothing is stored for "is typing", so there is no commit to count from.
            onA.send("{\"type\":\"typing\",\"conversationId\":\"" + general + "\"}");
            assertThat(onB.next().type()).isEqualTo("typing");
            Thread.sleep(200);
            assertThat(metric(b, other)).isEqualTo(otherOnB + 1);
            assertThat(metric(a, other)).isEqualTo(otherOnA);
            assertThat(metric(b, here)).isEqualTo(hereOnB);
            assertThat(metric(b, "chat_delivery_latency_seconds_sum{origin=\"other\"}")).isBetween(0.0, 30.0);
        }
    }

    /** During a deploy the instances run different versions, and must understand each other's events. */
    @Test
    void eventsOfTheVersionBeforeAndAfterThisOneAreDelivered() throws Exception {
        StringRedisTemplate redis = a.context().getBean(StringRedisTemplate.class);
        try (LiveClient onB = LiveClient.connect(b.port(), bob, workspace)) {
            String event = """
                    {"workspaceId": "%s", "recipients": ["%s"], "frame": "{\\"type\\":\\"%s\\"}"%s}""";
            redis.convertAndSend("chat:events", event.formatted(workspace, bob.id(), "old", ""));
            assertThat(onB.next().type()).isEqualTo("old");
            redis.convertAndSend("chat:events", event.formatted(workspace, bob.id(), "new", ", \"added\": 1"));
            assertThat(onB.next().type()).isEqualTo("new");
        }
    }

    @Test
    void aMessageCountsOnceHoweverOftenItIsSentAndNotAtAllWhenRefused() throws Exception {
        double before = metric(a, "chat_messages_sent_total");
        UUID clientMessageId = UUID.randomUUID();
        a.api().send(asha, general, clientMessageId, "hi").andExpect(status().isCreated());
        a.api().send(asha, general, clientMessageId, "hi").andExpect(status().isOk());
        a.api().send(asha, UUID.randomUUID(), UUID.randomUUID(), "hi").andExpect(status().isNotFound());
        assertThat(metric(a, "chat_messages_sent_total")).isEqualTo(before + 1);
    }

    @Test
    void onlyConnectionsThatReplaceALostOneCountAsReconnects() throws Exception {
        double before = metric(a, "chat_ws_reconnects_total");
        double open = metric(a, "chat_ws_connections");
        String origin = "http://localhost:" + a.port();
        try (LiveClient first = LiveClient.connect(a.port(), asha, workspace);
             LiveClient second = LiveClient.connect(a.port(), asha, "workspaceId=" + workspace + "&reconnect=true", origin)) {
            assertThat(metric(a, "chat_ws_reconnects_total")).isEqualTo(before + 1);
            assertThat(metric(a, "chat_ws_connections")).isEqualTo(open + 2);
        }
    }

    /** A renamed metric would leave its chart empty, and nobody would be told. */
    @Test
    void everyMetricOnTheDashboardExists() throws Exception {
        String dashboard = Files.readString(Path.of("../infrastructure/grafana/dashboards/team-chat.json"));
        List<String> queries = JsonPath.read(dashboard, "$.panels[*].targets[*].expr");
        Set<String> metrics = queries.stream().flatMap(query -> Pattern.compile("\\b(?:chat|http|hikaricp|process|jvm)_\\w+")
                .matcher(query).results().map(MatchResult::group)).collect(Collectors.toSet());
        assertThat(metrics).hasSizeGreaterThan(8);
        get(a.port(), "/api/auth/me"); // requests are counted from the first real one on
        String exposed = get(managementPort(a), "/actuator/prometheus").body();
        assertThat(metrics).allSatisfy(metric -> assertThat(exposed).containsPattern("(?m)^" + metric + "[{ ]"));
    }

    @Test
    void everyLimitHasACounterFromTheStart() throws Exception {
        assertThat(metric(a, "chat_rate_limited_total{action=\"create_channel\"}")).isZero();
    }

    @Test
    void aRequestIsOneLineWithoutWhatWasSearchedFor(CapturedOutput log) throws Exception {
        String path = "/api/workspaces/" + workspace + "/search";
        String id = a.api().get(asha, path + "?q=secretword").andExpect(status().isOk())
                .andReturn().getResponse().getHeader("X-Request-Id");
        assertThat(id).hasSize(16);
        assertThat(log.getOut().lines().filter(line -> line.contains(id))).singleElement().asString()
                .contains("GET " + path + " 200 ").contains("user=" + asha.id());
        assertThat(log.getOut()).doesNotContain("secretword").doesNotContain("@example.com");
    }

    @Test
    void refusedRequestsAreLoggedAndHealthChecksAreNot(CapturedOutput log) throws Exception {
        String id = get(a.port(), "/api/auth/me").headers().firstValue("X-Request-Id").orElseThrow();
        await().atMost(Duration.ofSeconds(2)).until(() -> log.getOut().contains(id));
        assertThat(log.getOut()).contains("GET /api/auth/me 401 ").contains("user=-");
        get(a.port(), "/actuator/health/readiness");
        get(managementPort(a), "/actuator/prometheus");
        Thread.sleep(200);
        assertThat(log.getOut()).doesNotContain("GET /actuator").doesNotContain("GET /readyz");
    }

    @Test
    void connectionsAreLoggedWithTheirEnd(CapturedOutput log) {
        LiveClient.connect(a.port(), asha, workspace).close();
        await().atMost(Duration.ofSeconds(5)).until(() -> log.getOut().contains("closed, user=" + asha.id()));
        String opened = log.getOut().lines().filter(line -> line.contains("opened, user=" + asha.id())).findFirst().orElseThrow();
        String connection = opened.replaceAll(".*Connection (\\S+) opened.*", "$1");
        assertThat(log.getOut()).contains("Connection " + connection + " closed, user=" + asha.id());
    }
}
