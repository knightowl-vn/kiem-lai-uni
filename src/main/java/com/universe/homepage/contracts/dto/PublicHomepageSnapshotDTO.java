package com.universe.homepage.contracts.dto;

import java.util.List;
import java.util.UUID;

/**
 * Immutable active published Homepage snapshot shared across Public and Admin tracks (v1.1).
 */
public record PublicHomepageSnapshotDTO(
        UUID revisionId,
        int revisionNumber,
        boolean usingBuiltInDefaults,
        PublicHomepageSceneDTO hero,
        PublicHomepageSceneDTO novel,
        PublicHomepageSceneDTO screen,
        PublicHomepageSceneDTO wiki,
        PublicHomepageSceneDTO community,
        PublicHomepageSceneDTO footer
) {

    public List<PublicHomepageSceneDTO> orderedScenes() {
        return List.of(hero, novel, screen, wiki, community, footer);
    }
}
