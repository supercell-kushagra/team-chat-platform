package com.teamchat.platform.realtime;

import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.util.backoff.FixedBackOff;

/** The one Redis subscription of this instance. How the Redis client itself behaves: RedisClientConfig. */
@Configuration(proxyBeanMethods = false)
class RedisConfig {

    static final Duration RETRY_DELAY = Duration.ofSeconds(2);

    /** The bean name matters: it replaces the container Spring Boot would otherwise add by itself. */
    @Bean
    RedisMessageListenerContainer redisMessageListenerContainer(RedisConnectionFactory connections,
                                                                LiveEventSubscriber subscriber) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connections);
        container.addMessageListener(subscriber, ChannelTopic.of(LiveEventEnvelope.CHANNEL));
        container.setRecoveryBackoff(new FixedBackOff(RETRY_DELAY.toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS));
        // One virtual thread per event, so the Redis client's own thread is free again at once.
        var executor = new SimpleAsyncTaskExecutor("live-events-");
        executor.setVirtualThreads(true);
        container.setTaskExecutor(executor);
        // Started by LiveEventSubscription, which survives Redis being down.
        container.setAutoStartup(false);
        return container;
    }
}
