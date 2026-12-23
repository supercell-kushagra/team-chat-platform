package com.teamchat.platform.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import com.teamchat.platform.TestcontainersConfiguration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/**
 * Runs against a real embedded Tomcat, not MockMvc. A real servlet container forwards an error
 * (response.sendError) to /error, and that second request passes through Spring Security again.
 * MockMvc skips this step, so only a real server shows whether the client gets the original status.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class RealServerErrorStatusIntegrationTest {

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    @Test
    void missingCsrfTokenIsForbiddenNotUnauthorized() throws Exception {
        HttpResponse<String> response = send(request("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));

        assertThat(response.statusCode()).isEqualTo(403);
    }

    @Test
    void unauthenticatedApiCallIsUnauthorized() throws Exception {
        assertThat(send(request("/api/auth/me").GET()).statusCode()).isEqualTo(401);
    }

    @Test
    void unknownPathOutsideTheApiIsStillDenied() throws Exception {
        assertThat(send(request("/not-an-endpoint").GET()).statusCode()).isIn(401, 403);
    }
}
