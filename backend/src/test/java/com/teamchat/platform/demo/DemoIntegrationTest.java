package com.teamchat.platform.demo;

import static com.teamchat.platform.TestApi.read;
import static com.teamchat.platform.TestApi.readId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import com.teamchat.platform.AppInstance;
import com.teamchat.platform.LiveClient;
import com.teamchat.platform.LiveClient.Frame;
import com.teamchat.platform.TestApi.TestUser;
import com.teamchat.platform.common.security.LinkTokens;
import com.teamchat.platform.demo.DemoRepository.DemoEvent;
import com.teamchat.platform.demo.DemoScript.Person;
import com.teamchat.platform.identity.api.DemoAccounts;
import com.teamchat.platform.messaging.api.MessageSent;
import com.teamchat.platform.messaging.api.ScriptedMessages;
import com.teamchat.platform.workspace.api.DemoWorkspaces;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The public demo (PRD 3.10, acceptance criterion 15) on two instances. The demo's jobs don't run by
 * themselves here, except where a test says so: tests bring the planned events forward and call the jobs.
 */
@ExtendWith(OutputCaptureExtension.class)
class DemoIntegrationTest {

    private static AppInstance a;
    private static AppInstance b;
    private static JdbcClient jdbc;

    private final List<LiveClient> clients = new ArrayList<>();

    @BeforeAll
    static void startBoth() {
        a = AppInstance.start();
        b = AppInstance.start();
        jdbc = a.context().getBean(JdbcClient.class);
    }

    @AfterAll
    static void stopBoth() {
        a.close();
        b.close();
    }

    @AfterEach
    void disconnect() {
        clients.forEach(LiveClient::close);
    }

    // ---- Helpers ----

    record Demo(TestUser visitor, UUID workspace) {
    }

    private static Demo startDemo() throws Exception {
        return startDemo(a);
    }

    private static Demo startDemo(AppInstance instance) throws Exception {
        TestUser visitor = instance.api().startDemo();
        return new Demo(visitor, instance.api().demoWorkspace(visitor));
    }

