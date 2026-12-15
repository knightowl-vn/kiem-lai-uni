package com.universe.homepage.application.dto;

import com.universe.homepage.domain.HomepageConfigurationPayload;

import java.util.UUID;

public record SaveHomepageDraftCommand(
        long expectedStateVersion,
        HomepageConfigurationPayload payload,
        String changeNote,
        UUID actorUserId
) {
}
