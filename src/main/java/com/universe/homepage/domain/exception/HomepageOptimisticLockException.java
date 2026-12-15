package com.universe.homepage.domain.exception;

public class HomepageOptimisticLockException extends RuntimeException {

    public HomepageOptimisticLockException(String message) {
        super(message);
    }
}
