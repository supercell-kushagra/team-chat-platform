package com.teamchat.platform.identity;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;

import java.util.UUID;

import com.teamchat.platform.TestcontainersConfiguration;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Exercises the real security chain, PostgreSQL-backed sessions and Flyway schema end to end.
 * Each test uses a unique email so tests stay independent without cleaning the database.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuthFlowIntegrationTest {

    @Autowired
    MockMvc mvc;

    private static String uniqueEmail() {
        return "user-" + UUID.randomUUID() + "@example.com";
    }

    private static String registerJson(String email, String password) {
        return """
                {"email": "%s", "password": "%s", "displayName": "Test User"}
                """.formatted(email, password);
    }

    private static String loginJson(String email, String password) {
        return """
                {"email": "%s", "password": "%s"}
                """.formatted(email, password);
    }

    @Test
    void registerLoginAndReadCurrentUserThroughTheSession() throws Exception {
        String email = uniqueEmail();

        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(email, "correct-horse")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.displayName").value("Test User"));

        // Mixed case and whitespace must resolve to the same account.
        MvcResult login = mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(loginJson("  " + email.toUpperCase() + " ", "correct-horse")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(cookie().exists("SESSION"))
                .andReturn();

        Cookie session = login.getResponse().getCookie("SESSION");
        assertThat(session).isNotNull();

        mvc.perform(get("/api/auth/me").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.displayName").value("Test User"));

        mvc.perform(post("/api/auth/logout").with(csrf()).cookie(session))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/auth/me").cookie(session))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void currentUserRequiresAuthentication() throws Exception {
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void duplicateEmailIsRejectedRegardlessOfCase() throws Exception {
        String email = uniqueEmail();
        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(email, "correct-horse")))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(email.toUpperCase(), "another-pass")))
                .andExpect(status().isConflict());
    }

    @Test
    void wrongPasswordAndUnknownEmailGiveTheSameResponse() throws Exception {
        String email = uniqueEmail();
        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(email, "correct-horse")))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(loginJson(email, "wrong-password")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Invalid email or password"));

        mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(loginJson(uniqueEmail(), "whatever-pass")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Invalid email or password"));
    }

    @Test
    void stateChangingRequestWithoutCsrfTokenIsRejected() throws Exception {
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(uniqueEmail(), "correct-horse")))
                .andExpect(status().isForbidden());
    }

    @Test
    void invalidRegistrationIsRejectedWithProblemDetail() throws Exception {
        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson("not-an-email", "short")))
                .andExpect(status().isBadRequest());
    }

    /** BCrypt takes at most 72 bytes. A Devanagari letter is three. */
    @Test
    void aPasswordMayHaveSeventyTwoBytesHoweverManyLettersThatIs() throws Exception {
        String email = uniqueEmail();
        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(email, "क".repeat(25))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(startsWith("This password is too long")));

        String longest = "क".repeat(24);
        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(email, longest)))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(loginJson(email, longest)))
                .andExpect(status().isOk());
    }

    @Test
    void textThatPostgresCannotStoreIsRefused() throws Exception {
        String nul = "\\u0000";
        mvc.perform(post("/api/auth/register").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"email": "%s", "password": "correct-horse", "displayName": "As%sha"}
                        """.formatted(uniqueEmail(), nul)))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson("a" + nul + uniqueEmail(), "correct-horse")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(loginJson("a" + nul + uniqueEmail(), "correct-horse")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void signInReplacesAnExistingSessionIdSoAKnownIdBecomesUseless() throws Exception {
        String email = uniqueEmail();
        mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(registerJson(email, "correct-horse")))
                .andExpect(status().isCreated());

        // A session that already exists before sign-in: its ID is what a session-fixation attacker would know.
        Cookie before = mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(loginJson(email, "correct-horse")))
                .andReturn().getResponse().getCookie("SESSION");
        assertThat(before).isNotNull();

        Cookie after = mvc.perform(post("/api/auth/login").with(csrf()).cookie(before)
                        .contentType(MediaType.APPLICATION_JSON).content(loginJson(email, "correct-horse")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getCookie("SESSION");

        assertThat(after).isNotNull();
        assertThat(after.getValue()).isNotEqualTo(before.getValue());
        mvc.perform(get("/api/auth/me").cookie(before)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").cookie(after)).andExpect(status().isOk());
    }

    @Test
    void healthIsPublicButMetricsAreNot() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
    }
}
