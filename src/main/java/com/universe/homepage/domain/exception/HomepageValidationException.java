package com.universe.homepage.domain.exception;

import com.universe.homepage.domain.HomepageValidationResult;

import java.util.Objects;

public class HomepageValidationException extends RuntimeException {

    private final HomepageValidationResult validationResult;

    public HomepageValidationException(String message, HomepageValidationResult validationResult) {
        super(message);
        this.validationResult = Objects.requireNonNull(validationResult, "validationResult must not be null");
    }

    public HomepageValidationResult getValidationResult() {
        return validationResult;
    }
}
