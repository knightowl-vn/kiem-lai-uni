package com.universe.homepage.domain.exception;

import com.universe.homepage.domain.HomepageValidationResult;

public class HomepagePublishBlockedException extends HomepageValidationException {

    public HomepagePublishBlockedException(String message, HomepageValidationResult validationResult) {
        super(message, validationResult);
    }
}