    /** The teammate this response signed a second browser in as. */
    private static TestUser signedIn(ResultActions response, String name) throws Exception {
        Cookie session = response.andReturn().getResponse().getCookie("SESSION");
        assertThat(session).as("a new sign-in session").isNotNull();
        ResultActions me = a.api().get(new TestUser(null, name, session), "/api/auth/me")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value(name))
                .andExpect(jsonPath("$.demo").value(true));
        return new TestUser(readId(me, "$.id"), name, session);
    }

    private static UUID userId(Demo demo, Person person) {
        return jdbc.sql("SELECT user_id FROM demo_person WHERE workspace_id = :ws AND person = :p")
                .param("ws", demo.workspace()).param("p", person.name()).query(UUID.class).single();
    }

    /** A channel's ID by its name, or the DM's by the other person's. */
    private static UUID conversation(TestUser user, Demo demo, String name) throws Exception {
        List<Map<String, Object>> sidebar = sidebar(user, demo);
        return sidebar.stream()
                .filter(c -> name.equals(c.get("name"))
                        || c.get("otherUser") instanceof Map<?, ?> other && name.equals(other.get("displayName")))
                .map(c -> UUID.fromString((String) c.get("id")))
                .findFirst().orElseThrow(() -> new AssertionError("No " + name + " in " + sidebar));
    }

    private static List<Map<String, Object>> sidebar(TestUser user, Demo demo) throws Exception {
        return read(a.api().get(user, "/api/workspaces/{id}/conversations", demo.workspace()).andExpect(status().isOk()), "$");
    }

    private static List<String> texts(TestUser user, UUID conversation) throws Exception {
        return read(a.api().get(user, "/api/conversations/{id}/messages?limit=100", conversation)
                .andExpect(status().isOk()), "$.messages[*].body");
    }

    private static void send(AppInstance instance, TestUser sender, UUID conversation, String text) throws Exception {
        instance.api().send(sender, conversation, UUID.randomUUID(), text).andExpect(status().isCreated());
    }

    private LiveClient connect(AppInstance instance, TestUser user, Demo demo) {
        LiveClient client = LiveClient.connect(instance.port(), user, demo.workspace());
        clients.add(client);
        return client;
    }

    private static DemoService service() {
        return a.context().getBean(DemoService.class);
    }

    private static void runActivity(AppInstance instance) {
        instance.context().getBean(DemoActivity.class).run();
    }

    private static void runCleanUp(AppInstance instance) {
        instance.context().getBean(DemoCleanUp.class).run();
    }

    private static long planned(Demo demo) {
        return jdbc.sql("SELECT count(*) FROM demo_event WHERE workspace_id = :ws").param("ws", demo.workspace())
                .query(Long.class).single();
    }

    /** As if this much time had passed for everything planned in this demo. */
    private static void bringForward(Demo demo, Duration by) {
        jdbc.sql("UPDATE demo_event SET due_at = due_at - make_interval(secs => :s) WHERE workspace_id = :ws")
                .param("s", by.toMillis() / 1000.0).param("ws", demo.workspace()).update();
    }

    /** Nothing is planned any more: what the visitor does next is the only thing that happens. */
    private static void skipOpening(Demo demo) {
        jdbc.sql("DELETE FROM demo_event WHERE workspace_id = :ws").param("ws", demo.workspace()).update();
    }

    private static void end(Demo demo) {
        jdbc.sql("UPDATE demo_workspace SET ends_at = now() - interval '1 second' WHERE workspace_id = :ws")
                .param("ws", demo.workspace()).update();
    }

    private static <T> List<T> atOnce(int times, Callable<T> task) throws Exception {
        try (var threads = Executors.newFixedThreadPool(times)) {
            var results = new ArrayList<T>();
            for (var future : threads.invokeAll(java.util.Collections.nCopies(times, task))) {
                results.add(future.get());
            }
            return results;
        }
    }

    // ---- Starting ----

    @Test
    void aVisitorGetsAWorkspaceFullOfLifeOfTheirOwn() throws Exception {
        Demo demo = startDemo();

        a.api().get(demo.visitor(), "/api/workspaces").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(demo.workspace().toString()))
                .andExpect(jsonPath("$[0].role").value("OWNER"))
                .andExpect(jsonPath("$[0].demo").value(true));
        List<String> members = read(b.api().get(demo.visitor(), "/api/workspaces/{id}/members", demo.workspace()),
                "$[*].displayName");
        assertThat(members).containsExactlyInAnyOrder("Guest", "Arjun", "Meera", "Priya");

        Map<Object, Object> unread = new java.util.HashMap<>();
        for (var c : sidebar(demo.visitor(), demo)) {
            unread.put("CHANNEL".equals(c.get("kind")) ? c.get("name") : ((Map<?, ?>) c.get("otherUser")).get("displayName"),
                    c.get("unreadCount"));
        }
        assertThat(unread).isEqualTo(Map.of("general", 0, "launch", 3, "arjun-birthday", 0, "Meera", 1));

        a.api().get(demo.visitor(), "/api/workspaces/{id}/search?q=samosa", demo.workspace())
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(1));
    }

    @Test
    void theSampleHistoryIsNumberedLikeAnyOtherAndLiesInThePast() throws Exception {
        Instant before = Instant.now();
        Demo demo = startDemo();
        for (String name : List.of("general", "launch", "arjun-birthday", "Meera")) {
            var page = a.api().get(demo.visitor(), "/api/conversations/{id}/messages?limit=100",
                    conversation(demo.visitor(), demo, name)).andExpect(status().isOk());
            List<Integer> numbers = read(page, "$.messages[*].seq");
            assertThat(numbers).isNotEmpty().isEqualTo(IntStream.rangeClosed(1, numbers.size()).boxed().toList());
            List<String> times = read(page, "$.messages[*].createdAt");
            assertThat(times.stream().map(Instant::parse)).isSorted()
                    .allMatch(time -> time.isBefore(before) && time.isAfter(before.minus(Duration.ofHours(3))));
        }
    }

    @Test
    void visitorsNeverMeet() throws Exception {
        Demo first = startDemo(a);
        Demo second = startDemo(b);
        assertThat(second.workspace()).isNotEqualTo(first.workspace());
        a.api().get(second.visitor(), "/api/workspaces/{id}", first.workspace()).andExpect(status().isNotFound());
        a.api().get(second.visitor(), "/api/conversations/{id}/messages", conversation(first.visitor(), first, "general"))
                .andExpect(status().isNotFound());
    }

    @Test
    void startingAgainLeadsBackToTheSameDemo() throws Exception {
        Demo demo = startDemo();
        long demos = jdbc.sql("SELECT count(*) FROM demo_workspace").query(Long.class).single();
        b.api().post(demo.visitor(), "/api/demo", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceId").value(demo.workspace().toString()))
                .andExpect(jsonPath("$.visitor").value(true));
        a.api().get(demo.visitor(), "/api/demo").andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceId").value(demo.workspace().toString()));
        assertThat(jdbc.sql("SELECT count(*) FROM demo_workspace").query(Long.class).single()).isEqualTo(demos);
    }

    @Test
    void withoutADemoThereIsNothingToAskAbout() throws Exception {
        a.api().get(null, "/api/demo").andExpect(status().isUnauthorized());
        a.api().post(null, "/api/demo/link", null).andExpect(status().isUnauthorized());
    }

    @Test
    void someoneWithARealAccountStaysSignedIn() throws Exception {
        TestUser asha = a.api().signUp("Asha");
        a.api().post(asha, "/api/demo", null).andExpect(status().isConflict());
        a.api().get(asha, "/api/demo").andExpect(status().isNotFound());
        a.api().get(asha, "/api/auth/me").andExpect(jsonPath("$.displayName").value("Asha"))
                .andExpect(jsonPath("$.demo").value(false));
    }

    @Test
    void theNumberOfDemosIsLimitedEvenWhenManyStartAtOnce() throws Exception {
        long now = jdbc.sql("SELECT count(*) FROM demo_workspace").query(Long.class).single();
        try (AppInstance full = AppInstance.start("--chat.demo.max-at-once=" + (now + 3))) {
            List<Integer> answers = atOnce(8,
                    () -> full.api().post(null, "/api/demo", null).andReturn().getResponse().getStatus());
            assertThat(answers).filteredOn(s -> s == 201).hasSize(3);
            assertThat(answers).filteredOn(s -> s == 409).hasSize(5);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM demo_workspace").query(Long.class).single()).isEqualTo(now + 3);
        // Refused starts leave nothing behind.
        assertThat(jdbc.sql("""
                SELECT count(*) FROM app_user u WHERE is_demo
                AND NOT EXISTS (SELECT 1 FROM demo_person p WHERE p.user_id = u.id)
                """).query(Long.class).single()).isZero();
    }

    // ---- The teammates ----

    /** The only test in which the jobs run by themselves, at their real times. */
    @Test
    void theTeamWelcomesTheVisitorByItself() throws Exception {
        try (AppInstance running = AppInstance.start("--chat.demo.activity-interval=PT0.2S")) {
            Demo demo = startDemo(running);
            UUID general = conversation(demo.visitor(), demo, "general");
            LiveClient visitor = connect(b, demo.visitor(), demo);

            Frame typing = visitor.next();
            assertThat(typing.type()).isEqualTo("typing");
            assertThat((String) typing.read("$.data.conversationId")).isEqualTo(general.toString());
            assertThat((String) typing.read("$.data.userId")).isEqualTo(userId(demo, Person.MEERA).toString());
            Frame welcome = visitor.next();
            assertThat(welcome.type()).isEqualTo("message");
            assertThat((String) welcome.read("$.data.body")).startsWith("Welcome!");
            // Who writes is there. The visitor's own "online" may come first.
            assertThat(List.of(String.valueOf(visitor.pollPresence(2000)), String.valueOf(visitor.pollPresence(500))))
                    .contains(userId(demo, Person.MEERA) + " online");
        }
    }

    @Test
    void aTeammateTypesAndAnswersWhatTheVisitorWrites() throws Exception {
        Demo demo = startDemo();
        skipOpening(demo);
        UUID general = conversation(demo.visitor(), demo, "general");
        LiveClient visitor = connect(a, demo.visitor(), demo);

        send(a, demo.visitor(), general, "Hello everyone");
        assertThat((String) visitor.next().read("$.data.body")).isEqualTo("Hello everyone");
        await().until(() -> planned(demo) == 2);
        runActivity(b);
        assertThat(visitor.poll(300)).as("nothing before its time").isNull();

        bringForward(demo, Duration.ofSeconds(1));
        runActivity(b);
        Frame typing = visitor.next();
        assertThat(typing.type()).isEqualTo("typing");
        bringForward(demo, Duration.ofSeconds(3));
        runActivity(a);
        Frame answer = visitor.next();
        assertThat(answer.type()).isEqualTo("message");
        assertThat((String) answer.read("$.data.body")).isEqualTo(DemoScript.answer(0));
        assertThat((String) answer.read("$.data.senderId")).isEqualTo(typing.read("$.data.userId"))
                .isNotEqualTo(demo.visitor().id().toString());
        assertThat(planned(demo)).isZero();
    }

    /** After an outage, for example. The page would show "is typing" for five seconds after the message. */
    @Test
    void aTeammateWhoIsLateDoesNotTypeFirst() throws Exception {
        Demo demo = startDemo();
        LiveClient visitor = connect(b, demo.visitor(), demo);
        bringForward(demo, Duration.ofMinutes(1));
        runActivity(a);
        for (int line = 0; line < DemoScript.OPENING.size(); line++) {
            assertThat(visitor.next().type()).isEqualTo("message");
        }
        assertThat(visitor.poll(300)).isNull();
    }

    @Test
    void aMessageSentAgainIsNotAnsweredAgain() throws Exception {
        Demo demo = startDemo();
        UUID general = conversation(demo.visitor(), demo, "general");
        var heard = new ArrayList<UUID>();
        // Not a lambda: Spring reads the type of event from the class.
        var listener = new ApplicationListener<PayloadApplicationEvent<MessageSent>>() {
            @Override
            public void onApplicationEvent(PayloadApplicationEvent<MessageSent> event) {
                heard.add(event.getPayload().conversationId());
            }
        };
        a.context().addApplicationListener(listener);
        try {
            UUID clientMessageId = UUID.randomUUID();
            a.api().send(demo.visitor(), general, clientMessageId, "Hello?").andExpect(status().isCreated());
            a.api().send(demo.visitor(), general, clientMessageId, "Hello?").andExpect(status().isOk());
        } finally {
            a.context().removeApplicationListener(listener);
        }
        assertThat(heard).containsExactly(general);
    }

    @Test
    void inADirectMessageTheOtherPersonAnswers() throws Exception {
        Demo demo = startDemo();
        skipOpening(demo);
        UUID priya = userId(demo, Person.PRIYA);
        UUID dm = readId(a.api().post(demo.visitor(), "/api/workspaces/{id}/dms", """
                {"userId": "%s"}
                """.formatted(priya), demo.workspace()).andExpect(status().isOk()), "$.id");
        service().answer(demo.visitor().id(), dm);
        assertThat(jdbc.sql("SELECT DISTINCT user_id FROM demo_event WHERE workspace_id = :ws")
                .param("ws", demo.workspace()).query(UUID.class).list()).containsExactly(priya);
    }

    @Test
    void severalMessagesInARowGetOneAnswer() throws Exception {
        Demo demo = startDemo();
        skipOpening(demo);
        UUID general = conversation(demo.visitor(), demo, "general");
        // At once, as if from two tabs: the answers must not be counted or planned twice.
        atOnce(5, () -> {
            service().answer(demo.visitor().id(), general);
            return null;
        });
        assertThat(planned(demo)).isEqualTo(2);
        // Another conversation has its own answer.
        service().answer(demo.visitor().id(), conversation(demo.visitor(), demo, "launch"));
        assertThat(planned(demo)).isEqualTo(4);
        assertThat(jdbc.sql("SELECT body FROM demo_event WHERE workspace_id = :ws AND body IS NOT NULL ORDER BY due_at")
                .param("ws", demo.workspace()).query(String.class).list())
                .containsExactly(DemoScript.answer(0), DemoScript.answer(1));
    }

    @Test
    void afterThirtyAnswersTheTeamFallsSilent() throws Exception {
        Demo demo = startDemo();
        UUID general = conversation(demo.visitor(), demo, "general");
        for (int i = 0; i < DemoService.MAX_ANSWERS; i++) {
            skipOpening(demo);
            service().answer(demo.visitor().id(), general);
            assertThat(planned(demo)).as("answer %d", i + 1).isEqualTo(2);
        }
        skipOpening(demo);
        service().answer(demo.visitor().id(), general);
        assertThat(planned(demo)).isZero();
    }

    @Test
    void nobodyAnswersWhereNoTeammateIs() throws Exception {
        Demo demo = startDemo();
        skipOpening(demo);
        UUID mine = a.api().createChannel(demo.visitor(), demo.workspace(), "only-me", true);
        service().answer(demo.visitor().id(), mine);
        assertThat(planned(demo)).isZero();
    }

    @Test
    void whatATeammateMayNotDoAnyMoreIsDroppedAndTheRestGoesOn() throws Exception {
        Demo demo = startDemo();
        TestUser visitor = demo.visitor();
        UUID general = conversation(visitor, demo, "general");
        UUID launch = conversation(visitor, demo, "launch");
        UUID direct = conversation(visitor, demo, "Meera");
        int inGeneral = texts(visitor, general).size();
        int inLaunch = texts(visitor, launch).size();
        // Meera has two lines to say, in #general and in the direct message, and then Arjun one in #launch.
        a.api().delete(visitor, "/api/workspaces/{ws}/members/{id}", demo.workspace(), userId(demo, Person.MEERA))
                .andExpect(status().isNoContent());

        bringForward(demo, Duration.ofMinutes(1));
        runActivity(a);
        assertThat(texts(visitor, general)).hasSize(inGeneral);
        assertThat(texts(visitor, direct)).hasSize(1);
        assertThat(texts(visitor, launch)).hasSize(inLaunch + 1);
        assertThat(planned(demo)).isZero();

        service().answer(visitor.id(), launch);
        a.api().post(visitor, "/api/conversations/{id}/archive", null, launch).andExpect(status().isOk());
        service().answer(visitor.id(), general);
        bringForward(demo, Duration.ofMinutes(1));
        runActivity(a);
        assertThat(texts(visitor, launch)).hasSize(inLaunch + 1);
        assertThat(texts(visitor, general)).hasSize(inGeneral + 1);
        assertThat(planned(demo)).isZero();
    }

    @Test
    void bothInstancesTogetherDoEverythingOnceAndInOrder() throws Exception {
        int lines = 25;
        List<Demo> demos = new ArrayList<>();
        var repository = a.context().getBean(DemoRepository.class);
        Instant start = Instant.now().minusSeconds(60);
        for (int d = 0; d < 4; d++) {
            Demo demo = startDemo();
            skipOpening(demo);
            demos.add(demo);
            UUID general = conversation(demo.visitor(), demo, "general");
            for (int i = 0; i < lines; i++) {
                UUID who = userId(demo, Person.TEAMMATES.get(i % 3));
                repository.insertEvent(new DemoEvent(UUID.randomUUID(), demo.workspace(), start.plusMillis(i), who,
                        general, "line " + i));
            }
        }

        try (var threads = Executors.newFixedThreadPool(4)) {
            var runs = List.of(threads.submit(() -> runActivity(a)), threads.submit(() -> runActivity(b)),
                    threads.submit(() -> runActivity(a)), threads.submit(() -> runActivity(b)));
            for (var run : runs) {
                run.get();
            }
        }
        // A run ends when everything left is in the other one's hands, so one more may be needed.
        runActivity(a);

        List<String> expected = IntStream.range(0, lines).mapToObj(i -> "line " + i).toList();
        for (Demo demo : demos) {
            assertThat(texts(demo.visitor(), conversation(demo.visitor(), demo, "general")))
                    .filteredOn(text -> text.startsWith("line ")).isEqualTo(expected);
            assertThat(planned(demo)).isZero();
        }
    }

    /** Half way means: the message is stored, its event not yet deleted. The database refuses the second step. */
    @Test
    void aMessageWhoseEventCannotBeDeletedIsNotStoredEither() throws Exception {
        Demo demo = startDemo();
        UUID general = conversation(demo.visitor(), demo, "general");
        int before = texts(demo.visitor(), general).size();
        jdbc.sql("""
                CREATE FUNCTION refuse_deleting() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$
                """).update();
        // Not for "is typing" (without a body), which comes first: the run would end there already.
        jdbc.sql("CREATE TRIGGER refuse_deleting BEFORE DELETE ON demo_event FOR EACH ROW WHEN (OLD.workspace_id = '"
                + demo.workspace() + "' AND OLD.body IS NOT NULL) EXECUTE FUNCTION refuse_deleting()").update();
        try {
            bringForward(demo, Duration.ofSeconds(5));
            runActivity(a);
            assertThat(texts(demo.visitor(), general)).hasSize(before);
        } finally {
            jdbc.sql("DROP TRIGGER refuse_deleting ON demo_event").update();
            jdbc.sql("DROP FUNCTION refuse_deleting()").update();
        }
        runActivity(b);
        assertThat(texts(demo.visitor(), general)).hasSize(before + 1).last().asString().startsWith("Welcome!");
    }

    // ---- The second browser ----

    private static String joinLink(Demo demo) throws Exception {
        return read(a.api().post(demo.visitor(), "/api/demo/link", null).andExpect(status().isCreated()), "$.token");
    }

    private static ResultActions join(TestUser user, String token) throws Exception {
        return b.api().post(user, "/api/demo/join", """
                {"token": "%s"}
                """.formatted(token));
    }

    @Test
    void aSecondBrowserJoinsAsATeammateAndTheTwoChatLive() throws Exception {
        Demo demo = startDemo();
        var link = a.api().post(demo.visitor(), "/api/demo/link", null).andExpect(status().isCreated())
                .andExpect(jsonPath("$.teammate").value("Arjun"));
        TestUser arjun = signedIn(join(null, read(link, "$.token")).andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceId").value(demo.workspace().toString()))
                .andExpect(jsonPath("$.visitor").value(false)), "Arjun");
        assertThat(arjun.id()).isEqualTo(userId(demo, Person.ARJUN));
        // His own birthday channel is private, and he isn't in it.
        assertThat(sidebar(arjun, demo)).extracting(c -> c.get("name")).contains("general", "launch")
                .doesNotContain("arjun-birthday");

        UUID general = conversation(demo.visitor(), demo, "general");
        LiveClient first = connect(a, demo.visitor(), demo);
        LiveClient second = connect(b, arjun, demo);
        send(a, demo.visitor(), general, "Are you real?");
        assertThat((String) second.next().read("$.data.body")).isEqualTo("Are you real?");
        send(b, arjun, general, "Quite");
        first.next();
        assertThat((String) first.next().read("$.data.body")).isEqualTo("Quite");

        // The script is over: what was planned is gone, and nothing new is planned for either of them.
        assertThat(planned(demo)).isZero();
        service().answer(demo.visitor().id(), general);
        service().answer(arjun.id(), general);
        assertThat(planned(demo)).isZero();
    }

    @Test
    void theLinkWorksAgainUntilAnotherOneIsCreatedOrTheDemoEnds() throws Exception {
        Demo demo = startDemo();
        String first = joinLink(demo);
        assertThat(jdbc.sql("SELECT join_token_hash FROM demo_workspace WHERE workspace_id = :ws")
                .param("ws", demo.workspace()).query(String.class).single())
                .isNotEqualTo(first).isEqualTo(LinkTokens.hash(first));
        signedIn(join(null, first).andExpect(status().isOk()), "Arjun");
        signedIn(join(null, first).andExpect(status().isOk()), "Arjun");

        String second = joinLink(demo);
        join(null, first).andExpect(status().isNotFound());
        signedIn(join(null, second).andExpect(status().isOk()), "Arjun");
        join(null, "no-such-token").andExpect(status().isNotFound());

        end(demo);
        join(null, second).andExpect(status().isNotFound());
    }

    @Test
    void aBrowserThatIsSignedInIsNeverSignedInAsSomeoneElse() throws Exception {
        Demo demo = startDemo();
        String token = joinLink(demo);
        TestUser asha = a.api().signUp("Asha");
        for (TestUser user : List.of(demo.visitor(), asha)) {
            var refused = join(user, token).andExpect(status().isConflict());
            assertThat(refused.andReturn().getResponse().getCookie("SESSION")).isNull();
            a.api().get(user, "/api/auth/me").andExpect(jsonPath("$.id").value(user.id().toString()));
        }
        // Nobody joined, so the teammates still have their say.
        assertThat(planned(demo)).isPositive();
    }

    @Test
    void onlyTheVisitorCreatesLinksAndNeverForSomeoneTheyRemoved() throws Exception {
        Demo demo = startDemo();
        String token = joinLink(demo);
        TestUser arjun = signedIn(join(null, token).andExpect(status().isOk()), "Arjun");
        a.api().post(arjun, "/api/demo/link", null).andExpect(status().isForbidden());
        a.api().post(a.api().signUp("Asha"), "/api/demo/link", null).andExpect(status().isNotFound());

        a.api().get(arjun, "/api/demo").andExpect(status().isOk()).andExpect(jsonPath("$.visitor").value(false));
        remove(demo, Person.ARJUN);
        a.api().get(arjun, "/api/demo").andExpect(status().isNotFound());
        // The same link now leads to the next one who is still there.
        signedIn(join(null, token).andExpect(status().isOk()), "Meera");
        remove(demo, Person.MEERA);
        remove(demo, Person.PRIYA);
        join(null, token).andExpect(status().isNotFound());
        a.api().post(demo.visitor(), "/api/demo/link", null).andExpect(status().isConflict());
    }

    private static void remove(Demo demo, Person teammate) throws Exception {
        a.api().delete(demo.visitor(), "/api/workspaces/{ws}/members/{id}", demo.workspace(), userId(demo, teammate))
                .andExpect(status().isNoContent());
    }

    // ---- What a demo account may not do ----

    @Test
    void aDemoAccountCannotReachBeyondItsDemo() throws Exception {
        Demo demo = startDemo();
        TestUser visitor = demo.visitor();
        a.api().post(visitor, "/api/workspaces", """
                {"name": "Mine"}
                """).andExpect(status().isForbidden());
        a.api().post(visitor, "/api/workspaces/{id}/invites", null, demo.workspace()).andExpect(status().isForbidden());
        a.api().upload(visitor, conversation(visitor, demo, "general"), "a.png", new byte[] {1})
                .andExpect(status().isForbidden());

        TestUser asha = a.api().signUp("Asha");
        UUID acme = a.api().createWorkspace(asha, "Acme");
        String invite = read(a.api().post(asha, "/api/workspaces/{id}/invites", null, acme), "$.token");
        a.api().post(visitor, "/api/invites/accept", """
                {"token": "%s"}
                """.formatted(invite)).andExpect(status().isForbidden());
        a.api().get(visitor, "/api/workspaces/{id}", acme).andExpect(status().isNotFound());
    }

    @Test
    void nobodySignsInToADemoAccountWithAPassword() throws Exception {
        Demo demo = startDemo();
        String email = read(a.api().get(demo.visitor(), "/api/auth/me"), "$.email");
        assertThat(email).endsWith("@demo.invalid");
        for (String password : List.of("!", "{bcrypt}!", "password")) {
            a.api().post(null, "/api/auth/login", """
                    {"email": "%s", "password": "%s"}
                    """.formatted(email, password)).andExpect(status().isUnauthorized());
        }
    }

    /** The demo module may ask for anything; identity and workspace make sure it only touches demos. */
    @Test
    void realAccountsAndWorkspacesAreOutOfReachOfTheDemo() throws Exception {
        TestUser asha = a.api().signUp("Asha");
        UUID acme = a.api().createWorkspace(asha, "Acme");
        TestUser bob = a.api().signUp("Bob");
        var accounts = a.context().getBean(DemoAccounts.class);
        var workspaces = a.context().getBean(DemoWorkspaces.class);
        var transaction = a.context().getBean(TransactionTemplate.class);

        var request = new MockHttpServletRequest();
        assertThatThrownBy(() -> accounts.signIn(asha.id(), request, new MockHttpServletResponse()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(request.getSession(false)).isNull();
        assertThatThrownBy(() -> transaction.executeWithoutResult(s -> accounts.delete(List.of(bob.id()))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transaction.executeWithoutResult(s -> workspaces.delete(acme)))
                .isInstanceOf(IllegalArgumentException.class);
        a.api().get(bob, "/api/auth/me").andExpect(status().isOk());
        a.api().get(asha, "/api/workspaces/{id}", acme).andExpect(status().isOk());
    }

    // ---- The end ----

    /** Everything that mentions the demo or one of its accounts, by table. */
    private static Map<String, Long> traces(UUID workspace, List<UUID> people) {
        var traces = new java.util.TreeMap<String, Long>();
        Map.of("workspace", "id = :ws",
                "workspace_member", "workspace_id = :ws OR user_id IN (:people)",
                "conversation", "workspace_id = :ws",
                "conversation_member", "user_id IN (:people)",
                "message", "sender_id IN (:people)",
                "demo_workspace", "workspace_id = :ws",
                "demo_person", "workspace_id = :ws OR user_id IN (:people)",
                "demo_event", "workspace_id = :ws",
                "app_user", "id IN (:people)").forEach((table, where) -> {
            var query = jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + where);
            if (where.contains(":ws")) {
                query = query.param("ws", workspace);
            }
            if (where.contains(":people")) {
                query = query.param("people", people);
            }
            traces.put(table, query.query(Long.class).single());
        });
        traces.put("spring_session", jdbc.sql("SELECT count(*) FROM spring_session WHERE principal_name IN (:names)")
                .param("names", people.stream().map(UUID::toString).toList()).query(Long.class).single());
        return traces;
    }

    @Test
    void anEndedDemoDisappearsWithoutATraceAndTellsItsOpenTabs() throws Exception {
        Demo demo = startDemo();
        Demo other = startDemo();
        TestUser arjun = signedIn(join(null, joinLink(demo)).andExpect(status().isOk()), "Arjun");
        send(a, demo.visitor(), conversation(demo.visitor(), demo, "general"), "Bye");
        List<UUID> people = IntStream.range(0, Person.values().length)
                .mapToObj(i -> userId(demo, Person.values()[i])).toList();
        // No longer a member, but still an account to delete.
        remove(demo, Person.PRIYA);
        LiveClient visitor = connect(a, demo.visitor(), demo);
        LiveClient second = connect(b, arjun, demo);

        runCleanUp(b);
        assertThat(traces(demo.workspace(), people)).as("before its time").containsEntry("workspace", 1L);
        end(demo);
        runCleanUp(b);

        assertThat(traces(demo.workspace(), people)).allSatisfy((table, rows) -> assertThat(rows).as(table).isZero());
        assertThat(visitor.next().type()).isEqualTo("workspace.removed");
        assertThat(second.next().type()).isEqualTo("workspace.removed");
        for (TestUser user : List.of(demo.visitor(), arjun)) {
            a.api().get(user, "/api/auth/me").andExpect(status().isUnauthorized());
        }
        a.api().get(other.visitor(), "/api/workspaces/{id}", other.workspace()).andExpect(status().isOk());
    }

    @Test
    void oneDemoThatCannotBeDeletedDoesNotKeepTheOthers() throws Exception {
        Demo stuck = startDemo();
        Demo fine = startDemo();
        end(stuck);
        end(fine);
        // It ended first, so its turn comes first. A file can't be deleted by cascade (V6).
        jdbc.sql("UPDATE demo_workspace SET ends_at = ends_at - interval '1 hour' WHERE workspace_id = :ws")
                .param("ws", stuck.workspace()).update();
        jdbc.sql("""
                INSERT INTO attachment (id, uploader_id, conversation_id, workspace_id, object_key, file_name,
                                        content_type, size_bytes, created_at)
                VALUES (:id, :user, :conversation, :ws, 'none', 'a.png', 'image/png', 1, now())
                """).param("id", UUID.randomUUID()).param("user", stuck.visitor().id())
                .param("conversation", conversation(stuck.visitor(), stuck, "general")).param("ws", stuck.workspace())
                .update();

        runCleanUp(a);
        a.api().get(stuck.visitor(), "/api/demo").andExpect(status().isOk());
        a.api().get(fine.visitor(), "/api/demo").andExpect(status().isUnauthorized());

        jdbc.sql("DELETE FROM attachment WHERE workspace_id = :ws").param("ws", stuck.workspace()).update();
        runCleanUp(a);
        a.api().get(stuck.visitor(), "/api/demo").andExpect(status().isUnauthorized());
    }

    /**
     * The clean-up waits for the event before it locks anything else. Starting with the workspace, it would
     * hold the conversation, which storing the message needs, and each would wait for the other.
     */
    @Test
    void theCleanUpWaitsForAMessageThatIsBeingStored() throws Exception {
        Demo demo = startDemo();
        skipOpening(demo);
        UUID general = conversation(demo.visitor(), demo, "general");
        UUID meera = userId(demo, Person.MEERA);
        UUID event = UUID.randomUUID();
        var events = a.context().getBean(DemoRepository.class);
        events.insertEvent(new DemoEvent(event, demo.workspace(), Instant.now(), meera, general, "Bye"));
        end(demo);

        try (var thread = Executors.newSingleThreadExecutor()) {
            a.context().getBean(TransactionTemplate.class).execute(status -> {
                // The same steps as in DemoActivity, stopping after the first until the clean-up is there.
                jdbc.sql("SELECT 1 FROM demo_event WHERE id = :id FOR UPDATE").param("id", event).query(Integer.class).single();
                var cleanUp = thread.submit(() -> runCleanUp(b));
                await().until(() -> jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                        .query(Long.class).single() == 1);
                a.context().getBean(ScriptedMessages.class).post(general, meera, event, "Bye");
                events.deleteEvent(event);
                return cleanUp;
            }).get();
        }
        a.api().get(demo.visitor(), "/api/demo").andExpect(status().isUnauthorized());
    }

    /** While the visitors and the teammates are still writing. Nothing may fail but what comes too late. */
    @Test
    void bothInstancesCleanUpAtOnceWhilePeopleAreStillWriting(CapturedOutput output) throws Exception {
        List<Demo> demos = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            demos.add(startDemo());
        }
        List<UUID> rooms = new ArrayList<>();
        for (Demo demo : demos) {
            rooms.add(conversation(demo.visitor(), demo, "general"));
            bringForward(demo, Duration.ofMinutes(1));
            end(demo);
        }
        try (var threads = Executors.newFixedThreadPool(10)) {
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            tasks.add(threads.submit(() -> runActivity(a)));
            tasks.add(threads.submit(() -> runActivity(b)));
            for (int i = 0; i < demos.size(); i++) {
                TestUser visitor = demos.get(i).visitor();
                UUID room = rooms.get(i);
                tasks.add(threads.submit(() -> {
                    for (int n = 0; n < 5; n++) {
                        assertThat(a.api().send(visitor, room, UUID.randomUUID(), "still here").andReturn()
                                .getResponse().getStatus()).isIn(201, 404, 401);
                    }
                    return null;
                }));
            }
            tasks.add(threads.submit(() -> runCleanUp(a)));
            tasks.add(threads.submit(() -> runCleanUp(b)));
            for (var task : tasks) {
                task.get();
            }
        }
        // A demo whose visitor's message was just being answered is left for the next run.
        runCleanUp(a);
        for (Demo demo : demos) {
            assertThat(jdbc.sql("SELECT count(*) FROM workspace WHERE id = :ws").param("ws", demo.workspace())
                    .query(Long.class).single()).isZero();
        }
        assertThat(output).doesNotContain("was not deleted").doesNotContain("action failed").doesNotContain("deadlock");
    }
}
