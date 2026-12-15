package com.universe.homepage.application.dto;

import java.util.UUID;

public record RestoreHomepageRevisionCommand(
        long expectedStateVersion,
        UUID sourceRevisionId,
        UUID actorUserId
) {
}
