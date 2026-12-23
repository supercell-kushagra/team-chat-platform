package com.teamchat.platform.common.web;

/** The request is well-formed but asks for something invalid: mapped to 400. */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }
}
