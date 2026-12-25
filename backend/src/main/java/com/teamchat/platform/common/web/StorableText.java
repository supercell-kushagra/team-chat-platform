package com.teamchat.platform.common.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.ReportAsSingleViolation;
import jakarta.validation.constraints.Pattern;

/**
 * Text PostgreSQL can store. Its text types take every character except U+0000, which JSON and URLs
 * can carry. Without this check such a request fails in the database and is answered with a 500. Belongs
 * on every text input that reaches a query.
 */
@Documented
@Constraint(validatedBy = {})
@Pattern(regexp = "[^\\x00]*")
@ReportAsSingleViolation
@Target({ElementType.FIELD, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
public @interface StorableText {

    String message() default "must not contain the character U+0000";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
