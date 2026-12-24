package com.teamchat.platform.realtime;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.teamchat.platform.realtime.api.ConnectionGate;
import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveEvents;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Who is online (PRD 3.6, ARCHITECTURE §8). One Redis sorted set per workspace: user ID, scored by the
 * time of their last heartbeat from any tab on either instance. Online means a heartbeat within the
 * window (60 seconds).
 *
 * <p>Each change is announced by exactly one instance. Which one is decided by Redis: both steps are
 * Lua scripts, which run one at a time, and only the script run that actually made the change says so.
 *
 * <p>All of this may be lost with Redis. Heartbeats rebuild it.
 */
@Component
class Presence {

    private static final Logger log = LoggerFactory.getLogger(Presence.class);
    private static final String KEY_PREFIX = "presence:";

    /**
     * Records a heartbeat. Returns 1 if the user was offline until now: not in the set, or in it but
     * too old and not swept yet. The second case matters because a client that loads the online list
     * in that moment already sees them as offline, and needs to hear that they are back.
     */
    private static final RedisScript<Long> BEAT = RedisScript.of("""
            local last = redis.call('ZSCORE', KEYS[1], ARGV[1])
            redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
            if not last or tonumber(last) < tonumber(ARGV[3]) then return 1 end
            return 0
            """, Long.class);

    /**
     * Removes and returns the users whose last heartbeat is too old. Finding and removing in one step
     * means a heartbeat can't arrive in between and be removed with the old one.
     */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SWEEP = RedisScript.of("""
            local gone = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', '(' .. ARGV[1])
            if #gone > 0 then redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', '(' .. ARGV[1]) end
            return gone
            """, List.class);

    private final StringRedisTemplate redis;
    private final ConnectionGate gate;
    private final LiveEvents live;
    private final Clock clock;
    private final Duration onlineWindow;

    Presence(StringRedisTemplate redis, ConnectionGate gate, LiveEvents live, Clock clock,
             @Value("${chat.presence.online-window:PT60S}") Duration onlineWindow) {
        this.redis = redis;
        this.gate = gate;
        this.live = live;
        this.clock = clock;
        this.onlineWindow = onlineWindow;
    }

    /** Talks to Redis, so never call it on a thread that must not wait. */
    void beat(UUID workspaceId, UUID userId) {
        try {
            Long cameOnline = redis.execute(BEAT, List.of(KEY_PREFIX + workspaceId), userId.toString(),
                    String.valueOf(clock.millis()), String.valueOf(cutoff()));
            if (cameOnline == 1) {
                announce(workspaceId, userId, true);
            }
        } catch (RuntimeException e) {
            log.debug("Heartbeat not recorded: {}", e.toString());
        }
    }

    /** The members online now. Empty if Redis is down: status is then unknown, shown as offline. */
    Set<UUID> online(UUID workspaceId) {
        Set<UUID> members = gate.memberIds(workspaceId);
        try {
            Set<String> ids = redis.opsForZSet()
                    .rangeByScore(KEY_PREFIX + workspaceId, cutoff(), Double.POSITIVE_INFINITY);
            // A removed member's entry stays until it is swept, so check against current membership.
            return ids.stream().map(UUID::fromString).filter(members::contains).collect(Collectors.toSet());
        } catch (RuntimeException e) {
            log.debug("Online list unavailable: {}", e.toString());
            return Set.of();
        }
    }

    /**
     * Finds users who stopped answering. Runs on both instances, over all workspaces: the instance that
     * held someone's connection may be the one that died.
     */
    @Scheduled(fixedDelayString = "${chat.presence.sweep-interval:PT15S}")
    void sweep() {
        try (var keys = redis.scan(ScanOptions.scanOptions().match(KEY_PREFIX + "*").count(500).build())) {
            keys.forEachRemaining(this::sweep);
        } catch (RuntimeException e) {
            log.debug("Presence not swept: {}", e.toString());
        }
    }

    private void sweep(String key) {
        UUID workspaceId = UUID.fromString(key.substring(KEY_PREFIX.length()));
        List<?> gone = redis.execute(SWEEP, List.of(key), String.valueOf(cutoff()));
        gone.forEach(userId -> announce(workspaceId, UUID.fromString((String) userId), false));
    }

    private void announce(UUID workspaceId, UUID userId, boolean online) {
        Set<UUID> members = gate.memberIds(workspaceId);
        if (members.contains(userId)) {
            live.publishAfterCommit(workspaceId, members, FrameTypes.PRESENCE,
                    Map.of("userId", userId, "online", online));
        }
    }

    private long cutoff() {
        return clock.millis() - onlineWindow.toMillis();
    }
}
