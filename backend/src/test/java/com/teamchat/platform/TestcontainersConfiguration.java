package com.teamchat.platform;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real PostgreSQL and Redis for integration tests, the same images as
 * infrastructure/compose.local.yaml, so tests run what production runs. Shared by every context in
 * the test JVM, for the reason given in {@link PostgresTestConfiguration}.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(PostgresTestConfiguration.class)
public class TestcontainersConfiguration {

    public static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:8-alpine");

    static final GenericContainer<?> REDIS = new GenericContainer<>(REDIS_IMAGE).withExposedPorts(6379);

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redisContainer() {
        return REDIS;
    }

    /** As {@link PostgresTestConfiguration#connection()}, with Redis. */
    public static List<String> connection() {
        REDIS.start(); // does nothing if already running
        var properties = new ArrayList<>(PostgresTestConfiguration.connection());
        properties.add("--spring.data.redis.host=" + REDIS.getHost());
        properties.add("--spring.data.redis.port=" + REDIS.getMappedPort(6379));
        return properties;
    }
}
