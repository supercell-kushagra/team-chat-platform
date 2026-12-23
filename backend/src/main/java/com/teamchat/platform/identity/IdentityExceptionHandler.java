package com.teamchat.platform.identity;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Sign-in failures are thrown inside {@link AuthController}, not by a security filter, so they are
 * mapped here. The message is the same for an unknown email and a wrong password, so the response
 * does not reveal which accounts exist.
 */
@RestControllerAdvice(assignableTypes = AuthController.class)
class IdentityExceptionHandler {

    @ExceptionHandler(AuthenticationException.class)
    ProblemDetail handleBadCredentials(AuthenticationException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, "Invalid email or password");
    }
}
