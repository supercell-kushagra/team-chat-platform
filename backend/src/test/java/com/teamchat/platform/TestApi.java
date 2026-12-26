package com.teamchat.platform;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import com.jayway.jsonpath.JsonPath;

import jakarta.servlet.http.Cookie;

import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Drives the real HTTP API through MockMvc as signed-in users: real security chain, real sessions in
 * PostgreSQL, CSRF on every write. Each user gets a unique email, so tests never need a clean database.
 */
public final class TestApi {

    public record TestUser(UUID id, String name, Cookie session) {
    }

    private final MockMvc mvc;
    private final String address;

    public TestApi(MockMvc mvc) {
        this(mvc, "127.0.0.1");
    }

    private TestApi(MockMvc mvc, String address) {
        this.mvc = mvc;
        this.address = address;
    }

    /** The same API, called from another IP address. */
    public TestApi from(String ipAddress) {
        return new TestApi(mvc, ipAddress);
    }

    public TestUser signUp(String name) throws Exception {
        String email = name.toLowerCase().replace(' ', '-') + "-" + UUID.randomUUID() + "@example.com";
        String id = JsonPath.read(mvc.perform(MockMvcRequestBuilders.post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "correct-horse", "displayName": "%s"}
                                """.formatted(email, name)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");
        Cookie session = mvc.perform(MockMvcRequestBuilders.post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "correct-horse"}
                                """.formatted(email)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getCookie("SESSION");
        return new TestUser(UUID.fromString(id), name, session);
    }

    /** Starts a demo. Returns its visitor, signed in. */
    public TestUser startDemo() throws Exception {
        Cookie session = post(null, "/api/demo", null).andExpect(status().isCreated())
                .andReturn().getResponse().getCookie("SESSION");
        return new TestUser(readId(get(new TestUser(null, "Guest", session), "/api/auth/me"), "$.id"), "Guest", session);
    }

    /** The workspace of the demo this user is in. */
    public UUID demoWorkspace(TestUser user) throws Exception {
        return readId(get(user, "/api/demo").andExpect(status().isOk()), "$.workspaceId");
    }

    public ResultActions get(TestUser user, String url, Object... vars) throws Exception {
        return mvc.perform(withSession(MockMvcRequestBuilders.get(url, vars), user));
    }

    public ResultActions post(TestUser user, String url, String json, Object... vars) throws Exception {
        var request = MockMvcRequestBuilders.post(url, vars).with(csrf()).remoteAddress(address);
        if (json != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return mvc.perform(withSession(request, user));
    }

    public ResultActions patch(TestUser user, String url, String json, Object... vars) throws Exception {
        return mvc.perform(withSession(
                MockMvcRequestBuilders.patch(url, vars).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json), user));
    }

    public ResultActions delete(TestUser user, String url, Object... vars) throws Exception {
        return mvc.perform(withSession(MockMvcRequestBuilders.delete(url, vars).with(csrf()), user));
    }

    public ResultActions upload(TestUser user, UUID conversationId, String fileName, byte[] content) throws Exception {
        // The claimed type is always PNG: the server must not believe it.
        var file = new MockMultipartFile("file", fileName, "image/png", content);
        return mvc.perform(withSession(MockMvcRequestBuilders
                .multipart("/api/conversations/{id}/attachments", conversationId).file(file).with(csrf()), user));
    }

    /** Sends a message with files uploaded before. */
    public ResultActions sendWithFiles(TestUser sender, UUID conversationId, UUID clientMessageId, String body,
                                       List<UUID> attachmentIds) throws Exception {
        String ids = attachmentIds.stream().map(id -> "\"" + id + "\"").collect(Collectors.joining(","));
        return post(sender, "/api/conversations/{id}/messages", """
                {"clientMessageId": "%s", "body": "%s", "attachmentIds": [%s]}
                """.formatted(clientMessageId, body, ids), conversationId);
    }

    /** Reads one value from a JSON response. */
    public static <T> T read(ResultActions result, String path) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(), path);
    }

    public static UUID readId(ResultActions result, String path) throws Exception {
        return UUID.fromString(read(result, path));
    }

    private static <B extends AbstractMockHttpServletRequestBuilder<B>> B withSession(B request, TestUser user) {
        return user == null ? request : request.cookie(user.session());
    }

    // ---- Common set-ups ----

    /** Creates a workspace owned by {@code owner}. Returns its ID. */
    public UUID createWorkspace(TestUser owner, String name) throws Exception {
        return readId(post(owner, "/api/workspaces", """
                {"name": "%s"}
                """.formatted(name)).andExpect(status().isCreated()), "$.id");
    }

    /** Creates an invite as {@code owner} and accepts it as {@code joiner}. */
    public void join(TestUser owner, UUID workspaceId, TestUser joiner) throws Exception {
        String token = read(post(owner, "/api/workspaces/{id}/invites", null, workspaceId)
                .andExpect(status().isCreated()), "$.token");
        post(joiner, "/api/invites/accept", """
                {"token": "%s"}
                """.formatted(token)).andExpect(status().isOk());
    }

    /** The ID of the workspace's #general channel, as {@code member} sees it. */
    public UUID generalChannel(TestUser member, UUID workspaceId) throws Exception {
        net.minidev.json.JSONArray ids = read(get(member, "/api/workspaces/{id}/conversations", workspaceId)
                .andExpect(status().isOk()), "$[?(@.defaultChannel == true)].id");
        return UUID.fromString((String) ids.getFirst());
    }

    public UUID createChannel(TestUser owner, UUID workspaceId, String name, boolean isPrivate) throws Exception {
        return readId(post(owner, "/api/workspaces/{id}/channels", """
                {"name": "%s", "privateChannel": %s}
                """.formatted(name, isPrivate), workspaceId).andExpect(status().isCreated()), "$.id");
    }

    public ResultActions send(TestUser sender, UUID conversationId, UUID clientMessageId, String body) throws Exception {
        return post(sender, "/api/conversations/{id}/messages", """
                {"clientMessageId": "%s", "body": "%s"}
                """.formatted(clientMessageId, body), conversationId);
    }
}
