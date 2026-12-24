package com.teamchat.platform.identity.api;

import java.util.UUID;

/** What other members may see of a user: no email, no account details. */
public record UserSummary(UUID id, String displayName) {
}
