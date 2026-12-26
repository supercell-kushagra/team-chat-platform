package com.teamchat.platform.messaging.api;

import java.util.UUID;

import com.teamchat.platform.identity.api.AuthenticatedUser;

/**
 * Someone sent a message through the API. Published once it is stored and committed, never for a retry.
 * Listeners run on the sender's request thread before the answer goes out, so they must be quick and must
 * not fail.
 */
public record MessageSent(AuthenticatedUser sender, UUID conversationId) {
}
