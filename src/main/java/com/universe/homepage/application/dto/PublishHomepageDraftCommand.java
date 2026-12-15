package com.universe.homepage.application.dto;

import java.util.UUID;

public record PublishHomepageDraftCommand(
        long expectedStateVersion,
        String changeNote,
        UUID actorUserId
) {
}
