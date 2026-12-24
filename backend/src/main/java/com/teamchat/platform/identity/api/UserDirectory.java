package com.teamchat.platform.identity.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** Display names for other modules, which refer to users by ID only (ARCHITECTURE §3). */
public interface UserDirectory {

    /** Users that exist among {@code ids}, keyed by ID. Unknown IDs are left out. */
    Map<UUID, UserSummary> findByIds(Collection<UUID> ids);
}
