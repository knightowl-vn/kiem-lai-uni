package com.universe.homepage.domain;

import java.util.Objects;

public record HomepageValidationIssue(
        Severity severity,
        HomepageSceneKey sceneKey,
        String field,
        String code,
        String message
) {

    public enum Severity {
        BLOCKER,
        WARNING
    }

    public HomepageValidationIssue {
        Objects.requireNonNull(severity, "severity must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(message, "message must not be null");
    }
}
