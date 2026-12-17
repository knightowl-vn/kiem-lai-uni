package com.universe.homepage.contracts.dto;

import java.util.List;
import java.util.UUID;

/**
 * Immutable active published Homepage snapshot shared across Public and Admin tracks (Shared Contract v1.3).
 *
 * <p>Preserves all 6 core scene accessors while exposing the ordered list of enabled scenes
 * ({@link #orderedScenes()}) containing core + enabled administrator-created custom scenes.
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
        PublicHomepageSceneDTO footer,
        List<PublicHomepageSceneDTO> scenes
) {

    public PublicHomepageSnapshotDTO {
        if (scenes == null || scenes.isEmpty()) {
            scenes = List.of(hero, novel, screen, wiki, community, footer);
        } else {
            scenes = List.copyOf(scenes);
        }
    }

    /**
     * Backward-compatible 9-arg constructor for 6-scene v1.1/v1.2 callers & tests.
     */
    public PublicHomepageSnapshotDTO(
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
        this(
                revisionId,
                revisionNumber,
                usingBuiltInDefaults,
                hero, novel, screen, wiki, community, footer,
                List.of(hero, novel, screen, wiki, community, footer)
        );
    }

    public List<PublicHomepageSceneDTO> orderedScenes() {
        return scenes;
    }

    /**
     * Returns the ordered middle discovery scenes (excluding Hero at index 0 and Footer at last index).
     */
    public List<PublicHomepageSceneDTO> middleScenes() {
        if (scenes.size() <= 2) {
            return List.of();
        }
        return scenes.subList(1, scenes.size() - 1);
    }

    /**
     * Returns the DOM ID of the scene immediately following Hero (used by Hero scroll-cue link).
     */
    public String secondSceneId() {
        return scenes.size() >= 2 ? scenes.get(1).sceneId() : "sceneNovel";
    }
}
