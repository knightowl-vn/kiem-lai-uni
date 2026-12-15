package com.universe.homepage.application.dto;

import com.universe.homepage.domain.HomepageRightsStatus;

import java.util.UUID;

public record UpdateHomepageMediaRightsCommand(
        UUID mediaAssetId,
        HomepageRightsStatus rightsStatus,
        String rightsNote,
        UUID actorUserId
) {
}
