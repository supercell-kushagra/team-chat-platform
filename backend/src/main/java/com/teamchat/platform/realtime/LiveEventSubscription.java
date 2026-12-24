package com.teamchat.platform.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

/**
 * Starts the Redis subscription, and keeps trying if Redis is down when the application starts.
 *
 * <p>The listener container recovers by itself from a connection lost later, but not from a first
 * connection that fails: it throws, which would stop the application from starting, and it never
 * retries. An instance restarted during a Redis outage must still serve requests (PRD 5.1).
 *
 * <p>The first attempt is made in the foreground, so normally the subscription is active as soon as
 * the application is.
 */
@Component
class LiveEventSubscription implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(LiveEventSubscription.class);

    private final RedisMessageListenerContainer container;
    private volatile boolean running;
    private volatile Thread retrying;

    LiveEventSubscription(RedisMessageListenerContainer container) {
        this.container = container;
    }

    @Override
    public void start() {
        running = true;
        if (!trySubscribe()) {
            retrying = Thread.startVirtualThread(this::retryUntilSubscribed);
        }
    }

    private void retryUntilSubscribed() {
        try {
            do {
                Thread.sleep(RedisConfig.RETRY_DELAY);
            } while (running && !trySubscribe());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // stop() was called
        }
    }

    private boolean trySubscribe() {
        try {
            container.start();
            return true;
        } catch (RuntimeException e) {
            // A failed container counts as started; stopping it makes the next start() try again.
            container.stop();
            log.warn("No Redis subscription, so no live push yet; retrying: {}", e.toString());
            return false;
        }
    }

    @Override
    public void stop() {
        running = false;
        Thread thread = retrying;
        if (thread != null) {
            thread.interrupt();
        }
        container.stop();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
