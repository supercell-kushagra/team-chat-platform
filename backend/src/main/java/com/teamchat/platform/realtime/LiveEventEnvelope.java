package com.teamchat.platform.realtime;

import java.util.List;
import java.util.UUID;

/**
 * What travels through Redis: who should get the frame, and the frame exactly as clients receive it.
 * The recipients were decided in the sending transaction, so the receiving instance checks nothing
 * and caches no memberships (ARCHITECTURE §6).
 */
record LiveEventEnvelope(UUID workspaceId, List<UUID> recipients, String frame) {

    /** The one Redis pub/sub channel every instance publishes to and subscribes to (D5). */
    static final String CHANNEL = "chat:events";
}
