package com.universe.homepage.domain;

import java.util.List;

public record HomepageValidationResult(
        List<HomepageValidationIssue> blockers,
        List<HomepageValidationIssue> warnings
) {

    public HomepageValidationResult {
        blockers = blockers == null ? List.of() : List.copyOf(blockers);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public boolean isValid() {
        return blockers.isEmpty();
    }
}
