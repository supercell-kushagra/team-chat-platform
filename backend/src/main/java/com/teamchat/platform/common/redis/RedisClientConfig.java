package com.teamchat.platform.common.redis;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.resource.Delay;

import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redis is allowed to be down (PRD 5.1). The client's defaults assume it isn't, so two are changed:
 * commands fail at once while disconnected, and reconnecting is tried at least every 2 seconds.
 */
@Configuration(proxyBeanMethods = false)
class RedisClientConfig {

    private static final Duration RETRY_DELAY = Duration.ofSeconds(2);

    /** By default commands sent while disconnected are queued, and each waits for its timeout. */
    @Bean
    LettuceClientOptionsBuilderCustomizer failFastWhileDisconnected() {
        return options -> options.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }

    /** The default backs off to 30 seconds: that long without live push after Redis is already back. */
    @Bean
    ClientResourcesBuilderCustomizer reconnectQuickly() {
        return resources -> resources.reconnectDelay(
                Delay.exponential(Duration.ofMillis(100), RETRY_DELAY, 2, TimeUnit.MILLISECONDS));
    }
}
