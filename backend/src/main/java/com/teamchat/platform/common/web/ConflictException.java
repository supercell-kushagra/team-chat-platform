package com.teamchat.platform.common.web;

/**
 * The request is valid but conflicts with the current state, for example a duplicate email or a
 * request that lost a race to another one. Mapped to HTTP 409.
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
