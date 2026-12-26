package com.teamchat.platform.common.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Tokens for links that let their reader in (invites, the demo's second browser): 32 random bytes from
 * {@link SecureRandom}, sent to the user once, stored only as a SHA-256 hash.
 *
 * <p>A fast hash is enough here, unlike passwords: a password is guessable, so it needs a slow hash
 * (BCrypt) to make guessing expensive. A 256-bit random token can't be guessed at any speed, and a
 * plain hash lets the server find the row by its hash with one index lookup.
 */
public final class LinkTokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private LinkTokens() {
    }

    public static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }
}
