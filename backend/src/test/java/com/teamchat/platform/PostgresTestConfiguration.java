package com.teamchat.platform;

import java.util.List;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real PostgreSQL only, for tests that bring their own Redis (to stop it). Others use
 * {@link TestcontainersConfiguration}, which has both.
 *
 * <p>The container is static: one per test JVM, shared by every Spring test context (MockMvc tests
 * and real-server tests need different contexts). A context that is closed stops the containers it has
 * as beans, whatever their destroy method, so this only works because the test framework keeps its
 * contexts open until the JVM exits. A test that starts and closes its own application must connect
 * with {@link #connection()} instead of importing this class, and must not use {@code @DirtiesContext}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestConfiguration {

    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return POSTGRES;
    }

    /** Command-line properties for an application a test starts by itself. */
    public static List<String> connection() {
        POSTGRES.start(); // does nothing if already running
        return List.of("--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword());
    }
}
