package com.teamchat.platform.realtime;

import java.util.List;
import java.util.UUID;

/**
 * What travels through Redis: who should get the frame, and the frame exactly as clients receive it.
 * The recipients were decided in the sending transaction, so the receiving instance checks nothing
 * and caches no memberships (ARCHITECTURE §6).
 *
 * <p>During a deploy the two instances run different versions, so a field may be missing or unknown.
 *
 * @param commit where and when the change was committed. Null if nothing was stored, as for "is typing"
 */
record LiveEventEnvelope(UUID workspaceId, List<UUID> recipients, String frame, Commit commit) {

    record Commit(UUID instanceId, long atMillis) {
    }

    /** The one Redis pub/sub channel every instance publishes to and subscribes to (D5). */
    static final String CHANNEL = "chat:events";
}
