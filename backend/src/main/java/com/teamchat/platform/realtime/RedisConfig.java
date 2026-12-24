package com.teamchat.platform.realtime;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.resource.Delay;

import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Redis is allowed to be down (PRD 5.1). The library defaults assume it isn't, so three are changed:
 * commands fail at once while disconnected, reconnecting is tried at least every 2 seconds, and the
 * application starts even when Redis can't be reached ({@link LiveEventSubscription}).
 */
@Configuration(proxyBeanMethods = false)
class RedisConfig {

    static final Duration RETRY_DELAY = Duration.ofSeconds(2);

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

    /** The bean name matters: it replaces the container Spring Boot would otherwise add by itself. */
    @Bean
    RedisMessageListenerContainer redisMessageListenerContainer(RedisConnectionFactory connections,
                                                                LiveEventSubscriber subscriber) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connections);
        container.addMessageListener(subscriber, ChannelTopic.of(LiveEventEnvelope.CHANNEL));
        container.setRecoveryBackoff(new FixedBackOff(RETRY_DELAY.toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS));
        // One virtual thread per event, so a slow socket delays only its own event.
        var executor = new SimpleAsyncTaskExecutor("live-events-");
        executor.setVirtualThreads(true);
        container.setTaskExecutor(executor);
        // Started by LiveEventSubscription, which survives Redis being down.
        container.setAutoStartup(false);
        return container;
    }
}
