package com.teamchat.platform;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real PostgreSQL for integration tests, the same image as infrastructure/compose.local.yaml, so
 * tests run what production runs. Redis joins here when the realtime slice needs it.
 *
 * <p>The container is static: one per test JVM, shared by every Spring test context (MockMvc tests
 * and real-server tests need different contexts). {@code destroyMethod = ""} stops the first context
 * that closes from stopping a container another context still uses; Testcontainers removes it when
 * the JVM exits.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

    @Bean(destroyMethod = "")
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return POSTGRES;
    }
}
