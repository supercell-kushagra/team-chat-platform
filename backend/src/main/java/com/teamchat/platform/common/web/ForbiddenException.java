package com.teamchat.platform.common.web;

/**
 * The user can see the resource but may not do this to it: 403. Used only where the resource's
 * existence is already known to the user (for example a member who isn't the workspace owner).
 * Anything the user may not even know about is a {@link NotFoundException} instead (PRD 5.4).
 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
