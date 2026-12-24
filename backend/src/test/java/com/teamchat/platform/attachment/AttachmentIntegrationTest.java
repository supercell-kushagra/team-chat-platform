package com.teamchat.platform.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import com.teamchat.platform.AppInstance;
import com.teamchat.platform.ObjectStore;
import com.teamchat.platform.TestApi;
import com.teamchat.platform.TestApi.TestUser;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Attachments against a real object store (PRD 3.8, acceptance criteria 7, 8 and 13). */
class AttachmentIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static AppInstance app;
    private static JdbcClient jdbc;

    private final TestApi api = app.api();
    private TestUser owner;
    private TestUser bob;
    private UUID workspaceId;
    private UUID general;

    @BeforeAll
    static void start() {
        app = AppInstance.start(ObjectStore.connection().toArray(String[]::new));
        jdbc = app.context().getBean(JdbcClient.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @BeforeEach
    void setUp() throws Exception {
        owner = api.signUp("Asha");
        bob = api.signUp("Bob");
        workspaceId = api.createWorkspace(owner, "Acme");
        api.join(owner, workspaceId, bob);
        general = api.generalChannel(owner, workspaceId);
    }

    /** Recognised as a PNG; the rest is random, so a mix-up between files can't go unnoticed. */
    private static byte[] png(int size) {
        byte[] bytes = new byte[size];
        ThreadLocalRandom.current().nextBytes(bytes);
        System.arraycopy(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}, 0, bytes, 0, 8);
        return bytes;
    }

    private UUID uploaded(TestUser user, UUID conversation, byte[] content) throws Exception {
        return TestApi.readId(api.upload(user, conversation, "photo.png", content).andExpect(status().isCreated()), "$.id");
    }

    /**
     * Asks for the file as a browser on our site would. The site's address here is the store's own, which
     * stands in for the proxy that passes /files/* to it.
     */
    private String link(TestUser user, UUID attachment) throws Exception {
        return api.get(user, ObjectStore.endpoint() + "/api/attachments/{id}", attachment)
                .andExpect(status().isFound()).andReturn().getResponse().getRedirectedUrl();
    }

    private void assertNoLink(TestUser user, UUID attachment) throws Exception {
        api.get(user, "/api/attachments/{id}", attachment).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("File not found"));
    }

    private static HttpResponse<byte[]> download(String link) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(link)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static int rows(UUID... ids) {
        return Arrays.stream(ids).mapToInt(id -> jdbc.sql("SELECT count(*) FROM attachment WHERE id = :id")
                .param("id", id).query(Integer.class).single()).sum();
    }

    private static void makeOld(UUID attachment) {
        jdbc.sql("UPDATE attachment SET created_at = created_at - interval '61 minutes' WHERE id = :id")
                .param("id", attachment).update();
    }

    private static void cleanUp() {
        app.context().getBean(AttachmentCleanUp.class).run();
    }

    @Test
    void filesAreSentWithAMessageAndDownloadedByTheOthers() throws Exception {
        byte[] first = png(5 * 1024 * 1024); // exactly the limit
        byte[] second = "%PDF-1.7 a report".getBytes(StandardCharsets.UTF_8);
        UUID image = uploaded(owner, general, first);
        UUID pdf = TestApi.readId(api.upload(owner, general, "योजना \"v2\".pdf", second)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentType").value("application/pdf"))
                .andExpect(jsonPath("$.sizeBytes").value(second.length)), "$.id");

        // The order is the sender's, not the upload order.
        api.sendWithFiles(owner, general, UUID.randomUUID(), "see these", List.of(pdf, image))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.attachments[*].id", contains(pdf.toString(), image.toString())));
        api.get(bob, "/api/conversations/{id}/messages", general)
                .andExpect(jsonPath("$.messages[0].attachments[*].id", contains(pdf.toString(), image.toString())))
                .andExpect(jsonPath("$.messages[0].attachments[1].contentType").value("image/png"));
        api.get(bob, "/api/conversations/{id}/messages/changes?after=0", general)
                .andExpect(jsonPath("$.messages[0].attachments", hasSize(2)));

        var imageResponse = download(link(bob, image));
        assertThat(imageResponse.statusCode()).isEqualTo(200);
        assertThat(imageResponse.body()).isEqualTo(first);
        assertThat(imageResponse.headers().firstValue("Content-Type")).contains("image/png");
        assertThat(imageResponse.headers().firstValue("Content-Disposition").orElseThrow()).startsWith("inline");

        var pdfResponse = download(link(bob, pdf));
        assertThat(pdfResponse.body()).isEqualTo(second);
        assertThat(pdfResponse.headers().firstValue("Content-Disposition").orElseThrow()).startsWith("attachment");
    }

    @Test
    void wrongTypesAndOversizedFilesAreRefusedAndNothingIsStored() throws Exception {
        api.upload(owner, general, "photo.png", "<html><script>alert(1)</script></html>".getBytes())
                .andExpect(status().isUnsupportedMediaType());
        api.upload(owner, general, "photo.png", png(5 * 1024 * 1024 + 1)).andExpect(status().isContentTooLarge());
        api.upload(owner, general, "photo.png", new byte[0]).andExpect(status().isBadRequest());

        assertThat(jdbc.sql("SELECT count(*) FROM attachment WHERE conversation_id = :c").param("c", general)
                .query(Integer.class).single()).isZero();
    }

    @Test
    void anUnusableFileStopsTheWholeMessage() throws Exception {
        UUID random = api.createChannel(owner, workspaceId, "random", false);
        UUID good = uploaded(owner, general, png(100));
        UUID someoneElses = uploaded(bob, general, png(100));
        UUID fromAnotherChannel = uploaded(owner, random, png(100));

        for (UUID bad : List.of(someoneElses, fromAnotherChannel, good /* twice in one message */, UUID.randomUUID())) {
            api.sendWithFiles(owner, general, UUID.randomUUID(), "hi", List.of(good, bad)).andExpect(status().isBadRequest());
        }
        api.sendWithFiles(owner, general, UUID.randomUUID(), "hi",
                List.of(good, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))
                .andExpect(status().isBadRequest());

        // None of those took a number or used the file up.
        api.sendWithFiles(owner, general, UUID.randomUUID(), "hi", List.of(good))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.seq").value(1));
        // On a message now: it can't be moved to another one.
        api.sendWithFiles(owner, general, UUID.randomUUID(), "again", List.of(good)).andExpect(status().isBadRequest());
    }

    @Test
    void aRetryAndAnEditKeepTheFiles() throws Exception {
        UUID file = uploaded(owner, general, png(100));
        UUID clientId = UUID.randomUUID();
        UUID message = TestApi.readId(api.sendWithFiles(owner, general, clientId, "hi", List.of(file)), "$.id");

        api.sendWithFiles(owner, general, clientId, "hi", List.of(file)).andExpect(status().isOk())
                .andExpect(jsonPath("$.attachments[*].id", contains(file.toString())));
        api.patch(owner, "/api/conversations/{c}/messages/{m}", "{\"body\": \"edited\"}", general, message)
                .andExpect(jsonPath("$.attachments[*].id", contains(file.toString())));
    }

    @Test
    void onlyCurrentMembersGetALink() throws Exception {
        TestUser stranger = api.signUp("Eve");
        UUID secret = api.createChannel(owner, workspaceId, "secret", true);
        api.upload(bob, secret, "a.png", png(100)).andExpect(status().isNotFound());

        UUID inSecret = uploaded(owner, secret, png(100));
        api.sendWithFiles(owner, secret, UUID.randomUUID(), "hi", List.of(inSecret)).andExpect(status().isCreated());
        assertNoLink(bob, inSecret);
        assertNoLink(stranger, inSecret);

        UUID unsent = uploaded(owner, general, png(100));
        assertNoLink(bob, unsent);
        assertThat(download(link(owner, unsent)).statusCode()).isEqualTo(200);

        api.sendWithFiles(owner, general, UUID.randomUUID(), "hi", List.of(unsent)).andExpect(status().isCreated());
        link(bob, unsent);
        api.delete(owner, "/api/workspaces/{w}/members/{u}", workspaceId, bob.id()).andExpect(status().isNoContent());
        assertNoLink(bob, unsent);
    }

    @Test
    void aLinkOpensOnlyItsOwnFileAndOnlyForAWhile() throws Exception {
        UUID first = uploaded(owner, general, png(100));
        UUID second = uploaded(owner, general, png(100));
        String link = link(owner, first);

        assertThat(link).contains("X-Amz-Expires=300");
        assertThat(download(link.replace(first.toString(), second.toString())).statusCode()).isEqualTo(403);
        assertThat(download(link.substring(0, link.indexOf('?'))).statusCode()).isEqualTo(403);

        var properties = new ArrayList<>(ObjectStore.connection());
        properties.add("--chat.files.link-lifetime=PT1S");
        try (AppInstance shortLived = AppInstance.start(properties.toArray(String[]::new))) {
            String brief = shortLived.api().get(owner, ObjectStore.endpoint() + "/api/attachments/{id}", first)
                    .andReturn().getResponse().getRedirectedUrl();
            assertThat(download(brief).statusCode()).isEqualTo(200);
            Thread.sleep(2500);
            assertThat(download(brief).statusCode()).isIn(400, 403);
        }
    }

    @Test
    void deletingAMessageTakesItsFilesAwayAtOnceAndTheCleanUpDeletesThem() throws Exception {
        UUID file = uploaded(owner, general, png(100));
        UUID message = TestApi.readId(api.sendWithFiles(owner, general, UUID.randomUUID(), "hi", List.of(file)), "$.id");
        String linkFromBefore = link(bob, file);

        api.delete(owner, "/api/conversations/{c}/messages/{m}", general, message).andExpect(status().isNoContent());
        assertNoLink(bob, file);
        assertNoLink(owner, file);
        api.get(bob, "/api/conversations/{id}/messages", general)
                .andExpect(jsonPath("$.messages[0].attachments", hasSize(0)));

        cleanUp();
        assertThat(rows(file)).isZero();
        assertThat(download(linkFromBefore).statusCode()).isEqualTo(404);
    }

    @Test
    void onlyUploadsUnsentForAnHourAreCleanedUp() throws Exception {
        UUID fresh = uploaded(owner, general, png(100));
        UUID old = uploaded(owner, general, png(100));
        UUID oldButSent = uploaded(owner, general, png(100));
        api.sendWithFiles(owner, general, UUID.randomUUID(), "hi", List.of(oldButSent)).andExpect(status().isCreated());
        String linkToOld = link(owner, old);
        makeOld(old);
        makeOld(oldButSent);

        cleanUp();
        assertThat(rows(old)).isZero();
        assertThat(download(linkToOld).statusCode()).isEqualTo(404);
        api.sendWithFiles(owner, general, UUID.randomUUID(), "too late", List.of(old)).andExpect(status().isBadRequest());

        assertThat(download(link(owner, fresh)).statusCode()).isEqualTo(200);
        assertThat(download(link(bob, oldButSent)).statusCode()).isEqualTo(200);
    }

    @Test
    void theCleanUpSkipsWhatTheOtherInstanceIsWorkingOn() throws Exception {
        UUID theirs = uploaded(owner, general, png(100));
        UUID ours = uploaded(owner, general, png(100));
        makeOld(theirs);
        makeOld(ours);
        jdbc.sql("UPDATE attachment SET removed_at = now() - interval '1 day' WHERE id = :id").param("id", theirs).update();

        // This transaction plays the other instance, in the middle of deleting "theirs".
        app.context().getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
            jdbc.sql("SELECT id FROM attachment WHERE id = :id FOR UPDATE").param("id", theirs).query(UUID.class).single();
            // On its own thread and connection. Without SKIP LOCKED it would wait for us, and time out here.
            CompletableFuture.runAsync(AttachmentIntegrationTest::cleanUp).orTimeout(10, TimeUnit.SECONDS).join();
            assertThat(rows(ours)).isZero();
            assertThat(rows(theirs)).isEqualTo(1);
        });
        cleanUp();
        assertThat(rows(theirs)).isZero();
    }

    @Test
    void withTheStoreDownOnlyFilesFail() throws Exception {
        UUID file = uploaded(owner, general, png(100));
        makeOld(file);
        try (AppInstance cutOff = AppInstance.start("--chat.files.endpoint=http://localhost:1")) {
            cutOff.api().upload(owner, general, "a.png", png(100)).andExpect(status().isServiceUnavailable());
            cutOff.api().send(owner, general, UUID.randomUUID(), "still works").andExpect(status().isCreated());

            cutOff.context().getBean(AttachmentCleanUp.class).run();
            assertThat(rows(file)).as("kept, to be tried again").isEqualTo(1);
        }
        cleanUp();
        assertThat(jdbc.sql("SELECT count(*) FROM attachment WHERE conversation_id = :c").param("c", general)
                .query(Integer.class).single()).as("the failed upload is cleaned up too").isZero();
    }

    @Test
    void aMessageNeedsTextOrAFile() throws Exception {
        UUID file = uploaded(owner, general, png(100));
        UUID message = TestApi.readId(api.sendWithFiles(owner, general, UUID.randomUUID(), "  ", List.of(file))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.body").value("")), "$.id");
        String url = "/api/conversations/{c}/messages/{m}";
        api.patch(owner, url, "{\"body\": \"a caption\"}", general, message).andExpect(jsonPath("$.body").value("a caption"));
        api.patch(owner, url, "{\"body\": \" \"}", general, message).andExpect(status().isOk()).andExpect(jsonPath("$.body").value(""));

        UUID textOnly = TestApi.readId(api.send(owner, general, UUID.randomUUID(), "hi"), "$.id");
        api.patch(owner, url, "{\"body\": \" \"}", general, textOnly).andExpect(status().isBadRequest());
        api.sendWithFiles(owner, general, UUID.randomUUID(), " ", List.of()).andExpect(status().isBadRequest());
    }

    @Test
    void uploadsAtOnceCannotGoOverTheWorkspacesLimitTogether() throws Exception {
        var properties = new ArrayList<>(ObjectStore.connection());
        properties.add("--chat.files.workspace-limit=350B");
        try (AppInstance small = AppInstance.start(properties.toArray(String[]::new));
             var threads = Executors.newFixedThreadPool(8)) {
            var uploads = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 8; i++) {
                uploads.add(threads.submit(() -> small.api().upload(bob, general, "a.png", png(100))
                        .andReturn().getResponse().getStatus()));
            }
            List<Integer> statuses = new ArrayList<>();
            for (var upload : uploads) {
                statuses.add(upload.get());
            }
            assertThat(statuses).containsOnly(201, 409);
            assertThat(statuses).filteredOn(s -> s == 201).hasSize(3);

            // Other workspaces have their own.
            UUID other = api.createWorkspace(owner, "Other");
            small.api().upload(owner, api.generalChannel(owner, other), "a.png", png(300)).andExpect(status().isCreated());

            // Room comes back once the files are really gone, not before.
            jdbc.sql("UPDATE attachment SET removed_at = now() WHERE workspace_id = :ws").param("ws", workspaceId).update();
            small.api().upload(bob, general, "a.png", png(100)).andExpect(status().isConflict());
            cleanUp();
            small.api().upload(bob, general, "a.png", png(100)).andExpect(status().isCreated());
        }
    }

    @Test
    void demoWorkspacesHaveNoAttachments() throws Exception {
        jdbc.sql("UPDATE workspace SET is_demo = TRUE WHERE id = :id").param("id", workspaceId).update();
        api.upload(owner, general, "a.png", png(100)).andExpect(status().isForbidden());
    }
}
